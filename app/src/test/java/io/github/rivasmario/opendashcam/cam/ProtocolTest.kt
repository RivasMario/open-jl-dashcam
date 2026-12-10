package io.github.rivasmario.opendashcam.cam

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {

    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun readCbwMatchesVendorLayout() {
        // READ(10) of 1 block at LBA 0x380, as the vendor driver builds it.
        // CBWCB is a 16-byte field; READ(10) fills 10 and the rest is zero padding.
        val expect = hex("55534243 50EAB474 00020000 80 00 0A 28 00 00000380 00 0001 00 000000000000")
        assertArrayEquals(expect, Protocol.cbw(read = true, lba = 0x380, byteLen = 512))
    }

    @Test fun writeCbwSetsVendorFlagAbove16Blocks() {
        val small = Protocol.cbw(read = false, lba = 0x340, byteLen = 512)
        assertEquals(0x2A.toByte(), small[15]); assertEquals(0.toByte(), small[21])
        val big = Protocol.cbw(read = false, lba = 0x340, byteLen = 17 * 512)
        assertEquals(1.toByte(), big[21])
    }

    @Test fun sectorMapFromMbr() {
        val mbr = ByteArray(512); mbr[0x1C6] = 8
        assertEquals(Protocol.SectorMap.A, Protocol.SectorMap.fromMbr(mbr))
        mbr[0x1C6] = 0x3F
        assertEquals(Protocol.SectorMap.B, Protocol.SectorMap.fromMbr(mbr))
    }

    @Test fun packCommandV0AndV1() {
        val v0 = Protocol.packCommand(1, byteArrayOf(1), boardV1 = false)
        assertEquals(512, v0.size)
        assertArrayEquals(byteArrayOf(1, 1, 1), v0.copyOf(3))
        val v1 = Protocol.packCommand(26, ByteArray(16), boardV1 = true)
        assertArrayEquals(byteArrayOf(26, 0, 16, 0), v1.copyOf(4))
    }

    @Test fun bigPayloadRoundsLikeVendor() {
        assertEquals((600 and 0x1FF.inv()) + 0x400, Protocol.packCommand(1, ByteArray(600), true).size)
    }

    @Test fun timePayload() {
        assertArrayEquals(byteArrayOf(0xEA.toByte(), 0x07, 12, 10, 8, 30, 5),
            Protocol.timePayload(2026, 12, 10, 8, 30, 5))
    }

    @Test fun parsesInfoBlock() {
        val b = ByteArray(512)
        b[0] = 0x00; b[1] = 0x46                      // recording | muted | sd present
        b[0x0C] = 0x00; b[0x0D] = 0x40               // frame size 0x4000
        b[0x10] = 7                                   // frame seq
        val s = assertNotNull(CamState.parse(b)).let { CamState.parse(b)!! }
        assertTrue(s.recording); assertTrue(s.muted); assertTrue(s.sdPresent)
        assertFalse(s.locked); assertFalse(s.playback)
        assertEquals(0x4000, s.frameSize); assertEquals(7, s.frameSeq)
    }

    @Test fun rejectsOversizedOrEmptyFrames() {
        val b = ByteArray(512); b[1] = 0x40
        assertNull(CamState.parse(b))                  // size 0
        b[0x0E] = 0x10                                 // 0x100000 > MAX_FRAME
        assertNull(CamState.parse(b))
        b[0x0E] = 0; b[0x0C] = 1; b[0x14] = 5          // bad audio flag
        assertNull(CamState.parse(b))
    }

    @Test fun cswResidue() {
        val csw = hex("55534253 50EAB474 10000000 00")
        assertEquals(16, Protocol.cswResidue(csw, 13))
    }

    @Test fun frameReadLen() {
        assertEquals(0x4200, Protocol.frameReadLen(0x4000))
        assertEquals(0x4200, Protocol.frameReadLen(0x41FF))
    }

    /** End-to-end against a fake camera that implements the mailbox sectors. */
    @Test fun cameraSessionAgainstFake() {
        val fake = FakeCam()
        val cam = JlCamera(fake)
        cam.probe()
        assertEquals(Protocol.SectorMap.A, cam.map)
        assertFalse(cam.boardV1)
        val p = cam.poll()!!
        assertNotNull(p.jpeg)
        assertEquals(fake.jpeg.size, p.jpeg!!.size)
        assertNull(cam.poll()!!.jpeg)                  // same seq, no new frame
        cam.setRecording(true)
        assertEquals(listOf(1, 1, 1), fake.lastCmd!!.take(3).map { it.toInt() })
    }

    private class FakeCam : SectorIo {
        val jpeg = ByteArray(5000) { (it * 31).toByte() }.also {
            it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte()
        }
        var lastCmd: ByteArray? = null
        private val tailOff = (5000 - 8) and 3.inv()

        override fun read(lba: Int, dst: ByteArray, off: Int, len: Int): Int {
            val src: ByteArray = when (lba) {
                0 -> ByteArray(512).also { it[0x1C6] = 8 }
                0x380 -> ByteArray(512).also {
                    it[1] = 0x42                                         // recording | sd
                    it[0x0C] = (5000 and 0xFF).toByte(); it[0x0D] = (5000 ushr 8).toByte()
                    it[0x10] = 1
                    for (i in 0..3) it[0x2C + i] = jpeg[tailOff + i]
                }
                0x391 -> jpeg.copyOf(Protocol.frameReadLen(5000))
                else -> ByteArray(len)
            }
            val n = minOf(len, src.size)
            src.copyInto(dst, off, 0, n)
            return n
        }

        override fun write(lba: Int, src: ByteArray): Int { if (lba == 0x340) lastCmd = src; return src.size }
        override fun close() {}
    }
}
