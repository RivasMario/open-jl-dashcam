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
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Synthetic road scene for trying the app without a camera (and for screenshots).
 * Behaves like the real camera: buttons change the same state flags.
 */
class DemoCameraSource : CameraSource {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private val _status = MutableStateFlow<CameraSource.Status>(CameraSource.Status.Connecting)
    private val _state = MutableStateFlow(CamState(recording = true, sdPresent = true, frameSize = 1))
    private val _frame = MutableStateFlow<Bitmap?>(null)
    private val _fps = MutableStateFlow(0f)
    override val status = _status.asStateFlow()
    override val state = _state.asStateFlow()
    override val frame = _frame.asStateFlow()
    override val fps = _fps.asStateFlow()
    @Volatile private var jpeg: ByteArray? = null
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

    override fun stop() { job?.cancel(); job = null }

    override fun setRecording(on: Boolean) { _state.value = _state.value.copy(recording = on) }
    override fun setLocked(on: Boolean) { _state.value = _state.value.copy(locked = on) }
    override fun setMuted(on: Boolean) { _state.value = _state.value.copy(muted = on) }
    override fun takePicture() {
        jpeg = _frame.value?.let { b -> ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray() }
    }
    override fun syncClock() {}
    @Volatile private var speedKmh = 68
    override fun setSpeedKmh(kmh: Int) { speedKmh = kmh }
    private val _card = MutableStateFlow<Pair<Long, Long>?>(30_436L to 18_210L)
    override val card = _card.asStateFlow()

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
