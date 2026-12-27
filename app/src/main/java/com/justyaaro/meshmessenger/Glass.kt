package com.justyaaro.meshmessenger

import android.animation.TimeInterpolator
import android.app.Activity
import android.app.ActivityOptions
import android.app.Dialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings as SystemSettings
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import kotlin.math.cos
import kotlin.math.sin

/**
 * Apple iOS 26 Liquid Glass system, v5.
 *
 * One rule, applied everywhere: glass is only for floating chrome
 * that sits over scrolling content — nav bar, tab bar + capsule,
 * chat composer, sheets/dialogs, circular chrome buttons, date and
 * reaction chips. Everything that IS content (chat rows, settings
 * cards, search, chips, tiles, avatars, bubbles by default) is a
 * flat solid surface from the surface_* tokens with one hairline
 * stroke and one radius scale: cards/rows 20dp, sheet 30dp, tab bar
 * 34dp, bubbles 22dp with a 7dp tail, chips/buttons pill.
 *
 * iOS 26 material on floating chrome only: clearer translucent
 * fill so content/aurora shows through, a bright specular rim
 * inset inside the edge, one top sheen and a faint lower edge for
 * thickness — identical on every chrome surface, never on content.
 * Press is a spring (see pressable). Real backdrop blur exists only
 * where Android supports it honestly: window blur-behind for
 * sheets/dialogs on API 31+ (36dp, thicker for bigger surfaces).
 * No full-screen blur pulses, no refraction stacks: they cost
 * frames on low-end phones and read as noise.
 *
 * This object supplies what XML can't: the quiet aurora behind the
 * chrome, spring motion, and activity transitions.
 */
object Glass {

    fun isDark(context: Context): Boolean =
        (context.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    /** True when the user turned system animations off. */
    fun reducedMotion(context: Context): Boolean = try {
        SystemSettings.Global.getFloat(
            context.contentResolver,
            SystemSettings.Global.ANIMATOR_DURATION_SCALE, 1f
        ) == 0f
    } catch (e: Exception) {
        false
    }

    /** Damped-spring easing (see SpringMath); overshoots, then settles. */
    class SpringInterpolator : TimeInterpolator {
        override fun getInterpolation(input: Float): Float =
            SpringMath.value(input)
    }

    val spring: TimeInterpolator = SpringInterpolator()

    /** Ease-out for press-down: feedback must start immediately. */
    private val easeOut: TimeInterpolator = DecelerateInterpolator()

    /**
     * Paints the aurora behind an activity. [subtle] is the chat
     * variant (stronger scrim so bubbles stay readable); [theme] is
     * the per-chat wallpaper preset. Returns the drawable so the
     * caller can animate it with [AuroraAnimator].
     */
    fun applyAurora(
        activity: Activity,
        subtle: Boolean = false,
        theme: ChatTheme = ChatTheme.AURORA
    ): AuroraDrawable {
        val drawable = AuroraDrawable(isDark(activity), subtle, theme)
        activity.window.setBackgroundDrawable(drawable)
        return drawable
    }

    /**
     * Springy press feedback: shrink a touch while pressed, spring
     * back on release. Returns false from the touch listener so
     * clicks, long-presses and ripples keep working exactly as before.
     *
     * Motion rules (Emil): press is a tens-of-times-a-day action, so
     * it stays near-imperceptible — 100ms ease-out down, 180ms spring
     * back, scale clamped to 0.94..0.98 (deeper shrinks read as a
     * cartoon squash on small glass buttons). No scale at all under
     * reduced motion. Sliding the finger off the view releases the
     * press, sliding back on re-presses. Every animate() call sets
     * startDelay and interpolator explicitly: ViewPropertyAnimator
     * is reused per view, so a stagger delay or spring interpolator
     * left over from an entrance would otherwise leak into presses.
     */
    fun pressable(view: View, scale: Float = 0.96f) {
        val target = scale.coerceIn(0.94f, 0.98f)
        var pressed = false
        fun press(v: View) {
            if (pressed || reducedMotion(v.context)) return
            pressed = true
            v.animate().cancel()
            v.animate().scaleX(target).scaleY(target)
                .setStartDelay(0).setDuration(100)
                .setInterpolator(easeOut).start()
        }
        fun release(v: View) {
            if (!pressed) return
            pressed = false
            v.animate().cancel()
            v.animate().scaleX(1f).scaleY(1f)
                .setStartDelay(0).setDuration(180)
                .setInterpolator(spring).start()
        }
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> press(v)
                MotionEvent.ACTION_MOVE -> {
                    val inside = event.x >= 0f && event.y >= 0f &&
                        event.x <= v.width && event.y <= v.height
                    if (inside) press(v) else release(v)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL,
                MotionEvent.ACTION_OUTSIDE -> release(v)
            }
            false
        }
    }

