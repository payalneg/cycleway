package app.organicmaps.vesc

import android.content.Context
import android.location.Location
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import app.organicmaps.MwmApplication
import app.organicmaps.sdk.Framework
import app.organicmaps.sdk.Map
import app.organicmaps.sdk.bookmarks.data.MapObject
import app.organicmaps.sdk.location.LocationState
import app.organicmaps.sdk.routing.CarDirection
import app.organicmaps.sdk.routing.RoutingController
import app.organicmaps.sdk.routing.RoutingInfo
import app.organicmaps.sdk.search.SearchEngine
import app.organicmaps.sdk.search.SearchListener
import app.organicmaps.sdk.search.SearchResult
import app.organicmaps.sdk.util.log.Logger

/**
 * Turns Organic Maps' guidance into the head unit's NAV frames.
 *
 * Fixes arrive through VescLinkService's own LocationListener (the service
 * holds the BLE link and a `location` foreground service keeps the GPS running
 * with the phone's screen off), so the panel keeps its map, route line and
 * manoeuvre while the phone is in a pocket.
 *
 * What goes over the link (see main/ble_nav.h):
 *   - ROUTE  once per route (and again when the route is rebuilt), simplified
 *     to at most NAV_ROUTE_MAX_POINTS points by the JNI side;
 *   - GUIDE  the next turn, distance to it, what is left, once a second;
 *   - VIEW   the rider's position, heading, speed and zoom, twice a second
 *     while the head unit says its navigator screen is the one being looked at.
 */
object VescNavFeed {
    private const val TAG = "VescNavFeed"

    private const val VIEW_PERIOD_MS = 500L
    private const val GUIDE_PERIOD_MS = 1_000L
    private const val ROUTE_CHECK_MS = 5_000L
    private const val ROUTE_RETRY_MS = 500L

    /** Zoom the panel composes at until its own buttons say otherwise. */
    private const val DEFAULT_ZOOM = 17

    private val main = Handler(Looper.getMainLooper())

    private var appContext: Context? = null
    private var link: VescLink? = null
    private var navigating = false
    private var headUnitVisible = false

    private var zoom = DEFAULT_ZOOM

    private var lastViewAt = 0L
    private var lastGuideAt = 0L
    private var lastRouteAt = 0L
    private var lastRouteKey = 0L
    private var planningRouteSent = false
    private var lastLocation: Location? = null
    private var phoneBatteryPct = -1
    private var phoneBatteryCharging = false

    private var activeSearchTs = 0L
    private var activeSearchHits: List<VescProtocol.SearchHit> = emptyList()
    private var searchListenerAttached = false

    private val searchListener = object : SearchListener {
        override fun onResultsUpdate(results: Array<SearchResult>, timestamp: Long) {
            if (timestamp != activeSearchTs) {
                return
            }
            activeSearchHits = results
                .filter { it.type == SearchResult.TYPE_RESULT }
                .take(6)
                .map { r ->
                    val label = if (r.name.isNotBlank()) {
                        val region = r.description?.region
                        if (!region.isNullOrBlank()) "${r.name}, $region" else r.name
                    } else {
                        r.description?.localizedFeatureType ?: ""
                    }
                    VescProtocol.SearchHit(r.lat, r.lon, label)
                }
        }

        override fun onResultsEnd(timestamp: Long) {
            if (timestamp != activeSearchTs) {
                return
            }
            val hits = activeSearchHits
            Logger.i(TAG, "panel search done: ${hits.size} result(s)")
            link?.sendFound(hits)
        }
    }

    @JvmStatic
    fun attach(context: Context, link: VescLink) {
        appContext = context.applicationContext
        this.link = link
        zoom = VescSettings.get(context).zoom
        onStreamModeChanged()
    }

    @JvmStatic
    fun detach() {
        link = null
        navigating = false
        updateRideWakeLock()
        appContext = null
        headUnitVisible = false
        onStreamModeChanged()
    }

    @JvmStatic
    fun appContextOrNull(): Context? = appContext

    @JvmStatic
    fun activeLink(): VescLink? = link

