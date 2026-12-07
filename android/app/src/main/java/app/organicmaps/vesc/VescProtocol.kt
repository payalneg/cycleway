package app.organicmaps.vesc

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The navigator half of the ESP32-P4 wire protocol.
 *
 * The authoritative description is the head unit's `main/ble_nav.h`; the
 * opcodes and layouts here mirror it byte for byte, and the Flutter companion
 * app's `lib/ble/nav_stream.dart` is the same protocol written in Dart.
 *
 * NAV-CTRL carries the small control frames, NAV-DATA carries the route's
 * point pairs between ROUTE_BEGIN and ROUTE_END.
 */
object VescProtocol {
    // Phone -> head unit, NAV-CTRL writes.
    const val OP_STOP = 0x03
    const val OP_HELLO = 0x04
    const val OP_VIEW = 0x07
    const val OP_ROUTE_BEGIN = 0x08
    const val OP_ROUTE_END = 0x09
    const val OP_GUIDE = 0x0A

    // Head unit -> phone, NAV-CTRL notifications.
    const val ST_STATE = 0x10
    const val ST_ACK = 0x11

    /** Route completion is acknowledged on the tile channel (see ble_nav.c). */
    const val ST_TILE_ACK = 0x12
    const val ST_DEST = 0x13
    const val ST_ZOOM = 0x15
    const val ST_SOURCE = 0x19

    // ACK results.
    const val ACK_OK = 0
    const val ACK_BAD_PARAM = 1
    const val ACK_TRUNCATED = 2
    const val ACK_BUSY = 4
    const val ACK_HIDDEN = 5

    /** Mirrors NAV_ROUTE_MAX_POINTS / BLE_NAV_MAX_FRAME in the firmware. */
    const val ROUTE_MAX_POINTS = 2000
    const val MAX_ROUTE_BYTES = 96 * 1024

    /** Largest DATA write the head unit accepts even at MTU 512. */
    const val MAX_DATA_WRITE = 509

    // Turns, in the order nav_turn_t expects (main/nav_route.h).
    const val TURN_STRAIGHT = 0
    const val TURN_SLIGHT_LEFT = 1
    const val TURN_SLIGHT_RIGHT = 2
    const val TURN_LEFT = 3
    const val TURN_RIGHT = 4
    const val TURN_SHARP_LEFT = 5
    const val TURN_SHARP_RIGHT = 6
    const val TURN_UTURN = 7
    const val TURN_ARRIVE = 8

    private const val COORD_SCALE = 1e7

    fun hello(): ByteArray = byteArrayOf(OP_HELLO.toByte())

    fun stop(): ByteArray = byteArrayOf(OP_STOP.toByte())

    fun view(lat: Double, lon: Double, zoom: Int, headingDeg: Int, speedCmS: Int): ByteArray {
        val b = ByteBuffer.allocate(14).order(ByteOrder.LITTLE_ENDIAN)
        b.put(OP_VIEW.toByte())
        b.putInt(Math.round(lat * COORD_SCALE).toInt())
        b.putInt(Math.round(lon * COORD_SCALE).toInt())
        b.put(zoom.coerceIn(0, 22).toByte())
        b.putShort(headingDeg.coerceIn(0, 359).toShort())
        b.putShort(speedCmS.coerceIn(0, 0xFFFF).toShort())
        return b.array()
    }

    fun guide(turn: Int, distM: Int, remainingM: Int, remainingS: Int, offRoute: Boolean): ByteArray {
        val b = ByteBuffer.allocate(11).order(ByteOrder.LITTLE_ENDIAN)
        b.put(OP_GUIDE.toByte())
        b.put(turn.toByte())
        b.putShort(distM.coerceIn(0, 0xFFFF).toShort())
        b.putInt(remainingM.coerceAtLeast(0))
        b.putShort(remainingS.coerceIn(0, 0xFFFF).toShort())
        b.put(if (offRoute) 1 else 0)
        return b.array()
    }

    fun routeBegin(points: Int, seq: Int): ByteArray {
        val b = ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN)
        b.put(OP_ROUTE_BEGIN.toByte())
        b.putShort(points.toShort())
        b.putShort(seq.toShort())
        return b.array()
    }

    fun routeEnd(seq: Int): ByteArray {
        val b = ByteBuffer.allocate(3).order(ByteOrder.LITTLE_ENDIAN)
        b.put(OP_ROUTE_END.toByte())
        b.putShort(seq.toShort())
        return b.array()
    }

    /** Flat [lat, lon, lat, lon, ...] degrees to the wire's 1e7 fixed point pairs. */
    fun routePoints(flat: DoubleArray): ByteArray {
        val b = ByteBuffer.allocate(flat.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (v in flat) {
            b.putInt(Math.round(v * COORD_SCALE).toInt())
        }
        return b.array()
    }

    fun parseState(raw: ByteArray): NavState? {
        if (raw.size < 6 || raw[0].toInt() and 0xFF != ST_STATE) {
            return null
        }
        val mode = raw[1].toInt() and 0xFF
        val visible = (raw[2].toInt() and 0xFF) or ((raw[3].toInt() and 0xFF) shl 8)
        val maxChunk = (raw[4].toInt() and 0xFF) or ((raw[5].toInt() and 0xFF) shl 8)
        return NavState(
            live = (mode and 1) != 0,
            vectorGround = (mode and 2) != 0,
            typedRoutes = (mode and 4) != 0,
            visible = visible != 0,
            maxChunk = maxChunk,
        )
    }

    fun parseAck(raw: ByteArray): NavAck? {
        if (raw.size < 6) {
            return null
        }
        val status = raw[0].toInt() and 0xFF
        if (status != ST_ACK && status != ST_TILE_ACK) {
            return null
        }
        return NavAck(
            tile = status == ST_TILE_ACK,
            result = raw[1].toInt() and 0xFF,
            seq = (raw[2].toInt() and 0xFF) or ((raw[3].toInt() and 0xFF) shl 8),
        )
    }

    fun parseDestination(raw: ByteArray): NavDestination? {
        if (raw.size < 9 || raw[0].toInt() and 0xFF != ST_DEST) {
            return null
        }
        val b = ByteBuffer.wrap(raw, 1, 8).order(ByteOrder.LITTLE_ENDIAN)
        return NavDestination(lat = b.int / COORD_SCALE, lon = b.int / COORD_SCALE)
    }

    fun parseZoom(raw: ByteArray): Int? {
        if (raw.size < 2 || raw[0].toInt() and 0xFF != ST_ZOOM) {
            return null
        }
        return raw[1].toInt() and 0xFF
    }

    data class NavState(
        val live: Boolean,
        val vectorGround: Boolean,
        val typedRoutes: Boolean,
        val visible: Boolean,
        val maxChunk: Int,
    )

    data class NavAck(val tile: Boolean, val result: Int, val seq: Int)

    data class NavDestination(val lat: Double, val lon: Double)
}
