package com.justyaaro.meshmessenger

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wire format + packet fragmentation (pure JVM: Packet/Wire/Identity
 * helpers touch no Android framework APIs).
 */
class WirePacketTest {

    private val alice = "K7X29QPD"
    private val bob = "ABCDEFGH"

    // ------------------------------------------------------------- packet

    @Test
    fun `packet encode decode round trip`() {
        val packet = Packet(
            ttl = 5, messageId = 0xABCDEF, senderId = alice,
            recipientId = bob, chunkIndex = 2, chunkTotal = 4,
            payload = "hello mesh".toByteArray(Charsets.UTF_8)
        )
        val decoded = Packet.decode(packet.encode())
        assertNotNull(decoded)
        assertEquals(5, decoded!!.ttl)
        assertEquals(0xABCDEF, decoded.messageId)
        assertEquals(alice, decoded.senderId)
        assertEquals(bob, decoded.recipientId)
        assertEquals(2, decoded.chunkIndex)
        assertEquals(4, decoded.chunkTotal)
        assertArrayEquals(packet.payload, decoded.payload)
    }

    @Test
    fun `special recipient ids survive packing`() {
        for (recipient in listOf(Wire.SOS_RECIPIENT, Wire.CHANNEL_RECIPIENT)) {
            val packets = Packet.fragment(alice, recipient, "sos", 220)
            assertNotNull(packets)
            assertEquals(
                recipient,
                Packet.decode(packets!![0].encode())!!.recipientId
            )
        }
    }

    @Test
    fun `fragment and reassemble long utf8 text`() {
        val text = "Mesh ".repeat(60) + "اردو हिन्दी বাংলা မြန်မာ"
        val packets = Packet.fragment(alice, bob, text, 64, fixedMessageId = 42)
        assertNotNull(packets)
        assertTrue(packets!!.size > 1)
        assertTrue(packets.all { it.chunkTotal == packets.size })
        assertTrue(packets.all { it.messageId == 42 })
        val reassembled = packets
            .map { Packet.decode(it.encode())!! }
            .sortedBy { it.chunkIndex }
            .fold(ByteArray(0)) { acc, p -> acc + p.payload }
        assertEquals(text, String(reassembled, Charsets.UTF_8))
    }

    @Test
    fun `fragment refuses more than max chunks`() {
        // 17 chunks of 8 legacy bytes cannot carry 200 bytes.
        assertNull(Packet.fragment(alice, bob, "x".repeat(200), 8))
        assertNotNull(Packet.fragment(alice, bob, "x".repeat(128), 8))
    }

    @Test
    fun `decode rejects garbage`() {
        assertNull(Packet.decode(ByteArray(0)))
        assertNull(Packet.decode(ByteArray(15)))
        val badMagic = Packet.fragment(alice, bob, "hi", 220)!![0].encode()
        badMagic[0] = 0x00
        assertNull(Packet.decode(badMagic))
        val badVersion = Packet.fragment(alice, bob, "hi", 220)!![0].encode()
        badVersion[1] = ((9 shl 4) or 5).toByte()
        assertNull(Packet.decode(badVersion))
    }

    @Test
    fun `relay decrements ttl only`() {
        val packet = Packet.fragment(alice, bob, "hi", 220, ttl = 3)!![0]
        val relayed = packet.relayed()
        assertEquals(2, relayed.ttl)
        assertEquals(packet.messageId, relayed.messageId)
        assertArrayEquals(packet.payload, relayed.payload)
    }

    @Test
    fun `identity format and normalize`() {
        assertEquals("K7X2-9QPD", Identity.format(alice))
        assertEquals(alice, Identity.normalize("k7x2-9qpd"))
        assertEquals(alice, Identity.normalize("K7X2 9QPD"))
        assertNull(Identity.normalize("short"))
        assertNull(Identity.normalize("K7X2-9QP0")) // 0 not in alphabet
    }

    // --------------------------------------------------------------- wire

    @Test
    fun `message payload round trip with disappear timer`() {
        val parsed = Wire.parse(
            Wire.message("uid1", "reply1", "quoted", "hello", 3600L)
        )
        assertNotNull(parsed)
        assertEquals(Wire.TYPE_MESSAGE, parsed!!.type)
        assertEquals(
            listOf("uid1", "reply1", "quoted", "hello", "3600"),
            parsed.fields
        )
    }

    @Test
    fun `field separator inside text cannot break framing`() {
        val parsed = Wire.parse(
            Wire.message("uid1", "", "", "a\u001Fb\u001Fc")
        )
        assertNotNull(parsed)
        assertEquals(5, parsed!!.fields.size)
        assertEquals("a b c", parsed.fields[3])
    }

    @Test
    fun `profile carries version gossip field`() {
        val parsed = Wire.parse(
            Wire.profile(
                "Alice", "about", "pub", "eph", "epoch1", "r2,g2", "7.0"
            )
        )
        assertNotNull(parsed)
        assertEquals(Wire.TYPE_PROFILE, parsed!!.type)
        assertEquals("Alice", parsed.fields[0])
        assertEquals("r2,g2", parsed.fields[5])
        assertEquals("7.0", parsed.fields[6])
        // Old-style profile without the field still parses (6 fields).
        val legacy = Wire.parse(Wire.profile("Alice", "about", "pub"))
        assertEquals(6, legacy!!.fields.size)
    }

    @Test
    fun `unknown and legacy payloads parse safely`() {
        assertNull(Wire.parse("plain legacy text"))
        assertNull(Wire.parse(""))
        val unknown = Wire.parse("\u0001Zfuture-field")
        assertNotNull(unknown)
        assertEquals('Z', unknown!!.type)
    }

    @Test
    fun `ack read typing edit delete reaction round trip`() {
        assertEquals(
            listOf("uid9", ""),
            Wire.parse(Wire.ack("uid9"))!!.fields
        )
        assertEquals(
            listOf("uid9"),
            Wire.parse(Wire.read("uid9"))!!.fields
        )
        assertEquals(
            Wire.TYPE_TYPING, Wire.parse(Wire.typing())!!.type
        )
        assertEquals(
            listOf("uid9", "new text"),
            Wire.parse(Wire.edit("uid9", "new text"))!!.fields
        )
        assertEquals(
            listOf("uid9"),
            Wire.parse(Wire.delete("uid9"))!!.fields
        )
        assertEquals(
            listOf("uid9", "👍"),
            Wire.parse(Wire.reaction("uid9", "👍"))!!.fields
        )
    }

    @Test
    fun `encrypted v2 envelope fields`() {
        val parsed = Wire.parse(
            Wire.encryptedV2("cipher", "epochA", "epochB", 17L)
        )
        assertEquals(Wire.TYPE_ENCRYPTED, parsed!!.type)
        assertEquals(
            listOf("cipher", "2", "epochA", "epochB", "17"),
            parsed.fields
        )
    }

    @Test
    fun `sos payload fields`() {
        val parsed = Wire.parse(
            Wire.sos("uid1", "help", "23.8103", "90.4125", "Dhaka")
        )
        assertEquals(Wire.TYPE_SOS, parsed!!.type)
        assertEquals(
            listOf("uid1", "help", "23.8103", "90.4125", "Dhaka"),
            parsed.fields
        )
    }
}
