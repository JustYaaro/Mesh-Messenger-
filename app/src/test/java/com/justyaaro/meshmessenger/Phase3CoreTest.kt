package com.justyaaro.meshmessenger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class Phase3CoreTest {

    // ------------------------------------------------------ media chunks

    @Test
    fun mediaChunksSplitAndReassembleOutOfOrder() {
        val data = "a".repeat(10_000) + "tail"
        val slices = MediaChunks.split(data)
        assertEquals(MediaChunks.chunkCount(data.length), slices.size)
        assertTrue(slices.all { it.length <= MediaChunks.SLICE_CHARS })
        // Reverse arrival order, with a duplicate slice re-sent.
        val received = mutableMapOf<Int, String>()
        for (index in slices.indices.reversed()) {
            received[index] = slices[index]
            received[index] = slices[index]
        }
        assertEquals(data, MediaChunks.reassemble(slices.size, received))
    }

    @Test
    fun mediaReassemblyWaitsForEveryChunkAndRejectsAbsurdTotals() {
        val slices = MediaChunks.split("x".repeat(5_000))
        val partial = slices.dropLast(1)
            .mapIndexed { index, slice -> index to slice }.toMap()
        assertNull(MediaChunks.reassemble(slices.size, partial))
        assertNull(MediaChunks.reassemble(0, emptyMap()))
        assertNull(
            MediaChunks.reassemble(
                MediaChunks.MAX_CHUNKS + 1,
                mapOf(0 to "x")
            )
        )
        assertFalse(MediaChunks.isComplete(4, 3))
        assertTrue(MediaChunks.isComplete(4, 4))
    }

    @Test
    fun mediaCapsFitChunkBudget() {
        // Worst case photo/voice at the caps must fit MAX_CHUNKS.
        val photoB64Length = (MediaChunks.MAX_PHOTO_BYTES * 4 + 2) / 3
        val voiceB64Length = (MediaChunks.MAX_VOICE_BYTES * 4 + 2) / 3
        assertTrue(
            MediaChunks.chunkCount(photoB64Length) <= MediaChunks.MAX_CHUNKS
        )
        assertTrue(
            MediaChunks.chunkCount(voiceB64Length) <= MediaChunks.MAX_CHUNKS
        )
    }

    // -------------------------------------------------------------- polls

    @Test
    fun pollTallyCountsOneVotePerVoterAndMovesChangedVotes() {
        var votes = emptyMap<String, Int>()
        votes = Polls.applyVote(votes, "alice", 0, 3)
        votes = Polls.applyVote(votes, "bob", 0, 3)
        votes = Polls.applyVote(votes, "carol", 2, 3)
        assertEquals(listOf(2, 0, 1), Polls.tally(3, votes))
        votes = Polls.applyVote(votes, "alice", 1, 3)
        assertEquals(listOf(1, 1, 1), Polls.tally(3, votes))
    }

    @Test
    fun pollRejectsInvalidVotesAndOptions() {
        val votes = Polls.applyVote(emptyMap(), "alice", 9, 3)
        assertTrue(votes.isEmpty())
        assertEquals(listOf(0, 0), Polls.tally(2, mapOf("x" to 7)))
        assertFalse(Polls.isValid("Q?", listOf("only")))
        assertFalse(Polls.isValid("", listOf("a", "b")))
        assertTrue(Polls.isValid("Q?", listOf("a", "b")))
        assertEquals(
            listOf("a", "b"),
            Polls.cleanOptions(listOf(" a ", "", "b"))
        )
    }

    // ---------------------------------------------------------- scheduling

    @Test
    fun scheduledDueCheck() {
        assertFalse(Scheduling.isDue(0L, 1_000L))
        assertFalse(Scheduling.isDue(2_000L, 1_000L))
        assertTrue(Scheduling.isDue(1_000L, 1_000L))
        assertTrue(Scheduling.isDue(500L, 1_000L))
        assertTrue(Scheduling.isPending(2_000L, 1_000L))
        assertFalse(Scheduling.isPending(0L, 1_000L))
    }

    // -------------------------------------------------------------- search

    @Test
    fun searchQueryParsesFilters() {
        val parsed = SearchQuery.parse(
            "hello from:Amina type:photo after:2026-12-01 before:2026-12-31"
        )
        assertEquals("hello", parsed.text)
        assertEquals("amina", parsed.from)
        assertEquals("photo", parsed.type)
        assertTrue(parsed.afterMs > 0L)
        assertTrue(parsed.beforeMs > parsed.afterMs)
        // Unknown key:value stays free text.
        assertEquals("meet at 10:30", SearchQuery.parse("meet at 10:30").text)
        assertTrue(SearchQuery.parse("").isEmpty())
    }

    @Test
    fun searchMatchesAppliesEveryFilter() {
        val query = SearchQuery.parse("from:amina type:poll")
        assertTrue(
            SearchQuery.matches(
                query, "Amina", MsgKind.POLL, "Lunch?", 1_000L, false
            )
        )
        assertFalse(
            SearchQuery.matches(
                query, "Amina", MsgKind.TEXT, "Lunch?", 1_000L, false
            )
        )
        assertFalse(
            SearchQuery.matches(
                query, "Bob", MsgKind.POLL, "Lunch?", 1_000L, false
            )
        )
        assertFalse(
            SearchQuery.matches(
                query, "Amina", MsgKind.POLL, "Lunch?", 1_000L, true
            )
        )
    }

    // -------------------------------------------------------------- backup

    @Test
    fun backupCryptoRoundTrips() {
        val plain = """{"identity":{"id":"K7X29QPD"},"store":{}}"""
        val envelope = BackupCrypto.encrypt(plain, "correct horse battery")
        assertTrue(envelope != null)
        assertTrue(BackupCrypto.isBackup(envelope!!))
        assertEquals(
            plain,
            BackupCrypto.decrypt(envelope, "correct horse battery")
        )
    }

    @Test
    fun backupCryptoRejectsWrongPassphraseAndTampering() {
        val envelope = BackupCrypto.encrypt("secret", "right-passphrase")!!
        assertNull(BackupCrypto.decrypt(envelope, "wrong-passphrase"))
        val lines = envelope.lines().toMutableList()
        val cipher = lines[3].toCharArray()
        cipher[0] = if (cipher[0] == 'A') 'B' else 'A'
        lines[3] = String(cipher)
        assertNull(
            BackupCrypto.decrypt(lines.joinToString("\n"), "right-passphrase")
        )
        assertNull(BackupCrypto.decrypt("not a backup", "right-passphrase"))
        assertNull(BackupCrypto.encrypt("x", "short"))
        assertFalse(BackupCrypto.isBackup("hello"))
    }

    // ----------------------------------------------------- channel signing

    @Test
    fun channelSignatureVerifiesAndDetectsTampering() {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        val pair = generator.generateKeyPair()
        val encoder = Base64.getEncoder()
        val privateB64 = encoder.encodeToString(pair.private.encoded)
        val publicB64 = encoder.encodeToString(pair.public.encoded)
        val data = ChannelSigning.signedData("CHAN1234", "aW5uZXI=")
        val signature = ChannelSigning.sign(privateB64, data)
        assertTrue(signature != null)
        assertTrue(ChannelSigning.verify(publicB64, data, signature!!))
        assertFalse(
            ChannelSigning.verify(
                publicB64,
                ChannelSigning.signedData("CHAN1234", "dGFtcGVy"),
                signature
            )
        )
        val other = generator.generateKeyPair()
        assertFalse(
            ChannelSigning.verify(
                encoder.encodeToString(other.public.encoded), data, signature
            )
        )
    }

    @Test
    fun stickerPacksAreBuiltIn() {
        assertTrue(Stickers.PACKS.isNotEmpty())
        assertTrue(Stickers.all().size >= 40)
        assertTrue(Stickers.all().all { it.isNotBlank() })
    }
}
