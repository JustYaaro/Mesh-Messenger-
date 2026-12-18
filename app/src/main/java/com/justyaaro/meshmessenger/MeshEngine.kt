package com.justyaaro.meshmessenger

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The mesh transport: connectionless Bluetooth LE broadcast.
 *
 * There is no pairing, no GATT connection, no WiFi and no internet. A phone
 * "shouts" each packet as a BLE advertisement; every nearby Mesh Messenger
 * phone hears it. If a packet is addressed to someone else and still has
 * hops left (TTL), the phone re-broadcasts it once — that relaying is what
 * turns a crowd of phones into a mesh that can carry a message much
 * further than one phone's Bluetooth range.
 *
 * Packets ride in manufacturer-specific advertisement data under the
 * Bluetooth SIG test company ID 0xFFFF, identified by our magic byte.
 * Phones with extended advertising send big fragments; older phones fall
 * back to legacy advertisements with 8 payload bytes per fragment.
 */
object MeshEngine {

    private const val COMPANY_ID = 0xFFFF
    // Airtime per fragment in the rotation. Was 700ms round-robin through
    // the whole queue — the single biggest cause of slow delivery. With a
    // 100ms advertising interval, 120ms gives each fragment roughly one
    // full advertisement event before the next fragment takes the air.
    private const val ROTATE_FAST_MS = 120L
    private const val ROTATE_BALANCED_MS = 300L
    private const val ROTATE_LEGACY_MS = 250L   // legacy adv must stop/restart per fragment
    // How long a packet stays in rotation, by priority (see below).
    // Shorter windows for low-value packets keep the queue clear so real
    // messages are never stuck behind stale typing/profile traffic.
    private const val BROADCAST_ACK_MS = 10_000L
    private const val BROADCAST_OWN_MS = 25_000L
    private const val BROADCAST_RELAY_MS = 15_000L
    private const val BROADCAST_PROFILE_MS = 12_000L
    private const val BROADCAST_TYPING_MS = 4_000L

    // Airtime priority: lower airs first. Acks first (they stop the other
    // phone retrying), then our own messages, then relays, then profile
    // and typing which must never block a message.
    private const val PRIO_ACK = 0
    private const val PRIO_OWN = 1
    private const val PRIO_RELAY = 2
    private const val PRIO_PROFILE = 3
    private const val PRIO_TYPING = 4
    // Short enough that store-and-forward retries (every ~2 min, same packet
    // id) are reprocessed and re-acked, long enough to stop relay loops.
    private const val SEEN_TTL_MS = 90_000L
    private const val REASSEMBLY_TTL_MS = 5 * 60_000L
    private const val LEGACY_PAYLOAD = 8        // 24-byte adv data - 16-byte header
    // 220 payload + 16 header + ~4 advertisement structure stays under
    // the 251-byte size every extended-advertising stack handles, while
    // nearly doubling the old 120-byte fragments (fewer fragments =
    // fewer rotation slots = faster long/encrypted messages).
    private const val MAX_EXTENDED_PAYLOAD = 220

    /** UI refresh hooks (activities register while visible). */
    val listeners = CopyOnWriteArrayList<() -> Unit>()

    private var statusRes: Int = R.string.mesh_not_started
    private var statusArg: Int? = null

    /** Mesh status in the chosen app language. */
    val statusText: String
        get() {
            val context = appContext ?: return "Mesh not started"
            val localized = Settings.wrap(context)
            val arg = statusArg
            return if (arg != null) localized.getString(statusRes, arg)
            else localized.getString(statusRes)
        }

    private var appContext: Context? = null
    private var myId: String = ""
    private var adapter: BluetoothAdapter? = null
    private var scanner: BluetoothLeScanner? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanning = false
    private var extendedSupported = false
    private var extendedMaxData = 0

    private val handler = Handler(Looper.getMainLooper())
    private val lock = Any()

    private class Queued(
        val bytes: ByteArray,
        val expiresAt: Long,
        val priority: Int,
        val key: String,
        val enqueuedAt: Long
    ) {
        var airCount = 0
        var lastAiredAt = 0L
    }
    private val queue = mutableListOf<Queued>()
    private var rotating = false

    /** In-memory throttle so markHeard JSON work happens at most /30s/sender. */
    private val heardCache = HashMap<String, Long>()

    // Smart routing state (Phase 1): who is around right now, and how
    // strongly we hear them. Density + signal decide relay probability,
    // relay delay and starting TTL (see MeshRouting).
    private class Neighbour(var lastSeenAt: Long, var rssi: Int)
    private val neighbours = HashMap<String, Neighbour>()

    /** Distinct mesh phones heard in the last minute. */
    fun neighbourCount(): Int {
        val cutoff = System.currentTimeMillis() - 60_000L
        synchronized(lock) {
            neighbours.entries.removeAll { it.value.lastSeenAt < cutoff }
            return neighbours.size
        }
    }

    private fun heardRecently(id: String, withinMs: Long = 60_000L): Boolean {
        val neighbour = synchronized(lock) { neighbours[id] } ?: return false
        return System.currentTimeMillis() - neighbour.lastSeenAt < withinMs
    }

