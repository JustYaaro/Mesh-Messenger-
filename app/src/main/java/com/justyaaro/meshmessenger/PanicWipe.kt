package com.justyaaro.meshmessenger

import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import java.io.File

/**
 * Panic wipe: destroys messages, contacts, groups, group keys,
 * identity (Mesh ID + long-term key), ephemeral/ratchet state, app
 * lock PIN, settings, carried packets and local files (profile
 * photo), deletes the Keystore keys (identity, ephemerals, local
 * vault) so any ciphertext left in unallocated storage is dead, and
 * returns to the welcome screen as a fresh install.
 *
 * Honest limits: flash storage wear-levelling means deleted bytes
 * may physically remain until overwritten — deleting the vault and
 * identity keys is what makes remnants useless. Copies on other
 * phones (contacts' chats, carried packets) cannot be recalled.
 */
object PanicWipe {

    private val PREF_FILES = listOf(
        "mesh_store", "mesh_identity", "mesh_settings", "mesh_crypto",
        "mesh_ratchet", "mesh_carry", "mesh_applock",
        "mesh_outbox", "mesh_radio"
    )

    fun wipe(context: Context) {
        // Stop the mesh first so nothing re-creates state mid-wipe.
        try {
            MeshEngine.resetForWipe()
        } catch (e: Exception) {
            // keep wiping
        }
        try {
            context.stopService(Intent(context, MeshService::class.java))
        } catch (e: Exception) {
            // keep wiping
        }
        // Keys first: after this, any leftover ciphertext is dead.
        try {
            Crypto.wipeKeys(context)
        } catch (e: Exception) {
            // keep wiping
        }
        for (name in PREF_FILES) {
            try {
                context.getSharedPreferences(name, Context.MODE_PRIVATE)
                    .edit().clear().commit()
                context.deleteSharedPreferences(name)
            } catch (e: Exception) {
                // keep wiping the rest
            }
        }
        deleteRecursively(context.filesDir)
        deleteRecursively(context.cacheDir)
        try {
            context.externalCacheDir?.let { deleteRecursively(it) }
        } catch (e: Exception) {
            // keep wiping
        }
        try {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager
            manager.cancelAll()
        } catch (e: Exception) {
            // keep wiping
        }
        try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE)
                as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
        } catch (e: Exception) {
            // keep wiping
        }
        AppLock.resetAfterWipe()
    }

    private fun deleteRecursively(file: File?) {
        if (file == null || !file.exists()) return
        if (file.isDirectory) {
            file.listFiles()?.forEach { deleteRecursively(it) }
        }
        try {
            file.delete()
        } catch (e: Exception) {
            // best effort
        }
    }
}
