package io.github.rivasmario.opendashcam.cam

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Wire-level pieces of the Jieli dashcam protocol. See PROTOCOL.md.
 *
 * Everything here is pure Kotlin with no Android types, so it is unit-tested on the JVM.
 * Every length and offset that comes from the camera is bounds-checked before use:
 * the camera is untrusted input.
 */
object Protocol {
    const val SECTOR = 512
    const val CBW_LEN = 31
    const val CSW_LEN = 13
    const val CBW_TAG = 0x74B4EA50
    const val MAX_FRAME = 0x4B000            // largest frame the driver accepts (307200)
    const val CHUNK = 0x10000                // per-READ(10) chunk size for frame data
    const val AUDIO_CHUNK = 0x2000

    /** Size of one packed directory record returned by GET_FILE_LIST (op 42). */
    const val FILE_ENTRY_SIZE = 6

    /** Safety cap on directory entries to avoid oversized allocations from corrupted state blocks. */
    const val MAX_FILE_LIST_ENTRIES = 4096

    /** Standard chunk length for op 40 / op 45 file reads (8 KiB). */
    const val FILE_CHUNK_SIZE = 8192

    /** Upper bound on an individual clip download (512 MiB) to guard against bogus size replies. */
    const val MAX_DOWNLOAD_BYTES = 512 * 1024 * 1024

    /** Maximum filename length accepted in command payloads. */
    const val MAX_FILENAME_LEN = 64

    /** Commands with op > this value return a reply in the cmdRead sector. */
    const val REPLY_THRESHOLD = 22

    /** Opcodes mapped in PROTOCOL.md. */
    object Op {
        const val SET_MODE = 0
        const val SET_REC = 1
        const val SET_LOCK = 2
        const val PLAY = 3
        /** One byte, 1 = on, 0 = off (inferred; vendor app never sends it). Date + speed overlay on video. */
        const val SET_WATERMARK = 5
        const val SET_MUTE = 6
        const val TAKE_PICTURE = 7
        const val SET_TIME = 11
        /** ASCII filename; then PLAY with 1 to start. Frames arrive on the normal video path. */
        const val PLAY_FILE = 12
        const val FORMAT_SD = 15
        const val DELETE_FILE = 18
        const val SET_PLAYBACK_LOCK = 19
        const val GET_DVR_UID = 26
        const val GET_VENDOR = 28
        const val SET_VIDEO_DURATION = 29
        const val GET_VIDEO_DURATION = 30
        const val OPEN_UPGRADE_WRITE = 33
        const val WRITE_UPGRADE_DATA = 35
        const val CLOSE_UPGRADE_WRITE = 36
        const val CHECK_UPGRADE_FILE = 37
        const val START_UPGRADE = 38
        const val OPEN_FILE_READ = 39
        const val READ_FILE_CHUNK = 40
        const val CLOSE_FILE_READ = 41
        const val GET_FILE_LIST = 42
        const val OPEN_VIDEO_FRAME = 43
        const val SEEK_VIDEO_FRAME = 44
        const val READ_VIDEO_FRAME_CHUNK = 45
        const val CLOSE_VIDEO_FRAME = 46
        /** One byte, km/h. The camera stamps it on the recorded video. */
        const val SET_SPEED = 47
        /** Reply: two little-endian u32 values (card capacity, free space). Units unconfirmed. */
        const val GET_CARD_SIZE = 48
    }

    /** Sector mailboxes. Two layouts exist; sector 0 (an MBR) says which. */
    data class SectorMap(
        val vsInfo: Int,
        val asData: Int,
        val vsData: Int,
        val cmdWrite: Int,
        val cmdRead: Int,
    ) {
        companion object {
            val A = SectorMap(vsInfo = 0x380, asData = 0x381, vsData = 0x391, cmdWrite = 0x340, cmdRead = 0x341)
            val B = SectorMap(vsInfo = 0x300, asData = 0x301, vsData = 0x311, cmdWrite = 0x2C0, cmdRead = 0x2C1)

            /** Partition 1's start LBA lives at byte 0x1C6 of the MBR. 8 selects map A. */
            fun fromMbr(mbr: ByteArray): SectorMap {
                require(mbr.size >= SECTOR) { "MBR too short: ${mbr.size}" }
                val p1Start = le32(mbr, 0x1C6)
                return if (p1Start == 8) A else B
            }
        }
    }