    /** Packets this phone is carrying for others (store-carry-forward). */
    fun carriedCount(): Int =
        appContext?.let { CarryStore.count(it) } ?: 0

    /** True when the Wi-Fi Aware second radio is up. */
    fun wifiAwareActive(): Boolean = WifiAwareTransport.active

    private fun fastMode(): Boolean =
        appContext?.let { Settings.fastMode(it) } ?: true

    private fun rotateMs(): Long = when {
        maxPayload() <= LEGACY_PAYLOAD -> ROTATE_LEGACY_MS
        fastMode() -> ROTATE_FAST_MS
        else -> ROTATE_BALANCED_MS
    }

    // Dedupe: "sender|messageId|chunk" -> first-seen time. Without this,
    // relayed packets would bounce around the mesh forever.
    private val seen = LinkedHashMap<String, Long>()

    private class Partial(val total: Int, val createdAt: Long) {
        val chunks = arrayOfNulls<ByteArray>(total)
        var received = 0
    }
    private val partials = HashMap<String, Partial>()

    /** Contact whose chat is currently open (read receipts, no notification). */
    @Volatile var openChatId: String? = null

    /** senderId -> typing-until time, from real typing packets only. */
    private val typingUntil = HashMap<String, Long>()

    fun isTyping(contactId: String): Boolean =
        (typingUntil[contactId] ?: 0L) > System.currentTimeMillis()

    /** Group typing: any member typing in this group right now. */
    fun groupTypingName(groupId: String): String? {
        val now = System.currentTimeMillis()
        val prefix = "G:$groupId|"
        val entry = typingUntil.entries.firstOrNull {
            it.key.startsWith(prefix) && it.value > now
        } ?: return null
        return entry.key.removePrefix(prefix)
    }

    private val lastRetryAt = HashMap<String, Long>()
    private var retryScheduled = false

    // ------------------------------------------------------------------ setup

