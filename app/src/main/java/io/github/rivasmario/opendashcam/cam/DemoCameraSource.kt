package io.github.rivasmario.opendashcam.cam

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Synthetic road scene for trying the app without a camera (and for screenshots / store review).
 * Behaves like the real camera: buttons change state flags and the SD clip browser works offline.
 */
class DemoCameraSource : CameraSource {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private var downloadJob: Job? = null
    private val _status = MutableStateFlow<CameraSource.Status>(CameraSource.Status.Connecting)
    private val _state = MutableStateFlow(CamState(recording = true, sdPresent = true, fileCount = 7, frameSize = 1, firmwareVersion = "DEMO_v4.2"))
    private val _frame = MutableStateFlow<Bitmap?>(null)
    private val _fps = MutableStateFlow(0f)
    private val _card = MutableStateFlow<Pair<Long, Long>?>(30_436L to 18_210L)
    private val _clips = MutableStateFlow(initialDemoClips())
    private val _clipsLoading = MutableStateFlow(false)
    private val _clipsError = MutableStateFlow<String?>(null)
    private val _download = MutableStateFlow<CameraSource.DownloadState>(CameraSource.DownloadState.Idle)

    override val status = _status.asStateFlow()
    override val state = _state.asStateFlow()
    override val frame = _frame.asStateFlow()
    override val fps = _fps.asStateFlow()
    override val card = _card.asStateFlow()
    override val clips = _clips.asStateFlow()
    override val clipsLoading = _clipsLoading.asStateFlow()
    private val _playingClip = MutableStateFlow<String?>(null)
    override val playingClip = _playingClip.asStateFlow()
    private val _playbackPaused = MutableStateFlow(false)
    override val playbackPaused = _playbackPaused.asStateFlow()
    override fun playClip(clip: CameraClip) { _playingClip.value = clip.name; _playbackPaused.value = false }
    override fun setPlaybackPaused(paused: Boolean) { _playbackPaused.value = paused }
    override fun stopPlayback() { _playingClip.value = null; _playbackPaused.value = false }
    override val clipsError = _clipsError.asStateFlow()
    override val download = _download.asStateFlow()

    @Volatile private var jpeg: ByteArray? = null
    @Volatile private var downloadCancelled = false
    override fun latestJpeg() = jpeg

    private val w = 1280
    private val h = 720
    private val stamp = DateTimeFormatter.ofPattern("yyyy/MM/dd  HH:mm:ss")

    override fun start() {
        if (job?.isActive == true) return
        _status.value = CameraSource.Status.Live(uid = "demo", demo = true)
        job = scope.launch {
            var t = 0f
            while (isActive) {
                val bmp = render(t)
                _frame.value = bmp
                _fps.value = 25f
                t += 0.04f
                delay(40)
            }
        }
    }

    override fun stop() {
        downloadJob?.cancel(); downloadJob = null
        job?.cancel(); job = null
    }

    override fun setRecording(on: Boolean) { _state.value = _state.value.copy(recording = on) }
    override fun setLocked(on: Boolean) { _state.value = _state.value.copy(locked = on) }
    override fun setMuted(on: Boolean) { _state.value = _state.value.copy(muted = on) }
    override fun setWatermark(on: Boolean) { _state.value = _state.value.copy(watermark = on) }
    override fun takePicture() {
        jpeg = _frame.value?.let { b -> ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray() }
        val now = LocalDateTime.now()
        val nextIdx = (_clips.value.maxOfOrNull { it.index } ?: 0) + 1
        val photo = CameraClip(
            index = nextIdx,
            name = "PHO%05d.jpg".format(nextIdx),
            kind = ClipKind.PHOTO,
            year = now.year,
            month = now.monthValue,
            day = now.dayOfMonth,
            hour = now.hour,
            minute = now.minute,
            second = now.second - (now.second % 2),
        )
        _clips.value = listOf(photo) + _clips.value
        _state.value = _state.value.copy(fileCount = _clips.value.size)
    }

