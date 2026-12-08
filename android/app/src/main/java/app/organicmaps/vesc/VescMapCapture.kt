package app.organicmaps.vesc

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import app.organicmaps.MwmApplication
import app.organicmaps.sdk.Framework
import app.organicmaps.sdk.Map
import app.organicmaps.sdk.display.DisplayType
import app.organicmaps.sdk.routing.RoutingController
import app.organicmaps.sdk.util.log.Logger
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.nio.ByteBuffer

/**
 * Streams Organic Maps' rendered map to the ESP32-P4 head unit as whole
 * 400x240 baseline YUV420 JPEG frames over burst BLE (exact 2x hardware PPA
 * upscale to 800x480, ~7 ms decode+scale on ESP32-P4, ~300 ms per frame).
 *
 * Two capture modes, switched automatically:
 *   1. Phone screen ON (MwmActivity visible): PixelCopy from live MapView.
 *   2. Phone screen OFF / app in background: offscreen 400x240 ImageReader
 *      attached directly to DrapeEngine (auto-wakes Organic Maps core + GPS).
 */
object VescMapCapture {
    private const val TAG = "VescMapCapture"

    // 400x240 = exact 1/2 of 800x480 panel, both axes multiples of 16.
    private const val FRAME_W = 400
    private const val FRAME_H = 240
    private const val OFFSCREEN_DPI = 140
    private const val JPEG_QUALITY = 45
    private const val PERIOD_MS = 100L

    private val main = Handler(Looper.getMainLooper())
    private var workerThread: HandlerThread? = null
    private var worker: Handler? = null

    private var appContext: Context? = null
    private var activityRef: WeakReference<Activity>? = null
    private var surfaceRef: WeakReference<SurfaceView>? = null
    private var activityForeground = false

    // Foreground PixelCopy state.
    private var fgBitmap: Bitmap? = null
    private var fgRunning = false
    private var copyInFlight = false
    private var useWindowCopy = true
    private var useFullSurfaceCopy = false
    private var lastHash = 0L

    // Background / screen-off Drape ImageReader state.
    private var offscreenMap: Map? = null
    private var imageReader: ImageReader? = null
    private var offscreenBitmap: Bitmap? = null
    private var rowScratch: ByteArray? = null
    private var offscreenActive = false
    private var lastOffscreenSentAt = 0L

    @JvmStatic
    fun init(context: Context) {
        appContext = context.applicationContext
    }

    @JvmStatic
    fun invalidateTiles() {
        lastHash = 0L
    }

    @JvmStatic
    fun onActivityStart(context: Context) {
        appContext = context.applicationContext
        if (context is Activity) {
            activityRef = WeakReference(context)
        }
        activityForeground = true
        stopOffscreen()
    }

    @JvmStatic
    fun attach(view: View?) {
        val sv = findSurfaceView(view)
        if (sv == null) {
            Logger.w(TAG, "attach: no SurfaceView found under ${view?.javaClass?.simpleName}")
            return
        }
        appContext = sv.context.applicationContext
        activityForeground = true
        stopOffscreen()
        surfaceRef = WeakReference(sv)
        lastHash = 0L
        Logger.i(TAG, "attached SurfaceView ${sv.javaClass.simpleName} (${sv.width}x${sv.height})")
        updateState()
    }

    @JvmStatic
    fun detach() {
        surfaceRef = null
        stopFgLoop()
    }

    @JvmStatic
    fun onActivityStop() {
        activityForeground = false
        activityRef = null
        stopFgLoop()
        main.postDelayed({ updateState() }, 150L)
    }

