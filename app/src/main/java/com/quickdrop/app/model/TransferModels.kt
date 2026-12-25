package com.quickdrop.app.model

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

enum class TransferMode {
    LAN,
    HOTSPOT
}

/**
 * Compact connection payload encoded in both QR Code and NFC HCE.
 */
data class ConnectionPayload(
    val version: Int = 1,
    val mode: TransferMode,
    val host: String,
    val port: Int,
    val token: String,
    val deviceName: String,
    val fileCount: Int,
    val totalSize: Long,
    val ssid: String? = null,
    val password: String? = null,
    val wpa3: Boolean = false,
    val tls: Boolean = true,
    val fingerprint: String? = null
) {
    fun toJson(): String {
        val obj = JSONObject()
        obj.put("v", version)
        obj.put("m", mode.name)
        obj.put("h", host)
        obj.put("p", port)
        obj.put("t", token)
        obj.put("d", deviceName)
        obj.put("c", fileCount)
        obj.put("s", totalSize)
        if (!ssid.isNullOrEmpty()) obj.put("ssid", ssid)
        if (!password.isNullOrEmpty()) obj.put("pass", password)
        if (wpa3) obj.put("w3", true)
        if (tls) obj.put("tls", true)
        if (!fingerprint.isNullOrEmpty()) obj.put("fp", fingerprint)
        return obj.toString()
    }

    companion object {
        fun fromJson(raw: String): ConnectionPayload? {
            return try {
                val obj = JSONObject(raw.trim())
                if (!obj.has("h") || !obj.has("p") || !obj.has("t")) return null
                val modeStr = obj.optString("m", TransferMode.LAN.name)
                val mode = runCatching { TransferMode.valueOf(modeStr) }.getOrDefault(TransferMode.LAN)
                ConnectionPayload(
                    version = obj.optInt("v", 1),
                    mode = mode,
                    host = obj.getString("h"),
                    port = obj.getInt("p"),
                    token = obj.getString("t"),
                    deviceName = obj.optString("d", "Android Device"),
                    fileCount = obj.optInt("c", 1),
                    totalSize = obj.optLong("s", 0L),
                    ssid = obj.optString("ssid").takeIf { it.isNotEmpty() },
                    password = obj.optString("pass").takeIf { it.isNotEmpty() },
                    wpa3 = obj.optBoolean("w3", false),
                    tls = obj.optBoolean("tls", true),
                    fingerprint = obj.optString("fp").takeIf { it.isNotEmpty() }
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}

data class SelectedFile(
    val id: String,
    val uri: Uri,
    val name: String,
    val size: Long,
    val mimeType: String
)

data class RemoteFileItem(
    val id: String,
    val name: String,
    val size: Long,
    val mimeType: String
)

data class TransferManifest(
    val deviceName: String,
    val totalSize: Long,
    val files: List<RemoteFileItem>
) {
    fun toJson(): String {
        val obj = JSONObject()
        obj.put("deviceName", deviceName)
        obj.put("totalSize", totalSize)
        val arr = JSONArray()
        files.forEach { f ->
            arr.put(
                JSONObject().apply {
                    put("id", f.id)
                    put("name", f.name)
                    put("size", f.size)
                    put("mimeType", f.mimeType)
                }
            )
        }
        obj.put("files", arr)
        return obj.toString()
    }

    companion object {
        fun fromJson(raw: String): TransferManifest {
            val obj = JSONObject(raw)
            val arr = obj.getJSONArray("files")
            val items = buildList {
                for (i in 0 until arr.length()) {
                    val f = arr.getJSONObject(i)
                    add(
                        RemoteFileItem(
                            id = f.getString("id"),
                            name = f.getString("name"),
                            size = f.getLong("size"),
                            mimeType = f.optString("mimeType", "application/octet-stream")
                        )
                    )
                }
            }
            return TransferManifest(
                deviceName = obj.optString("deviceName", "Android Device"),
                totalSize = obj.optLong("totalSize", items.sumOf { it.size }),
                files = items
            )
        }
    }
}

data class TransferProgress(
    val currentFileName: String = "",
    val currentFileIndex: Int = 0,
    val totalFiles: Int = 0,
    val bytesTransferred: Long = 0L,
    val totalBytes: Long = 0L,
    val bytesPerSecond: Long = 0L
) {
    val fraction: Float
        get() = if (totalBytes > 0L) (bytesTransferred.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

fun formatFileSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format("%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format("%.1f MB", mb)
    val gb = mb / 1024.0
    return String.format("%.2f GB", gb)
}
