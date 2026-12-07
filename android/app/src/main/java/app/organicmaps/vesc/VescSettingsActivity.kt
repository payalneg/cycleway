package app.organicmaps.vesc

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import app.organicmaps.R
import app.organicmaps.sdk.Router
import app.organicmaps.sdk.routing.RoutingController

/**
 * Pairing and link state for the head unit.
 *
 * Navigator has to be usable on its own: pairing, re-scanning and forgetting
 * the display are here, not delegated to the companion app. Everything that is
 * *not* about this ride — notification forwarding, the bike battery, firmware
 * updates, files, LISP — is VESC Display Lite's job, and the last button opens
 * it when it is installed.
 */
class VescSettingsActivity : AppCompatActivity() {
    private val refresh = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var device: TextView
    private lateinit var sendNavigation: Switch
    private lateinit var vehicle: RadioGroup

    private val tick = object : Runnable {
        override fun run() {
            render()
            refresh.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(ScrollView(this).apply { addView(buildLayout()) })
        sendNavigation.isChecked = VescSettings.get(this).sendNavigation
        sendNavigation.setOnCheckedChangeListener { _, checked ->
            VescSettings.get(this).sendNavigation = checked
        }
        // The routing controller owns the profile: it is what the route screen
        // checks and what native code remembers between launches. The pref only
        // distinguishes the car cell from the motorcycle one, which are the same
        // profile in Organic Maps.
        val controller = RoutingController.get()
        val current = controller.getLastRouterType()
        val saved = VescSettings.get(this).vehicle
        val picked = if (current == Router.Vehicle && saved == VescVehicle.MOTORCYCLE) {
            VescVehicle.MOTORCYCLE
        } else {
            VescVehicle.of(current)
        }
        vehicle.check(checkedId(picked))
        vehicle.setOnCheckedChangeListener { _, id ->
            val option = VescVehicle.entries.firstOrNull { checkedId(it) == id }
                ?: return@setOnCheckedChangeListener
            VescSettings.get(this).vehicle = option
            // Same call the route screen makes: sets the profile and re-plans the
            // route on screen, if there is one, for it.
            controller.setRouterType(option.router)
        }
    }

    override fun onResume() {
        super.onResume()
        VescPermissions.request(this)
        VescLinkService.startIfPermitted(this)
        refresh.post(tick)
        askForBatteryExemption()
    }

    /**
     * One-time, Android's own dialog: without the exemption the system freezes
     * the app between location fixes in a pocket and the panel stops following.
     */
    private fun askForBatteryExemption() {
        val pm = getSystemService(PowerManager::class.java) ?: return
        if (pm.isIgnoringBatteryOptimizations(packageName)) return
        val intent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName"),
        )
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            // Some OEM builds hide the dialog; the ride still works, just later.
        }
    }

    override fun onPause() {
        refresh.removeCallbacks(tick)
        super.onPause()
    }

    private fun buildLayout(): LinearLayout {
        val pad = (24 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        root.addView(
            TextView(this).apply {
                text = getString(R.string.vesc_settings_title)
                textSize = 22f
            },
        )
        status = TextView(this).apply {
            textSize = 16f
            setPadding(0, pad / 2, 0, 0)
        }
        root.addView(status)
        device = TextView(this).apply {
            textSize = 14f
            alpha = 0.8f
            setPadding(0, pad / 4, 0, 0)
        }
        root.addView(device)

        root.addView(
            Button(this).apply {
                text = getString(R.string.vesc_connect)
                setOnClickListener { findDisplay() }
            },
            params(pad),
        )
        root.addView(
            Button(this).apply {
                text = getString(R.string.vesc_forget)
                setOnClickListener { forgetDisplay() }
            },
            params(pad / 2),
        )

        sendNavigation = Switch(this).apply {
            text = getString(R.string.vesc_send_navigation)
        }
        root.addView(sendNavigation, params(pad))
        root.addView(
            TextView(this).apply {
                text = getString(R.string.vesc_send_navigation_summary)
                textSize = 13f
                alpha = 0.6f
                setPadding(0, pad / 4, 0, pad)
            },
        )

        root.addView(
            TextView(this).apply {
                text = getString(R.string.vesc_vehicle_title)
                textSize = 16f
                setPadding(0, pad / 4, 0, 0)
            },
        )
        root.addView(
            TextView(this).apply {
                text = getString(R.string.vesc_vehicle_summary)
                textSize = 13f
                alpha = 0.6f
            },
        )
        vehicle = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            setPadding(0, pad / 4, 0, pad / 2)
        }
        for (option in VescVehicle.entries) {
            vehicle.addView(
                RadioButton(this).apply {
                    id = checkedId(option)
                    text = getString(option.labelRes)
                },
                params(0),
            )
        }
        root.addView(vehicle, params(pad / 2))

        root.addView(
            Button(this).apply {
                text = getString(R.string.vesc_open_lite)
                setOnClickListener { openLite() }
            },
            params(0),
        )
        root.addView(
            TextView(this).apply {
                text = getString(R.string.vesc_display_hint)
                textSize = 13f
                alpha = 0.6f
                setPadding(0, pad / 4, 0, 0)
            },
        )

        return root
    }

    private fun params(top: Int): LinearLayout.LayoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = top }

    private fun findDisplay() {
        VescSettings.get(this).rememberDevice(null, null)
        VescLinkService.restart(this)
        refresh.postDelayed({ render() }, 500)
    }

    private fun forgetDisplay() {
        VescSettings.get(this).rememberDevice(null, null)
        VescLinkService.restart(this)
        device.text = getString(R.string.vesc_device_none)
    }

    /** Everything that is not this ride lives in the companion app. */
    private fun openLite() {
        val intent = packageManager.getLaunchIntentForPackage(VESC_SETTINGS_PACKAGE)
        if (intent == null) {
            Toast.makeText(this, R.string.vesc_lite_missing, Toast.LENGTH_LONG).show()
            return
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
    }

    private fun render() {
        val settings = VescSettings.get(this)
        status.text = getString(R.string.vesc_status_label) + ": " + stateText(VescLinkService.currentState())
        val name = settings.deviceName
        val address = settings.deviceAddress
        device.text = if (address.isNullOrEmpty()) {
            getString(R.string.vesc_device_none)
        } else {
            (name ?: getString(R.string.vesc_settings_title)) + " · " + address
        }
    }

    private fun stateText(state: VescLink.State): String = getString(
        when (state) {
            VescLink.State.IDLE -> R.string.vesc_state_idle
            VescLink.State.SCANNING -> R.string.vesc_state_scanning
            VescLink.State.CONNECTING -> R.string.vesc_state_connecting
            VescLink.State.READY -> R.string.vesc_state_ready
            VescLink.State.DISCONNECTED -> R.string.vesc_state_disconnected
        },
    )

    companion object {
        /** Radio ids for the transport picker: stable, and far from aapt's range. */
        private const val VEHICLE_ID_BASE = 0x5E0000

        private fun checkedId(option: VescVehicle): Int = VEHICLE_ID_BASE + option.ordinal

        /** Package id kept from the app's first release; the label is "Settings". */
        private const val VESC_SETTINGS_PACKAGE = "com.vescdisplay.lite"
    }
}
