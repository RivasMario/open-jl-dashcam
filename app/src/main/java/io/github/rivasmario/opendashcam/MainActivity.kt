package io.github.rivasmario.opendashcam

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
import androidx.activity.result.contract.ActivityResultContracts
import android.Manifest
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.lifecycleScope
import io.github.rivasmario.opendashcam.cam.CameraSource
import io.github.rivasmario.opendashcam.cam.DemoCameraSource
import io.github.rivasmario.opendashcam.cam.UsbCameraSource
import io.github.rivasmario.opendashcam.ui.AppScreen
import io.github.rivasmario.opendashcam.usb.UsbBotIo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

class MainActivity : ComponentActivity() {
    private lateinit var settings: Settings
    private lateinit var usb: UsbManager
    private lateinit var source: CameraSource
    private lateinit var speed: SpeedFeed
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
        speed = SpeedFeed(this) { kmh -> source.setSpeedKmh(kmh) }

        setContent {
            AppScreen(
                source = source,
                settings = settings,
                onRequestPermission = ::requestUsbPermission,
                onSnapshot = ::saveSnapshot,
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
    override fun onStop() { speed.stop(); source.stop(); super.onStop() }

    private fun makeSource(): CameraSource =
        if (settings.demoMode) DemoCameraSource() else UsbCameraSource(usb) { settings.syncClockOnConnect }

    private fun requestUsbPermission() {
        val dev = UsbBotIo.findDashcam(usb) ?: return
        val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_USB_PERMISSION).setPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE)
        usb.requestPermission(dev, pi)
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
