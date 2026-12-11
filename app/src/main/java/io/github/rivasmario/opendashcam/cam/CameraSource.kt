package io.github.rivasmario.opendashcam.cam

import android.graphics.Bitmap
import kotlinx.coroutines.flow.StateFlow

/** Output target for a downloaded clip (typically backed by Android MediaStore). */
interface DownloadSink {
    val displayLocation: String
    fun write(buf: ByteArray, off: Int, len: Int)
    fun finish()
    fun abort()
}

/** What the UI talks to. Implemented by the real USB camera and by the demo feed. */
interface CameraSource {
    val status: StateFlow<Status>
    val state: StateFlow<CamState>
    val frame: StateFlow<Bitmap?>
    val fps: StateFlow<Float>
    /** Raw (capacity, free) from the camera, or null if unknown. */
    val card: StateFlow<Pair<Long, Long>?>
    val clips: StateFlow<List<CameraClip>>
    val clipsLoading: StateFlow<Boolean>
    /** Name of the clip being played back on the viewport, or null when showing live video. */
    val playingClip: StateFlow<String?>
    val playbackPaused: StateFlow<Boolean>
    val clipsError: StateFlow<String?>
    val download: StateFlow<DownloadState>

    /** Raw bytes of the latest JPEG, for snapshots. */
    fun latestJpeg(): ByteArray?

    fun start()
    fun stop()
    fun setRecording(on: Boolean)
    fun setLocked(on: Boolean)
    fun setMuted(on: Boolean)
    /** Turn the camera's burned-in date/speed stamp on or off. */
    fun setWatermark(on: Boolean)
    fun takePicture()
    fun syncClock()
    fun setSpeedKmh(kmh: Int)
    fun formatSd()
    fun refreshClips()
    fun deleteClip(clip: CameraClip)
    fun toggleClipLock(clip: CameraClip)
    fun playClip(clip: CameraClip)
    fun setPlaybackPaused(paused: Boolean)
    fun stopPlayback()
    fun downloadClip(clip: CameraClip, openSink: (CameraClip) -> DownloadSink)
    fun cancelDownload()
    fun clearDownloadStatus()

    sealed interface Status {
        data object NoCamera : Status
        data object NeedsPermission : Status
        data object Connecting : Status
        data class Live(val uid: String?, val demo: Boolean) : Status
        data class Error(val message: String) : Status
    }

    sealed interface DownloadState {
        data object Idle : DownloadState
        data class Running(val clipName: String, val bytesRead: Long, val totalBytes: Long) : DownloadState
        data class Done(val clipName: String, val savedLocation: String) : DownloadState
        data class Failed(val clipName: String, val message: String) : DownloadState
    }
}
