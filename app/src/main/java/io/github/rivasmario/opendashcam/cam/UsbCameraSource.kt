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
) : CameraSource {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private val commands = Channel<(JlCamera) -> Unit>(Channel.UNLIMITED)
    @Volatile private var lastJpeg: ByteArray? = null

    private val _status = MutableStateFlow<CameraSource.Status>(CameraSource.Status.NoCamera)
    private val _state = MutableStateFlow(CamState())
    private val _frame = MutableStateFlow<Bitmap?>(null)
    private val _fps = MutableStateFlow(0f)
    private val _card = MutableStateFlow<Pair<Long, Long>?>(null)
    override val card = _card.asStateFlow()
    override val status = _status.asStateFlow()
    override val state = _state.asStateFlow()
    override val frame = _frame.asStateFlow()
    override val fps = _fps.asStateFlow()
    override fun latestJpeg() = lastJpeg

    override fun start() {
        if (job?.isActive == true) return
        job = scope.launch { runLoop() }
    }

    override fun stop() {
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
        while (scope.isActive) {
            while (true) { val c = commands.tryReceive().getOrNull() ?: break; runCatching { c(cam) } }
            val poll = try { cam.poll() } catch (e: Exception) { if (++failures > 10) throw e; null }
            if (poll == null) { delay(10); continue }
            failures = 0
            _state.value = poll.state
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

    private fun send(c: (JlCamera) -> Unit) { commands.trySend(c) }

    override fun setRecording(on: Boolean) = send { it.setRecording(on) }
    override fun setLocked(on: Boolean) = send { it.setLocked(on) }
    override fun setMuted(on: Boolean) = send { it.setMuted(on) }
    override fun takePicture() = send { it.takePicture() }
    override fun syncClock() = send { doSyncClock(it) }
    override fun setSpeedKmh(kmh: Int) = send { it.setSpeedKmh(kmh) }

    private fun doSyncClock(cam: JlCamera) {
        val t = LocalDateTime.now()
        cam.syncClock(t.year, t.monthValue, t.dayOfMonth, t.hour, t.minute, t.second)
    }
}
