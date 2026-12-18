package com.justyaaro.meshmessenger

/**
 * Phase 5 (v7.0) pure decisions: adaptive radio duty cycling, per-device
 * BLE tuning caps and mesh version gossip. No Android dependencies, so
 * every rule here is unit-tested on the JVM (Phase5CoreTest).
 *
 * Duty cycling deliberately uses only permission-free signals: screen
 * state, charging/battery level, time of day, recent mesh activity
 * addressed to this phone, neighbour density and whether unsent mail is
 * waiting. No activity-recognition or motion permission is requested.
 */

/** Radio aggressiveness, fastest to most frugal. Ordinal = frugality. */
enum class DutyMode { FAST, BALANCED, SAVER, DEEP_SAVER }

/**
 * Concrete radio plan for a [DutyMode]. Scan bursts: [scanOffMs] = 0
 * means scan continuously; otherwise scan [scanOnMs], sleep
 * [scanOffMs], repeat. [rotateMs] is the advertising rotation slot.
 */
data class RadioPlan(
    val mode: DutyMode,
    val scanOnMs: Long,
    val scanOffMs: Long,
    val rotateMs: Long,
    val wifiAwareAllowed: Boolean
)

data class PowerInputs(
    /** User's Fast mode switch (the ceiling when the screen is on). */
    val fastMode: Boolean,
    /** User's Battery saver switch (forces saver behaviour). */
    val batterySaver: Boolean,
    /** Adaptive duty cycling switch; off = fixed user mode. */
    val adaptive: Boolean,
    val screenOn: Boolean,
    val charging: Boolean,
    /** 0..100, or -1 when unknown. */
    val batteryLevel: Int,
    /** Minutes since a packet for us / our own send / SOS. */
    val idleMinutes: Long,
    /** Distinct mesh phones heard in the last minute. */
    val neighbours: Int,
    /** Unsent own mail is waiting for an ack. */
    val hasPending: Boolean,
    /** Local hour 0..23. */
    val hourOfDay: Int
)

object PowerPolicy {

    fun planFor(mode: DutyMode): RadioPlan = when (mode) {
        DutyMode.FAST -> RadioPlan(mode, 0L, 0L, 120L, wifiAwareAllowed = true)
        DutyMode.BALANCED -> RadioPlan(mode, 0L, 0L, 300L, wifiAwareAllowed = true)
        // 10s listening / 20s asleep: incoming mail can wait up to ~20s
        // with the screen off, in exchange for roughly a third of the
        // scan radio time. Wi-Fi Aware stays up for range.
        DutyMode.SAVER -> RadioPlan(mode, 10_000L, 20_000L, 500L, wifiAwareAllowed = true)
        // 8s / 52s and no Wi-Fi Aware: overnight / near-empty battery.
        // The mesh still hears us about once a minute and carried mail
        // still flushes when a neighbour appears in a burst window.
        DutyMode.DEEP_SAVER -> RadioPlan(mode, 8_000L, 52_000L, 800L, wifiAwareAllowed = false)
    }

    private fun userMode(fastMode: Boolean): DutyMode =
        if (fastMode) DutyMode.FAST else DutyMode.BALANCED

    /** The more frugal of two modes. */
    private fun cap(mode: DutyMode, ceiling: DutyMode): DutyMode =
        if (mode.ordinal >= ceiling.ordinal) mode else ceiling

    fun decide(input: PowerInputs): DutyMode {
        val lowBattery = input.batteryLevel in 0..15 && !input.charging
        val weakBattery = input.batteryLevel in 16..30 && !input.charging

        // Explicit user saver wins over everything except a dying
        // battery, which goes deeper still.
        if (input.batterySaver) {
            return if (lowBattery && !input.screenOn) DutyMode.DEEP_SAVER
            else DutyMode.SAVER
        }
        // Adaptive off: exactly the old Fast/Balanced behaviour.
        if (!input.adaptive) return userMode(input.fastMode)
        // On a charger there is nothing to save.
        if (input.charging) return userMode(input.fastMode)

        if (lowBattery) {
            // Someone is actively using the phone: stay reachable at
            // saver level rather than deep-sleeping mid-conversation.
            return if (input.screenOn && input.idleMinutes < 2) DutyMode.SAVER
            else DutyMode.DEEP_SAVER
        }

        var mode = userMode(input.fastMode)
        if (input.screenOn) {
            // Screen on = user present. Only trim Fast when the battery
            // is weak, or the phone has sat untouched with nobody
            // around for a long while.
            if (weakBattery) mode = cap(mode, DutyMode.BALANCED)
            if (input.idleMinutes >= 30 && input.neighbours == 0) {
                mode = cap(mode, DutyMode.BALANCED)
            }
            return mode
        }

        // Screen off from here.
        val night = input.hourOfDay >= 23 || input.hourOfDay < 6
        mode = when {
            // A conversation is live (ack/message moments ago): stay at
            // Balanced so replies land immediately.
            input.idleMinutes < 2 -> DutyMode.BALANCED
            night && input.idleMinutes >= 20 -> DutyMode.DEEP_SAVER
            input.idleMinutes >= 10 -> DutyMode.SAVER
            // Dense crowd: plenty of other phones relay, we can nap
            // between bursts sooner.
            input.neighbours >= 11 && input.idleMinutes >= 5 -> DutyMode.SAVER
            weakBattery && input.idleMinutes >= 5 -> DutyMode.SAVER
            else -> DutyMode.BALANCED
        }
        if (weakBattery) mode = cap(mode, DutyMode.SAVER)
        // Unsent mail waiting: never deep-sleep on it (except the
        // low-battery branch above, where survival wins). The retry
        // loop and carry flush still need burst windows to hear acks.
        if (input.hasPending && mode == DutyMode.DEEP_SAVER) {
            mode = DutyMode.SAVER
        }
        return mode
    }
}

