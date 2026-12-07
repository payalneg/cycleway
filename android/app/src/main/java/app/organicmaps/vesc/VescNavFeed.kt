package app.organicmaps.vesc

import android.content.Context
import android.location.Location
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import app.organicmaps.MwmApplication
import app.organicmaps.sdk.Framework
import app.organicmaps.sdk.bookmarks.data.MapObject
import app.organicmaps.sdk.routing.CarDirection
import app.organicmaps.sdk.routing.RoutingController
import app.organicmaps.sdk.routing.RoutingInfo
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
    private var lastBearing = 0f

    private var lastViewAt = 0L
    private var lastGuideAt = 0L
    private var lastRouteAt = 0L
    private var lastRouteKey = 0L

    @JvmStatic
    fun attach(context: Context, link: VescLink) {
        appContext = context.applicationContext
        this.link = link
        zoom = VescSettings.get(context).zoom
    }

    @JvmStatic
    fun detach() {
        link = null
        appContext = null
        navigating = false
        headUnitVisible = false
    }

    @JvmStatic
    fun onLinkState(state: VescLink.State) {
        if (state == VescLink.State.READY) {
            link?.sendNavCtrl(VescProtocol.hello())
            if (navigating) {
                lastRouteAt = 0
                lastRouteKey = 0
            }
        } else if (state != VescLink.State.CONNECTING && state != VescLink.State.SCANNING) {
            headUnitVisible = false
        }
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
            return
        }
        VescProtocol.parseZoom(raw)?.let { level ->
            zoom = level.coerceIn(VescSettings.MIN_ZOOM, VescSettings.MAX_ZOOM)
            appContext?.let { VescSettings.get(it).zoom = zoom }
            Logger.i(TAG, "panel zoom -> $zoom")
            return
        }
        VescProtocol.parseDestination(raw)?.let { dest ->
            Logger.i(TAG, "panel destination ${dest.lat},${dest.lon}")
            routeTo(dest)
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
        appContext?.let { VescLinkService.setRideActive(it, true) }
        link?.sendNavCtrl(VescProtocol.hello())
    }

    @JvmStatic
    fun onNavigationStopped() {
        navigating = false
        lastRouteKey = 0L
        appContext?.let { VescLinkService.setRideActive(it, false) }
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
        val l = link ?: return
        // Follow the controller rather than only the activity callbacks: with
        // the screen off the activity may be long gone, and a ride stopped from
        // the notification must clear the panel's line too.
        if (!RoutingController.get().isNavigating()) {
            if (navigating) {
                onNavigationStopped()
            }
            return
        }
        if (!navigating) {
            onNavigationStarted()
        }
        if (!l.isReady()) {
            return
        }
        appContext?.let {
            if (!VescSettings.get(it).sendNavigation) {
                return
            }
        }
        val now = SystemClock.elapsedRealtime()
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

        if (headUnitVisible && now - lastViewAt >= VIEW_PERIOD_MS) {
            lastViewAt = now
            val bearing = if (location.hasBearing()) location.bearing else lastBearing
            lastBearing = bearing
            l.sendNavCtrl(
                VescProtocol.view(
                    lat = location.latitude,
                    lon = location.longitude,
                    zoom = zoom,
                    headingDeg = bearing.toInt(),
                    speedCmS = (location.speed * 100f).toInt(),
                ),
            )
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

    // ---- a destination picked on the panel ----

    private fun routeTo(dest: VescProtocol.NavDestination) {
        val context = appContext ?: return
        val app = MwmApplication.from(context)
        val start = app.locationHelper.myPosition
        val end = MapObject.createMapObject(MapObject.API_POINT, "", "", dest.lat, dest.lon)
        val controller = RoutingController.get()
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
