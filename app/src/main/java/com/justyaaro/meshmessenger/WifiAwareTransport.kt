package com.justyaaro.meshmessenger

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.aware.AttachCallback
import android.net.wifi.aware.DiscoverySession
import android.net.wifi.aware.DiscoverySessionCallback
import android.net.wifi.aware.PeerHandle
import android.net.wifi.aware.PublishConfig
import android.net.wifi.aware.PublishDiscoverySession
import android.net.wifi.aware.SubscribeConfig
import android.net.wifi.aware.SubscribeDiscoverySession
import android.net.wifi.aware.WifiAwareManager
import android.net.wifi.aware.WifiAwareSession
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicInteger

/**
 * Second radio (Phase 1, v6.0): Wi-Fi Aware (NAN) publish/subscribe.
 *
 * Why Aware and not Wi-Fi Direct sockets: a socket needs the INTERNET
 * permission, and this app's core promise is that it does not declare it.
 * Wi-Fi Aware discovery messages need no socket and no internet — phones
 * publish/subscribe a service and exchange small messages (up to 255
 * bytes, which fits a whole mesh packet) directly over Wi-Fi. Wi-Fi range
 * and speed beat BLE, so packets cross a crowd faster and further, while
 * BLE keeps working everywhere as the fallback/discovery layer.
 *
 * Everything here is best-effort and fully guarded: unsupported hardware,
 * missing permission, Wi-Fi off, or any platform error simply leaves the
 * BLE mesh running exactly as before.
 */
object WifiAwareTransport {

    private const val SERVICE_NAME = "mesh-messenger"
    private const val MAX_MESSAGE_BYTES = 255

    private val handler = Handler(Looper.getMainLooper())
    private val messageIds = AtomicInteger(1)

    private var awareSession: WifiAwareSession? = null
    private var publishSession: PublishDiscoverySession? = null
    private var subscribeSession: SubscribeDiscoverySession? = null
    private val publishPeers = mutableSetOf<PeerHandle>()
    private val subscribePeers = mutableSetOf<PeerHandle>()

    private var onPacket: ((ByteArray) -> Unit)? = null
    private var onPeer: ((String) -> Unit)? = null

    @Volatile
    var active: Boolean = false
        private set

    fun peerCount(): Int = synchronized(this) {
        publishPeers.size + subscribePeers.size
    }

    /** True when the hardware supports Wi-Fi Aware at all. */
    fun isSupported(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE)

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
     * Starts publishing + subscribing. [myId] rides in the service info so
     * peers can trigger carry-store delivery for us the moment we appear.
     * Safe to call repeatedly; no-op when already active or unavailable.
     */
    @Synchronized
    fun start(
        context: Context,
        myId: String,
        onPacket: (ByteArray) -> Unit,
        onPeer: (String) -> Unit
    ) {
        if (active) return
        if (!isSupported(context) || !hasPermission(context)) return
        val manager = context.getSystemService(Context.WIFI_AWARE_SERVICE)
            as? WifiAwareManager ?: return
        if (!manager.isAvailable) return
        this.onPacket = onPacket
        this.onPeer = onPeer
        try {
            manager.attach(object : AttachCallback() {
                override fun onAttached(session: WifiAwareSession) {
                    synchronized(this@WifiAwareTransport) {
                        awareSession = session
                        active = true
                    }
                    publish(session, myId)
                    subscribe(session, myId)
                }

                override fun onAttachFailed() {
                    synchronized(this@WifiAwareTransport) { active = false }
                }
            }, handler)
        } catch (e: Exception) {
            active = false
        }
    }

