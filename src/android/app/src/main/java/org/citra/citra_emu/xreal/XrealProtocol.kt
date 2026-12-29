// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.xreal

import java.util.Locale

object XrealProtocol {
    // USB Vendor ID for XREAL (formerly Nreal).
    const val USB_VENDOR_ID = 0x3318

    // XREAL One-series Product IDs (X1 chip, TCP control channel on port 52999).
    const val PID_ONE_PRO_ALT = 0x0435
    const val PID_ONE_PRO = 0x0436
    const val PID_ONE_ALT = 0x0437
    const val PID_ONE = 0x0438
    const val PID_AURA = 0x043A
    const val PID_ONE_S_ALT = 0x043D
    const val PID_ONE_S = 0x043E
    const val PID_ONE_PRO_PLUS = 0x0444

    // XREAL Air-series Product IDs (display-only EDID detection fallback).
    const val PID_AIR = 0x0424
    const val PID_AIR_2_ULTRA = 0x0426
    const val PID_AIR_2 = 0x0428
    const val PID_AIR_2_PRO = 0x0432
    const val PID_XBX_A01 = 0x0440
    const val PID_XBX_A01_PLUS = 0x0442

    // Link-local control endpoints: 169.254.2.1 (NCM) and 169.254.1.1 (ECM-only hosts).
    val CONTROL_HOSTS = listOf("169.254.2.1", "169.254.1.1")
    const val CONTROL_PORT = 52999

    const val FRAME_HEADER_BYTES = 6
    const val MAX_FRAME_BODY_BYTES = 1024 * 1024
    const val MAX_PROTO_FIELD_NUMBER = 0x1FFFFFFFL

    // Control channel message magics (u16 big-endian).
    const val MAGIC_HEARTBEAT = 0x2710
    const val MAGIC_ACTION_EVENT = 0x2712
    const val MAGIC_KEY_STATE_CHANGE = 0x272E
    const val MAGIC_EDID_GET = 0x275E
    const val MAGIC_DP_WORKING_STATE = 0x2766
    const val MAGIC_STEREO_GET = 0x2821
    const val MAGIC_ULTRAWIDE_GET = 0x2825

    private val ONE_FAMILY_PIDS = setOf(
        PID_ONE_PRO_ALT,
        PID_ONE_PRO,
        PID_ONE_ALT,
        PID_ONE,
        PID_AURA,
        PID_ONE_S_ALT,
        PID_ONE_S,
        PID_ONE_PRO_PLUS
    )

    private val AIR_FAMILY_PIDS = setOf(
        PID_AIR,
        PID_AIR_2_ULTRA,
        PID_AIR_2,
        PID_AIR_2_PRO,
        PID_XBX_A01,
        PID_XBX_A01_PLUS
    )

    fun isXrealOneFamilyProductId(productId: Int): Boolean = productId in ONE_FAMILY_PIDS

    fun isXrealUsbDevice(vendorId: Int, productId: Int): Boolean = vendorId == USB_VENDOR_ID &&
        (productId in ONE_FAMILY_PIDS || productId in AIR_FAMILY_PIDS)

    fun isXrealOneFamilyUsbDevice(vendorId: Int, productId: Int): Boolean =
        vendorId == USB_VENDOR_ID && productId in ONE_FAMILY_PIDS

    fun modelName(productId: Int): String = when (productId) {
        PID_ONE_PRO_PLUS -> "XREAL One Pro+"
        PID_ONE_PRO_ALT, PID_ONE_PRO -> "XREAL One Pro"
        PID_ONE_ALT, PID_ONE -> "XREAL One"
        PID_ONE_S_ALT, PID_ONE_S -> "XREAL 1S"
        PID_AURA -> "XREAL Aura"
        PID_AIR -> "XREAL Air"
        PID_AIR_2 -> "XREAL Air 2"
        PID_AIR_2_PRO -> "XREAL Air 2 Pro"
        PID_AIR_2_ULTRA -> "XREAL Air 2 Ultra"
        PID_XBX_A01 -> "XREAL XBX A01"
        PID_XBX_A01_PLUS -> "XREAL XBX A01+"
        else -> "XREAL Glasses"
    }

