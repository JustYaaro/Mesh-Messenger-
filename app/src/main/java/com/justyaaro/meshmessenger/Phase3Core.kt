package com.justyaaro.meshmessenger

import java.security.KeyFactory
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure (no Android) Phase 3 logic, unit-tested on the JVM: media
 * chunking/reassembly, poll tally, scheduled-message due checks,
 * global-search query parsing, channel announcement signing and the
 * encrypted-backup cipher. Android glue lives in MeshEngine,
 * ChatActivity, MainActivity and Backup.
 */

/** Message kinds stored in [ChatMessage.kind]. */
object MsgKind {
    const val TEXT = "text"
    const val PHOTO = "photo"
    const val VOICE = "voice"
    const val LOCATION = "location"
    const val CONTACT = "contact"
    const val POLL = "poll"
    const val STICKER = "sticker"
    const val SOS = "sos"
    const val CHANNEL = "channel"
}

/**
 * Photo/voice transfer sizing. One wire payload fragments into at most
 * Packet.MAX_CHUNKS (16) BLE advertisements of ~220 payload bytes on
 * extended-advertising phones (~3.5 KB on air). After base64 + E2E
 * encryption overhead, a 1600-char base64 slice per wire message keeps
 * every chunk comfortably inside that limit (~11 fragments). A 48 KB
 * photo is therefore ~40 wire messages / ~440 fragments: minutes over
 * BLE through relays, much faster when Wi-Fi Aware peers are present.
 * Legacy (non-extended) phones cannot carry media at all and the UI
 * says so instead of queueing something that can never fragment.
 */
object MediaChunks {
    const val SLICE_CHARS = 1600
    const val MAX_PHOTO_BYTES = 48 * 1024
    const val MAX_VOICE_BYTES = 40 * 1024
    const val MAX_VOICE_MS = 20_000L
    const val MAX_CHUNKS = 64
    /** Joined base64 ceiling accepted from a sender (~67 KB raw). */
    const val MAX_JOINED_CHARS = 90_000

    /** Splits base64 [data] into ordered slices; empty data -> one empty slice. */
    fun split(data: String, sliceChars: Int = SLICE_CHARS): List<String> {
        require(sliceChars > 0) { "slice size must be positive" }
        if (data.isEmpty()) return listOf("")
        return data.chunked(sliceChars)
    }

    fun chunkCount(dataLength: Int, sliceChars: Int = SLICE_CHARS): Int =
        maxOf(1, (dataLength + sliceChars - 1) / sliceChars)

    /**
     * Reassembles slices received in any order (duplicates ignored by
     * the caller's map). Returns null until every index 0 until
     * [total] is present, or when [total] is outside sane bounds.
     */
    fun reassemble(total: Int, slices: Map<Int, String>): String? {
        if (total < 1 || total > MAX_CHUNKS) return null
        if (slices.size < total) return null
        val joined = StringBuilder()
        for (index in 0 until total) {
            val slice = slices[index] ?: return null
            if (slice.length > MAX_JOINED_CHARS) return null
            joined.append(slice)
            if (joined.length > MAX_JOINED_CHARS) return null
        }
        return joined.toString()
    }

    fun isComplete(total: Int, received: Int): Boolean =
        total in 1..MAX_CHUNKS && received >= total
}

/** Poll arithmetic: one vote per voter, changing a vote moves it. */
object Polls {
    const val MAX_OPTIONS = 6
    const val MIN_OPTIONS = 2

    /** Normalizes user-entered options: trimmed, non-blank, capped. */
    fun cleanOptions(raw: List<String>): List<String> =
        raw.map { it.trim().take(60) }.filter { it.isNotEmpty() }
            .take(MAX_OPTIONS)

    fun isValid(question: String, options: List<String>): Boolean =
        question.isNotBlank() && options.size in MIN_OPTIONS..MAX_OPTIONS

    /**
     * Tallies [votes] (voterId -> option index) into per-option
     * counts. Out-of-range votes are ignored, never crash the tally.
     */
    fun tally(optionCount: Int, votes: Map<String, Int>): List<Int> {
        val counts = MutableList(maxOf(0, optionCount)) { 0 }
        for (choice in votes.values) {
            if (choice in counts.indices) counts[choice]++
        }
        return counts
    }

