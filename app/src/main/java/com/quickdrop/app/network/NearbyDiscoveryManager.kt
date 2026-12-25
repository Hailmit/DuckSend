package com.quickdrop.app.network

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import com.quickdrop.app.model.ConnectionPayload
import com.quickdrop.app.model.TransferManifest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class NearbyPeer(
    val id: String,
    val alias: String,
    val model: String,
    val ip: String,
    val invitePort: Int,
    val lastSeenMs: Long,
    val fingerprint: String? = null
)

/**
 * Zero-config LAN discovery + 1-tap AirDrop-style invite over Wi-Fi.
 *
 * Fixes & reliability improvements:
 *  - Reads exact HTTP Content-Length in raw UTF-8 BYTES (supports emojis & Vietnamese flawlessly)
 *  - Bidirectional UDP discovery: periodic broadcast beacon + active PING/PONG unicast replies
 *  - Generation guards so stopping an old scan thread never clears a newly started scan
 *  - Generous 10s TTL so Android Wi-Fi power saving never causes peers to flicker/disappear
 */
class NearbyDiscoveryManager(private val context: Context) {

    companion object {
        private const val DISCOVERY_PORT = 49494
        private const val PING_PORT = 49495
        private const val BEACON_INTERVAL_MS = 800L
        private const val PING_INTERVAL_MS = 1800L
        private const val PEER_TTL_MS = 10_000L
        private const val APP_MAGIC = "quickdrop_v1"
    }

    private val advertising = AtomicBoolean(false)
    private val scanning = AtomicBoolean(false)
    private val scanGeneration = AtomicLong(0L)

    private var advertiseExecutor: ExecutorService? = null
    private var scanExecutor: ExecutorService? = null
    private var inviteServerSocket: ServerSocket? = null
    private var pingListenSocket: DatagramSocket? = null
    private var scanSocket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private val baseInviteClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    private fun buildInviteClient(expectedFingerprint: String?): OkHttpClient {
        val (sslFactory, trustManager) = TlsHelper.createClientTls(expectedFingerprint)
        return baseInviteClient.newBuilder()
            .sslSocketFactory(sslFactory, trustManager)
            .hostnameVerifier { _, _ -> true }
            .build()
    }

    // -------------------- RECEIVER: ADVERTISE + RESPOND TO PINGS + LISTEN FOR INVITES --------------------

    fun startAdvertising(
        deviceId: String,
        aliasProvider: () -> String,
        onInviteReceived: (ConnectionPayload, TransferManifest?) -> Unit,
        onCancelReceived: (String) -> Unit
    ) {
        if (!advertising.compareAndSet(false, true)) return

        acquireMulticastLock()
        val pool = Executors.newFixedThreadPool(3)
        advertiseExecutor = pool

        val serverSocket = try {
            TlsHelper.createServerSocket(0, receiveBufferSize = 32 * 1024)
        } catch (_: Exception) {
            advertising.set(false)
            releaseMulticastLock()
            return
        }
        inviteServerSocket = serverSocket
        val invitePort = serverSocket.localPort
        val deviceModel = Build.MODEL ?: "Android"
        val myFingerprint = TlsHelper.fingerprint

        fun buildBeaconBytes(): ByteArray {
            val json = JSONObject().apply {
                put("app", APP_MAGIC)
                put("type", "beacon")
                put("id", deviceId)
                put("alias", aliasProvider())
                put("model", deviceModel)
                put("port", invitePort)
                put("tls", true)
                put("fp", myFingerprint)
            }.toString()
            return json.toByteArray(Charsets.UTF_8)
        }

        // Thread 1: HTTPS listener for incoming POST /invite (raw byte-accurate UTF-8 reader)
        pool.execute {
            while (advertising.get() && !serverSocket.isClosed) {
                try {
                    val client = serverSocket.accept()
                    client.soTimeout = 5000
                    try {
                        (client as? javax.net.ssl.SSLSocket)?.startHandshake()
                        val input = BufferedInputStream(client.getInputStream(), 8192)
                        val requestLine = readAsciiLine(input) ?: continue
                        var contentLength = 0
                        while (true) {
                            val line = readAsciiLine(input) ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                                contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                            }
                        }

                        var payload: ConnectionPayload? = null
                        var inlineManifest: TransferManifest? = null
                        var cancelledToken: String? = null
                        var handledOk = false

                        if (requestLine.startsWith("POST /invite") && contentLength in 1..524288) {
                            val bodyBytes = readExactBytes(input, contentLength)
                            if (bodyBytes != null) {
                                val bodyStr = String(bodyBytes, Charsets.UTF_8)
                                val envelope = runCatching { JSONObject(bodyStr) }.getOrNull()
                                if (envelope != null && envelope.has("payload")) {
                                    payload = ConnectionPayload.fromJson(envelope.getJSONObject("payload").toString())
                                    if (envelope.has("manifest")) {
                                        inlineManifest = runCatching {
                                            TransferManifest.fromJson(envelope.getJSONObject("manifest").toString())
                                        }.getOrNull()
                                    }
                                } else {
                                    payload = ConnectionPayload.fromJson(bodyStr)
                                }
                                handledOk = payload != null
                            }
                        } else if (requestLine.startsWith("POST /cancel") && contentLength in 1..1024) {
                            val bodyBytes = readExactBytes(input, contentLength)
                            if (bodyBytes != null) {
                                val bodyStr = String(bodyBytes, Charsets.UTF_8)
                                cancelledToken = runCatching {
                                    JSONObject(bodyStr).optString("token")
                                }.getOrNull()?.takeIf { it.isNotBlank() }
                                handledOk = cancelledToken != null
                            }
                        }

                        val response = if (handledOk) {
                            "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK"
                        } else {
                            "HTTP/1.1 400 Bad Request\r\nContent-Length: 3\r\nConnection: close\r\n\r\nBad"
                        }
                        client.getOutputStream().write(response.toByteArray(Charsets.ISO_8859_1))
                        client.getOutputStream().flush()

                        if (payload != null) {
                            onInviteReceived(payload, inlineManifest)
                        } else if (cancelledToken != null) {
                            onCancelReceived(cancelledToken)
                        }
                    } catch (_: Exception) {
                    } finally {
                        runCatching { client.close() }
                    }
                } catch (_: Exception) {
                    if (!advertising.get()) break
                }
            }
        }

