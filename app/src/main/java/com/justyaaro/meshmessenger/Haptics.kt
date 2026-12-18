package com.justyaaro.meshmessenger

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings as SystemSettings
import android.view.HapticFeedbackConstants
import android.view.View

/**
 * Phase 4 haptics: small, distinct taps for send / receive / reaction /
 * long-press / tab switch, and a stronger pattern for SOS.
 *
 * Two gates, both honored: the in-app Settings toggle and the system
 * "touch feedback" setting. Simple taps go through
 * [View.performHapticFeedback] (no permission needed); the SOS pattern
 * uses the vibrator (VIBRATE is a normal install-time permission).
 * Every path is best-effort — a phone without a vibrator, or an OEM
 * that throws, must never break messaging.
 */
object Haptics {

    enum class Kind { TAB, SEND, RECEIVE, REACTION, LONG_PRESS, SOS }

    fun perform(view: View, kind: Kind) {
        val context = view.context
        if (!enabled(context)) return
        try {
            when (kind) {
                Kind.TAB ->
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                Kind.SEND ->
                    view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                Kind.RECEIVE ->
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                Kind.REACTION ->
                    view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                Kind.LONG_PRESS ->
                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                Kind.SOS -> sosPattern(context)
            }
        } catch (e: Exception) {
            // Haptics are decoration; never crash an action for them.
        }
    }

    /** In-app toggle AND the system touch-feedback setting. */
    fun enabled(context: Context): Boolean {
        if (!Settings.haptics(context)) return false
        return try {
            SystemSettings.System.getInt(
                context.contentResolver,
                SystemSettings.System.HAPTIC_FEEDBACK_ENABLED, 1
            ) != 0
        } catch (e: Exception) {
            true
        }
    }

    private fun sosPattern(context: Context) {
        val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
            val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE)
                as? VibratorManager
            manager?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        if (vibrator == null || !vibrator.hasVibrator()) return
        // Three firm pulses: unmistakable, still short.
        val timings = longArrayOf(0, 90, 70, 90, 70, 160)
        if (Build.VERSION.SDK_INT >= 26) {
            vibrator.vibrate(
                VibrationEffect.createWaveform(timings, -1)
            )
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(timings, -1)
        }
    }
}
