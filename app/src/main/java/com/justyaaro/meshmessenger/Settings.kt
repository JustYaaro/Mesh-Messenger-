package com.justyaaro.meshmessenger

import android.content.Context
import android.content.res.Configuration
import java.util.Locale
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

    /**
     * Wi-Fi Aware second radio (default ON): where the phone supports it,
     * packets also travel over Wi-Fi discovery messages — longer range,
     * faster through a crowd. Bluetooth mesh always keeps running.
     */
    fun wifiAware(context: Context): Boolean =
        prefs(context).getBoolean("wifi_aware", true)

    fun setWifiAware(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("wifi_aware", value).apply()

    /** 0 = system, 1 = light, 2 = dark. */
    fun appearance(context: Context): Int = prefs(context).getInt("appearance", 0)

    fun setAppearance(context: Context, value: Int) {
        prefs(context).edit().putInt("appearance", value).apply()
        applyAppearance(context)
    }

    /**
     * App language: "en" or "my" (Myanmar). Unset = follow the phone
     * (Myanmar system language -> Myanmar, anything else -> English).
     */
    fun language(context: Context): String {
        val saved = prefs(context).getString("language", null)
        if (saved == "en" || saved == "my") return saved
        return if (Locale.getDefault().language == "my") "my" else "en"
    }

    fun setLanguage(context: Context, code: String) =
        prefs(context).edit().putString("language", code).apply()

    fun locale(context: Context): Locale = Locale(language(context))

    /** Wrap a context so resources resolve in the chosen app language. */
    fun wrap(context: Context): Context {
        val config = Configuration(context.resources.configuration)
        config.setLocale(locale(context))
        return context.createConfigurationContext(config)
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
