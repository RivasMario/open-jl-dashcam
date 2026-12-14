package io.github.rivasmario.opendashcam.cam

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.usb.UsbManager
import io.github.rivasmario.opendashcam.usb.UsbBotIo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.LocalDateTime

/**
 * Live camera over USB. One IO coroutine owns the connection: it polls frames and
 * drains queued commands between polls, so nothing touches USB concurrently.
 */
class UsbCameraSource(
    private val usb: UsbManager,
    private val syncClockOnConnect: () -> Boolean,
    private val watermarkOnConnect: () -> Boolean = { true },
) : CameraSource {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private val commands = Channel<suspend (JlCamera) -> Unit>(Channel.UNLIMITED)
    @Volatile private var lastJpeg: ByteArray? = null
    @Volatile private var downloadCancelled = false

    private val _status = MutableStateFlow<CameraSource.Status>(CameraSource.Status.NoCamera)
    private val _state = MutableStateFlow(CamState())
    private val _frame = MutableStateFlow<Bitmap?>(null)
    private val _fps = MutableStateFlow(0f)
    private val _card = MutableStateFlow<Pair<Long, Long>?>(null)
    private val _clips = MutableStateFlow<List<CameraClip>>(emptyList())
    private val _clipsLoading = MutableStateFlow(false)
    private val _clipsError = MutableStateFlow<String?>(null)
    private val _download = MutableStateFlow<CameraSource.DownloadState>(CameraSource.DownloadState.Idle)

    override val card = _card.asStateFlow()
    override val status = _status.asStateFlow()
    override val state = _state.asStateFlow()
    override val frame = _frame.asStateFlow()
    override val fps = _fps.asStateFlow()
    override val clips = _clips.asStateFlow()
    override val clipsLoading = _clipsLoading.asStateFlow()
    private val _playingClip = MutableStateFlow<String?>(null)
    override val playingClip = _playingClip.asStateFlow()
    private val _playbackPaused = MutableStateFlow(false)
    override val playbackPaused = _playbackPaused.asStateFlow()
    private var resumeRecordingAfterPlayback = false
    override val clipsError = _clipsError.asStateFlow()
    override val download = _download.asStateFlow()
    override fun latestJpeg() = lastJpeg

    override fun start() {
        if (job?.isActive == true) return
        job = scope.launch { runLoop() }
    }

    override fun stop() {
        downloadCancelled = true
        job?.cancel(); job = null
    }

    private suspend fun runLoop() {
        while (scope.isActive) {
            val device = UsbBotIo.findDashcam(usb)
            when {
                device == null -> { _status.value = CameraSource.Status.NoCamera; delay(1000); continue }
                !usb.hasPermission(device) -> { _status.value = CameraSource.Status.NeedsPermission; delay(1000); continue }
            }
            _status.value = CameraSource.Status.Connecting
            val cam = try {
                JlCamera(UsbBotIo.open(usb, device!!)).also { it.probe() }
            } catch (e: Exception) {
                _status.value = CameraSource.Status.Error(e.message ?: "could not open the camera")
                delay(2000); continue
            }
            try {
                runCatching { cam.setLiveMode() }
                if (syncClockOnConnect()) runCatching { doSyncClock(cam) }
                runCatching { cam.setWatermark(watermarkOnConnect()) }
                // A dashcam must record. Leftover state (e.g. an interrupted playback) can leave it stopped.
                // PLAY 0 outside playback mode freezes the live stream after ~2 frames (seen on 0416_v4.8P).
                runCatching { if (cam.pollStateOnly()?.playback == true) cam.setPlaying(false) }
                runCatching { if (cam.pollStateOnly()?.recording == false) cam.setRecording(true) }
                val uid = runCatching { cam.readUid() }.getOrNull()
                _card.value = runCatching { cam.cardSize() }.getOrNull()
                _status.value = CameraSource.Status.Live(uid, demo = false)
                stream(cam)
            } catch (e: Exception) {
                _status.value = CameraSource.Status.Error(e.message ?: "camera disconnected")
                delay(1000)
            } finally {
                cam.close()
                _frame.value = null
            }
        }
    }

    private suspend fun stream(cam: JlCamera) {
        var frames = 0
        var windowStart = System.nanoTime()
        var failures = 0
        var lastSeq = -1
        var seqSince = System.nanoTime()
        var recoveries = 0
        while (scope.isActive) {
            while (true) {
                val c = commands.tryReceive().getOrNull() ?: break
                runCatching { c(cam) }
            }
            // Keepalive: the camera stops feeding preview frames without a regular SET_SPEED (the vendor
            // app sends it on every location update; ours only on speed changes, so parked = frozen).
            if (System.nanoTime() - lastKeepalive > 1_000_000_000L) {
                lastKeepalive = System.nanoTime()
                runCatching { cam.setSpeedKmh(lastSpeedKmh) }
            }
            val poll = try { cam.poll() } catch (e: Exception) { if (++failures > 10) throw e; null }
            if (poll != null && poll.jpeg != null) lastFrameAt = System.nanoTime()
            if (_playingClip.value != null) playbackWatchdog(cam, poll?.state)
            if (poll == null) { delay(10); continue }
            failures = 0
            _state.value = poll.state
            // Frozen picture outside playback: kick the camera back to live mode (and recording).
            if (poll.state.frameSeq != lastSeq) { lastSeq = poll.state.frameSeq; seqSince = System.nanoTime(); recoveries = 0 }
            else if (_playingClip.value == null && System.nanoTime() - seqSince > 5_000_000_000L && recoveries < 3) {
                recoveries++
                seqSince = System.nanoTime()
                android.util.Log.w("JlCamera", "frames stalled; forcing live mode (attempt $recoveries)")
                runCatching { if (poll.state.playback) cam.setPlaying(false) }
                runCatching { cam.setLiveMode() }
                runCatching { if (cam.pollStateOnly()?.recording == false) cam.setRecording(true) }
            }
            val jpeg = poll.jpeg
            if (jpeg == null) { delay(20); continue }
            val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: continue
            lastJpeg = jpeg
            _frame.value = bmp
            frames++
            val now = System.nanoTime()
            if (now - windowStart > 1_000_000_000L) {
                _fps.value = frames * 1e9f / (now - windowStart); frames = 0; windowStart = now
            }
        }
    }

    private var lastFrameAt = System.nanoTime()
    private var lastKeepalive = 0L
    private var playbackSince = 0L
    private var notPlayingSince = 0L

    /**
     * Playback safety net: return to live + recording when the clip ends, or when no picture has
     * arrived for 8 s (camera stuck in playback). Recording must not stay off while driving.
     */
    private suspend fun playbackWatchdog(cam: JlCamera, s: CamState?) {
        val now = System.nanoTime()
        if (now - playbackSince < 3_000_000_000L) return
        val stalled = now - maxOf(lastFrameAt, playbackSince) > 8_000_000_000L
        val ended = s != null && !s.playing && !_playbackPaused.value
        notPlayingSince = if (ended) (if (notPlayingSince == 0L) now else notPlayingSince) else 0L
        val endedLong = notPlayingSince != 0L && now - notPlayingSince > 2_000_000_000L
        if (!stalled && !endedLong) return
        android.util.Log.w("JlCamera", if (stalled) "playback stalled; back to live" else "clip ended; back to live")
        if (stalled) _clipsError.value = "Playback stalled, back to live"
        notPlayingSince = 0L
        leavePlayback(cam)
    }

    private fun send(c: suspend (JlCamera) -> Unit) { commands.trySend(c) }

    override fun setRecording(on: Boolean) = send { it.setRecording(on) }
    override fun setLocked(on: Boolean) = send { it.setLocked(on) }
    override fun setMuted(on: Boolean) = send { it.setMuted(on) }
    override fun setWatermark(on: Boolean) = send { it.setWatermark(on) }
    override fun takePicture() = send { it.takePicture() }
    override fun syncClock() = send { doSyncClock(it) }
    override fun setSpeedKmh(kmh: Int) { lastSpeedKmh = kmh; send { it.setSpeedKmh(kmh) } }
    @Volatile private var lastSpeedKmh = 0

    override fun formatSd() = send { cam ->
        cam.formatSd()
        _clips.value = emptyList()
        delay(500)
        _card.value = runCatching { cam.cardSize() }.getOrNull()
    }

    override fun refreshClips() {
        _clipsLoading.value = true
        _clipsError.value = null
        send { cam ->
            val wasRecording = pauseRecording(cam)
            try {
                val fresh = cam.pollStateOnly() ?: _state.value
                _state.value = fresh
                if (!fresh.sdPresent) {
                    _clips.value = emptyList()
                    _clipsError.value = "No SD card detected in the camera."
                    return@send
                }
                if (fresh.fileCount <= 0) {
                    _clips.value = emptyList()
                    return@send
                }
                // Board v0 with > 42 files requires playback mode before reading cmdRead directly.
                val needsPlaybackMode = !cam.boardV1 && fresh.fileCount * Protocol.FILE_ENTRY_SIZE > 0xFF
                if (needsPlaybackMode) {
                    cam.setPlaybackMode(true)
                    waitFor(cam, 1500) { it.playback }
                }
                try {
                    _clips.value = cam.listClips(fresh.fileCount)
                } finally {
                    if (needsPlaybackMode) runCatching { cam.setLiveMode() }
                }
            } catch (e: Exception) {
                _clipsError.value = e.message ?: "Could not read clip list"
            } finally {
                if (wasRecording) runCatching { cam.setRecording(true) }
                _clipsLoading.value = false
            }
        }
    }

    override fun deleteClip(clip: CameraClip) = send { cam ->
        val wasRecording = pauseRecording(cam)
        try {
            cam.deleteFile(clip.name)
            _clips.value = _clips.value.filterNot { it.name == clip.name && it.index == clip.index }
            _card.value = runCatching { cam.cardSize() }.getOrNull()
        } catch (e: Exception) {
            _clipsError.value = e.message ?: "Could not delete ${clip.name}"
        } finally {
            if (wasRecording) runCatching { cam.setRecording(true) }
        }
    }

    override fun playClip(clip: CameraClip) = send { cam ->
        if (_playingClip.value == null) resumeRecordingAfterPlayback = pauseRecording(cam)
        try {
            // Same order as the camera expects: recording off, playback mode on, then wait until the
            // camera reports playback + not recording + clip list ready before naming a file.
            if (_state.value.playback.not()) cam.setPlaybackMode(true)
            val ready = waitFor(cam, 5000) { it.playback && !it.recording && it.plistReady }
                ?: throw IllegalStateException("Camera did not enter playback mode")
            android.util.Log.d("JlCamera", "playback ready flags files=${ready.fileCount}")
            cam.selectPlaybackFile(clip.name)
            delay(200)
            cam.setPlaying(true)
            var tries = 0
            waitFor(cam, 3000) { s ->
                if (!s.playing && ++tries % 5 == 0) runCatching { cam.setPlaying(true) }
                s.playing
            } ?: throw IllegalStateException("Camera would not start ${clip.name}")
            _playingClip.value = clip.name
            _playbackPaused.value = false
            playbackSince = System.nanoTime()
        } catch (e: Exception) {
            android.util.Log.w("JlCamera", "playClip failed: ${e.message}")
            _clipsError.value = e.message ?: "Could not play ${clip.name}"
            leavePlayback(cam)
        }
    }

    override fun setPlaybackPaused(paused: Boolean) = send { cam ->
        if (_playingClip.value == null) return@send
        cam.setPlaying(!paused)
        _playbackPaused.value = paused
    }

    override fun stopPlayback() = send { cam -> leavePlayback(cam) }

    /** Back to live view and always back to recording: playback must never leave the car unrecorded. */
    private suspend fun leavePlayback(cam: JlCamera) {
        runCatching { cam.setPlaying(false) }
        runCatching { cam.setLiveMode(); waitFor(cam, 2000) { !it.playback } }
        _playingClip.value = null
        _playbackPaused.value = false
        runCatching { if (cam.pollStateOnly()?.recording != true) cam.setRecording(true) }
        resumeRecordingAfterPlayback = false
    }

    override fun toggleClipLock(clip: CameraClip) = send { cam ->
        val wasRecording = pauseRecording(cam)
        try {
            cam.togglePlaybackLock(clip.name)
            val newKind = if (clip.isLocked) ClipKind.VIDEO else ClipKind.LOCKED_VIDEO
            val newName = when {
                clip.name.startsWith("MOV") -> clip.name.replaceFirst("MOV", "LOK")
                clip.name.startsWith("MOB") -> clip.name.replaceFirst("MOB", "LOB")
                clip.name.startsWith("LOK") -> clip.name.replaceFirst("LOK", "MOV")
                clip.name.startsWith("LOB") -> clip.name.replaceFirst("LOB", "MOB")
                else -> clip.name
            }
            _clips.value = _clips.value.map {
                if (it.name == clip.name && it.index == clip.index) it.copy(name = newName, kind = newKind) else it
            }
        } catch (e: Exception) {
            _clipsError.value = e.message ?: "Could not change protection for ${clip.name}"
        } finally {
            if (wasRecording) runCatching { cam.setRecording(true) }
        }
    }

    override fun downloadClip(clip: CameraClip, openSink: (CameraClip) -> DownloadSink) {
        if (_download.value is CameraSource.DownloadState.Running) return
        downloadCancelled = false
        _download.value = CameraSource.DownloadState.Running(clip.name, 0L, 0L)
        send { cam ->
            val wasRecording = pauseRecording(cam)
            var sink: DownloadSink? = null
            try {
                val target = openSink(clip)
                sink = target
                cam.downloadClip(
                    name = clip.name,
                    onChunk = { buf, len -> target.write(buf, 0, len) },
                    onProgress = { done, total ->
                        _download.value = CameraSource.DownloadState.Running(clip.name, done, total)
                    },
                    isCancelled = { downloadCancelled },
                )
                target.finish()
                _download.value = CameraSource.DownloadState.Done(clip.name, target.displayLocation)
            } catch (_: DownloadCancelledException) {
                runCatching { sink?.abort() }
                _download.value = CameraSource.DownloadState.Idle
            } catch (e: Exception) {
                runCatching { sink?.abort() }
                _download.value = CameraSource.DownloadState.Failed(clip.name, e.message ?: "Download failed")
            } finally {
                if (wasRecording) runCatching { cam.setRecording(true) }
            }
        }
    }

    override fun cancelDownload() {
        downloadCancelled = true
    }

    override fun clearDownloadStatus() {
        if (_download.value !is CameraSource.DownloadState.Running) {
            _download.value = CameraSource.DownloadState.Idle
        }
    }

    private suspend fun pauseRecording(cam: JlCamera): Boolean {
        val current = cam.pollStateOnly() ?: _state.value
        _state.value = current
        if (!current.recording) return false
        runCatching { cam.setRecording(false) }
        repeat(15) {
            delay(100)
            val s = cam.pollStateOnly()
            if (s != null) {
                _state.value = s
                if (!s.recording) return true
            }
        }
        return true
    }

    /** Polls status every 100 ms until [ok] holds or [timeoutMs] passes; returns the matching state. */
    private suspend fun waitFor(cam: JlCamera, timeoutMs: Long, ok: (CamState) -> Boolean): CamState? {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val s = cam.pollStateOnly()
            if (s != null) { _state.value = s; if (ok(s)) return s }
            delay(100)
        }
        return null
    }

    private fun doSyncClock(cam: JlCamera) {
        val t = LocalDateTime.now()
        cam.syncClock(t.year, t.monthValue, t.dayOfMonth, t.hour, t.minute, t.second)
    }
}