    fun isXrealDisplayName(text: String?): Boolean {
        if (text.isNullOrEmpty()) return false
        val lowered = text.lowercase(Locale.ROOT)
        if ("xreal" in lowered || "nreal" in lowered) return true
        return containsBoundedToken(lowered, "xrl") || containsBoundedToken(lowered, "nrl")
    }

    fun makeRequestTxId(counter: Int): Int {
        val unsignedCounter = counter.toLong() and 0xFFFFFFFFL
        val seq = ((unsignedCounter % 0x7FFFFFFFL) + 1L).toInt()
        return seq or 0x80000000.toInt()
    }

    fun buildRpcGetRequest(magic: Int, txCounter: Int): ByteArray {
        val txId = makeRequestTxId(txCounter)
        val payloadLen = 6
        return byteArrayOf(
            ((magic ushr 8) and 0xFF).toByte(),
            (magic and 0xFF).toByte(),
            ((payloadLen ushr 24) and 0xFF).toByte(),
            ((payloadLen ushr 16) and 0xFF).toByte(),
            ((payloadLen ushr 8) and 0xFF).toByte(),
            (payloadLen and 0xFF).toByte(),
            ((txId ushr 24) and 0xFF).toByte(),
            ((txId ushr 16) and 0xFF).toByte(),
            ((txId ushr 8) and 0xFF).toByte(),
            (txId and 0xFF).toByte(),
            0x1A.toByte(),
            0x00.toByte()
        )
    }

