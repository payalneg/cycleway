package app.organicmaps.vesc

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * Bluetooth runtime permissions.
 *
 * Android 12+ gates every scan and connection behind BLUETOOTH_SCAN /
 * BLUETOOTH_CONNECT; below that both are install-time normal permissions, so
 * there is nothing to ask for.
 */
object VescPermissions {
    const val REQUEST_CODE = 0x5E5C

    @JvmStatic
    fun has(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return true
        }
        return ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
            PackageManager.PERMISSION_GRANTED
    }

    /** Ask once from a visible activity; the next resume starts the link. */
    @JvmStatic
    fun request(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || has(activity)) {
            return
        }
        ActivityCompat.requestPermissions(
            activity,
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN),
            REQUEST_CODE,
        )
    }
}
