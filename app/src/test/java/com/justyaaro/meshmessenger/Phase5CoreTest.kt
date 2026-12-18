package com.justyaaro.meshmessenger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 5 pure decisions: duty cycling, BLE tuning, version gossip. */
class Phase5CoreTest {

    private fun inputs(
        fastMode: Boolean = true,
        batterySaver: Boolean = false,
        adaptive: Boolean = true,
        screenOn: Boolean = true,
        charging: Boolean = false,
        batteryLevel: Int = 80,
        idleMinutes: Long = 0,
        neighbours: Int = 2,
        hasPending: Boolean = false,
        hourOfDay: Int = 14
    ) = PowerInputs(
        fastMode, batterySaver, adaptive, screenOn, charging,
        batteryLevel, idleMinutes, neighbours, hasPending, hourOfDay
    )

    // ------------------------------------------------------ duty cycling

    @Test
    fun `screen on keeps user mode`() {
        assertEquals(DutyMode.FAST, PowerPolicy.decide(inputs()))
        assertEquals(
            DutyMode.BALANCED,
            PowerPolicy.decide(inputs(fastMode = false))
        )
    }

    @Test
    fun `adaptive off is exactly old fast balanced behaviour`() {
        assertEquals(
            DutyMode.FAST,
            PowerPolicy.decide(
                inputs(adaptive = false, screenOn = false, idleMinutes = 600,
                    batteryLevel = 5, hourOfDay = 3)
            )
        )
        assertEquals(
            DutyMode.BALANCED,
            PowerPolicy.decide(
                inputs(adaptive = false, fastMode = false, screenOn = false,
                    idleMinutes = 600)
            )
        )
    }

    @Test
    fun `battery saver toggle forces saver even screen on charging`() {
        assertEquals(
            DutyMode.SAVER,
            PowerPolicy.decide(inputs(batterySaver = true, charging = true))
        )
        assertEquals(
            DutyMode.DEEP_SAVER,
            PowerPolicy.decide(
                inputs(batterySaver = true, screenOn = false,
                    batteryLevel = 10)
            )
        )
    }

    @Test
    fun `charging returns to full speed`() {
        assertEquals(
            DutyMode.FAST,
            PowerPolicy.decide(
                inputs(charging = true, screenOn = false, idleMinutes = 600,
                    batteryLevel = 5, hourOfDay = 3)
            )
        )
    }

    @Test
    fun `screen off recent activity stays balanced`() {
        assertEquals(
            DutyMode.BALANCED,
            PowerPolicy.decide(inputs(screenOn = false, idleMinutes = 1))
        )
        assertEquals(
            DutyMode.BALANCED,
            PowerPolicy.decide(inputs(screenOn = false, idleMinutes = 9))
        )
    }

    @Test
    fun `screen off idle drops to saver then deep at night`() {
        assertEquals(
            DutyMode.SAVER,
            PowerPolicy.decide(inputs(screenOn = false, idleMinutes = 15))
        )
        assertEquals(
            DutyMode.DEEP_SAVER,
            PowerPolicy.decide(
                inputs(screenOn = false, idleMinutes = 30, hourOfDay = 2)
            )
        )
        // Night alone is not enough: recent activity wins.
        assertEquals(
            DutyMode.BALANCED,
            PowerPolicy.decide(
                inputs(screenOn = false, idleMinutes = 1, hourOfDay = 2)
            )
        )
    }

    @Test
    fun `dense crowd naps sooner`() {
        assertEquals(
            DutyMode.SAVER,
            PowerPolicy.decide(
                inputs(screenOn = false, idleMinutes = 6, neighbours = 20)
            )
        )
        assertEquals(
            DutyMode.BALANCED,
            PowerPolicy.decide(
                inputs(screenOn = false, idleMinutes = 6, neighbours = 2)
            )
        )
    }

    @Test
    fun `low battery deep sleeps unless actively used`() {
        assertEquals(
            DutyMode.DEEP_SAVER,
            PowerPolicy.decide(
                inputs(screenOn = false, batteryLevel = 12, idleMinutes = 1)
            )
        )
        assertEquals(
            DutyMode.SAVER,
            PowerPolicy.decide(
                inputs(screenOn = true, batteryLevel = 12, idleMinutes = 0)
            )
        )
    }

