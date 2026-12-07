package app.organicmaps.vesc

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bytes here are the head unit's contract (`main/ble_nav.h`): if one of
 * these changes, the panel stops understanding the phone.
 */
class VescProtocolTest {
    @Test
    fun viewFrameHasTheFirmwareLayout() {
        val frame = VescProtocol.view(lat = 50.0619, lon = 19.9368, zoom = 17, headingDeg = 359, speedCmS = 1234)
        assertEquals(14, frame.size)
        assertEquals(VescProtocol.OP_VIEW, frame[0].toInt())
        val b = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN)
        b.position(1)
        assertEquals(500619000, b.int)
        assertEquals(199368000, b.int)
        assertEquals(17, b.get().toInt())
        assertEquals(359, b.short.toInt())
        assertEquals(1234, b.short.toInt())
    }

    @Test
    fun viewClampsZoomAndHeading() {
        val frame = VescProtocol.view(0.0, 0.0, zoom = 40, headingDeg = 500, speedCmS = 200_000)
        assertEquals(22, frame[9].toInt())
        val b = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN)
        b.position(10)
        assertEquals(359, b.short.toInt())
        assertEquals(0xFFFF, b.short.toInt() and 0xFFFF)
    }

    @Test
    fun guideFrameCarriesTurnDistanceAndTime() {
        val frame = VescProtocol.guide(
            turn = VescProtocol.TURN_SHARP_LEFT,
            distM = 42,
            remainingM = 12345,
            remainingS = 678,
            offRoute = true,
        )
        assertEquals(11, frame.size)
        assertEquals(VescProtocol.OP_GUIDE, frame[0].toInt())
        assertEquals(VescProtocol.TURN_SHARP_LEFT, frame[1].toInt())
        val b = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN)
        b.position(2)
        assertEquals(42, b.short.toInt())
        assertEquals(12345, b.int)
        assertEquals(678, b.short.toInt())
        assertEquals(1, b.get().toInt())
        assertEquals(11, b.position())
    }

    @Test
    fun routeFramesAndPointsMatchTheWireFormat() {
        val begin = VescProtocol.routeBegin(points = 3, seq = 0x1234)
        assertArrayEquals(
            byteArrayOf(0x08, 0x03, 0x00, 0x34, 0x12),
            begin,
        )
        assertArrayEquals(byteArrayOf(0x09, 0x34, 0x12), VescProtocol.routeEnd(0x1234))

        val body = VescProtocol.routePoints(doubleArrayOf(50.0619, 19.9368, -33.8688, 151.2093))
        assertEquals(16, body.size)
        val b = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(500619000, b.int)
        assertEquals(199368000, b.int)
        assertEquals(-338688000, b.int)
        assertEquals(1512093000, b.int)
    }

    @Test
    fun stateNotificationIsDecoded() {
        // mode = live | vector | typed, visible = 1, max chunk = 509.
        val raw = byteArrayOf(0x10, 0x07, 0x01, 0x00, 0xFD.toByte(), 0x01)
        val state = VescProtocol.parseState(raw)!!
        assertTrue(state.live)
        assertTrue(state.vectorGround)
        assertTrue(state.typedRoutes)
        assertTrue(state.visible)
        assertEquals(509, state.maxChunk)
        assertNull(VescProtocol.parseState(byteArrayOf(0x11, 0, 0, 0, 0, 0)))
    }

    @Test
    fun routeAcknowledgementIsParsed() {
        val ack = VescProtocol.parseAck(byteArrayOf(0x12, 0x00, 0x34, 0x12, 0x00, 0x00))!!
        assertTrue(ack.tile)
        assertEquals(VescProtocol.ACK_OK, ack.result)
        assertEquals(0x1234, ack.seq)
        assertNull(VescProtocol.parseAck(byteArrayOf(0x10, 0, 0, 0, 0, 0)))
    }

    @Test
    fun destinationAndZoomNotificationsAreParsed() {
        val dest = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
            .put(0x13)
            .putInt(500619000)
            .putInt(199368000)
            .array()
        val parsed = VescProtocol.parseDestination(dest)!!
        assertEquals(50.0619, parsed.lat, 1e-7)
        assertEquals(19.9368, parsed.lon, 1e-7)

        assertEquals(16, VescProtocol.parseZoom(byteArrayOf(0x15, 0x10)))
        assertNull(VescProtocol.parseZoom(byteArrayOf(0x10, 0x10)))
    }

    @Test
    fun helloAndStopAreSingleBytes() {
        assertArrayEquals(byteArrayOf(0x04), VescProtocol.hello())
        assertArrayEquals(byteArrayOf(0x03), VescProtocol.stop())
    }
}
