package com.justyaaro.meshmessenger

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure (no Android) security primitives, unit-tested on the JVM.
 *
 * Forward secrecy design (see Crypto.kt for the full picture):
 * a per-contact, per-direction symmetric hash chain ("ratchet") seeded
 * from an epoch root secret that includes an ephemeral-ephemeral ECDH
 * contribution. Each payload uses a fresh message key derived from the
 * current chain key; the chain key then hashes forward and the old one
 * is discarded, so a later snapshot of the chain state cannot re-derive
 * keys for payloads already sent/received (their keys are gone), only
 * for future payloads in the same epoch.
 *
 * The chain alone would NOT give forward secrecy against compromise of
 * the long-term identity key if the root were derived from the static
 * ECDH secret alone (that root is recomputable). That is why the epoch
 * root also mixes in ephemeral keys that are rotated and deleted
 * (Crypto.kt): once both sides' ephemeral private keys for an epoch are
 * deleted, even both long-term keys together cannot recompute the root.
 */
object Ratchet {

    /** Largest counter jump we will derive skipped keys for in one step. */
    const val MAX_GAP = 4096L

    /** Skipped (out-of-order) message keys kept per chain at most. */
    const val MAX_SKIPPED = 512

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    /** HKDF-SHA256 (RFC 5869), zero salt, 32-byte output. */
    fun hkdfSha256(ikm: ByteArray, info: ByteArray): ByteArray {
        val prk = hmacSha256(ByteArray(32), ikm)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(info)
        mac.update(1.toByte())
        return mac.doFinal()
    }

    /**
     * Initial chain key for one direction of one epoch. The direction
     * label ("chain:<senderId>-><recipientId>") makes the two directions
     * independent chains, so both phones sending at once never collide
     * on the same counter/key.
     */
    fun initialChainKey(rootSecret: ByteArray, directionLabel: String): ByteArray =
        hkdfSha256(rootSecret, directionLabel.toByteArray(Charsets.UTF_8))

    /** Message key for the payload at the chain's current counter. */
    fun messageKey(chainKey: ByteArray): ByteArray =
        hmacSha256(chainKey, byteArrayOf(0x01))

    /** Next chain key; the old one must be discarded after use. */
    fun nextChainKey(chainKey: ByteArray): ByteArray =
        hmacSha256(chainKey, byteArrayOf(0x02))

    class Advance(
        val messageKey: ByteArray,
        /** Chain key positioned at target + 1. */
        val newChainKey: ByteArray,
        /** Message keys for counters in [nextCounter, target), for late arrivals. */
        val skipped: Map<Long, ByteArray>
    )

    /**
     * Derives the message key for [target] from a chain currently
     * positioned at [nextCounter], collecting skipped keys for the
     * counters in between (mesh delivery is lossy and out of order, and
     * store-carry-forward can deliver an old payload hours later).
     * Returns null when [target] is already past (its key is deleted —
     * that is the forward-secrecy point) or the gap is implausibly
     * large (forged counter / desync; deriving millions of HMACs on a
     * radio callback would be a denial of service).
     */
    fun advanceTo(
        chainKey: ByteArray,
        nextCounter: Long,
        target: Long,
        maxGap: Long = MAX_GAP
    ): Advance? {
        if (target < nextCounter) return null
        if (target - nextCounter > maxGap) return null
        var chain = chainKey
        val skipped = LinkedHashMap<Long, ByteArray>()
        var counter = nextCounter
        while (counter < target) {
            skipped[counter] = messageKey(chain)
            chain = nextChainKey(chain)
            counter++
        }
        val key = messageKey(chain)
        return Advance(key, nextChainKey(chain), skipped)
    }

    /**
     * Length-hiding padding for encrypted payloads: 2-byte big-endian
     * length, data, zero padding up to a multiple of [bucket]. Relay
     * phones then learn only a size bucket, not the exact message
     * length. Only applied to short payloads by the caller, where the
     * extra bytes still fit in one or two radio fragments.
     */
    fun pad(data: ByteArray, bucket: Int = 128): ByteArray {
        require(data.size <= 0xFFFF) { "payload too large to pad" }
        val total = ((data.size + 2 + bucket - 1) / bucket) * bucket
        val out = ByteArray(total)
        out[0] = (data.size shr 8).toByte()
        out[1] = data.size.toByte()
        data.copyInto(out, 2)
        return out
    }

    /** Inverse of [pad]; null when the length prefix is impossible. */
    fun unpad(data: ByteArray): ByteArray? {
        if (data.size < 2) return null
        val length = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
        if (length > data.size - 2) return null
        return data.copyOfRange(2, 2 + length)
    }
}

