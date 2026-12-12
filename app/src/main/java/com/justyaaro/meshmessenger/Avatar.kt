package com.justyaaro.meshmessenger

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.widget.TextView

/**
 * WhatsApp-style initial avatars: a colored circle with the first letter of
 * the display name. The color is derived from the Mesh ID, so the same
 * person always gets the same color on every phone.
 */
object Avatar {

    private val PALETTE = intArrayOf(
        0xFF0E7C86.toInt(), // mesh teal
        0xFF128C7E.toInt(), // deep green
        0xFF6A5ACD.toInt(), // slate purple
        0xFFB85450.toInt(), // muted red
        0xFF2E7D32.toInt(), // green
        0xFFEF6C00.toInt(), // orange
        0xFF5E35B1.toInt(), // violet
        0xFF00838F.toInt(), // cyan dark
        0xFFAD1457.toInt(), // pink dark
        0xFF4E342E.toInt()  // brown
    )

    fun colorFor(id: String): Int {
        var hash = 0
        for (c in id) hash = hash * 31 + c.code
        return PALETTE[Math.abs(hash) % PALETTE.size]
    }

    /** Turns [view] into a circular avatar showing the initial of [name]. */
    fun bind(view: TextView, name: String, id: String) {
        val initial = name.trim().firstOrNull { it.isLetterOrDigit() }
            ?.uppercaseChar()?.toString() ?: "?"
        view.text = initial
        view.setTextColor(Color.WHITE)
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(colorFor(id))
        }
    }
}
