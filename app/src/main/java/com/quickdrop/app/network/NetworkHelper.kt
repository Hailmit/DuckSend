package com.quickdrop.app.network

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import kotlin.coroutines.resume

data class HotspotSession(
    val ssid: String,
    val password: String,
    val hostIp: String,
    val isWpa3Only: Boolean = false,
    private val onClose: () -> Unit
) {
    fun close() {
        runCatching { onClose() }
    }
}

private data class RawHotspotInfo(
    val ssid: String,
    val password: String,
    val isWpa3Only: Boolean,
    val onClose: () -> Unit
)

data class HotspotConnection(
    val network: Network?,
    val gatewayIp: String?,
    val disconnect: () -> Unit
)

class NetworkHelper(private val context: Context) {

    private val wifiManager =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    fun findFreePort(): Int {
        return ServerSocket(0).use { it.localPort }
    }

    /**
     * Returns the device's current Wi-Fi LAN IPv4 address, or null if not connected to Wi-Fi.
     */
    fun getWifiLanIpAddress(): String? {
        val activeNetwork = connectivityManager.activeNetwork
        val caps = activeNetwork?.let { connectivityManager.getNetworkCapabilities(it) }
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
            val linkProps = connectivityManager.getLinkProperties(activeNetwork)
            val ip = linkProps?.linkAddresses
                ?.map { it.address }
                ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                ?.hostAddress
            if (!ip.isNullOrBlank()) return ip
        }
        return findInterfaceIpv4(preferredPrefixes = listOf("wlan", "eth"))
    }

    /**
     * Starts an Android Local-Only Hotspot (Android 8.0+ / API 26+).
     * Waits briefly for the AP interface to receive its actual IPv4 address.
     */
    @SuppressLint("MissingPermission")
    suspend fun startLocalHotspot(): Result<HotspotSession> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return Result.failure(
                UnsupportedOperationException(
                    "Android 7 does not support automatic offline hotspot. Connect to the same Wi-Fi or turn on Portable Hotspot manually."
                )
            )
        }
        val existingLanIp = getWifiLanIpAddress()
        val rawResult = startLocalHotspotApi26()
        val raw = rawResult.getOrElse { return Result.failure(it) }

        // Poll every 50ms (up to 2s) for the newly created AP interface to get its IPv4
        var resolvedIp: String? = null
        withContext(Dispatchers.IO) {
            for (attempt in 0 until 40) {
                resolvedIp = findHotspotIp(excludeIp = existingLanIp)
                if (resolvedIp != null) break
                delay(50L)
            }
        }
        val hostIp = resolvedIp ?: "192.168.43.1"
        return Result.success(
            HotspotSession(
                ssid = raw.ssid,
                password = raw.password,
                hostIp = hostIp,
                isWpa3Only = raw.isWpa3Only,
                onClose = raw.onClose
            )
        )
    }

    @RequiresApi(Build.VERSION_CODES.O)
    @SuppressLint("MissingPermission")
    private suspend fun startLocalHotspotApi26(): Result<RawHotspotInfo> =
        suspendCancellableCoroutine { cont ->
            try {
                wifiManager.startLocalOnlyHotspot(
                    object : WifiManager.LocalOnlyHotspotCallback() {
                        override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                            val (ssid, pass, isWpa3Only) = extractCredentials(reservation)
                            if (ssid.isNullOrBlank() || pass.isNullOrBlank()) {
                                reservation.close()
                                if (cont.isActive) {
                                    cont.resume(
                                        Result.failure(
                                            IllegalStateException("Could not read Hotspot credentials")
                                        )
                                    )
                                }
                                return
                            }
                            if (cont.isActive) {
                                cont.resume(
                                    Result.success(
                                        RawHotspotInfo(ssid, pass, isWpa3Only) { reservation.close() }
                                    )
                                )
                            } else {
                                reservation.close()
                            }
                        }

                        override fun onStopped() = Unit

                        override fun onFailed(reason: Int) {
                            val msg = when (reason) {
                                ERROR_NO_CHANNEL -> "No Wi-Fi channel available"
                                ERROR_TETHERING_DISALLOWED -> "Hotspot is restricted on this device"
                                ERROR_INCOMPATIBLE_MODE -> "Turn off your existing mobile hotspot and try again"
                                else -> "Unable to start offline hotspot (code $reason)"
                            }
                            if (cont.isActive) {
                                cont.resume(Result.failure(IllegalStateException(msg)))
                            }
                        }
                    },
                    Handler(Looper.getMainLooper())
                )
            } catch (e: SecurityException) {
                if (cont.isActive) {
                    cont.resume(
                        Result.failure(SecurityException("Nearby Wi-Fi / Location permission required for offline hotspot", e))
                    )
                }
            } catch (e: Exception) {
                if (cont.isActive) cont.resume(Result.failure(e))
            }
        }

    fun isWifiEnabled(): Boolean = runCatching { wifiManager.isWifiEnabled }.getOrDefault(true)

    /**
     * Connects the Receiver to the Sender's Hotspot and discovers the exact Gateway IP.
     */
    suspend fun connectToHotspot(
        ssid: String,
        password: String,
        fallbackHost: String,
        port: Int,
        isWpa3Only: Boolean = false,
        timeoutMs: Long = 30_000L
    ): Result<HotspotConnection> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !isWifiEnabled()) {
            return Result.failure(
                IllegalStateException("Wi-Fi is turned off. Turn on Wi-Fi and tap Retry.")
            )
        }

        // Quick 180ms check ONLY if currently on Wi-Fi (avoids wasting 1.6s when on 4G/offline)
        val onWifi = connectivityManager.activeNetwork
            ?.let { connectivityManager.getNetworkCapabilities(it) }
            ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        if (onWifi) {
            val alreadyConnectedGateway = withContext(Dispatchers.IO) {
                detectAlreadyConnectedHost(fallbackHost, port, timeoutMs = 180)
            }
            if (alreadyConnectedGateway != null) {
                return Result.success(
                    HotspotConnection(
                        network = null,
                        gatewayIp = alreadyConnectedGateway,
                        disconnect = {}
                    )
                )
            }
        }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            connectToHotspotApi29(ssid, password, isWpa3Only, timeoutMs)
        } else {
            connectToHotspotLegacy(ssid, password, fallbackHost, port, timeoutMs)
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private suspend fun connectToHotspotApi29(
        ssid: String,
        password: String,
        isWpa3Only: Boolean,
        timeoutMs: Long
    ): Result<HotspotConnection> {
        val result = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<Result<HotspotConnection>> { cont ->
                val specifierBuilder = WifiNetworkSpecifier.Builder().setSsid(ssid)
                if (isWpa3Only) {
                    specifierBuilder.setWpa3Passphrase(password)
                } else {
                    specifierBuilder.setWpa2Passphrase(password)
                }
                val specifier = specifierBuilder.build()

                val request = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .setNetworkSpecifier(specifier)
                    .build()

                val callback = object : ConnectivityManager.NetworkCallback() {
                    private var delivered = false

                    private fun deliverIfReady(network: Network, linkProps: LinkProperties?) {
                        if (delivered || !cont.isActive) return
                        val hasIpv4 = linkProps?.linkAddresses?.any {
                            it.address is Inet4Address && !it.address.isLoopbackAddress
                        } == true
                        if (!hasIpv4) return

                        delivered = true
                        val gatewayIp = extractGatewayIp(linkProps)
                        // Bind process so Android routes sockets through this hotspot instead of 4G/5G
                        runCatching { connectivityManager.bindProcessToNetwork(network) }
                        val disconnect: () -> Unit = {
                            runCatching { connectivityManager.bindProcessToNetwork(null) }
                            runCatching { connectivityManager.unregisterNetworkCallback(this) }
                        }
                        cont.resume(
                            Result.success(
                                HotspotConnection(
                                    network = network,
                                    gatewayIp = gatewayIp,
                                    disconnect = disconnect
                                )
                            )
                        )
                    }

                    override fun onAvailable(network: Network) {
                        val lp = connectivityManager.getLinkProperties(network)
                        deliverIfReady(network, lp)
                    }

                    override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                        deliverIfReady(network, linkProperties)
                    }

                    override fun onUnavailable() {
                        runCatching { connectivityManager.bindProcessToNetwork(null) }
                        runCatching { connectivityManager.unregisterNetworkCallback(this) }
                        if (cont.isActive) {
                            cont.resume(
                                Result.failure(IllegalStateException("Cancelled or unable to join $ssid"))
                            )
                        }
                    }
                }

                try {
                    connectivityManager.requestNetwork(request, callback)
                } catch (e: Exception) {
                    if (cont.isActive) cont.resume(Result.failure(e))
                }

                cont.invokeOnCancellation {
                    runCatching { connectivityManager.bindProcessToNetwork(null) }
                    runCatching { connectivityManager.unregisterNetworkCallback(callback) }
                }
            }
        }
        return result ?: Result.failure(IllegalStateException("Timed out connecting to $ssid"))
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private suspend fun connectToHotspotLegacy(
        ssid: String,
        password: String,
        fallbackHost: String,
        port: Int,
        timeoutMs: Long
    ): Result<HotspotConnection> {
        return try {
            if (!wifiManager.isWifiEnabled) {
                wifiManager.isWifiEnabled = true
            }
            val config = WifiConfiguration().apply {
                SSID = "\"$ssid\""
                preSharedKey = "\"$password\""
            }
            val netId = wifiManager.addNetwork(config)
            if (netId == -1) {
                return Result.failure(IllegalStateException("Could not add Wi-Fi network $ssid"))
            }
            wifiManager.disconnect()
            wifiManager.enableNetwork(netId, true)
            wifiManager.reconnect()

            // Poll until either the gateway or fallbackHost responds on the sender's HTTP port
            // (avoids "<unknown ssid>" bug on Android 8.1-9 when GPS is turned off)
            val reachableHost: String? = withContext(Dispatchers.IO) {
                withTimeoutOrNull(timeoutMs) {
                    var found: String? = null
                    while (found == null) {
                        found = detectAlreadyConnectedHost(fallbackHost, port, timeoutMs = 250)
                        if (found == null) delay(200L)
                    }
                    found
                }
            }

            if (reachableHost == null) {
                runCatching { wifiManager.removeNetwork(netId) }
                return Result.failure(IllegalStateException("Timed out connecting to Wi-Fi $ssid"))
            }

            val cleanup: () -> Unit = {
                runCatching {
                    wifiManager.disableNetwork(netId)
                    wifiManager.removeNetwork(netId)
                }
            }
            Result.success(
                HotspotConnection(
                    network = null,
                    gatewayIp = reachableHost,
                    disconnect = cleanup
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Checks if the sender's HTTP port is already reachable via the current Wi-Fi gateway or fallback IP.
     */
    private fun detectAlreadyConnectedHost(fallbackHost: String, port: Int, timeoutMs: Int = 250): String? {
        val candidates = linkedSetOf<String>()
        getCurrentWifiGatewayIp()?.let { candidates.add(it) }
        if (fallbackHost.isNotBlank()) candidates.add(fallbackHost)

        for (ip in candidates) {
            if (isTcpPortOpen(ip, port, timeoutMs = timeoutMs)) {
                return ip
            }
        }
        return null
    }

    private fun isTcpPortOpen(host: String, port: Int, timeoutMs: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun getCurrentWifiGatewayIp(): String? {
        // Prefer active Wi-Fi LinkProperties
        val activeNetwork = connectivityManager.activeNetwork
        val caps = activeNetwork?.let { connectivityManager.getNetworkCapabilities(it) }
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
            val lp = connectivityManager.getLinkProperties(activeNetwork)
            extractGatewayIp(lp)?.let { return it }
        }
        // Fallback to WifiManager.dhcpInfo.gateway
        val gw = wifiManager.dhcpInfo?.gateway ?: 0
        if (gw != 0) {
            return "${gw and 0xFF}.${(gw shr 8) and 0xFF}.${(gw shr 16) and 0xFF}.${(gw shr 24) and 0xFF}"
        }
        return null
    }

    private fun extractGatewayIp(linkProps: LinkProperties?): String? {
        if (linkProps == null) return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val dhcp = linkProps.dhcpServerAddress
            if (dhcp is Inet4Address && !dhcp.isAnyLocalAddress && !dhcp.isLoopbackAddress) {
                return dhcp.hostAddress
            }
        }
        val routeGateway = linkProps.routes
            .mapNotNull { it.gateway }
            .firstOrNull { it is Inet4Address && !it.isAnyLocalAddress && !it.isLoopbackAddress }
        if (routeGateway?.hostAddress != null) return routeGateway.hostAddress

        // Fallback: infer .1 gateway from the assigned IPv4 subnet (e.g. 192.168.187.42 -> 192.168.187.1)
        val selfIp = linkProps.linkAddresses
            .map { it.address }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
        if (selfIp != null) {
            val lastDot = selfIp.lastIndexOf('.')
            if (lastDot > 0) return "${selfIp.substring(0, lastDot)}.1"
        }
        return null
    }

    @RequiresApi(Build.VERSION_CODES.O)
    @Suppress("DEPRECATION")
    private fun extractCredentials(reservation: WifiManager.LocalOnlyHotspotReservation): Triple<String?, String?, Boolean> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val config = reservation.softApConfiguration
            val rawSsid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                config.wifiSsid?.bytes?.decodeToString() ?: config.ssid
            } else {
                config.ssid
            }
            val isWpa3Only = config.securityType == android.net.wifi.SoftApConfiguration.SECURITY_TYPE_WPA3_SAE
            Triple(rawSsid?.trim('"'), config.passphrase, isWpa3Only)
        } else {
            val config = reservation.wifiConfiguration
            Triple(config?.SSID?.trim('"'), config?.preSharedKey, false)
        }
    }

    private fun findHotspotIp(excludeIp: String?): String? {
        // 1. Dedicated hotspot interface names (Samsung/Xiaomi/Pixel/OPPO)
        findInterfaceIpv4(
            preferredPrefixes = listOf("swlan", "ap", "softap", "wlan1", "wlan2", "p2p"),
            excludeIp = excludeIp
        )?.let { return it }

        // 2. Any non-excluded wlan interface ending in .1 (typical SoftAP gateway IP)
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ip != excludeIp && ip.endsWith(".1")) return ip
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun findInterfaceIpv4(
        preferredPrefixes: List<String>,
        excludeIp: String? = null
    ): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            for (prefix in preferredPrefixes) {
                for (iface in interfaces) {
                    if (!iface.isUp || iface.isLoopback) continue
                    if (!iface.name.startsWith(prefix, ignoreCase = true)) continue
                    val addr = iface.inetAddresses.toList()
                        .firstOrNull {
                            it is Inet4Address && !it.isLoopbackAddress && it.hostAddress != excludeIp
                        }
                    if (addr?.hostAddress != null) return addr.hostAddress
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }
}