    private fun publish(session: WifiAwareSession, myId: String) {
        try {
            val config = PublishConfig.Builder()
                .setServiceName(SERVICE_NAME)
                .setServiceSpecificInfo(myId.toByteArray(Charsets.UTF_8))
                .build()
            session.publish(config, object : DiscoverySessionCallback() {
                override fun onPublishStarted(session: PublishDiscoverySession) {
                    synchronized(this@WifiAwareTransport) {
                        publishSession = session
                    }
                }

                override fun onServiceDiscovered(
                    peerHandle: PeerHandle,
                    serviceSpecificInfo: ByteArray,
                    matchFilter: MutableList<ByteArray>
                ) {
                    synchronized(this@WifiAwareTransport) {
                        publishPeers.add(peerHandle)
                    }
                    peerAppeared(serviceSpecificInfo)
                }

                override fun onMessageReceived(
                    peerHandle: PeerHandle,
                    message: ByteArray
                ) {
                    onPacket?.invoke(message)
                }

                override fun onSessionTerminated() {
                    synchronized(this@WifiAwareTransport) {
                        publishSession = null
                        publishPeers.clear()
                    }
                }
            }, handler)
        } catch (e: Exception) {
            // Publish failed; subscribe side may still work.
        }
    }

    private fun subscribe(session: WifiAwareSession, myId: String) {
        try {
            val config = SubscribeConfig.Builder()
                .setServiceName(SERVICE_NAME)
                .setServiceSpecificInfo(myId.toByteArray(Charsets.UTF_8))
                .build()
            session.subscribe(config, object : DiscoverySessionCallback() {
                override fun onSubscribeStarted(session: SubscribeDiscoverySession) {
                    synchronized(this@WifiAwareTransport) {
                        subscribeSession = session
                    }
                }

                override fun onServiceDiscovered(
                    peerHandle: PeerHandle,
                    serviceSpecificInfo: ByteArray,
                    matchFilter: MutableList<ByteArray>
                ) {
                    synchronized(this@WifiAwareTransport) {
                        subscribePeers.add(peerHandle)
                    }
                    peerAppeared(serviceSpecificInfo)
                }

                override fun onMessageReceived(
                    peerHandle: PeerHandle,
                    message: ByteArray
                ) {
                    onPacket?.invoke(message)
                }

                override fun onSessionTerminated() {
                    synchronized(this@WifiAwareTransport) {
                        subscribeSession = null
                        subscribePeers.clear()
                    }
                }
            }, handler)
        } catch (e: Exception) {
            // Subscribe failed; BLE mesh is unaffected.
        }
    }

    private fun peerAppeared(serviceSpecificInfo: ByteArray) {
        val peerId = try {
            String(serviceSpecificInfo, Charsets.UTF_8).trim()
        } catch (e: Exception) {
            ""
        }
        if (peerId.length == Identity.ID_LENGTH) onPeer?.invoke(peerId)
    }

    /**
     * Sends one mesh packet to every discovered Wi-Fi peer. Returns true
     * if it went to at least one peer. Duplicates with BLE are harmless:
     * the mesh dedupes by packet key.
     */
    fun broadcast(packetBytes: ByteArray): Boolean {
        if (!active || packetBytes.size > MAX_MESSAGE_BYTES) return false
        var sent = false
        synchronized(this) {
            val pub = publishSession
            if (pub != null) {
                for (peer in publishPeers) {
                    sent = send(pub, peer, packetBytes) || sent
                }
            }
            val sub = subscribeSession
            if (sub != null) {
                for (peer in subscribePeers) {
                    sent = send(sub, peer, packetBytes) || sent
                }
            }
        }
        return sent
    }

    private fun send(
        session: DiscoverySession,
        peer: PeerHandle,
        bytes: ByteArray
    ): Boolean = try {
        session.sendMessage(peer, messageIds.getAndIncrement(), bytes)
        true
    } catch (e: Exception) {
        false
    }

    @Synchronized
    fun stop() {
        try {
            publishSession?.close()
        } catch (e: Exception) {
        }
        try {
            subscribeSession?.close()
        } catch (e: Exception) {
        }
        try {
            awareSession?.close()
        } catch (e: Exception) {
        }
        publishSession = null
        subscribeSession = null
        awareSession = null
        publishPeers.clear()
        subscribePeers.clear()
        active = false
    }
}
