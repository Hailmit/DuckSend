package com.quickdrop.app.network

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import com.quickdrop.app.model.ConnectionPayload
import com.quickdrop.app.model.TransferManifest
import com.quickdrop.app.model.TransferProgress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.SocketFactory

/**
 * High-speed Receiver HTTP client streaming directly into Download/DuckSend
 * via MediaStore.Downloads.
 *
 * Performance optimizations:
 *  - Custom SocketFactory tuning TCP_NODELAY + 512 KB SO_RCVBUF
 *  - 256 KB buffered I/O copy directly to MediaStore.Downloads
 *  - Up to 3 parallel download streams for multi-file batches (e.g. many photos)
 *  - WifiLock (WIFI_MODE_FULL_LOW_LATENCY) during active transfer
 */
class FileTransferClient(private val context: Context) {

    companion object {
        private const val COPY_BUFFER_SIZE = 256 * 1024
        private const val SOCKET_BUFFER_SIZE = 512 * 1024
        private const val MAX_PARALLEL_FILES = 3
    }

    private val baseClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(MAX_PARALLEL_FILES + 2, 30, TimeUnit.SECONDS))
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    private fun buildClient(boundNetwork: Network?, expectedFingerprint: String?): OkHttpClient {
        val (sslFactory, trustManager) = TlsHelper.createClientTls(expectedFingerprint)
        val baseFactory = boundNetwork?.socketFactory ?: SocketFactory.getDefault()
        val connectTimeoutSec = if (boundNetwork != null) 10L else 4L
        return baseClient.newBuilder()
            .socketFactory(HighThroughputSocketFactory(baseFactory, SOCKET_BUFFER_SIZE))
            .sslSocketFactory(sslFactory, trustManager)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(connectTimeoutSec, TimeUnit.SECONDS)
            .build()
    }

    suspend fun fetchManifest(
        payload: ConnectionPayload,
        boundNetwork: Network? = null
    ): TransferManifest = withContext(Dispatchers.IO) {
        val client = buildClient(boundNetwork, payload.fingerprint)
        val url = "https://${payload.host}:${payload.port}/manifest?token=${payload.token}"
        val req = Request.Builder().url(url).get().build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Unable to reach sender (HTTP ${resp.code})")
            }
            val body = resp.body?.string() ?: throw IOException("Empty manifest response")
            TransferManifest.fromJson(body)
        }
    }

    suspend fun downloadAllFiles(
        payload: ConnectionPayload,
        manifest: TransferManifest,
        boundNetwork: Network? = null,
        onProgress: (TransferProgress) -> Unit
    ): List<String> = withContext(Dispatchers.IO) {
        val wifiLock = acquireWifiLock()
        try {
            val client = buildClient(boundNetwork, payload.fingerprint)
            val totalBytes = manifest.totalSize.coerceAtLeast(1L)
            val totalDownloaded = AtomicLong(0L)
            val completedCount = AtomicInteger(0)
            val lastEmitMs = AtomicLong(0L)
            val startMs = SystemClock.elapsedRealtime()
            val semaphore = Semaphore(MAX_PARALLEL_FILES)

            val savedNames = coroutineScope {
                manifest.files.map { fileItem ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            val url =
                                "https://${payload.host}:${payload.port}/download/${fileItem.id}?token=${payload.token}"
                            val req = Request.Builder().url(url).get().build()

                            client.newCall(req).execute().use { resp ->
                                if (!resp.isSuccessful) {
                                    throw IOException("Failed to download ${fileItem.name} (HTTP ${resp.code})")
                                }
                                val inputStream = resp.body?.byteStream()
                                    ?: throw IOException("Empty stream for ${fileItem.name}")

                                val buffer = ByteArray(COPY_BUFFER_SIZE)
                                val savedName = saveStreamToDownloads(
                                    fileName = fileItem.name,
                                    mimeType = fileItem.mimeType
                                ) { rawOut ->
                                    val bufferedOut = BufferedOutputStream(rawOut, COPY_BUFFER_SIZE)
                                    var read: Int
                                    while (inputStream.read(buffer).also { read = it } != -1) {
                                        bufferedOut.write(buffer, 0, read)
                                        val downloaded = totalDownloaded.addAndGet(read.toLong())

                                        val now = SystemClock.elapsedRealtime()
                                        val prev = lastEmitMs.get()
                                        if (now - prev >= 100L && lastEmitMs.compareAndSet(prev, now)) {
                                            val elapsedSec = ((now - startMs).coerceAtLeast(1L)) / 1000.0
                                            onProgress(
                                                TransferProgress(
                                                    currentFileName = fileItem.name,
                                                    currentFileIndex = (completedCount.get() + 1)
                                                        .coerceAtMost(manifest.files.size),
                                                    totalFiles = manifest.files.size,
                                                    bytesTransferred = downloaded,
                                                    totalBytes = totalBytes,
                                                    bytesPerSecond = (downloaded / elapsedSec).toLong()
                                                )
                                            )
                                        }
                                    }
                                    bufferedOut.flush()
                                }
                                completedCount.incrementAndGet()
                                savedName
                            }
                        }
                    }
                }.awaitAll()
            }

            // Emit final 100% progress
            val elapsedSec = ((SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)) / 1000.0
            val finalBytes = totalDownloaded.get()
            onProgress(
                TransferProgress(
                    currentFileName = manifest.files.lastOrNull()?.name.orEmpty(),
                    currentFileIndex = manifest.files.size,
                    totalFiles = manifest.files.size,
                    bytesTransferred = finalBytes,
                    totalBytes = totalBytes,
                    bytesPerSecond = (finalBytes / elapsedSec).toLong()
                )
            )

            // Notify sender that all files finished
            runCatching {
                val ackUrl = "https://${payload.host}:${payload.port}/ack?token=${payload.token}"
                val ackReq = Request.Builder().url(ackUrl).post(ByteArray(0).toRequestBody()).build()
                client.newCall(ackReq).execute().close()
            }

            savedNames
        } finally {
            runCatching { if (wifiLock?.isHeld == true) wifiLock.release() }
        }
    }

    private fun saveStreamToDownloads(
        fileName: String,
        mimeType: String,
        writer: (java.io.OutputStream) -> Unit
    ): String {
        val safeName = fileName
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .trim()
            .ifBlank { "file_${System.currentTimeMillis()}" }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val contentValues = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType.ifBlank { "application/octet-stream" })
                put(
                    MediaStore.Downloads.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DOWNLOADS}/DuckSend"
                )
                put(MediaStore.Downloads.IS_PENDING, 1)
            }

            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, contentValues)
                ?: throw IOException("Could not create file in Download/DuckSend")

            try {
                resolver.openOutputStream(uri)?.use { out ->
                    writer(out)
                } ?: throw IOException("Could not open output stream")

                val doneValues = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                resolver.update(uri, doneValues, null, null)
                return safeName
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
        } else {
            // Android 7-9 (API 24-28): write directly to public Download/DuckSend
            @Suppress("DEPRECATION")
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val targetDir = File(downloadsDir, "DuckSend").apply { if (!exists()) mkdirs() }
            val destFile = resolveUniqueFile(targetDir, safeName)

            try {
                FileOutputStream(destFile).use { out ->
                    writer(out)
                }
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(destFile.absolutePath),
                    arrayOf(mimeType.ifBlank { "application/octet-stream" }),
                    null
                )
                return destFile.name
            } catch (e: Exception) {
                runCatching { destFile.delete() }
                throw e
            }
        }
    }

    private fun resolveUniqueFile(dir: File, desiredName: String): File {
        var candidate = File(dir, desiredName)
        if (!candidate.exists()) return candidate
        val dot = desiredName.lastIndexOf('.')
        val base = if (dot > 0) desiredName.substring(0, dot) else desiredName
        val ext = if (dot > 0) desiredName.substring(dot) else ""
        var counter = 1
        while (candidate.exists()) {
            candidate = File(dir, "$base ($counter)$ext")
            counter++
        }
        return candidate
    }

    @Suppress("DEPRECATION")
    private fun acquireWifiLock(): WifiManager.WifiLock? {
        return runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            val lock = wm.createWifiLock(mode, "DuckSend:ReceiverLock")
            lock.setReferenceCounted(false)
            lock.acquire()
            lock
        }.getOrNull()
    }

    private class HighThroughputSocketFactory(
        private val delegate: SocketFactory,
        private val bufferSize: Int
    ) : SocketFactory() {
        private fun tune(socket: Socket): Socket = socket.apply {
            runCatching {
                tcpNoDelay = true
                receiveBufferSize = bufferSize
                sendBufferSize = bufferSize
            }
        }

        override fun createSocket(): Socket = tune(delegate.createSocket())
        override fun createSocket(host: String?, port: Int): Socket = tune(delegate.createSocket(host, port))
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            tune(delegate.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: InetAddress?, port: Int): Socket = tune(delegate.createSocket(host, port))
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            tune(delegate.createSocket(address, port, localAddress, localPort))
    }
}
