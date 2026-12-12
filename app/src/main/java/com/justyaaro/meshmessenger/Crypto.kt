package com.justyaaro.meshmessenger

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-end encryption for Mesh Messenger.
 *
 * Design (Phase 2):
 * - Each install generates a long-term EC P-256 identity keypair. The
 *   private key lives in the Android Keystore (hardware-backed where the
 *   phone supports it) and never leaves the device. If Keystore EC key
 *   agreement is unavailable on some device, we fall back to a software
 *   keypair kept in app-private storage — still never transmitted.
 * - The public key (X.509, base64) is shared in profile packets and QR
 *   codes. Pairwise shared secret = ECDH, then HKDF-SHA256 (implemented
 *   below, RFC 5869) with info "mesh-messenger-e2e-v1" gives an
 *   AES-256 key. Messages are AES-256-GCM with a random 12-byte IV;
 *   wire form is base64(IV || ciphertext+tag).
 * - Group chats use a random 256-bit group key, distributed to each
 *   member inside the pairwise-encrypted channel, same AES-GCM format.
 *
 * Honest limitations: no forward secrecy / ratchet yet (compromise of a
 * long-term key exposes past messages to that contact), and relay phones
 * can still see metadata (sender/recipient Mesh IDs, timing, size) —
 * only the content is encrypted.
 */
object Crypto {

    private const val KEYSTORE_ALIAS = "mesh_identity_ec"
    private const val PREFS = "mesh_crypto"
    private const val KEY_SOFTWARE_PRIVATE = "software_private_b64"
    private const val KEY_SOFTWARE_PUBLIC = "software_public_b64"
    private const val INFO = "mesh-messenger-e2e-v1"

    // ------------------------------------------------------------ identity

    /** Base64 X.509 public key for this install, generating keys if needed. */
    @Synchronized
    fun myPublicKeyB64(context: Context): String {
        keystorePublicKey()?.let { return b64(it.encoded) }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getString(KEY_SOFTWARE_PUBLIC, null)?.let { return it }
        // Keystore unavailable: software fallback in app-private storage.
        val pair = generateSoftwareKeyPair()
        prefs.edit()
            .putString(KEY_SOFTWARE_PRIVATE, b64(pair.private.encoded))
            .putString(KEY_SOFTWARE_PUBLIC, b64(pair.public.encoded))
            .apply()
        return b64(pair.public.encoded)
    }

