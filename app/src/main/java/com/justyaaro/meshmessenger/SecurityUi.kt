package com.justyaaro.meshmessenger

import android.content.Context
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/** Shared labels/pickers for the Phase 2 security settings UI. */
object SecurityUi {

    fun disappearLabel(context: Context, seconds: Long): String =
        when (seconds) {
            0L -> context.getString(R.string.disappearing_off)
            300L -> context.getString(R.string.disappearing_5_min)
            3600L -> context.getString(R.string.disappearing_1_hour)
            86_400L -> context.getString(R.string.disappearing_24_hours)
            604_800L -> context.getString(R.string.disappearing_7_days)
            else -> context.getString(R.string.disappearing_seconds, seconds)
        }

    fun lockTimeoutLabel(context: Context, seconds: Long): String =
        when (seconds) {
            0L -> context.getString(R.string.lock_timeout_immediate)
            60L -> context.getString(R.string.lock_timeout_1_min)
            300L -> context.getString(R.string.lock_timeout_5_min)
            900L -> context.getString(R.string.lock_timeout_15_min)
            else -> context.getString(R.string.disappearing_seconds, seconds)
        }

    /**
     * Timer picker. [onPick] receives the chosen seconds; the caller
     * persists it and notifies the other side (Wire.TYPE_DISAPPEAR).
     */
    fun showDisappearPicker(
        activity: AppCompatActivity,
        currentSeconds: Long,
        onPick: (Long) -> Unit
    ) {
        val options = Disappearing.OPTIONS_SECONDS
        val labels = options.map { seconds ->
            disappearLabel(activity, seconds) +
                if (seconds == currentSeconds) "  ✓" else ""
        }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle(R.string.disappearing_messages)
            .setMessage(R.string.disappearing_desc)
            .setItems(labels) { _, which -> onPick(options[which]) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}
