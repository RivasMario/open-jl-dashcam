package io.github.rivasmario.opendashcam

import android.Manifest
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import io.github.rivasmario.opendashcam.cam.CameraClip
import io.github.rivasmario.opendashcam.cam.CameraSource
import io.github.rivasmario.opendashcam.cam.DemoCameraSource
import io.github.rivasmario.opendashcam.cam.DownloadSink
import io.github.rivasmario.opendashcam.cam.Protocol
import io.github.rivasmario.opendashcam.cam.UsbCameraSource
import io.github.rivasmario.opendashcam.sync.ClipSyncController
import io.github.rivasmario.opendashcam.sync.PlatformSyncController
import io.github.rivasmario.opendashcam.ui.AppScreen
import io.github.rivasmario.opendashcam.usb.UsbBotIo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

class MainActivity : ComponentActivity() {
    private lateinit var settings: Settings
    private lateinit var usb: UsbManager
    private lateinit var source: CameraSource
    private lateinit var speed: SpeedFeed
    private lateinit var speedLog: SpeedLog
    private lateinit var syncController: ClipSyncController
    private val locationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) speed.start() else { settings.stampSpeed = false; toast("Speed stamp needs location access") }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        settings = Settings(this)
        usb = getSystemService(Context.USB_SERVICE) as UsbManager
        // Screenshot / demo hook: `adb shell am start -n ... --ez demo true`
        if (intent?.hasExtra("demo") == true) settings.demoMode = intent.getBooleanExtra("demo", false)
        source = makeSource()
        speedLog = SpeedLog(this)
        speed = SpeedFeed(this, { settings.speedMph }) { v, kmh -> source.setSpeedKmh(kmh); speedLog.add(v, settings.speedMph) }
        syncController = PlatformSyncController(this)

        setContent {
            AppScreen(
                source = source,
                settings = settings,
                syncController = syncController,
                onRequestPermission = ::requestUsbPermission,
                onSnapshot = ::saveSnapshot,
                onDownloadClip = { clip -> source.downloadClip(clip, ::openClipSink) },
                onCameraStampChanged = { on -> source.setWatermark(on) },
                onStampSpeedChanged = { on ->
                    settings.stampSpeed = on
                    if (!on) speed.stop()
                    else if (speed.hasPermission()) speed.start()
                    else locationPermission.launch(Manifest.permission.ACCESS_FINE_LOCATION)
                },
                onDemoChanged = { on ->
                    settings.demoMode = on
                    source.stop(); source = makeSource(); source.start()
                    recreate()
                },
            )
        }
    }

    override fun onStart() {
        super.onStart(); source.start()
        if (settings.stampSpeed) speed.start()
    }
    override fun onStop() { speed.stop(); speedLog.close(); source.stop(); super.onStop() }

    private fun makeSource(): CameraSource =
        if (settings.demoMode) DemoCameraSource() else UsbCameraSource(usb, { settings.syncClockOnConnect }, { settings.cameraStamp })

    private fun requestUsbPermission() {
        val dev = UsbBotIo.findDashcam(usb) ?: return
        val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_USB_PERMISSION).setPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE)
        usb.requestPermission(dev, pi)
    }

    /**
     * Opens a MediaStore-backed sink for a downloaded clip.
     * Photos go to Pictures/OpenDashcam, videos to Download/OpenDashcam. Needs no storage permission on API 29+.
     */
    private fun openClipSink(clip: CameraClip): DownloadSink {
        Protocol.validateFilename(clip.name)
        val collection = if (clip.isPhoto) {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Downloads.EXTERNAL_CONTENT_URI
        }
        val relPath = if (clip.isPhoto) "Pictures/OpenDashcam" else "Download/OpenDashcam"
        val mime = if (clip.isPhoto) "image/jpeg" else "video/x-msvideo"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, clip.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(collection, values)
            ?: throw IOException("Could not create output entry for ${clip.name}")
        val out = try {
            contentResolver.openOutputStream(uri)
                ?: throw IOException("Could not open output stream for ${clip.name}")
        } catch (e: Exception) {
            runCatching { contentResolver.delete(uri, null, null) }
            throw e
        }
        return object : DownloadSink {
            override val displayLocation: String = "$relPath/${clip.name}"
            override fun write(buf: ByteArray, off: Int, len: Int) = out.write(buf, off, len)
            override fun finish() {
                out.flush()
                out.close()
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                contentResolver.update(uri, done, null, null)
            }
            override fun abort() {
                runCatching { out.close() }
                runCatching { contentResolver.delete(uri, null, null) }
            }
        }
    }

    /** Saves the current frame to Pictures/OpenDashcam. MediaStore needs no storage permission on API 29+. */
    private fun saveSnapshot() {
        source.takePicture()
        lifecycleScope.launch {
            val jpeg = withContext(Dispatchers.Default) {
                kotlinx.coroutines.delay(150)
                source.latestJpeg()
            } ?: run { toast("No frame yet"); return@launch }
            val name = "dashcam_" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")) + ".jpg"
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, name)
                        put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/OpenDashcam")
                    }
                    val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
                    contentResolver.openOutputStream(uri)!!.use { it.write(jpeg) }
                }.isSuccess
            }
            toast(if (ok) "Saved to Pictures/OpenDashcam" else "Couldn't save the snapshot")
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        const val ACTION_USB_PERMISSION = "io.github.rivasmario.opendashcam.USB_PERMISSION"
    }
}