    fun start(context: Context) {
        appContext = Settings.wrap(context.applicationContext)
        myId = Identity.myId(context)
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        adapter = manager?.adapter
        val bt = adapter
        when {
            bt == null -> setStatus(R.string.status_no_bluetooth)
            !hasBlePermissions(context) ->
                setStatus(R.string.status_permission)
            !bt.isEnabled ->
                setStatus(R.string.status_bt_off)
            else -> {
                scanner = bt.bluetoothLeScanner
                advertiser = bt.bluetoothLeAdvertiser
                extendedSupported = bt.isLeExtendedAdvertisingSupported
                extendedMaxData = if (extendedSupported) bt.leMaximumAdvertisingDataLength else 0
                startScanning()
                scheduleRetries()
                startWifiAware()
                flushCarry()
                if (scanning) {
                    setStatus(R.string.status_active)
                }
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            queue.clear()
            rotating = false
        }
        handler.removeCallbacks(rotateRunnable)
        stopAdvertising()
        try {
            scanner?.stopScan(scanCallback)
        } catch (e: Exception) {
            // Bluetooth may already be off; nothing to clean up.
        }
        scanning = false
        WifiAwareTransport.stop()
    }

    /** Starts/stops the Wi-Fi Aware radio to match the setting. */
    fun applyWifiAwareSetting() {
        val context = appContext ?: return
        if (Settings.wifiAware(context)) startWifiAware()
        else WifiAwareTransport.stop()
    }

    private fun startWifiAware() {
        val context = appContext ?: return
        if (!Settings.wifiAware(context)) return
        WifiAwareTransport.start(
            context, myId,
            onPacket = { bytes ->
                Packet.decode(bytes)?.let { handlePacket(it, rssi = -70) }
            },
            onPeer = { peerId -> onNeighbourAppeared(peerId, -70) }
        )
    }

    fun hasBlePermissions(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        val scan = ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN)
        val advertise =
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADVERTISE)
        return scan == PackageManager.PERMISSION_GRANTED &&
            advertise == PackageManager.PERMISSION_GRANTED
    }

    /** Largest payload fragment this phone can broadcast. */
    fun maxPayload(): Int {
        if (!extendedSupported) return LEGACY_PAYLOAD
        // Leave room for advertisement structure overhead around our data.
        val capacity = extendedMaxData - 40 - Packet.HEADER_SIZE
        return if (capacity < 16) LEGACY_PAYLOAD
        else minOf(MAX_EXTENDED_PAYLOAD, capacity)
    }

    /** Rough character limit for one message on this phone. */
    fun maxMessageChars(): Int = maxPayload() * Packet.MAX_CHUNKS

    // ---------------------------------------------------------------- sending

    /**
     * Queues [text] for broadcast to [recipientId]. Returns false if the
     * text is too long to fragment on this phone.
     */
    fun sendText(recipientId: String, text: String): Boolean =
        sendPayload(recipientId, text, null)

    /**
     * Queues a wire payload for broadcast. [fixedPacketId] keeps the packet
     * id stable across retries so receivers dedupe instead of duplicating.
     */
    fun sendPayload(recipientId: String, payload: String, fixedPacketId: Int?): Boolean {
        // End-to-end encryption: once we hold the contact's public key,
        // everything except profile packets (which carry the key itself)
        // travels as ciphertext. Relay phones see only the envelope.
        // Group-addressed payloads are already group-key encrypted inside.
        val context = appContext
        var wirePayload = payload
        val parsed = Wire.parse(payload)
        if (context != null && parsed != null &&
            parsed.type != Wire.TYPE_PROFILE &&
            parsed.type != Wire.TYPE_ENCRYPTED &&
            parsed.type != Wire.TYPE_GROUP
        ) {
            Crypto.encryptFor(context, recipientId, payload)?.let { cipher ->
                wirePayload = Wire.encrypted(cipher)
            }
        }
        // Acks keep the fixed default TTL so the original sender can read
        // how many relays the ack crossed from the TTL that comes back.
        val ttl = if (parsed?.type == Wire.TYPE_ACK || parsed?.type == Wire.TYPE_READ) {
            Packet.DEFAULT_TTL
        } else {
            MeshRouting.initialTtl(neighbourCount(), heardRecently(recipientId))
        }
        val packets = Packet.fragment(
            myId, recipientId, wirePayload, maxPayload(), fixedPacketId, ttl
        ) ?: return false
        val (priority, windowMs, keyBase) = when (parsed?.type) {
            Wire.TYPE_ACK, Wire.TYPE_READ ->
                Triple(PRIO_ACK, BROADCAST_ACK_MS, "ack|$recipientId|${payload.hashCode()}")
            Wire.TYPE_TYPING ->
                Triple(PRIO_TYPING, BROADCAST_TYPING_MS, "typing|$recipientId")
            Wire.TYPE_PROFILE ->
                Triple(PRIO_PROFILE, BROADCAST_PROFILE_MS, "profile|$recipientId")
            else ->
                Triple(PRIO_OWN, BROADCAST_OWN_MS, "own|$recipientId|${payloadDigest(payload)}")
        }
        val now = System.currentTimeMillis()
        synchronized(lock) {
            // Mark our own chunks as seen so relays of them coming back
            // around the mesh are ignored instead of re-relayed by us.
            for (packet in packets) {
                seen[seenKey(packet)] = now
                // Same key replaces the queued copy instead of duplicating
                // it: retries, repeated typing and profile refreshes take
                // one queue slot, not many.
                enqueueLocked(
                    Queued(
                        packet.encode(), now + windowMs, priority,
                        "$keyBase|${packet.chunkIndex}", now
                    )
                )
            }
        }
        ensureRotating()
        // Second radio: same packets over Wi-Fi Aware where available.
        for (packet in packets) WifiAwareTransport.broadcast(packet.encode())
        return true
    }

    fun sendAck(toId: String, uid: String) {
        sendPayload(toId, Wire.ack(uid), null)
    }

    fun sendReadReceipt(toId: String, uid: String) {
        val context = appContext ?: return
        if (!Settings.readReceipts(context)) return
        sendPayload(toId, Wire.read(uid), null)
    }

    fun sendTyping(toId: String) {
        val context = appContext ?: return
        if (!Settings.typingIndicator(context)) return
        sendPayload(toId, Wire.typing(), null)
    }

    fun sendProfile(toId: String) {
        val context = appContext ?: return
        sendPayload(
            toId,
            Wire.profile(
                Identity.myName(context),
                Identity.myAbout(context),
                Crypto.myPublicKeyB64(context)
            ),
            null
        )
    }

    // ---------------------------------------------------------------- groups

    /**
     * Sends an inner wire payload to a group, encrypted with the group
     * key. Returns the full envelope payload (for retry storage), or null
     * when the group has no key yet / payload too long.
     */
    fun groupEnvelope(group: Group, innerPayload: String): String? {
        val context = appContext ?: return null
        if (group.keyB64.isBlank()) return null
        val cipher = Crypto.encryptWithGroupKey(group.keyB64, innerPayload) ?: return null
        return Wire.group(group.id, Identity.myName(context), cipher)
    }

    fun sendToGroup(group: Group, innerPayload: String, fixedPacketId: Int?): String? {
        val envelope = groupEnvelope(group, innerPayload) ?: return null
        return if (sendPayload(group.id, envelope, fixedPacketId)) envelope else null
    }

    /**
     * Invites a member: the group key only ever travels inside pairwise
     * encryption. Without the member's public key the invite queues and
     * flushes when their profile/key arrives. Returns true if sent now.
     */
    fun inviteToGroup(group: Group, memberId: String): Boolean {
        val context = appContext ?: return false
        if (memberId == myId) return true
        if (!Crypto.hasKeyFor(context, memberId)) {
            Store.queuePendingInvite(context, memberId, group.id)
            sendProfile(memberId) // prompt them to share theirs back
            return false
        }
        return sendPayload(
            memberId,
            Wire.invite(
                group.id, group.name, group.creatorId,
                group.members.joinToString(","), group.keyB64
            ),
            null
        )
    }

    fun flushPendingInvites(memberId: String) {
        val context = appContext ?: return
        for (groupId in Store.takePendingInvites(context, memberId)) {
            val group = Store.group(context, groupId) ?: continue
            if (!group.left && memberId in group.members) inviteToGroup(group, memberId)
        }
    }

    /** Membership sync to one member (pairwise-encrypted when key known). */
    fun sendGroupUpdate(
        group: Group, action: String, toMemberId: String,
        includeKey: Boolean = false
    ) {
        if (toMemberId == myId) return
        sendPayload(
            toMemberId,
            Wire.groupUpdate(
                group.id, action, group.name,
                group.members.joinToString(","),
                if (includeKey) group.keyB64 else ""
            ),
            null
        )
    }

    fun broadcastProfileToContacts() {
        val context = appContext ?: return
        for (contact in Store.contacts(context)) {
            if (!contact.blocked) sendProfile(contact.id)
        }
    }

    /**
     * Store-and-forward: outgoing messages without a delivery ack are
     * re-broadcast every couple of minutes for up to 24 hours, surviving
     * restarts because the payload is persisted with the message.
     */
    private fun scheduleRetries() {
        if (retryScheduled) return
        retryScheduled = true
        val runnable = object : Runnable {
            override fun run() {
                retryPending()
                flushCarry()
                handler.postDelayed(this, 15_000L)
            }
        }
        handler.postDelayed(runnable, 15_000L)
    }

    /**
     * Fast retries while the conversation is live, backing off to save
     * battery when the recipient is simply not around. Was a flat ~2 min,
     * which made a single lost ack feel like a stuck message.
     */
    private fun retryIntervalMs(messageAgeMs: Long): Long = when {
        messageAgeMs < 60_000L -> 15_000L
        messageAgeMs < 5 * 60_000L -> 30_000L
        messageAgeMs < 30 * 60_000L -> 60_000L
        else -> 180_000L
    }

    private fun retryPending() {
        val context = appContext ?: return
        val now = System.currentTimeMillis()
        for ((contactId, message) in Store.pendingOutgoing(context)) {
            val last = lastRetryAt[message.uid] ?: 0L
            if (now - last < retryIntervalMs(now - message.timestamp)) continue
            lastRetryAt[message.uid] = now
            // Fresh packet id on retry (the message uid inside the payload
            // is unchanged, so the receiver dedupes the message itself but
            // still re-acks). Reusing the old packet id meant the
            // receiver's 90s dedupe swallowed the retry without an ack.
            if (sendPayload(contactId, message.payload, null)) {
                if (message.status == MsgStatus.WAITING) {
                    val chatKey = if (Store.group(context, contactId) != null) {
                        "G:$contactId"
                    } else contactId
                    Store.updateMessage(context, chatKey, message.uid) {
                        it.copy(status = MsgStatus.SENT)
                    }
                }
            }
        }
    }

    private fun enqueueRelay(packet: Packet) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            enqueueLocked(
                Queued(
                    packet.encode(), now + BROADCAST_RELAY_MS, PRIO_RELAY,
                    "relay|${packet.senderId}|${packet.messageId}|${packet.chunkIndex}",
                    now
                )
            )
        }
        ensureRotating()
        WifiAwareTransport.broadcast(packet.encode())
    }

    /**
     * Store-carry-forward: keep this relay packet on disk and re-air it
     * later (see CarryStore). Called for every packet we relay or skip —
     * skipping a relay in a dense crowd must never lose the packet.
     */
    private fun carry(packet: Packet) {
        val context = appContext ?: return
        CarryStore.add(
            context,
            "carry|${packet.senderId}|${packet.messageId}|${packet.chunkIndex}",
            packet.recipientId,
            packet.encode()
        )
    }

    /** Re-broadcasts carried packets that are due (recipient near / backoff). */
    private fun flushCarry() {
        val context = appContext ?: return
        val cutoff = System.currentTimeMillis() - 60_000L
        val heard = synchronized(lock) {
            neighbours.filterValues { it.lastSeenAt >= cutoff }.keys.toSet()
        }
        val due = CarryStore.due(context, heard)
        if (due.isEmpty()) return
        for (entry in due) {
            val packet = Packet.decode(entry.packetBytes) ?: continue
            if (packet.senderId == myId) continue
            enqueueRelay(packet)
        }
        CarryStore.markAired(context, due.map { it.key })
    }

    /**
     * A mesh phone we have not heard for a while just appeared: hand it
     * anything we are carrying for it, and refresh profiles with contacts.
     */
    private fun onNeighbourAppeared(id: String, rssi: Int) {
        if (id == myId || id.isBlank()) return
        val now = System.currentTimeMillis()
        val isNew = synchronized(lock) {
            val previous = neighbours[id]
            neighbours[id] = Neighbour(now, rssi)
            previous == null || now - previous.lastSeenAt > 5 * 60_000L
        }
        if (!isNew) return
        flushCarry()
        val context = appContext ?: return
        if (Store.contact(context, id) != null) sendProfile(id)
    }

    /** Caller holds [lock]. Same-key entries replace; queue is capped. */
    private fun enqueueLocked(entry: Queued) {
        queue.removeAll { it.key == entry.key }
        if (queue.size >= 240) {
            // Drop the least valuable stale traffic first.
            val victim = queue.maxWithOrNull(
                compareBy<Queued> { it.priority }.thenBy { -it.enqueuedAt }
            )
            if (victim != null && victim.priority >= entry.priority) {
                queue.remove(victim)
            } else return
        }
        queue.add(entry)
    }

    private fun payloadDigest(payload: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(payload.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    private fun ensureRotating() {
        handler.post {
            synchronized(lock) {
                if (rotating) return@post
                rotating = true
            }
            handler.post(rotateRunnable)
        }
    }

    /**
     * Advertisement rotation: a BLE advertisement carries one payload at a
     * time, so queued fragments take turns on air. Scheduling rules:
     *  1. A fragment that has never aired goes first (by priority), so a
     *     just-sent message is on air within a slot or two instead of
     *     waiting behind every repeat already in the queue.
     *  2. Repeats are chosen by priority with aging, so relays and even
     *     typing eventually air, but never ahead of a fresh message/ack.
     */
    private val rotateRunnable = object : Runnable {
        override fun run() {
            val next: ByteArray?
            synchronized(lock) {
                val now = System.currentTimeMillis()
                queue.removeAll { it.expiresAt < now }
                if (queue.isEmpty()) {
                    rotating = false
                    next = null
                } else {
                    val fresh = queue.filter { it.airCount == 0 }
                    val pick = if (fresh.isNotEmpty()) {
                        fresh.minWithOrNull(
                            compareBy<Queued> { it.priority }.thenBy { it.enqueuedAt }
                        )
                    } else {
                        queue.minByOrNull { entry ->
                            entry.priority * 3_000L -
                                minOf(now - entry.lastAiredAt, 6_000L)
                        }
                    }
                    pick!!.airCount++
                    pick.lastAiredAt = now
                    next = pick.bytes
                }
            }
            if (next == null) {
                stopAdvertising()
                return
            }
            advertise(next)
            handler.postDelayed(this, rotateMs())
        }
    }

    /** Re-apply scan/advertise speed after the Fast mode setting changes. */
    fun applySpeedMode() {
        try {
            scanner?.stopScan(scanCallback)
        } catch (e: Exception) {
            // Bluetooth may be off; startScanning reports status.
        }
        scanning = false
        stopAdvertising()
        if (adapter?.isEnabled == true && appContext?.let { hasBlePermissions(it) } == true) {
            startScanning()
        }
        synchronized(lock) {
            if (queue.isNotEmpty()) ensureRotating()
        }
    }

    private var advertisingSet: AdvertisingSet? = null

    private val advertisingSetCallback = object : AdvertisingSetCallback() {
        override fun onAdvertisingSetStarted(
            set: AdvertisingSet?,
            txPower: Int,
            status: Int
        ) {
            if (status == ADVERTISE_SUCCESS) {
                advertisingSet = set
            } else {
                setStatus(R.string.status_broadcast_error, status)
            }
        }

        override fun onAdvertisingSetStopped(set: AdvertisingSet?) {
            if (advertisingSet === set) advertisingSet = null
        }
    }

    private val legacyAdvertiseCallback = object : AdvertiseCallback() {
        override fun onStartFailure(errorCode: Int) {
            setStatus(R.string.status_broadcast_error, errorCode)
        }
    }

    private fun advertise(bytes: ByteArray) {
        val adv = advertiser ?: return
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addManufacturerData(COMPANY_ID, bytes)
            .build()
        try {
            if (extendedSupported && maxPayload() > LEGACY_PAYLOAD) {
                val set = advertisingSet
                if (set != null) {
                    set.setAdvertisingData(data)
                } else {
                    val params = AdvertisingSetParameters.Builder()
                        .setLegacyMode(false)
                        .setConnectable(false)
                        // INTERVAL_MIN (100ms) in Fast mode vs MEDIUM
                        // (250ms): 2.5x as many chances per second for a
                        // nearby phone to hear each fragment.
                        .setInterval(
                            if (fastMode()) AdvertisingSetParameters.INTERVAL_MIN
                            else AdvertisingSetParameters.INTERVAL_MEDIUM
                        )
                        .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_HIGH)
                        .build()
                    adv.startAdvertisingSet(params, data, null, null, null, advertisingSetCallback)
                }
            } else {
                // Legacy advertising cannot change payload in place:
                // stop and restart with the next fragment.
                adv.stopAdvertising(legacyAdvertiseCallback)
                val settings = AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                    .setConnectable(false)
                    .setTimeout(0)
                    .build()
                adv.startAdvertising(settings, data, legacyAdvertiseCallback)
            }
        } catch (e: SecurityException) {
            setStatus(R.string.status_permission)
        } catch (e: IllegalStateException) {
            setStatus(R.string.status_bt_off)
        }
    }

    private fun stopAdvertising() {
        val adv = advertiser ?: return
        try {
            advertisingSet?.let { adv.stopAdvertisingSet(advertisingSetCallback) }
            advertisingSet = null
            adv.stopAdvertising(legacyAdvertiseCallback)
        } catch (e: Exception) {
            // Already stopped or Bluetooth off.
        }
    }

    // --------------------------------------------------------------- receiving

    private fun startScanning() {
        if (scanning) return
        val bleScanner = scanner ?: run {
            setStatus(R.string.status_scan_unavailable)
            return
        }
        // Only wake up for advertisements carrying our magic byte.
        val filter = ScanFilter.Builder()
            .setManufacturerData(
                COMPANY_ID,
                byteArrayOf(Packet.MAGIC),
                byteArrayOf(0xFF.toByte())
            )
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(
                if (fastMode()) ScanSettings.SCAN_MODE_LOW_LATENCY
                else ScanSettings.SCAN_MODE_BALANCED
            )
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .setLegacy(false) // receive both legacy and extended advertisements
            .setReportDelay(0)
            .build()
        try {
            bleScanner.startScan(listOf(filter), settings, scanCallback)
            scanning = true
        } catch (e: SecurityException) {
            setStatus(R.string.status_permission)
        } catch (e: IllegalStateException) {
            setStatus(R.string.status_bt_off)
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            val bytes = result?.scanRecord?.getManufacturerSpecificData(COMPANY_ID) ?: return
            val packet = Packet.decode(bytes) ?: return
            handlePacket(packet, result?.rssi ?: -127)
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            setStatus(R.string.status_scan_failed, errorCode)
        }
    }

    private fun handlePacket(packet: Packet, rssi: Int = -127) {
        if (packet.senderId == myId) return // our own packet coming back around
        onNeighbourAppeared(packet.senderId, rssi)
        // Dedupe FIRST: the same fragment is heard many times per second,
        // and the old order ran JSON parsing (markHeard, group lookup) on
        // every single hearing before discarding duplicates.
        synchronized(lock) {
            val key = seenKey(packet)
            if (seen.containsKey(key)) return // already handled; dedupe stops loops
            seen[key] = System.currentTimeMillis()
            pruneSeen()
        }
        val nowMs = System.currentTimeMillis()
        if (nowMs - (heardCache[packet.senderId] ?: 0L) >= 30_000L) {
            heardCache[packet.senderId] = nowMs
            appContext?.let { Store.markHeard(it, packet.senderId) }
        }
        val context = appContext
        val group = context?.let { Store.group(it, packet.recipientId) }
        val forMyGroup = group != null && !group.left && myId in group.members
        if (packet.recipientId == myId || forMyGroup) {
            reassemble(packet)
            // Group packets also relay onward so members further away
            // (or behind this phone) still receive them.
            if (forMyGroup && packet.ttl > 0) smartRelay(packet, rssi, groupPacket = true)
        } else {
            // Not for us. Carry it either way (store-carry-forward), and
            // relay now if smart routing says this phone should. Even a
            // TTL-0 packet is worth carrying: the recipient may walk into
            // our range later and hear it directly from us.
            if (packet.ttl > 0) {
                smartRelay(packet, rssi, groupPacket = group != null)
            } else {
                carry(packet)
            }
        }
    }

    /**
     * Relay decision + timing (MeshRouting): always in sparse areas, on
     * the weak-signal frontier, and toward a recipient we can hear;
     * probabilistically thinned in a dense crowd so dozens of phones do
     * not shout the same fragment at once. Either way the packet goes
     * into the carry store first, so a skipped relay is only a delay.
     */
    private fun smartRelay(packet: Packet, rssi: Int, groupPacket: Boolean) {
        val relayed = packet.relayed()
        carry(relayed)
        val key = seenKey(packet)
        val neighboursNow = neighbourCount()
        val should = MeshRouting.shouldRelay(
            packetKey = key,
            myId = myId,
            neighbours = neighboursNow,
            rssi = rssi,
            recipientNearby = heardRecently(packet.recipientId),
            groupPacket = groupPacket
        )
        if (!should) return
        val delay = MeshRouting.relayDelayMs(neighboursNow, key, myId)
        if (delay <= 0L) {
            enqueueRelay(relayed)
        } else {
            handler.postDelayed({ enqueueRelay(relayed) }, delay)
        }
    }

    private fun seenKey(packet: Packet): String =
        "${packet.senderId}|${packet.messageId}|${packet.chunkIndex}"

    private fun pruneSeen() {
        val cutoff = System.currentTimeMillis() - SEEN_TTL_MS
        val iterator = seen.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value < cutoff || seen.size > 4000) iterator.remove() else break
        }
    }

    private fun reassemble(packet: Packet) {
        val context = appContext ?: return
        val key = "${packet.senderId}|${packet.messageId}"
        var completeText: String? = null
        synchronized(lock) {
            // Drop stale partial messages whose missing chunks never arrived.
            val cutoff = System.currentTimeMillis() - REASSEMBLY_TTL_MS
            partials.entries.removeAll { it.value.createdAt < cutoff }

            val partial = partials.getOrPut(key) {
                Partial(packet.chunkTotal, System.currentTimeMillis())
            }
            if (partial.chunks[packet.chunkIndex] == null) {
                partial.chunks[packet.chunkIndex] = packet.payload
                partial.received++
            }
            if (partial.received >= partial.total) {
                val joined = partial.chunks.filterNotNull().reduce { acc, chunk -> acc + chunk }
                completeText = String(joined, Charsets.UTF_8)
                partials.remove(key)
            }
        }
        val payload = completeText ?: return
        handlePayload(context, packet.senderId, packet.messageId, payload, packet.recipientId, packetTtl = packet.ttl)
    }

    private fun handlePayload(
        context: Context,
        senderId: String,
        packetMessageId: Int,
        payload: String,
        recipientId: String = "",
        groupId: String? = null,
        groupSenderName: String = "",
        packetTtl: Int = Packet.DEFAULT_TTL
    ) {
        val contact = Store.contact(context, senderId)
        if (contact?.blocked == true) return // blocked: silently drop, no ack
        val chatKey = if (groupId != null) "G:$groupId" else senderId
        val parsed = Wire.parse(payload)
        if (parsed == null) {
            // Legacy plain-text message from an older version.
            receiveTextMessage(
                context, senderId, groupId, groupSenderName,
                uid = "$senderId:$packetMessageId",
                text = payload, replyToUid = "", replyToText = ""
            )
            return
        }
        val f = parsed.fields
        when (parsed.type) {
            Wire.TYPE_ENCRYPTED -> {
                if (f.isEmpty()) return
                val inner = Crypto.decryptFrom(context, senderId, f[0])
                if (inner == null) {
                    // Key mismatch (reinstall?) — share our profile so both
                    // sides re-exchange keys, and drop the undecryptable.
                    sendProfile(senderId)
                    return
                }
                handlePayload(context, senderId, packetMessageId, inner, recipientId, packetTtl = packetTtl)
            }
            Wire.TYPE_GROUP -> {
                if (f.size < 3) return
                val group = Store.group(context, f[0]) ?: return
                if (group.left || myId !in group.members) return
                if (senderId !in group.members) return
                val inner = if (group.keyB64.isBlank()) null
                else Crypto.decryptWithGroupKey(group.keyB64, f[2])
                if (inner == null) {
                    // No group key yet (invite pending) — ask creator again
                    // by sharing our profile/key.
                    sendProfile(group.creatorId)
                    return
                }
                handlePayload(
                    context, senderId, packetMessageId, inner,
                    recipientId, groupId = f[0], groupSenderName = f[1],
                    packetTtl = packetTtl
                )
            }
            Wire.TYPE_INVITE -> {
                if (f.size < 5) return
                val members = f[3].split(",").filter { it.isNotBlank() }
                if (myId !in members) return
                val existing = Store.group(context, f[0])
                Store.saveGroup(
                    context,
                    Group(
                        id = f[0],
                        name = f[1].ifBlank { context.getString(R.string.group_default) },
                        creatorId = f[2],
                        members = members,
                        keyB64 = f[4],
                        pinned = existing?.pinned ?: false,
                        archived = existing?.archived ?: false,
                        muted = existing?.muted ?: false,
                        left = false
                    )
                )
                // Make sure members exist as contacts for names/keys.
                members.forEach { if (it != myId) Store.ensureContact(context, it) }
                sendProfile(senderId)
                notifyListeners()
            }
            Wire.TYPE_GROUP_UPDATE -> {
                if (f.size < 5) return
                handleGroupUpdate(context, senderId, f)
            }
            Wire.TYPE_MESSAGE -> {
                if (f.size < 4) return
                receiveTextMessage(
                    context, senderId, groupId, groupSenderName,
                    uid = f[0], text = f[3], replyToUid = f[1], replyToText = f[2]
                )
            }
            Wire.TYPE_ACK -> {
                if (f.isEmpty()) return
                val ackGroupId = f.getOrNull(1) ?: ""
                if (ackGroupId.isNotBlank()) {
                    Store.updateMessage(context, "G:$ackGroupId", f[0]) { msg ->
                        val acked = (msg.ackedBy + senderId).distinct()
                        msg.copy(
                            ackedBy = acked,
                            status = maxOf(msg.status, MsgStatus.DELIVERED)
                        )
                    }
                } else {
                    // Acks start at the fixed default TTL, so the TTL that
                    // arrives tells us how many relays it crossed.
                    val hops = (Packet.DEFAULT_TTL - packetTtl).coerceAtLeast(0)
                    Store.updateMessage(context, senderId, f[0]) {
                        it.copy(
                            status = maxOf(it.status, MsgStatus.DELIVERED),
                            relayHops = hops
                        )
                    }
                }
                notifyListeners()
            }
            Wire.TYPE_READ -> {
                if (f.isEmpty() || groupId != null) return
                Store.markStatusUpTo(context, senderId, f[0], MsgStatus.READ)
                notifyListeners()
            }
            Wire.TYPE_EDIT -> {
                if (f.size < 2) return
                Store.updateMessage(context, chatKey, f[0]) {
                    if (it.deleted) it else it.copy(text = f[1], edited = true)
                }
                notifyListeners()
            }
            Wire.TYPE_DELETE -> {
                if (f.isEmpty()) return
                Store.updateMessage(context, chatKey, f[0]) {
                    it.copy(text = "", deleted = true, reactionMine = "", reactionTheirs = "")
                }
                notifyListeners()
            }
            Wire.TYPE_REACTION -> {
                if (f.size < 2) return
                Store.updateMessage(context, chatKey, f[0]) {
                    it.copy(reactionTheirs = f[1])
                }
                notifyListeners()
            }
            Wire.TYPE_TYPING -> {
                val key = if (groupId != null) {
                    val name = groupSenderName.ifBlank {
                        Store.contact(context, senderId)?.displayName()
                            ?: Identity.format(senderId)
                    }
                    "G:$groupId|$name"
                } else senderId
                typingUntil[key] = System.currentTimeMillis() + 6_000L
                notifyListeners()
            }
            Wire.TYPE_PROFILE -> {
                if (f.size < 2) return
                val newKey = Store.applyProfile(
                    context, senderId, f[0], f[1], f.getOrNull(2) ?: ""
                )
                if (newKey) {
                    // They can now decrypt us; make sure they hold our key
                    // and flush any group invites waiting on theirs.
                    sendProfile(senderId)
                    flushPendingInvites(senderId)
                }
                notifyListeners()
            }
            else -> { /* unknown type from a newer version: ignore */ }
        }
    }

    private fun handleGroupUpdate(context: Context, senderId: String, f: List<String>) {
        val group = Store.group(context, f[0]) ?: return
        val action = f[1]
        val members = f[3].split(",").filter { it.isNotBlank() }
        when (action) {
            "leave" -> {
                // A member left; creator (or any member) syncs the list.
                Store.updateGroup(context, group.id) {
                    it.copy(members = members.ifEmpty { it.members - senderId })
                }
            }
            "rename", "add", "remove" -> {
                if (senderId != group.creatorId && group.creatorId.isNotBlank()) return
                val removedMe = myId !in members
                Store.updateGroup(context, group.id) {
                    it.copy(
                        name = f[2].ifBlank { it.name },
                        members = members.ifEmpty { it.members },
                        keyB64 = f[4].ifBlank { it.keyB64 },
                        left = removedMe
                    )
                }
                members.forEach { if (it != myId) Store.ensureContact(context, it) }
            }
        }
        notifyListeners()
    }

    private fun receiveTextMessage(
        context: Context,
        senderId: String,
        groupId: String?,
        groupSenderName: String,
        uid: String,
        text: String,
        replyToUid: String,
        replyToText: String
    ) {
        val isNewContact = Store.contact(context, senderId) == null
        // Ack immediately, before any storage work, so the sender sees
        // Delivered (and stops retrying) as fast as the radio allows.
        // Always ack, even duplicates from retries.
        sendPayload(senderId, Wire.ack(uid, groupId ?: ""), null)
        Store.ensureContact(context, senderId)
        val chatKey = if (groupId != null) "G:$groupId" else senderId
        val added = Store.addMessage(
            context,
            chatKey,
            ChatMessage(
                uid = uid,
                text = text,
                timestamp = System.currentTimeMillis(),
                outgoing = false,
                replyToUid = replyToUid,
                replyToText = replyToText,
                senderId = if (groupId != null) senderId else "",
                senderName = if (groupId != null) {
                    groupSenderName.ifBlank {
                        Store.contact(context, senderId)?.displayName()
                            ?: Identity.format(senderId)
                    }
                } else ""
            )
        )
        if (isNewContact) sendProfile(senderId)
        if (!added) return
        if (openChatId == chatKey) {
            if (groupId == null) sendReadReceipt(senderId, uid)
        } else {
            Store.incrementUnread(context, chatKey)
            notifyIncoming(context, senderId, text, groupId, groupSenderName)
        }
        notifyListeners()
    }

    // ------------------------------------------------------------------- misc

    private fun notifyIncoming(
        context: Context, senderId: String, text: String,
        groupId: String? = null, groupSenderName: String = ""
    ) {
        if (!Settings.notifications(context)) return
        val group = groupId?.let { Store.group(context, it) }
        if (group != null) {
            if (group.muted) return
        } else if (Store.contact(context, senderId)?.muted == true) return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val manager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel("messages", Settings.wrap(context).getString(R.string.notif_channel_messages), NotificationManager.IMPORTANCE_HIGH)
        )
        val senderName = Store.contact(context, senderId)?.displayName()
            ?: Identity.format(senderId)
        val chatKey = if (groupId != null) "G:$groupId" else senderId
        val unread = Store.unreadCount(context, chatKey)
        val intent = Intent(context, ChatActivity::class.java).apply {
            if (groupId != null) {
                putExtra(ChatActivity.EXTRA_GROUP_ID, groupId)
            } else {
                putExtra(ChatActivity.EXTRA_CONTACT_ID, senderId)
            }
            putExtra(ChatActivity.EXTRA_CONTACT_NAME, group?.name ?: senderName)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            context,
            chatKey.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, "messages")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(group?.name ?: senderName)
            .setContentText(
                if (group != null) {
                    "${groupSenderName.ifBlank { senderName }}: $text"
                } else text
            )
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setGroup("mesh_messages")
            .setNumber(unread)
            .build()
        manager.notify(chatKey.hashCode(), notification)
        val summary = NotificationCompat.Builder(context, "messages")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.app_name))
            .setGroup("mesh_messages")
            .setGroupSummary(true)
            .setAutoCancel(true)
            .build()
        manager.notify(2, summary)
    }

    private fun setStatus(resId: Int, arg: Int? = null) {
        if (statusRes != resId || statusArg != arg) {
            statusRes = resId
            statusArg = arg
            notifyListeners()
        }
    }

    private fun notifyListeners() {
        handler.post { listeners.forEach { it.invoke() } }
    }
}
