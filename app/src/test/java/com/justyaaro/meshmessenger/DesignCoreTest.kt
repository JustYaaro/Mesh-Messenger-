package com.justyaaro.meshmessenger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class DesignCoreTest {

    // ------------------------------------------------------------ radar

    @Test
    fun radarAngleIsStablePerIdAndInRange() {
        val a = RadarMath.angleForId("K7X29QPD")
        val b = RadarMath.angleForId("K7X29QPD")
        assertEquals(a, b, 0.0)
        assertTrue(a >= 0.0 && a < 2.0 * Math.PI)
        // Different IDs (almost always) sit in different directions.
        val angles = listOf("AAAAAAAA", "BBBBBBBB", "K7X29QPD", "ZZZZ9999")
            .map { RadarMath.angleForId(it) }
        assertEquals(angles.size, angles.toSet().size)
    }

    @Test
    fun radarRadiusFollowsSignalStrength() {
        val strong = RadarMath.radiusFraction(-45, 0L)
        val mid = RadarMath.radiusFraction(-72, 0L)
        val weak = RadarMath.radiusFraction(-100, 0L)
        assertTrue(strong < mid && mid < weak)
        assertEquals(0.18f, strong, 0.001f)
        assertEquals(0.95f, weak, 0.001f)
        // Out-of-range RSSI clamps instead of escaping the disc.
        assertEquals(0.18f, RadarMath.radiusFraction(-20, 0L), 0.001f)
        assertEquals(0.95f, RadarMath.radiusFraction(-120, 0L), 0.001f)
    }

    @Test
    fun radarUnknownRssiFallsBackToAge() {
        val fresh = RadarMath.radiusFraction(RadarNode.UNKNOWN_RSSI, 0L)
        val stale = RadarMath.radiusFraction(
            RadarNode.UNKNOWN_RSSI, 10 * 60_000L
        )
        assertTrue(fresh < stale)
        assertTrue(fresh >= 0.4f && stale <= 0.95f)
    }

    @Test
    fun radarPositionStaysInsideUnitDisc() {
        for (id in listOf("AAAAAAAA", "K7X29QPD", "12345678", "ZZZZZZZZ")) {
            for (rssi in listOf(-45, -70, -100, RadarNode.UNKNOWN_RSSI)) {
                val (x, y) = RadarMath.position(id, rssi, 60_000L)
                assertTrue(sqrt(x * x + y * y) <= 0.96f)
            }
        }
    }

    @Test
    fun radarAlphaFadesWithAgeButNeverVanishes() {
        assertEquals(1f, RadarMath.alphaForAge(0L), 0.001f)
        val old = RadarMath.alphaForAge(24 * 60 * 60_000L)
        assertTrue(old >= 0.25f && old < 0.3f)
        assertTrue(
            RadarMath.alphaForAge(60_000L) >
                RadarMath.alphaForAge(600_000L)
        )
    }

    // ----------------------------------------------------------- aurora

    @Test
    fun auroraIntensityGrowsWithActivityAndStaysBounded() {
        val quiet = AuroraMath.intensity(0, 0, fastMode = true)
        val busy = AuroraMath.intensity(8, 30, fastMode = true)
        val packed = AuroraMath.intensity(100, 1000, fastMode = true)
        assertTrue(quiet < busy)
        assertTrue(busy <= 1f && packed <= 1f)
        assertTrue(quiet >= 0f)
        assertEquals(1f, packed, 0.001f)
    }

    @Test
    fun auroraBalancedModeCapsIntensityAndSlowsFrames() {
        val balanced = AuroraMath.intensity(50, 500, fastMode = false)
        assertTrue(balanced <= 0.55f)
        assertTrue(
            AuroraMath.frameIntervalMs(1f, fastMode = false) >
                AuroraMath.frameIntervalMs(1f, fastMode = true)
        )
        assertTrue(AuroraMath.driftPx(1000f, 1f) > AuroraMath.driftPx(1000f, 0f))
        assertEquals(0f, AuroraMath.driftPx(1000f, 0f), 0.001f)
    }

    // ----------------------------------------------------------- themes

    @Test
    fun themeAndStyleParsingFallsBackSafely() {
        assertEquals(ChatTheme.OCEAN, ChatTheme.fromId("ocean"))
        assertEquals(ChatTheme.AURORA, ChatTheme.fromId(null))
        assertEquals(ChatTheme.AURORA, ChatTheme.fromId(""))
        assertEquals(ChatTheme.AURORA, ChatTheme.fromId("future-theme"))
        assertEquals(BubbleStyle.SOLID, BubbleStyle.fromId("solid"))
        assertEquals(BubbleStyle.GLASS, BubbleStyle.fromId(null))
        assertEquals(BubbleStyle.GLASS, BubbleStyle.fromId("neon"))
    }

    @Test
    fun everyThemeHasBlobsAndDistinctAccents() {
        val accents = ChatTheme.values().map { it.accentEnd }
        assertEquals(accents.size, accents.toSet().size)
        for (theme in ChatTheme.values()) {
            assertEquals(3, theme.blobs(dark = false).size)
            assertEquals(3, theme.blobs(dark = true).size)
        }
    }

    // ------------------------------------------------------------- icons

    @Test
    fun iconVariantsMapToDistinctAliases() {
        val aliases = IconVariant.values().map { it.aliasName }
        assertEquals(aliases.size, aliases.toSet().size)
        assertTrue(aliases.all {
            it.startsWith("com.justyaaro.meshmessenger.MainActivity")
        })
        assertEquals(IconVariant.BLUE, IconVariant.fromId(null))
        assertEquals(IconVariant.DARK, IconVariant.fromId("dark"))
        assertEquals(IconVariant.BLUE, IconVariant.fromId("rainbow"))
    }

    // ------------------------------------------------------------ spring

    @Test
    fun springEndpointsAreExact() {
        assertEquals(0f, SpringMath.value(0f), 0.0001f)
        assertEquals(1f, SpringMath.value(1f), 0.0001f)
        assertEquals(0f, SpringMath.value(-0.5f), 0.0001f)
        assertEquals(1f, SpringMath.value(1.5f), 0.0001f)
    }

    @Test
    fun springOvershootsThenSettles() {
        val samples = (0..100).map { SpringMath.value(it / 100f) }
        assertTrue("spring should overshoot", samples.max() > 1.02f)
        // By the end it is back at rest, not still bouncing wildly.
        assertTrue(samples.last() == 1f)
        assertTrue(samples[95] > 0.97f && samples[95] < 1.03f)
        // Fast start: past halfway well before the midpoint in time.
        assertTrue(SpringMath.value(0.35f) > 0.7f)
    }
}