    /**
     * Spring entrance: fade + rise + optional slide from [fromX] px
     * (negative = from the left, for incoming bubbles; positive = from
     * the right, for outgoing). No-op transforms under reduced motion.
     */
    fun entrance(view: View, fromX: Float = 0f) {
        view.animate().cancel()
        if (reducedMotion(view.context)) {
            view.alpha = 1f
            view.translationX = 0f
            view.translationY = 0f
            view.scaleX = 1f
            view.scaleY = 1f
            return
        }
        // UI entrances stay under 300ms; start near final size
        // (0.97, never a deep shrink) and rise 12dp, not raw px,
        // so the travel reads the same on every density.
        val density = view.resources.displayMetrics.density
        view.alpha = 0f
        view.translationY = 12f * density
        view.translationX = fromX
        view.scaleX = 0.97f
        view.scaleY = 0.97f
        view.animate().alpha(1f).translationY(0f).translationX(0f)
            .scaleX(1f).scaleY(1f)
            .setStartDelay(0).setDuration(240)
            .setInterpolator(spring).start()
    }

    /**
     * Staggered list entrance; delay and duration capped so the
     * last row lands within ~440ms total (was ~910ms, which made
     * the chat list feel like it was still loading).
     */
    fun stagger(view: View, index: Int) {
        view.animate().cancel()
        if (reducedMotion(view.context) || index > 6) {
            view.alpha = 1f
            view.translationY = 0f
            return
        }
        val density = view.resources.displayMetrics.density
        view.alpha = 0f
        view.translationY = 10f * density
        view.animate().alpha(1f).translationY(0f)
            .setStartDelay(index.coerceAtLeast(0) * 30L)
            .setDuration(260).setInterpolator(spring).start()
    }

    // ---------------------------------------------------------- blur v2

    /**
     * Reinforces window blur-behind on a dialog (API 31+). The theme
     * already requests it; setting it programmatically too keeps the
     * radius consistent if a dialog uses a different theme. No-op
     * below API 31, where the translucent sheet + dim is the fallback.
     */
    fun blurBehind(dialog: Dialog, radiusDp: Int = 36) {
        if (Build.VERSION.SDK_INT < 31) return
        try {
            val window = dialog.window ?: return
            val density = dialog.context.resources.displayMetrics.density
            window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
            val params = window.attributes
            params.blurBehindRadius = (radiusDp * density).toInt()
            window.attributes = params
        } catch (e: Exception) {
            // Blur is decoration; the sheet still shows without it.
        }
    }

    // ------------------------------------------------------ transitions

