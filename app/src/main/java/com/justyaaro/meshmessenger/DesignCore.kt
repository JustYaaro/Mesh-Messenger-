package com.justyaaro.meshmessenger

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Phase 4 (v6.3) pure design logic: chat themes, bubble styles, radar
 * geometry, aurora intensity, spring motion and app-icon variants.
 *
 * Deliberately free of Android imports so every rule here is unit
 * tested on the JVM (DesignCoreTest). Colors are plain ARGB ints.
 */

// ---------------------------------------------------------------- themes

/**
 * A per-chat wallpaper/theme preset. [blobs] are the three aurora blob
 * colors painted behind the chat; [accentStart]/[accentEnd] are the
 * outgoing-bubble gradient. The default "aurora" preset matches the
 * v5/v6 look exactly, so existing chats look unchanged until themed.
 */
enum class ChatTheme(
    val id: String,
    val blobsLight: IntArray,
    val blobsDark: IntArray,
    val accentStart: Int,
    val accentEnd: Int
) {
    AURORA(
        "aurora",
        intArrayOf(0xFF5AC8FA.toInt(), 0xFFAF52DE.toInt(), 0xFF64D2FF.toInt()),
        intArrayOf(0xFF0A84FF.toInt(), 0xFF7D3CFF.toInt(), 0xFF0E7C86.toInt()),
        0xFF3FA9FF.toInt(), 0xFF0060DF.toInt()
    ),
    OCEAN(
        "ocean",
        intArrayOf(0xFF64D2FF.toInt(), 0xFF32ADE6.toInt(), 0xFF5AC8FA.toInt()),
        intArrayOf(0xFF0A84FF.toInt(), 0xFF0E7C86.toInt(), 0xFF1440A8.toInt()),
        0xFF32C8F5.toInt(), 0xFF0066CC.toInt()
    ),
    SUNSET(
        "sunset",
        intArrayOf(0xFFFFB340.toInt(), 0xFFFF6482.toInt(), 0xFFFF9500.toInt()),
        intArrayOf(0xFFFF7A1A.toInt(), 0xFFBF2A5C.toInt(), 0xFF8A3FFC.toInt()),
        0xFFFF9F2E.toInt(), 0xFFFF375F.toInt()
    ),
    FOREST(
        "forest",
        intArrayOf(0xFF63E6BE.toInt(), 0xFF34C759.toInt(), 0xFFA3E635.toInt()),
        intArrayOf(0xFF0E9F6E.toInt(), 0xFF30D158.toInt(), 0xFF0E7C86.toInt()),
        0xFF2ED573.toInt(), 0xFF0E8A4D.toInt()
    ),
    VIOLET(
        "violet",
        intArrayOf(0xFFC39BFF.toInt(), 0xFFAF52DE.toInt(), 0xFF8FB8FF.toInt()),
        intArrayOf(0xFF7D3CFF.toInt(), 0xFFBF5AF2.toInt(), 0xFF3B2FBF.toInt()),
        0xFFB26BFF.toInt(), 0xFF6A1FD6.toInt()
    ),
    ROSE(
        "rose",
        intArrayOf(0xFFFF8FA3.toInt(), 0xFFFF6482.toInt(), 0xFFFDA4AF.toInt()),
        intArrayOf(0xFFBF2A5C.toInt(), 0xFFFF375F.toInt(), 0xFF7D3CFF.toInt()),
        0xFFFF7A9C.toInt(), 0xFFD81B60.toInt()
    ),
    MONO(
        "mono",
        intArrayOf(0xFFC7D2E0.toInt(), 0xFF9FB3C8.toInt(), 0xFFE2E8F0.toInt()),
        intArrayOf(0xFF3A4356.toInt(), 0xFF232A3A.toInt(), 0xFF141A28.toInt()),
        0xFF5B6B82.toInt(), 0xFF2E3A4D.toInt()
    );

    fun blobs(dark: Boolean): IntArray = if (dark) blobsDark else blobsLight

    companion object {
        /** Unknown/blank ids (old data, future versions) fall back safely. */
        fun fromId(id: String?): ChatTheme =
            values().firstOrNull { it.id == id } ?: AURORA
    }
}

/** Bubble material. GLASS is the pre-Phase-4 look and the default. */
enum class BubbleStyle(val id: String) {
    GLASS("glass"),
    GRADIENT("gradient"),
    SOLID("solid");

    companion object {
        fun fromId(id: String?): BubbleStyle =
            values().firstOrNull { it.id == id } ?: GLASS
    }
}

// ------------------------------------------------------------------ radar

/** One node on the Nearby radar. [rssi] is dBm, or [UNKNOWN_RSSI]. */
data class RadarNode(
    val id: String,
    val label: String,
    val rssi: Int,
    val lastSeenMs: Long,
    val isContact: Boolean
) {
    companion object {
        const val UNKNOWN_RSSI = -127
    }
}

/**
 * Radar geometry. Angle is a stable hash of the Mesh ID, so a phone
 * always sits in the same direction on your radar (it is not a real
 * bearing — Bluetooth gives no direction — and the UI says so).
 * Radius comes from signal strength: strong = near the center.
 */
object RadarMath {

