package com.justyaaro.meshmessenger

import android.app.Dialog
import android.content.Context
import android.graphics.Outline
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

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
     * Timer picker as a WhatsApp iOS action sheet: one grouped card
     * (title, message, hairline option rows, teal check on the current
     * value) and a separate bold Cancel card below. [onPick] receives
     * the chosen seconds; the caller persists it and notifies the
     * other side (Wire.TYPE_DISAPPEAR).
     */
    fun showDisappearPicker(
        activity: AppCompatActivity,
        currentSeconds: Long,
        onPick: (Long) -> Unit
    ) {
        val dialog = Dialog(activity, R.style.Theme_MeshMessenger_ActionSheet)
        val dp = { value: Int ->
            (value * activity.resources.displayMetrics.density).toInt()
        }
        val accent = ContextCompat.getColor(activity, R.color.ios_blue)
        val secondary =
            ContextCompat.getColor(activity, R.color.ios_secondary_label)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), 0, dp(8), dp(8))
        }

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_wa_alert)
            clipToOutline = true
            outlineProvider = roundedOutline(dp(14))
        }
        card.addView(TextView(activity).apply {
            text = activity.getString(R.string.disappearing_messages)
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(secondary)
            setPadding(dp(16), dp(14), dp(16), dp(4))
        })
        card.addView(TextView(activity).apply {
            text = activity.getString(R.string.disappearing_desc)
            textSize = 13f
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.3f)
            setTextColor(secondary)
            setPadding(dp(16), 0, dp(16), dp(12))
        })

        val options = Disappearing.OPTIONS_SECONDS
        for (seconds in options) {
            card.addView(hairline(activity, dp))
            val row = FrameLayout(activity).apply {
                setBackgroundResource(R.drawable.bg_wa_alert_button)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(56)
                )
                contentDescription = disappearLabel(activity, seconds)
            }
            row.addView(TextView(activity).apply {
                text = disappearLabel(activity, seconds)
                textSize = 20f
                gravity = Gravity.CENTER
                setTextColor(accent)
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            })
            if (seconds == currentSeconds) {
                row.addView(ImageView(activity).apply {
                    setImageResource(R.drawable.ic_check)
                    contentDescription = null
                    layoutParams = FrameLayout.LayoutParams(
                        dp(22), dp(22), Gravity.END or Gravity.CENTER_VERTICAL
                    ).apply { marginEnd = dp(16) }
                })
            }
            row.setOnClickListener {
                dialog.dismiss()
                onPick(seconds)
            }
            card.addView(row)
        }
        root.addView(card)

        val cancelCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_wa_alert)
            clipToOutline = true
            outlineProvider = roundedOutline(dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        cancelCard.addView(TextView(activity).apply {
            text = activity.getString(R.string.cancel)
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(accent)
            setBackgroundResource(R.drawable.bg_wa_alert_button)
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56)
            )
            setOnClickListener { dialog.dismiss() }
        })
        root.addView(cancelCard)

        dialog.setContentView(root)
        dialog.window?.apply {
            setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT
            )
            setGravity(Gravity.BOTTOM)
        }
        dialog.show()
    }

    private fun hairline(activity: AppCompatActivity, dp: (Int) -> Int): View =
        View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)
            )
            setBackgroundResource(R.drawable.bg_hairline)
        }

    private fun roundedOutline(radiusPx: Int): ViewOutlineProvider =
        object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(
                    0, 0, view.width, view.height, radiusPx.toFloat()
                )
            }
        }
}
