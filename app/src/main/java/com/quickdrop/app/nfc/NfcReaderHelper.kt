package com.quickdrop.app.nfc

import android.app.Activity
import android.content.ComponentName
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.cardemulation.CardEmulation
import android.nfc.tech.IsoDep
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import com.quickdrop.app.model.ConnectionPayload
import java.io.ByteArrayOutputStream

/**
 * High-speed, multi-tap reusable NFC manager for Android 7-15+:
 *  - Receiver mode: uses EXTRA_READER_PRESENCE_CHECK_DELAY (50ms) + FLAG_READER_NO_PLATFORM_SOUNDS
 *    for instant tag dispatch without system chime blocking, and releases IsoDep immediately
 *    for unlimited consecutive taps.
 *  - Sender mode: sets foreground preferred HCE service (CardEmulation.setPreferredService)
 *    and disables RF polling on Android 15+ to prevent RF collision.
 */
class NfcReaderHelper(private val activity: Activity) {

    companion object {
        private const val SAME_TOKEN_COOLDOWN_MS = 1200L
    }

    private val nfcAdapter: NfcAdapter? = NfcAdapter.getDefaultAdapter(activity)
    private val cardEmulation: CardEmulation? = nfcAdapter?.let {
        runCatching { CardEmulation.getInstance(it) }.getOrNull()
    }
    private val hceComponent = ComponentName(activity, QuickDropHceService::class.java)

    @Volatile
    private var lastToken: String? = null

    @Volatile
    private var lastTokenTimeMs: Long = 0L

    val isNfcSupported: Boolean
        get() = nfcAdapter != null

    val isNfcEnabled: Boolean
        get() = nfcAdapter?.isEnabled == true

    /**
     * Puts this phone into low-latency NFC Reader Mode (Receiver).
     */
    fun startReading(onPayloadReceived: (ConnectionPayload) -> Unit) {
        val adapter = nfcAdapter ?: return
        if (!adapter.isEnabled) return

        runCatching { cardEmulation?.unsetPreferredService(activity) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            runCatching { adapter.resetDiscoveryTechnology(activity) }
        }

        val flags = NfcAdapter.FLAG_READER_NFC_A or
            NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK or
            NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS

        val extras = Bundle().apply {
            putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, 50)
        }

        runCatching {
            adapter.enableReaderMode(
                activity,
                { tag: Tag ->
                    val payload = readPayloadFromTag(tag)
                    if (payload != null) {
                        val now = SystemClock.elapsedRealtime()
                        val isDuplicateBounce =
                            payload.token == lastToken && (now - lastTokenTimeMs) < SAME_TOKEN_COOLDOWN_MS
                        if (!isDuplicateBounce) {
                            lastToken = payload.token
                            lastTokenTimeMs = now
                            activity.runOnUiThread {
                                onPayloadReceived(payload)
                            }
                        }
                    }
                },
                flags,
                extras
            )
        }
    }

    /**
     * Puts this phone into foreground HCE Card Mode (Sender).
     */
    fun startSenderHceMode() {
        val adapter = nfcAdapter ?: return
        if (!adapter.isEnabled) return

        runCatching { adapter.disableReaderMode(activity) }
        runCatching { cardEmulation?.setPreferredService(activity, hceComponent) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            runCatching {
                adapter.setDiscoveryTechnology(
                    activity,
                    NfcAdapter.FLAG_READER_DISABLE,
                    NfcAdapter.FLAG_LISTEN_KEEP
                )
            }
        }
    }

    /**
     * Resets duplicate-token cooldown and re-arms NFC Reader Mode cleanly
     * (fixes Android NFC stacks that mute the tag after Decline / Cancel until app restart).
     */
    fun rearmReader(onPayloadReceived: (ConnectionPayload) -> Unit) {
        lastToken = null
        lastTokenTimeMs = 0L
        runCatching { nfcAdapter?.disableReaderMode(activity) }
        startReading(onPayloadReceived)
    }

    /**
     * Stops both Reader Mode and foreground HCE priority.
     */
    fun stopAll() {
        runCatching { nfcAdapter?.disableReaderMode(activity) }
        runCatching { cardEmulation?.unsetPreferredService(activity) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            runCatching { nfcAdapter?.resetDiscoveryTechnology(activity) }
        }
    }

    private fun readPayloadFromTag(tag: Tag): ConnectionPayload? {
        val isoDep = IsoDep.get(tag) ?: return null
        return try {
            isoDep.connect()
            // Short timeout so any hand slip recovers immediately for the next tap
            isoDep.timeout = 1500

            // 1. Send standard ISO 7816-4 SELECT AID
            val aid = QuickDropHceService.AID_BYTES
            val selectCmd = byteArrayOf(
                0x00, 0xA4.toByte(), 0x04, 0x00, aid.size.toByte()
            ) + aid + byteArrayOf(0x00)

            val selectResp = isoDep.transceive(selectCmd)
            if (!isSuccess(selectResp)) return null

            val buffer = ByteArrayOutputStream()

            if (selectResp.size > 3 && (selectResp[0] == 0x00.toByte() || selectResp[0] == 0x01.toByte())) {
                val hasMore = selectResp[0] == 0x01.toByte()
                buffer.write(selectResp, 1, selectResp.size - 3)
                if (hasMore) {
                    readRemainingChunks(isoDep, buffer, startIndex = 1, hasFlagByte = true)
                }
            } else {
                readRemainingChunks(isoDep, buffer, startIndex = 0, hasFlagByte = false)
            }

            val rawStr = buffer.toByteArray().toString(Charsets.UTF_8)
            val jsonStart = rawStr.indexOf('{')
            if (jsonStart < 0) return null
            ConnectionPayload.fromJson(rawStr.substring(jsonStart))
        } catch (_: Exception) {
            null
        } finally {
            // Release NFC hardware immediately before UI callback so next tap is ready right away
            runCatching { isoDep.close() }
        }
    }

    private fun readRemainingChunks(
        isoDep: IsoDep,
        buffer: ByteArrayOutputStream,
        startIndex: Int,
        hasFlagByte: Boolean
    ) {
        for (chunkIndex in startIndex..32) {
            val getCmd = byteArrayOf(
                QuickDropHceService.CLA_CUSTOM,
                QuickDropHceService.INS_GET_CHUNK,
                chunkIndex.toByte(),
                0x00
            )
            val resp = isoDep.transceive(getCmd)
            if (!isSuccess(resp)) break

            if (hasFlagByte) {
                if (resp.size < 3) break
                val more = resp[0] == 0x01.toByte()
                val dataLen = resp.size - 3
                if (dataLen > 0) buffer.write(resp, 1, dataLen)
                if (!more) break
            } else {
                val dataLen = resp.size - 2
                if (dataLen <= 0) break
                buffer.write(resp, 0, dataLen)
                if (dataLen < QuickDropHceService.CHUNK_SIZE) break
            }
        }
    }

    private fun isSuccess(resp: ByteArray): Boolean {
        return resp.size >= 2 &&
            resp[resp.size - 2] == 0x90.toByte() &&
            resp[resp.size - 1] == 0x00.toByte()
    }
}
