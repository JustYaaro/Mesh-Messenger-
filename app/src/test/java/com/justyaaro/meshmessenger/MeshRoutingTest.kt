package com.justyaaro.meshmessenger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MeshRoutingTest {

    @Test
    fun sparseMeshAlwaysRelays() {
        assertEquals(1.0, MeshRouting.relayProbability(2, -60, false, false), 0.0)
        assertTrue(MeshRouting.shouldRelay("a|1|0", "K7X29QPD", 1, -60, false, false))
    }

    @Test
    fun frontierAndRecipientNearbyAlwaysRelay() {
        // Weak signal at the edge of range, even in a crowd.
        assertEquals(1.0, MeshRouting.relayProbability(30, -95, false, false), 0.0)
        // Recipient heard recently: likely the last hop.
        assertEquals(1.0, MeshRouting.relayProbability(30, -50, true, false), 0.0)
    }

    @Test
    fun denseCrowdThinsRelaysButKeepsSome() {
        val p = MeshRouting.relayProbability(30, -70, false, false)
        assertTrue(p in 0.2..0.5)
        var relays = 0
        for (i in 0 until 200) {
            if (MeshRouting.shouldRelay("s|7|0", "PHONE%03d".format(i), 30, -70, false, false)) {
                relays++
            }
        }
        // A subset relays: not nobody, not everybody.
        assertTrue("relays=$relays", relays in 20..140)
    }

    @Test
    fun relayDecisionIsDeterministicPerPhone() {
        val first = MeshRouting.shouldRelay("s|9|1", "K7X29QPD", 25, -70, false, false)
        repeat(10) {
            assertEquals(
                first,
                MeshRouting.shouldRelay("s|9|1", "K7X29QPD", 25, -70, false, false)
            )
        }
    }

    @Test
    fun adaptiveTtl() {
        assertEquals(8, MeshRouting.initialTtl(1, false))
        assertEquals(Packet.DEFAULT_TTL, MeshRouting.initialTtl(10, false))
        assertEquals(4, MeshRouting.initialTtl(40, false))
        assertEquals(3, MeshRouting.initialTtl(1, true))
    }

    @Test
    fun carryBackoffGrows() {
        assertTrue(MeshRouting.carryIntervalMs(0) < MeshRouting.carryIntervalMs(2))
        assertTrue(MeshRouting.carryIntervalMs(2) < MeshRouting.carryIntervalMs(5))
    }

    @Test
    fun packetRoundTripWithTtl() {
        val packets = Packet.fragment(
            "K7X29QPD", "EGER6CMZ", "hello mesh", 220, fixedMessageId = 42, ttl = 8
        )!!
        val decoded = Packet.decode(packets[0].encode())!!
        assertEquals(8, decoded.ttl)
        assertEquals("K7X29QPD", decoded.senderId)
        assertEquals("EGER6CMZ", decoded.recipientId)
        assertEquals("hello mesh", String(decoded.payload, Charsets.UTF_8))
        assertEquals(7, decoded.relayed().ttl)
    }
}
