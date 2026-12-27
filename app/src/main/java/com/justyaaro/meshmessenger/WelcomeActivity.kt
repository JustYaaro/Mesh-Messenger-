package com.justyaaro.meshmessenger

import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat

/**
 * WhatsApp iOS welcome: one screen, no carousel.
 *
 * Centered mark, "Welcome to Mesh Messenger", the privacy line (the
 * privacy wording opens the honest no-server/encryption detail), and
 * the bright-green "Agree and continue" pill pinned at the bottom.
 * Agreeing goes to profile setup exactly as before — no Mesh ID is
 * created here, so killing the app mid-flow cannot skip setup.
 * Reopened from Settings ([EXTRA_REOPEN]) the pill reads Done and
 * simply closes.
 */
class WelcomeActivity : SecureActivity() {

    private var reopen = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        reopen = intent.getBooleanExtra(EXTRA_REOPEN, false)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(
                ContextCompat.getColor(this@WelcomeActivity, R.color.ios_bg)
            )
            setPadding(dp(32), dp(24), dp(32), dp(28))
        }

        // Center block scrolls on short screens; the pill stays pinned.
        val center = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        center.addView(ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(118), dp(118))
            setBackgroundResource(R.drawable.bg_wa_logo_circle)
            setPadding(dp(22), dp(22), dp(22), dp(22))
            setImageResource(R.drawable.ic_launcher_foreground)
            contentDescription = getString(R.string.app_name)
        })
        center.addView(TextView(this).apply {
            text = getString(R.string.welcome_title)
            textSize = 28f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            letterSpacing = -0.01f
            setTextColor(
                ContextCompat.getColor(this@WelcomeActivity, R.color.ios_label)
            )
            setPadding(0, dp(28), 0, 0)
        })
        center.addView(privacyLine())

        root.addView(ScrollView(this).apply {
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
            addView(center.apply {
                // Vertically center the block inside the viewport.
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
            })
        })

        root.addView(Button(this).apply {
            text = getString(
                if (reopen) R.string.done else R.string.welcome_agree_continue
            )
            setAllCaps(false)
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setBackgroundResource(R.drawable.bg_primary_button)
            stateListAnimator = null
            elevation = 0f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(50)
            ).apply { topMargin = dp(20) }
            Glass.pressable(this, 0.97f)
            setOnClickListener {
                Haptics.perform(this, Haptics.Kind.TAB)
                finishFlow()
            }
        })

        setContentView(root)
    }

    /** Privacy line with the privacy wording as a teal tappable link. */
    private fun privacyLine(): TextView {
        val line = getString(R.string.welcome_privacy_line)
        val link = getString(R.string.welcome_privacy_link)
        val spannable = SpannableString(line)
        val start = line.indexOf(link)
        if (start >= 0) {
            val end = start + link.length
            val accent = ContextCompat.getColor(this, R.color.ios_blue)
            spannable.setSpan(
                ForegroundColorSpan(accent), start, end,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            spannable.setSpan(
                object : ClickableSpan() {
                    override fun onClick(widget: View) = showPrivacy()
                    override fun updateDrawState(ds: android.text.TextPaint) {
                        ds.color = accent
                        ds.isUnderlineText = false
                    }
                },
                start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        return TextView(this).apply {
            text = spannable
            textSize = 15f
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.3f)
            highlightColor = Color.TRANSPARENT
            movementMethod = LinkMovementMethod.getInstance()
            setTextColor(
                ContextCompat.getColor(
                    this@WelcomeActivity, R.color.ios_secondary_label
                )
            )
            setPadding(0, dp(14), 0, 0)
        }
    }

    private fun showPrivacy() {
        AlertDialog.Builder(this)
            .setTitle(R.string.welcome_privacy_title)
            .setMessage(R.string.welcome_privacy_details)
            .setPositiveButton(R.string.done, null)
            .show()
    }

    private fun finishFlow() {
        if (reopen) {
            finish()
        } else {
            startActivity(
                android.content.Intent(this, ProfileActivity::class.java)
                    .putExtra(ProfileActivity.EXTRA_SETUP, true)
            )
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_REOPEN = "reopen"
    }
}
