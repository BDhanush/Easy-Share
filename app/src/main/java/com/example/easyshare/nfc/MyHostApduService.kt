package com.example.easyshare.nfc

import android.net.Uri
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import android.util.Log

/**
 * Emulates an NFC Forum Type 4 Tag that holds a single NDEF URI record.
 * Another phone that reads it opens the link in its browser.
 *
 * Command flow follows the NFC Forum Type 4 Tag spec (Appendix E, mapping version 2.0):
 * SELECT NDEF app -> SELECT CC file -> READ CC -> SELECT NDEF file -> READ NLEN -> READ data.
 */
class MyHostApduService : HostApduService() {

    companion object {
        private const val TAG = "HostApduService"

        /**
         * The link that is shared. Set while the NFC screen is visible, null otherwise.
         * Kept static because the system, not the app, binds and creates this service.
         */
        @Volatile
        var sharedLink: String? = null

        // SELECT by name, AID D2760000850101 (NDEF Tag Application)
        private val SELECT_NDEF_APP = byteArrayOf(
            0x00, 0xA4.toByte(), 0x04, 0x00, 0x07,
            0xD2.toByte(), 0x76, 0x00, 0x00, 0x85.toByte(), 0x01, 0x01,
        )

        private val CC_FILE_ID = byteArrayOf(0xE1.toByte(), 0x03)
        private val NDEF_FILE_ID = byteArrayOf(0xE1.toByte(), 0x04)

        private const val INS_SELECT: Byte = 0xA4.toByte()
        private const val INS_READ_BINARY: Byte = 0xB0.toByte()

        private val CC_FILE = byteArrayOf(
            0x00, 0x0F, // CCLEN: 15 bytes
            0x20, // Mapping version 2.0
            0x00, 0xFF.toByte(), // MLe: max R-APDU data size
            0x00, 0xFF.toByte(), // MLc: max C-APDU data size
            0x04, // T: NDEF File Control TLV
            0x06, // L
            0xE1.toByte(), 0x04, // NDEF file ID
            0x7F, 0xFF.toByte(), // Max NDEF file size
            0x00, // Read access: granted
            0xFF.toByte(), // Write access: none
        )

        private val SW_OK = byteArrayOf(0x90.toByte(), 0x00)
        private val SW_FILE_NOT_FOUND = byteArrayOf(0x6A, 0x82.toByte())
        private val SW_WRONG_PARAMS = byteArrayOf(0x6B, 0x00)
        private val SW_INS_NOT_SUPPORTED = byteArrayOf(0x6D, 0x00)
    }

    private enum class Selected { NONE, APP, CC, NDEF }

    private var selected = Selected.NONE
    private var ndefFile: ByteArray = ByteArray(0)

    override fun processCommandApdu(commandApdu: ByteArray, extras: Bundle?): ByteArray {
        Log.i(TAG, "processCommandApdu() | incoming: " + commandApdu.toHex())

        if (commandApdu.size < 4) return SW_INS_NOT_SUPPORTED

        val ins = commandApdu[1]
        val p1 = commandApdu[2].toInt() and 0xFF
        val p2 = commandApdu[3].toInt() and 0xFF

        return when (ins) {
            INS_SELECT -> handleSelect(commandApdu, p1)
            INS_READ_BINARY -> handleReadBinary(commandApdu, (p1 shl 8) or p2)
            else -> SW_INS_NOT_SUPPORTED
        }
    }

    private fun handleSelect(apdu: ByteArray, p1: Int): ByteArray {
        // SELECT by AID (some readers omit the trailing Le byte, so compare the prefix)
        if (p1 == 0x04) {
            if (apdu.size >= SELECT_NDEF_APP.size &&
                apdu.copyOfRange(0, SELECT_NDEF_APP.size).contentEquals(SELECT_NDEF_APP)
            ) {
                val link = sharedLink
                if (link.isNullOrBlank()) {
                    selected = Selected.NONE
                    return SW_FILE_NOT_FOUND
                }
                ndefFile = buildNdefFile(link)
                selected = Selected.APP
                return SW_OK
            }
            selected = Selected.NONE
            return SW_FILE_NOT_FOUND
        }

        // SELECT by file ID
        if (p1 == 0x00 && selected != Selected.NONE && apdu.size >= 7) {
            val fileId = apdu.copyOfRange(5, 7)
            return when {
                fileId.contentEquals(CC_FILE_ID) -> { selected = Selected.CC; SW_OK }
                fileId.contentEquals(NDEF_FILE_ID) -> { selected = Selected.NDEF; SW_OK }
                else -> SW_FILE_NOT_FOUND
            }
        }
        return SW_FILE_NOT_FOUND
    }

    private fun handleReadBinary(apdu: ByteArray, offset: Int): ByteArray {
        val file = when (selected) {
            Selected.CC -> CC_FILE
            Selected.NDEF -> ndefFile
            else -> return SW_FILE_NOT_FOUND
        }
        if (offset > file.size) return SW_WRONG_PARAMS

        // Le of 0x00 (or absent) means "up to 256 bytes"
        var le = if (apdu.size >= 5) apdu[4].toInt() and 0xFF else 0
        if (le == 0) le = 256

        val end = minOf(file.size, offset + le)
        return file.copyOfRange(offset, end) + SW_OK
    }

    /** NDEF file contents: 2-byte NLEN followed by the NDEF message. */
    private fun buildNdefFile(link: String): ByteArray {
        val message = NdefMessage(NdefRecord.createUri(Uri.parse(normalizeLink(link)))).toByteArray()
        val nlen = byteArrayOf((message.size shr 8 and 0xFF).toByte(), (message.size and 0xFF).toByte())
        return nlen + message
    }

    private fun normalizeLink(link: String): String {
        val trimmed = link.trim()
        return if (Uri.parse(trimmed).scheme.isNullOrEmpty()) "https://$trimmed" else trimmed
    }

    override fun onDeactivated(reason: Int) {
        Log.i(TAG, "onDeactivated() reason: $reason")
        selected = Selected.NONE
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02X".format(it) }
}
