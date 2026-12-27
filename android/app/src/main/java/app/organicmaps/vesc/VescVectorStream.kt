package app.organicmaps.vesc

import android.Manifest
import android.content.pm.PackageManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import androidx.core.content.ContextCompat
import app.organicmaps.MwmApplication
import app.organicmaps.sdk.Framework
import app.organicmaps.sdk.Map
import app.organicmaps.sdk.routing.RoutingController
import app.organicmaps.sdk.util.log.Logger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.tan

/**
 * Streams NVT1 binary vector tiles extracted directly from Organic Maps' local
 * offline `.mwm` maps over BLE (`OP_TILE_BEGIN` fmt=2).
 *
 * Unlike JPEG picture streaming, each tile (~1-4 KB) is sent only ONCE and
 * cached in the ESP32-P4's 96-slot PSRAM store. The head unit then rotates,
 * pans, zooms and dead-reckons the map locally at full frame rate, while the
 * phone sends only tiny GPS VIEW packets — even with the phone screen off.
 */
object VescVectorStream {
    private const val TAG = "VescVectorStream"
    private const val RETRY_DELAY_MS = 250L
    private const val CAMERA_SYNC_MS = 250L
    private const val PANEL_ZOOM_HOLD_MS = 2_500L

    private val main = Handler(Looper.getMainLooper())
    private var workerThread: HandlerThread? = null
    private var worker: Handler? = null

    private val sentTiles = HashSet<VescProtocol.TileKey>()
    private val probedTiles = HashSet<VescProtocol.TileKey>()
    private var running = false
    private var inFlight = false
    private var probeInFlight = false
    private val probeTimeoutTask = Runnable {
        if (probeInFlight) {
            probeInFlight = false
            schedulePump(0)
        }
    }
    private var hasCenter = false
    private var riderLat = 0.0
    private var riderLon = 0.0
    private var lastCamLat = Double.NaN
    private var lastCamLon = Double.NaN
    private var lastCamZoom = -1
    private var lastCamHeading = -1
    private var panelZoomAt = 0L
    private var lookAway = false
    private var lookLat = 0.0
    private var lookLon = 0.0
    private var zoom = VescSettings.DEFAULT_ZOOM

    private val pumpTask = Runnable { pump() }
    private val cameraSyncTask = object : Runnable {
        override fun run() {
            if (!running) {
                return
            }
            syncPhoneCameraAndRoute()
            main.postDelayed(this, CAMERA_SYNC_MS)
        }
    }

    @JvmStatic
    fun updateState() {
        main.post {
            val want = VescNavFeed.shouldStreamVector()
            if (want && !running) {
                start()
            } else if (!want && running) {
                stop()
            } else if (want) {
                schedulePump(0)
            }
        }
    }

    @JvmStatic
    fun onRiderPosition(lat: Double, lon: Double, z: Int) {
        main.post {
            riderLat = lat
            riderLon = lon
            zoom = z.coerceIn(VescSettings.MIN_ZOOM, VescSettings.MAX_ZOOM)
            hasCenter = true
            if (running && !lookAway) {
                schedulePump(0)
            }
        }
    }

    @JvmStatic
    fun onZoom(z: Int) {
        main.post {
            zoom = z.coerceIn(VescSettings.MIN_ZOOM, VescSettings.MAX_ZOOM)
            lastCamZoom = zoom
            panelZoomAt = android.os.SystemClock.elapsedRealtime()
            if (running) {
                schedulePump(0)
            }
        }
    }

    /** Current phone compass heading in degrees [0..359], or 0 if unavailable. */
    @JvmStatic
    fun compassHeadingDeg(): Int {
        return try {
            val ctx = VescNavFeed.appContextOrNull() ?: return 0
            val northRad = MwmApplication.from(ctx).sensorHelper.savedNorth
            if (northRad.isNaN()) return 0
            (((Math.toDegrees(northRad) % 360.0) + 360.0) % 360.0).toInt()
        } catch (_: Exception) {
            0
        }
    }