        // Thread 2: Periodically broadcast UDP beacon on LAN
        pool.execute {
            var udpSocket: DatagramSocket? = null
            try {
                udpSocket = DatagramSocket().apply { broadcast = true }
                while (advertising.get()) {
                    try {
                        val bytes = buildBeaconBytes()
                        for (addr in getBroadcastAddresses()) {
                            runCatching {
                                udpSocket.send(DatagramPacket(bytes, bytes.size, addr, DISCOVERY_PORT))
                            }
                        }
                    } catch (_: Exception) {
                    }
                    try {
                        Thread.sleep(BEACON_INTERVAL_MS)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { udpSocket?.close() }
            }
        }

        // Thread 3: Listen for active sender PINGs and reply directly via unicast
        pool.execute {
            try {
                val sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    soTimeout = 1000
                    bind(InetSocketAddress(PING_PORT))
                }
                pingListenSocket = sock
                val buf = ByteArray(256)
                while (advertising.get() && !sock.isClosed) {
                    try {
                        val pkt = DatagramPacket(buf, buf.size)
                        sock.receive(pkt)
                        val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                        if (msg.contains(APP_MAGIC)) {
                            val reply = buildBeaconBytes()
                            runCatching {
                                sock.send(DatagramPacket(reply, reply.size, pkt.address, DISCOVERY_PORT))
                            }
                        }
                    } catch (_: SocketTimeoutException) {
                    } catch (_: Exception) {
                        if (!advertising.get()) break
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { pingListenSocket?.close() }
                pingListenSocket = null
            }
        }
    }

    fun stopAdvertising() {
        if (!advertising.compareAndSet(true, false)) return
        runCatching { inviteServerSocket?.close() }
        inviteServerSocket = null
        runCatching { pingListenSocket?.close() }
        pingListenSocket = null
        runCatching { advertiseExecutor?.shutdownNow() }
        advertiseExecutor = null
        if (!scanning.get()) releaseMulticastLock()
    }

    // -------------------- SENDER: SCAN NEARBY PEERS + SEND 1-TAP INVITE --------------------

    fun startScanning(
        selfDeviceId: String,
        onPeersUpdated: (List<NearbyPeer>) -> Unit
    ) {
        if (!scanning.compareAndSet(false, true)) return

        val myGen = scanGeneration.incrementAndGet()
        acquireMulticastLock()
        val pool = Executors.newFixedThreadPool(2)
        scanExecutor = pool

        // Thread 1: Listen for receiver beacons & unicast pong replies
        pool.execute {
            val peers = ConcurrentHashMap<String, NearbyPeer>()
            val buffer = ByteArray(1024)
            var localSocket: DatagramSocket? = null

            try {
                val socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    soTimeout = 1000
                    bind(InetSocketAddress(DISCOVERY_PORT))
                }
                localSocket = socket
                scanSocket = socket

                while (scanning.get() && scanGeneration.get() == myGen && !socket.isClosed) {
                    try {
                        val packet = DatagramPacket(buffer, buffer.size)
                        socket.receive(packet)
                        val raw = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        val obj = runCatching { JSONObject(raw) }.getOrNull()
                        if (obj != null && obj.optString("app") == APP_MAGIC) {
                            val peerId = obj.optString("id")
                            val alias = obj.optString("alias")
                            val invitePort = obj.optInt("port", 0)
                            val peerIp = packet.address?.hostAddress
                            if (peerId.isNotBlank() && peerId != selfDeviceId && !peerIp.isNullOrBlank() && invitePort > 0) {
                                peers[peerId] = NearbyPeer(
                                    id = peerId,
                                    alias = alias.ifBlank { "Nearby Device" },
                                    model = obj.optString("model", "Android"),
                                    ip = peerIp,
                                    invitePort = invitePort,
                                    lastSeenMs = SystemClock.elapsedRealtime(),
                                    fingerprint = obj.optString("fp").takeIf { it.isNotEmpty() }
                                )
                            }
                        }
                    } catch (_: SocketTimeoutException) {
                    } catch (_: Exception) {
                        if (!scanning.get() || scanGeneration.get() != myGen) break
                    }

                    val now = SystemClock.elapsedRealtime()
                    peers.entries.removeIf { now - it.value.lastSeenMs > PEER_TTL_MS }
                    if (scanGeneration.get() == myGen) {
                        onPeersUpdated(peers.values.sortedBy { it.alias })
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { localSocket?.close() }
                if (scanSocket === localSocket) {
                    scanSocket = null
                }
                // Only clear UI if no newer scan has started
                if (scanGeneration.get() == myGen && !scanning.get()) {
                    onPeersUpdated(emptyList())
                }
            }
        }

        // Thread 2: Send fast initial burst pings (0ms & 250ms) then periodic pings
        pool.execute {
            var pingSocket: DatagramSocket? = null
            try {
                pingSocket = DatagramSocket().apply { broadcast = true }
                val pingBytes = """{"app":"$APP_MAGIC","type":"ping"}""".toByteArray(Charsets.UTF_8)
                var burstDone = false
                while (scanning.get() && scanGeneration.get() == myGen) {
                    for (addr in getBroadcastAddresses()) {
                        runCatching {
                            pingSocket.send(DatagramPacket(pingBytes, pingBytes.size, addr, PING_PORT))
                        }
                    }
                    try {
                        if (!burstDone) {
                            burstDone = true
                            Thread.sleep(250L)
                        } else {
                            Thread.sleep(PING_INTERVAL_MS)
                        }
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { pingSocket?.close() }
            }
        }
    }

    fun stopScanning() {
        if (!scanning.compareAndSet(true, false)) return
        scanGeneration.incrementAndGet()
        runCatching { scanSocket?.close() }
        scanSocket = null
        runCatching { scanExecutor?.shutdownNow() }
        scanExecutor = null
        if (!advertising.get()) releaseMulticastLock()
    }

    suspend fun sendInvite(
        peer: NearbyPeer,
        payload: ConnectionPayload,
        manifest: TransferManifest? = null
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val url = "https://${peer.ip}:${peer.invitePort}/invite"
                val jsonBody = if (manifest != null) {
                    JSONObject().apply {
                        put("payload", JSONObject(payload.toJson()))
                        put("manifest", JSONObject(manifest.toJson()))
                    }.toString()
                } else {
                    payload.toJson()
                }
                val body = jsonBody.toRequestBody("application/json; charset=utf-8".toMediaType())
                val req = Request.Builder().url(url).post(body).build()
                val client = buildInviteClient(peer.fingerprint)
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        error("Could not invite ${peer.alias} (HTTP ${resp.code})")
                    }
                }
            }
        }

    suspend fun sendCancel(peer: NearbyPeer, token: String) = withContext(Dispatchers.IO) {
        runCatching {
            val url = "https://${peer.ip}:${peer.invitePort}/cancel"
            val json = JSONObject().put("token", token).toString()
            val body = json.toRequestBody("application/json; charset=utf-8".toMediaType())
            val req = Request.Builder().url(url).post(body).build()
            buildInviteClient(peer.fingerprint).newCall(req).execute().close()
        }
    }

    fun stopAll() {
        stopAdvertising()
        stopScanning()
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream()
        var prevWasCr = false
        var any = false
        while (true) {
            val b = input.read()
            if (b == -1) return if (any) baos.toString("ISO-8859-1") else null
            any = true
            if (b == '\n'.code) {
                val bytes = baos.toByteArray()
                val len = if (prevWasCr && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, Charsets.ISO_8859_1)
            }
            prevWasCr = (b == '\r'.code)
            baos.write(b)
        }
    }

    private fun readExactBytes(input: BufferedInputStream, length: Int): ByteArray? {
        val buf = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(buf, offset, length - offset)
            if (read <= 0) return null
            offset += read
        }
        return buf
    }

    private fun getBroadcastAddresses(): List<InetAddress> {
        val result = linkedSetOf<InetAddress>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (ifaceAddr in iface.interfaceAddresses) {
                    val broadcast = ifaceAddr.broadcast
                    if (broadcast is Inet4Address && !broadcast.isLoopbackAddress) {
                        result.add(broadcast)
                    }
                }
            }
        }
        runCatching { result.add(InetAddress.getByName("255.255.255.255")) }
        return result.toList()
    }

    private fun acquireMulticastLock() {
        runCatching {
            if (multicastLock?.isHeld == true) return
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val lock = wm.createMulticastLock("DuckSend:DiscoveryLock")
            lock.setReferenceCounted(false)
            lock.acquire()
            multicastLock = lock
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        multicastLock = null
    }
}