    /**
     * Chat-open transition: zoom from the tapped row when we have it
     * (the closest low-risk stand-in for a shared-element transition —
     * no window-content-transition plumbing that could break the
     * app-lock or screenshot-protection paths), else a springy
     * scale/fade. Pass the result as the startActivity options bundle.
     */
    fun openChatOptions(activity: Activity, source: View?): Bundle? {
        if (reducedMotion(activity)) return null
        return try {
            if (source != null && source.width > 0 && source.height > 0) {
                ActivityOptions.makeScaleUpAnimation(
                    source, 0, 0, source.width, source.height
                ).toBundle()
            } else {
                ActivityOptions.makeCustomAnimation(
                    activity, R.anim.chat_enter, R.anim.chat_exit
                ).toBundle()
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Matching close transition; call right after finish(). */
    fun closeTransition(activity: Activity) {
        if (reducedMotion(activity)) return
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                activity.overrideActivityTransition(
                    Activity.OVERRIDE_TRANSITION_CLOSE,
                    R.anim.chat_close_enter, R.anim.chat_close_exit
                )
            } else {
                @Suppress("DEPRECATION")
                activity.overridePendingTransition(
                    R.anim.chat_close_enter, R.anim.chat_close_exit
                )
            }
        } catch (e: Exception) {
            // Default transition is fine.
        }
    }

    // ----------------------------------------------------------- aurora

    /**
     * Drives an [AuroraDrawable]: slow blob drift, brightness from
     * mesh activity (peers + recent packets). Battery-aware: runs
     * only between [start]/[stop] (call from onResume/onPause), frame
     * interval stretches in Balanced mode, and it does nothing at all
     * when the user disabled animated aurora or system animations.
     */
    class AuroraAnimator(
        private val activity: Activity,
        private val drawable: AuroraDrawable
    ) {
        private val handler = Handler(Looper.getMainLooper())
        private var running = false
        private var peers = 0
        private var packets = 0
        private var lastTickMs = 0L

        private val tick = object : Runnable {
            override fun run() {
                if (!running) return
                val now = System.currentTimeMillis()
                val dt = (now - lastTickMs).coerceIn(0L, 500L)
                lastTickMs = now
                val fast = Settings.fastMode(activity)
                val intensity = AuroraMath.intensity(peers, packets, fast)
                drawable.intensity = intensity
                // Drift speed follows intensity: a busy mesh breathes
                // faster, an empty one barely moves.
                drawable.phase += dt / 1000f * (0.25f + 0.75f * intensity)
                drawable.invalidateSelf()
                if (drawable.callback == null) {
                    activity.window.decorView.invalidate()
                }
                handler.postDelayed(
                    this, AuroraMath.frameIntervalMs(intensity, fast)
                )
            }
        }

        /** Latest mesh activity; cheap to call on every engine event. */
        fun setActivity(peerCount: Int, packetsLastMinute: Int) {
            peers = peerCount
            packets = packetsLastMinute
        }

        fun start() {
            // WhatsApp-style wallpaper is static; no redraw loop.
            drawable.invalidateSelf()
        }

        fun stop() {
            running = false
            handler.removeCallbacks(tick)
        }
    }

    /**
     * Ambient aurora: soft theme-colored blobs over a pale (light) or
     * deep-navy (dark) base, plus a readability scrim. [phase] drifts
     * the blobs; [intensity] (0..1, from mesh activity) scales their
     * alpha and drift. Static when nobody advances the phase.
     */
    class AuroraDrawable(
        private val dark: Boolean,
        private val subtle: Boolean,
        private val theme: ChatTheme = ChatTheme.AURORA
    ) : Drawable() {

        var phase: Float = 0f
        var intensity: Float = 0.35f

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun draw(canvas: Canvas) {
            val w = bounds.width().toFloat()
            val h = bounds.height().toFloat()
            if (w <= 0f || h <= 0f) return

            // The scrim below leaves paint.alpha at its low value, and
            // Paint alpha multiplies shader output — without this reset
            // every repaint after the first draws the "opaque" base at
            // ~20% opacity and the previous frame ghosts through
            // (tab screens overlapping). Start every draw fully opaque.
            paint.alpha = 255
            paint.color = Color.WHITE

            // WhatsApp-iOS-style wallpaper: warm beige (light) or
            // deep teal-black (dark) with a faint original mesh-node
            // motif. Chat screens get the patterned wallpaper; other
            // screens stay plain like WhatsApp list/settings pages.
            paint.shader = null
            paint.color = if (dark) 0xFF0B141A.toInt() else {
                if (subtle) 0xFFECE5DD.toInt() else 0xFFFFFFFF.toInt()
            }
            canvas.drawRect(0f, 0f, w, h, paint)
            if (subtle) {
                val step = 56f * (w / 1080f).coerceAtLeast(0.6f)
                paint.color = if (dark) 0x14FFFFFF else 0x14000000
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1.2f
                var row = 0
                var y = step * 0.5f
                while (y < h + step) {
                    var x = if (row % 2 == 0) step * 0.5f else step
                    while (x < w + step) {
                        canvas.drawCircle(x, y, step * 0.10f, paint)
                        canvas.drawLine(x, y, x + step * 0.5f, y + step * 0.5f, paint)
                        x += step
                    }
                    y += step
                    row++
                }
                paint.style = Paint.Style.FILL
            }
            // Leave the paint opaque for the next draw (see above).
            paint.alpha = 255
            paint.color = Color.WHITE
        }

        private fun blob(
            canvas: Canvas, cx: Float, cy: Float, radius: Float,
            color: Int, alpha: Float
        ) {
            val a = alpha.toInt().coerceIn(0, 255)
            val center = Color.argb(
                a, Color.red(color), Color.green(color), Color.blue(color)
            )
            val edge = Color.argb(
                0, Color.red(color), Color.green(color), Color.blue(color)
            )
            paint.shader = RadialGradient(
                cx, cy, radius, center, edge, Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, radius, paint)
            paint.shader = null
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.OPAQUE
    }
}