    /** Applies/replaces one voter's choice; invalid choice = no change. */
    fun applyVote(
        votes: Map<String, Int>, voterId: String, choice: Int, optionCount: Int
    ): Map<String, Int> =
        if (voterId.isBlank() || choice !in 0 until optionCount) votes
        else votes + (voterId to choice)
}

/** Scheduled messages: stored locally, sent by the engine when due. */
object Scheduling {
    fun isDue(scheduledAtMs: Long, nowMs: Long): Boolean =
        scheduledAtMs > 0L && nowMs >= scheduledAtMs

    fun isPending(scheduledAtMs: Long, nowMs: Long): Boolean =
        scheduledAtMs > nowMs
}

/**
 * Global search query syntax, on top of the plain text search:
 *   hello                 free text (also matches contact names/IDs)
 *   from:amina            only chats whose title contains "amina"
 *   type:photo|voice|poll|location|sticker|contact|sos|text
 *   after:2026-12-01      message date on/after that day
 *   before:2026-12-31     message date on/before that day
 * Unknown key:value tokens are treated as free text, so a message
 * containing a colon still searches normally.
 */
object SearchQuery {
    data class Parsed(
        val text: String = "",
        val from: String = "",
        val type: String = "",
        val afterMs: Long = 0L,
        val beforeMs: Long = 0L
    ) {
        fun isEmpty(): Boolean =
            text.isEmpty() && from.isEmpty() && type.isEmpty() &&
                afterMs == 0L && beforeMs == 0L
    }

    private val TYPES = setOf(
        MsgKind.TEXT, MsgKind.PHOTO, MsgKind.VOICE, MsgKind.POLL,
        MsgKind.LOCATION, MsgKind.STICKER, MsgKind.CONTACT, MsgKind.SOS
    )

    fun parse(raw: String): Parsed {
        var text = ""
        var from = ""
        var type = ""
        var after = 0L
        var before = 0L
        for (token in raw.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }) {
            val colon = token.indexOf(':')
            val key = if (colon > 0) token.substring(0, colon).lowercase() else ""
            val value = if (colon > 0) token.substring(colon + 1) else ""
            when {
                key == "from" && value.isNotEmpty() -> from = value.lowercase()
                key == "type" && value.lowercase() in TYPES -> type = value.lowercase()
                key == "after" && parseDay(value) != null -> after = parseDay(value)!!
                key == "before" && parseDay(value) != null ->
                    before = parseDay(value)!! + 24 * 60 * 60 * 1000L - 1L
                else -> text = if (text.isEmpty()) token else "$text $token"
            }
        }
        return Parsed(text.lowercase(), from, type, after, before)
    }

    private fun parseDay(value: String): Long? = try {
        val format = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        format.isLenient = false
        format.parse(value)?.time
    } catch (e: Exception) {
        null
    }

    /** True when one message satisfies every filter in [query]. */
    fun matches(
        query: Parsed, chatTitle: String, kind: String,
        messageText: String, timestampMs: Long, deleted: Boolean
    ): Boolean {
        if (deleted) return false
        if (query.from.isNotEmpty() &&
            !chatTitle.lowercase().contains(query.from)
        ) return false
        if (query.type.isNotEmpty() && kind != query.type) return false
        if (query.afterMs > 0L && timestampMs < query.afterMs) return false
        if (query.beforeMs > 0L && timestampMs > query.beforeMs) return false
        if (query.text.isNotEmpty() &&
            !messageText.lowercase().contains(query.text) &&
            !chatTitle.lowercase().contains(query.text)
        ) return false
        return true
    }
}

/** Built-in offline sticker packs: large emoji, no assets to transfer. */
object Stickers {
    val PACKS: List<Pair<String, List<String>>> = listOf(
        "Faces" to listOf(
            "😀", "😂", "🥰", "😎", "🤔", "😴", "😢", "😡",
            "🥳", "🤯", "🫡", "🙏"
        ),
        "Hands" to listOf(
            "👍", "👎", "👏", "🙌", "🤝", "✌️", "🫶", "💪",
            "👌", "🤞", "🖖", "✊"
        ),
        "Hearts" to listOf(
            "❤️", "🧡", "💛", "💚", "💙", "💜", "🖤", "🤍",
            "💔", "💖", "💯", "🔥"
        ),
        "Things" to listOf(
            "🎉", "🎂", "☕", "🍚", "🌧️", "☀️", "🌙", "⭐",
            "🚑", "🏠", "📍", "✅"
        )
    )