    /**
     * The phone's own charge, event-driven: the service forwards
     * ACTION_BATTERY_CHANGED (rare), so nothing polls when the bike is parked.
     * The value is cached for the next connect.
     */
    @JvmStatic
    fun onPhoneBattery(percent: Int, charging: Boolean) {
        if (percent < 0) {
            return
        }
        phoneBatteryPct = percent.coerceIn(0, 100)
        phoneBatteryCharging = charging
        link?.takeIf { it.isReady() }?.let {
            it.sendNavCtrl(VescProtocol.phoneBattery(phoneBatteryPct, charging))
        }
    }

    /** Push the last known phone charge after a (re)connect. */
    private fun sendPhoneBattery(l: VescLink) {
        if (phoneBatteryPct < 0) {
            val ctx = appContext ?: return
            val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager ?: return
            val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            if (pct < 0) return
            phoneBatteryPct = pct.coerceIn(0, 100)
            phoneBatteryCharging = bm.isCharging
        }
        l.sendNavCtrl(VescProtocol.phoneBattery(phoneBatteryPct, phoneBatteryCharging))
    }

    @JvmStatic
    fun onStreamModeChanged() {
        updateRideWakeLock()
        VescMapCapture.updateState()
        VescVectorStream.updateState()
        appContext?.let { MwmApplication.from(it).onVescStreamChanged() }
    }

    private fun updateRideWakeLock() {
        val ctx = appContext ?: return
        // Phone-only navigation is owned by NavigationService. Hold the
        // extra lock only while sending guidance to a connected head.
        val active = navigating && link?.isReady() == true && VescSettings.get(ctx).sendNavigation
        VescLinkService.setRideActive(ctx, active)
    }

    @JvmStatic
    fun isStreamingActive(): Boolean = shouldStreamVector() || shouldStreamPicture()

    @JvmStatic
    fun shouldStreamPicture(): Boolean {
        val l = link ?: return false
        if (!l.isReady() || !headUnitVisible) {
            return false
        }
        val ctx = appContext ?: return false
        val s = VescSettings.get(ctx)
        return s.sendNavigation && !s.vectorMode
    }

    /**
     * The vector map needs no route: whenever the panel's navigator screen is
     * live, it shows the ground around the rider, so a route-less ride still
     * gets tiles. Do not add a route/guidance condition here.
     */
    @JvmStatic
    fun shouldStreamVector(): Boolean {
        val l = link ?: return false
        if (!l.isReady() || !headUnitVisible) {
            return false
        }
        val ctx = appContext ?: return false
        val s = VescSettings.get(ctx)
        return s.sendNavigation && s.vectorMode
    }

    @JvmStatic
    fun onLinkState(state: VescLink.State) {
        if (state == VescLink.State.READY) {
            link?.sendNavCtrl(VescProtocol.hello())
            link?.let { sendPhoneBattery(it) }
            lastRouteAt = 0
            lastRouteKey = 0
        } else if (state != VescLink.State.CONNECTING && state != VescLink.State.SCANNING) {
            headUnitVisible = false
            VescVectorStream.onStoreEmpty()
        }
        onStreamModeChanged()
    }