    @Test
    fun `weak battery caps fast and saver when idle`() {
        assertEquals(
            DutyMode.BALANCED,
            PowerPolicy.decide(inputs(batteryLevel = 25, idleMinutes = 0))
        )
        assertEquals(
            DutyMode.SAVER,
            PowerPolicy.decide(
                inputs(screenOn = false, batteryLevel = 25, idleMinutes = 6)
            )
        )
    }

    @Test
    fun `pending mail never deep sleeps except dying battery`() {
        assertEquals(
            DutyMode.SAVER,
            PowerPolicy.decide(
                inputs(screenOn = false, idleMinutes = 60, hourOfDay = 2,
                    hasPending = true)
            )
        )
        assertEquals(
            DutyMode.DEEP_SAVER,
            PowerPolicy.decide(
                inputs(screenOn = false, idleMinutes = 60, hourOfDay = 2,
                    hasPending = true, batteryLevel = 10)
            )
        )
    }

    @Test
    fun `unknown battery level does not trigger saver`() {
        assertEquals(
            DutyMode.FAST,
            PowerPolicy.decide(inputs(batteryLevel = -1))
        )
    }

    @Test
    fun `plans burst only in saver modes`() {
        assertEquals(0L, PowerPolicy.planFor(DutyMode.FAST).scanOffMs)
        assertEquals(0L, PowerPolicy.planFor(DutyMode.BALANCED).scanOffMs)
        assertTrue(PowerPolicy.planFor(DutyMode.SAVER).scanOffMs > 0)
        assertTrue(
            PowerPolicy.planFor(DutyMode.DEEP_SAVER).scanOffMs >
                PowerPolicy.planFor(DutyMode.SAVER).scanOffMs
        )
        assertFalse(
            PowerPolicy.planFor(DutyMode.DEEP_SAVER).wifiAwareAllowed
        )
        assertTrue(PowerPolicy.planFor(DutyMode.SAVER).wifiAwareAllowed)
    }

    // --------------------------------------------------------- BLE tuning

    @Test
    fun `quirk caps by vendor and sdk`() {
        assertEquals(0, BleTuning.quirkCap("Google", "Pixel 8", 34))
        assertEquals(160, BleTuning.quirkCap("Xiaomi", "Redmi Note 12", 33))
        assertEquals(160, BleTuning.quirkCap("HUAWEI", "ANE-LX1", 30))
        assertEquals(180, BleTuning.quirkCap("OPPO", "CPH2387", 33))
        assertEquals(120, BleTuning.quirkCap("samsung", "SM-G960F", 29))
        assertEquals(0, BleTuning.quirkCap("samsung", "SM-S918B", 34))
        // Old SDK caps even an unknown vendor.
        assertEquals(120, BleTuning.quirkCap("Google", "Pixel 2", 28))
        // Tighter of vendor/sdk wins.
        assertEquals(120, BleTuning.quirkCap("Xiaomi", "Mi 8", 28))
    }

    @Test
    fun `cap tiers step down to legacy floor`() {
        assertEquals(180, BleTuning.nextCapTier(220))
        assertEquals(160, BleTuning.nextCapTier(180))
        assertEquals(120, BleTuning.nextCapTier(160))
        assertEquals(60, BleTuning.nextCapTier(120))
        assertEquals(8, BleTuning.nextCapTier(60))
        assertEquals(8, BleTuning.nextCapTier(8))
        // A non-tier current size steps to the tier below it.
        assertEquals(180, BleTuning.nextCapTier(200))
    }

    // ------------------------------------------------------ version gossip

    @Test
    fun `version compare is numeric not lexicographic`() {
        assertTrue(VersionGossip.compare("7.0", "6.3") > 0)
        assertTrue(VersionGossip.compare("6.10", "6.9") > 0)
        assertTrue(VersionGossip.compare("6.3", "6.3.1") < 0)
        assertEquals(0, VersionGossip.compare("7.0", "7.0.0"))
        assertEquals(0, VersionGossip.compare("", ""))
        assertTrue(VersionGossip.isNewer("7.1", "7.0"))
        assertFalse(VersionGossip.isNewer("7.0", "7.0"))
        assertFalse(VersionGossip.isNewer("", "7.0"))
        assertFalse(VersionGossip.isNewer("garbage", "7.0"))
    }

    @Test
    fun `version sanitize strips untrusted junk`() {
        assertEquals("7.0", VersionGossip.sanitize(" 7.0 "))
        assertEquals("7.0", VersionGossip.sanitize("v7.0-beta"))
        assertEquals("", VersionGossip.sanitize("hello"))
        assertTrue(VersionGossip.sanitize("9".repeat(100)).length <= 16)
    }
}
