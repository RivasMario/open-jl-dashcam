package io.github.rivasmario.opendashcam.cam

/** Raw sector access to the camera. The USB implementation speaks SCSI Bulk-Only Transport. */
interface SectorIo {
    /** Reads [len] bytes starting at [lba] into [dst]. Returns bytes actually delivered. */
    fun read(lba: Int, dst: ByteArray, off: Int, len: Int): Int
    /** Writes [src] to [lba]. Returns bytes accepted. */
    fun write(lba: Int, src: ByteArray): Int
    fun close()
}

/** Raised when a clip download is cancelled by the caller mid-transfer. */
class DownloadCancelledException : Exception("Download cancelled")

/**
 * Camera session on top of [SectorIo]: probe, commands, frame polling, and clip transfers.
 * Not thread-safe; the caller serializes access (one IO coroutine).
 */
class JlCamera(private val io: SectorIo) {
    lateinit var map: Protocol.SectorMap
        private set
    var boardV1 = false
        private set

    private val info = ByteArray(Protocol.SECTOR)
    private val audioBuf = ByteArray(Protocol.AUDIO_CHUNK)
    private val frameBuf = ByteArray(Protocol.frameReadLen(Protocol.MAX_FRAME))
    private var lastFrameSeq = -1
    private var lastAudioSeq = -1
    private var lastFrameReadLen = DEFAULT_STALL_KICK_LEN
    private var stalledPolls = 0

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
        val w = try {
            io.write(map.cmdWrite, buf)
        } catch (e: Exception) {
            runCatching { android.util.Log.w("JlCamera", "cmd op=$op write threw ${e.message}") }
            throw e
        }
        runCatching { android.util.Log.d("JlCamera", "cmd op=$op arg=${payload.firstOrNull()} wrote=$w") }
        if (w <= 0) throw ProtocolException("command $op not accepted")
        if (op <= Protocol.REPLY_THRESHOLD) return null
        val reply = ByteArray(buf.size)
        val n = io.read(map.cmdRead, reply, 0, reply.size)
        if (n <= 0) return null
        return reply.copyOf(minOf(replyLen.coerceAtLeast(payload.size), n))
    }

    fun setRecording(on: Boolean) = command(Protocol.Op.SET_REC, byteArrayOf(if (on) 1 else 0))
    fun setLocked(on: Boolean) = command(Protocol.Op.SET_LOCK, byteArrayOf(if (on) 1 else 0))
    fun setMuted(on: Boolean) = command(Protocol.Op.SET_MUTE, byteArrayOf(if (on) 1 else 0))
    fun setWatermark(on: Boolean) = command(Protocol.Op.SET_WATERMARK, byteArrayOf(if (on) 1 else 0))
    fun takePicture() = command(Protocol.Op.TAKE_PICTURE)
    fun setLiveMode() = command(Protocol.Op.SET_MODE, byteArrayOf(0))
    fun setPlaybackMode(on: Boolean) = command(Protocol.Op.SET_MODE, byteArrayOf(if (on) 1 else 0))
    fun selectPlaybackFile(name: String) = command(Protocol.Op.PLAY_FILE, Protocol.filenamePayload(name))
    /** Play (true) or pause (false) the selected file in playback mode. */
    fun setPlaying(on: Boolean) = command(Protocol.Op.PLAY, byteArrayOf(if (on) 1 else 0))

    fun formatSd() = command(Protocol.Op.FORMAT_SD, Protocol.formatSdPayload())

    fun deleteFile(name: String) = command(Protocol.Op.DELETE_FILE, Protocol.filenamePayload(name))

    fun togglePlaybackLock(name: String) = command(Protocol.Op.SET_PLAYBACK_LOCK, Protocol.filenamePayload(name))

    fun syncClock(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int) =
        command(Protocol.Op.SET_TIME, Protocol.timePayload(year, month, day, hour, minute, second))

    /** Speed in km/h for the camera's on-video stamp. Clamped to one byte. */
    fun setSpeedKmh(kmh: Int) = command(Protocol.Op.SET_SPEED, byteArrayOf(kmh.coerceIn(0, 255).toByte()))

    /** Raw (capacity, free) as the camera reports them (little-endian u32 pair). */
    fun cardSize(): Pair<Long, Long>? = command(Protocol.Op.GET_CARD_SIZE, ByteArray(8), 8)
        ?.let { Protocol.parseCardSizeReply(it) }

    fun readUid(): String? = command(Protocol.Op.GET_DVR_UID, ByteArray(16), 16)
        ?.joinToString("") { "%02x".format(it) }

    /**
     * Fetches the SD card clip directory using GET_FILE_LIST (op 42).
     * For board v0 with > 42 entries (where length exceeds u8), falls back to reading cmdRead directly.
     */
    fun listClips(fileCount: Int): List<CameraClip> {
        if (fileCount <= 0) return emptyList()
        val count = fileCount.coerceAtMost(Protocol.MAX_FILE_LIST_ENTRIES)
        val byteLen = Protocol.fileListReadLen(count)
        val raw = if (boardV1 || byteLen <= 0xFF) {
            command(Protocol.Op.GET_FILE_LIST, ByteArray(byteLen), byteLen)
                ?: throw ProtocolException("empty file list reply")
        } else {
            val readLen = Protocol.frameReadLen(byteLen)
            val buf = ByteArray(readLen)
            val n = io.read(map.cmdRead, buf, 0, readLen)
            if (n <= 0) throw ProtocolException("empty playback file list read")
            buf.copyOf(minOf(byteLen, n))
        }
        return Protocol.parseFileList(raw, count)
    }

    /**
     * Streams a clip off the SD card via OPEN_FILE_READ (39), READ_FILE_CHUNK (40), and CLOSE_FILE_READ (41).
     * Caller should pause preview polling and recording during the transfer.
     */
    fun downloadClip(
        name: String,
        onChunk: (ByteArray, Int) -> Unit,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): Long {
        val nameBytes = Protocol.filenamePayload(name)
        val openReply = command(Protocol.Op.OPEN_FILE_READ, nameBytes, 4)
            ?: throw ProtocolException("could not open $name on camera")
        val totalSize = Protocol.parseFileSizeReply(openReply)?.toLong()
            ?: throw ProtocolException("camera rejected open for $name")

        val chunkSize = if (boardV1) Protocol.FILE_CHUNK_SIZE else 240
        var downloaded = 0L
        onProgress(0L, totalSize)
        while (downloaded < totalSize) {
            if (isCancelled()) {
                runCatching { command(Protocol.Op.CLOSE_UPGRADE_WRITE, byteArrayOf(0)) }
                throw DownloadCancelledException()
            }
            val want = minOf(chunkSize.toLong(), totalSize - downloaded).toInt()
            val chunk = try {
                command(Protocol.Op.READ_FILE_CHUNK, ByteArray(want), want)
            } catch (e: Exception) {
                runCatching { command(Protocol.Op.CLOSE_UPGRADE_WRITE, byteArrayOf(0)) }
                throw e
            }
            if (chunk == null || chunk.isEmpty()) {
                runCatching { command(Protocol.Op.CLOSE_UPGRADE_WRITE, byteArrayOf(0)) }
                throw ProtocolException("file transfer stalled at $downloaded/$totalSize")
            }
            val take = minOf(want, chunk.size)
            onChunk(chunk, take)
            downloaded += take
            onProgress(downloaded, totalSize)
        }
        runCatching { command(Protocol.Op.CLOSE_FILE_READ, byteArrayOf(0)) }
        return downloaded
    }

    /** Reads only the info block without pulling a JPEG frame. */
    fun pollStateOnly(): CamState? {
        if (io.read(map.vsInfo, info, 0, Protocol.SECTOR) != Protocol.SECTOR) return null
        return CamState.parse(info)
    }

    /**
     * Reads [map.vsData] in one or more 64 KiB SCSI transfers to nudge a stalled preview pipeline.
     * Matches the vendor driver's recovery read triggered after 20 consecutive unchanged frame sequences.
     */
    fun kickLiveStream() {
        val total = lastFrameReadLen.coerceIn(Protocol.SECTOR, frameBuf.size)
        var got = 0
        while (got < total) {
            val want = minOf(Protocol.CHUNK, total - got)
            val n = runCatching { io.read(map.vsData, frameBuf, got, want) }.getOrDefault(0)
            if (n <= 0) break
            got += n
        }
        diag("stall-kick vsData $got/$total")
    }

    /** One poll: drains pending audio mailbox, returns latest state, and reads any new JPEG frame. */
    fun poll(): Poll? {
        if (io.read(map.vsInfo, info, 0, Protocol.SECTOR) != Protocol.SECTOR) return null
        val state = CamState.parse(info) ?: run { diag("info rejected"); return null }

        // Drain the live audio mailbox whenever audioSeq advances so the firmware's preview ring buffer
        // cannot fill up and stall video frame production.
        if (!state.playback && state.audioFlag == Protocol.AUDIO_CHUNK && state.audioSeq != lastAudioSeq) {
            val gotAudio = runCatching { io.read(map.asData, audioBuf, 0, Protocol.AUDIO_CHUNK) }.getOrDefault(0)
            if (gotAudio > 0) lastAudioSeq = state.audioSeq
        }

        if (state.frameSeq == lastFrameSeq) {
            if (!state.playback) {
                stalledPolls++
                if (stalledPolls > STALL_KICK_POLLS) {
                    stalledPolls = 0
                    kickLiveStream()
                }
            }
            diag("same seq ${state.frameSeq}")
            return Poll(state, null)
        }
        stalledPolls = 0
        lastFrameSeq = state.frameSeq
        if (state.frameSize == 0) return Poll(state, null)

        val want = Protocol.frameReadLen(state.frameSize)
        lastFrameReadLen = want
        // Single SCSI READ(10) for the full frame (matching the USB endpoint driver path); UsbBotIo
        // already splits the data phase into 16 KiB bulk transfers inside one CBW.
        val got = io.read(map.vsData, frameBuf, 0, want)
        if (got < state.frameSize) { diag("short frame $got/${state.frameSize}"); return Poll(state, null) }
        val frame = frameBuf.copyOf(state.frameSize)
        val ok = state.frameLooksComplete(frame) && isJpeg(frame)
        if (!ok) diag("frame rejected complete=${state.frameLooksComplete(frame)} jpeg=${isJpeg(frame)} head=${frame.take(8).joinToString("") { "%02x".format(it) }}")
        return Poll(state, if (ok) frame else null)
    }

    private var lastDiag = 0L
    private fun diag(msg: String) {
        val now = System.currentTimeMillis()
        if (now - lastDiag < 1000) return
        lastDiag = now
        runCatching { android.util.Log.d("JlCamera", "$msg info=${info.take(64).joinToString("") { "%02x".format(it) }}") }
    }

    fun close() = io.close()

    data class Poll(val state: CamState, val jpeg: ByteArray?)

    private fun isJpeg(b: ByteArray) = b.size > 4 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()

    private inline fun retry(times: Int, op: () -> Boolean): Boolean {
        repeat(times) { if (runCatching(op).getOrDefault(false)) return true }
        return false
    }

    companion object {
        /** Number of consecutive unchanged live frameSeq polls (~400 ms at 20 ms/poll) before kicking vsData. */
        const val STALL_KICK_POLLS = 20
        private const val DEFAULT_STALL_KICK_LEN = 0x4000
    }
}
