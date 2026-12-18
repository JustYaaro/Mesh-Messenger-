package com.justyaaro.meshmessenger

/**
 * Smart-routing decisions for the mesh (Phase 1, v6.0).
 *
 * Pure functions, no Android dependencies, so they are unit-testable.
 *
 * The old mesh was blind flooding: every phone relayed every packet once.
 * In a dense crowd that means dozens of phones shouting the same fragment
 * at once — collisions, congestion and battery burn, while delivery does
 * not get any faster. The rules here keep flooding where it helps (sparse
 * areas, the weak-signal frontier, packets heading toward a neighbour we
 * can actually hear) and thin it out where it only adds noise. A phone
 * that skips a relay still keeps the packet in the carry store, so a
 * skipped relay is a delay, never a loss.
 */
object MeshRouting {

    /** Neighbours heard in the last minute at/above which we call it dense. */
    const val DENSE_NEIGHBOURS = 11

    /**
     * Probability (0..1) that this phone should relay a packet now.
     *
     * @param neighbours distinct mesh phones heard in the last 60s
     * @param rssi signal strength of the hearing, dBm (BLE); -127 = unknown
     * @param recipientNearby we have heard the recipient recently, so this
     *   relay is likely the last hop — always worth airing
     * @param groupPacket group traffic must reach many members, relay more
     */
    fun relayProbability(
        neighbours: Int,
        rssi: Int,
        recipientNearby: Boolean,
        groupPacket: Boolean
    ): Double {
        if (recipientNearby) return 1.0
        // Weak signal = we are at the edge of the sender's range. Relaying
        // from the frontier is what actually extends reach — always relay.
        if (rssi in -110..-88) return 1.0
        var p = when {
            neighbours <= 3 -> 1.0
            neighbours <= 6 -> 0.8
            neighbours <= 10 -> 0.6
            neighbours <= 20 -> 0.45
            else -> 0.35
        }
        // Very strong signal: we are right next to the sender, so many
        // other phones heard it too. Thin out a little more.
        if (rssi > -55) p *= 0.8
        if (groupPacket) p = maxOf(p, 0.7)
        return p.coerceIn(0.0, 1.0)
    }

    /**
     * Deterministic coin flip for one packet on one phone: the same packet
     * always gets the same decision here (no flip-flopping on re-hearings),
     * while different phones roll differently, so a subset relays.
     */
    fun shouldRelay(
        packetKey: String,
        myId: String,
        neighbours: Int,
        rssi: Int,
        recipientNearby: Boolean,
        groupPacket: Boolean
    ): Boolean {
        val p = relayProbability(neighbours, rssi, recipientNearby, groupPacket)
        if (p >= 1.0) return true
        return hash01("$packetKey|$myId") < p
    }

    /**
     * Small random-looking delay before relaying, so phones that do relay
     * do not all transmit in the same instant. Sparse areas relay at once.
     */
    fun relayDelayMs(neighbours: Int, packetKey: String, myId: String): Long {
        if (neighbours <= 3) return 0L
        val spread = when {
            neighbours <= 6 -> 250L
            neighbours <= 10 -> 450L
            else -> 700L
        }
        return (hash01("delay|$packetKey|$myId") * spread).toLong()
    }

    /**
     * Starting TTL for a fresh packet. Sparse mesh: give it more hops so it
     * can cross a thin chain of phones. Dense mesh: fewer hops, the crowd
     * carries it sideways fast and extra hops only add congestion. A
     * recipient we can already hear needs only a couple of hops.
     */
    fun initialTtl(neighbours: Int, recipientNearby: Boolean): Int = when {
        recipientNearby -> 3
        neighbours <= 2 -> 8
        neighbours <= 6 -> 6
        neighbours <= 15 -> Packet.DEFAULT_TTL
        else -> 4
    }

    /**
     * How long a carried packet waits between re-broadcasts, by how many
     * times it has already re-aired. Early re-airs catch people walking
     * past; later ones back off so old packets do not haunt the mesh.
     */
    fun carryIntervalMs(airCount: Int): Long = when {
        airCount <= 0 -> 2 * 60_000L
        airCount == 1 -> 5 * 60_000L
        airCount == 2 -> 15 * 60_000L
        airCount == 3 -> 30 * 60_000L
        else -> 60 * 60_000L
    }

    /** Max re-broadcasts of one carried packet (plus recipient-triggered). */
    const val CARRY_MAX_AIRS = 10

    /** Stable hash of a string into [0, 1). FNV-1a, no crypto needed. */
    fun hash01(text: String): Double {
        var hash = -3750763034362895579L // FNV offset basis (signed)
        for (c in text) {
            hash = hash xor c.code.toLong()
            hash *= 1099511628211L // FNV prime; overflow is intended
        }
        // MurmurHash3 finalizer: raw FNV-1a top bits barely move when
        // only the last characters differ (e.g. similar phone IDs), so
        // every phone rolled the same relay decision. Avalanche first.
        hash = hash xor (hash ushr 33)
        hash *= -49064778989728563L // 0xff51afd7ed558ccd
        hash = hash xor (hash ushr 33)
        hash *= -4265267296055464877L // 0xc4ceb9fe1a85ec53
        hash = hash xor (hash ushr 33)
        // Top 53 bits -> double in [0, 1), like Random.nextDouble.
        return (hash ushr 11).toDouble() / (1L shl 53).toDouble()
    }
}
