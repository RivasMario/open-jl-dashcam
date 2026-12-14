package io.github.rivasmario.opendashcam.cam

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

class ProtocolTest {

    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun packEntry(typeAndSeq: Int, dosDate: Int, dosTime: Int): ByteArray = byteArrayOf(
        (typeAndSeq and 0xFF).toByte(), ((typeAndSeq ushr 8) and 0xFF).toByte(),
        (dosDate and 0xFF).toByte(), ((dosDate ushr 8) and 0xFF).toByte(),
        (dosTime and 0xFF).toByte(), ((dosTime ushr 8) and 0xFF).toByte(),
    )

    private fun dosDate(year: Int, month: Int, day: Int): Int =
        (((year - 1980) and 0x7F) shl 9) or ((month and 0x0F) shl 5) or (day and 0x1F)

    private fun dosTime(hour: Int, minute: Int, second: Int): Int =
        ((hour and 0x1F) shl 11) or ((minute and 0x3F) shl 5) or ((second / 2) and 0x1F)

    @Test fun readCbwMatchesVendorLayout() {
        // READ(10) of 1 block at LBA 0x380.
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

    @Test fun bigPayloadRoundsLikeProtocolSpec() {
        assertEquals((600 and 0x1FF.inv()) + 0x400, Protocol.packCommand(1, ByteArray(600), true).size)
        // Standard 8 KiB file read chunk rounds to 9216 bytes (18 sectors)
        val chunkBuf = Protocol.packCommand(Protocol.Op.READ_FILE_CHUNK, ByteArray(Protocol.FILE_CHUNK_SIZE), true)
        assertEquals(9216, chunkBuf.size)
        assertEquals(Protocol.Op.READ_FILE_CHUNK, Protocol.le16(chunkBuf, 0))
        assertEquals(Protocol.FILE_CHUNK_SIZE, Protocol.le16(chunkBuf, 2))
    }

    @Test fun opcodeConstantsMatchSpec() {
        assertEquals(15, Protocol.Op.FORMAT_SD)
        assertEquals(18, Protocol.Op.DELETE_FILE)
        assertEquals(19, Protocol.Op.SET_PLAYBACK_LOCK)
        assertEquals(33, Protocol.Op.OPEN_UPGRADE_WRITE)
        assertEquals(35, Protocol.Op.WRITE_UPGRADE_DATA)
        assertEquals(36, Protocol.Op.CLOSE_UPGRADE_WRITE)
        assertEquals(37, Protocol.Op.CHECK_UPGRADE_FILE)
        assertEquals(38, Protocol.Op.START_UPGRADE)
        assertEquals(39, Protocol.Op.OPEN_FILE_READ)
        assertEquals(40, Protocol.Op.READ_FILE_CHUNK)
        assertEquals(41, Protocol.Op.CLOSE_FILE_READ)
        assertEquals(42, Protocol.Op.GET_FILE_LIST)
        assertEquals(43, Protocol.Op.OPEN_VIDEO_FRAME)
        assertEquals(44, Protocol.Op.SEEK_VIDEO_FRAME)
        assertEquals(45, Protocol.Op.READ_VIDEO_FRAME_CHUNK)
        assertEquals(46, Protocol.Op.CLOSE_VIDEO_FRAME)
        assertEquals(47, Protocol.Op.SET_SPEED)
        assertEquals(48, Protocol.Op.GET_CARD_SIZE)
    }

    @Test fun timePayload() {
        assertArrayEquals(byteArrayOf(0xEA.toByte(), 0x07, 12, 10, 8, 30, 5),
            Protocol.timePayload(2026, 12, 10, 8, 30, 5))
    }

    @Test fun formatSdPayload() {
        assertArrayEquals(byteArrayOf(1), Protocol.formatSdPayload())
    }

    @Test fun parsesInfoBlock() {
        val b = ByteArray(512)
        b[0] = 0x60; b[1] = 0x46                      // recording | muted | sd present | formatting | plistReady
        b[0x08] = 12; b[0x09] = 0                     // fileCount = 12
        b[0x0C] = 0x00; b[0x0D] = 0x40                // frame size 0x4000
        b[0x10] = 7                                   // frame seq
        "JL_v4.2\u0000junk".toByteArray(StandardCharsets.US_ASCII).copyInto(b, 0x1C)
        val s = CamState.parse(b)
        assertNotNull(s)
        s!!
        assertTrue(s.recording); assertTrue(s.muted); assertTrue(s.sdPresent)
        assertTrue(s.formatting); assertTrue(s.plistReady); assertTrue(s.tfOk)
        assertFalse(s.locked); assertFalse(s.playback)
        assertEquals(12, s.fileCount)
        assertEquals("JL_v4.2", s.firmwareVersion)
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

    @Test fun playbackBlockKeepsAudioWordAndClipTimes() {
        val b = ByteArray(512)
        b[1] = 0x90.toByte(); b[0] = 0x20             // playback + playing + plist ready
        b[2] = 60; b[4] = 12                          // clip 60 s, at 12 s
        b[0x14] = 0x40; b[0x15] = 0x1F                // audio word carries clip audio
        val s = CamState.parse(b)!!                   // frame size 0 allowed between clips
        assertTrue(s.playback); assertTrue(s.playing); assertTrue(s.plistReady)
        assertEquals(60, s.totalTime); assertEquals(12, s.curTime); assertEquals(0, s.frameSize)
    }

    @Test fun cswResidueAndBoundsChecks() {
        val csw = hex("55534253 50EAB474 10000000 00")
        assertEquals(16, Protocol.cswResidue(csw, 13))
        try {
            Protocol.cswResidue(ByteArray(8), 13)
            fail("expected ProtocolException on short array")
        } catch (_: ProtocolException) {}
        val failed = hex("55534253 50EAB474 00000000 01")
        try {
            Protocol.cswResidue(failed, 13)
            fail("expected ProtocolException on non-zero status")
        } catch (_: ProtocolException) {}
    }

    @Test fun frameReadLen() {
        assertEquals(0x4200, Protocol.frameReadLen(0x4000))
        assertEquals(0x4200, Protocol.frameReadLen(0x41FF))
    }

    @Test fun parsesAllDirectoryEntryTypesAndDosDateTime() {
        val d = dosDate(2026, 12, 10)
        val t = dosTime(8, 30, 14)

        val mov = Protocol.parseFileEntry(packEntry(0x8000 or 42, d, t), 0, 1)!!
        assertEquals("MOV00042.AVI", mov.name)
        assertEquals(ClipKind.VIDEO, mov.kind)
        assertFalse(mov.rearChannel)
        assertFalse(mov.isLocked)
        assertEquals("2026-12-10 08:30:14", mov.formattedTimestamp())

        val lok = Protocol.parseFileEntry(packEntry(0x1000 or 7, d, t), 0, 2)!!
        assertEquals("LOK00007.AVI", lok.name)
        assertEquals(ClipKind.LOCKED_VIDEO, lok.kind)
        assertTrue(lok.isLocked)
        assertFalse(lok.rearChannel)

        val lob = Protocol.parseFileEntry(packEntry(0x3000 or 15, d, t), 0, 3)!!
        assertEquals("LOB00015.AVI", lob.name)
        assertEquals(ClipKind.LOCKED_VIDEO, lob.kind)
        assertTrue(lob.isLocked)
        assertTrue(lob.rearChannel)

        val mob = Protocol.parseFileEntry(packEntry(0x2000 or 9, d, t), 0, 4)!!
        assertEquals("MOB00009.AVI", mob.name)
        assertEquals(ClipKind.VIDEO, mob.kind)
        assertTrue(mob.rearChannel)

        val pho = Protocol.parseFileEntry(packEntry(0x4000 or 123, d, t), 0, 5)!!
        assertEquals("PHO00123.jpg", pho.name)
        assertEquals(ClipKind.PHOTO, pho.kind)
        assertTrue(pho.isPhoto)

        val other = Protocol.parseFileEntry(packEntry(0x0000 or 1, d, t), 0, 6)!!
        assertEquals("OTHER00001.AVI", other.name)
        assertEquals(ClipKind.OTHER, other.kind)

        // High bit of dosDate (year >= 2044) must not sign-extend.
        val future = Protocol.parseFileEntry(packEntry(0x8000 or 1, dosDate(2045, 6, 15), dosTime(23, 59, 58)), 0, 7)!!
        assertEquals("2045-06-15 23:59:58", future.formattedTimestamp())
    }

    @Test fun parseFileEntryRejectsInvalidAndOutOfBounds() {
        val valid = packEntry(0x8001, dosDate(2026, 5, 1), dosTime(12, 0, 0))
        assertNull(Protocol.parseFileEntry(valid, -1, 1))
        assertNull(Protocol.parseFileEntry(valid, 1, 1))
        assertNull(Protocol.parseFileEntry(ByteArray(5), 0, 1))
        assertNull(Protocol.parseFileEntry(valid, 0, 0))
        // Empty slot (year == 1980)
        assertNull(Protocol.parseFileEntry(packEntry(0x8001, 0, 0), 0, 1))
        // Bad month / day / hour / minute / second
        assertNull(Protocol.parseFileEntry(packEntry(0x8001, dosDate(2026, 0, 10), 0), 0, 1))
        assertNull(Protocol.parseFileEntry(packEntry(0x8001, dosDate(2026, 13, 10), 0), 0, 1))
        assertNull(Protocol.parseFileEntry(packEntry(0x8001, dosDate(2026, 5, 0), 0), 0, 1))
        assertNull(Protocol.parseFileEntry(packEntry(0x8001, dosDate(2026, 5, 10), dosTime(24, 0, 0)), 0, 1))
        assertNull(Protocol.parseFileEntry(packEntry(0x8001, dosDate(2026, 5, 10), dosTime(12, 60, 0)), 0, 1))
        assertNull(Protocol.parseFileEntry(packEntry(0x8001, dosDate(2026, 5, 10), dosTime(12, 0, 60)), 0, 1))
    }

    @Test fun parseFileListSortsNewestFirstAndSkipsEmptySlots() {
        val older = packEntry(0x8001, dosDate(2026, 1, 10), dosTime(9, 0, 0))
        val empty = ByteArray(6)
        val newer = packEntry(0x1002, dosDate(2026, 1, 10), dosTime(9, 5, 0))
        val raw = older + empty + newer + byteArrayOf(0xAA.toByte(), 0xBB.toByte()) // trailing partial entry ignored
        val list = Protocol.parseFileList(raw)
        assertEquals(2, list.size)
        assertEquals("LOK00002.AVI", list[0].name)
        assertEquals(3, list[0].index)
        assertEquals("MOV00001.AVI", list[1].name)
        assertEquals(1, list[1].index)
        // maxEntries cap respected
        assertEquals(1, Protocol.parseFileList(raw, maxEntries = 1).size)
    }

    @Test fun validateFilenameRejectsUnsafeInputs() {
        assertArrayEquals("MOV00001.AVI".toByteArray(StandardCharsets.US_ASCII), Protocol.filenamePayload("MOV00001.AVI"))
        val bad = listOf("", "../etc/passwd", "a/b.avi", "a\\b.avi", "a..b.avi", "foo\u0000bar", "has space.avi", "café.avi", "A".repeat(65))
        for (name in bad) {
            try {
                Protocol.validateFilename(name)
                fail("expected IllegalArgumentException for '$name'")
            } catch (_: IllegalArgumentException) {}
        }
    }

    @Test fun parseFileSizeAndCardSizeReplies() {
        assertEquals(123_456, Protocol.parseFileSizeReply(Protocol.putLe32(123_456)))
        assertNull(Protocol.parseFileSizeReply(ByteArray(3)))
        assertNull(Protocol.parseFileSizeReply(Protocol.putLe32(0)))
        assertNull(Protocol.parseFileSizeReply(Protocol.putLe32(-1)))
        assertNull(Protocol.parseFileSizeReply(Protocol.putLe32(Protocol.MAX_DOWNLOAD_BYTES + 1)))

        // Little-endian unsigned u32 values (including > Int.MAX_VALUE)
        val cardReply = Protocol.putLe32(0x8000_0001.toInt()) + Protocol.putLe32(18_210)
        assertEquals(0x8000_0001L to 18_210L, Protocol.parseCardSizeReply(cardReply))
        assertNull(Protocol.parseCardSizeReply(ByteArray(7)))
    }

    @Test fun fileListAndDownloadBounds() {
        assertEquals(60, Protocol.fileListReadLen(10))
        assertEquals(3, Protocol.fileDownloadChunks(17_000, 8192))
        assertEquals(1, Protocol.fileDownloadChunks(8192, 8192))
        try { Protocol.fileListReadLen(0); fail("expected error") } catch (_: IllegalArgumentException) {}
        try { Protocol.fileListReadLen(Protocol.MAX_FILE_LIST_ENTRIES + 1); fail("expected error") } catch (_: IllegalArgumentException) {}
        try { Protocol.fileDownloadChunks(0); fail("expected error") } catch (_: IllegalArgumentException) {}
        try { Protocol.fileDownloadChunks(Protocol.MAX_DOWNLOAD_BYTES + 1); fail("expected error") } catch (_: IllegalArgumentException) {}
    }

    /** End-to-end against a fake board-v0 camera implementing the mailbox sectors. */
    @Test fun cameraSessionAgainstFake() {
        val fake = FakeCam(boardV1 = false)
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

    /** End-to-end board-v1 session covering directory listing, multi-chunk download, cancel, lock, delete, format, cardSize. */
    @Test fun cameraFileTransferAndControlAgainstFakeV1() {
        val fileBytes = ByteArray(17_000) { ((it * 17 + 5) and 0xFF).toByte() }
        val entries = packEntry(0x8001, dosDate(2026, 12, 10), dosTime(8, 30, 0)) +
            packEntry(0x1002, dosDate(2026, 12, 10), dosTime(8, 35, 0)) +
            packEntry(0x4003, dosDate(2026, 12, 10), dosTime(8, 40, 0))
        val fake = FakeCam(boardV1 = true, fileListBytes = entries, files = mapOf("MOV00001.AVI" to fileBytes))
        val cam = JlCamera(fake)
        cam.probe()
        assertTrue(cam.boardV1)

        // Card size (LE32)
        assertEquals(30_436L to 18_210L, cam.cardSize())

        // Directory listing via op 42
        val clips = cam.listClips(3)
        assertEquals(3, clips.size)
        assertEquals("PHO00003.jpg", clips[0].name)
        assertEquals("LOK00002.AVI", clips[1].name)
        assertEquals("MOV00001.AVI", clips[2].name)

        // Multi-chunk clip download (8192 + 8192 + 616)
        val out = ByteArrayOutputStream()
        val progress = mutableListOf<Pair<Long, Long>>()
        val total = cam.downloadClip(
            name = "MOV00001.AVI",
            onChunk = { buf, len -> out.write(buf, 0, len) },
            onProgress = { done, sz -> progress.add(done to sz) },
        )
        assertEquals(17_000L, total)
        assertArrayEquals(fileBytes, out.toByteArray())
        assertEquals(0L to 17_000L, progress.first())
        assertEquals(17_000L to 17_000L, progress.last())
        assertEquals(Protocol.Op.CLOSE_FILE_READ, fake.opsSeen.last())

        // Cancellation mid-download sends op 36 abort
        var chunks = 0
        try {
            cam.downloadClip(
                name = "MOV00001.AVI",
                onChunk = { _, _ -> chunks++ },
                isCancelled = { chunks >= 1 },
            )
            fail("expected DownloadCancelledException")
        } catch (_: DownloadCancelledException) {}
        assertEquals(Protocol.Op.CLOSE_UPGRADE_WRITE, fake.opsSeen.last())

        // Lock, delete, format commands
        cam.togglePlaybackLock("MOV00001.AVI")
        assertEquals(Protocol.Op.SET_PLAYBACK_LOCK, fake.opsSeen.last())
        cam.deleteFile("MOV00001.AVI")
        assertEquals(Protocol.Op.DELETE_FILE, fake.opsSeen.last())
        cam.formatSd()
        assertEquals(Protocol.Op.FORMAT_SD, fake.opsSeen.last())
    }

    @Test
    fun `poll drains live audio mailbox once per audioSeq advance`() {
        val fake = FakeCam(boardV1 = true)
        fake.audioFlag = Protocol.AUDIO_CHUNK
        fake.audioSeq = 1
        val cam = JlCamera(fake)
        cam.probe()

        // First poll: frameSeq=1 + audioSeq=1 -> drains asData (0x381) once
        assertNotNull(cam.poll()?.jpeg)
        assertEquals(listOf(0x381 to Protocol.AUDIO_CHUNK), fake.reads.filter { it.first == 0x381 })

        // Same audioSeq=1 -> no extra asData read
        assertNull(cam.poll()?.jpeg)
        assertEquals(1, fake.reads.count { it.first == 0x381 })

        // Advance audioSeq=2 -> drains asData once more
        fake.audioSeq = 2
        cam.poll()
        assertEquals(2, fake.reads.count { it.first == 0x381 })

        // Playback mode -> does not drain live asData
        fake.playback = true
        fake.audioSeq = 3
        cam.poll()
        assertEquals(2, fake.reads.count { it.first == 0x381 })
    }

    @Test
    fun `poll kicks vsData after 20 unchanged live frameSeq polls`() {
        val fake = FakeCam(boardV1 = true)
        val cam = JlCamera(fake)
        cam.probe()

        // Poll 1: consumes frameSeq=1 (1 vsData read)
        assertNotNull(cam.poll()?.jpeg)
        assertEquals(1, fake.reads.count { it.first == 0x391 })

        // Next 20 unchanged polls: no kick yet
        repeat(JlCamera.STALL_KICK_POLLS) {
            assertNull(cam.poll()?.jpeg)
        }
        assertEquals(1, fake.reads.count { it.first == 0x391 })

        // 21st unchanged poll: triggers stall-kick read on vsData
        assertNull(cam.poll()?.jpeg)
        assertEquals(2, fake.reads.count { it.first == 0x391 })

        // In playback mode, unchanged frameSeq does not trigger live stall-kick
        fake.playback = true
        repeat(JlCamera.STALL_KICK_POLLS + 5) {
            cam.poll()
        }
        assertEquals(2, fake.reads.count { it.first == 0x391 })
    }

    private class FakeCam(
        private val boardV1: Boolean = false,
        private val fileListBytes: ByteArray = ByteArray(0),
        private val files: Map<String, ByteArray> = emptyMap(),
    ) : SectorIo {
        val jpeg = ByteArray(5000) { (it * 31).toByte() }.also {
            it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte()
        }
        var lastCmd: ByteArray? = null
        val opsSeen = mutableListOf<Int>()
        val reads = mutableListOf<Pair<Int, Int>>()
        var frameSeq: Int = 1
        var audioFlag: Int = 0
        var audioSeq: Int = 0
        var playback: Boolean = false
        private val tailOff = (5000 - 8) and 3.inv()
        private var pendingReply: ByteArray = ByteArray(512)
        private var activeFile: ByteArray? = null
        private var fileOffset = 0

        override fun read(lba: Int, dst: ByteArray, off: Int, len: Int): Int {
            reads.add(lba to len)
            val src: ByteArray = when (lba) {
                0 -> ByteArray(512).also { it[0x1C6] = 8 }
                0x380 -> ByteArray(512).also {
                    it[1] = (if (playback) 0x82 else 0x42).toByte()      // playback|sd or recording|sd
                    it[0x08] = (fileListBytes.size / 6).toByte()
                    it[0x0C] = (5000 and 0xFF).toByte(); it[0x0D] = (5000 ushr 8).toByte()
                    Protocol.putLe32(frameSeq).copyInto(it, 0x10)
                    Protocol.putLe32(audioFlag).copyInto(it, 0x14)
                    Protocol.putLe32(audioSeq).copyInto(it, 0x18)
                    for (i in 0..3) it[0x2C + i] = jpeg[tailOff + i]
                    if (boardV1) it[0x34] = 0xE9.toByte()
                }
                0x381 -> ByteArray(Protocol.AUDIO_CHUNK)
                0x391 -> jpeg.copyOf(Protocol.frameReadLen(5000))
                0x341 -> pendingReply
                else -> ByteArray(len)
            }
            val n = minOf(len, src.size)
            src.copyInto(dst, off, 0, n)
            return n
        }

        override fun write(lba: Int, src: ByteArray): Int {
            if (lba == 0x340) {
                lastCmd = src
                val op = if (boardV1) Protocol.le16(src, 0) else (src[0].toInt() and 0xFF)
                val payloadLen = if (boardV1) Protocol.le16(src, 2) else (src[1].toInt() and 0xFF)
                val hdr = if (boardV1) 4 else 2
                opsSeen.add(op)
                pendingReply = ByteArray(src.size)
                when (op) {
                    Protocol.Op.GET_CARD_SIZE -> {
                        val r = Protocol.putLe32(30_436) + Protocol.putLe32(18_210)
                        r.copyInto(pendingReply, 0)
                    }
                    Protocol.Op.GET_FILE_LIST -> {
                        fileListBytes.copyInto(pendingReply, 0, 0, minOf(fileListBytes.size, pendingReply.size))
                    }
                    Protocol.Op.OPEN_FILE_READ -> {
                        val name = String(src, hdr, payloadLen, StandardCharsets.US_ASCII)
                        activeFile = files[name]
                        fileOffset = 0
                        val sz = activeFile?.size ?: 0
                        Protocol.putLe32(sz).copyInto(pendingReply, 0)
                    }
                    Protocol.Op.READ_FILE_CHUNK -> {
                        val f = activeFile
                        if (f != null && fileOffset < f.size) {
                            val take = minOf(payloadLen, f.size - fileOffset)
                            f.copyInto(pendingReply, 0, fileOffset, fileOffset + take)
                            fileOffset += take
                        }
                    }
                    Protocol.Op.CLOSE_FILE_READ, Protocol.Op.CLOSE_UPGRADE_WRITE -> {
                        activeFile = null
                        fileOffset = 0
                    }
                }
            }
            return src.size
        }

        override fun close() {}
    }
}
