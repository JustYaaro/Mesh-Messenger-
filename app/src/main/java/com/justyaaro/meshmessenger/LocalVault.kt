package com.justyaaro.meshmessenger

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypted local storage: every sensitive SharedPreferences string
 * (contacts, messages, groups, group keys, ratchet state, identity,
 * carried packets, app-lock PIN hash) is wrapped with AES-256-GCM
 * under a key that lives in the Android Keystore (hardware-backed
 * where supported) and never leaves the phone. Stored form is
 * "meshvault1:" + base64(IV || ciphertext+tag), with the preference
 * file + key name bound as GCM associated data so values cannot be
 * swapped between keys.
 *
 * Migration: a legacy plaintext value is returned as-is on read and
 * rewritten encrypted on the next write (plus a proactive sweep in
 * [migrate]). Existing Mesh IDs, contacts, messages and keys are
 * preserved untouched — only their on-disk form changes.
 *
 * Failure policy — never lose data:
 * - If the Keystore is unavailable on some device, values are stored
 *   as plaintext exactly as before (the app keeps working; the README
 *   is honest that at-rest encryption then does not apply).
 * - If a vault value fails to decrypt (e.g. the Keystore key was
 *   destroyed outside the app), the ciphertext is preserved: reads
 *   return the caller's default and writes to that key are refused
 *   for the rest of the process instead of overwriting the only copy.
 *   Panic wipe / clearing app data is the recovery path.
 *
 * Note this protects data at rest against extraction of the app's
 * files (with allowBackup=false). It does not protect against someone
 * using the unlocked phone — that is what the app lock is for.
 */
object LocalVault {

    private const val ALIAS = "mesh_local_vault"
    private const val PREFIX = "meshvault1:"
    private const val PREV_SUFFIX = "#prev"

    /** prefsName|key -> (stored raw value, decrypted plaintext). */
    private val cache = HashMap<String, Pair<String, String>>()

    /** Keys whose ciphertext failed to decrypt; writes are refused. */
    private val failedKeys = HashSet<String>()

    @Volatile
    private var keyUnavailable = false

    private fun cacheKey(prefsName: String, key: String) = "$prefsName|$key"

    @Synchronized
    fun getString(
        prefs: SharedPreferences,
        prefsName: String,
        key: String,
        default: String?
    ): String? {
        val raw = prefs.getString(key, null) ?: return default
        if (!raw.startsWith(PREFIX)) return raw // legacy plaintext
        val ck = cacheKey(prefsName, key)
        cache[ck]?.let { (storedRaw, plain) -> if (storedRaw == raw) return plain }
        val plain = decrypt(prefsName, key, raw)
        if (plain == null) {
            failedKeys.add(ck)
            return default
        }
        cache[ck] = raw to plain
        return plain
    }

    /**
     * Encrypts and stores [value]. Returns false when the write was
     * refused to protect an undecryptable existing value.
     */
    @Synchronized
    fun putString(
        prefs: SharedPreferences,
        prefsName: String,
        key: String,
        value: String,
        commit: Boolean = false
    ): Boolean {
        val ck = cacheKey(prefsName, key)
        if (ck in failedKeys) return false
        val stored = encrypt(prefsName, key, value) ?: value
        val editor = prefs.edit().putString(key, stored)
        if (commit) {
            // Crash-safe queue support (Phase 5): keep the previous
            // committed value under "<key>#prev" in the same atomic
            // commit, so a torn/corrupt current value can be
            // recovered (see getPreviousString) instead of lost.
            val previous = prefs.getString(key, null)
            if (previous != null && previous != stored) {
                editor.putString(key + PREV_SUFFIX, previous)
            }
            editor.commit()
        } else {
            editor.apply()
        }
        if (stored.startsWith(PREFIX)) cache[ck] = stored to value
        else cache.remove(ck)
        return true
    }

    /**
     * The previous committed value for [key] (Phase 5 recovery), or
     * null when there is none or it no longer decrypts. The previous
     * copy was encrypted with [key]'s associated data, so it is
     * decrypted as [key], not as the "#prev" storage key.
     */
    @Synchronized
    fun getPreviousString(
        prefs: SharedPreferences,
        prefsName: String,
        key: String
    ): String? {
        val raw = prefs.getString(key + PREV_SUFFIX, null) ?: return null
        if (!raw.startsWith(PREFIX)) return raw
        return decrypt(prefsName, key, raw)
    }

    @Synchronized
    fun remove(prefs: SharedPreferences, prefsName: String, key: String) {
        cache.remove(cacheKey(prefsName, key))
        prefs.edit().remove(key).remove(key + PREV_SUFFIX).apply()
    }

    /**
     * Proactive migration sweep: rewrites any legacy plaintext values
     * among [keys] in encrypted form. Idempotent and cheap when
     * everything is already encrypted (prefix check only).
     */
    @Synchronized
    fun migrate(context: Context, prefsName: String, keys: List<String>) {
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        for (key in keys) {
            val raw = prefs.getString(key, null) ?: continue
            if (raw.startsWith(PREFIX) || raw.isEmpty()) continue
            putString(prefs, prefsName, key, raw)
        }
    }

    /** True when at-rest encryption is actually available on this phone. */
    fun isAvailable(): Boolean = !keyUnavailable && vaultKey() != null

    /** Deletes the vault key (panic wipe). Ciphertext left behind is dead. */
    @Synchronized
    fun deleteKey() {
        cache.clear()
        failedKeys.clear()
        keyUnavailable = false
        try {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (ks.containsAlias(ALIAS)) ks.deleteEntry(ALIAS)
        } catch (e: Exception) {
            // Best effort; prefs are cleared by the wipe as well.
        }
    }

    // ------------------------------------------------------------ internals

    private fun vaultKey(): SecretKey? {
        if (keyUnavailable) return null
        return try {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
            val generator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"
            )
            val spec = KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                // Not bound to device unlock: the mesh service must read
                // messages while the phone is locked to relay/notify.
                .build()
            generator.init(spec)
            generator.generateKey()
        } catch (e: Exception) {
            keyUnavailable = true
            null
        }
    }

    private fun encrypt(prefsName: String, key: String, plain: String): String? {
        val secret = vaultKey() ?: return null
        return try {
            val iv = ByteArray(12)
            SecureRandom().nextBytes(iv)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secret, GCMParameterSpec(128, iv))
            cipher.updateAAD("$prefsName|$key".toByteArray(Charsets.UTF_8))
            PREFIX + Base64.encodeToString(
                iv + cipher.doFinal(plain.toByteArray(Charsets.UTF_8)),
                Base64.NO_WRAP
            )
        } catch (e: Exception) {
            null
        }
    }

    private fun decrypt(prefsName: String, key: String, stored: String): String? {
        val secret = vaultKey() ?: return null
        return try {
            val raw = Base64.decode(stored.removePrefix(PREFIX), Base64.NO_WRAP)
            if (raw.size <= 12) return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, secret,
                GCMParameterSpec(128, raw.copyOfRange(0, 12))
            )
            cipher.updateAAD("$prefsName|$key".toByteArray(Charsets.UTF_8))
            String(cipher.doFinal(raw.copyOfRange(12, raw.size)), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }
}
