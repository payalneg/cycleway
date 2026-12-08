package app.organicmaps.vesc

import android.content.Context
import android.content.SharedPreferences

/**
 * Where the head unit's address lives, plus the switches this app honours.
 *
 * Kept in its own preferences file so it survives "clear map data" and is easy
 * to point at in a bug report.
 */
class VescSettings private constructor(private val prefs: SharedPreferences) {
    var deviceAddress: String?
        get() = prefs.getString(KEY_ADDRESS, null)
        set(value) = prefs.edit().putString(KEY_ADDRESS, value).apply()

    var deviceName: String?
        get() = prefs.getString(KEY_NAME, null)
        set(value) = prefs.edit().putString(KEY_NAME, value).apply()

    /** Stream turns, position and the route to the head unit while guiding. */
    var sendNavigation: Boolean
        get() = prefs.getBoolean(KEY_NAVIGATION, true)
        set(value) = prefs.edit().putBoolean(KEY_NAVIGATION, value).apply()

    /** Stream NVT1 vector tiles instead of JPEG screenshots to the head unit. */
    var vectorMode: Boolean
        get() = prefs.getBoolean(KEY_VECTOR_MODE, false)
        set(value) = prefs.edit().putBoolean(KEY_VECTOR_MODE, value).apply()

    /**
     * The transport type picked last, kept so both the route screen and the
     * pairing screen show the same one. Null until the rider picks one.
     */
    var vehicle: VescVehicle?
        get() = VescVehicle.byName(prefs.getString(KEY_VEHICLE, null))
        set(value) = prefs.edit().putString(KEY_VEHICLE, value?.name).apply()

    /** The last zoom the rider picked on the panel (its own buttons own this). */
    var zoom: Int
        get() = prefs.getInt(KEY_ZOOM, DEFAULT_ZOOM)
        set(value) = prefs.edit().putInt(KEY_ZOOM, value.coerceIn(MIN_ZOOM, MAX_ZOOM)).apply()

    /** Remember the head unit we auto-connected to, so the next start is direct. */
    fun rememberDevice(address: String?, name: String?) {
        deviceAddress = address
        deviceName = name
    }

    companion object {
        private const val PREFS = "vesc_display_navigator"
        private const val KEY_ADDRESS = "device_address"
        private const val KEY_NAME = "device_name"
        private const val KEY_NAVIGATION = "send_navigation"
        private const val KEY_VECTOR_MODE = "vector_map_mode"
        private const val KEY_VEHICLE = "vehicle"
        private const val KEY_ZOOM = "head_unit_zoom"

        /** Mirrors NAV_ZOOM_MIN / NAV_ZOOM_MAX in the firmware's main/nav_map.h. */
        const val MIN_ZOOM = 14
        const val MAX_ZOOM = 18
        const val DEFAULT_ZOOM = 17

        @Volatile
        private var instance: VescSettings? = null

        @JvmStatic
        fun get(context: Context): VescSettings = instance ?: synchronized(this) {
            instance ?: VescSettings(
                context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE),
            ).also { instance = it }
        }
    }
}