    data class ControlFrame(val magic: Int, val body: ByteArray) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ControlFrame) return false
            return magic == other.magic && body.contentEquals(other.body)
        }

        override fun hashCode(): Int = 31 * magic + body.contentHashCode()
    }

    data class RpcNumericReply(
        val txId: Int,
        val isReply: Boolean,
        val result: Long,
        val value: Long
    )

    fun parseRpcNumericReply(frame: ControlFrame): RpcNumericReply? {
        val body = frame.body
        if (body.size < 4) return null

        val rawTxId = readBe32(body, 0)
        val isReply = (rawTxId and 0x80000000.toInt()) == 0
        val txId = rawTxId and 0x7FFFFFFF

        var offset = 4
        var innerStart = -1
        var innerEnd = -1

        while (offset < body.size) {
            val keyRes = readVarint(body, offset, body.size) ?: return null
            offset = keyRes.nextOffset
            val rawField = keyRes.value ushr 3
            val wireType = (keyRes.value and 7L).toInt()
            if (rawField !in 1L..MAX_PROTO_FIELD_NUMBER) return null
            val fieldNum = rawField.toInt()

            if (fieldNum == 4 && wireType == 2) {
                val lenRes = readVarint(body, offset, body.size) ?: return null
                offset = lenRes.nextOffset
                val len = lenRes.value
                if (len < 0 || len > body.size - offset) return null
                innerStart = offset
                innerEnd = offset + len.toInt()
                offset = innerEnd
            } else {
                offset = skipProtoField(wireType, body, offset, body.size) ?: return null
            }
        }

        if (innerStart < 0) return null

        var result = 0L
        var value = 0L
        var innerOffset = innerStart
        while (innerOffset < innerEnd) {
            val keyRes = readVarint(body, innerOffset, innerEnd) ?: return null
            innerOffset = keyRes.nextOffset
            val rawField = keyRes.value ushr 3
            val wireType = (keyRes.value and 7L).toInt()
            if (rawField !in 1L..MAX_PROTO_FIELD_NUMBER) return null
            val fieldNum = rawField.toInt()

            when {
                fieldNum == 1 && wireType == 0 -> {
                    val v = readVarint(body, innerOffset, innerEnd) ?: return null
                    result = v.value
                    innerOffset = v.nextOffset
                }

                fieldNum == 2 && wireType == 0 -> {
                    val v = readVarint(body, innerOffset, innerEnd) ?: return null
                    value = v.value
                    innerOffset = v.nextOffset
                }

                else -> {
                    innerOffset = skipProtoField(wireType, body, innerOffset, innerEnd)
                        ?: return null
                }
            }
        }

        return RpcNumericReply(
            txId = txId,
            isReply = isReply,
            result = result,
            value = value
        )
    }

    fun clampReplyValueToInt(value: Long): Int = when {
        value == 0L -> 0
        value < 0L -> Int.MAX_VALUE
        else -> value.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    class ControlFramer(maxBodyBytes: Int = MAX_FRAME_BODY_BYTES) {
        private val maxBodyBytes = maxBodyBytes.coerceIn(0, Int.MAX_VALUE - FRAME_HEADER_BYTES)
        private var buffer = ByteArray(4096)
        private var length = 0
        var droppedBytes: Long = 0L
            private set

        fun feed(chunk: ByteArray, size: Int = chunk.size): List<ControlFrame> {
            val clamped = size.coerceAtMost(chunk.size)
            if (clamped <= 0) return emptyList()
            if (length + clamped > buffer.size) {
                val nextSize = maxOf(length + clamped, buffer.size * 2)
                buffer = buffer.copyOf(nextSize)
            }
            System.arraycopy(chunk, 0, buffer, length, clamped)
            length += clamped

            val out = ArrayList<ControlFrame>()
            var pos = 0
            while (length - pos >= FRAME_HEADER_BYTES) {
                val magic = ((buffer[pos].toInt() and 0xFF) shl 8) or
                    (buffer[pos + 1].toInt() and 0xFF)
                val bodyLen = readBe32Unsigned(buffer, pos + 2)
                if (bodyLen > maxBodyBytes.toLong()) {
                    droppedBytes += (length - pos).toLong()
                    length = 0
                    return out
                }
                val frameBytes = FRAME_HEADER_BYTES + bodyLen.toInt()
                if (length - pos < frameBytes) break
                val body = buffer.copyOfRange(pos + FRAME_HEADER_BYTES, pos + frameBytes)
                out.add(ControlFrame(magic, body))
                pos += frameBytes
            }

            if (pos > 0) {
                val remaining = length - pos
                if (remaining > 0) {
                    System.arraycopy(buffer, pos, buffer, 0, remaining)
                }
                length = remaining
            }
            return out
        }

        fun reset() {
            length = 0
            droppedBytes = 0L
        }
    }

    private data class VarintResult(val value: Long, val nextOffset: Int)

    private fun readVarint(data: ByteArray, start: Int, end: Int): VarintResult? {
        var offset = start
        var shift = 0
        var value = 0L
        while (offset < end && shift < 64) {
            val b = data[offset++].toInt() and 0xFF
            if (shift == 63 && (b and 0xFE) != 0) {
                return null
            }
            value = value or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) {
                return VarintResult(value, offset)
            }
            shift += 7
        }
        return null
    }

    private fun skipProtoField(wireType: Int, data: ByteArray, start: Int, end: Int): Int? =
        when (wireType) {
            0 -> {
                readVarint(data, start, end)?.nextOffset
            }

            1 -> {
                if (end - start >= 8) start + 8 else null
            }

            2 -> {
                val lenRes = readVarint(data, start, end) ?: return null
                val len = lenRes.value
                if (len < 0 || len > end - lenRes.nextOffset) {
                    null
                } else {
                    lenRes.nextOffset + len.toInt()
                }
            }

            5 -> {
                if (end - start >= 4) start + 4 else null
            }

            else -> {
                null
            }
        }

    private fun readBe32(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)

    private fun readBe32Unsigned(data: ByteArray, offset: Int): Long =
        readBe32(data, offset).toLong() and 0xFFFFFFFFL

    private fun containsBoundedToken(lowered: String, token: String): Boolean {
        var pos = 0
        while (true) {
            val idx = lowered.indexOf(token, pos)
            if (idx < 0) return false
            val leftOk = idx == 0 || !lowered[idx - 1].isLetterOrDigit()
            val end = idx + token.length
            val rightOk = end >= lowered.length || !lowered[end].isLetterOrDigit()
            if (leftOk && rightOk) return true
            pos = idx + 1
        }
    }
}
