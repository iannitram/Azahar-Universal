// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.xreal

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XrealProtocolTest {
    @Test
    fun identifiesXrealOneProPlusAndDisplayNames() {
        assertTrue(
            XrealProtocol.isXrealUsbDevice(
                XrealProtocol.USB_VENDOR_ID,
                XrealProtocol.PID_ONE_PRO_PLUS
            )
        )
        assertTrue(
            XrealProtocol.isXrealOneFamilyUsbDevice(
                XrealProtocol.USB_VENDOR_ID,
                XrealProtocol.PID_ONE_PRO_PLUS
            )
        )
        assertTrue(
            XrealProtocol.isXrealOneFamilyUsbDevice(
                XrealProtocol.USB_VENDOR_ID,
                XrealProtocol.PID_ONE_PRO
            )
        )
        assertTrue(
            XrealProtocol.isXrealUsbDevice(
                XrealProtocol.USB_VENDOR_ID,
                XrealProtocol.PID_AIR_2_PRO
            )
        )
        assertFalse(
            XrealProtocol.isXrealOneFamilyUsbDevice(
                XrealProtocol.USB_VENDOR_ID,
                XrealProtocol.PID_AIR_2_PRO
            )
        )
        assertFalse(XrealProtocol.isXrealUsbDevice(0x1234, XrealProtocol.PID_ONE_PRO_PLUS))
        assertEquals("XREAL One Pro+", XrealProtocol.modelName(XrealProtocol.PID_ONE_PRO_PLUS))

        assertTrue(XrealProtocol.isXrealDisplayName("XREAL One Pro+"))
        assertTrue(XrealProtocol.isXrealDisplayName("xreal one pro"))
        assertTrue(XrealProtocol.isXrealDisplayName("Nreal Air"))
        assertTrue(XrealProtocol.isXrealDisplayName("XRL-0444"))
        assertTrue(XrealProtocol.isXrealDisplayName("NRL"))
        assertFalse(XrealProtocol.isXrealDisplayName(null))
        assertFalse(XrealProtocol.isXrealDisplayName("HDMI Screen"))
        assertFalse(XrealProtocol.isXrealDisplayName("curl-display"))
    }

    @Test
    fun buildsAndParsesControlFramesProto3AndEdgeCases() {
        assertEquals(0x80000001.toInt(), XrealProtocol.makeRequestTxId(0))
        assertEquals(0xFFFFFFFF.toInt(), XrealProtocol.makeRequestTxId(0x7FFFFFFE))
        assertEquals(0x80000001.toInt(), XrealProtocol.makeRequestTxId(0x7FFFFFFF))

        val req = XrealProtocol.buildRpcGetRequest(XrealProtocol.MAGIC_STEREO_GET, 0)
        assertArrayEquals(
            byteArrayOf(
                0x28, 0x21,
                0x00, 0x00, 0x00, 0x06,
                0x80.toByte(), 0x00, 0x00, 0x01,
                0x1A, 0x00
            ),
            req
        )

        val stream = byteArrayOf(
            0x28, 0x21, 0x00, 0x00, 0x00, 0x06, 0x00, 0x00, 0x00, 0x01, 0x22, 0x00,
            0x28, 0x21, 0x00, 0x00, 0x00, 0x08, 0x00, 0x00, 0x00, 0x02, 0x22, 0x02, 0x10, 0x01
        )
        val framer = XrealProtocol.ControlFramer()
        assertTrue(framer.feed(stream.copyOfRange(0, 5)).isEmpty())

        val batch1 = framer.feed(stream.copyOfRange(5, 15))
        assertEquals(1, batch1.size)
        val reply2d = XrealProtocol.parseRpcNumericReply(batch1[0])
        assertNotNull(reply2d)
        assertTrue(reply2d!!.isReply)
        assertEquals(1, reply2d.txId)
        assertEquals(0L, reply2d.result)
        assertEquals(0L, reply2d.value)

        val batch2 = framer.feed(stream.copyOfRange(15, stream.size))
        assertEquals(1, batch2.size)
        val reply3d = XrealProtocol.parseRpcNumericReply(batch2[0])
        assertNotNull(reply3d)
        assertEquals(2, reply3d!!.txId)
        assertEquals(0L, reply3d.result)
        assertEquals(1L, reply3d.value)

        val reqFrame = XrealProtocol.ControlFrame(
            XrealProtocol.MAGIC_STEREO_GET,
            byteArrayOf(0x80.toByte(), 0x00, 0x00, 0x01, 0x22, 0x00)
        )
        val parsedReq = XrealProtocol.parseRpcNumericReply(reqFrame)
        assertNotNull(parsedReq)
        assertFalse(parsedReq!!.isReply)

        val rejected = XrealProtocol.ControlFrame(
            XrealProtocol.MAGIC_EDID_GET,
            byteArrayOf(0x00, 0x00, 0x00, 0x03, 0x22, 0x03, 0x08, 0x91.toByte(), 0x4E)
        )
        val parsedRejected = XrealProtocol.parseRpcNumericReply(rejected)
        assertNotNull(parsedRejected)
        assertEquals(10001L, parsedRejected!!.result)

        // Malformed protobufs rejected cleanly.
        assertNull(
            XrealProtocol.parseRpcNumericReply(
                XrealProtocol.ControlFrame(
                    XrealProtocol.MAGIC_STEREO_GET,
                    byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x22, 0x80.toByte())
                )
            )
        )
        assertNull(
            XrealProtocol.parseRpcNumericReply(
                XrealProtocol.ControlFrame(
                    XrealProtocol.MAGIC_STEREO_GET,
                    byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x23)
                )
            )
        )
        assertNull(
            XrealProtocol.parseRpcNumericReply(
                XrealProtocol.ControlFrame(
                    XrealProtocol.MAGIC_STEREO_GET,
                    byteArrayOf(
                        0x00, 0x00, 0x00, 0x01, 0x22, 0x0B, 0x10,
                        0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(),
                        0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(),
                        0x80.toByte(), 0x02
                    )
                )
            )
        )
        assertNull(
            XrealProtocol.parseRpcNumericReply(
                XrealProtocol.ControlFrame(
                    XrealProtocol.MAGIC_STEREO_GET,
                    byteArrayOf(
                        0x00, 0x00, 0x00, 0x01, 0x22, 0x06,
                        0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x10, 0x01
                    )
                )
            )
        )

        // Non-zero 64-bit values never silently truncate to 0.
        assertEquals(0, XrealProtocol.clampReplyValueToInt(0L))
        assertEquals(Int.MAX_VALUE, XrealProtocol.clampReplyValueToInt(0x1_0000_0000L))

        val bogus = byteArrayOf(0x28, 0x21, 0x7F, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        assertTrue(framer.feed(bogus).isEmpty())
        assertEquals(bogus.size.toLong(), framer.droppedBytes)
        framer.reset()
        assertEquals(0L, framer.droppedBytes)
    }
}
