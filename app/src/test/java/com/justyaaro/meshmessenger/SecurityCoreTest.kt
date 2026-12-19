package com.justyaaro.meshmessenger

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecurityCoreTest {

    private fun root(seed: Byte): ByteArray = ByteArray(32) { seed }

    @Test
    fun compactKeyRoundTripsRealP256Key() {
        val generator = java.security.KeyPairGenerator.getInstance("EC")
        generator.initialize(
            java.security.spec.ECGenParameterSpec("secp256r1")
        )
        val x509 = java.util.Base64.getEncoder()
            .encodeToString(generator.generateKeyPair().public.encoded)
        assertEquals(124, x509.length)
        val compact = CompactKey.compact(x509)
        assertNotNull(compact)
        assertEquals(89, compact!!.length)
        assertEquals(x509, CompactKey.expand(compact))
        // Plain X.509 fields pass through; garbage compact is absent.
        assertEquals(x509, CompactKey.expand(x509))
        assertNull(CompactKey.expand("!not-base64!!"))
        assertNull(CompactKey.compact("AAAA"))
    }

    @Test
    fun compactProfileFragmentsOnLegacyPayload() {
        // Regression: QR-add one-way chat. The full profile (two
        // X.509 keys) cannot fragment at the 8-byte legacy payload
        // (16 fragments max), so it never aired and the peer never
        // learned our key. The compact minimal profile must fit.
        val generator = java.security.KeyPairGenerator.getInstance("EC")
        generator.initialize(
            java.security.spec.ECGenParameterSpec("secp256r1")
        )
        val x509 = java.util.Base64.getEncoder()
            .encodeToString(generator.generateKeyPair().public.encoded)
        val full = Wire.profile("Yaaro", "about", x509, x509, "abcd1234", "r2,g2,m3", "7.2")
        assertNull(Packet.fragment("ABCDEFGH", "K7X29QPD", full, 8))
        val compact = Wire.profile(
            "Yaaro", "", CompactKey.compact(x509)!!, "", "", "r2,g2,m3", ""
        )
        assertNotNull(Packet.fragment("ABCDEFGH", "K7X29QPD", compact, 8))
    }

    @Test
    fun chainMessageKeysAreUniqueAndAdvance() {
        var chain = Ratchet.initialChainKey(root(1), "chain:A->B")
        val keys = mutableSetOf<String>()
        repeat(50) {
            val key = Ratchet.messageKey(chain)
            assertEquals(32, key.size)
            assertTrue(keys.add(key.joinToString(",") { it.toString() }))
            chain = Ratchet.nextChainKey(chain)
        }
    }

    @Test
    fun directionsAndRootsGiveIndependentChains() {
        val ab = Ratchet.initialChainKey(root(2), "chain:A->B")
        val ba = Ratchet.initialChainKey(root(2), "chain:B->A")
        val otherRoot = Ratchet.initialChainKey(root(3), "chain:A->B")
        assertFalse(ab.contentEquals(ba))
        assertFalse(ab.contentEquals(otherRoot))
    }

    @Test
    fun senderAndReceiverDeriveSameKeys() {
        // Sender walks the chain one by one; receiver jumps straight
        // to counter 5 and must land on the same message key, with
        // skipped keys matching the sender's earlier keys.
        var senderChain = Ratchet.initialChainKey(root(4), "chain:A->B")
        val senderKeys = mutableListOf<ByteArray>()
        repeat(6) {
            senderKeys.add(Ratchet.messageKey(senderChain))
            senderChain = Ratchet.nextChainKey(senderChain)
        }
        val receiverChain = Ratchet.initialChainKey(root(4), "chain:A->B")
        val advance = Ratchet.advanceTo(receiverChain, 0, 5)
        assertNotNull(advance)
        assertArrayEquals(senderKeys[5], advance!!.messageKey)
        for (counter in 0L until 5L) {
            assertArrayEquals(senderKeys[counter.toInt()], advance.skipped[counter])
        }
        // Receiver's next chain matches the sender's after 6 messages.
        assertArrayEquals(senderChain, advance.newChainKey)
    }

    @Test
    fun pastCounterIsGoneAndHugeGapRejected() {
        val chain = Ratchet.initialChainKey(root(5), "chain:A->B")
        // Already-consumed counter: its key was deleted (forward secrecy).
        assertNull(Ratchet.advanceTo(chain, nextCounter = 10, target = 9))
        assertNull(Ratchet.advanceTo(chain, nextCounter = 10, target = 3))
        // Forged/desynced huge counter must not trigger endless hashing.
        assertNull(
            Ratchet.advanceTo(chain, nextCounter = 0, target = Ratchet.MAX_GAP + 1)
        )
        assertNotNull(Ratchet.advanceTo(chain, nextCounter = 0, target = 0))
    }

    @Test
    fun hkdfIsDeterministicAndInfoBound() {
        val a = Ratchet.hkdfSha256(root(6), "info-a".toByteArray())
        val b = Ratchet.hkdfSha256(root(6), "info-a".toByteArray())
        val c = Ratchet.hkdfSha256(root(6), "info-b".toByteArray())
        assertArrayEquals(a, b)
        assertFalse(a.contentEquals(c))
        assertEquals(32, a.size)
    }

    @Test
    fun paddingRoundTripsAndBuckets() {
        for (size in listOf(0, 1, 10, 125, 126, 127, 200, 384)) {
            val data = ByteArray(size) { (it % 251).toByte() }
            val padded = Ratchet.pad(data)
            assertEquals(0, padded.size % 128)
            assertTrue(padded.size >= size + 2)
            assertArrayEquals(data, Ratchet.unpad(padded))
        }
        // Same bucket for different short lengths: exact length hidden.
        assertEquals(Ratchet.pad(ByteArray(5)).size, Ratchet.pad(ByteArray(100)).size)
        // Impossible length prefix is rejected, not truncated.
        assertNull(Ratchet.unpad(byteArrayOf(0x7F, 0x7F, 1, 2, 3)))
        assertNull(Ratchet.unpad(byteArrayOf(1)))
        assertNull(Ratchet.unpad(ByteArray(0)))
    }

    @Test
    fun pinHashVerifiesOnlyCorrectPin() {
        val salt = ByteArray(PinHash.SALT_BYTES) { it.toByte() }
        val hash = PinHash.hash("1234", salt, iterations = 1_000)
        assertTrue(PinHash.verify("1234", salt, hash, iterations = 1_000))
        assertFalse(PinHash.verify("1235", salt, hash, iterations = 1_000))
        assertFalse(PinHash.verify("", salt, hash, iterations = 1_000))
        // Different salt -> different hash for the same PIN.
        val otherSalt = ByteArray(PinHash.SALT_BYTES) { (it + 1).toByte() }
        assertFalse(
            hash.contentEquals(PinHash.hash("1234", otherSalt, iterations = 1_000))
        )
    }

    @Test
    fun pinFormatValidation() {
        assertTrue(PinHash.isValidPin("1234"))
        assertTrue(PinHash.isValidPin("12345678"))
        assertFalse(PinHash.isValidPin("123"))
        assertFalse(PinHash.isValidPin("123456789"))
        assertFalse(PinHash.isValidPin("12a4"))
        assertFalse(PinHash.isValidPin(""))
    }

    @Test
    fun disappearingExpiry() {
        assertEquals(0L, Disappearing.expiresAt(1_000L, 0L))
        assertEquals(0L, Disappearing.expiresAt(1_000L, -5L))
        assertEquals(301_000L, Disappearing.expiresAt(1_000L, 300L))
        assertFalse(Disappearing.isExpired(0L, Long.MAX_VALUE))
        assertFalse(Disappearing.isExpired(301_000L, 300_999L))
        assertTrue(Disappearing.isExpired(301_000L, 301_000L))
        assertTrue(Disappearing.isExpired(301_000L, 400_000L))
        assertTrue(0L in Disappearing.OPTIONS_SECONDS)
    }
}