    /** Builds a Bulk-Only Transport Command Block Wrapper for READ(10)/WRITE(10). */
    fun cbw(read: Boolean, lba: Int, byteLen: Int): ByteArray {
        require(byteLen > 0) { "length must be positive" }
        val blocks = (byteLen + SECTOR - 1) / SECTOR
        require(blocks <= 0xFFFF) { "too many blocks: $blocks" }
        val b = ByteBuffer.allocate(CBW_LEN).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(0x43425355)                 // "USBC"
        b.putInt(CBW_TAG)
        b.putInt(blocks * SECTOR)
        b.put(if (read) 0x80.toByte() else 0x00)
        b.put(0)                             // LUN
        b.put(10)                            // CDB length
        // CDB, big-endian fields
        b.put(if (read) 0x28.toByte() else 0x2A.toByte())
        b.put(0)
        b.put((lba ushr 24).toByte()); b.put((lba ushr 16).toByte())
        b.put((lba ushr 8).toByte()); b.put(lba.toByte())
        b.put(if (read) (blocks ushr 16).toByte() else (if (blocks > 0x10) 1 else 0).toByte())
        b.put((blocks ushr 8).toByte()); b.put(blocks.toByte())
        b.put(0)
        return b.array()
    }

    /** Checks a Command Status Wrapper and returns the data residue. */
    fun cswResidue(csw: ByteArray, len: Int): Int {
        if (len < CSW_LEN || csw.size < CSW_LEN || le32(csw, 0) != 0x53425355) throw ProtocolException("bad CSW")
        if (csw[12].toInt() != 0) throw ProtocolException("command failed, status ${csw[12]}")
        return le32(csw, 8)
    }

    /**
     * Packs a command into the 512-byte (or larger) mailbox buffer.
     * Board v0 uses an 8-bit header, v1 a 16-bit little-endian header.
     */
    fun packCommand(op: Int, payload: ByteArray, boardV1: Boolean): ByteArray {
        require(op in 0..0xFFFF)
        val header = if (boardV1) 4 else 2
        require(payload.size <= (if (boardV1) 0xFFFF else 0xFF)) { "payload too large" }
        val size = if (payload.size > 0x1FC) (payload.size and 0x1FF.inv()) + 0x400 else SECTOR
        val buf = ByteArray(size)
        if (boardV1) {
            buf[0] = op.toByte(); buf[1] = (op ushr 8).toByte()
            buf[2] = payload.size.toByte(); buf[3] = (payload.size ushr 8).toByte()
        } else {
            buf[0] = op.toByte(); buf[1] = payload.size.toByte()
        }
        payload.copyInto(buf, header)
        return buf
    }

    /** SET_TIME payload: [year lo, year hi, month 1-12, day, hour, minute, second]. */
    fun timePayload(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int): ByteArray =
        byteArrayOf(year.toByte(), (year ushr 8).toByte(), month.toByte(), day.toByte(),
            hour.toByte(), minute.toByte(), second.toByte())

    /** FORMAT_SD payload: single byte 1. */
    fun formatSdPayload(): ByteArray = byteArrayOf(1)

    /**
     * Validates a camera filename before putting it on the wire or saving it locally.
     * Rejects empty names, path separators, parent traversal, control characters, and non-ASCII.
     */
    fun validateFilename(name: String): ByteArray {
        require(name.isNotEmpty() && name.length <= MAX_FILENAME_LEN) { "invalid filename length: ${name.length}" }
        require(!name.contains("..")) { "invalid filename: path traversal" }
        for (ch in name) {
            val code = ch.code
            require(code in 0x21..0x7E && ch != '/' && ch != '\\') {
                "invalid character in filename"
            }
        }
        return name.toByteArray(StandardCharsets.US_ASCII)
    }

    /** Encodes a validated ASCII filename for OPEN_FILE_READ, DELETE_FILE, SET_PLAYBACK_LOCK, or OPEN_VIDEO_FRAME. */
    fun filenamePayload(name: String): ByteArray = validateFilename(name)

    /** Byte length required to fetch [fileCount] packed directory entries via GET_FILE_LIST (op 42). */
    fun fileListReadLen(fileCount: Int): Int {
        require(fileCount in 1..MAX_FILE_LIST_ENTRIES) { "fileCount out of range: $fileCount" }
        return fileCount * FILE_ENTRY_SIZE
    }

    /** Number of chunks needed to download [fileSize] bytes with [chunkSize]-byte reads. */
    fun fileDownloadChunks(fileSize: Int, chunkSize: Int = FILE_CHUNK_SIZE): Int {
        require(fileSize in 1..MAX_DOWNLOAD_BYTES) { "fileSize out of range: $fileSize" }
        require(chunkSize > 0) { "chunkSize must be positive" }
        return ((fileSize.toLong() + chunkSize.toLong() - 1L) / chunkSize.toLong()).toInt()
    }

