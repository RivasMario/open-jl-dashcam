package io.github.rivasmario.opendashcam.cam

import java.nio.ByteBuffer
import java.nio.ByteOrder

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
    const val MAX_FRAME = 0x4B000            // largest frame the vendor driver accepts (307200)
    const val CHUNK = 0x10000                // per-READ(10) chunk size for frame data
    const val AUDIO_CHUNK = 0x2000

    /** Commands with op > this value return a reply in the cmdRead sector. */
    const val REPLY_THRESHOLD = 22

    /** Opcodes, from the vendor's command table. */
    object Op {
        const val SET_MODE = 0
        const val SET_REC = 1
        const val SET_LOCK = 2
        const val SET_MUTE = 6
        const val TAKE_PICTURE = 7
        const val SET_TIME = 11
        const val FORMAT_SD = 15
        const val GET_DVR_UID = 26
        const val GET_VENDOR = 28
        /** One byte, km/h. The camera stamps it on the recorded video. */
        const val SET_SPEED = 47
        /** Reply: two big-endian u32 values (card capacity, free space). Units unconfirmed. */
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
        if (len < CSW_LEN || le32(csw, 0) != 0x53425355) throw ProtocolException("bad CSW")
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

    /** Byte 0x34 of the first info block is 0xE9 on board version 1. */
    fun isBoardV1(info: ByteArray): Boolean = info.size > 0x34 && (info[0x34].toInt() and 0xFF) == 0xE9

    /** Number of bytes to read for a frame of [size] bytes, as the vendor driver does. */
    fun frameReadLen(size: Int): Int = (size and 0x1FF.inv()) + 0x200

    fun be32(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF) shl 24) or ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or (b[off + 3].toLong() and 0xFF)

    fun le16(b: ByteArray, off: Int): Int = (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)
    fun le32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or ((b[off + 3].toInt() and 0xFF) shl 24)
}

class ProtocolException(msg: String) : Exception(msg)

/** Parsed 512-byte info block: the camera's state plus the current frame header. */
data class CamState(
    val playback: Boolean = false,
    val recording: Boolean = false,
    val locked: Boolean = false,
    val muted: Boolean = false,
    val sdPresent: Boolean = false,
    val formatting: Boolean = false,
    val tfOk: Boolean = true,
    val frameSize: Int = 0,
    val frameSeq: Int = 0,
    val audioFlag: Int = 0,
    val audioSeq: Int = 0,
    val tailCheck: Int = 0,
    val noTailCheck: Boolean = false,
) {
    companion object {
        /** Returns null when the block fails the same sanity checks the vendor driver applies. */
        fun parse(b: ByteArray): CamState? {
            if (b.size < Protocol.SECTOR) return null
            val flags = Protocol.le16(b, 0)
            val size = Protocol.le32(b, 0x0C)
            val audio = Protocol.le32(b, 0x14)
            if (audio != 0x2000 && audio != 0) return null
            if (size == 0 || size !in 1..Protocol.MAX_FRAME) return null
            if (flags == 0) return null
            return CamState(
                playback = flags and 0x8000 != 0,
                recording = flags and 0x4000 != 0,
                locked = flags and 0x2000 != 0,
                muted = flags and 0x0400 != 0,
                sdPresent = flags and 0x0200 != 0,
                formatting = flags and 0x0040 != 0,
                tfOk = flags and 0x0010 == 0,
                frameSize = size,
                frameSeq = Protocol.le32(b, 0x10),
                audioFlag = audio,
                audioSeq = Protocol.le32(b, 0x18),
                tailCheck = Protocol.le32(b, 0x2C),
                noTailCheck = flags and 0x8000 != 0,
            )
        }
    }

    /** Vendor integrity check: the u32 at (size-8) & ~3 in the frame must equal [tailCheck]. */
    fun frameLooksComplete(frame: ByteArray): Boolean {
        if (noTailCheck) return true
        val off = (frameSize - 8) and 3.inv()
        if (off < 0 || off + 4 > frame.size) return false
        return Protocol.le32(frame, off) == tailCheck
    }
}
