package com.justyaaro.meshmessenger

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.NetworkInfo
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

/**
 * Pure framing for the Wi-Fi Direct socket: 4-byte big-endian length,
 * 1 type byte, then payload. Length counts type + payload. Kept free
 * of Android types so it is unit-tested on the JVM.
 */
object WifiDirectFrames {
    const val TYPE_HELLO: Byte = 1
    const val TYPE_PACKET: Byte = 2
    const val MAX_FRAME_BYTES = 64 * 1024

    fun encode(type: Byte, payload: ByteArray): ByteArray {
        require(payload.size + 1 <= MAX_FRAME_BYTES) { "frame too large" }
        val out = ByteArray(4 + 1 + payload.size)
        val length = payload.size + 1
        out[0] = (length shr 24).toByte()
        out[1] = (length shr 16).toByte()
        out[2] = (length shr 8).toByte()
        out[3] = length.toByte()
        out[4] = type
        payload.copyInto(out, 5)
        return out
    }

    /** True when [length] (type + payload) is a frame we accept. */
    fun isSaneLength(length: Int): Boolean =
        length in 1..MAX_FRAME_BYTES
}

/**
 * Wi-Fi Direct fast lane for photos/voice notes between nearby phones.
 *
 * Why this exists: a 48 KB photo is ~440 BLE advertisement fragments —
 * minutes through the rotation. Two phones in the same room can move
 * the same encrypted mesh packets over a Wi-Fi Direct socket in
 * seconds. No hotspot and no router: the phones form their own Wi-Fi
 * group, exactly like sending a file with Wi-Fi Direct. The packets
 * on the socket are the identical end-to-end-encrypted mesh packets
 * BLE carries, fed into the same receive path, and BLE keeps running
 * the whole time as fallback — if Wi-Fi Direct fails, is declined, or
 * the friend walks away, delivery continues over the mesh and the
 * normal ack/retry rules apply.
 *
 * Honest permission note: Android requires the INTERNET permission
 * for any socket, even a phone-to-phone one that never touches the
 * internet. The user approved adding it for this feature. The app
 * still has no server and makes no internet connection; the only
 * socket it opens is to the Wi-Fi Direct group peer.
 *
 * Discovery: each phone advertises a DNS-SD service carrying its Mesh
 * ID in the TXT record and discovers the same service, so a photo
 * send knows whether the recipient is in Wi-Fi range before asking
 * Android to connect. A connection is only initiated for media
 * (photo/voice) to a direct contact — never for text, so nobody gets
 * a Wi-Fi Direct invitation dialog for a chat message. Android may
 * still show its own accept dialog on the receiving phone the first
 * time two phones pair over Wi-Fi Direct; that is platform behavior
 * we cannot (and should not) bypass. Once connected, acks and text
 * to that same peer ride the socket too, and the group is dropped
 * after a few idle minutes to save battery.
 *
 * Everything is best-effort and fully guarded: Wi-Fi off, missing
 * permission, unsupported hardware, or any platform error simply
 * leaves the BLE mesh running exactly as before.
 */
object WifiDirectTransport {

    private const val SERVICE_INSTANCE = "MeshMessenger"
    private const val SERVICE_TYPE = "_meshmsg._tcp"
    private const val TXT_MESH_ID = "mesh"
    private const val PORT = 8989
    private const val DISCOVERY_REFRESH_MS = 45_000L
    private const val CONNECT_TIMEOUT_MS = 45_000L
    private const val PENDING_TTL_MS = 90_000L
    private const val IDLE_DISCONNECT_MS = 5 * 60_000L
    private const val MAX_PENDING_FRAMES = 4_000
    private const val PEER_STALE_MS = 5 * 60_000L

