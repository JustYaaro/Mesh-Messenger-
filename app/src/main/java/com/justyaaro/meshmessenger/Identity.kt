package com.justyaaro.meshmessenger

import android.content.Context
import java.security.SecureRandom

/**
 * The phone's identity. There is no server and no registration: on first
 * launch the phone generates its own random ID (e.g. K7X2-9QPD) and keeps
 * it forever in SharedPreferences. The ID *is* the account.
 *
 * The alphabet has 32 unambiguous characters (no 0/O/1/I), so an 8-character
 * ID has 32^8 ≈ 1.1 trillion possibilities — two phones generating the
 * same ID by chance is effectively impossible, which is what makes
 * server-free IDs safe to use at country scale.
 */
object Identity {

    const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789" // 32 chars, 5 bits each
    const val ID_LENGTH = 8

    private const val PREFS = "mesh_identity"
    private const val KEY_ID = "my_id"
    private const val KEY_NAME = "my_name"
    private const val KEY_WELCOME_SEEN = "welcome_seen"
    private const val KEY_ABOUT = "my_about"

    /** True if an ID was already generated on an earlier launch (does not create one). */
    fun hasId(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ID, null)?.length == ID_LENGTH

    fun welcomeSeen(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_WELCOME_SEEN, false)

    fun markWelcomeSeen(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_WELCOME_SEEN, true).apply()
    }

    /** Returns the stored ID (8 chars, no dash), generating it once if needed. */
    fun myId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_ID, null)
        if (existing != null && existing.length == ID_LENGTH) return existing
        val random = SecureRandom()
        val id = buildString {
            repeat(ID_LENGTH) { append(ALPHABET[random.nextInt(ALPHABET.length)]) }
        }
        prefs.edit().putString(KEY_ID, id).apply()
        return id
    }

    fun myName(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_NAME, "") ?: ""

    fun setMyName(context: Context, name: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_NAME, name.trim()).apply()
    }

    fun myAbout(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ABOUT, "") ?: ""

    fun setMyAbout(context: Context, about: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_ABOUT, about.trim().take(140)).apply()
    }

    /** "K7X29QPD" -> "K7X2-9QPD" for display. */
    fun format(id: String): String =
        if (id.length == ID_LENGTH) id.substring(0, 4) + "-" + id.substring(4) else id

    /**
     * Cleans user-typed input ("k7x2-9qpd", "K7X2 9QPD") into the raw
     * 8-character ID, or returns null if it cannot be a valid ID.
     */
    fun normalize(input: String): String? {
        val cleaned = input.uppercase().filter { it in ALPHABET }
        return if (cleaned.length == ID_LENGTH) cleaned else null
    }
}