    /** Parses a single 6-byte directory record at [off] in [buf]. Returns null for empty or malformed records. */
    fun parseFileEntry(buf: ByteArray, off: Int, index: Int): CameraClip? {
        if (index < 1 || off < 0 || off + FILE_ENTRY_SIZE > buf.size) return null
        val typeAndSeq = le16(buf, off)
        val dosDate = le16(buf, off + 2)
        val dosTime = le16(buf, off + 4)

        val year = ((dosDate ushr 9) and 0x7F) + 1980
        val month = (dosDate ushr 5) and 0x0F
        val day = dosDate and 0x1F
        val hour = (dosTime ushr 11) and 0x1F
        val minute = (dosTime ushr 5) and 0x3F
        val second = (dosTime and 0x1F) * 2

        if (year <= 1980 || month !in 1..12 || day !in 1..31) return null
        if (hour !in 0..23 || minute !in 0..59 || second !in 0..59) return null

        val seq = typeAndSeq and 0x0FFF
        val isPhotoFlag = (typeAndSeq and 0x4000) != 0
        val (prefix, kind, rearChannel) = when {
            (typeAndSeq and 0x1000) != 0 -> {
                if ((typeAndSeq and 0x2000) != 0) Triple("LOB", ClipKind.LOCKED_VIDEO, true)
                else Triple("LOK", ClipKind.LOCKED_VIDEO, false)
            }
            (typeAndSeq and 0x8000) != 0 -> Triple("MOV", ClipKind.VIDEO, false)
            (typeAndSeq and 0x2000) != 0 -> Triple("MOB", ClipKind.VIDEO, true)
            isPhotoFlag -> Triple("PHO", ClipKind.PHOTO, false)
            else -> Triple("OTHER", ClipKind.OTHER, false)
        }
        val ext = if (isPhotoFlag && kind == ClipKind.PHOTO) ".jpg" else ".AVI"
        val fileName = "$prefix%05d$ext".format(seq)
        return CameraClip(
            index = index,
            name = fileName,
            kind = kind,
            rearChannel = rearChannel,
            year = year,
            month = month,
            day = day,
            hour = hour,
            minute = minute,
            second = second,
        )
    }

    /** Parses a packed directory buffer into clips sorted newest-first, skipping invalid/empty slots. */
    fun parseFileList(buf: ByteArray, maxEntries: Int = MAX_FILE_LIST_ENTRIES): List<CameraClip> {
        val cap = minOf(buf.size / FILE_ENTRY_SIZE, maxEntries.coerceIn(0, MAX_FILE_LIST_ENTRIES))
        if (cap <= 0) return emptyList()
        val result = ArrayList<CameraClip>(cap)
        for (i in 0 until cap) {
            val clip = parseFileEntry(buf, i * FILE_ENTRY_SIZE, index = i + 1)
            if (clip != null) result.add(clip)
        }
        result.sortWith(compareByDescending<CameraClip> { it.sortableKey() }.thenByDescending { it.index })
        return result
    }

    /** Parses the 4-byte little-endian file size reply from OPEN_FILE_READ (op 39) or SEEK_VIDEO_FRAME (op 44). */
    fun parseFileSizeReply(reply: ByteArray): Int? {
        if (reply.size < 4) return null
        val size = le32(reply, 0)
        return if (size in 1..MAX_DOWNLOAD_BYTES) size else null
    }

    /** Parses the 8-byte GET_CARD_SIZE (op 48) reply: two unsigned little-endian u32 values (capacity, free). */
    fun parseCardSizeReply(reply: ByteArray): Pair<Long, Long>? {
        if (reply.size < 8) return null
        return le32u(reply, 0) to le32u(reply, 4)
    }

    /** Byte 0x34 of the first info block is 0xE9 on board version 1. */
    fun isBoardV1(info: ByteArray): Boolean = info.size > 0x34 && (info[0x34].toInt() and 0xFF) == 0xE9

    /** Number of bytes to read for a frame of [size] bytes. */
    fun frameReadLen(size: Int): Int = (size and 0x1FF.inv()) + 0x200

    fun putLe32(v: Int): ByteArray = byteArrayOf(
        v.toByte(), (v ushr 8).toByte(), (v ushr 16).toByte(), (v ushr 24).toByte()
    )

    fun be32(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF) shl 24) or ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or (b[off + 3].toLong() and 0xFF)

    fun le16(b: ByteArray, off: Int): Int = (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)
    fun le32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or ((b[off + 3].toInt() and 0xFF) shl 24)

    fun le32u(b: ByteArray, off: Int): Long = le32(b, off).toLong() and 0xFFFF_FFFFL
}