    private val handler = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "mesh-wifi-direct").apply { isDaemon = true }
    }

    private var appContext: Context? = null
    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var receiver: BroadcastReceiver? = null
    private var myId: String = ""

    private var onPacket: ((ByteArray) -> Unit)? = null
    private var onPeer: ((String) -> Unit)? = null

    /** Mesh ID -> Wi-Fi Direct device, from DNS-SD TXT records. */
    private val peersByMeshId = HashMap<String, WifiP2pDevice>()
    private val peerSeenAt = HashMap<String, Long>()

    /** Frames waiting for a socket to that peer, oldest first. */
    private val pending = HashMap<String, ArrayDeque<ByteArray>>()
    private val pendingSince = HashMap<String, Long>()

    @Volatile
    var active: Boolean = false
        private set

    @Volatile
    var connectedPeerId: String? = null
        private set

    private var connectingPeerId: String? = null
    private var socket: Socket? = null
    private var output: DataOutputStream? = null
    private var serverSocket: ServerSocket? = null
    private var lastActivityAt = 0L
    private val writeLock = Any()
    private var serviceAdvertised = false
    private var serviceRequestAdded = false

    /** Mesh phones currently discoverable over Wi-Fi Direct. */
    fun peerCount(): Int {
        val cutoff = System.currentTimeMillis() - PEER_STALE_MS
        synchronized(this) {
            return peerSeenAt.values.count { it >= cutoff }
        }
    }

    /** True when [meshId] is in Wi-Fi Direct range right now. */
    fun isPeerNearby(meshId: String): Boolean {
        val seen = synchronized(this) { peerSeenAt[meshId] } ?: return false
        return System.currentTimeMillis() - seen < PEER_STALE_MS
    }

    fun isConnectedTo(meshId: String): Boolean =
        connectedPeerId == meshId && output != null

    fun hasPermission(context: Context): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= 33) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
        return ContextCompat.checkSelfPermission(context, permission) ==
            PackageManager.PERMISSION_GRANTED
    }

    /**
     * Starts service advertisement + discovery. Safe to call
     * repeatedly; no-op when already active or unavailable.
     */
    @Synchronized
    fun start(
        context: Context,
        myId: String,
        onPacket: (ByteArray) -> Unit,
        onPeer: (String) -> Unit
    ) {
        if (active) return
        if (myId.length != Identity.ID_LENGTH) return
        if (!hasPermission(context)) return
        val wifiManager = context.getSystemService(Context.WIFI_P2P_SERVICE)
            as? WifiP2pManager ?: return
        val wifiChannel = try {
            wifiManager.initialize(context, Looper.getMainLooper(), null)
        } catch (e: Exception) {
            null
        } ?: return
        appContext = context.applicationContext
        manager = wifiManager
        channel = wifiChannel
        this.myId = myId
        this.onPacket = onPacket
        this.onPeer = onPeer
        registerReceiver(context)
        active = true
        advertiseService()
        discover()
        handler.removeCallbacks(discoveryRunnable)
        handler.postDelayed(discoveryRunnable, DISCOVERY_REFRESH_MS)
    }

    @Synchronized
    fun stop() {
        active = false
        handler.removeCallbacks(discoveryRunnable)
        handler.removeCallbacks(connectTimeoutRunnable)
        handler.removeCallbacks(idleRunnable)
        val context = appContext
        val currentReceiver = receiver
        if (context != null && currentReceiver != null) {
            try {
                context.unregisterReceiver(currentReceiver)
            } catch (e: Exception) {
                // Already unregistered; nothing to clean up.
            }
        }
        receiver = null
        closeSocket()
        val wifiManager = manager
        val wifiChannel = channel
        if (wifiManager != null && wifiChannel != null) {
            try {
                wifiManager.clearLocalServices(wifiChannel, null)
            } catch (e: Exception) {
            }
            try {
                wifiManager.clearServiceRequests(wifiChannel, null)
            } catch (e: Exception) {
            }
            try {
                wifiManager.stopPeerDiscovery(wifiChannel, null)
            } catch (e: Exception) {
            }
            try {
                wifiManager.cancelConnect(wifiChannel, null)
            } catch (e: Exception) {
            }
            try {
                wifiManager.removeGroup(wifiChannel, null)
            } catch (e: Exception) {
            }
        }
        synchronized(this) {
            peersByMeshId.clear()
            peerSeenAt.clear()
            pending.clear()
            pendingSince.clear()
        }
        connectingPeerId = null
        serviceAdvertised = false
        serviceRequestAdded = false
        manager = null
        channel = null
        appContext = null
    }

    // ------------------------------------------------------------ sending

    /**
     * Offers mesh [packets] for [recipientId] to the fast lane.
     * When [initiate] is true (media to a direct contact) the frames
     * are queued and a Wi-Fi Direct connection is started if the
     * recipient is discoverable; queued frames flush when the socket
     * opens and are dropped after [PENDING_TTL_MS] if it never does
     * (BLE is carrying the same packets meanwhile). When [initiate]
     * is false the packets only ride an already-open socket.
     * Returns true when the fast lane took the packets.
     */
    fun sendPackets(
        recipientId: String,
        packets: List<ByteArray>,
        initiate: Boolean
    ): Boolean {
        if (!active || packets.isEmpty()) return false
        if (recipientId.length != Identity.ID_LENGTH) return false
        val frames = packets.map {
            WifiDirectFrames.encode(WifiDirectFrames.TYPE_PACKET, it)
        }
        synchronized(this) {
            if (isConnectedTo(recipientId)) {
                writeFrames(frames)
                return true
            }
            if (!initiate) return false
            prunePendingLocked()
            val queue = pending.getOrPut(recipientId) { ArrayDeque() }
            if (queue.size + frames.size > MAX_PENDING_FRAMES) return false
            if (queue.isEmpty()) {
                pendingSince[recipientId] = System.currentTimeMillis()
            }
            queue.addAll(frames)
        }
        if (isPeerNearby(recipientId)) {
            connectTo(recipientId)
        } else {
            // Not discovered yet: refresh discovery so the TXT record
            // can appear and trigger the connect from the callback.
            discover()
        }
        return true
    }

    /**
     * A media send to [recipientId] is starting: refresh discovery
     * and connect early so the socket is ready as chunks are paced.
     */
    fun prepareFor(recipientId: String) {
        if (!active) return
        if (recipientId.length != Identity.ID_LENGTH) return
        if (isConnectedTo(recipientId)) return
        if (isPeerNearby(recipientId)) connectTo(recipientId) else discover()
    }

    private fun prunePendingLocked() {
        val cutoff = System.currentTimeMillis() - PENDING_TTL_MS
        val stale = pendingSince.entries
            .filter { it.value < cutoff }
            .map { it.key }
        for (meshId in stale) {
            pending.remove(meshId)
            pendingSince.remove(meshId)
        }
    }

    private fun writeFrames(frames: List<ByteArray>) {
        io.execute {
            val stream = synchronized(this) { output } ?: return@execute
            try {
                synchronized(writeLock) {
                    for (frame in frames) stream.write(frame)
                    stream.flush()
                }
                noteActivity()
            } catch (e: Exception) {
                closeSocket()
            }
        }
    }

    private fun noteActivity() {
        lastActivityAt = System.currentTimeMillis()
        handler.removeCallbacks(idleRunnable)
        handler.postDelayed(idleRunnable, IDLE_DISCONNECT_MS)
    }

    private val idleRunnable = Runnable {
        if (System.currentTimeMillis() - lastActivityAt <
            IDLE_DISCONNECT_MS - 1_000L
        ) {
            return@Runnable
        }
        // Free the Wi-Fi radio; the next photo reconnects. BLE mesh
        // was never interrupted.
        closeSocket()
        val wifiManager = manager
        val wifiChannel = channel
        if (wifiManager != null && wifiChannel != null) {
            try {
                wifiManager.removeGroup(wifiChannel, null)
            } catch (e: Exception) {
            }
        }
        discover()
    }

    // ------------------------------------------------------------ discovery

    private val discoveryRunnable = object : Runnable {
        override fun run() {
            if (!active) return
            if (connectedPeerId == null && connectingPeerId == null) {
                discover()
            }
            handler.postDelayed(this, DISCOVERY_REFRESH_MS)
        }
    }

    private fun advertiseService() {
        if (serviceAdvertised) return
        val wifiManager = manager ?: return
        val wifiChannel = channel ?: return
        try {
            val txt = mapOf(TXT_MESH_ID to myId)
            val service = WifiP2pDnsSdServiceInfo.newInstance(
                SERVICE_INSTANCE, SERVICE_TYPE, txt
            )
            wifiManager.addLocalService(wifiChannel, service, null)
            serviceAdvertised = true
        } catch (e: Exception) {
            // Advertisement failed; discovery of others may still work.
        }
    }

    private fun discover() {
        if (!active) return
        val wifiManager = manager ?: return
        val wifiChannel = channel ?: return
        try {
            // Note the platform order: service-response listener
            // first, TXT-record listener second.
            wifiManager.setDnsSdResponseListeners(
                wifiChannel,
                { _: String, _: String, _: WifiP2pDevice ->
                    // Service seen without TXT yet; the TXT callback
                    // below is what maps a device to a Mesh ID.
                },
                { _: String, txtRecordMap: Map<String, String>,
                    srcDevice: WifiP2pDevice ->
                    val meshId = txtRecordMap[TXT_MESH_ID]?.trim() ?: ""
                    if (meshId.length == Identity.ID_LENGTH &&
                        meshId != myId
                    ) {
                        synchronized(this) {
                            peersByMeshId[meshId] = srcDevice
                            peerSeenAt[meshId] = System.currentTimeMillis()
                        }
                        onPeer?.invoke(meshId)
                        val waiting = synchronized(this) {
                            pending[meshId]?.isNotEmpty() == true
                        }
                        if (waiting) connectTo(meshId)
                    }
                }
            )
            if (!serviceRequestAdded) {
                val request =
                    WifiP2pDnsSdServiceRequest.newInstance(SERVICE_TYPE)
                wifiManager.addServiceRequest(wifiChannel, request, null)
                serviceRequestAdded = true
            }
            wifiManager.discoverServices(wifiChannel, null)
        } catch (e: Exception) {
            // Discovery is best-effort; BLE fallback is unaffected.
        }
        try {
            wifiManager.discoverPeers(wifiChannel, null)
        } catch (e: Exception) {
        }
    }

    private fun registerReceiver(context: Context) {
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        val broadcastReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                        val state = intent.getIntExtra(
                            WifiP2pManager.EXTRA_WIFI_STATE, -1
                        )
                        if (state ==
                            WifiP2pManager.WIFI_P2P_STATE_ENABLED
                        ) {
                            advertiseService()
                            discover()
                        } else {
                            synchronized(this@WifiDirectTransport) {
                                peersByMeshId.clear()
                                peerSeenAt.clear()
                            }
                            serviceAdvertised = false
                            serviceRequestAdded = false
                            closeSocket()
                        }
                    }
                    WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                        requestPeers()
                    }
                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                        @Suppress("DEPRECATION")
                        val networkInfo = intent.getParcelableExtra(
                            WifiP2pManager.EXTRA_NETWORK_INFO
                        ) as? NetworkInfo
                        if (networkInfo?.isConnected == true) {
                            requestConnectionInfo()
                        } else {
                            closeSocket()
                            connectingPeerId = null
                            handler.removeCallbacks(connectTimeoutRunnable)
                            discover()
                        }
                    }
                }
            }
        }
        receiver = broadcastReceiver
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(
                    broadcastReceiver, filter, Context.RECEIVER_NOT_EXPORTED
                )
            } else {
                context.registerReceiver(broadcastReceiver, filter)
            }
        } catch (e: Exception) {
            receiver = null
        }
    }

    private fun requestPeers() {
        val wifiManager = manager ?: return
        val wifiChannel = channel ?: return
        try {
            wifiManager.requestPeers(wifiChannel) { peers ->
                // Refresh device objects for peers we already mapped;
                // a stale WifiP2pDevice can fail connect().
                synchronized(this) {
                    for ((meshId, known) in peersByMeshId) {
                        val fresh = peers.deviceList.firstOrNull {
                            it.deviceAddress == known.deviceAddress
                        }
                        if (fresh != null) {
                            peersByMeshId[meshId] = fresh
                            peerSeenAt[meshId] = System.currentTimeMillis()
                        }
                    }
                }
            }
        } catch (e: Exception) {
        }
    }

    // ------------------------------------------------------------ connecting

    private val connectTimeoutRunnable = Runnable {
        if (connectingPeerId == null) return@Runnable
        connectingPeerId = null
        val wifiManager = manager
        val wifiChannel = channel
        if (wifiManager != null && wifiChannel != null) {
            try {
                wifiManager.cancelConnect(wifiChannel, null)
            } catch (e: Exception) {
            }
        }
        // Frames stay queued until their TTL; BLE keeps carrying them.
        discover()
    }

    private fun connectTo(meshId: String) {
        if (!active) return
        if (isConnectedTo(meshId)) return
        if (connectingPeerId != null) return
        val wifiManager = manager ?: return
        val wifiChannel = channel ?: return
        val device = synchronized(this) { peersByMeshId[meshId] } ?: return
        connectingPeerId = meshId
        val config = WifiP2pConfig().apply {
            deviceAddress = device.deviceAddress
            wps.setup = WpsInfo.PBC
            // Prefer the other phone as group owner; either way both
            // sides handle both roles when the group forms.
            groupOwnerIntent = 0
        }
        try {
            wifiManager.connect(
                wifiChannel, config,
                object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        handler.removeCallbacks(connectTimeoutRunnable)
                        handler.postDelayed(
                            connectTimeoutRunnable, CONNECT_TIMEOUT_MS
                        )
                    }

                    override fun onFailure(reason: Int) {
                        connectingPeerId = null
                        handler.removeCallbacks(connectTimeoutRunnable)
                        discover()
                    }
                }
            )
        } catch (e: Exception) {
            connectingPeerId = null
        }
    }

    private fun requestConnectionInfo() {
        val wifiManager = manager ?: return
        val wifiChannel = channel ?: return
        try {
            wifiManager.requestConnectionInfo(wifiChannel) { info ->
                handleConnectionInfo(info)
            }
        } catch (e: Exception) {
        }
    }

    private fun handleConnectionInfo(info: WifiP2pInfo) {
        if (!info.groupFormed) return
        connectingPeerId = null
        handler.removeCallbacks(connectTimeoutRunnable)
        if (info.isGroupOwner) {
            startServer()
        } else {
            val ownerAddress = info.groupOwnerAddress ?: return
            io.execute {
                // The group owner may need a moment to start listening.
                var attempt = 0
                while (attempt < 10 && active) {
                    try {
                        val client = Socket()
                        client.tcpNoDelay = true
                        client.connect(
                            InetSocketAddress(ownerAddress, PORT), 5_000
                        )
                        handleSocket(client)
                        return@execute
                    } catch (e: Exception) {
                        attempt++
                        try {
                            Thread.sleep(700L)
                        } catch (ignored: InterruptedException) {
                            return@execute
                        }
                    }
                }
            }
        }
    }

    private fun startServer() {
        io.execute {
            try {
                val server = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(PORT))
                }
                synchronized(this) {
                    serverSocket?.close()
                    serverSocket = server
                }
                while (active && !server.isClosed) {
                    val accepted = try {
                        server.accept()
                    } catch (e: Exception) {
                        break
                    }
                    accepted.tcpNoDelay = true
                    handleSocket(accepted)
                }
            } catch (e: Exception) {
                // Port busy or Wi-Fi dropped; BLE fallback continues.
            }
        }
    }

    /**
     * Runs one socket session: sends HELLO with our Mesh ID, flushes
     * queued frames once the peer's HELLO names them, and feeds every
     * packet frame into the normal mesh receive path. The HELLO ID is
     * only used to pick which queued (already encrypted) frames to
     * flush — the same ciphertext BLE broadcasts to everyone — so a
     * spoofed HELLO learns nothing and cannot inject plaintext.
     */
    private fun handleSocket(newSocket: Socket) {
        val input: DataInputStream
        val stream: DataOutputStream
        try {
            synchronized(this) {
                try {
                    socket?.close()
                } catch (e: Exception) {
                }
                socket = newSocket
                input = DataInputStream(
                    BufferedInputStream(newSocket.getInputStream())
                )
                stream = DataOutputStream(
                    BufferedOutputStream(newSocket.getOutputStream())
                )
                output = stream
            }
        } catch (e: Exception) {
            try {
                newSocket.close()
            } catch (ignored: Exception) {
            }
            return
        }
        noteActivity()
        io.execute {
            try {
                val hello = WifiDirectFrames.encode(
                    WifiDirectFrames.TYPE_HELLO,
                    myId.toByteArray(Charsets.UTF_8)
                )
                synchronized(writeLock) {
                    stream.write(hello)
                    stream.flush()
                }
            } catch (e: Exception) {
                closeSocket()
            }
        }
        Thread {
            try {
                while (active && !newSocket.isClosed) {
                    val length = input.readInt()
                    if (!WifiDirectFrames.isSaneLength(length)) break
                    val type = input.readByte()
                    val payload = ByteArray(length - 1)
                    input.readFully(payload)
                    noteActivity()
                    when (type) {
                        WifiDirectFrames.TYPE_HELLO -> {
                            val peerId = String(payload, Charsets.UTF_8)
                                .trim()
                            if (peerId.length == Identity.ID_LENGTH &&
                                peerId != myId
                            ) {
                                connectedPeerId = peerId
                                onPeer?.invoke(peerId)
                                val queued = synchronized(this) {
                                    pendingSince.remove(peerId)
                                    pending.remove(peerId)?.toList()
                                        ?: emptyList()
                                }
                                if (queued.isNotEmpty()) {
                                    writeFrames(queued)
                                }
                            }
                        }
                        WifiDirectFrames.TYPE_PACKET -> {
                            onPacket?.invoke(payload)
                        }
                    }
                }
            } catch (e: EOFException) {
                // Peer closed the socket; normal.
            } catch (e: Exception) {
                // Wi-Fi dropped mid-transfer; BLE + retry continue.
            } finally {
                if (socket === newSocket) closeSocket()
            }
        }.apply {
            isDaemon = true
            name = "mesh-wifi-direct-reader"
            start()
        }
    }

    @Synchronized
    private fun closeSocket() {
        try {
            output?.close()
        } catch (e: Exception) {
        }
        try {
            socket?.close()
        } catch (e: Exception) {
        }
        try {
            serverSocket?.close()
        } catch (e: Exception) {
        }
        output = null
        socket = null
        serverSocket = null
        connectedPeerId = null
    }
}
