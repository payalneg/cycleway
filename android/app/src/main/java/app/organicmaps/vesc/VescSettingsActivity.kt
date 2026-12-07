package app.organicmaps.vesc

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import app.organicmaps.R

/**
 * The only UI this app has for the head unit: whether the BLE link is up,
 * finding it again, forgetting it, and the "send navigation" switch.
 *
 * Brightness and rotation are deliberately absent — they live on the display's
 * own Settings screen; there is no BLE characteristic for them.
 */
class VescSettingsActivity : AppCompatActivity() {
    private val refresh = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var device: TextView
    private lateinit var sendNavigation: Switch

    private val tick = object : Runnable {
        override fun run() {
            render()
            refresh.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildLayout())
        sendNavigation.isChecked = VescSettings.get(this).sendNavigation
        sendNavigation.setOnCheckedChangeListener { _, checked ->
            VescSettings.get(this).sendNavigation = checked
        }
    }

    override fun onResume() {
        super.onResume()
        VescPermissions.request(this)
        VescLinkService.startIfPermitted(this)
        refresh.post(tick)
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

        val heading = TextView(this).apply {
            text = getString(R.string.vesc_settings_title)
            textSize = 22f
            setCompoundDrawablePadding(pad)
        }
        root.addView(heading)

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
            params(top = pad),
        )
        root.addView(
            Button(this).apply {
                text = getString(R.string.vesc_forget)
                setOnClickListener { forgetDisplay() }
            },
            params(top = pad / 2),
        )

        sendNavigation = Switch(this).apply {
            text = getString(R.string.vesc_send_navigation)
        }
        root.addView(sendNavigation, params(top = pad))

        val hint = TextView(this).apply {
            text = getString(R.string.vesc_send_navigation_summary)
            textSize = 13f
            alpha = 0.6f
            setPadding(0, pad / 4, 0, pad)
        }
        root.addView(hint)

        val displayHint = TextView(this).apply {
            text = getString(R.string.vesc_display_hint)
            textSize = 13f
            alpha = 0.6f
            gravity = Gravity.START
        }
        root.addView(displayHint)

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
}