    override fun syncClock() {}
    @Volatile private var speedKmh = 68
    override fun setSpeedKmh(kmh: Int) { speedKmh = kmh }

    override fun formatSd() {
        scope.launch {
            val wasRec = _state.value.recording
            _state.value = _state.value.copy(formatting = true, recording = false)
            delay(1200)
            _clips.value = emptyList()
            _card.value = 30_436L to 30_380L
            _state.value = _state.value.copy(formatting = false, recording = wasRec, fileCount = 0)
        }
    }

    override fun refreshClips() {
        scope.launch {
            _clipsLoading.value = true
            _clipsError.value = null
            delay(250)
            _clipsLoading.value = false
        }
    }

    override fun deleteClip(clip: CameraClip) {
        _clips.value = _clips.value.filterNot { it.name == clip.name && it.index == clip.index }
        _state.value = _state.value.copy(fileCount = _clips.value.size)
    }

    override fun toggleClipLock(clip: CameraClip) {
        if (clip.isPhoto) return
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
    }

    override fun downloadClip(clip: CameraClip, openSink: (CameraClip) -> DownloadSink) {
        if (_download.value is CameraSource.DownloadState.Running) return
        downloadCancelled = false
        _download.value = CameraSource.DownloadState.Running(clip.name, 0L, 1L)
        downloadJob = scope.launch(Dispatchers.IO) {
            var sink: DownloadSink? = null
            try {
                val payload = buildDemoBytes(clip)
                val total = payload.size.toLong()
                val target = openSink(clip)
                sink = target
                val step = maxOf(Protocol.FILE_CHUNK_SIZE, payload.size / 16)
                var offset = 0
                while (offset < payload.size) {
                    if (downloadCancelled) {
                        runCatching { target.abort() }
                        _download.value = CameraSource.DownloadState.Idle
                        return@launch
                    }
                    val len = minOf(step, payload.size - offset)
                    target.write(payload, offset, len)
                    offset += len
                    _download.value = CameraSource.DownloadState.Running(clip.name, offset.toLong(), total)
                    delay(70)
                }
                target.finish()
                _download.value = CameraSource.DownloadState.Done(clip.name, target.displayLocation)
            } catch (e: Exception) {
                runCatching { sink?.abort() }
                _download.value = CameraSource.DownloadState.Failed(clip.name, e.message ?: "Download failed")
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

    private fun buildDemoBytes(clip: CameraClip): ByteArray {
        val currentFrame = _frame.value ?: render(0f)
        if (clip.isPhoto) {
            return ByteArrayOutputStream().also { currentFrame.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        }
        // Demo placeholder payload for offline UI testing (contains a valid RIFF/AVI header tag).
        val header = "RIFF\u0000\u0000\u0000\u0000AVI DEMO CLIP ${clip.name} ${clip.formattedTimestamp()}\n"
            .toByteArray(StandardCharsets.US_ASCII)
        val out = ByteArray(128 * 1024)
        header.copyInto(out, 0, 0, minOf(header.size, out.size))
        return out
    }

    private fun initialDemoClips(): List<CameraClip> {
        val now = LocalDateTime.now()
        fun clip(idx: Int, name: String, kind: ClipKind, minsAgo: Long, rear: Boolean = false): CameraClip {
            val t = now.minusMinutes(minsAgo)
            return CameraClip(
                index = idx,
                name = name,
                kind = kind,
                rearChannel = rear,
                year = t.year,
                month = t.monthValue,
                day = t.dayOfMonth,
                hour = t.hour,
                minute = t.minute,
                second = t.second - (t.second % 2),
            )
        }
        return listOf(
            clip(7, "MOV00042.AVI", ClipKind.VIDEO, minsAgo = 2),
            clip(6, "LOK00041.AVI", ClipKind.LOCKED_VIDEO, minsAgo = 6),
            clip(5, "PHO00018.jpg", ClipKind.PHOTO, minsAgo = 9),
            clip(4, "MOV00040.AVI", ClipKind.VIDEO, minsAgo = 14),
            clip(3, "LOK00039.AVI", ClipKind.LOCKED_VIDEO, minsAgo = 28),
            clip(2, "PHO00017.jpg", ClipKind.PHOTO, minsAgo = 45),
            clip(1, "MOV00038.AVI", ClipKind.VIDEO, minsAgo = 62),
        )
    }

    private val sky = Paint().apply {
        shader = LinearGradient(0f, 0f, 0f, h * 0.55f, Color.rgb(54, 84, 122), Color.rgb(206, 170, 128), Shader.TileMode.CLAMP)
    }
    private val road = Paint().apply { color = Color.rgb(46, 48, 52) }
    private val shoulder = Paint().apply { color = Color.rgb(84, 92, 70) }
    private val lane = Paint().apply { color = Color.rgb(236, 236, 228); isAntiAlias = true }
    private val edge = Paint().apply { color = Color.rgb(230, 190, 60); isAntiAlias = true; strokeWidth = 6f }
    private val hood = Paint().apply { color = Color.rgb(20, 22, 26); isAntiAlias = true }
    private val text = Paint().apply { color = Color.WHITE; textSize = 30f; isAntiAlias = true; setShadowLayer(3f, 1f, 1f, Color.BLACK) }
    private val car = Paint().apply { color = Color.rgb(150, 24, 30); isAntiAlias = true }
    private val glass = Paint().apply { color = Color.rgb(30, 36, 44); isAntiAlias = true }
    private val hill = Paint().apply { color = Color.rgb(92, 104, 112); isAntiAlias = true }

    private fun render(t: Float): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val horizon = h * 0.52f
        val vx = w / 2f + 40f * kotlin.math.sin(t * 0.3f)
        c.drawRect(0f, 0f, w.toFloat(), horizon, sky)
        c.drawPath(Path().apply {
            moveTo(0f, horizon); lineTo(180f, horizon - 70f); lineTo(380f, horizon - 30f); lineTo(620f, horizon - 90f)
            lineTo(900f, horizon - 40f); lineTo(1120f, horizon - 80f); lineTo(w.toFloat(), horizon - 20f); lineTo(w.toFloat(), horizon); close()
        }, hill)
        c.drawRect(0f, horizon, w.toFloat(), h.toFloat(), shoulder)
        c.drawPath(Path().apply {
            moveTo(vx - 8f, horizon); lineTo(vx + 8f, horizon); lineTo(w * 1.05f, h.toFloat()); lineTo(-w * 0.05f, h.toFloat()); close()
        }, road)
        c.drawLine(vx - 6f, horizon, w * 0.04f, h.toFloat(), edge)
        c.drawLine(vx + 6f, horizon, w * 0.96f, h.toFloat(), edge)
        // dashed centre line moving toward the viewer
        val phase = (t * 1.6f) % 1f
        for (i in 0 until 9) {
            val z0 = ((i + phase) / 9f); val z1 = z0 + 0.045f
            fun y(z: Float) = horizon + (h - horizon) * z * z
            fun half(z: Float) = 2f + 14f * z * z
            if (z1 > 1f) continue
            c.drawPath(Path().apply {
                moveTo(vx - half(z0), y(z0)); lineTo(vx + half(z0), y(z0))
                lineTo(vx + half(z1), y(z1)); lineTo(vx - half(z1), y(z1)); close()
            }, lane)
        }
        // car ahead
        val cy = horizon + 70f; val cx = vx + 60f
        c.drawRoundRect(cx - 70f, cy - 46f, cx + 70f, cy + 22f, 12f, 12f, car)
        c.drawRoundRect(cx - 52f, cy - 40f, cx + 52f, cy - 14f, 8f, 8f, glass)
        // hood
        c.drawPath(Path().apply { moveTo(0f, h.toFloat()); quadTo(w / 2f, h - 90f, w.toFloat(), h.toFloat()); close() }, hood)
        c.drawText(LocalDateTime.now().format(stamp), 28f, h - 28f, text)
        c.drawText(if (speedKmh >= 0) "$speedKmh KM/H" else "-- KM/H", w - 190f, h - 28f, text)
        return bmp
    }
}
