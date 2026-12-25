package com.quickdrop.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.quickdrop.app.model.ConnectionPayload
import com.quickdrop.app.model.DeviceAlias
import com.quickdrop.app.model.RemoteFileItem
import com.quickdrop.app.model.SelectedFile
import com.quickdrop.app.model.TransferManifest
import com.quickdrop.app.model.TransferMode
import com.quickdrop.app.model.TransferProgress
import com.quickdrop.app.network.FileTransferClient
import com.quickdrop.app.network.FileTransferServer
import com.quickdrop.app.network.HotspotSession
import com.quickdrop.app.network.NearbyDiscoveryManager
import com.quickdrop.app.network.NearbyPeer
import com.quickdrop.app.network.NetworkHelper
import com.quickdrop.app.network.TlsHelper
import com.quickdrop.app.network.TransferService
import com.quickdrop.app.nfc.NfcSessionHolder
import com.quickdrop.app.qr.QrCodeGenerator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.SecureRandom
import java.util.UUID

sealed interface SendStatus {
    data object Idle : SendStatus
    data class Starting(val isHotspot: Boolean = false) : SendStatus
    data object NeedsHotspotPermission : SendStatus
    data class Ready(
        val payload: ConnectionPayload,
        val qrBitmap: Bitmap?
    ) : SendStatus
    data class Sending(
        val payload: ConnectionPayload,
        val qrBitmap: Bitmap?,
        val progress: TransferProgress
    ) : SendStatus
    data class Completed(val fileCount: Int) : SendStatus
    data class Error(val message: String) : SendStatus
}

data class SendUiState(
    val selectedFiles: List<SelectedFile> = emptyList(),
    val preferredMode: TransferMode = TransferMode.LAN,
    val status: SendStatus = SendStatus.Idle
)

sealed interface ReceiveStatus {
    data object Scanning : ReceiveStatus
    data class Connecting(val message: String) : ReceiveStatus
    data class Confirming(
        val payload: ConnectionPayload,
        val manifest: TransferManifest
    ) : ReceiveStatus
    data class Downloading(
        val manifest: TransferManifest,
        val progress: TransferProgress
    ) : ReceiveStatus
    data class Completed(
        val savedFiles: List<String>,
        val senderName: String
    ) : ReceiveStatus
    data class Error(val message: String) : ReceiveStatus
    data class HotspotFallback(
        val payload: ConnectionPayload,
        val reason: String
    ) : ReceiveStatus
}

data class ReceiveUiState(
    val status: ReceiveStatus = ReceiveStatus.Scanning
)

class QuickDropViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val networkHelper = NetworkHelper(appContext)
    private val transferClient = FileTransferClient(appContext)
    private val nearbyDiscovery = NearbyDiscoveryManager(appContext)
    private val deviceId = DeviceAlias.getDeviceId(appContext)

    private val _deviceAlias = MutableStateFlow(DeviceAlias.getAlias(appContext))
    val deviceAlias: StateFlow<String> = _deviceAlias.asStateFlow()

    private val _nearbyPeers = MutableStateFlow<List<NearbyPeer>>(emptyList())
    val nearbyPeers: StateFlow<List<NearbyPeer>> = _nearbyPeers.asStateFlow()

    private val _invitingPeerId = MutableStateFlow<String?>(null)
    val invitingPeerId: StateFlow<String?> = _invitingPeerId.asStateFlow()

    private val _inviteFeedback = MutableStateFlow<String?>(null)
    val inviteFeedback: StateFlow<String?> = _inviteFeedback.asStateFlow()

    private val _sendState = MutableStateFlow(SendUiState())
    val sendState: StateFlow<SendUiState> = _sendState.asStateFlow()

    private val _receiveState = MutableStateFlow(ReceiveUiState())
    val receiveState: StateFlow<ReceiveUiState> = _receiveState.asStateFlow()

    private var activeServer: FileTransferServer? = null
    private var activeHotspot: HotspotSession? = null
    private var activeSendToken: String? = null
    private val invitedPeers = mutableListOf<NearbyPeer>()

    private var activeReceiverNetwork: Network? = null
    private var disconnectReceiverNetwork: (() -> Unit)? = null
    private var pendingPayload: ConnectionPayload? = null
    private var pendingManifest: TransferManifest? = null
    private var connectJob: Job? = null
    private var sendSessionJob: Job? = null
    private var watchdogJob: Job? = null
    private var feedbackJob: Job? = null

    @Volatile
    private var lastProgressMs: Long = 0L

    @Volatile
    private var readyIdleSinceMs: Long = 0L

    private val sessionRandom = SecureRandom()

    private fun generateSessionCode(): String {
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        return buildString(8) {
            repeat(8) { append(chars[sessionRandom.nextInt(chars.length)]) }
        }
    }

    // -------------------- DEVICE ALIAS & NEARBY DISCOVERY --------------------

    fun shuffleAlias() {
        _deviceAlias.value = DeviceAlias.randomizeAlias(appContext)
    }

    /**
     * Runs BOTH LAN advertising (so this device can receive invites on ANY tab)
     * and LAN scanning (so this device immediately sees other QuickDrop devices).
     */
    fun startNearbyDiscovery(onIncomingInvite: () -> Unit) {
        nearbyDiscovery.startAdvertising(
            deviceId = deviceId,
            aliasProvider = { _deviceAlias.value },
            onInviteReceived = { payload, inlineManifest ->
                viewModelScope.launch {
                    val currentStatus = _receiveState.value.status
                    val isDuplicate = pendingPayload?.token == payload.token &&
                        (currentStatus is ReceiveStatus.Connecting || currentStatus is ReceiveStatus.Confirming)
                    // Replace stale Confirming/Error/Completed/Scanning state with the newest invite
                    if (currentStatus !is ReceiveStatus.Downloading && !isDuplicate) {
                        onIncomingInvite()
                        onPayloadDiscovered(
                            payload = payload,
                            allowReplace = true,
                            preloadedManifest = inlineManifest
                        )
                    }
                }
            },
            onCancelReceived = { cancelledToken ->
                viewModelScope.launch {
                    val currentStatus = _receiveState.value.status
                    val matchesPending = pendingPayload?.token == cancelledToken
                    if (matchesPending &&
                        (currentStatus is ReceiveStatus.Confirming || currentStatus is ReceiveStatus.Connecting)
                    ) {
                        declineOrResetReceive()
                    }
                }
            }
        )
        nearbyDiscovery.startScanning(
            selfDeviceId = deviceId,
            onPeersUpdated = { peers ->
                _nearbyPeers.value = peers
            }
        )
    }

    fun pauseNearbyDiscovery() {
        nearbyDiscovery.stopAll()
        _nearbyPeers.value = emptyList()
    }

    fun inviteNearbyPeer(peer: NearbyPeer) {
        val readyStatus = _sendState.value.status as? SendStatus.Ready ?: return
        if (_invitingPeerId.value != null) return

        readyIdleSinceMs = SystemClock.elapsedRealtime()
        val files = _sendState.value.selectedFiles
        // Only embed inline manifest for <= 50 files to stay well below /invite size cap;
        // larger batches automatically fetch the full list via GET /manifest (no file count limit).
        val inlineManifest = if (files.size <= 50) {
            TransferManifest(
                deviceName = readyStatus.payload.deviceName,
                totalSize = readyStatus.payload.totalSize,
                files = files.map { RemoteFileItem(it.id, it.name, it.size, it.mimeType) }
            )
        } else {
            null
        }

        viewModelScope.launch {
            _invitingPeerId.value = peer.id
            _inviteFeedback.value = null
            val result = nearbyDiscovery.sendInvite(peer, readyStatus.payload, inlineManifest)
            if (result.isSuccess) {
                if (invitedPeers.none { it.id == peer.id }) {
                    invitedPeers.add(peer)
                }
            } else {
                showInviteFeedback("Could not reach ${peer.alias}. Try again or scan QR.")
            }
            _invitingPeerId.value = null
        }
    }

    private fun showInviteFeedback(message: String) {
        _inviteFeedback.value = message
        feedbackJob?.cancel()
        feedbackJob = viewModelScope.launch {
            kotlinx.coroutines.delay(4500L)
            if (_inviteFeedback.value == message) _inviteFeedback.value = null
        }
    }

    // -------------------- SENDER ACTIONS --------------------

    fun onFilesSelected(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val resolved = withContext(Dispatchers.IO) {
                uris.mapIndexed { idx, uri -> resolveFileMeta(idx, uri) }
            }
            stopSendingSession()
            _sendState.update {
                it.copy(selectedFiles = resolved, status = SendStatus.Idle)
            }
            // Smart Auto Mode: automatically picks Wi-Fi LAN if connected, else Offline Hotspot
            startSendingSession(forceMode = null)
        }
    }

    fun setTransferMode(mode: TransferMode) {
        _sendState.update { it.copy(preferredMode = mode) }
        if (_sendState.value.selectedFiles.isNotEmpty()) {
            startSendingSession(forceMode = mode)
        }
    }

    /**
     * Starts a sharing session.
     * When [forceMode] is null (Smart Auto Mode): uses Wi-Fi LAN if connected to Wi-Fi,
     * otherwise automatically falls back to Offline Hotspot.
     */
    fun startSendingSession(forceMode: TransferMode? = null) {
        val files = _sendState.value.selectedFiles
        if (files.isEmpty()) return

        // Cancel any in-flight start so two sessions never run concurrently
        sendSessionJob?.cancel()
        sendSessionJob = viewModelScope.launch {
            stopSendingSession()
            _sendState.update { it.copy(status = SendStatus.Starting(isHotspot = forceMode == TransferMode.HOTSPOT)) }

            try {
                val port = withContext(Dispatchers.IO) { networkHelper.findFreePort() }
                val token = generateSessionCode()
                val deviceName = _deviceAlias.value

                val lanIp = if (forceMode != TransferMode.HOTSPOT) {
                    withContext(Dispatchers.IO) { networkHelper.getWifiLanIpAddress() }
                } else {
                    null
                }

                // Decide mode automatically if forceMode == null
                val targetMode = when {
                    forceMode != null -> forceMode
                    lanIp != null -> TransferMode.LAN
                    else -> TransferMode.HOTSPOT
                }

                var hostIp: String? = null
                var ssid: String? = null
                var password: String? = null
                var isWpa3Only = false
                var actualMode = targetMode

                if (targetMode == TransferMode.LAN) {
                    if (lanIp == null) {
                        _sendState.update {
                            it.copy(
                                preferredMode = TransferMode.LAN,
                                status = SendStatus.Error(
                                    "Not connected to Wi-Fi. Connect to Wi-Fi or use Offline Hotspot."
                                )
                            )
                        }
                        return@launch
                    }
                    hostIp = lanIp
                    actualMode = TransferMode.LAN
                    _sendState.update { it.copy(preferredMode = TransferMode.LAN) }
                } else {
                    _sendState.update {
                        it.copy(
                            preferredMode = TransferMode.HOTSPOT,
                            status = SendStatus.Starting(isHotspot = true)
                        )
                    }
                    val hotspotResult = networkHelper.startLocalHotspot()
                    val session = hotspotResult.getOrElse { err ->
                        if (err is SecurityException) {
                            _sendState.update { it.copy(status = SendStatus.NeedsHotspotPermission) }
                        } else {
                            _sendState.update {
                                it.copy(status = SendStatus.Error(err.message ?: "Unable to start offline hotspot"))
                            }
                        }
                        return@launch
                    }
                    activeHotspot = session
                    hostIp = session.hostIp
                    ssid = session.ssid
                    password = session.password
                    isWpa3Only = session.isWpa3Only
                    actualMode = TransferMode.HOTSPOT
                }

                val payload = ConnectionPayload(
                    mode = actualMode,
                    host = hostIp,
                    port = port,
                    token = token,
                    deviceName = deviceName,
                    fileCount = files.size,
                    totalSize = files.sumOf { it.size },
                    ssid = ssid,
                    password = password,
                    wpa3 = isWpa3Only,
                    tls = true,
                    fingerprint = TlsHelper.fingerprint
                )

                val qrBitmap = withContext(Dispatchers.Default) {
                    QrCodeGenerator.generate(payload.toJson())
                }

                val server = FileTransferServer(
                    context = appContext,
                    port = port,
                    token = token,
                    deviceName = deviceName,
                    files = files,
                    onProgress = { progress ->
                        lastProgressMs = SystemClock.elapsedRealtime()
                        _sendState.update {
                            // Ignore stale progress from a cancelled/finished session
                            if (it.status is SendStatus.Ready || it.status is SendStatus.Sending) {
                                it.copy(
                                    status = SendStatus.Sending(
                                        payload = payload,
                                        qrBitmap = qrBitmap,
                                        progress = progress
                                    )
                                )
                            } else it
                        }
                    },
                    onCompleted = {
                        _sendState.update {
                            if (it.status is SendStatus.Ready || it.status is SendStatus.Sending) {
                                it.copy(status = SendStatus.Completed(files.size))
                            } else it
                        }
                        // Shut down server / hotspot shortly after completion
                        viewModelScope.launch {
                            kotlinx.coroutines.delay(1500L)
                            if (_sendState.value.status is SendStatus.Completed) {
                                stopSendingSession()
                            }
                        }
                    },
                    onAborted = {
                        viewModelScope.launch { revertSendingToReady() }
                    }
                )
                server.start()
                activeServer = server
                activeSendToken = token
                invitedPeers.clear()

                // Keep the sender alive in the background (large transfers)
                runCatching {
                    androidx.core.content.ContextCompat.startForegroundService(
                        appContext,
                        android.content.Intent(appContext, TransferService::class.java)
                    )
                }

                // Watchdog:
                // 1. If receiver vanishes mid-transfer (no bytes for 12s), revert Sending -> Ready.
                // 2. If Ready sits idle for 5 minutes, auto-expire to save battery & close Hotspot/Service.
                val nowMs = SystemClock.elapsedRealtime()
                lastProgressMs = nowMs
                readyIdleSinceMs = nowMs
                watchdogJob?.cancel()
                watchdogJob = viewModelScope.launch {
                    while (true) {
                        kotlinx.coroutines.delay(2000L)
                        val st = _sendState.value.status
                        val now = SystemClock.elapsedRealtime()
                        if (st is SendStatus.Sending && now - lastProgressMs > 12_000L) {
                            revertSendingToReady()
                        } else if (st is SendStatus.Ready && now - readyIdleSinceMs > 300_000L) {
                            stopSendingSession()
                            _sendState.update {
                                it.copy(status = SendStatus.Error("Session expired after 5 minutes of inactivity."))
                            }
                            break
                        }
                    }
                }

                // Publish payload to NFC HCE so tapping backs works immediately
                NfcSessionHolder.setPayload(payload.toJson())

                _sendState.update {
                    it.copy(status = SendStatus.Ready(payload = payload, qrBitmap = qrBitmap))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                stopSendingSession()
                _sendState.update {
                    it.copy(status = SendStatus.Error(e.message ?: "Failed to start sharing session"))
                }
            }
        }
    }

    fun stopSendingSession() {
        val tokenToCancel = activeSendToken
        val peersToNotify = invitedPeers.toList()
        activeSendToken = null
        invitedPeers.clear()

        if (!tokenToCancel.isNullOrBlank() && peersToNotify.isNotEmpty()) {
            viewModelScope.launch {
                peersToNotify.forEach { peer ->
                    nearbyDiscovery.sendCancel(peer, tokenToCancel)
                }
            }
        }

        watchdogJob?.cancel()
        watchdogJob = null
        runCatching {
            appContext.stopService(android.content.Intent(appContext, TransferService::class.java))
        }
        NfcSessionHolder.clear()
        runCatching { activeServer?.stop() }
        activeServer = null
        activeHotspot?.close()
        activeHotspot = null
    }

    /** Receiver dropped mid-transfer: go back to Ready so the QR / NFC can be reused. */
    private fun revertSendingToReady() {
        activeServer?.resetProgress()
        readyIdleSinceMs = SystemClock.elapsedRealtime()
        _sendState.update { s ->
            val st = s.status
            if (st is SendStatus.Sending) {
                s.copy(status = SendStatus.Ready(payload = st.payload, qrBitmap = st.qrBitmap))
            } else s
        }
    }

    fun connectManually(addressInput: String, codeInput: String): String? {
        val trimmed = addressInput.trim().removePrefix("http://").removePrefix("https://")
        val parts = trimmed.split(":")
        if (parts.size != 2) return "Enter address as IP:Port (e.g. 192.168.1.50:51234)"
        val host = parts[0].trim()
        val port = parts[1].trim().toIntOrNull()
        val code = codeInput.trim().uppercase()
        if (host.isEmpty() || port == null || port !in 1..65535) return "Invalid IP or port"
        if (code.isEmpty()) return "Enter the session code shown on the sender"

        val payload = ConnectionPayload(
            mode = TransferMode.LAN,
            host = host,
            port = port,
            token = code,
            deviceName = host,
            fileCount = 1,
            totalSize = 0L
        )
        onPayloadDiscovered(payload, allowReplace = true)
        return null
    }

    fun resetSend() {
        stopSendingSession()
        _sendState.update { it.copy(selectedFiles = emptyList(), status = SendStatus.Idle) }
    }

    // -------------------- RECEIVER ACTIONS --------------------

    fun onPayloadDiscovered(
        payload: ConnectionPayload,
        allowReplace: Boolean = false,
        preloadedManifest: TransferManifest? = null
    ) {
        val current = _receiveState.value.status
        if (current is ReceiveStatus.Downloading) return

        // CRITICAL: Ignore duplicate reads of the SAME session token (e.g. NFC double-trigger)
        // so we never cancel an in-flight Hotspot WifiNetworkSpecifier connection!
        if (pendingPayload?.token == payload.token &&
            (current is ReceiveStatus.Connecting || current is ReceiveStatus.Confirming)
        ) {
            return
        }

        if (!allowReplace && current !is ReceiveStatus.Scanning) return

        connectJob?.cancel()
        connectJob = viewModelScope.launch {
            cleanupReceiverConnection()
            pendingPayload = payload

            // Zero-RTT fast path: 1-tap LAN invite already carries the manifest inline!
            if (preloadedManifest != null && payload.mode == TransferMode.LAN) {
                pendingManifest = preloadedManifest
                _receiveState.update {
                    it.copy(status = ReceiveStatus.Confirming(payload = payload, manifest = preloadedManifest))
                }
                return@launch
            }

            try {
                var effectivePayload = payload

                if (payload.mode == TransferMode.HOTSPOT &&
                    !payload.ssid.isNullOrBlank() &&
                    !payload.password.isNullOrBlank()
                ) {
                    _receiveState.update {
                        it.copy(status = ReceiveStatus.Connecting("Joining offline Wi-Fi (${payload.ssid})..."))
                    }
                    val connResult = networkHelper.connectToHotspot(
                        ssid = payload.ssid,
                        password = payload.password,
                        fallbackHost = payload.host,
                        port = payload.port,
                        isWpa3Only = payload.wpa3
                    )
                    val conn = connResult.getOrElse { err ->
                        _receiveState.update {
                            it.copy(
                                status = ReceiveStatus.HotspotFallback(
                                    payload = payload,
                                    reason = err.message ?: "Unable to join offline hotspot"
                                )
                            )
                        }
                        return@launch
                    }
                    activeReceiverNetwork = conn.network
                    disconnectReceiverNetwork = conn.disconnect

                    _receiveState.update {
                        it.copy(status = ReceiveStatus.Connecting("Connected, loading file list..."))
                    }
                    // Brief settle delay so Android SoftAP routing/ARP table is ready after DHCP
                    kotlinx.coroutines.delay(250L)

                    // Prefer the real DHCP/Gateway IP discovered from the Hotspot network
                    val gwIp = conn.gatewayIp
                    val manifest = if (!gwIp.isNullOrBlank() && gwIp != payload.host) {
                        val gwPayload = payload.copy(host = gwIp)
                        runCatching {
                            transferClient.fetchManifest(gwPayload, activeReceiverNetwork)
                        }.map { m ->
                            effectivePayload = gwPayload
                            m
                        }.getOrElse {
                            transferClient.fetchManifest(payload, activeReceiverNetwork)
                        }
                    } else {
                        transferClient.fetchManifest(payload, activeReceiverNetwork)
                    }

                    pendingPayload = effectivePayload
                    pendingManifest = manifest
                    _receiveState.update {
                        it.copy(status = ReceiveStatus.Confirming(payload = effectivePayload, manifest = manifest))
                    }
                    return@launch
                } else {
                    if (withContext(Dispatchers.IO) { networkHelper.getWifiLanIpAddress() } == null) {
                        cleanupReceiverConnection()
                        _receiveState.update {
                            it.copy(
                                status = ReceiveStatus.Error(
                                    "You're not connected to Wi-Fi. Join the sender's Wi-Fi or ask the sender to switch to Offline Hotspot."
                                )
                            )
                        }
                        return@launch
                    }
                    _receiveState.update {
                        it.copy(status = ReceiveStatus.Connecting("Connecting to ${payload.deviceName}..."))
                    }
                }

                val manifest = transferClient.fetchManifest(effectivePayload, activeReceiverNetwork)
                pendingPayload = effectivePayload
                pendingManifest = manifest
                _receiveState.update {
                    it.copy(status = ReceiveStatus.Confirming(payload = effectivePayload, manifest = manifest))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                cleanupReceiverConnection()
                val friendlyMessage = if (payload.mode == TransferMode.LAN) {
                    "Could not reach ${payload.deviceName}. Make sure both devices are on the same Wi-Fi, or switch sender to Offline Hotspot."
                } else {
                    e.message ?: "Unable to connect to sender."
                }
                _receiveState.update {
                    it.copy(status = ReceiveStatus.Error(friendlyMessage))
                }
            }
        }
    }

    fun acceptIncomingTransfer() {
        val payload = pendingPayload ?: return
        val manifest = pendingManifest ?: return

        viewModelScope.launch {
            _receiveState.update {
                it.copy(
                    status = ReceiveStatus.Downloading(
                        manifest = manifest,
                        progress = TransferProgress(
                            totalFiles = manifest.files.size,
                            totalBytes = manifest.totalSize
                        )
                    )
                )
            }

            try {
                val saved = transferClient.downloadAllFiles(
                    payload = payload,
                    manifest = manifest,
                    boundNetwork = activeReceiverNetwork,
                    onProgress = { progress ->
                        _receiveState.update {
                            it.copy(
                                status = ReceiveStatus.Downloading(
                                    manifest = manifest,
                                    progress = progress
                                )
                            )
                        }
                    }
                )
                cleanupReceiverConnection()
                _receiveState.update {
                    it.copy(
                        status = ReceiveStatus.Completed(
                            savedFiles = saved,
                            senderName = manifest.deviceName
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                cleanupReceiverConnection()
                _receiveState.update {
                    it.copy(status = ReceiveStatus.Error(e.message ?: "Transfer failed"))
                }
            }
        }
    }

    fun declineOrResetReceive() {
        connectJob?.cancel()
        connectJob = null
        cleanupReceiverConnection()
        _receiveState.update { it.copy(status = ReceiveStatus.Scanning) }
    }

    private fun cleanupReceiverConnection() {
        disconnectReceiverNetwork?.invoke()
        disconnectReceiverNetwork = null
        activeReceiverNetwork = null
        pendingPayload = null
        pendingManifest = null
    }

    private fun resolveFileMeta(index: Int, uri: Uri): SelectedFile {
        var name = "file_${index + 1}"
        var size = 0L
        val mime = appContext.contentResolver.getType(uri) ?: "application/octet-stream"

        appContext.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (cursor.moveToFirst()) {
                if (nameIdx >= 0) name = cursor.getString(nameIdx) ?: name
                if (sizeIdx >= 0) size = cursor.getLong(sizeIdx)
            }
        }

        return SelectedFile(
            id = "f$index",
            uri = uri,
            name = name,
            size = size,
            mimeType = mime
        )
    }

    override fun onCleared() {
        super.onCleared()
        nearbyDiscovery.stopAll()
        stopSendingSession()
        cleanupReceiverConnection()
    }
}
