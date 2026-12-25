package com.quickdrop.app.network

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import com.quickdrop.app.model.RemoteFileItem
import com.quickdrop.app.model.SelectedFile
import com.quickdrop.app.model.TransferManifest
import com.quickdrop.app.model.TransferProgress
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * High-throughput pure-Kotlin HTTP/1.1 streaming server (zero external dependencies).
 *
 * Performance optimizations:
 *  - TCP_NODELAY + 512 KB SO_SNDBUF TCP window
 *  - 256 KB streaming buffer (16x larger than NanoHTTPD's 16 KB buffer)
 *  - HTTP/1.1 Keep-Alive connection reuse + multi-threaded concurrent downloads
 *  - WifiLock (WIFI_MODE_FULL_LOW_LATENCY) to prevent Wi-Fi radio power throttling
 */
class FileTransferServer(
    private val context: Context,
    private val port: Int,
    private val token: String,
    private val deviceName: String,
    private val files: List<SelectedFile>,
    private val onProgress: (TransferProgress) -> Unit,
    private val onCompleted: () -> Unit,
    private val onAborted: () -> Unit = {}
) {
    companion object {
        private const val COPY_BUFFER_SIZE = 256 * 1024
        private const val SOCKET_BUFFER_SIZE = 512 * 1024
    }

    private val fileMap: Map<String, SelectedFile> = files.associateBy { it.id }
    private val totalBytes: Long = files.sumOf { it.size.coerceAtLeast(0L) }
    private val totalSentBytes = AtomicLong(0L)
    private val lastEmitMs = AtomicLong(0L)
    private val running = AtomicBoolean(false)

    @Volatile
    private var transferStartMs: Long = 0L

    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null
    private var wifiLock: WifiManager.WifiLock? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return

        acquireWifiLock()
        val ss = TlsHelper.createServerSocket(port, SOCKET_BUFFER_SIZE)
        serverSocket = ss
        val pool = Executors.newCachedThreadPool()
        executor = pool

        pool.execute {
            while (running.get() && !ss.isClosed) {
                try {
                    val client = ss.accept()
                    pool.execute { handleClient(client) }
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }
    }

    /** Clears transfer counters so a re-download after an aborted attempt starts from 0. */
    fun resetProgress() {
        totalSentBytes.set(0L)
        lastEmitMs.set(0L)
        transferStartMs = 0L
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { executor?.shutdownNow() }
        executor = null
        releaseWifiLock()
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            socket.sendBufferSize = SOCKET_BUFFER_SIZE
            socket.receiveBufferSize = SOCKET_BUFFER_SIZE
            socket.soTimeout = 30_000
            (socket as? javax.net.ssl.SSLSocket)?.startHandshake()

            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.ISO_8859_1), 8192)
            val out = BufferedOutputStream(socket.getOutputStream(), COPY_BUFFER_SIZE)

            while (running.get() && !socket.isClosed) {
                val requestLine = reader.readLine() ?: break
                if (requestLine.isBlank()) continue

                // Read HTTP headers
                var closeConnection = false
                while (true) {
                    val header = reader.readLine() ?: break
                    if (header.isEmpty()) break
                    if (header.equals("Connection: close", ignoreCase = true)) {
                        closeConnection = true
                    }
                }

                val parts = requestLine.split(" ")
                if (parts.size < 2) break
                val method = parts[0]
                val fullTarget = parts[1]

                val qIdx = fullTarget.indexOf('?')
                val path = if (qIdx >= 0) fullTarget.substring(0, qIdx) else fullTarget
                val query = if (qIdx >= 0) fullTarget.substring(qIdx + 1) else ""
                val reqToken = parseQueryParam(query, "token")

                if (reqToken != token) {
                    writeSimpleResponse(out, "403 Forbidden", "text/plain", "Invalid token", closeConnection)
                    if (closeConnection) break else continue
                }

                when {
                    path == "/manifest" && method == "GET" -> {
                        if (transferStartMs == 0L) {
                            transferStartMs = SystemClock.elapsedRealtime()
                            totalSentBytes.set(0L)
                        }
                        val manifest = TransferManifest(
                            deviceName = deviceName,
                            totalSize = totalBytes,
                            files = files.map {
                                RemoteFileItem(it.id, it.name, it.size, it.mimeType)
                            }
                        )
                        writeSimpleResponse(out, "200 OK", "application/json", manifest.toJson(), closeConnection)
                    }

                    path.startsWith("/download/") && method == "GET" -> {
                        val id = path.removePrefix("/download/")
                        val keepAlive = streamFile(id, out, closeConnection)
                        if (!keepAlive) break
                    }

                    path == "/ack" && method == "POST" -> {
                        writeSimpleResponse(out, "200 OK", "text/plain", "OK", closeConnection)
                        onCompleted()
                    }

                    else -> {
                        writeSimpleResponse(out, "404 Not Found", "text/plain", "Not Found", closeConnection)
                    }
                }

                if (closeConnection) break
            }
        } catch (_: Exception) {
            // Client disconnected or timeout
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun streamFile(id: String, out: OutputStream, closeConnection: Boolean): Boolean {
        val file = fileMap[id]
        if (file == null) {
            writeSimpleResponse(out, "404 Not Found", "text/plain", "File not found", closeConnection)
            return !closeConnection
        }

        val rawStream = context.contentResolver.openInputStream(file.uri)
        if (rawStream == null) {
            writeSimpleResponse(out, "500 Internal Server Error", "text/plain", "Cannot open file", closeConnection)
            return !closeConnection
        }

        if (transferStartMs == 0L) {
            transferStartMs = SystemClock.elapsedRealtime()
        }
        val fileIndex = files.indexOfFirst { it.id == id } + 1
        val hasKnownLength = file.size > 0L
        val keepAlive = hasKnownLength && !closeConnection

        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: ${file.mimeType.ifBlank { "application/octet-stream" }}\r\n")
            if (hasKnownLength) {
                append("Content-Length: ${file.size}\r\n")
            }
            append("Connection: ${if (keepAlive) "keep-alive" else "close"}\r\n")
            append("\r\n")
        }
        out.write(headers.toByteArray(Charsets.ISO_8859_1))

        val buffer = ByteArray(COPY_BUFFER_SIZE)
        try {
        BufferedInputStream(rawStream, COPY_BUFFER_SIZE).use { input ->
            var read: Int
            while (input.read(buffer).also { read = it } != -1) {
                out.write(buffer, 0, read)
                val sent = totalSentBytes.addAndGet(read.toLong())
                val now = SystemClock.elapsedRealtime()
                val prev = lastEmitMs.get()
                if (now - prev >= 100L && lastEmitMs.compareAndSet(prev, now)) {
                    val elapsedSec = ((now - transferStartMs).coerceAtLeast(1L)) / 1000.0
                    onProgress(
                        TransferProgress(
                            currentFileName = file.name,
                            currentFileIndex = fileIndex,
                            totalFiles = files.size,
                            bytesTransferred = sent,
                            totalBytes = totalBytes,
                            bytesPerSecond = (sent / elapsedSec).toLong()
                        )
                    )
                }
            }
        }
        out.flush()
        } catch (e: java.io.IOException) {
            // Receiver disconnected mid-transfer
            if (running.get()) onAborted()
            return false
        }
        return keepAlive
    }

    private fun writeSimpleResponse(
        out: OutputStream,
        status: String,
        contentType: String,
        body: String,
        closeConnection: Boolean
    ) {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 $status\r\n")
            append("Content-Type: $contentType; charset=utf-8\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            append("Connection: ${if (closeConnection) "close" else "keep-alive"}\r\n")
            append("\r\n")
        }
        out.write(headers.toByteArray(Charsets.ISO_8859_1))
        out.write(bodyBytes)
        out.flush()
    }

    private fun parseQueryParam(query: String, key: String): String? {
        if (query.isEmpty()) return null
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0 && pair.substring(0, eq) == key) {
                return pair.substring(eq + 1)
            }
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun acquireWifiLock() {
        runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            val lock = wm.createWifiLock(mode, "DuckSend:SenderLock")
            lock.setReferenceCounted(false)
            lock.acquire()
            wifiLock = lock
        }
    }

    private fun releaseWifiLock() {
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        wifiLock = null
    }
}