    @JvmStatic
    fun updateState() {
        val wantStream = VescNavFeed.shouldStreamPicture()
        if (!wantStream) {
            stopFgLoop()
            stopOffscreen()
            return
        }
        if (activityForeground && surfaceRef?.get() != null) {
            stopOffscreen()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !fgRunning) {
                startFgLoop()
            }
        } else if (!activityForeground) {
            stopFgLoop()
            if (!offscreenActive) {
                startOffscreen()
            }
        }
    }

    private fun ensureWorker(): Handler {
        val existing = worker
        if (existing != null) {
            return existing
        }
        val t = HandlerThread("vesc-map-capture").apply { start() }
        workerThread = t
        val h = Handler(t.looper)
        worker = h
        return h
    }

    // ---- Background / screen-off Drape -> ImageReader -> JPEG ----

    private fun startOffscreen() {
        if (offscreenActive || activityForeground) {
            return
        }
        val ctx = appContext ?: return
        val app = ctx.applicationContext as? MwmApplication ?: return
        val w = ensureWorker()
        try {
            if (!Map.isEngineCreated()) {
                Logger.i(TAG, "waking Organic Maps core for head unit")
                app.initOrganicMaps()
            }
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                app.locationHelper.start()
            }
            val reader = ImageReader.newInstance(FRAME_W, FRAME_H, PixelFormat.RGBA_8888, 2)
            reader.setOnImageAvailableListener({ r -> onOffscreenImage(r) }, w)
            val map = Map(DisplayType.Car)
            map.setLocationHelper(app.locationHelper)
            val rect = Rect(0, 0, FRAME_W, FRAME_H)
            map.onStart()
            map.onSurfaceCreated(ctx, reader.surface, rect, OFFSCREEN_DPI)
            map.onSurfaceChanged(ctx, reader.surface, rect, true)
            map.updateMyPositionRoutingOffset(0)
            map.onResume()
            Framework.nativeSetVisibleRect(0, 0, FRAME_W, FRAME_H)
            imageReader = reader
            offscreenMap = map
            offscreenActive = true
            lastHash = 0L
            lastOffscreenSentAt = 0L
            VescLinkService.setStreamActive(ctx, true)
            Logger.i(TAG, "started offscreen Drape JPEG stream (${FRAME_W}x$FRAME_H)")
        } catch (e: Exception) {
            Logger.w(TAG, "failed to start offscreen Drape stream", e)
            stopOffscreen()
        }
    }

    private fun stopOffscreen() {
        if (!offscreenActive && offscreenMap == null && imageReader == null) {
            return
        }
        offscreenActive = false
        try {
            offscreenMap?.let { map ->
                map.onPause()
                map.onSurfaceDestroyed(false)
                map.onStop()
            }
        } catch (e: Exception) {
            Logger.w(TAG, "error stopping offscreen map", e)
        }
        offscreenMap = null
        try {
            imageReader?.setOnImageAvailableListener(null, null)
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null
        appContext?.let { VescLinkService.setStreamActive(it, false) }
        Logger.i(TAG, "stopped offscreen Drape JPEG stream")
    }

    private fun onOffscreenImage(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return

        try {
            if (!offscreenActive) {
                return
            }
            val now = SystemClock.elapsedRealtime()
            if (now - lastOffscreenSentAt < PERIOD_MS) {
                return
            }
            val link = VescNavFeed.activeLink()
            if (link == null || link.isTransferBusy() || !VescNavFeed.shouldStreamPicture()) {
                return
            }
            val plane = image.planes[0]
            val bmp = offscreenBitmap ?: Bitmap.createBitmap(FRAME_W, FRAME_H, Bitmap.Config.ARGB_8888).also {
                offscreenBitmap = it
            }
            copyRgbaToBitmap(plane.buffer, plane.pixelStride, plane.rowStride, bmp)
            val hash = sampleHash(bmp)
            if (hash == lastHash) {
                return
            }
            val baos = ByteArrayOutputStream(16 * 1024)
            bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, baos)
            val jpeg = baos.toByteArray()
            lastOffscreenSentAt = now
            main.post {
                if (!offscreenActive || !VescNavFeed.shouldStreamPicture()) {
                    return@post
                }
                val l = VescNavFeed.activeLink() ?: return@post
                if (l.isTransferBusy()) {
                    return@post
                }
                l.sendFrame(FRAME_W, FRAME_H, jpeg) { ok ->
                    if (ok) {
                        lastHash = hash
                    }
                }
            }
        } catch (e: Exception) {
            Logger.w(TAG, "offscreen frame encode failed", e)
        } finally {
            image.close()
        }
    }

    private fun copyRgbaToBitmap(buf: ByteBuffer, pixelStride: Int, rowStride: Int, dst: Bitmap) {
        buf.rewind()
        val expectedRowBytes = FRAME_W * 4
        if (pixelStride == 4 && rowStride == expectedRowBytes) {
            dst.copyPixelsFromBuffer(buf)
            return
        }
        val packed = rowScratch?.takeIf { it.size == expectedRowBytes * FRAME_H }
            ?: ByteArray(expectedRowBytes * FRAME_H).also { rowScratch = it }
        for (y in 0 until FRAME_H) {
            buf.position(y * rowStride)
            buf.get(packed, y * expectedRowBytes, expectedRowBytes)
        }
        dst.copyPixelsFromBuffer(ByteBuffer.wrap(packed))
    }

    // ---- Foreground PixelCopy -> JPEG ----

    private fun startFgLoop() {
        if (fgRunning) {
            return
        }
        fgRunning = true
        ensureWorker()
        Logger.i(TAG, "starting foreground JPEG map stream (${FRAME_W}x$FRAME_H)")
        main.removeCallbacks(tick)
        main.postDelayed(tick, 120L)
    }

    private fun stopFgLoop() {
        if (!fgRunning) {
            return
        }
        fgRunning = false
        main.removeCallbacks(tick)
        Logger.i(TAG, "stopped foreground JPEG map stream")
    }

    private val tick = Runnable {
        if (!fgRunning) {
            return@Runnable
        }
        captureOnce()
    }

    private fun scheduleNext(delayMs: Long = PERIOD_MS) {
        if (!fgRunning) {
            return
        }
        main.removeCallbacks(tick)
        main.postDelayed(tick, delayMs)
    }

    private fun captureOnce() {
        if (copyInFlight) {
            scheduleNext()
            return
        }
        val link = VescNavFeed.activeLink()
        if (link == null || !VescNavFeed.shouldStreamPicture()) {
            stopFgLoop()
            return
        }
        if (link.isTransferBusy()) {
            scheduleNext(50L)
            return
        }
        val sv = surfaceRef?.get()
        val act = activityRef?.get()
        val win = if (useWindowCopy && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && act != null && !act.isFinishing) {
            act.window
        } else {
            null
        }
        val decor = win?.decorView
        val canWindow = win != null && decor != null && decor.width > 0 && decor.height > 0
        if (!canWindow && (sv == null || !sv.holder.surface.isValid || sv.width <= 0 || sv.height <= 0)) {
            scheduleNext()
            return
        }
        val w = ensureWorker()
        val bmp = fgBitmap ?: Bitmap.createBitmap(FRAME_W, FRAME_H, Bitmap.Config.ARGB_8888).also {
            fgBitmap = it
        }
        val srcW = if (canWindow) decor!!.width else sv!!.width
        val srcH = if (canWindow) decor!!.height else sv!!.height
        val srcRect = if (useFullSurfaceCopy) null else computeCenterCrop(srcW, srcH)
        copyInFlight = true
        try {
            val onCopyResult = PixelCopy.OnPixelCopyFinishedListener { result ->
                if (result != PixelCopy.SUCCESS) {
                    copyInFlight = false
                    if (canWindow) {
                        useWindowCopy = false
                        Logger.w(TAG, "PixelCopy(window) failed ($result), falling back to SurfaceView")
                    } else if (!useFullSurfaceCopy) {
                        useFullSurfaceCopy = true
                        Logger.w(TAG, "PixelCopy with srcRect failed ($result), falling back to full surface")
                    }
                    main.post { scheduleNext() }
                    return@OnPixelCopyFinishedListener
                }
                val hash = sampleHash(bmp)
                if (hash == lastHash) {
                    copyInFlight = false
                    main.post { scheduleNext() }
                    return@OnPixelCopyFinishedListener
                }
                val baos = ByteArrayOutputStream(16 * 1024)
                bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, baos)
                val jpeg = baos.toByteArray()
                main.post {
                    copyInFlight = false
                    if (!fgRunning || !VescNavFeed.shouldStreamPicture()) {
                        return@post
                    }
                    val l = VescNavFeed.activeLink()
                    if (l == null || l.isTransferBusy()) {
                        scheduleNext(50L)
                        return@post
                    }
                    l.sendFrame(FRAME_W, FRAME_H, jpeg) { ok ->
                        if (ok) {
                            lastHash = hash
                        }
                        scheduleNext(if (ok) PERIOD_MS else 300L)
                    }
                }
            }
            if (canWindow && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (srcRect != null) {
                    PixelCopy.request(win!!, srcRect, bmp, onCopyResult, w)
                } else {
                    PixelCopy.request(win!!, bmp, onCopyResult, w)
                }
            } else if (srcRect != null) {
                PixelCopy.request(sv!!, srcRect, bmp, onCopyResult, w)
            } else {
                PixelCopy.request(sv!!, bmp, onCopyResult, w)
            }
        } catch (e: Exception) {
            copyInFlight = false
            Logger.w(TAG, "PixelCopy failed", e)
            scheduleNext(300L)
        }
    }

    private fun findSurfaceView(v: View?): SurfaceView? {
        if (v == null) {
            return null
        }
        if (v is SurfaceView) {
            return v
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val found = findSurfaceView(v.getChildAt(i))
                if (found != null) {
                    return found
                }
            }
        }
        return null
    }

    private fun computeCenterCrop(sw: Int, sh: Int): Rect {
        val targetRatio = FRAME_W.toFloat() / FRAME_H.toFloat()
        val srcRatio = sw.toFloat() / sh.toFloat()
        return if (srcRatio > targetRatio) {
            val cropW = (sh * targetRatio).toInt().coerceAtMost(sw)
            val left = (sw - cropW) / 2
            Rect(left, 0, left + cropW, sh)
        } else {
            val cropH = (sw / targetRatio).toInt().coerceAtMost(sh)
            // During navigation Organic Maps draws the blue arrow at ~77-84%
            // height (just above the bottom bar at ~85%); outside navigation
            // the position marker is centered vertically.
            val rc = RoutingController.get()
            val top = when {
                rc.isNavigating -> ((sh * 0.85f).toInt() - cropH).coerceIn(0, sh - cropH)
                rc.isPlanning -> ((sh * 0.94f).toInt() - cropH).coerceIn(0, sh - cropH)
                else -> (sh - cropH) / 2
            }
            Rect(0, top, sw, top + cropH)
        }
    }

    private fun sampleHash(bmp: Bitmap): Long {
        var h = 1125899906842597L
        val stepX = 20
        val stepY = 15
        var y = 6
        while (y < bmp.height) {
            var x = 6
            while (x < bmp.width) {
                h = 31 * h + bmp.getPixel(x, y)
                x += stepX
            }
            y += stepY
        }
        return h
    }
}
