package com.justyaaro.meshmessenger

import android.content.Context
import org.json.JSONObject

/**
 * Encrypted backup export/import (Phase 3).
 *
 * The backup file is [BackupCrypto] ciphertext (PBKDF2 + AES-GCM,
 * user passphrase) around one JSON document holding:
 *  - identity: Mesh ID, display name, about — restoring keeps the
 *    same Mesh ID, so contacts can still reach this phone;
 *  - software identity + channel signing keys, when they exist;
 *  - contacts, groups (including group keys), channels, messages
 *    (including photo/voice data, starred, scheduled), drafts,
 *    unread counts, heard list and pending group invites;
 *  - plain settings (notifications, language, appearance, ...).
 *
 * Deliberately NOT included:
 *  - the Android Keystore identity private key: it is non-exportable
 *    by design. If this phone's identity lives in the Keystore,
 *    restoring on another phone keeps the Mesh ID but generates a
 *    fresh identity key — contacts will see the normal key-change
 *    warning and should re-verify the safety number;
 *  - ratchet/ephemeral state (forward secrecy: old chain keys stay
 *    deleted; chats re-key from fresh profile packets after restore);
 *  - the app-lock PIN hash and carried relay packets.
 *
 * Anyone with the file AND the passphrase gets the whole account
 * history above. The passphrase is the only protection once the file
 * leaves the phone; there is no recovery if it is forgotten.
 */
object Backup {

    private const val FORMAT_VERSION = 1

    /** Builds the encrypted backup text, or null on failure. */
    fun export(context: Context, passphrase: String): String? {
        return try {
            val keys = Crypto.exportableKeys(context)
            val identity = JSONObject()
                .put("id", Identity.myId(context))
                .put("name", Identity.myName(context))
                .put("about", Identity.myAbout(context))
                .put("softwarePrivate", keys.getOrNull(0) ?: "")
                .put("softwarePublic", keys.getOrNull(1) ?: "")
                .put("signPrivate", keys.getOrNull(2) ?: "")
                .put("signPublic", keys.getOrNull(3) ?: "")
                .put(
                    "keystoreIdentity",
                    (keys.getOrNull(0) ?: "").isBlank()
                )
            val store = JSONObject()
            for (key in Store.BACKUP_KEYS) {
                store.put(key, Store.rawValue(context, key))
            }
            val document = JSONObject()
                .put("format", FORMAT_VERSION)
                .put("exportedAt", System.currentTimeMillis())
                .put("identity", identity)
                .put("store", store)
                .put("settings", exportSettings(context))
            BackupCrypto.encrypt(document.toString(), passphrase)
        } catch (e: Exception) {
            null
        }
    }

    data class RestoreResult(
        val meshId: String,
        /** True when the identity key could not travel (Keystore). */
        val keyWillChange: Boolean
    )

    /**
     * Decrypts and restores a backup, replacing current chats/
     * contacts/identity. Returns null (and changes nothing) on a
     * wrong passphrase or a malformed file: everything is validated
     * before the first write.
     */
    fun import(
        context: Context, envelope: String, passphrase: String
    ): RestoreResult? {
        val plain = BackupCrypto.decrypt(envelope, passphrase) ?: return null
        val document = try {
            JSONObject(plain)
        } catch (e: Exception) {
            return null
        }
        if (document.optInt("format", 0) != FORMAT_VERSION) return null
        val identity = document.optJSONObject("identity") ?: return null
        val store = document.optJSONObject("store") ?: return null
        val meshId = identity.optString("id", "")
        if (meshId.length != Identity.ID_LENGTH ||
            meshId.any { it !in Identity.ALPHABET }
        ) return null
        // Validate store payloads parse before touching anything.
        for (key in Store.BACKUP_KEYS) {
            val raw = store.optString(key, "")
            if (raw.isEmpty()) continue
            try {
                if (raw.trimStart().startsWith("[")) {
                    org.json.JSONArray(raw)
                } else {
                    JSONObject(raw)
                }
            } catch (e: Exception) {
                return null
            }
        }
        val sameId = Identity.hasId(context) &&
            Identity.myId(context) == meshId
        val softwarePrivate = identity.optString("softwarePrivate", "")
        // Writes start here; all validation already passed.
        for (key in Store.BACKUP_KEYS) {
            val raw = store.optString(key, "")
            if (raw.isNotEmpty()) Store.restoreRawValue(context, key, raw)
        }
        Identity.restore(
            context, meshId,
            identity.optString("name", ""),
            identity.optString("about", "")
        )
        if (sameId && softwarePrivate.isBlank()) {
            // Restoring our own backup on the same phone: keep the
            // existing identity/signing keys exactly as they are.
        } else {
            Crypto.restoreExportableKeys(
                context,
                listOf(
                    softwarePrivate,
                    identity.optString("softwarePublic", ""),
                    identity.optString("signPrivate", ""),
                    identity.optString("signPublic", "")
                )
            )
        }
        document.optJSONObject("settings")?.let { importSettings(context, it) }
        return RestoreResult(
            meshId = meshId,
            keyWillChange = softwarePrivate.isBlank() && !sameId
        )
    }

    // Settings are plain (non-secret) preferences; copy the known set.
    private fun exportSettings(context: Context): JSONObject {
        val prefs = context.getSharedPreferences(
            "mesh_settings", Context.MODE_PRIVATE
        )
        val out = JSONObject()
        for ((key, value) in prefs.all) {
            when (value) {
                is Boolean -> out.put(key, value)
                is Int -> out.put(key, value)
                is String -> out.put(key, value)
            }
        }
        return out
    }

    private fun importSettings(context: Context, settings: JSONObject) {
        val editor = context.getSharedPreferences(
            "mesh_settings", Context.MODE_PRIVATE
        ).edit()
        val keys = settings.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            when (val value = settings.opt(key)) {
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is String -> editor.putString(key, value)
            }
        }
        editor.apply()
    }
}