    /** Called on the service's main thread for every NAV-CTRL notification. */
    @JvmStatic
    fun onNavNotification(raw: ByteArray) {
        VescProtocol.parseState(raw)?.let { state ->
            headUnitVisible = state.visible
            Logger.i(
                TAG,
                "head unit: live=${state.live} visible=${state.visible} " +
                    "vector=${state.vectorGround} chunk=${state.maxChunk}",
            )
            onStreamModeChanged()
            if (state.visible) {
                // The panel centres on the rider as soon as its navigator
                // screen becomes live. Hand it the freshest fix right away:
                // a map-only ride has no route to trigger the usual VIEW
                // cadence, and the head unit otherwise sits on "Waiting for
                // GPS" until the next location callback.
                currentLocation()?.let { loc -> link?.let { l -> sendView(l, loc, vectorActive()) } }
            }
            return
        }
        if (VescProtocol.isEmptyTiles(raw)) {
            lastRouteAt = 0
            lastRouteKey = 0
            VescVectorStream.onStoreEmpty()
            return
        }
        VescProtocol.parseDropped(raw)?.let { key ->
            VescVectorStream.onTileDropped(key)
            return
        }
        VescProtocol.parseTileHave(raw)?.let { have ->
            VescVectorStream.onTileHave(have)
            return
        }
        VescProtocol.parseZoom(raw)?.let { z ->
            val prev = zoom
            zoom = z.level.coerceIn(VescSettings.MIN_ZOOM, VescSettings.MAX_ZOOM)
            appContext?.let { VescSettings.get(it).zoom = zoom }
            Logger.i(TAG, "panel zoom -> $zoom (dir=${z.dir})")
            VescVectorStream.onZoom(zoom)
            if (!shouldStreamVector() && Map.isEngineCreated()) {
                when {
                    z.dir == 1 || (z.dir == 0 && zoom > prev) -> Map.zoomIn()
                    z.dir == 2 || (z.dir == 0 && zoom < prev) -> Map.zoomOut()
                }
            }
            return
        }
        VescProtocol.parseHeading(raw)?.let { autoHeading ->
            Logger.i(TAG, "panel heading -> ${if (autoHeading) "auto" else "north"}")
            if (Map.isEngineCreated()) {
                val want = if (autoHeading) {
                    LocationState.FOLLOW_AND_ROTATE
                } else {
                    LocationState.FOLLOW
                }
                for (i in 0 until 3) {
                    if (LocationState.getMode() == want) {
                        break
                    }
                    LocationState.nativeSwitchToNextMode()
                }
            }
            return
        }
        VescProtocol.parsePan(raw)?.let { (dx, dy) ->
            if (!shouldStreamVector()) {
                if (Map.isEngineCreated()) {
                    Map.onScroll(-dx.toDouble(), -dy.toDouble())
                }
                VescMapCapture.invalidateTiles()
            }
            return
        }
        VescProtocol.parseLookFull(raw)?.let { look ->
            VescVectorStream.onLook(look)
            if (!look.away && !shouldStreamVector() && Map.isEngineCreated()) {
                val mode = LocationState.getMode()
                if (mode == LocationState.NOT_FOLLOW || mode == LocationState.NOT_FOLLOW_NO_POSITION) {
                    LocationState.nativeSwitchToNextMode()
                }
            }
            if (!look.away) {
                // "Show me where I am" (screen entered, recentre pressed).
                // It is a question about the current position, not about the
                // route: answer it even when no route has been built.
                currentLocation()?.let { loc -> link?.let { l -> sendView(l, loc, vectorActive()) } }
            }
            return
        }
        VescProtocol.parseDestination(raw)?.let { dest ->
            Logger.i(TAG, "panel destination ${dest.lat},${dest.lon}")
            routeTo(dest)
            return
        }
        VescProtocol.parseSearch(raw)?.let { query ->
            Logger.i(TAG, "panel search: '$query'")
            runPanelSearch(query)
        }
    }

    @JvmStatic
    fun onNavigationStarted() {
        navigating = true
        lastViewAt = 0L
        lastGuideAt = 0L
        lastRouteAt = 0L
        lastRouteKey = 0L
        zoom = appContext?.let { VescSettings.get(it).zoom } ?: DEFAULT_ZOOM
        updateRideWakeLock()
        link?.let { l ->
            l.sendNavCtrl(VescProtocol.hello())
            if (l.isReady()) {
                maybeSendRoute(l, SystemClock.elapsedRealtime())
            }
        }
    }

    @JvmStatic
    fun onNavigationStopped() {
        navigating = false
        lastRouteKey = 0L
        updateRideWakeLock()
        // Zero points clear the line and the manoeuvre plate; the head unit
        // has no other way of learning that the ride is over.
        link?.sendRoute(DoubleArray(0))
    }

