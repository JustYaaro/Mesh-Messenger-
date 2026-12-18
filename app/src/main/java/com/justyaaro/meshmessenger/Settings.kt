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

    /**
     * Wi-Fi Direct fast lane (default ON): photos/voice notes to a
     * nearby contact travel over a direct phone-to-phone Wi-Fi
     * socket (no hotspot, no router, no internet connection) while
     * Bluetooth mesh keeps running as fallback.
     */
    fun wifiDirect(context: Context): Boolean =
        prefs(context).getBoolean("wifi_direct", true)

    fun setWifiDirect(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("wifi_direct", value).apply()

    /**
     * Adaptive duty cycling (default ON, Phase 5): with the screen off
     * and no recent mesh activity the radio drops to scan bursts
     * (Saver / Deep saver) instead of scanning continuously; screen on,
     * charging or a live conversation returns to Fast/Balanced. Uses
     * only screen/charging/battery/activity signals — no motion or
     * activity-recognition permission. See PowerPolicy.
     */
    fun adaptiveBattery(context: Context): Boolean =
        prefs(context).getBoolean("adaptive_battery", true)

    fun setAdaptiveBattery(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("adaptive_battery", value).apply()

    /**
     * Battery saver (default OFF, Phase 5): forces scan-burst saver
     * behaviour even with the screen on. Messages still send at once;
     * incoming mail can wait for the next listening burst.
     */
    fun batterySaver(context: Context): Boolean =
        prefs(context).getBoolean("battery_saver", false)

    fun setBatterySaver(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("battery_saver", value).apply()

    /** 0 = system, 1 = light, 2 = dark. */
    fun appearance(context: Context): Int = prefs(context).getInt("appearance", 0)

    fun setAppearance(context: Context, value: Int) {
        prefs(context).edit().putInt("appearance", value).apply()
        applyAppearance(context)
    }

    /** Languages with built-in translations (Phase 5 added ur/hi/bn/ar). */
    val LANGUAGES = listOf("en", "my", "ur", "hi", "bn", "ar")

    /**
     * App language. Unset = follow the phone when its language is one
     * we ship, otherwise English. Urdu and Arabic are right-to-left;
     * layouts use start/end so they mirror automatically.
     */
    fun language(context: Context): String {
        val saved = prefs(context).getString("language", null)
        if (saved != null && saved in LANGUAGES) return saved
        val system = Locale.getDefault().language
        return if (system in LANGUAGES) system else "en"
    }

    fun setLanguage(context: Context, code: String) =
        prefs(context).edit().putString("language", code).apply()

    fun locale(context: Context): Locale = Locale(language(context))

    /** Wrap a context so resources resolve in the chosen app language. */
    fun wrap(context: Context): Context {
        val config = Configuration(context.resources.configuration)
        val locale = locale(context)
        config.setLocale(locale)
        // Explicit so Urdu/Arabic mirror even when the phone's own
        // language is left-to-right.
        config.setLayoutDirection(locale)
        return context.createConfigurationContext(config)
    }

    /**
     * Screenshot protection (default OFF): FLAG_SECURE on every screen,
     * which blocks screenshots/screen recording and blanks the recents
     * thumbnail. Off by default because it also blocks sharing a
     * screenshot of your own QR code.
     */
    fun screenshotProtection(context: Context): Boolean =
        prefs(context).getBoolean("screenshot_protection", false)

    fun setScreenshotProtection(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("screenshot_protection", value).apply()

    // ------------------------------------------------------ Phase 4 design

    /** Haptic taps for send/receive/reaction/long-press/tab/SOS. */
    fun haptics(context: Context): Boolean =
        prefs(context).getBoolean("haptics", true)

    fun setHaptics(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("haptics", value).apply()

    /**
     * Animated aurora background (default ON): blobs drift slowly and
     * brighten with mesh activity. Paused whenever a screen is hidden;
     * OFF keeps the static v5 aurora and saves the redraws.
     */
    fun animatedAurora(context: Context): Boolean =
        prefs(context).getBoolean("animated_aurora", true)

    fun setAnimatedAurora(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("animated_aurora", value).apply()

    /** Global bubble material: glass (default) / gradient / solid. */
    fun bubbleStyle(context: Context): BubbleStyle =
        BubbleStyle.fromId(prefs(context).getString("bubble_style", null))

    fun setBubbleStyle(context: Context, style: BubbleStyle) =
        prefs(context).edit().putString("bubble_style", style.id).apply()

    /** Launcher icon variant: blue (default) / green / purple / dark. */
    fun iconVariant(context: Context): IconVariant =
        IconVariant.fromId(prefs(context).getString("icon_variant", null))

    fun setIconVariant(context: Context, variant: IconVariant) =
        prefs(context).edit().putString("icon_variant", variant.id).apply()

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
