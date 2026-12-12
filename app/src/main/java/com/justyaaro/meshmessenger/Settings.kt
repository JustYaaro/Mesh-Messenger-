package com.justyaaro.meshmessenger

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate

/** User settings, stored locally. */
object Settings {
    private const val PREFS = "mesh_settings"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun notifications(context: Context): Boolean =
        prefs(context).getBoolean("notifications", true)

    fun setNotifications(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("notifications", value).apply()

    fun readReceipts(context: Context): Boolean =
        prefs(context).getBoolean("read_receipts", true)

    fun setReadReceipts(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("read_receipts", value).apply()

    fun typingIndicator(context: Context): Boolean =
        prefs(context).getBoolean("typing", true)

    fun setTypingIndicator(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("typing", value).apply()

    /**
     * Fast mode (default ON): low-latency scanning + fastest advertising
     * so messages land in about a second. Uses more battery. OFF is
     * Balanced: slower radio settings that sip power.
     */
    fun fastMode(context: Context): Boolean =
        prefs(context).getBoolean("fast_mode", true)

    fun setFastMode(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("fast_mode", value).apply()

    /** 0 = system, 1 = light, 2 = dark. */
    fun appearance(context: Context): Int = prefs(context).getInt("appearance", 0)

    fun setAppearance(context: Context, value: Int) {
        prefs(context).edit().putInt("appearance", value).apply()
        applyAppearance(context)
    }

    fun applyAppearance(context: Context) {
        AppCompatDelegate.setDefaultNightMode(
            when (appearance(context)) {
                1 -> AppCompatDelegate.MODE_NIGHT_NO
                2 -> AppCompatDelegate.MODE_NIGHT_YES
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
        )
    }
}