/**
 * Per-device BLE tuning. Two layers:
 * 1. A conservative quirk table: some vendors' extended-advertising
 *    stacks are known to drop or truncate very large advertisements,
 *    so fragment size is capped before the first failure.
 * 2. Learned fallback: if advertising actually fails with
 *    DATA_TOO_LARGE / INTERNAL_ERROR, the cap steps down a tier and is
 *    remembered (MeshEngine persists it), ending at legacy 8-byte
 *    fragments, which every stack handles.
 */
object BleTuning {

    /** Fragment payload tiers, largest first. 8 = legacy advertising. */
    val CAP_TIERS = listOf(220, 180, 160, 120, 60, 8)

    /**
     * Conservative fragment cap for this device, or 0 for no cap.
     * Caps only ever shrink fragments (more, smaller packets); they
     * never change the wire format, so mixed phones still interoperate.
     */
    fun quirkCap(manufacturer: String, model: String, sdkInt: Int): Int {
        val maker = manufacturer.lowercase()
        val modelUpper = model.uppercase()
        var cap = 0
        // Early extended-advertising stacks (Android 8/9 era) were the
        // flakiest with large sets.
        if (sdkInt < 29) cap = 120
        when {
            // Aggressive vendor Bluetooth stacks / power managers that
            // have historically truncated large extended advertisements.
            maker.contains("xiaomi") || maker.contains("redmi") ||
                maker.contains("poco") || maker.contains("huawei") ||
                maker.contains("honor") -> cap = tighter(cap, 160)
            maker.contains("oppo") || maker.contains("vivo") ||
                maker.contains("realme") -> cap = tighter(cap, 180)
            // Galaxy S8/S9-era Samsung stacks.
            maker.contains("samsung") &&
                (modelUpper.startsWith("SM-G95") ||
                    modelUpper.startsWith("SM-G96")) -> cap = tighter(cap, 120)
        }
        return cap
    }

    private fun tighter(current: Int, candidate: Int): Int =
        if (current == 0) candidate else minOf(current, candidate)

    /** Next smaller tier below [currentCap]; 8 (legacy) is the floor. */
    fun nextCapTier(currentCap: Int): Int =
        CAP_TIERS.firstOrNull { it < currentCap } ?: 8
}

/**
 * Version gossip: profile packets carry the sender's app version, so a
 * phone can tell its user "a nearby phone runs a newer Mesh Messenger —
 * ask them to share the APK" with no internet update check at all.
 */
object VersionGossip {

    /** Keeps only a sane version string from an untrusted profile. */
    fun sanitize(raw: String): String =
        raw.trim().take(16).filter { it.isDigit() || it == '.' }
            .trim('.')

    /**
     * Compares dotted numeric versions ("7.0" vs "6.3.1").
     * Returns negative / zero / positive like [Comparable.compareTo].
     * Unparseable input compares as 0.0, never as newer.
     */
    fun compare(a: String, b: String): Int {
        val left = parts(a)
        val right = parts(b)
        for (i in 0 until maxOf(left.size, right.size)) {
            val l = left.getOrElse(i) { 0 }
            val r = right.getOrElse(i) { 0 }
            if (l != r) return l.compareTo(r)
        }
        return 0
    }

    fun isNewer(candidate: String, mine: String): Boolean =
        candidate.isNotBlank() && compare(candidate, mine) > 0

    private fun parts(version: String): List<Int> =
        sanitize(version).split('.')
            .mapNotNull { it.toIntOrNull() }
            .ifEmpty { listOf(0) }
}