    /** Returns the phone's live zoom unless the panel's +/- buttons were just pressed. */
    @JvmStatic
    fun effectiveZoom(fallback: Int): Int {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - panelZoomAt < PANEL_ZOOM_HOLD_MS) {
            return zoom
        }
        return try {
            if (Map.isEngineCreated()) {
                Framework.nativeGetDrawScale().coerceIn(VescSettings.MIN_ZOOM, VescSettings.MAX_ZOOM)
            } else {
                fallback
            }
        } catch (_: Exception) {
            fallback
        }
    }

    @JvmStatic
    fun onLook(look: VescProtocol.NavLook) {
        main.post {
            lookAway = look.away
            if (look.away) {
                lookLat = look.lat
                lookLon = look.lon
                hasCenter = true
            } else if (!running) {
                // "Back on the rider" is also "fill the map for here": the
                // panel asks for the current position on entering the screen
                // and on recentre, with or without a route. Start the stream
                // instead of waiting for a route to appear.
                updateState()
            }
            if (running) {
                schedulePump(0)
            }
        }
    }

    @JvmStatic
    fun onTileDropped(key: VescProtocol.TileKey) {
        main.post {
            if (sentTiles.remove(key) && running) {
                schedulePump(0)
            }
        }
    }

    @JvmStatic
    fun onStoreEmpty() {
        main.post {
            sentTiles.clear()
            probedTiles.clear()
            if (running) {
                schedulePump(0)
            }
        }
    }

    @JvmStatic
    fun onTileHave(have: VescProtocol.TileHave) {
        main.post {
            main.removeCallbacks(probeTimeoutTask)
            probeInFlight = false
            val n = 1 shl have.z
            var hits = 0
            for (dy in 0 until have.h) {
                val ty = have.y0 + dy
                if (ty < 0 || ty >= n) continue
                for (dx in 0 until have.w) {
                    val tx = ((have.x0 + dx) % n + n) % n
                    val bit = dy * have.w + dx
                    if (bit < 64 && ((have.mask ushr bit) and 1L) != 0L) {
                        sentTiles.add(VescProtocol.TileKey(have.z, tx, ty))
                        hits++
                    }
                }
            }
            if (hits > 0) {
                Logger.i(TAG, "head unit SD/RAM cache already has $hits/${have.w * have.h} tiles at z${have.z}")
            }
            if (running) {
                schedulePump(0)
            }
        }
    }

    private fun start() {
        running = true
        inFlight = false
        val t = workerThread ?: HandlerThread("vesc-vector").also {
            it.start()
            workerThread = it
            worker = Handler(it.looper)
        }
        if (worker == null) {
            worker = Handler(t.looper)
        }
        Logger.i(TAG, "vector tile stream started (cached=${sentTiles.size})")
        // The head unit asked for the map (its navigator screen went live, or
        // it asked to recentre). Hold the CPU up so tiles and VIEWs keep
        // flowing with the phone in a pocket; stop() releases it as soon as
        // the panel stops looking, the link drops or the stream ends.
        VescNavFeed.appContextOrNull()?.let { VescLinkService.setStreamActive(it, true) }
        ensureOrganicMapsCore()
        seedCenterFromMapIfNeeded()
        main.removeCallbacks(cameraSyncTask)
        main.postDelayed(cameraSyncTask, CAMERA_SYNC_MS)
        schedulePump(0)
    }

    private fun stop() {
        running = false
        inFlight = false
        probeInFlight = false
        main.removeCallbacks(pumpTask)
        main.removeCallbacks(probeTimeoutTask)
        main.removeCallbacks(cameraSyncTask)
        sentTiles.clear()
        probedTiles.clear()
        lastCamLat = Double.NaN
        lastCamLon = Double.NaN
        lastCamZoom = -1
        lastCamHeading = -1
        Logger.i(TAG, "vector tile stream stopped")
        VescNavFeed.appContextOrNull()?.let { VescLinkService.setStreamActive(it, false) }
    }

    /**
     * Keep the display independent (it owns its own pan/zoom), while syncing:
     *   - route polyline (both planning preview and active navigation),
     *   - current GPS position and live compass heading.
     */
    private fun syncPhoneCameraAndRoute() {
        val link = VescNavFeed.activeLink() ?: return
        if (!link.isReady() || !Map.isEngineCreated()) {
            return
        }
        val rc = RoutingController.get()
        VescNavFeed.syncPlanningRoute(rc.isPlanning, rc.isBuilt, rc.isNavigating)

        val gps = try {
            VescNavFeed.appContextOrNull()?.let { MwmApplication.from(it).locationHelper.savedLocation }
        } catch (_: Exception) {
            null
        } ?: return

        val heading = if (gps.hasBearing() && gps.speed >= 1.5f) {
            ((gps.bearing.toInt() % 360) + 360) % 360
        } else {
            compassHeadingDeg()
        }
        val headingDiff = if (lastCamHeading < 0) {
            180
        } else {
            val d = abs(heading - lastCamHeading)
            minOf(d, 360 - d)
        }
        val moved = lastCamLat.isNaN() ||
            abs(gps.latitude - lastCamLat) > 0.00003 ||
            abs(gps.longitude - lastCamLon) > 0.00003 ||
            headingDiff >= 6
        if (!moved) {
            return
        }
        lastCamLat = gps.latitude
        lastCamLon = gps.longitude
        lastCamHeading = heading
        riderLat = gps.latitude
        riderLon = gps.longitude
        hasCenter = true
        link.sendNavCtrl(
            VescProtocol.view(
                lat = riderLat,
                lon = riderLon,
                zoom = zoom,
                headingDeg = heading,
                speedCmS = (gps.speed * 100f).toInt(),
            ),
        )
        if (!lookAway) {
            schedulePump(0)
        }
    }

    private fun ensureOrganicMapsCore() {
        try {
            val ctx = VescNavFeed.appContextOrNull() ?: return
            val app = MwmApplication.from(ctx)
            if (!Map.isEngineCreated()) {
                app.initOrganicMaps()
            }
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                app.locationHelper.start()
            }
        } catch (e: Exception) {
            Logger.w(TAG, "core init check failed", e)
        }
    }

    private fun seedCenterFromMapIfNeeded() {
        if (hasCenter) {
            return
        }
        try {
            val ll = Framework.nativeGetScreenRectCenter()
            if (ll != null && ll.size >= 2 && (ll[0] != 0.0 || ll[1] != 0.0)) {
                riderLat = ll[0]
                riderLon = ll[1]
                hasCenter = true
                // Push an initial VIEW so the head unit knows where to compose.
                VescNavFeed.activeLink()?.sendNavCtrl(
                    VescProtocol.view(riderLat, riderLon, zoom, 0, 0),
                )
            }
        } catch (_: Exception) {
        }
    }

    private fun schedulePump(delayMs: Long) {
        main.removeCallbacks(pumpTask)
        if (running && !inFlight) {
            main.postDelayed(pumpTask, delayMs)
        }
    }

    private fun pump() {
        if (!running || inFlight || probeInFlight) {
            return
        }
        val link = VescNavFeed.activeLink()
        if (link == null || !link.isReady() || !VescNavFeed.shouldStreamVector()) {
            stop()
            return
        }
        if (!hasCenter) {
            seedCenterFromMapIfNeeded()
            if (!hasCenter) {
                schedulePump(500L)
                return
            }
        }

        val lat = if (lookAway) lookLat else riderLat
        val lon = if (lookAway) lookLon else riderLon

        // Before uploading tiles over BLE, ask the head unit in one 12-byte
        // OP_TILE_CHECK which tiles in the 5x5 view are already cached on its
        // SD card / RAM. Backwards-compatible: older firmware ignores it and
        // probeTimeoutTask resumes normal streaming after 350 ms.
        if (maybeProbeGrid(link, lat, lon, zoom, 2)) {
            return
        }
        val cz = (zoom - 2).coerceAtLeast(11)
        if (cz < zoom && maybeProbeGrid(link, lat, lon, cz, 1)) {
            return
        }

        val next = nextMissingTile(lat, lon, zoom) ?: return

        inFlight = true
        val w = worker ?: run {
            inFlight = false
            return
        }
        w.post {
            val bytes = try {
                Framework.nativeBuildVectorTile(next.z, next.x, next.y)
            } catch (e: Exception) {
                Logger.w(TAG, "nativeBuildVectorTile(${next.z}/${next.x}/${next.y}) failed", e)
                null
            }
            main.post {
                if (!running) {
                    inFlight = false
                    return@post
                }
                if (bytes == null || bytes.isEmpty()) {
                    inFlight = false
                    schedulePump(RETRY_DELAY_MS)
                    return@post
                }
                link.sendTile(VescProtocol.TILE_FMT_VECTOR, next.z, next.x, next.y, bytes) { ok ->
                    inFlight = false
                    if (ok) {
                        sentTiles.add(next)
                        schedulePump(0)
                    } else if (running) {
                        schedulePump(RETRY_DELAY_MS)
                    }
                }
            }
        }
    }

    private fun maybeProbeGrid(link: VescLink, lat: Double, lon: Double, z: Int, radius: Int): Boolean {
        val (cx, cy) = latLonToTile(lat, lon, z)
        val n = 1 shl z
        val w = radius * 2 + 1
        val h = radius * 2 + 1
        val x0 = ((cx - radius) % n + n) % n
        val y0 = (cy - radius).coerceIn(0, (n - h).coerceAtLeast(0))
        var anyUnprobed = false
        for (dy in 0 until h) {
            val ty = y0 + dy
            if (ty < 0 || ty >= n) continue
            for (dx in 0 until w) {
                val tx = (x0 + dx) % n
                val key = VescProtocol.TileKey(z, tx, ty)
                if (key !in sentTiles && key !in probedTiles) {
                    anyUnprobed = true
                    probedTiles.add(key)
                }
            }
        }
        if (!anyUnprobed) {
            return false
        }
        probeInFlight = true
        link.sendNavCtrl(VescProtocol.tileCheck(z, x0, y0, w, h))
        main.removeCallbacks(probeTimeoutTask)
        main.postDelayed(probeTimeoutTask, 350L)
        return true
    }

    private fun nextMissingTile(lat: Double, lon: Double, z: Int): VescProtocol.TileKey? {
        // Detail layer: 5x5 around center, spiral/distance sorted so the visible
        // center fills first (inner 3x3 covers most of 800x480, 5x5 covers rotation).
        val (cx, cy) = latLonToTile(lat, lon, z)
        val n = 1 shl z
        val candidates = ArrayList<Pair<Int, VescProtocol.TileKey>>(25)
        for (dy in -2..2) {
            val ty = cy + dy
            if (ty < 0 || ty >= n) continue
            for (dx in -2..2) {
                val tx = ((cx + dx) % n + n) % n
                val key = VescProtocol.TileKey(z, tx, ty)
                if (key !in sentTiles) {
                    candidates.add((dx * dx + dy * dy) to key)
                }
            }
        }
        candidates.sortBy { it.first }
        if (candidates.isNotEmpty()) {
            return candidates[0].second
        }

        // Coarse fallback layer (z - 2) so zooming or fast panning has ground underneath.
        val cz = (z - 2).coerceAtLeast(11)
        if (cz < z) {
            val (ccx, ccy) = latLonToTile(lat, lon, cz)
            val cn = 1 shl cz
            for (dy in -1..1) {
                val ty = ccy + dy
                if (ty < 0 || ty >= cn) continue
                for (dx in -1..1) {
                    val tx = ((ccx + dx) % cn + cn) % cn
                    val key = VescProtocol.TileKey(cz, tx, ty)
                    if (key !in sentTiles) {
                        return key
                    }
                }
            }
        }
        return null
    }

    private fun latLonToTile(lat: Double, lon: Double, z: Int): Pair<Int, Int> {
        val clampedLat = lat.coerceIn(-85.05112878, 85.05112878)
        val n = (1 shl z).toDouble()
        val x = floor((lon + 180.0) / 360.0 * n).toInt().coerceIn(0, (1 shl z) - 1)
        val rad = clampedLat * PI / 180.0
        val y = floor((1.0 - ln(tan(rad) + 1.0 / cos(rad)) / PI) / 2.0 * n)
            .toInt()
            .coerceIn(0, (1 shl z) - 1)
        return x to y
    }
}
