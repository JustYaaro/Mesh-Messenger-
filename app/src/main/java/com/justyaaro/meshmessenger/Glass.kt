package com.justyaaro.meshmessenger

import android.app.Activity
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
import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator

/**
 * iOS 26 "Liquid Glass" visual system.
 *
 * Glass surfaces themselves are XML layer-list drawables (translucent fill,
 * bright rim stroke, top specular sheen) so they render identically on
 * every Android version from minSdk 26 up. On API 31+ glass sheets also
 * get a real backdrop blur behind them (see values-v31/themes.xml); on
 * older versions the same translucent material sits over the dimmed
 * backdrop — no broken fallback, just no live blur.
 *
 * This object supplies the two things XML can't: the ambient aurora
 * gradient the glass refracts, and the springy motion.
 */
object Glass {

    fun isDark(context: Context): Boolean =
        (context.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    /**
     * Paints the aurora behind an activity and makes the system bars
     * transparent so the gradient runs edge to edge. [subtle] is the chat
     * variant: same aurora, stronger scrim, so bubbles stay readable.
     */
    fun applyAurora(activity: Activity, subtle: Boolean = false) {
        activity.window.setBackgroundDrawable(AuroraDrawable(isDark(activity), subtle))
    }

    /**
     * Springy press feedback: shrink a touch while pressed, overshoot
     * back on release. Returns false from the touch listener so clicks,
     * long-presses and ripples keep working exactly as before.
     */
    fun pressable(view: View, scale: Float = 0.96f) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate()
                    .scaleX(scale).scaleY(scale).setDuration(110).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate()
                    .scaleX(1f).scaleY(1f).setDuration(260)
                    .setInterpolator(OvershootInterpolator(2.2f)).start()
            }
            false
        }
    }

    /** Fade + rise entrance (message bubbles, sheet content). */
    fun entrance(view: View) {
        view.alpha = 0f
        view.translationY = 26f
        view.animate().alpha(1f).translationY(0f).setDuration(320)
            .setInterpolator(OvershootInterpolator(1.1f)).start()
    }

    /**
     * Ambient aurora: soft blue / violet / teal blobs over a pale (light)
     * or deep-navy (dark) base, plus a readability scrim. Static — drawn
     * once per resize, no continuous animation, no battery cost.
     */
    class AuroraDrawable(
        private val dark: Boolean,
        private val subtle: Boolean
    ) : Drawable() {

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

            // Base wash.
            paint.shader = LinearGradient(
                0f, 0f, 0f, h,
                if (dark) 0xFF0A0E1E.toInt() else 0xFFF4F7FF.toInt(),
                if (dark) 0xFF05070F.toInt() else 0xFFE7EEFB.toInt(),
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, 0f, w, h, paint)

            // Aurora blobs the glass can refract.
            val strength = if (subtle) 0.55f else 1f
            blob(canvas, w * 0.08f, h * 0.04f, w * 0.85f,
                if (dark) 0xFF0A84FF.toInt() else 0xFF5AC8FA.toInt(),
                (if (dark) 120 else 105) * strength)
            blob(canvas, w * 0.98f, h * 0.16f, w * 0.8f,
                if (dark) 0xFF7D3CFF.toInt() else 0xFFAF52DE.toInt(),
                (if (dark) 105 else 80) * strength)
            blob(canvas, w * 0.02f, h * 0.88f, w * 0.9f,
                if (dark) 0xFF0E7C86.toInt() else 0xFF64D2FF.toInt(),
                (if (dark) 95 else 90) * strength)
            blob(canvas, w * 0.95f, h * 0.96f, w * 0.75f,
                if (dark) 0xFF1440A8.toInt() else 0xFF8FB8FF.toInt(),
                (if (dark) 110 else 95) * strength)

            // Readability scrim over the aurora.
            paint.shader = null
            paint.color = if (dark) {
                Color.argb(if (subtle) 96 else 52, 3, 5, 12)
            } else {
                Color.argb(if (subtle) 104 else 56, 255, 255, 255)
            }
            canvas.drawRect(0f, 0f, w, h, paint)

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
