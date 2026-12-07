package app.organicmaps.vesc

import java.util.UUID

/**
 * GATT layout of the ESP32-P4 head unit's NotifBridge service.
 *
 * Mirrors firmware `main/notif_bridge.c` and the Flutter companion app's
 * `lib/ble/uuids.dart`. Only the pieces the navigator needs are listed; the
 * OTA, file-manager and VESC-tool characteristics stay in VESC Display Lite.
 */
object VescUuids {
    val SERVICE: UUID = UUID.fromString("7b4e4f00-3f8e-4d2a-9d5c-2c9f1a6e0001")

    /** Chunked PDU: notifications, media, icons (phone -> head unit). */
    val INBOUND: UUID = UUID.fromString("7b4e4f00-3f8e-4d2a-9d5c-2c9f1a6e0002")

    /** Commands from the panels' buttons + icon re-requests (head unit -> phone). */
    val OUTBOUND: UUID = UUID.fromString("7b4e4f00-3f8e-4d2a-9d5c-2c9f1a6e0003")

    /** Wall clock, two bytes [hour, minute], every 15 s. */
    val TIME: UUID = UUID.fromString("7b4e4f00-3f8e-4d2a-9d5c-2c9f1a6e0005")

    /** Pack state as the dashboard sees it: version, flags, SOC, volts, amp-hours. */
    val BATTERY: UUID = UUID.fromString("7b4e4f00-3f8e-4d2a-9d5c-2c9f1a6e000d")

    /** NAV command channel, WRITE + NOTIFY: BEGIN/END/STOP/HELLO, STATE/ACK. */
    val NAV_CTRL: UUID = UUID.fromString("7b4e4f00-3f8e-4d2a-9d5c-2c9f1a6e000b")

    /** NAV payload channel, WRITE/WRITE_NO_RSP: route points between BEGIN and END. */
    val NAV_DATA: UUID = UUID.fromString("7b4e4f00-3f8e-4d2a-9d5c-2c9f1a6e000c")

    /** Nordic UART Service: the head unit puts it in its advertising packet. */
    val NUS_SERVICE: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")

    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    /** GAP name the firmware advertises in its scan response (`main/ble_host.c`). */
    const val DEVICE_NAME = "SuperVESCDisplay"
}