    /**
     * One fix, straight from NavigationService. [info] is the same snapshot the
     * phone's own navigation UI uses, so the panel cannot drift from it.
     */
    @JvmStatic
    fun onLocation(location: Location, info: RoutingInfo?) {
        lastLocation = location
        val l = link ?: return
        // Follow the controller rather than only the activity callbacks: with
        // the screen off the activity may be long gone, and a ride stopped from
        // the notification must clear the panel's line too.
        val isGuiding = RoutingController.get().isNavigating()
        if (!isGuiding && navigating) {
            onNavigationStopped()
        } else if (isGuiding && !navigating) {
            onNavigationStarted()
        }
        if (!l.isReady()) {
            return
        }
        val settings = appContext?.let { VescSettings.get(it) }
        if (settings != null && !settings.sendNavigation) {
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (isGuiding) {
            maybeSendRoute(l, now)

            if (info != null && now - lastGuideAt >= GUIDE_PERIOD_MS) {
                lastGuideAt = now
                l.sendNavCtrl(
                    VescProtocol.guide(
                        turn = turnOf(info),
                        distM = info.distToTurn.mDistance.toInt(),
                        remainingM = info.distToTarget.mDistance.toInt(),
                        remainingS = info.totalTimeInSeconds,
                        offRoute = false,
                    ),
                )
            }
        }

        val vectorActive = settings?.vectorMode == true
        // A route is not required to feed the panel: the navigator doubles as a
        // plain map, so the position goes out whenever the panel is visible.
        if (headUnitVisible && now - lastViewAt >= VIEW_PERIOD_MS) {
            sendView(l, location, vectorActive)
        }
    }

    private fun vectorActive(): Boolean = appContext?.let { VescSettings.get(it).vectorMode } == true

    /**
     * Best-known rider position even before the service's first location
     * callback: the map engine caches the last fix it saw.
     */
    private fun currentLocation(): Location? = lastLocation ?: try {
        appContext?.let { MwmApplication.from(it).locationHelper.savedLocation }
    } catch (_: Exception) {
        null
    }

    /** The position/heading/speed frame the panel centres its map on. */
    private fun sendView(l: VescLink, location: Location, vector: Boolean) {
        lastViewAt = SystemClock.elapsedRealtime()
        val bearing = if (location.hasBearing() && location.speed >= 1.5f) {
            location.bearing
        } else {
            VescVectorStream.compassHeadingDeg().toFloat()
        }
        l.sendNavCtrl(
            VescProtocol.view(
                lat = location.latitude,
                lon = location.longitude,
                zoom = zoom,
                headingDeg = ((bearing.toInt() % 360) + 360) % 360,
                speedCmS = (location.speed * 100f).toInt(),
            ),
        )
        if (vector) {
            VescVectorStream.onRiderPosition(location.latitude, location.longitude, zoom)
        }
    }

    @JvmStatic
    fun syncPlanningRoute(isPlanning: Boolean, isBuilt: Boolean, isNavigating: Boolean) {
        val l = link ?: return
        if (!l.isReady()) {
            return
        }
        if ((isPlanning && isBuilt) || isNavigating) {
            if (isPlanning) {
                planningRouteSent = true
            }
            maybeSendRoute(l, SystemClock.elapsedRealtime())
        } else if (!isPlanning && !isNavigating && planningRouteSent) {
            planningRouteSent = false
            lastRouteKey = 0L
            l.sendRoute(DoubleArray(0))
        }
    }

    private fun maybeSendRoute(l: VescLink, now: Long) {
        if (now - lastRouteAt < ROUTE_CHECK_MS) {
            return
        }
        lastRouteAt = now
        val flat = try {
            Framework.nativeGetRoutePolyline()
        } catch (e: Exception) {
            Logger.w(TAG, "route polyline unavailable", e)
            null
        }
        if (flat == null || flat.size < 4) {
            // The route may still be building (or was just started): look again
            // shortly instead of waiting for the next five-second slot.
            lastRouteAt = now - ROUTE_CHECK_MS + ROUTE_RETRY_MS
            return
        }
        val key = fingerprint(flat)
        if (key == lastRouteKey) {
            return
        }
        lastRouteKey = key
        Logger.i(TAG, "route: ${flat.size / 2} points")
        l.sendRoute(flat) { ok ->
            if (!ok) {
                // A refused or timed-out route is retried on the next pass; the
                // panel keeps whatever line it already had meanwhile.
                lastRouteKey = 0
            }
        }
    }

    private fun fingerprint(flat: DoubleArray): Long {
        var h = 1125899906842597L
        h = 31 * h + flat.size
        h = 31 * h + flat[0].toRawBits()
        h = 31 * h + flat[1].toRawBits()
        val mid = (flat.size / 4) * 2
        h = 31 * h + flat[mid].toRawBits()
        h = 31 * h + flat[mid + 1].toRawBits()
        h = 31 * h + flat[flat.size - 2].toRawBits()
        h = 31 * h + flat[flat.size - 1].toRawBits()
        return h
    }

    /** The panel has nine turn icons; a roundabout is "bear right, stay on". */
    private fun turnOf(info: RoutingInfo): Int = when (info.carDirection) {
        CarDirection.NoTurn,
        CarDirection.GoStraight,
        CarDirection.StartAtEndOfStreet,
        -> VescProtocol.TURN_STRAIGHT

        CarDirection.TurnSlightLeft -> VescProtocol.TURN_SLIGHT_LEFT

        CarDirection.TurnSlightRight -> VescProtocol.TURN_SLIGHT_RIGHT

        CarDirection.TurnLeft -> VescProtocol.TURN_LEFT

        CarDirection.TurnRight -> VescProtocol.TURN_RIGHT

        CarDirection.TurnSharpLeft -> VescProtocol.TURN_SHARP_LEFT

        CarDirection.TurnSharpRight -> VescProtocol.TURN_SHARP_RIGHT

        CarDirection.UTurnLeft, CarDirection.UTurnRight -> VescProtocol.TURN_UTURN

        CarDirection.ReachedYourDestination -> VescProtocol.TURN_ARRIVE

        CarDirection.EnterRoundAbout,
        CarDirection.StayOnRoundAbout,
        -> VescProtocol.TURN_SLIGHT_RIGHT

        CarDirection.LeaveRoundAbout -> VescProtocol.TURN_RIGHT

        CarDirection.ExitHighwayToLeft -> VescProtocol.TURN_LEFT

        CarDirection.ExitHighwayToRight -> VescProtocol.TURN_RIGHT
    }

    // ---- a search typed on the panel ----

    private fun runPanelSearch(query: String) {
        val ctx = appContext ?: return
        val q = query.trim()
        if (q.isEmpty()) {
            link?.sendFound(emptyList())
            return
        }
        if (!searchListenerAttached) {
            SearchEngine.INSTANCE.addListener(searchListener)
            searchListenerAttached = true
        }
        val ts = SystemClock.uptimeMillis()
        activeSearchTs = ts
        activeSearchHits = emptyList()
        val loc = (ctx.applicationContext as? MwmApplication)?.locationHelper?.savedLocation
        val hasLoc = loc != null
        val lat = loc?.latitude ?: 0.0
        val lon = loc?.longitude ?: 0.0
        val started = SearchEngine.INSTANCE.search(ctx, q, false, ts, hasLoc, lat, lon)
        if (!started) {
            Logger.w(TAG, "SearchEngine.search refused '$q'")
            link?.sendFound(emptyList())
        }
    }

    // ---- a destination picked on the panel ----

    private fun routeTo(dest: VescProtocol.NavDestination) {
        val context = appContext ?: return
        val app = MwmApplication.from(context)
        val start = app.locationHelper.myPosition ?: app.locationHelper.savedLocation?.let { loc ->
            MapObject.createMapObject(MapObject.MY_POSITION, "", "", loc.latitude, loc.longitude)
        }
        val end = MapObject.createMapObject(MapObject.API_POINT, "", "", dest.lat, dest.lon)
        val controller = RoutingController.get()
        if (controller.isNavigating) {
            controller.cancel()
        }
        Logger.i(TAG, "routeTo(${dest.lat}, ${dest.lon}) start=${start != null}")
        controller.prepare(start, end)
        // The panel has no "Start" button, so begin guiding as soon as the
        // route is built — but never force it onto a route that failed.
        waitForBuildAndStart(controller, 40)
    }

    private fun waitForBuildAndStart(controller: RoutingController, attemptsLeft: Int) {
        main.postDelayed({
            when (controller.buildState) {
                RoutingController.BuildState.BUILT -> {
                    if (controller.isPlanning) {
                        controller.start()
                    }
                    link?.let { l ->
                        if (l.isReady()) {
                            lastRouteAt = 0L
                            lastRouteKey = 0L
                            maybeSendRoute(l, SystemClock.elapsedRealtime())
                        }
                    }
                }

                RoutingController.BuildState.ERROR -> Logger.w(TAG, "route to panel destination failed")

                else -> if (attemptsLeft > 0) {
                    waitForBuildAndStart(controller, attemptsLeft - 1)
                } else {
                    Logger.w(TAG, "route to panel destination timed out")
                }
            }
        }, 500)
    }
}