class ProtocolException(msg: String) : Exception(msg)

enum class ClipKind {
    VIDEO,
    LOCKED_VIDEO,
    PHOTO,
    OTHER,
}

/** One clip or photo listed in the camera's SD card directory. */
data class CameraClip(
    val index: Int,
    val name: String,
    val kind: ClipKind,
    val rearChannel: Boolean = false,
    val year: Int,
    val month: Int,
    val day: Int,
    val hour: Int,
    val minute: Int,
    val second: Int,
) {
    val isLocked: Boolean get() = kind == ClipKind.LOCKED_VIDEO
    val isPhoto: Boolean get() = kind == ClipKind.PHOTO

    fun formattedTimestamp(): String =
        "%04d-%02d-%02d %02d:%02d:%02d".format(year, month, day, hour, minute, second)

    /** Packed calendar key YYYYMMDDHHmmss for locale/timezone-independent sorting. */
    fun sortableKey(): Long =
        ((((year.toLong() * 100 + month) * 100 + day) * 100 + hour) * 100 + minute) * 100 + second
}

/** Parsed 512-byte info block: the camera's state plus the current frame header. */
data class CamState(
    val playback: Boolean = false,
    val recording: Boolean = false,
    val locked: Boolean = false,
    val muted: Boolean = false,
    /** Playback file is playing (not paused). Status bit 0x1000. */
    val playing: Boolean = false,
    /** Camera burns date + speed into the video. Status bit 0x0800. */
    val watermark: Boolean = true,
    val sdPresent: Boolean = false,
    val formatting: Boolean = false,
    val plistReady: Boolean = false,
    val tfOk: Boolean = true,
    val fileCount: Int = 0,
    /** Playback clip length and position in seconds (status bytes 2 and 4); -1 when unknown. */
    val totalTime: Int = -1,
    val curTime: Int = -1,
    val frameSize: Int = 0,
    val frameSeq: Int = 0,
    val audioFlag: Int = 0,
    val audioSeq: Int = 0,
    val tailCheck: Int = 0,
    val noTailCheck: Boolean = false,
    val firmwareVersion: String = "",
) {
    companion object {
        /** Returns null when the block fails sanity checks. */
        fun parse(b: ByteArray): CamState? {
            if (b.size < Protocol.SECTOR) return null
            val flags = Protocol.le16(b, 0)
            val size = Protocol.le32(b, 0x0C)
            val audio = Protocol.le32(b, 0x14)
            if (flags == 0) return null
            // In playback the camera reuses the audio word for clip audio and may report no frame
            // between clips, so only live-mode blocks get the strict sanity checks.
            val inPlayback = flags and 0x8000 != 0
            if (!inPlayback && audio != 0x2000 && audio != 0) return null
            if (size !in 0..Protocol.MAX_FRAME) return null
            if (size == 0 && !inPlayback) return null
            val fw = buildString(12) {
                for (i in 0x1C until 0x28) {
                    val c = b[i].toInt() and 0xFF
                    if (c == 0) break
                    if (c in 0x20..0x7E) append(c.toChar())
                }
            }.trim()
            return CamState(
                playback = flags and 0x8000 != 0,
                recording = flags and 0x4000 != 0,
                locked = flags and 0x2000 != 0,
                muted = flags and 0x0400 != 0,
                playing = flags and 0x1000 != 0,
                watermark = flags and 0x0800 != 0,
                sdPresent = flags and 0x0200 != 0,
                formatting = flags and 0x0040 != 0,
                plistReady = flags and 0x0020 != 0,
                tfOk = flags and 0x0010 == 0,
                fileCount = Protocol.le16(b, 0x08),
                totalTime = if (inPlayback) Protocol.le16(b, 0x02) else -1,
                curTime = if (inPlayback) Protocol.le16(b, 0x04) else -1,
                frameSize = size,
                frameSeq = Protocol.le32(b, 0x10),
                audioFlag = audio,
                audioSeq = Protocol.le32(b, 0x18),
                tailCheck = Protocol.le32(b, 0x2C),
                noTailCheck = flags and 0x8000 != 0,
                firmwareVersion = fw,
            )
        }
    }

    /** Integrity check: the u32 at (size-8) & ~3 in the frame must equal [tailCheck]. */
    fun frameLooksComplete(frame: ByteArray): Boolean {
        if (noTailCheck) return true
        val off = (frameSize - 8) and 3.inv()
        if (off < 0 || off + 4 > frame.size) return false
        return Protocol.le32(frame, off) == tailCheck
    }
}