    private fun keystorePublicKey(): PublicKey? {
        return try {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (!ks.containsAlias(KEYSTORE_ALIAS)) {
                val generator = KeyPairGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore"
                )
                val spec = KeyGenParameterSpec.Builder(
                    KEYSTORE_ALIAS, KeyProperties.PURPOSE_AGREE_KEY
                )
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .build()
                generator.initialize(spec)
                generator.generateKeyPair()
            }
            ks.getCertificate(KEYSTORE_ALIAS)?.publicKey
        } catch (e: Exception) {
            null
        }
    }

    private fun myPrivateKey(context: Context): PrivateKey? {
        try {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (ks.getKey(KEYSTORE_ALIAS, null) as? PrivateKey)?.let { return it }
        } catch (e: Exception) {
            // fall through to software key
        }
        val encoded = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_SOFTWARE_PRIVATE, null) ?: return null
        return try {
            KeyFactory.getInstance("EC")
                .generatePrivate(java.security.spec.PKCS8EncodedKeySpec(unb64(encoded)))
        } catch (e: Exception) {
            null
        }
    }

    private fun generateSoftwareKeyPair(): java.security.KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        return generator.generateKeyPair()
    }

    // -------------------------------------------------------- pairwise E2E

    /** True when we hold [contactId]'s public key, so E2E is possible. */
    fun hasKeyFor(context: Context, contactId: String): Boolean =
        Store.contact(context, contactId)?.pubKey?.isNotBlank() == true

    private fun sharedKey(context: Context, contactId: String): ByteArray? {
        val theirB64 = Store.contact(context, contactId)?.pubKey ?: return null
        if (theirB64.isBlank()) return null
        return try {
            val theirKey = KeyFactory.getInstance("EC")
                .generatePublic(X509EncodedKeySpec(unb64(theirB64)))
            val agreement = KeyAgreement.getInstance("ECDH")
            agreement.init(myPrivateKey(context) ?: return null)
            agreement.doPhase(theirKey, true)
            hkdfSha256(agreement.generateSecret(), INFO.toByteArray(Charsets.UTF_8))
        } catch (e: Exception) {
            null
        }
    }

    /** Encrypts [plaintext] for a contact; null when no key is known yet. */
    fun encryptFor(context: Context, contactId: String, plaintext: String): String? {
        val key = sharedKey(context, contactId) ?: return null
        return aesGcmEncrypt(key, plaintext.toByteArray(Charsets.UTF_8))
    }

    /** Decrypts a payload from a contact; null on failure / unknown key. */
    fun decryptFrom(context: Context, contactId: String, payloadB64: String): String? {
        val key = sharedKey(context, contactId) ?: return null
        val plain = aesGcmDecrypt(key, payloadB64) ?: return null
        return String(plain, Charsets.UTF_8)
    }

    // ------------------------------------------------------------- groups

    fun newGroupKeyB64(): String {
        val key = ByteArray(32)
        SecureRandom().nextBytes(key)
        return b64(key)
    }

    fun encryptWithGroupKey(groupKeyB64: String, plaintext: String): String? = try {
        aesGcmEncrypt(unb64(groupKeyB64), plaintext.toByteArray(Charsets.UTF_8))
    } catch (e: Exception) {
        null
    }

    fun decryptWithGroupKey(groupKeyB64: String, payloadB64: String): String? = try {
        aesGcmDecrypt(unb64(groupKeyB64), payloadB64)?.let { String(it, Charsets.UTF_8) }
    } catch (e: Exception) {
        null
    }

    // -------------------------------------------------------- safety number

    /**
     * Human-comparable fingerprint of both public keys, Signal-style:
     * 12 groups of 5 digits. Same on both phones when keys match.
     */
    fun safetyNumber(context: Context, contactId: String): String? {
        val theirs = Store.contact(context, contactId)?.pubKey ?: return null
        if (theirs.isBlank()) return null
        val mine = myPublicKeyB64(context)
        val joined = listOf(mine, theirs).sorted().joinToString("|")
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(joined.toByteArray(Charsets.UTF_8))
        val digits = StringBuilder()
        var i = 0
        while (digits.length < 60) {
            val value = ((digest[i % digest.size].toInt() and 0xFF) shl 8) or
                (digest[(i + 1) % digest.size].toInt() and 0xFF)
            digits.append(String.format("%05d", value % 100000))
            i += 2
        }
        return digits.toString().chunked(5).joinToString(" ")
    }

    // ------------------------------------------------------------ primitives

    private fun aesGcmEncrypt(key: ByteArray, plain: ByteArray): String {
        val iv = ByteArray(12)
        SecureRandom().nextBytes(iv)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        return b64(iv + cipher.doFinal(plain))
    }

    private fun aesGcmDecrypt(key: ByteArray, payloadB64: String): ByteArray? = try {
        val raw = unb64(payloadB64)
        if (raw.size <= 12) null else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, raw.copyOfRange(0, 12))
            )
            cipher.doFinal(raw.copyOfRange(12, raw.size))
        }
    } catch (e: Exception) {
        null
    }

    /** HKDF-SHA256 (RFC 5869), zero salt, 32-byte output. */
    private fun hkdfSha256(ikm: ByteArray, info: ByteArray): ByteArray {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(info)
        mac.update(1.toByte())
        return mac.doFinal()
    }

    fun b64(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)
    fun unb64(text: String): ByteArray = Base64.decode(text, Base64.NO_WRAP)
}