    /** Stable angle in radians, [0, 2π), derived only from the ID. */
    fun angleForId(id: String): Double {
        // FNV-1a style hash; deterministic across runs and phones.
        var hash = 0x811c9dc5.toInt()
        for (c in id) {
            hash = hash xor c.code
            hash *= 0x01000193
        }
        val fraction = (hash.toLong() and 0xFFFFL) / 65536.0
        return fraction * 2.0 * PI
    }

    /**
     * Radius as a fraction of the radar radius, 0.18 (very strong,
     * right next to you) .. 0.95 (barely heard). Unknown RSSI falls
     * back to age: just-heard sits mid-range, stale drifts outward.
     */
    fun radiusFraction(rssi: Int, ageMs: Long): Float {
        if (rssi == RadarNode.UNKNOWN_RSSI || rssi >= 0) {
            val ageFraction = (ageMs.coerceAtLeast(0L) / 600_000f)
                .coerceIn(0f, 1f)
            return 0.45f + 0.45f * ageFraction
        }
        // -45 dBm (touching) .. -100 dBm (edge of range).
        val t = ((-45f - rssi) / 55f).coerceIn(0f, 1f)
        return 0.18f + 0.77f * t
    }

    /** Normalized position in [-1, 1]²; multiply by radar radius. */
    fun position(id: String, rssi: Int, ageMs: Long): Pair<Float, Float> {
        val angle = angleForId(id)
        val radius = radiusFraction(rssi, ageMs)
        return Pair(
            (cos(angle) * radius).toFloat(),
            (sin(angle) * radius).toFloat()
        )
    }

    /** Node opacity 0.25..1 by freshness; stale nodes fade, never vanish. */
    fun alphaForAge(ageMs: Long): Float {
        val t = (ageMs.coerceAtLeast(0L) / 900_000f).coerceIn(0f, 1f)
        return 1f - 0.75f * t
    }
}

// ----------------------------------------------------------------- aurora

/**
 * How alive the aurora background should look. More nearby phones and
 * more recent packets = brighter, faster-drifting blobs. Balanced
 * (battery-saver) mode caps the effect; the caller also pauses the
 * animation entirely when the screen is not visible.
 */
object AuroraMath {

    /** 0..1 intensity from peer count + packets heard in the last minute. */
    fun intensity(peers: Int, packetsLastMinute: Int, fastMode: Boolean): Float {
        val peerPart = (peers.coerceAtLeast(0) / 8f).coerceIn(0f, 1f)
        val packetPart = (packetsLastMinute.coerceAtLeast(0) / 30f)
            .coerceIn(0f, 1f)
        var value = 0.25f + 0.45f * peerPart + 0.30f * packetPart
        if (!fastMode) value = minOf(value, 0.55f)
        return value.coerceIn(0f, 1f)
    }

    /** Blob drift amplitude in px for a screen [widthPx] wide. */
    fun driftPx(widthPx: Float, intensity: Float): Float =
        widthPx * 0.03f * intensity.coerceIn(0f, 1f)

    /** Milliseconds per animation frame; calmer when intensity is low. */
    fun frameIntervalMs(intensity: Float, fastMode: Boolean): Long =
        if (!fastMode) 160L else if (intensity > 0.6f) 66L else 100L
}

// ----------------------------------------------------------------- spring

/**
 * Damped-spring easing: fast start, slight overshoot, settle. Used as
 * the interpolator for capsule slides, bubble entrances and sheet
 * content so motion feels physical instead of mechanical.
 */
object SpringMath {

    /**
     * Spring progress at [t] in [0, 1]. Exactly 0 at t=0 and exactly 1
     * at t=1 (normalized), overshoots above 1 in between for the
     * default under-damped tuning.
     */
    fun value(t: Float, stiffness: Float = 170f, dampingRatio: Float = 0.62f): Float {
        if (t <= 0f) return 0f
        if (t >= 1f) return 1f
        return (raw(t.toDouble(), stiffness.toDouble(), dampingRatio.toDouble()) /
            raw(1.0, stiffness.toDouble(), dampingRatio.toDouble())).toFloat()
    }

    private fun raw(t: Double, stiffness: Double, dampingRatio: Double): Double {
        val omega = sqrt(stiffness)
        val zeta = dampingRatio.coerceIn(0.05, 0.99)
        val omegaD = omega * sqrt(1.0 - zeta * zeta)
        // Duration is scaled so the spring mostly settles by t=1.
        val time = t * 0.55
        val envelope = exp(-zeta * omega * time)
        return 1.0 - envelope * (
            cos(omegaD * time) +
                (zeta * omega / omegaD) * sin(omegaD * time)
            )
    }
}

// -------------------------------------------------------------- app icons

/**
 * Launcher icon variants. Each maps to an activity-alias in the
 * manifest; exactly one alias is enabled at a time and the default
 * (BLUE) alias is enabled in the manifest, so the launcher entry is
 * always present. Component names must match AndroidManifest.xml.
 */
enum class IconVariant(val id: String, val aliasName: String) {
    BLUE("blue", "com.justyaaro.meshmessenger.MainActivityBlue"),
    GREEN("green", "com.justyaaro.meshmessenger.MainActivityGreen"),
    PURPLE("purple", "com.justyaaro.meshmessenger.MainActivityPurple"),
    DARK("dark", "com.justyaaro.meshmessenger.MainActivityDark");

    companion object {
        fun fromId(id: String?): IconVariant =
            values().firstOrNull { it.id == id } ?: BLUE
    }
}