    fun all(): List<String> = PACKS.flatMap { it.second }
}

/**
 * Channel announcement signatures. The identity key in the Android
 * Keystore is agreement-only and cannot sign, so channels use a
 * separate software EC P-256 signing keypair (stored vault-encrypted,
 * see Crypto). Receivers pin the first public key seen for a channel
 * (trust on first use) and drop announcements signed by any other key.
 */
object ChannelSigning {
    fun sign(privateKeyB64: String, data: String): String? = try {
        val key: PrivateKey = KeyFactory.getInstance("EC").generatePrivate(
            PKCS8EncodedKeySpec(Base64.getDecoder().decode(privateKeyB64))
        )
        val signature = Signature.getInstance("SHA256withECDSA")
        signature.initSign(key)
        signature.update(data.toByteArray(Charsets.UTF_8))
        Base64.getEncoder().encodeToString(signature.sign())
    } catch (e: Exception) {
        null
    }

    fun verify(publicKeyB64: String, data: String, signatureB64: String): Boolean =
        try {
            val key: PublicKey = KeyFactory.getInstance("EC").generatePublic(
                X509EncodedKeySpec(Base64.getDecoder().decode(publicKeyB64))
            )
            val signature = Signature.getInstance("SHA256withECDSA")
            signature.initVerify(key)
            signature.update(data.toByteArray(Charsets.UTF_8))
            signature.verify(Base64.getDecoder().decode(signatureB64))
        } catch (e: Exception) {
            false
        }

    /** The exact string that gets signed for one announcement. */
    fun signedData(channelId: String, innerB64: String): String =
        "mesh-channel-v1|$channelId|$innerB64"
}

/**
 * Encrypted backup cipher: PBKDF2-HMAC-SHA256 (210k iterations,
 * 16-byte salt) -> AES-256-GCM. File form is a small text envelope so
 * a backup is recognisable and future versions can migrate it:
 *   MESHBACKUP1
 *   <base64 salt>
 *   <base64 iv>
 *   <base64 ciphertext>
 * The passphrase is the only protection once the file leaves the
 * phone — the backup contains the Mesh ID and chats (see Backup).
 */
object BackupCrypto {
    const val HEADER = "MESHBACKUP1"
    const val ITERATIONS = 210_000
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    const val MIN_PASSPHRASE = 8

    fun encrypt(plaintext: String, passphrase: String): String? {
        if (passphrase.length < MIN_PASSPHRASE) return null
        return try {
            val random = SecureRandom()
            val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
            val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE, deriveKey(passphrase, salt),
                GCMParameterSpec(128, iv)
            )
            val encoder = Base64.getEncoder()
            listOf(
                HEADER,
                encoder.encodeToString(salt),
                encoder.encodeToString(iv),
                encoder.encodeToString(
                    cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
                )
            ).joinToString("\n")
        } catch (e: Exception) {
            null
        }
    }

    /** Null on wrong passphrase, tampering, or a non-backup file. */
    fun decrypt(envelope: String, passphrase: String): String? {
        return try {
            val lines = envelope.trim().lines().map { it.trim() }
                .filter { it.isNotEmpty() }
            if (lines.size != 4 || lines[0] != HEADER) return null
            val decoder = Base64.getDecoder()
            val salt = decoder.decode(lines[1])
            val iv = decoder.decode(lines[2])
            val ciphertext = decoder.decode(lines[3])
            if (salt.isEmpty() || iv.size != IV_BYTES || ciphertext.isEmpty()) {
                return null
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, deriveKey(passphrase, salt),
                GCMParameterSpec(128, iv)
            )
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }

    fun isBackup(envelope: String): Boolean =
        envelope.trimStart().startsWith(HEADER)

    private fun deriveKey(passphrase: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(
            passphrase.toCharArray(), salt, ITERATIONS, 256
        )
        val encoded = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec).encoded
        return SecretKeySpec(encoded, "AES")
    }
}
