package app.organicmaps.vesc

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.location.Location
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.organicmaps.MwmActivity
import app.organicmaps.MwmApplication
import app.organicmaps.R
import app.organicmaps.sdk.Framework
import app.organicmaps.sdk.location.LocationListener
import app.organicmaps.sdk.location.LocationUtils
import app.organicmaps.sdk.routing.RoutingController
import app.organicmaps.sdk.util.log.Logger

/**
 * Keeps the head unit's BLE link alive while the app is in the background.
 *
 * This is what makes the panel work with the phone's screen off: Android
 * reclaims GATT connections of background apps unless a foreground service
 * with the `connectedDevice` type holds them. The service also owns the
 * [VescLink] and listens for fixes itself, so turns keep flowing even when
 * the phone's navigation notification is not what is driving the ride.
 */
class VescLinkService :
    Service(),
    VescLink.Listener,
    LocationListener {
    private lateinit var link: VescLink
    private var shuttingDown = false

    /**
     * Battery events are rare, so they wake the app only when the charge or
     * the charging state actually changes - no polling while parked. The
     * sticky broadcast hands us the current value as soon as we register.
     */
    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level < 0 || scale <= 0) {
                return
            }
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            VescNavFeed.onPhoneBattery(
                level * 100 / scale,
                status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL,
            )
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForegroundWith(getString(R.string.vesc_link_connecting))
        link = VescLink(applicationContext, this)
        VescMapCapture.init(this)
        VescNavFeed.attach(this, link)
        ContextCompat.registerReceiver(
            this,
            batteryReceiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        MwmApplication.from(this).locationHelper.addListener(this)
        link.start(VescSettings.get(this).deviceAddress)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        Logger.i(TAG, "service destroyed")
        shuttingDown = true
        setRideActive(this, false)
        setStreamActive(this, false)
        try {
            unregisterReceiver(batteryReceiver)
        } catch (_: Exception) {
        }
        MwmApplication.from(this).locationHelper.removeListener(this)
        link.close()
        VescNavFeed.detach()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onLocationUpdated(location: Location) {
        // The same snapshot the phone's own guidance uses, so the panel can
        // never drift from it. Null while no route is being followed; the JNI
        // call is skipped then as well.
        val navigating = RoutingController.get().isNavigating()
        val info = if (navigating) Framework.nativeGetRouteFollowingInfo() else null
        VescNavFeed.onLocation(location, info)
    }

    override fun onLinkState(state: VescLink.State) {
        lastState = state
        if (shuttingDown) {
            return
        }
        VescNavFeed.onLinkState(state)
        val text = when (state) {
            VescLink.State.READY -> getString(R.string.vesc_link_connected)
            VescLink.State.SCANNING -> getString(R.string.vesc_link_scanning)
            VescLink.State.CONNECTING -> getString(R.string.vesc_link_connecting)
            VescLink.State.DISCONNECTED -> getString(R.string.vesc_link_lost)
            VescLink.State.IDLE -> getString(R.string.vesc_link_idle)
        }
        startForegroundWith(text)
    }

    override fun onNavNotification(data: ByteArray) {
        VescNavFeed.onNavNotification(data)
    }

    private fun startForegroundWith(text: String) {
        val notification = buildNotification(text)
        val wantType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            LocationUtils.checkLocationPermission(this)
        ) {
            SERVICE_TYPE or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        } else {
            SERVICE_TYPE
        }
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                wantType,
            )
        } catch (e: Exception) {
            if (wantType != SERVICE_TYPE) {
                try {
                    ServiceCompat.startForeground(
                        this,
                        NOTIFICATION_ID,
                        notification,
                        SERVICE_TYPE,
                    )
                    return
                } catch (e2: Exception) {
                    Logger.w(TAG, "startForeground fallback failed", e2)
                    return
                }
            }
            // Android 14 refuses a connectedDevice service without the matching
            // permission; the app is still usable, it just cannot hold the link.
            Logger.w(TAG, "startForeground failed", e)
        }
    }

    private fun buildNotification(text: String): android.app.Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MwmActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(app.organicmaps.branding.R.drawable.ic_splash)
            .setContentTitle(getString(R.string.vesc_link_title))
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return
        }
        val manager = NotificationManagerCompat.from(this)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.vesc_link_channel),
            NotificationManager.IMPORTANCE_LOW,
        )
        channel.setShowBadge(false)
        manager.createNotificationChannel(channel)
    }

    companion object {
        private const val TAG = "VescLinkService"
        private const val CHANNEL_ID = "VESC_LINK"
        private const val NOTIFICATION_ID = 0x5E5C

        /** Held while a ride is being fed: location updates must keep arriving
         * with the phone's screen off, and our timers (route polling, VIEW
         * pacing) must keep firing. Released when navigation stops so a parked
         * bike does not pin the CPU. */
        private var rideLock: PowerManager.WakeLock? = null
        private var streamLock: PowerManager.WakeLock? = null

        @JvmStatic
        fun setStreamActive(context: Context, active: Boolean) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                ?: return
            if (active) {
                val lock = streamLock ?: pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "vesc:stream",
                ).apply {
                    setReferenceCounted(false)
                    streamLock = this
                }
                if (!lock.isHeld) {
                    lock.acquire(12 * 60 * 60 * 1000L)
                }
            } else {
                streamLock?.let {
                    if (it.isHeld) {
                        it.release()
                    }
                }
            }
        }

        @JvmStatic
        fun setRideActive(context: Context, active: Boolean) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                ?: return
            if (active) {
                val lock = rideLock ?: pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "vesc:ride",
                ).apply {
                    setReferenceCounted(false)
                    rideLock = this
                }
                if (!lock.isHeld) {
                    lock.acquire(12 * 60 * 60 * 1000L)
                }
            } else {
                rideLock?.let {
                    if (it.isHeld) it.release()
                }
            }
        }

        /** Last state the link reported, for the pairing screen. */
        @Volatile
        private var lastState: VescLink.State = VescLink.State.IDLE

        @JvmStatic
        fun currentState(): VescLink.State = lastState

        private val SERVICE_TYPE = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else {
            0
        }

        /** Start unless it is already up; safe to call from onResume. */
        @JvmStatic
        fun startIfPermitted(context: Context) {
            if (!VescPermissions.has(context)) {
                return
            }
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, VescLinkService::class.java),
                )
            } catch (e: Exception) {
                // Android 12+ refuses foreground-service starts from the
                // background; the next resume (app in front) tries again.
                Logger.w(TAG, "cannot start the link service", e)
            }
        }

        @JvmStatic
        fun stop(context: Context) {
            context.stopService(Intent(context, VescLinkService::class.java))
        }

        /**
         * Drop the current link and start over: used after pairing changes so
         * the scan runs again instead of sitting on a stale address.
         */
        @JvmStatic
        fun restart(context: Context) {
            stop(context)
            Handler(Looper.getMainLooper()).postDelayed({
                startIfPermitted(context)
            }, 500)
        }
    }
}
