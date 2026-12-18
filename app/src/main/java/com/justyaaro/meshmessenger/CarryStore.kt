package com.justyaaro.meshmessenger

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/**
 * Store-carry-forward (Phase 1, v6.0): relay phones keep a copy of packets
 * they relayed — on disk, surviving restarts — and re-broadcast them later.
 *
 * This is what makes the mesh work when sender and recipient are never in
 * range at the same time: a phone that heard a packet in one street can
 * carry it (in a pocket, on a bus) and deliver it in another street hours
 * later, or hand it to a fresh chain of phones it meets along the way.
 *
 * Only the wire packet is stored. For encrypted chats that is ciphertext;
 * a carrying phone learns no more than any relay already sees (sender and
 * recipient Mesh IDs, timing, size).
 *
 * Limits: at most [MAX_ENTRIES] packets, each kept [KEEP_MS] (72 hours),
 * re-aired on a backing-off schedule (see [MeshRouting.carryIntervalMs])
 * and immediately when the recipient is heard nearby.
 */
object CarryStore {

    private const val PREFS = "mesh_carry"
    private const val KEY_ENTRIES = "entries"
    private const val MAX_ENTRIES = 300
    private const val KEEP_MS = 72L * 60 * 60 * 1000

    data class Entry(
        val key: String,
        val recipientId: String,
        val packetBytes: ByteArray,
        val storedAt: Long,
        val lastAiredAt: Long,
        val airCount: Int
    )

    /** Stores (or refreshes) one relay packet. [key] dedupes re-hearings. */
    @Synchronized
    fun add(context: Context, key: String, recipientId: String, packetBytes: ByteArray) {
        val now = System.currentTimeMillis()
        val entries = load(context).toMutableList()
        val existing = entries.indexOfFirst { it.key == key }
        if (existing >= 0) {
            // Already carrying it; keep the original schedule.
            return
        }
        entries.add(Entry(key, recipientId, packetBytes, now, now, 0))
        save(context, prune(entries, now))
    }

    /**
     * Packets due for re-broadcast now. A packet addressed to someone in
     * [heardIds] (heard in the last minute) is due almost immediately —
     * that is the delivery moment store-carry exists for. Others follow
     * the backoff schedule and stop after [MeshRouting.CARRY_MAX_AIRS].
     */
    @Synchronized
    fun due(context: Context, heardIds: Set<String>, limit: Int = 24): List<Entry> {
        val now = System.currentTimeMillis()
        val entries = prune(load(context), now)
        val due = entries.filter { entry ->
            when {
                entry.recipientId in heardIds ->
                    now - entry.lastAiredAt >= 30_000L
                entry.airCount >= MeshRouting.CARRY_MAX_AIRS -> false
                else -> now - entry.lastAiredAt >=
                    MeshRouting.carryIntervalMs(entry.airCount)
            }
        }
        // Recipient-nearby packets first, then oldest.
        return due.sortedWith(
            compareByDescending<Entry> { it.recipientId in heardIds }
                .thenBy { it.storedAt }
        ).take(limit)
    }

    /** Marks entries as re-aired now (advances their backoff schedule). */
    @Synchronized
    fun markAired(context: Context, keys: Collection<String>) {
        if (keys.isEmpty()) return
        val now = System.currentTimeMillis()
        val keySet = keys.toSet()
        val entries = load(context).map { entry ->
            if (entry.key in keySet) {
                entry.copy(lastAiredAt = now, airCount = entry.airCount + 1)
            } else entry
        }
        save(context, prune(entries, now))
    }

    /** How many packets this phone is currently carrying for others. */
    @Synchronized
    fun count(context: Context): Int =
        prune(load(context), System.currentTimeMillis()).size

    private fun prune(entries: List<Entry>, now: Long): List<Entry> {
        val fresh = entries.filter { now - it.storedAt < KEEP_MS }
        return if (fresh.size <= MAX_ENTRIES) fresh
        else fresh.sortedByDescending { it.storedAt }.take(MAX_ENTRIES)
    }

    private fun load(context: Context): List<Entry> {
        val raw = prefs(context).getString(KEY_ENTRIES, "[]") ?: "[]"
        val array = try {
            JSONArray(raw)
        } catch (e: Exception) {
            return emptyList()
        }
        val result = mutableListOf<Entry>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val bytes = try {
                Base64.decode(obj.optString("bytes", ""), Base64.NO_WRAP)
            } catch (e: Exception) {
                continue
            }
            if (bytes.isEmpty()) continue
            result.add(
                Entry(
                    key = obj.optString("key", ""),
                    recipientId = obj.optString("recipient", ""),
                    packetBytes = bytes,
                    storedAt = obj.optLong("storedAt", 0L),
                    lastAiredAt = obj.optLong("lastAiredAt", 0L),
                    airCount = obj.optInt("airCount", 0)
                )
            )
        }
        return result
    }

    private fun save(context: Context, entries: List<Entry>) {
        val array = JSONArray()
        for (entry in entries) {
            array.put(
                JSONObject()
                    .put("key", entry.key)
                    .put("recipient", entry.recipientId)
                    .put(
                        "bytes",
                        Base64.encodeToString(entry.packetBytes, Base64.NO_WRAP)
                    )
                    .put("storedAt", entry.storedAt)
                    .put("lastAiredAt", entry.lastAiredAt)
                    .put("airCount", entry.airCount)
            )
        }
        prefs(context).edit().putString(KEY_ENTRIES, array.toString()).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
