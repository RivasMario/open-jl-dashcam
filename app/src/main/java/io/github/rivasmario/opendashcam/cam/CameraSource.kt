package io.github.rivasmario.opendashcam.cam

import android.graphics.Bitmap
import kotlinx.coroutines.flow.StateFlow

/** What the UI talks to. Implemented by the real USB camera and by the demo feed. */
interface CameraSource {
    val status: StateFlow<Status>
    val state: StateFlow<CamState>
    val frame: StateFlow<Bitmap?>
    val fps: StateFlow<Float>
    /** Raw bytes of the latest JPEG, for snapshots. */
    fun latestJpeg(): ByteArray?

    fun start()
    fun stop()
    fun setRecording(on: Boolean)
    fun setLocked(on: Boolean)
    fun setMuted(on: Boolean)
    fun takePicture()
    fun syncClock()
    fun setSpeedKmh(kmh: Int)
    /** Raw (capacity, free) from the camera, or null if unknown. */
    val card: StateFlow<Pair<Long, Long>?>

    sealed interface Status {
        data object NoCamera : Status
        data object NeedsPermission : Status
        data object Connecting : Status
        data class Live(val uid: String?, val demo: Boolean) : Status
        data class Error(val message: String) : Status
    }
}
