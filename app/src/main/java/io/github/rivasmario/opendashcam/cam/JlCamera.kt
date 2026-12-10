package io.github.rivasmario.opendashcam.cam

/** Raw sector access to the camera. The USB implementation speaks SCSI Bulk-Only Transport. */
interface SectorIo {
    /** Reads [len] bytes starting at [lba] into [dst]. Returns bytes actually delivered. */
    fun read(lba: Int, dst: ByteArray, off: Int, len: Int): Int
    /** Writes [src] to [lba]. Returns bytes accepted. */
    fun write(lba: Int, src: ByteArray): Int
    fun close()
}

/**
 * Camera session on top of [SectorIo]: probe, commands, and frame polling.
 * Not thread-safe; the caller serializes access (one IO coroutine).
 */
class JlCamera(private val io: SectorIo) {
    lateinit var map: Protocol.SectorMap
        private set
    var boardV1 = false
        private set

    private val info = ByteArray(Protocol.SECTOR)
    private val frameBuf = ByteArray(Protocol.frameReadLen(Protocol.MAX_FRAME))
    private var lastFrameSeq = -1

    /** Reads the MBR to pick the sector map, then the first info block for the board version. */
    fun probe() {
        val mbr = ByteArray(Protocol.SECTOR)
        retry(10) { io.read(0, mbr, 0, Protocol.SECTOR) == Protocol.SECTOR }
            || throw ProtocolException("camera did not answer the MBR read")
        map = Protocol.SectorMap.fromMbr(mbr)
        retry(10) { io.read(map.vsInfo, info, 0, Protocol.SECTOR) == Protocol.SECTOR }
            || throw ProtocolException("camera did not answer the info read")
        boardV1 = Protocol.isBoardV1(info)
    }

    /** Sends a command. For ops with replies, returns up to [replyLen] bytes. */
    fun command(op: Int, payload: ByteArray = byteArrayOf(0), replyLen: Int = 0): ByteArray? {
        val buf = Protocol.packCommand(op, payload, boardV1)
        if (io.write(map.cmdWrite, buf) <= 0) throw ProtocolException("command $op not accepted")
        if (op <= Protocol.REPLY_THRESHOLD) return null
        val reply = ByteArray(buf.size)
        val n = io.read(map.cmdRead, reply, 0, reply.size)
        if (n <= 0) return null
        return reply.copyOf(minOf(replyLen.coerceAtLeast(payload.size), n))
    }

    fun setRecording(on: Boolean) = command(Protocol.Op.SET_REC, byteArrayOf(if (on) 1 else 0))
    fun setLocked(on: Boolean) = command(Protocol.Op.SET_LOCK, byteArrayOf(if (on) 1 else 0))
    fun setMuted(on: Boolean) = command(Protocol.Op.SET_MUTE, byteArrayOf(if (on) 1 else 0))
    fun takePicture() = command(Protocol.Op.TAKE_PICTURE)
    fun setLiveMode() = command(Protocol.Op.SET_MODE, byteArrayOf(0))

    fun syncClock(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int) =
        command(Protocol.Op.SET_TIME, Protocol.timePayload(year, month, day, hour, minute, second))

    /** Speed in km/h for the camera's on-video stamp. Clamped to one byte. */
    fun setSpeedKmh(kmh: Int) = command(Protocol.Op.SET_SPEED, byteArrayOf(kmh.coerceIn(0, 255).toByte()))

    /** Raw (capacity, free) as the camera reports them. */
    fun cardSize(): Pair<Long, Long>? = command(Protocol.Op.GET_CARD_SIZE, ByteArray(8), 8)
        ?.takeIf { it.size >= 8 }?.let { Protocol.be32(it, 0) to Protocol.be32(it, 4) }

    fun readUid(): String? = command(Protocol.Op.GET_DVR_UID, ByteArray(16), 16)
        ?.joinToString("") { "%02x".format(it) }

    /** One poll: returns the latest state, and a new JPEG frame if the counter advanced. */
    fun poll(): Poll? {
        if (io.read(map.vsInfo, info, 0, Protocol.SECTOR) != Protocol.SECTOR) return null
        val state = CamState.parse(info) ?: return null
        if (state.frameSeq == lastFrameSeq) return Poll(state, null)
        lastFrameSeq = state.frameSeq

        val want = Protocol.frameReadLen(state.frameSize)
        var got = 0
        while (got < want) {
            val n = io.read(map.vsData, frameBuf, got, minOf(Protocol.CHUNK, want - got))
            if (n <= 0) break
            got += n
        }
        if (got < state.frameSize) return Poll(state, null)
        val frame = frameBuf.copyOf(state.frameSize)
        return Poll(state, if (state.frameLooksComplete(frame) && isJpeg(frame)) frame else null)
    }

    fun close() = io.close()

    data class Poll(val state: CamState, val jpeg: ByteArray?)

    private fun isJpeg(b: ByteArray) = b.size > 4 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()

    private inline fun retry(times: Int, op: () -> Boolean): Boolean {
        repeat(times) { if (runCatching(op).getOrDefault(false)) return true }
        return false
    }
}
