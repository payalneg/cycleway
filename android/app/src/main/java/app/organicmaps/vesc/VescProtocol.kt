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
    const val OP_FRAME_BEGIN = 0x01
    const val OP_FRAME_END = 0x02
    const val OP_STOP = 0x03
    const val OP_HELLO = 0x04
    const val OP_TILE_BEGIN = 0x05
    const val OP_TILE_END = 0x06
    const val OP_VIEW = 0x07
    const val OP_ROUTE_BEGIN = 0x08
    const val OP_ROUTE_END = 0x09
    const val OP_GUIDE = 0x0A
    const val OP_FOUND_BEGIN = 0x0B
    const val OP_FOUND_END = 0x0C
    const val OP_PATCH_BEGIN = 0x0D
    const val OP_PATCH_END = 0x0E
    const val OP_H264_BEGIN = 0x0F
    const val OP_H264_END = 0x10
    const val OP_CAMERA = 0x11
    const val OP_PHONE_BATT = 0x12
    const val OP_TILE_CHECK = 0x13

    // Head unit -> phone, NAV-CTRL notifications.
    const val ST_STATE = 0x10
    const val ST_ACK = 0x11

    /** Route completion is acknowledged on the tile channel (see ble_nav.c). */
    const val ST_TILE_ACK = 0x12
    const val ST_DEST = 0x13
    const val ST_DROPPED = 0x14
    const val ST_ZOOM = 0x15
    const val ST_SEARCH = 0x16
    const val ST_EMPTY = 0x17
    const val ST_LOOK = 0x18
    const val ST_SOURCE = 0x19
    const val ST_HEADING = 0x1A
    const val ST_PAN = 0x1B
    const val ST_TILE_HAVE = 0x1C

    // ACK results.
    const val ACK_OK = 0
    const val ACK_BAD_PARAM = 1
    const val ACK_TRUNCATED = 2
    const val ACK_BUSY = 4
    const val ACK_HIDDEN = 5

    /** Tile wire formats (mirrors NAV_TILE_FMT_* in main/nav_tiles.h). */
    const val TILE_FMT_VECTOR = 2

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

    /** Move only the map camera on the head unit without moving the rider's GPS arrow. */
    fun camera(lat: Double, lon: Double, zoom: Int, followRider: Boolean = false): ByteArray {
        val b = ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
        b.put(OP_CAMERA.toByte())
        b.putInt(Math.round(lat * COORD_SCALE).toInt())
        b.putInt(Math.round(lon * COORD_SCALE).toInt())
        val z = zoom.coerceIn(0, 22) or (if (followRider) 0x80 else 0)
        b.put(z.toByte())
        return b.array()
    }

    /** The phone's own charge, drawn in the navigator HUD on the head unit. */
    fun phoneBattery(percent: Int, charging: Boolean): ByteArray {
        val b = ByteBuffer.allocate(3).order(ByteOrder.LITTLE_ENDIAN)
        b.put(OP_PHONE_BATT.toByte())
        b.put(percent.coerceIn(0, 100).toByte())
        b.put(if (charging) 1 else 0)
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

    fun frameBegin(w: Int, h: Int, len: Int, seq: Int): ByteArray {
        val b = ByteBuffer.allocate(11).order(ByteOrder.LITTLE_ENDIAN)
        b.put(OP_FRAME_BEGIN.toByte())
        b.putShort(w.toShort())
        b.putShort(h.toShort())
        b.putInt(len)
        b.putShort(seq.toShort())
        return b.array()
    }

    fun frameEnd(seq: Int): ByteArray {
        val b = ByteBuffer.allocate(3).order(ByteOrder.LITTLE_ENDIAN)
        b.put(OP_FRAME_END.toByte())
        b.putShort(seq.toShort())
        return b.array()
    }

    fun tileBegin(fmt: Int, z: Int, x: Int, y: Int, len: Int, seq: Int): ByteArray {
        val b = ByteBuffer.allocate(17).order(ByteOrder.LITTLE_ENDIAN)
        b.put(OP_TILE_BEGIN.toByte())
        b.put(fmt.toByte())
        b.put(z.toByte())
        b.putInt(x)
        b.putInt(y)
        b.putInt(len)
        b.putShort(seq.toShort())
        return b.array()
    }

    fun tileEnd(seq: Int): ByteArray {
        val b = ByteBuffer.allocate(3).order(ByteOrder.LITTLE_ENDIAN)
        b.put(OP_TILE_END.toByte())
        b.putShort(seq.toShort())
        return b.array()
    }

    /** Probe up to 64 tiles (w * h <= 64) already cached in RAM/SD on the head unit. */
    fun tileCheck(z: Int, x0: Int, y0: Int, w: Int, h: Int): ByteArray {
        val b = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        b.put(OP_TILE_CHECK.toByte())
        b.put(z.coerceIn(0, 22).toByte())
        b.putInt(x0)
        b.putInt(y0)
        b.put(w.coerceIn(1, 8).toByte())
        b.put(h.coerceIn(1, 8).toByte())
        return b.array()
    }

    fun patchBegin(x: Int, y: Int, w: Int, h: Int, len: Int, seq: Int): ByteArray {
        val b = ByteBuffer.allocate(15).order(ByteOrder.LITTLE_ENDIAN)
        b.put(OP_PATCH_BEGIN.toByte())
        b.putShort(x.toShort())
        b.putShort(y.toShort())
        b.putShort(w.toShort())
        b.putShort(h.toShort())
        b.putInt(len)
        b.putShort(seq.toShort())
        return b.array()
    }

    fun patchEnd(seq: Int): ByteArray {
        val b = ByteBuffer.allocate(3).order(ByteOrder.LITTLE_ENDIAN)
        b.put(OP_PATCH_END.toByte())
        b.putShort(seq.toShort())
        return b.array()
    }

    fun h264Begin(w: Int, h: Int, len: Int, seq: Int): ByteArray {
        val b = ByteBuffer.allocate(11).order(ByteOrder.LITTLE_ENDIAN)
        b.put(OP_H264_BEGIN.toByte())
        b.putShort(w.toShort())
        b.putShort(h.toShort())
        b.putInt(len)
        b.putShort(seq.toShort())
        return b.array()
    }

    fun h264End(seq: Int): ByteArray {
        val b = ByteBuffer.allocate(3).order(ByteOrder.LITTLE_ENDIAN)
        b.put(OP_H264_END.toByte())
        b.putShort(seq.toShort())
        return b.array()
    }

    fun foundBegin(count: Int, bytes: Int, seq: Int): ByteArray {
        val b = ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN)
        b.put(OP_FOUND_BEGIN.toByte())
        b.put(count.coerceIn(0, 6).toByte())
        b.putShort(bytes.coerceIn(0, 0xFFFF).toShort())
        b.putShort(seq.toShort())
        return b.array()
    }

    fun foundEnd(seq: Int): ByteArray {
        val b = ByteBuffer.allocate(3).order(ByteOrder.LITTLE_ENDIAN)
        b.put(OP_FOUND_END.toByte())
        b.putShort(seq.toShort())
        return b.array()
    }

    fun foundBody(hits: List<SearchHit>): ByteArray {
        val trimmed = hits.take(6).map { h ->
            var bytes = h.name.toByteArray(Charsets.UTF_8)
            if (bytes.size > 55) {
                var cut = 55
                while (cut > 0 && (bytes[cut].toInt() and 0xC0) == 0x80) {
                    cut--
                }
                bytes = bytes.copyOf(cut)
            }
            Triple(h.lat, h.lon, bytes)
        }
        val total = trimmed.sumOf { 9 + it.third.size }
        val b = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        for ((lat, lon, nameBytes) in trimmed) {
            b.putInt(Math.round(lat * COORD_SCALE).toInt())
            b.putInt(Math.round(lon * COORD_SCALE).toInt())
            b.put(nameBytes.size.toByte())
            b.put(nameBytes)
        }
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
            ms = (raw[4].toInt() and 0xFF) or ((raw[5].toInt() and 0xFF) shl 8),
        )
    }

    fun parseDestination(raw: ByteArray): NavDestination? {
        if (raw.size < 9 || raw[0].toInt() and 0xFF != ST_DEST) {
            return null
        }
        val b = ByteBuffer.wrap(raw, 1, 8).order(ByteOrder.LITTLE_ENDIAN)
        return NavDestination(lat = b.int / COORD_SCALE, lon = b.int / COORD_SCALE)
    }

    fun parseZoom(raw: ByteArray): NavZoom? {
        if (raw.size < 2 || raw[0].toInt() and 0xFF != ST_ZOOM) {
            return null
        }
        val level = raw[1].toInt() and 0xFF
        val dir = if (raw.size >= 4) {
            (raw[2].toInt() and 0xFF) or ((raw[3].toInt() and 0xFF) shl 8)
        } else {
            0
        }
        return NavZoom(level = level, dir = dir)
    }

    fun parseHeading(raw: ByteArray): Boolean? {
        if (raw.size < 2 || raw[0].toInt() and 0xFF != ST_HEADING) {
            return null
        }
        return (raw[1].toInt() and 0xFF) != 0
    }

    fun parsePan(raw: ByteArray): Pair<Int, Int>? {
        if (raw.size < 6 || raw[0].toInt() and 0xFF != ST_PAN) {
            return null
        }
        val b = ByteBuffer.wrap(raw, 2, 4).order(ByteOrder.LITTLE_ENDIAN)
        return b.short.toInt() to b.short.toInt()
    }

    fun parseLook(raw: ByteArray): Boolean? {
        if (raw.size < 2 || raw[0].toInt() and 0xFF != ST_LOOK) {
            return null
        }
        return (raw[1].toInt() and 0xFF) != 0
    }

    fun parseLookFull(raw: ByteArray): NavLook? {
        if (raw.size < 2 || raw[0].toInt() and 0xFF != ST_LOOK) {
            return null
        }
        val away = (raw[1].toInt() and 0xFF) != 0
        if (!away || raw.size < 10) {
            return NavLook(away = away, lat = 0.0, lon = 0.0)
        }
        val b = ByteBuffer.wrap(raw, 2, 8).order(ByteOrder.LITTLE_ENDIAN)
        return NavLook(away = true, lat = b.int / COORD_SCALE, lon = b.int / COORD_SCALE)
    }

    fun parseDropped(raw: ByteArray): TileKey? {
        if (raw.size < 10 || raw[0].toInt() and 0xFF != ST_DROPPED) {
            return null
        }
        val z = raw[1].toInt() and 0xFF
        val b = ByteBuffer.wrap(raw, 2, 8).order(ByteOrder.LITTLE_ENDIAN)
        return TileKey(z = z, x = b.int, y = b.int)
    }

    fun isEmptyTiles(raw: ByteArray): Boolean = raw.isNotEmpty() && (raw[0].toInt() and 0xFF) == ST_EMPTY

    fun parseSearch(raw: ByteArray): String? {
        if (raw.size < 2 || raw[0].toInt() and 0xFF != ST_SEARCH) {
            return null
        }
        val len = (raw[1].toInt() and 0xFF).coerceAtMost(raw.size - 2)
        if (len <= 0) {
            return ""
        }
        return String(raw, 2, len, Charsets.UTF_8)
    }

    data class SearchHit(val lat: Double, val lon: Double, val name: String)

    data class NavZoom(val level: Int, val dir: Int)

    data class NavState(
        val live: Boolean,
        val vectorGround: Boolean,
        val typedRoutes: Boolean,
        val visible: Boolean,
        val maxChunk: Int,
    )

    data class NavAck(val tile: Boolean, val result: Int, val seq: Int, val ms: Int = 0)

    data class NavDestination(val lat: Double, val lon: Double)

    data class NavLook(val away: Boolean, val lat: Double, val lon: Double)

    fun parseTileHave(raw: ByteArray): TileHave? {
        if (raw.size < 20 || raw[0].toInt() and 0xFF != ST_TILE_HAVE) {
            return null
        }
        val z = raw[1].toInt() and 0xFF
        val b = ByteBuffer.wrap(raw, 2, 18).order(ByteOrder.LITTLE_ENDIAN)
        val x0 = b.int
        val y0 = b.int
        val w = b.get().toInt() and 0xFF
        val h = b.get().toInt() and 0xFF
        val mask = b.long
        return TileHave(z = z, x0 = x0, y0 = y0, w = w, h = h, mask = mask)
    }

    data class TileHave(val z: Int, val x0: Int, val y0: Int, val w: Int, val h: Int, val mask: Long)

    data class TileKey(val z: Int, val x: Int, val y: Int)
}
