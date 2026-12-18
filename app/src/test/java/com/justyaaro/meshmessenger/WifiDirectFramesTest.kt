package com.justyaaro.meshmessenger

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiDirectFramesTest {

    @Test
    fun packetFrameRoundTrips() {
        val packet = Packet(
            ttl = 3,
            messageId = 0x123456,
            senderId = "K7X29QPD",
            recipientId = "ABCD2345",
            chunkIndex = 1,
            chunkTotal = 4,
            payload = "hello mesh".toByteArray(Charsets.UTF_8)
        ).encode()
        val frame = WifiDirectFrames.encode(
            WifiDirectFrames.TYPE_PACKET, packet
        )
        // 4-byte length (type + payload), then type, then payload.
        val length = ((frame[0].toInt() and 0xFF) shl 24) or
            ((frame[1].toInt() and 0xFF) shl 16) or
            ((frame[2].toInt() and 0xFF) shl 8) or
            (frame[3].toInt() and 0xFF)
        assertEquals(packet.size + 1, length)
        assertEquals(frame.size, length + 4)
        assertEquals(WifiDirectFrames.TYPE_PACKET, frame[4])
        assertArrayEquals(packet, frame.copyOfRange(5, frame.size))
        // And the payload still decodes as a normal mesh packet.
        val decoded = Packet.decode(frame.copyOfRange(5, frame.size))
        assertEquals("K7X29QPD", decoded?.senderId)
        assertEquals("ABCD2345", decoded?.recipientId)
    }

    @Test
    fun helloFrameCarriesMeshId() {
        val frame = WifiDirectFrames.encode(
            WifiDirectFrames.TYPE_HELLO,
            "K7X29QPD".toByteArray(Charsets.UTF_8)
        )
        assertEquals(WifiDirectFrames.TYPE_HELLO, frame[4])
        assertEquals(
            "K7X29QPD",
            String(frame.copyOfRange(5, frame.size), Charsets.UTF_8)
        )
    }

    @Test
    fun saneLengthBounds() {
        assertFalse(WifiDirectFrames.isSaneLength(0))
        assertFalse(WifiDirectFrames.isSaneLength(-1))
        assertTrue(WifiDirectFrames.isSaneLength(1))
        assertTrue(
            WifiDirectFrames.isSaneLength(
                WifiDirectFrames.MAX_FRAME_BYTES
            )
        )
        assertFalse(
            WifiDirectFrames.isSaneLength(
                WifiDirectFrames.MAX_FRAME_BYTES + 1
            )
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun oversizedFrameRejected() {
        WifiDirectFrames.encode(
            WifiDirectFrames.TYPE_PACKET,
            ByteArray(WifiDirectFrames.MAX_FRAME_BYTES)
        )
    }
}
