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
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.PowerManager
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The mesh transport: connectionless Bluetooth LE broadcast.
 *
 * There is no pairing, no GATT connection and no internet. A phone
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
    // Profile packets bootstrap the peer's ability to decrypt us at
    // all; a lost profile means one-way chat (their messages arrive,
    // ours are dropped as undecryptable). They get a full own-message
    // window, not a short one.
    private const val BROADCAST_PROFILE_MS = 30_000L
    private const val BROADCAST_TYPING_MS = 4_000L

    // Airtime priority: lower airs first. Acks first (they stop the other
    // phone retrying), then our own messages, then relays, then profile
    // and typing which must never block a message.
    private const val PRIO_ACK = 0
    private const val PRIO_OWN = 1
    private const val PRIO_RELAY = 2
    // Same tier as relays: key exchange must not starve behind relay
    // traffic, or the peer never learns our key (one-way chat).
    private const val PRIO_PROFILE = 2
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

    /**
     * Phase 4 design hooks: (senderId, relayed) for every newly heard
     * packet (relayed=false) and every packet this phone relays onward
     * (relayed=true). Drives the aurora intensity and the Nearby radar
     * pulse/hop animation. Purely observational — registering or not
     * registering never changes mesh behavior. Delivered on the main
     * thread.
     */
    val activityListeners =
        CopyOnWriteArrayList<(String, Boolean) -> Unit>()

    /** Timestamps of packets heard in the last minute (aurora/radar). */
    private val heardPacketTimes = ArrayDeque<Long>()

    /** Packets heard in the last 60 seconds. */
    fun packetsLastMinute(): Int {
        val cutoff = System.currentTimeMillis() - 60_000L
        synchronized(lock) {
            while (heardPacketTimes.isNotEmpty() &&
                heardPacketTimes.first() < cutoff
            ) {
                heardPacketTimes.removeFirst()
            }
            return heardPacketTimes.size
        }
    }

    /**
     * Snapshot of phones heard in the last 10 minutes:
     * (meshId, rssi dBm, lastSeenMs). Feeds the Nearby radar; the
     * persistent heard list in Store covers older sightings.
     */
    fun neighbourSnapshot(): List<Triple<String, Int, Long>> {
        val cutoff = System.currentTimeMillis() - 10 * 60_000L
        synchronized(lock) {
            return neighbours.entries
                .filter { it.value.lastSeenAt >= cutoff }
                .map { Triple(it.key, it.value.rssi, it.value.lastSeenAt) }
        }
    }

    private fun notifyActivity(senderId: String, relayed: Boolean) {
        if (activityListeners.isEmpty()) return
        handler.post {
            activityListeners.forEach { it.invoke(senderId, relayed) }
        }
    }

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

    // ---- Phase 5 battery / radio tuning state ----
    /** Current duty-cycle plan (see PowerPolicy). */
    @Volatile private var currentPlan: RadioPlan =
        PowerPolicy.planFor(DutyMode.FAST)
    private var engineStarted = false
    private var dutyLoopRunning = false
    /** True while a scan burst is in its listening window. */
    private var burstListening = false
    /** Last packet for us / own send; drives idle detection. */
    @Volatile private var lastActivityAt = System.currentTimeMillis()
    private var lastPowerEvalAt = 0L
    /** Learned fragment cap after advertise failures; 0 = auto. */
    private var learnedCap = 0
    /** Conservative per-device fragment cap; 0 = no cap. */
    private var quirkCap = 0
    private var lastAdvFailureAt = 0L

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

    /** True when Wi-Fi Direct discovery is running. */
    fun wifiDirectActive(): Boolean = WifiDirectTransport.active

    /** Mesh phones discoverable over Wi-Fi Direct right now. */
    fun wifiDirectPeerCount(): Int = WifiDirectTransport.peerCount()

    /** Mesh ID on the open Wi-Fi Direct socket, if any. */
    fun wifiDirectConnectedId(): String? =
        WifiDirectTransport.connectedPeerId

    private fun rotateMs(): Long =
        if (maxPayload() <= LEGACY_PAYLOAD) {
            maxOf(ROTATE_LEGACY_MS, currentPlan.rotateMs)
        } else {
            currentPlan.rotateMs
        }

    /** Current duty mode, for Settings / diagnostics. */
    fun dutyMode(): DutyMode = currentPlan.mode

    /** This app's version name, for profile version gossip. */
    fun myAppVersion(context: Context): String = try {
        context.packageManager
            .getPackageInfo(context.packageName, 0).versionName ?: ""
    } catch (e: Exception) {
        ""
    }

    data class RadioInfo(
        val extendedSupported: Boolean,
        val maxAdvDataLength: Int,
        val fragmentPayload: Int,
        val quirkCap: Int,
        val learnedCap: Int,
        val multipleAdvertisement: Boolean,
        val offloadedFiltering: Boolean,
        val offloadedBatching: Boolean,
        val le2mPhy: Boolean,
        val leCodedPhy: Boolean,
        val dutyMode: DutyMode,
        val batteryLevel: Int,
        val charging: Boolean
    )

    /** Radio capabilities + current power state, for Settings. */
    fun radioInfo(): RadioInfo {
        val bt = adapter
        val (level, charging) = batteryState()
        return RadioInfo(
            extendedSupported = extendedSupported,
            maxAdvDataLength = extendedMaxData,
            fragmentPayload = maxPayload(),
            quirkCap = quirkCap,
            learnedCap = learnedCap,
            multipleAdvertisement =
                bt?.isMultipleAdvertisementSupported == true,
            offloadedFiltering = bt?.isOffloadedFilteringSupported == true,
            offloadedBatching = bt?.isOffloadedScanBatchingSupported == true,
            le2mPhy = bt?.isLe2MPhySupported == true,
            leCodedPhy = bt?.isLeCodedPhySupported == true,
            dutyMode = currentPlan.mode,
            batteryLevel = level,
            charging = charging
        )
    }

    /** Clears the learned fragment cap (Settings action). */
    fun resetRadioTuning() {
        learnedCap = 0
        lastAdvFailureAt = 0L
        appContext?.getSharedPreferences("mesh_radio", Context.MODE_PRIVATE)
            ?.edit()?.remove("learned_cap")?.apply()
        stopAdvertising()
        synchronized(lock) { if (queue.isNotEmpty()) ensureRotating() }
        notifyListeners()
    }

    private fun loadRadioTuning(context: Context) {
        quirkCap = BleTuning.quirkCap(
            Build.MANUFACTURER ?: "", Build.MODEL ?: "", Build.VERSION.SDK_INT
        )
        learnedCap = context
            .getSharedPreferences("mesh_radio", Context.MODE_PRIVATE)
            .getInt("learned_cap", 0)
    }

    /**
     * Advertising failed in a way smaller fragments can fix: step the
     * fragment cap down a tier and remember it for this phone.
     * Throttled so a Bluetooth-off error storm cannot ratchet the cap
     * to legacy in one go; only DATA_TOO_LARGE / INTERNAL_ERROR count.
     */
    private fun onAdvertiseFailure(errorCode: Int) {
        if (errorCode != AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE &&
            errorCode != AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR
        ) return
        val now = System.currentTimeMillis()
        if (now - lastAdvFailureAt < 30_000L) return
        lastAdvFailureAt = now
        val current = maxPayload()
        val next = BleTuning.nextCapTier(current)
        if (next >= current) return
        learnedCap = next
        appContext?.getSharedPreferences("mesh_radio", Context.MODE_PRIVATE)
            ?.edit()?.putInt("learned_cap", next)?.apply()
        stopAdvertising()
        synchronized(lock) { if (queue.isNotEmpty()) ensureRotating() }
    }

    /** (battery percent or -1, charging) — no permission needed. */
    private fun batteryState(): Pair<Int, Boolean> {
        val context = appContext ?: return -1 to false
        return try {
            val intent = context.registerReceiver(
                null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            ) ?: return -1 to false
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val percent = if (level >= 0 && scale > 0) {
                level * 100 / scale
            } else -1
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL || plugged != 0
            percent to charging
        } catch (e: Exception) {
            -1 to false
        }
    }

    private fun powerInputs(): PowerInputs {
        val context = appContext
        val (level, charging) = batteryState()
        val screenOn = try {
            val power = context?.getSystemService(Context.POWER_SERVICE)
                as? PowerManager
            power?.isInteractive ?: true
        } catch (e: Exception) {
            true
        }
        val hasPending = synchronized(lock) {
            queue.any { it.priority <= PRIO_OWN }
        }
        return PowerInputs(
            fastMode = context?.let { Settings.fastMode(it) } ?: true,
            batterySaver = context?.let { Settings.batterySaver(it) } ?: false,
            adaptive = context?.let { Settings.adaptiveBattery(it) } ?: true,
            screenOn = screenOn,
            charging = charging,
            batteryLevel = level,
            idleMinutes = (System.currentTimeMillis() - lastActivityAt) / 60_000L,
            neighbours = neighbourCount(),
            hasPending = hasPending,
            hourOfDay = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        )
    }

    /**
     * Recomputes the duty plan and applies it when it changed (or
     * [force]): restart scanning in the new mode/burst pattern, stop
     * advertising so the next fragment uses the new interval, and
     * start/stop Wi-Fi Aware to match.
     */
    fun evaluatePower(force: Boolean = false) {
        if (!engineStarted) return
        val now = System.currentTimeMillis()
        if (!force && now - lastPowerEvalAt < 5_000L) return
        lastPowerEvalAt = now
        val plan = PowerPolicy.planFor(PowerPolicy.decide(powerInputs()))
        if (!force && plan.mode == currentPlan.mode) return
        currentPlan = plan
        handler.removeCallbacks(burstRunnable)
        burstListening = false
        try {
            scanner?.stopScan(scanCallback)
        } catch (e: Exception) {
            // Bluetooth may be off; startScanning reports status.
        }
        scanning = false
        stopAdvertising()
        if (adapter?.isEnabled == true &&
            appContext?.let { hasBlePermissions(it) } == true
        ) {
            startScanCycle()
        }
        applyWifiAwareSetting()
        applyWifiDirectSetting()
        synchronized(lock) { if (queue.isNotEmpty()) ensureRotating() }
        notifyListeners()
    }

    /**
     * Scan burst cycle: continuous plans just scan; burst plans listen
     * for scanOnMs, sleep scanOffMs, repeat. A send or a packet for us
     * wakes the radio early via [noteActivity].
     */
    private val burstRunnable = object : Runnable {
        override fun run() {
            if (!engineStarted) return
            val plan = currentPlan
            if (plan.scanOffMs <= 0L) {
                burstListening = true
                startScanning()
                return
            }
            if (burstListening) {
                burstListening = false
                try {
                    scanner?.stopScan(scanCallback)
                } catch (e: Exception) {
                    // Bluetooth may be off.
                }
                scanning = false
                handler.postDelayed(this, plan.scanOffMs)
            } else {
                burstListening = true
                startScanning()
                handler.postDelayed(this, plan.scanOnMs)
            }
        }
    }

    private fun startScanCycle() {
        handler.removeCallbacks(burstRunnable)
        burstListening = false
        handler.post(burstRunnable)
    }

    private val dutyRunnable = object : Runnable {
        override fun run() {
            if (!engineStarted) return
            evaluatePower()
            // Continuous plans: if scanning died (Bluetooth toggled,
            // scan failure) and the plan did not change, restart it.
            // Burst plans self-recover through the burst cycle.
            if (currentPlan.scanOffMs <= 0L && !scanning &&
                adapter?.isEnabled == true &&
                appContext?.let { hasBlePermissions(it) } == true
            ) {
                startScanning()
            }
            handler.postDelayed(this, 10_000L)
        }
    }

    /**
     * Real activity (packet addressed to us, own send, SOS): resets
     * the idle clock and wakes a sleeping burst radio so a live
     * conversation is never stuck behind a saver sleep window.
     * Relay traffic for other people does not count.
     */
    private fun noteActivity() {
        lastActivityAt = System.currentTimeMillis()
        if (currentPlan.scanOffMs > 0L && !burstListening) {
            evaluatePower(force = true)
        } else {
            evaluatePower()
        }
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

    /** senderId -> last profile-request we answered (anti-spam). */
    private val lastProfileRequestAt = HashMap<String, Long>()

    private val lastRetryAt = HashMap<String, Long>()

    /** contactId -> last profile re-aired alongside message retries. */
    private val lastProfileAirAt = HashMap<String, Long>()

    /** senderId -> last key-heal (profile request + own profile). */
    private val lastKeyHealAt = HashMap<String, Long>()

    /** Bumped on panic wipe so paced media chunks stop firing. */
    @Volatile private var mediaGeneration = 0
    private var retryScheduled = false

    // ------------------------------------------------------------------ setup

    fun start(context: Context) {
        appContext = Settings.wrap(context.applicationContext)
        myId = Identity.myId(context)
        // Phase 2 housekeeping: migrate local storage to vault
        // encryption, delete expired disappearing messages, and
        // rotate the forward-secrecy ephemeral epoch when due
        // (broadcasting a fresh profile so contacts learn the new
        // epoch; the old private key stays for a grace period).
        try {
            Store.migrateEncryption(context)
            // Crash-safe recovery: restore any corrupt store value
            // from its previous committed copy before use.
            Store.verifyAndRecover(context)
            Crypto.migrateEncryption(context)
            Store.purgeExpired(context)
            if (Crypto.rotateEphemeralIfNeeded(context)) {
                broadcastProfileToContacts()
            }
        } catch (e: Exception) {
            // Housekeeping must never stop the mesh from starting.
        }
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
                loadRadioTuning(context)
                val firstStart = !engineStarted
                engineStarted = true
                scheduleRetries()
                flushCarry()
                if (firstStart) recoverOutbox()
                // Applies the duty plan: scanning mode/bursts and
                // Wi-Fi Aware on/off for the current power state.
                // Forced on every start so turning Bluetooth back on
                // and reopening the app always restarts the radio.
                evaluatePower(force = true)
                if (!dutyLoopRunning) {
                    dutyLoopRunning = true
                    handler.postDelayed(dutyRunnable, 10_000L)
                }
                setStatus(R.string.status_active)
            }
        }
    }

    fun stop() {
        engineStarted = false
        dutyLoopRunning = false
        burstListening = false
        handler.removeCallbacks(dutyRunnable)
        handler.removeCallbacks(burstRunnable)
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
        WifiDirectTransport.stop()
    }

    /** Clears all in-memory mesh state for panic wipe. */
    fun resetForWipe() {
        mediaGeneration++
        stop()
        synchronized(lock) {
            seen.clear()
            partials.clear()
            neighbours.clear()
        }
        typingUntil.clear()
        heardCache.clear()
        synchronized(lock) { heardPacketTimes.clear() }
        lastRetryAt.clear()
        lastProfileRequestAt.clear()
        lastProfileAirAt.clear()
        lastKeyHealAt.clear()
        openChatId = null
        myId = ""
    }

    /** Starts/stops the Wi-Fi Aware radio to match the setting. */
    fun applyWifiAwareSetting() {
        val context = appContext ?: return
        // Deep saver also rests the Wi-Fi radio (Phase 5).
        if (Settings.wifiAware(context) && currentPlan.wifiAwareAllowed) {
            startWifiAware()
        } else {
            WifiAwareTransport.stop()
        }
    }

    /** Starts/stops the Wi-Fi Direct fast lane to match the setting. */
    fun applyWifiDirectSetting() {
        val context = appContext ?: return
        // Deep saver also rests the Wi-Fi radios (Phase 5).
        if (Settings.wifiDirect(context) && currentPlan.wifiAwareAllowed) {
            startWifiDirect()
        } else {
            WifiDirectTransport.stop()
        }
    }

    private fun startWifiDirect() {
        val context = appContext ?: return
        if (!Settings.wifiDirect(context)) return
        if (!currentPlan.wifiAwareAllowed) return
        WifiDirectTransport.start(
            context, myId,
            onPacket = { bytes ->
                Packet.decode(bytes)?.let { handlePacket(it, rssi = -50) }
            },
            onPeer = { peerId -> onNeighbourAppeared(peerId, -50) }
        )
    }

    private fun startWifiAware() {
        val context = appContext ?: return
        if (!Settings.wifiAware(context)) return
        if (!currentPlan.wifiAwareAllowed) return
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

    /**
     * Largest payload fragment this phone can broadcast: the hardware
     * capacity, shrunk by the per-device quirk cap and by any learned
     * fallback cap from real advertise failures (Phase 5).
     */
    fun maxPayload(): Int {
        if (!extendedSupported) return LEGACY_PAYLOAD
        if (learnedCap in 1..LEGACY_PAYLOAD) return LEGACY_PAYLOAD
        // Leave room for advertisement structure overhead around our data.
        val capacity = extendedMaxData - 40 - Packet.HEADER_SIZE
        if (capacity < 16) return LEGACY_PAYLOAD
        var cap = minOf(MAX_EXTENDED_PAYLOAD, capacity)
        if (quirkCap > 0) cap = minOf(cap, quirkCap)
        if (learnedCap > 0) cap = minOf(cap, learnedCap)
        return if (cap < 16) LEGACY_PAYLOAD else cap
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
            parsed.type != Wire.TYPE_PROFILE_REQUEST &&
            parsed.type != Wire.TYPE_ENCRYPTED &&
            parsed.type != Wire.TYPE_GROUP &&
            parsed.type != Wire.TYPE_BROADCAST &&
            recipientId != Wire.SOS_RECIPIENT &&
            recipientId != Wire.CHANNEL_RECIPIENT
        ) {
            // Message-bearing payloads use the forward-secrecy ratchet
            // when the peer supports it. Typing/ack/read stay on the
            // legacy static key: trivial content, and ratcheting them
            // would burn chain counters at radio speed.
            val ratchet = parsed.type != Wire.TYPE_TYPING &&
                parsed.type != Wire.TYPE_ACK &&
                parsed.type != Wire.TYPE_READ
            Crypto.encryptFor(context, recipientId, payload, ratchet)?.let { envelope ->
                wirePayload = envelope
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
        // Crash-safe queue (Phase 5): message-bearing payloads are
        // committed to the outbox BEFORE going on air, so a crash
        // between broadcast and the caller's chat-record write cannot
        // lose the message. Typing/ack/read/profile are ephemeral and
        // media chunks retry from their stored media record.
        if (context != null && parsed?.type != Wire.TYPE_TYPING &&
            parsed?.type != Wire.TYPE_ACK &&
            parsed?.type != Wire.TYPE_READ &&
            parsed?.type != Wire.TYPE_PROFILE &&
            parsed?.type != Wire.TYPE_PROFILE_REQUEST &&
            parsed?.type != Wire.TYPE_MEDIA_CHUNK
        ) {
            try {
                OutboxStore.add(context, recipientId, payload)
            } catch (e: Exception) {
                // Outbox trouble must never block sending.
            }
            noteActivity()
        }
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
        // Wi-Fi Direct fast lane: media chunks to a direct contact
        // initiate a phone-to-phone socket (queued until it opens);
        // anything else only rides a socket that is already open to
        // that peer, so text never triggers a connection dialog.
        // BLE above is untouched and remains the fallback.
        WifiDirectTransport.sendPackets(
            recipientId,
            packets.map { it.encode() },
            initiate = parsed?.type == Wire.TYPE_MEDIA_CHUNK &&
                recipientId.length == Identity.ID_LENGTH
        )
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
        val (epoch, ephemeralKey) = Crypto.myEphemeral(context)
        val sent = sendPayload(
            toId,
            Wire.profile(
                Identity.myName(context),
                Identity.myAbout(context),
                Crypto.myPublicKeyB64(context),
                ephemeralKey,
                epoch,
                Crypto.CAPS,
                myAppVersion(context)
            ),
            null
        )
        if (sent) return
        // The full profile (~290 bytes with two X.509 keys) cannot
        // fragment on this phone (tiny BLE payload): without a
        // fallback it would silently never air, the peer would never
        // learn our key, and every encrypted message to them would
        // be dropped while theirs arrive — one-way chat. Send a
        // minimal profile with the compact key encoding instead;
        // about/ephemeral/version are dropped, the long-term key is
        // what unblocks decryption.
        val compactKey = CompactKey.compact(Crypto.myPublicKeyB64(context))
            ?: return
        sendPayload(
            toId,
            Wire.profile(
                Identity.myName(context).take(20),
                "",
                compactKey,
                "",
                "",
                Crypto.CAPS,
                ""
            ),
            null
        )
    }

    /**
     * Profile now and twice more over the next minute. Used after a
     * QR scan add: the scanner already holds the peer's key and will
     * encrypt immediately, so the peer learning OUR key is the one
     * thing standing between a working chat and one-way messages.
     * A single 30s air window can be missed entirely (scan duty
     * cycling, queue contention), so repeat it.
     */
    fun sendProfileRepeated(toId: String) {
        sendProfile(toId)
        handler.postDelayed({ sendProfile(toId) }, 20_000L)
        handler.postDelayed({ sendProfile(toId) }, 60_000L)
    }

    /** Asks a contact to (re)send their profile (key/ephemeral refresh). */
    fun requestProfile(toId: String) {
        sendPayload(toId, Wire.profileRequest(), null)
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
        // Group-v2 (per-sender per-counter derived keys) only when
        // EVERY other member advertised support: an older member
        // cannot decrypt a derived-key payload and would silently
        // lose the message, so mixed groups stay on the legacy form.
        val others = group.members.filter { it != myId }
        val allV2 = others.isNotEmpty() && others.all { memberId ->
            Store.contact(context, memberId)?.caps
                ?.split(",")?.contains("g2") == true
        }
        if (allV2) {
            val counter = Crypto.nextGroupCounter(context, group.id)
            if (counter >= 0L) {
                val cipher = Crypto.encryptGroupV2(
                    group.keyB64, group.id, myId, counter, innerPayload
                )
                if (cipher != null) {
                    return Wire.group(
                        group.id, Identity.myName(context), cipher, counter
                    )
                }
            }
        }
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

    /**
     * Re-sends group invites (current membership + key) to a member
     * who asked for our profile — e.g. because an earlier invite was
     * dropped during an ephemeral-epoch change. Idempotent on the
     * receiving side; removed members are not in the member list and
     * get nothing.
     */
    fun resendInvitesFor(memberId: String) {
        val context = appContext ?: return
        for (group in Store.groups(context)) {
            if (!group.left && memberId in group.members &&
                group.keyB64.isNotBlank()
            ) {
                inviteToGroup(group, memberId)
            }
        }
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

    // ------------------------------------------------------ Phase 3 sends

    /**
     * Sends a photo/voice note as paced media chunks. Exactly one of
     * [group]/[channel] may be set; otherwise [recipientId] is a
     * contact. Returns false when this phone's BLE cannot fragment a
     * chunk at all (legacy advertising) or the media is over the cap
     * — the caller must tell the user, not queue a hopeless send.
     *
     * Pacing matters: one chunk is ~11 fragments and the airtime
     * queue holds 240, so dumping 40 chunks at once would evict
     * itself. Chunks enter the queue about one chunk-airtime apart,
     * faster when the recipient is in Wi-Fi Direct range (the same
     * packets then also cross a phone-to-phone socket in seconds)
     * or Wi-Fi Aware peers are present. Retries re-send all chunks
     * after a long interval; the receiver dedupes by chunk index and
     * acks only the completed file.
     */
    fun sendMediaChunks(
        recipientId: String,
        group: Group?,
        channel: Channel?,
        uid: String,
        kind: String,
        mediaB64: String,
        previewB64: String = "",
        durationMs: Long = 0L,
        caption: String = "",
        disappearSeconds: Long = 0L
    ): Boolean {
        if (maxPayload() <= LEGACY_PAYLOAD) return false
        if (mediaB64.isEmpty()) return false
        val slices = MediaChunks.split(mediaB64)
        if (slices.size > MediaChunks.MAX_CHUNKS) return false
        lastRetryAt[uid] = System.currentTimeMillis()
        val generation = mediaGeneration
        // Direct chat: wake Wi-Fi Direct discovery/connect now so the
        // socket is ready while chunks are being paced.
        if (group == null && channel == null) {
            WifiDirectTransport.prepareFor(recipientId)
        }
        // Pacing is re-decided before every chunk: slow BLE pacing
        // until a fast radio is actually present, then fast pacing
        // the moment the recipient appears over Wi-Fi Direct (or any
        // Wi-Fi Aware peer is around). BLE queueing is unchanged, so
        // fallback delivery is exactly as before.
        fun paceMs(): Long = when {
            // Socket open: chunks cross in seconds; BLE duplicates
            // still queue behind them as fallback.
            group == null && channel == null &&
                WifiDirectTransport.isConnectedTo(recipientId) -> 60L
            group == null && channel == null &&
                WifiDirectTransport.isPeerNearby(recipientId) -> 200L
            WifiAwareTransport.active &&
                WifiAwareTransport.peerCount() > 0 -> 200L
            else -> 1_600L
        }
        fun schedule(index: Int) {
            if (index >= slices.size) return
            handler.postDelayed({
                if (generation != mediaGeneration || myId.isBlank()) {
                    return@postDelayed
                }
                val chunk = Wire.mediaChunk(
                    uid = uid, kind = kind, index = index,
                    total = slices.size, dataB64 = slices[index],
                    previewB64 = if (index == 0) previewB64 else "",
                    durationMs = durationMs,
                    caption = if (index == 0) caption else "",
                    disappearSeconds = disappearSeconds
                )
                when {
                    group != null -> sendToGroup(group, chunk, null)
                    channel != null -> sendChannelAnnouncement(
                        channel, chunk, alsoToContacts = false
                    )
                    else -> sendPayload(recipientId, chunk, null)
                }
                schedule(index + 1)
            }, if (index == 0) 0L else paceMs())
        }
        schedule(0)
        return true
    }

    /**
     * Posts one signed announcement to a channel the user owns.
     * [alsoToContacts] additionally addresses a copy to every contact
     * (small payloads only) so store-carry-forward can hand it to a
     * known phone directly; receivers dedupe by message uid.
     */
    fun sendChannelAnnouncement(
        channel: Channel, innerPayload: String, alsoToContacts: Boolean
    ): Boolean {
        val context = appContext ?: return false
        val innerB64 = Base64.encodeToString(
            innerPayload.toByteArray(Charsets.UTF_8), Base64.NO_WRAP
        )
        val signPub = Crypto.mySigningPublicB64(context)
        val signature = Crypto.signChannelData(
            context, ChannelSigning.signedData(channel.id, innerB64)
        ) ?: return false
        if (channel.ownerPub.isBlank()) {
            Store.updateChannel(context, channel.id) {
                it.copy(ownerPub = signPub)
            }
        }
        val wrapper = Wire.broadcast(
            channel.id, channel.name, innerB64, signPub, signature
        )
        val sent = sendPayload(Wire.CHANNEL_RECIPIENT, wrapper, null)
        if (alsoToContacts) {
            for (contact in Store.contacts(context)) {
                if (!contact.blocked) sendPayload(contact.id, wrapper, null)
            }
        }
        return sent
    }

    /**
     * SOS/emergency broadcast: pairwise to every contact (encrypted
     * where a key is held) plus a plaintext mesh broadcast any nearby
     * phone hears and relays. Stores an outgoing copy in each
     * contact chat. Returns how many contacts it was addressed to.
     */
    fun sendSos(
        text: String, latitude: String, longitude: String, label: String
    ): Int {
        val context = appContext ?: return 0
        val (uid, _) = Wire.newUid(myId)
        val payload = Wire.sos(uid, text, latitude, longitude, label)
        sendPayload(Wire.SOS_RECIPIENT, payload, null)
        val extra = JSONObject()
            .put("lat", latitude).put("lng", longitude)
            .put("label", label).toString()
        var addressed = 0
        for (contact in Store.contacts(context)) {
            if (contact.blocked) continue
            sendPayload(contact.id, payload, null)
            Store.addMessage(
                context, contact.id,
                ChatMessage(
                    uid = uid, text = text,
                    timestamp = System.currentTimeMillis(),
                    outgoing = true, status = MsgStatus.SENT,
                    payload = payload, kind = MsgKind.SOS, extra = extra
                )
            )
            addressed++
        }
        notifyListeners()
        return addressed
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
                // Expired disappearing messages are deleted before
                // retries, so an expired outgoing message is never
                // re-broadcast after its timer ran out.
                appContext?.let {
                    Store.purgeExpired(it)
                    OutboxStore.prune(it)
                }
                sendDueScheduled()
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

    /**
     * Scheduled messages (Phase 3) dispatch from the same 15-second
     * loop that retries undelivered messages, so they send while the
     * foreground service runs even if the chat is closed. If the
     * phone was off at the scheduled time, the message sends on the
     * next engine start instead — late, never silently dropped.
     */
    private fun sendDueScheduled() {
        val context = appContext ?: return
        val now = System.currentTimeMillis()
        for ((chatKey, message) in Store.dueScheduled(context, now)) {
            if (chatKey.startsWith("G:")) {
                val group = Store.group(
                    context, chatKey.removePrefix("G:")
                ) ?: continue
                if (group.left) {
                    Store.updateMessage(context, chatKey, message.uid) {
                        it.copy(scheduledAt = 0L, status = MsgStatus.WAITING)
                    }
                    continue
                }
                val envelope = sendToGroup(group, message.payload, null)
                if (envelope != null) {
                    Store.updateMessage(context, chatKey, message.uid) {
                        it.copy(
                            scheduledAt = 0L, timestamp = now,
                            status = MsgStatus.SENT, payload = envelope
                        )
                    }
                }
                // No group key yet: stay scheduled, retry next loop.
            } else if (!chatKey.startsWith("C:")) {
                val onAir = sendPayload(chatKey, message.payload, null)
                Store.updateMessage(context, chatKey, message.uid) {
                    it.copy(
                        scheduledAt = 0L, timestamp = now,
                        status = if (onAir) MsgStatus.SENT
                        else MsgStatus.WAITING
                    )
                }
            }
        }
        notifyListeners()
    }

    private fun retryPending() {
        val context = appContext ?: return
        val now = System.currentTimeMillis()
        for ((contactId, message) in Store.pendingOutgoing(context)) {
            val last = lastRetryAt[message.uid] ?: 0L
            // Media re-sends every chunk, so it retries far less often
            // than text; the first paced send needs minutes to land.
            val interval = if (message.kind == MsgKind.PHOTO ||
                message.kind == MsgKind.VOICE
            ) {
                maxOf(retryIntervalMs(now - message.timestamp), 180_000L)
            } else {
                retryIntervalMs(now - message.timestamp)
            }
            if (now - last < interval) continue
            lastRetryAt[message.uid] = now
            // An undelivered direct message may be undelivered because
            // the peer never received our profile/key (QR add is
            // one-way: the scanner encrypts at once, the scanned
            // phone drops what it cannot decrypt). Re-air our profile
            // alongside retries, throttled, so the key lands and a
            // later retry decrypts instead of dropping forever.
            if (Store.group(context, contactId) == null &&
                now - (lastProfileAirAt[contactId] ?: 0L) >= 45_000L
            ) {
                lastProfileAirAt[contactId] = now
                sendProfile(contactId)
            }
            if ((message.kind == MsgKind.PHOTO ||
                    message.kind == MsgKind.VOICE) &&
                message.mediaB64.isNotEmpty()
            ) {
                val group = Store.group(context, contactId)
                val chatKey = if (group != null) "G:$contactId" else contactId
                val durationMs = try {
                    JSONObject(message.extra).optLong("durationMs", 0L)
                } catch (e: Exception) {
                    0L
                }
                sendMediaChunks(
                    recipientId = contactId, group = group, channel = null,
                    uid = message.uid, kind = message.kind,
                    mediaB64 = message.mediaB64, durationMs = durationMs,
                    caption = if (message.kind == MsgKind.PHOTO) {
                        message.text
                    } else "",
                    disappearSeconds = Store.disappearTimer(context, chatKey)
                )
                continue
            }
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
        notifyActivity(packet.senderId, relayed = true)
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

    /**
     * Re-broadcasts outbox entries left by a crash/kill (Phase 5).
     * Receivers dedupe by message uid, so re-airing a message that
     * did land is harmless; it also re-triggers their ack.
     */
    private fun recoverOutbox() {
        val context = appContext ?: return
        try {
            for (entry in OutboxStore.takeForRecovery(context)) {
                if (entry.recipientId == myId) continue
                sendPayload(entry.recipientId, entry.payload, null)
            }
        } catch (e: Exception) {
            // Recovery must never stop the mesh from starting.
        }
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

    /**
     * Re-apply radio speed after Fast mode / battery settings change:
     * recomputes the duty plan and restarts scan/advertise to match.
     */
    fun applySpeedMode() {
        evaluatePower(force = true)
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
                onAdvertiseFailure(status)
                setStatus(R.string.status_broadcast_error, status)
            }
        }

        override fun onAdvertisingSetStopped(set: AdvertisingSet?) {
            if (advertisingSet === set) advertisingSet = null
        }
    }

    private val legacyAdvertiseCallback = object : AdvertiseCallback() {
        override fun onStartFailure(errorCode: Int) {
            onAdvertiseFailure(errorCode)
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
                        // Advertising interval by duty mode: Fast
                        // INTERVAL_MIN (100ms), Balanced MEDIUM,
                        // saver modes HIGH (about 1s) to rest the radio
                        // between fragment repeats.
                        .setInterval(
                            when (currentPlan.mode) {
                                DutyMode.FAST ->
                                    AdvertisingSetParameters.INTERVAL_MIN
                                DutyMode.BALANCED ->
                                    AdvertisingSetParameters.INTERVAL_MEDIUM
                                DutyMode.SAVER, DutyMode.DEEP_SAVER ->
                                    AdvertisingSetParameters.INTERVAL_HIGH
                            }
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
                    .setAdvertiseMode(
                        when (currentPlan.mode) {
                            DutyMode.FAST ->
                                AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY
                            DutyMode.BALANCED ->
                                AdvertiseSettings.ADVERTISE_MODE_BALANCED
                            DutyMode.SAVER, DutyMode.DEEP_SAVER ->
                                AdvertiseSettings.ADVERTISE_MODE_LOW_POWER
                        }
                    )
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
                when (currentPlan.mode) {
                    DutyMode.FAST -> ScanSettings.SCAN_MODE_LOW_LATENCY
                    DutyMode.BALANCED -> ScanSettings.SCAN_MODE_BALANCED
                    DutyMode.SAVER, DutyMode.DEEP_SAVER ->
                        ScanSettings.SCAN_MODE_LOW_POWER
                }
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
            burstListening = false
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
        synchronized(lock) {
            heardPacketTimes.addLast(nowMs)
            val cutoff = nowMs - 60_000L
            while (heardPacketTimes.isNotEmpty() &&
                heardPacketTimes.first() < cutoff
            ) {
                heardPacketTimes.removeFirst()
            }
        }
        notifyActivity(packet.senderId, relayed = false)
        // Mail for us (or our group / SOS) counts as activity for
        // duty cycling; relay traffic for others does not, so a busy
        // crowd cannot keep this radio awake all night.
        if (packet.recipientId == myId ||
            packet.recipientId == Wire.SOS_RECIPIENT ||
            appContext?.let { Store.group(it, packet.recipientId) } != null
        ) {
            noteActivity()
        }
        if (nowMs - (heardCache[packet.senderId] ?: 0L) >= 30_000L) {
            heardCache[packet.senderId] = nowMs
            appContext?.let { Store.markHeard(it, packet.senderId) }
        }
        val context = appContext
        val group = context?.let { Store.group(it, packet.recipientId) }
        val forMyGroup = group != null && !group.left && myId in group.members
        // Phase 3 mesh broadcasts: SOS and channel announcements are
        // for every phone, and every phone relays them onward.
        val isSos = packet.recipientId == Wire.SOS_RECIPIENT
        val isChannel = packet.recipientId == Wire.CHANNEL_RECIPIENT
        if (packet.recipientId == myId || forMyGroup || isSos || isChannel) {
            reassemble(packet)
            if (packet.ttl > 0) {
                when {
                    // SOS always relays at once; thinning an emergency
                    // broadcast in a crowd would defeat its purpose.
                    isSos -> {
                        val relayed = packet.relayed()
                        carry(relayed)
                        enqueueRelay(relayed)
                    }
                    forMyGroup || isChannel ->
                        smartRelay(packet, rssi, groupPacket = true)
                }
            } else if (isSos || isChannel || forMyGroup) {
                carry(packet)
            }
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
        packetTtl: Int = Packet.DEFAULT_TTL,
        channelId: String? = null
    ) {
        val contact = Store.contact(context, senderId)
        if (contact?.blocked == true && channelId == null) {
            return // blocked: silently drop, no ack
        }
        val chatKey = when {
            channelId != null -> "C:$channelId"
            groupId != null -> "G:$groupId"
            else -> senderId
        }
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
                val result = Crypto.decryptEnvelope(context, senderId, f)
                when (result.status) {
                    Crypto.DecryptStatus.SUCCESS -> {
                        val inner = result.inner ?: return
                        handlePayload(context, senderId, packetMessageId, inner, recipientId, packetTtl = packetTtl)
                    }
                    Crypto.DecryptStatus.DUPLICATE -> {
                        // Ratchet key already used and deleted: this is
                        // a replayed/carried copy of a message we
                        // already have. Drop silently; the sender's
                        // retry (fresh counter) will get its ack.
                        return
                    }
                    Crypto.DecryptStatus.NEED_THEIR_PROFILE -> {
                        // They rotated their ephemeral epoch and we have
                        // not seen the new profile yet. Ask for it; the
                        // sender's retry will decrypt once it arrives.
                        requestProfile(senderId)
                        return
                    }
                    Crypto.DecryptStatus.SEND_MY_PROFILE -> {
                        // They encrypted to an epoch we have deleted.
                        // Share our current profile so retries use it.
                        sendProfile(senderId)
                        return
                    }
                    Crypto.DecryptStatus.FAILED -> {
                        // Key mismatch (reinstall?) or we never received
                        // their key at all (QR add: they scanned us,
                        // encrypt to us, and we hold no key for them).
                        // Share our profile AND ask for theirs, so both
                        // sides re-exchange keys; their retry then
                        // decrypts. Throttled: retries arrive every
                        // ~15s and must not spam profile packets.
                        val now = System.currentTimeMillis()
                        if (now - (lastKeyHealAt[senderId] ?: 0L) >= 30_000L) {
                            lastKeyHealAt[senderId] = now
                            sendProfile(senderId)
                            requestProfile(senderId)
                        }
                        return
                    }
                }
            }
            Wire.TYPE_PROFILE_REQUEST -> {
                // Answer at most once per 30s per sender so a forged
                // request flood cannot make us spam profile packets.
                val now = System.currentTimeMillis()
                if (now - (lastProfileRequestAt[senderId] ?: 0L) >= 30_000L) {
                    lastProfileRequestAt[senderId] = now
                    sendProfile(senderId)
                    resendInvitesFor(senderId)
                }
            }
            Wire.TYPE_DISAPPEAR -> {
                if (f.isEmpty()) return
                val seconds = f[0].toLongOrNull() ?: return
                if (seconds < 0L) return
                Store.setDisappearTimer(context, chatKey, seconds)
                notifyListeners()
            }
            Wire.TYPE_GROUP -> {
                if (f.size < 3) return
                val group = Store.group(context, f[0]) ?: return
                if (group.left || myId !in group.members) return
                if (senderId !in group.members) return
                val counter = f.getOrNull(3)?.toLongOrNull()
                val inner = when {
                    group.keyB64.isBlank() -> null
                    counter != null -> Crypto.decryptGroupV2(
                        group.keyB64, group.id, senderId, counter, f[2]
                    )
                    else -> Crypto.decryptWithGroupKey(group.keyB64, f[2])
                }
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
                        left = false,
                        disappearSeconds = existing?.disappearSeconds ?: 0L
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
                    uid = f[0], text = f[3], replyToUid = f[1], replyToText = f[2],
                    disappearSeconds = f.getOrNull(4)?.toLongOrNull()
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
                    it.copy(
                        text = "", deleted = true, reactionMine = "",
                        reactionTheirs = "", mediaB64 = "", extra = ""
                    )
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
                // Keys may arrive compact-encoded (small-payload
                // phones); expand to X.509 before storing so ECDH
                // and safety numbers see the canonical form. A
                // malformed compact key is treated as absent.
                val newKey = Store.applyProfile(
                    context, senderId, f[0], f[1],
                    CompactKey.expand(f.getOrNull(2) ?: "") ?: "",
                    CompactKey.expand(f.getOrNull(3) ?: "") ?: "",
                    f.getOrNull(4) ?: "",
                    f.getOrNull(5) ?: "", f.getOrNull(6) ?: ""
                )
                if (newKey) {
                    // They can now decrypt us; make sure they hold our key
                    // and flush any group invites waiting on theirs.
                    sendProfile(senderId)
                    flushPendingInvites(senderId)
                }
                notifyListeners()
            }
            Wire.TYPE_MEDIA_CHUNK -> {
                if (f.size < 5) return
                receiveMediaChunk(
                    context, senderId, groupId, groupSenderName,
                    channelId, f
                )
            }
            Wire.TYPE_LOCATION -> {
                if (f.size < 4) return
                val lat = f[1].toDoubleOrNull() ?: return
                val lng = f[2].toDoubleOrNull() ?: return
                if (lat !in -90.0..90.0 || lng !in -180.0..180.0) return
                val label = f[3]
                receiveRichMessage(
                    context, senderId, groupId, groupSenderName, channelId,
                    uid = f[0], kind = MsgKind.LOCATION,
                    text = label.ifBlank {
                        context.getString(R.string.location_label)
                    },
                    extra = JSONObject()
                        .put("lat", lat).put("lng", lng)
                        .put("label", label).toString(),
                    disappearSeconds = f.getOrNull(4)?.toLongOrNull()
                )
            }
            Wire.TYPE_CONTACT_CARD -> {
                if (f.size < 4) return
                if (f[2].length != Identity.ID_LENGTH) return
                receiveRichMessage(
                    context, senderId, groupId, groupSenderName, channelId,
                    uid = f[0], kind = MsgKind.CONTACT, text = f[1],
                    extra = JSONObject()
                        .put("name", f[1]).put("id", f[2])
                        .put("pub", f[3]).toString(),
                    disappearSeconds = f.getOrNull(4)?.toLongOrNull()
                )
            }
            Wire.TYPE_POLL -> {
                if (f.size < 5) return
                val options = Polls.cleanOptions(f.drop(3))
                if (!Polls.isValid(f[2], options)) return
                receiveRichMessage(
                    context, senderId, groupId, groupSenderName, channelId,
                    uid = f[0], kind = MsgKind.POLL, text = f[2],
                    extra = JSONObject()
                        .put("question", f[2])
                        .put("options", JSONArray(options))
                        .put("votes", JSONObject()).toString(),
                    disappearSeconds = f.getOrNull(1)?.toLongOrNull()
                )
            }
            Wire.TYPE_POLL_VOTE -> {
                if (f.size < 2) return
                val choice = f[1].toIntOrNull() ?: return
                Store.updateMessage(context, chatKey, f[0]) { message ->
                    if (message.kind != MsgKind.POLL || message.deleted) {
                        message
                    } else {
                        try {
                            val extra = JSONObject(message.extra)
                            val options = extra.optJSONArray("options")
                            val optionCount = options?.length() ?: 0
                            val votesObj = extra.optJSONObject("votes")
                                ?: JSONObject()
                            val votes = mutableMapOf<String, Int>()
                            val voterKeys = votesObj.keys()
                            while (voterKeys.hasNext()) {
                                val voter = voterKeys.next()
                                votes[voter] = votesObj.optInt(voter, -1)
                            }
                            val updated = Polls.applyVote(
                                votes, senderId, choice, optionCount
                            )
                            val newVotes = JSONObject()
                            for ((voter, pick) in updated) {
                                newVotes.put(voter, pick)
                            }
                            extra.put("votes", newVotes)
                            message.copy(extra = extra.toString())
                        } catch (e: Exception) {
                            message
                        }
                    }
                }
                notifyListeners()
            }
            Wire.TYPE_STICKER -> {
                if (f.size < 2 || f[1].isBlank()) return
                receiveRichMessage(
                    context, senderId, groupId, groupSenderName, channelId,
                    uid = f[0], kind = MsgKind.STICKER, text = f[1],
                    extra = "",
                    disappearSeconds = f.getOrNull(2)?.toLongOrNull()
                )
            }
            Wire.TYPE_SOS -> {
                if (f.size < 5) return
                // SOS is never channel/group traffic; it lands in the
                // sender's direct chat with a loud notification.
                receiveRichMessage(
                    context, senderId, null, "", null,
                    uid = f[0], kind = MsgKind.SOS, text = f[1],
                    extra = JSONObject()
                        .put("lat", f[2]).put("lng", f[3])
                        .put("label", f[4]).toString(),
                    disappearSeconds = null
                )
            }
            Wire.TYPE_BROADCAST -> {
                if (f.size < 5) return
                receiveBroadcast(context, senderId, packetMessageId, f)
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


    /**
     * Signed channel announcement: verify the signature, pin the
     * owner's signing key on first sight (drop later announcements
     * signed by a different key for the same channel), auto-create
     * the channel row for discovery, then dispatch the inner payload
     * into the channel chat. No ack: a broadcast ack storm helps
     * nobody, so channel posts show "Sent", never "Delivered".
     */
    private fun receiveBroadcast(
        context: Context, senderId: String, packetMessageId: Int,
        f: List<String>
    ) {
        val channelId = f[0]
        if (channelId.length != Identity.ID_LENGTH) return
        val innerB64 = f[2]
        val signPub = f[3]
        if (!ChannelSigning.verify(
                signPub,
                ChannelSigning.signedData(channelId, innerB64), f[4]
            )
        ) return
        val existing = Store.channel(context, channelId)
        if (existing != null) {
            if (existing.ownerId != senderId) return
            if (existing.ownerPub.isNotBlank() &&
                existing.ownerPub != signPub
            ) return
            if (existing.ownerPub.isBlank() || existing.name != f[1]) {
                Store.updateChannel(context, channelId) {
                    it.copy(
                        ownerPub = signPub,
                        name = f[1].ifBlank { it.name }
                    )
                }
            }
        } else {
            Store.saveChannel(
                context,
                Channel(
                    id = channelId,
                    name = f[1].ifBlank {
                        context.getString(R.string.channel_default)
                    },
                    ownerId = senderId, ownerPub = signPub,
                    mine = senderId == myId, subscribed = false
                )
            )
        }
        val inner = try {
            String(Base64.decode(innerB64, Base64.NO_WRAP), Charsets.UTF_8)
        } catch (e: Exception) {
            return
        }
        // Only announcement-shaped inner payloads belong in a channel.
        val innerType = Wire.parse(inner)?.type ?: return
        if (innerType !in listOf(
                Wire.TYPE_MESSAGE, Wire.TYPE_MEDIA_CHUNK,
                Wire.TYPE_LOCATION, Wire.TYPE_STICKER,
                Wire.TYPE_CONTACT_CARD, Wire.TYPE_POLL
            )
        ) return
        if (innerType == Wire.TYPE_MESSAGE) {
            val innerFields = Wire.parse(inner)?.fields ?: return
            if (innerFields.size < 4) return
            receiveRichMessage(
                context, senderId, null, "", channelId,
                uid = innerFields[0], kind = MsgKind.CHANNEL,
                text = innerFields[3], extra = "",
                disappearSeconds = null
            )
        } else {
            handlePayload(
                context, senderId, packetMessageId, inner,
                channelId = channelId
            )
        }
    }

    /**
     * One photo/voice slice. A placeholder message (with the tiny
     * preview for photos) appears on the first slice and updates its
     * progress; the completed file replaces it, acks the sender
     * (except in channels) and notifies. Duplicate slices after
     * completion just re-ack, which is what stops sender retries.
     */
    private fun receiveMediaChunk(
        context: Context, senderId: String, groupId: String?,
        groupSenderName: String, channelId: String?, f: List<String>
    ) {
        val uid = f[0]
        val kind = f[1]
        if (kind != MsgKind.PHOTO && kind != MsgKind.VOICE) return
        val index = f[2].toIntOrNull() ?: return
        val total = f[3].toIntOrNull() ?: return
        val chatKey = when {
            channelId != null -> "C:$channelId"
            groupId != null -> "G:$groupId"
            else -> senderId
        }
        Store.ensureContact(context, senderId)
        val existing = Store.messages(context, chatKey)
            .firstOrNull { it.uid == uid }
        val alreadyComplete = existing != null &&
            existing.mediaB64.isNotEmpty() &&
            !existing.extra.contains("\"receiving\"")
        if (alreadyComplete) {
            if (channelId == null) {
                sendPayload(senderId, Wire.ack(uid, groupId ?: ""), null)
            }
            return
        }
        val senderName = when {
            groupId != null -> groupSenderName.ifBlank {
                Store.contact(context, senderId)?.displayName()
                    ?: Identity.format(senderId)
            }
            else -> ""
        }
        val partial = Store.addMediaSlice(
            context = context, chatKey = chatKey, senderId = senderId,
            senderName = senderName, uid = uid, kind = kind,
            index = index, total = total, slice = f[4],
            previewB64 = f.getOrNull(5) ?: "",
            durationMs = f.getOrNull(6)?.toLongOrNull() ?: 0L,
            caption = f.getOrNull(7) ?: "",
            disappearSeconds = f.getOrNull(8)?.toLongOrNull() ?: 0L
        ) ?: return
        val now = System.currentTimeMillis()
        val joined = MediaChunks.reassemble(partial.total, partial.slices)
        if (joined == null) {
            val progressExtra = JSONObject()
                .put("receiving", partial.slices.size)
                .put("total", partial.total)
                .put("durationMs", partial.durationMs).toString()
            val placeholderText = partial.caption.ifBlank {
                if (kind == MsgKind.PHOTO) {
                    context.getString(R.string.photo_label)
                } else {
                    context.getString(R.string.voice_label)
                }
            }
            if (existing == null) {
                Store.addMessage(
                    context, chatKey,
                    ChatMessage(
                        uid = uid, text = placeholderText, timestamp = now,
                        outgoing = false, kind = kind,
                        mediaB64 = partial.previewB64, extra = progressExtra,
                        senderId = if (groupId != null) senderId else "",
                        senderName = senderName,
                        expiresAt = Disappearing.expiresAt(
                            now, partial.disappearSeconds
                        )
                    )
                )
            } else {
                Store.updateMessage(context, chatKey, uid) {
                    it.copy(
                        extra = progressExtra,
                        mediaB64 = partial.previewB64.ifBlank { it.mediaB64 }
                    )
                }
            }
            notifyListeners()
            return
        }
        // Complete file.
        Store.removeMediaPartial(context, senderId, uid)
        if (channelId == null) {
            sendPayload(senderId, Wire.ack(uid, groupId ?: ""), null)
        }
        if (partial.disappearSeconds > 0L && channelId == null) {
            Store.setDisappearTimer(
                context, chatKey, partial.disappearSeconds
            )
        }
        val completeExtra = JSONObject()
            .put("durationMs", partial.durationMs).toString()
        val completeText = partial.caption.ifBlank {
            if (kind == MsgKind.PHOTO) {
                context.getString(R.string.photo_label)
            } else {
                context.getString(R.string.voice_label)
            }
        }
        val wasPlaceholder = existing != null
        if (wasPlaceholder) {
            Store.updateMessage(context, chatKey, uid) {
                it.copy(
                    text = completeText, mediaB64 = joined,
                    extra = completeExtra, timestamp = now
                )
            }
        } else {
            Store.addMessage(
                context, chatKey,
                ChatMessage(
                    uid = uid, text = completeText, timestamp = now,
                    outgoing = false, kind = kind, mediaB64 = joined,
                    extra = completeExtra,
                    senderId = if (groupId != null) senderId else "",
                    senderName = senderName,
                    expiresAt = Disappearing.expiresAt(
                        now, partial.disappearSeconds
                    )
                )
            )
        }
        val channel = channelId?.let { Store.channel(context, it) }
        if (openChatId == chatKey) {
            if (groupId == null && channelId == null) {
                sendReadReceipt(senderId, uid)
            }
        } else if (channel == null || channel.subscribed) {
            Store.incrementUnread(context, chatKey)
            notifyIncoming(
                context, senderId, completeText, groupId, groupSenderName,
                channel
            )
        }
        notifyListeners()
    }

    /**
     * Shared receive path for Phase 3 rich messages (location,
     * contact card, poll, sticker, SOS, channel text): ack, store
     * with kind/extra, unread + notification like a text message.
     * Channel announcements never ack and only notify subscribers.
     */
    private fun receiveRichMessage(
        context: Context, senderId: String, groupId: String?,
        groupSenderName: String, channelId: String?,
        uid: String, kind: String, text: String, extra: String,
        disappearSeconds: Long?
    ) {
        val isNewContact = Store.contact(context, senderId) == null
        if (channelId == null) {
            sendPayload(senderId, Wire.ack(uid, groupId ?: ""), null)
        }
        Store.ensureContact(context, senderId)
        val chatKey = when {
            channelId != null -> "C:$channelId"
            groupId != null -> "G:$groupId"
            else -> senderId
        }
        if (disappearSeconds != null && disappearSeconds >= 0L &&
            channelId == null
        ) {
            Store.setDisappearTimer(context, chatKey, disappearSeconds)
        }
        val now = System.currentTimeMillis()
        val added = Store.addMessage(
            context, chatKey,
            ChatMessage(
                uid = uid, text = text, timestamp = now, outgoing = false,
                kind = kind, extra = extra,
                expiresAt = Disappearing.expiresAt(
                    now, disappearSeconds ?: 0L
                ),
                senderId = if (groupId != null) senderId else "",
                senderName = if (groupId != null) {
                    groupSenderName.ifBlank {
                        Store.contact(context, senderId)?.displayName()
                            ?: Identity.format(senderId)
                    }
                } else ""
            )
        )
        if (isNewContact && channelId == null) sendProfile(senderId)
        if (!added) return
        val channel = channelId?.let { Store.channel(context, it) }
        val preview = when (kind) {
            MsgKind.SOS -> context.getString(R.string.sos_notification, text)
            MsgKind.LOCATION -> context.getString(R.string.location_label)
            MsgKind.CONTACT -> context.getString(
                R.string.contact_card_label, text
            )
            MsgKind.POLL -> context.getString(R.string.poll_label, text)
            else -> text
        }
        if (openChatId == chatKey) {
            if (groupId == null && channelId == null) {
                sendReadReceipt(senderId, uid)
            }
        } else if (channel == null || channel.subscribed) {
            Store.incrementUnread(context, chatKey)
            notifyIncoming(
                context, senderId, preview, groupId, groupSenderName,
                channel
            )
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
        replyToText: String,
        disappearSeconds: Long? = null
    ) {
        val isNewContact = Store.contact(context, senderId) == null
        // Ack immediately, before any storage work, so the sender sees
        // Delivered (and stops retrying) as fast as the radio allows.
        // Always ack, even duplicates from retries.
        sendPayload(senderId, Wire.ack(uid, groupId ?: ""), null)
        Store.ensureContact(context, senderId)
        val chatKey = if (groupId != null) "G:$groupId" else senderId
        // The timer rides with every message: sync our per-chat
        // setting to the sender's (last writer wins) and expire our
        // copy from receipt time. A missing field means a legacy
        // sender — leave our setting and the message alone.
        if (disappearSeconds != null && disappearSeconds >= 0L) {
            Store.setDisappearTimer(context, chatKey, disappearSeconds)
        }
        val now = System.currentTimeMillis()
        val added = Store.addMessage(
            context,
            chatKey,
            ChatMessage(
                uid = uid,
                text = text,
                timestamp = now,
                outgoing = false,
                expiresAt = Disappearing.expiresAt(now, disappearSeconds ?: 0L),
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
        groupId: String? = null, groupSenderName: String = "",
        channel: Channel? = null
    ) {
        if (!Settings.notifications(context)) return
        val group = groupId?.let { Store.group(context, it) }
        if (channel != null) {
            if (channel.muted) return
        } else if (group != null) {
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
        val chatKey = when {
            channel != null -> channel.chatKey()
            groupId != null -> "G:$groupId"
            else -> senderId
        }
        val unread = Store.unreadCount(context, chatKey)
        val intent = Intent(context, ChatActivity::class.java).apply {
            when {
                channel != null ->
                    putExtra(ChatActivity.EXTRA_CHANNEL_ID, channel.id)
                groupId != null ->
                    putExtra(ChatActivity.EXTRA_GROUP_ID, groupId)
                else -> putExtra(ChatActivity.EXTRA_CONTACT_ID, senderId)
            }
            putExtra(
                ChatActivity.EXTRA_CONTACT_NAME,
                channel?.name ?: group?.name ?: senderName
            )
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            context,
            chatKey.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // With the app lock on, notifications must not leak sender or
        // content on the lock screen.
        val hideContent = AppLock.isEnabled(context)
        val notification = NotificationCompat.Builder(context, "messages")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(
                if (hideContent) context.getString(R.string.app_name)
                else channel?.name ?: group?.name ?: senderName
            )
            .setContentText(
                when {
                    hideContent ->
                        context.getString(R.string.notif_new_message_hidden)
                    group != null ->
                        "${groupSenderName.ifBlank { senderName }}: $text"
                    else -> text
                }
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
