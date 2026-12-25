package com.quickdrop.app.nfc

import android.nfc.cardemulation.HostApduService
import android.os.Bundle

/**
 * Shared in-memory holder storing the active Sender's JSON payload for NFC HCE.
 */
object NfcSessionHolder {
    @Volatile
    var activePayloadBytes: ByteArray? = null

    fun setPayload(json: String) {
        activePayloadBytes = json.toByteArray(Charsets.UTF_8)
    }

    fun clear() {
        activePayloadBytes = null
    }
}

/**
 * NFC Host-based Card Emulation (HCE) service.
 *
 * Classic APDU protocol:
 *  - SELECT AID:  00 A4 04 00 0A F0515549434B44524F50  -> 90 00 (if active) / 6A 82 (if idle)
 *  - GET CHUNK:   80 CA <chunkIndex> 00                -> <up to 200 bytes> + 90 00
 *                 (empty data + 90 00 signals end-of-payload)
 */
class QuickDropHceService : HostApduService() {

    companion object {
        // AID: F0 + ASCII("QUICKDROP")
        val AID_BYTES = byteArrayOf(
            0xF0.toByte(), 0x51, 0x55, 0x49, 0x43, 0x4B, 0x44, 0x52, 0x4F, 0x50
        )
        val SELECT_APDU_HEADER = byteArrayOf(0x00, 0xA4.toByte(), 0x04, 0x00)
        const val CLA_CUSTOM: Byte = 0x80.toByte()
        const val INS_GET_CHUNK: Byte = 0xCA.toByte()
        // 240 bytes fits almost every QuickDrop payload in a single GET CHUNK APDU
        const val CHUNK_SIZE = 240

        val SW_OK = byteArrayOf(0x90.toByte(), 0x00)
        val SW_NOT_FOUND = byteArrayOf(0x6A, 0x82.toByte())
        val SW_UNKNOWN_CMD = byteArrayOf(0x6D, 0x00)
    }

    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray {
        if (commandApdu == null || commandApdu.size < 4) return SW_UNKNOWN_CMD

        // 1. Handle SELECT AID
        if (isSelectAid(commandApdu)) {
            return if (NfcSessionHolder.activePayloadBytes != null) SW_OK else SW_NOT_FOUND
        }

        // 2. Handle GET CHUNK: 80 CA <chunkIndex> 00
        if (commandApdu[0] == CLA_CUSTOM && commandApdu[1] == INS_GET_CHUNK) {
            val payload = NfcSessionHolder.activePayloadBytes ?: return SW_NOT_FOUND
            val chunkIndex = commandApdu[2].toInt() and 0xFF
            val start = chunkIndex * CHUNK_SIZE
            if (start >= payload.size) {
                return SW_OK // End of payload
            }
            val end = (start + CHUNK_SIZE).coerceAtMost(payload.size)
            val slice = payload.copyOfRange(start, end)
            return slice + SW_OK
        }

        return SW_UNKNOWN_CMD
    }

    override fun onDeactivated(reason: Int) {
        // Connection ended (phones moved apart)
    }

    private fun isSelectAid(apdu: ByteArray): Boolean {
        if (apdu.size < 5 + AID_BYTES.size) return false
        for (i in 0..3) {
            if (apdu[i] != SELECT_APDU_HEADER[i]) return false
        }
        val aidLen = apdu[4].toInt() and 0xFF
        if (aidLen != AID_BYTES.size) return false
        for (i in AID_BYTES.indices) {
            if (apdu[5 + i] != AID_BYTES[i]) return false
        }
        return true
    }
}
