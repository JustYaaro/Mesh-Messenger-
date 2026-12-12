package com.justyaaro.meshmessenger

import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.widget.TextView

/**
 * iOS-style initial avatars: a glossy gradient orb with the first letter
 * of the display name. The gradient is derived from the Mesh ID, so the
 * same person always gets the same colors on every phone. A top specular
 * sheen and a bright rim ring give it the Liquid Glass finish.
 */
object Avatar {

    // (start, end) gradient pairs in the iOS system-color family.
    private val GRADIENTS = arrayOf(
        intArrayOf(0xFF5AC8FA.toInt(), 0xFF007AFF.toInt()), // blue
        intArrayOf(0xFF63E6BE.toInt(), 0xFF0E9F6E.toInt()), // mint/green
        intArrayOf(0xFFFFC46B.toInt(), 0xFFFF9500.toInt()), // orange
        intArrayOf(0xFFFF8FA3.toInt(), 0xFFFF2D55.toInt()), // pink/red
        intArrayOf(0xFFC39BFF.toInt(), 0xFFAF52DE.toInt()), // purple
        intArrayOf(0xFF7DE3FC.toInt(), 0xFF32ADE6.toInt()), // sky
        intArrayOf(0xFFA3E635.toInt(), 0xFF34C759.toInt()), // green
        intArrayOf(0xFFFDA4AF.toInt(), 0xFFFB7185.toInt()), // rose
        intArrayOf(0xFF93C5FD.toInt(), 0xFF5856D6.toInt()), // indigo
        intArrayOf(0xFFFCD34D.toInt(), 0xFFF59E0B.toInt())  // amber
    )

    private fun gradientFor(id: String): IntArray {
        var hash = 0
        for (c in id) hash = hash * 31 + c.code
        return GRADIENTS[Math.abs(hash) % GRADIENTS.size]
    }

    /** Turns [view] into a circular glass avatar showing the initial of [name]. */
    fun bind(view: TextView, name: String, id: String) {
        val initial = name.trim().firstOrNull { it.isLetterOrDigit() }
            ?.uppercaseChar()?.toString() ?: "?"
        view.text = initial
        view.setTextColor(Color.WHITE)
        val density = view.resources.displayMetrics.density
        val base = GradientDrawable(
            GradientDrawable.Orientation.TL_BR, gradientFor(id)
        ).apply {
            shape = GradientDrawable.OVAL
            setStroke((1.2f * density).toInt().coerceAtLeast(1), 0x59FFFFFF)
        }
        // Specular sheen across the top of the orb.
        val sheen = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0x4DFFFFFF, 0x00FFFFFF)
        ).apply { shape = GradientDrawable.OVAL }
        view.background = LayerDrawable(arrayOf<Drawable>(base, sheen))
        view.elevation = 3f * density
    }
}