/** Salted, stretched PIN hashing for the app lock (PBKDF2-HMAC-SHA256). */
object PinHash {

    const val ITERATIONS = 120_000
    const val SALT_BYTES = 16
    private const val KEY_BITS = 256

    fun hash(pin: String, salt: ByteArray, iterations: Int = ITERATIONS): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, iterations, KEY_BITS)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec).encoded
    }

    /** Constant-time comparison so timing does not leak the hash. */
    fun verify(
        pin: String,
        salt: ByteArray,
        expected: ByteArray,
        iterations: Int = ITERATIONS
    ): Boolean {
        if (pin.isEmpty() || expected.isEmpty()) return false
        return MessageDigest.isEqual(hash(pin, salt, iterations), expected)
    }

    /** App-lock PINs are 4-8 digits. */
    fun isValidPin(pin: String): Boolean =
        pin.length in 4..8 && pin.all { it.isDigit() }
}

/**
 * Compact EC P-256 public-key encoding for profile packets.
 *
 * A profile packet carries the long-term key AND an ephemeral key as
 * base64 X.509 (124 chars each), ~290 bytes total. On a phone whose
 * BLE fragment payload is tiny (legacy advertising: 8 bytes, at most
 * 16 fragments = 128 bytes) that profile can never fragment, so it
 * silently never airs — and the peer, never receiving our key, drops
 * every encrypted message we send while their plaintext messages to
 * us arrive fine (one-way chat after a QR add).
 *
 * The compact form drops the fixed 26-byte X.509 header and keeps
 * only the 65-byte uncompressed point: "!" + base64(point) = 89
 * chars. Receivers expand it back to the exact X.509 form before
 * storing, so stored keys and ECDH are unchanged. Only used when
 * the full profile cannot fragment on this phone; older versions
 * that cannot expand it receive nothing they could use before
 * either (the full profile never reached them), so no regression.
 */
object CompactKey {

    private const val MARKER = "!"

    // X.509 SubjectPublicKeyInfo header for EC P-256, before the
    // 65-byte uncompressed point (0x04 || X || Y).
    private val X509_PREFIX = byteArrayOf(
        0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2A, 0x86.toByte(),
        0x48, 0xCE.toByte(), 0x3D, 0x02, 0x01, 0x06, 0x08, 0x2A,
        0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x03, 0x01, 0x07,
        0x03, 0x42, 0x00
    )

    /** Base64 X.509 -> "!" + base64(point); null if not a P-256 key. */
    fun compact(x509B64: String): String? {
        val raw = try {
            java.util.Base64.getDecoder().decode(x509B64)
        } catch (e: Exception) {
            return null
        }
        if (raw.size != X509_PREFIX.size + 65) return null
        if (!raw.copyOfRange(0, X509_PREFIX.size).contentEquals(X509_PREFIX)) {
            return null
        }
        val point = raw.copyOfRange(X509_PREFIX.size, raw.size)
        if (point[0] != 0x04.toByte()) return null
        return MARKER + java.util.Base64.getEncoder().encodeToString(point)
    }

    /**
     * Wire key field -> base64 X.509 for storage/ECDH. Plain X.509
     * fields pass through unchanged; a malformed compact field
     * returns null so the caller treats the key as absent instead
     * of storing garbage.
     */
    fun expand(field: String): String? {
        if (!field.startsWith(MARKER)) return field
        val point = try {
            java.util.Base64.getDecoder().decode(field.substring(1))
        } catch (e: Exception) {
            return null
        }
        if (point.size != 65 || point[0] != 0x04.toByte()) return null
        return java.util.Base64.getEncoder()
            .encodeToString(X509_PREFIX + point)
    }
}

/** Disappearing-message expiry arithmetic. */
object Disappearing {

    /** Timer choices offered in the UI, seconds; 0 = off. */
    val OPTIONS_SECONDS = listOf(0L, 300L, 3600L, 86_400L, 604_800L)

    /**
     * Absolute expiry for a message stored at [storedAtMs] under a
     * [timerSeconds] timer; 0 means "never expires". The receiver
     * starts its clock at receipt (phones' clocks may disagree, and a
     * carried message may legitimately arrive hours after sending).
     */
    fun expiresAt(storedAtMs: Long, timerSeconds: Long): Long =
        if (timerSeconds <= 0L) 0L else storedAtMs + timerSeconds * 1000L

    fun isExpired(expiresAtMs: Long, nowMs: Long): Boolean =
        expiresAtMs > 0L && nowMs >= expiresAtMs
}
