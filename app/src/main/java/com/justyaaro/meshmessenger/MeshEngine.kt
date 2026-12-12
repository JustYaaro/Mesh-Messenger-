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
    private const val ROTATE_MS = 700L          // airtime per fragment
    private const val BROADCAST_MS = 30_000L    // how long a packet stays in rotation
    // Short enough that store-and-forward retries (every ~2 min, same packet
    // id) are reprocessed and re-acked, long enough to stop relay loops.
    private const val SEEN_TTL_MS = 90_000L
    private const val REASSEMBLY_TTL_MS = 5 * 60_000L
    private const val LEGACY_PAYLOAD = 8        // 24-byte adv data - 16-byte header
    private const val MAX_EXTENDED_PAYLOAD = 120

    /** UI refresh hooks (activities register while visible). */
    val listeners = CopyOnWriteArrayList<() -> Unit>()

    var statusText: String = "Mesh not started"
        private set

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

    private data class Queued(val bytes: ByteArray, val expiresAt: Long)
    private val queue = mutableListOf<Queued>()
    private var queuePointer = 0
    private var rotating = false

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

    private val lastRetryAt = HashMap<String, Long>()
    private var retryScheduled = false

    // ------------------------------------------------------------------ setup

    fun start(context: Context) {
        appContext = context.applicationContext
        myId = Identity.myId(context)
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        adapter = manager?.adapter
        val bt = adapter
        when {
            bt == null -> setStatus("This phone has no Bluetooth — Mesh Messenger cannot work.")
            !hasBlePermissions(context) ->
                setStatus("Bluetooth permission needed — tap the button below to allow it.")
            !bt.isEnabled ->
                setStatus("Bluetooth is off — turn it on so messages can travel.")
            else -> {
                scanner = bt.bluetoothLeScanner
                advertiser = bt.bluetoothLeAdvertiser
                extendedSupported = bt.isLeExtendedAdvertisingSupported
                extendedMaxData = if (extendedSupported) bt.leMaximumAdvertisingDataLength else 0
                startScanning()
                scheduleRetries()
                if (scanning) {
                    setStatus("Mesh active — listening for nearby Mesh Messenger phones.")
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
        val packets = Packet.fragment(myId, recipientId, payload, maxPayload(), fixedPacketId)
            ?: return false
        val expiresAt = System.currentTimeMillis() + BROADCAST_MS
        synchronized(lock) {
            // Mark our own chunks as seen so relays of them coming back
            // around the mesh are ignored instead of re-relayed by us.
            for (packet in packets) {
                seen[seenKey(packet)] = System.currentTimeMillis()
                queue.add(Queued(packet.encode(), expiresAt))
            }
        }
        ensureRotating()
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
            Wire.profile(Identity.myName(context), Identity.myAbout(context)),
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
                handler.postDelayed(this, 120_000L)
            }
        }
        handler.postDelayed(runnable, 20_000L)
    }

    private fun retryPending() {
        val context = appContext ?: return
        val now = System.currentTimeMillis()
        for ((contactId, message) in Store.pendingOutgoing(context)) {
            val last = lastRetryAt[message.uid] ?: 0L
            if (now - last < 110_000L) continue
            lastRetryAt[message.uid] = now
            val packetId = message.uid.substringAfterLast(':').toIntOrNull()
            if (sendPayload(contactId, message.payload, packetId)) {
                if (message.status == MsgStatus.WAITING) {
                    Store.updateMessage(context, contactId, message.uid) {
                        it.copy(status = MsgStatus.SENT)
                    }
                }
            }
        }
    }

    private fun enqueueRelay(packet: Packet) {
        val expiresAt = System.currentTimeMillis() + BROADCAST_MS
        synchronized(lock) {
            queue.add(Queued(packet.encode(), expiresAt))
        }
        ensureRotating()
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
     * time, so queued fragments take turns on air, round-robin, until each
     * has had ~30 seconds of airtime for nearby phones to hear it.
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
                    if (queuePointer >= queue.size) queuePointer = 0
                    next = queue[queuePointer].bytes
                    queuePointer++
                }
            }
            if (next == null) {
                stopAdvertising()
                return
            }
            advertise(next)
            handler.postDelayed(this, ROTATE_MS)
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
                setStatus("Could not start broadcasting (error $status).")
            }
        }

        override fun onAdvertisingSetStopped(set: AdvertisingSet?) {
            if (advertisingSet === set) advertisingSet = null
        }
    }

    private val legacyAdvertiseCallback = object : AdvertiseCallback() {
        override fun onStartFailure(errorCode: Int) {
            setStatus("Could not start broadcasting (error $errorCode).")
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
                        .setInterval(AdvertisingSetParameters.INTERVAL_MEDIUM)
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
            setStatus("Bluetooth permission needed — tap the button below to allow it.")
        } catch (e: IllegalStateException) {
            setStatus("Bluetooth is off — turn it on so messages can travel.")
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
            setStatus("Bluetooth LE scanning is not available on this phone.")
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
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setLegacy(false) // receive both legacy and extended advertisements
            .setReportDelay(0)
            .build()
        try {
            bleScanner.startScan(listOf(filter), settings, scanCallback)
            scanning = true
        } catch (e: SecurityException) {
            setStatus("Bluetooth permission needed — tap the button below to allow it.")
        } catch (e: IllegalStateException) {
            setStatus("Bluetooth is off — turn it on so messages can travel.")
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            val bytes = result?.scanRecord?.getManufacturerSpecificData(COMPANY_ID) ?: return
            val packet = Packet.decode(bytes) ?: return
            handlePacket(packet)
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            setStatus("Bluetooth scanning failed (error $errorCode).")
        }
    }

    private fun handlePacket(packet: Packet) {
        if (packet.senderId == myId) return // our own packet coming back around
        appContext?.let { Store.markHeard(it, packet.senderId) }
        synchronized(lock) {
            val key = seenKey(packet)
            if (seen.containsKey(key)) return // already handled; dedupe stops loops
            seen[key] = System.currentTimeMillis()
            pruneSeen()
        }
        if (packet.recipientId == myId) {
            reassemble(packet)
        } else if (packet.ttl > 0) {
            // Not for us: pass it on with one hop used up. This relaying is
            // the mesh — each phone extends the message's reach.
            enqueueRelay(packet.relayed())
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
        handlePayload(context, packet.senderId, packet.messageId, payload)
    }

    private fun handlePayload(
        context: Context,
        senderId: String,
        packetMessageId: Int,
        payload: String
    ) {
        val contact = Store.contact(context, senderId)
        if (contact?.blocked == true) return // blocked: silently drop, no ack
        val parsed = Wire.parse(payload)
        if (parsed == null) {
            // Legacy plain-text message from an older version.
            receiveTextMessage(
                context, senderId,
                uid = "$senderId:$packetMessageId",
                text = payload, replyToUid = "", replyToText = ""
            )
            return
        }
        val f = parsed.fields
        when (parsed.type) {
            Wire.TYPE_MESSAGE -> {
                if (f.size < 4) return
                receiveTextMessage(context, senderId, f[0], f[3], f[1], f[2])
            }
            Wire.TYPE_ACK -> {
                if (f.isEmpty()) return
                Store.updateMessage(context, senderId, f[0]) {
                    if (it.status < MsgStatus.DELIVERED) it.copy(status = MsgStatus.DELIVERED)
                    else it
                }
                notifyListeners()
            }
            Wire.TYPE_READ -> {
                if (f.isEmpty()) return
                Store.markStatusUpTo(context, senderId, f[0], MsgStatus.READ)
                notifyListeners()
            }
            Wire.TYPE_EDIT -> {
                if (f.size < 2) return
                Store.updateMessage(context, senderId, f[0]) {
                    if (it.deleted) it else it.copy(text = f[1], edited = true)
                }
                notifyListeners()
            }
            Wire.TYPE_DELETE -> {
                if (f.isEmpty()) return
                Store.updateMessage(context, senderId, f[0]) {
                    it.copy(text = "", deleted = true, reactionMine = "", reactionTheirs = "")
                }
                notifyListeners()
            }
            Wire.TYPE_REACTION -> {
                if (f.size < 2) return
                Store.updateMessage(context, senderId, f[0]) {
                    it.copy(reactionTheirs = f[1])
                }
                notifyListeners()
            }
            Wire.TYPE_TYPING -> {
                typingUntil[senderId] = System.currentTimeMillis() + 6_000L
                notifyListeners()
            }
            Wire.TYPE_PROFILE -> {
                if (f.size < 2) return
                Store.applyProfile(context, senderId, f[0], f[1])
                notifyListeners()
            }
            else -> { /* unknown type from a newer version: ignore */ }
        }
    }

    private fun receiveTextMessage(
        context: Context,
        senderId: String,
        uid: String,
        text: String,
        replyToUid: String,
        replyToText: String
    ) {
        val isNewContact = Store.contact(context, senderId) == null
        Store.ensureContact(context, senderId)
        val added = Store.addMessage(
            context,
            senderId,
            ChatMessage(
                uid = uid,
                text = text,
                timestamp = System.currentTimeMillis(),
                outgoing = false,
                replyToUid = replyToUid,
                replyToText = replyToText
            )
        )
        // Always ack (even duplicates from retries) so the sender can stop.
        sendAck(senderId, uid)
        if (isNewContact) sendProfile(senderId)
        if (!added) return
        if (openChatId == senderId) {
            sendReadReceipt(senderId, uid)
        } else {
            Store.incrementUnread(context, senderId)
            notifyIncoming(context, senderId, text)
        }
        notifyListeners()
    }

    // ------------------------------------------------------------------- misc

    private fun notifyIncoming(context: Context, senderId: String, text: String) {
        if (!Settings.notifications(context)) return
        if (Store.contact(context, senderId)?.muted == true) return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val manager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel("messages", "Messages", NotificationManager.IMPORTANCE_HIGH)
        )
        val senderName = Store.contact(context, senderId)?.displayName()
            ?: Identity.format(senderId)
        val unread = Store.unreadCount(context, senderId)
        val intent = Intent(context, ChatActivity::class.java).apply {
            putExtra(ChatActivity.EXTRA_CONTACT_ID, senderId)
            putExtra(ChatActivity.EXTRA_CONTACT_NAME, senderName)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            context,
            senderId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, "messages")
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(senderName)
            .setContentText(text)
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setGroup("mesh_messages")
            .setNumber(unread)
            .build()
        manager.notify(senderId.hashCode(), notification)
        val summary = NotificationCompat.Builder(context, "messages")
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("Mesh Messenger")
            .setGroup("mesh_messages")
            .setGroupSummary(true)
            .setAutoCancel(true)
            .build()
        manager.notify(2, summary)
    }

    private fun setStatus(text: String) {
        if (statusText != text) {
            statusText = text
            notifyListeners()
        }
    }

    private fun notifyListeners() {
        handler.post { listeners.forEach { it.invoke() } }
    }
}
