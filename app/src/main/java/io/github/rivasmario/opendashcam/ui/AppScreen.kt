package io.github.rivasmario.opendashcam.ui

import android.content.pm.PackageManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.rivasmario.opendashcam.Settings
import io.github.rivasmario.opendashcam.StockApps
import io.github.rivasmario.opendashcam.cam.CamState
import io.github.rivasmario.opendashcam.cam.CameraSource

// Instrument-cluster palette: dark panel, amber accent, tell-tale red/green.
private val Bg = Color(0xFF0F1318)
private val Panel = Color(0xFF181E26)
private val PanelHi = Color(0xFF222A35)
private val Line = Color(0xFF2C3440)
private val Ink = Color(0xFFE4E8EE)
private val Muted = Color(0xFF8E98A6)
private val Amber = Color(0xFFF0A63A)
private val Red = Color(0xFFFF5A52)
private val Green = Color(0xFF5BD08A)

@Composable
fun AppScreen(
    source: CameraSource,
    settings: Settings,
    onRequestPermission: () -> Unit,
    onSnapshot: () -> Unit,
    onStampSpeedChanged: (Boolean) -> Unit,
    onDemoChanged: (Boolean) -> Unit,
) {
    var showSettings by rememberSaveable { mutableStateOf(false) }
    MaterialTheme(colorScheme = darkColorScheme(primary = Amber, background = Bg, surface = Panel)) {
        Box(Modifier.fillMaxSize().background(Bg).safeDrawingPadding()) {
            if (showSettings) SettingsScreen(settings, source, onBack = { showSettings = false }, onStampSpeedChanged = onStampSpeedChanged, onDemoChanged = onDemoChanged)
            else LiveScreen(source, onRequestPermission, onSnapshot, onOpenSettings = { showSettings = true })
        }
    }
}

@Composable
private fun LiveScreen(
    source: CameraSource,
    onRequestPermission: () -> Unit,
    onSnapshot: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val status by source.status.collectAsState()
    val state by source.state.collectAsState()
    val frame by source.frame.collectAsState()
    val fps by source.fps.collectAsState()
    val live = status is CameraSource.Status.Live

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth > maxHeight
        if (wide) {
            Row(Modifier.fillMaxSize().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    StatusBar(status, state, fps, onOpenSettings)
                    Viewport(Modifier.weight(1f).fillMaxWidth(), status, frame, onRequestPermission)
                }
                Controls(Modifier.width(132.dp).fillMaxHeight(), vertical = true, live, state, source, onSnapshot)
            }
        } else {
            Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                StatusBar(status, state, fps, onOpenSettings)
                Viewport(Modifier.fillMaxWidth().aspectRatio(16f / 9f), status, frame, onRequestPermission)
                Controls(Modifier.fillMaxWidth().height(120.dp), vertical = false, live, state, source, onSnapshot)
                Spacer(Modifier.weight(1f))
                PrivacyFooter()
            }
        }
    }
}

@Composable
private fun StatusBar(status: CameraSource.Status, state: CamState, fps: Float, onOpenSettings: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Panel).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Open Dashcam", color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
        val (label, color) = when (status) {
            is CameraSource.Status.Live -> (if (status.demo) "DEMO" else "LIVE") to (if (status.demo) Amber else Green)
            CameraSource.Status.Connecting -> "CONNECTING" to Amber
            CameraSource.Status.NeedsPermission -> "NEEDS USB ACCESS" to Amber
            CameraSource.Status.NoCamera -> "NO CAMERA" to Muted
            is CameraSource.Status.Error -> "ERROR" to Red
        }
        Pill(label, color)
        Spacer(Modifier.weight(1f))
        if (status is CameraSource.Status.Live) {
            Lamp("REC", state.recording, Red)
            Lamp("LOCK", state.locked, Amber)
            Lamp("MIC", !state.muted, Green)
            Lamp("SD", state.sdPresent && state.tfOk, Green)
            Text("%.0f fps".format(fps), color = Muted, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
        }
        Icon(Icons.Filled.Settings, contentDescription = "Settings", tint = Muted,
            modifier = Modifier.size(40.dp).clip(CircleShape).clickable(onClick = onOpenSettings).padding(8.dp))
    }
}

@Composable
private fun Pill(text: String, color: Color) {
    Text(text, color = color, fontSize = 12.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium,
        modifier = Modifier.clip(RoundedCornerShape(50)).background(color.copy(alpha = 0.14f)).padding(horizontal = 10.dp, vertical = 4.dp))
}

@Composable
private fun Lamp(text: String, on: Boolean, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Box(Modifier.size(9.dp).clip(CircleShape).background(if (on) color else Line))
        Text(text, color = if (on) Ink else Muted, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun Viewport(
    modifier: Modifier,
    status: CameraSource.Status,
    frame: android.graphics.Bitmap?,
    onRequestPermission: () -> Unit,
) {
    Box(modifier.clip(RoundedCornerShape(14.dp)).background(Color.Black).border(1.dp, Line, RoundedCornerShape(14.dp)),
        contentAlignment = Alignment.Center) {
        if (frame != null) {
            Image(frame.asImageBitmap(), contentDescription = "Live camera view",
                contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
        } else {
            val (icon, title, body) = when (status) {
                CameraSource.Status.NoCamera -> Triple(Icons.Filled.Usb, "Plug in the dashcam",
                    "The camera shows up as USB device 1902:3241. When Android asks which app to use, pick Open Dashcam and tap Always.")
                CameraSource.Status.NeedsPermission -> Triple(Icons.Filled.Usb, "Allow USB access", "Tap the button, then allow Open Dashcam to use the camera.")
                CameraSource.Status.Connecting -> Triple(Icons.Filled.Usb, "Connecting", "Reading the camera's sector map…")
                is CameraSource.Status.Error -> Triple(Icons.Filled.Usb, "Camera error", status.message)
                is CameraSource.Status.Live -> Triple(Icons.Filled.CameraAlt, "Waiting for the first frame", "")
            }
            Column(Modifier.padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(icon, contentDescription = null, tint = Amber, modifier = Modifier.size(44.dp))
                Text(title, color = Ink, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                if (body.isNotEmpty()) Text(body, color = Muted, fontSize = 15.sp)
                if (status == CameraSource.Status.NeedsPermission) BigButton("Allow USB access", Amber, onRequestPermission)
            }
        }
    }
}

@Composable
private fun Controls(
    modifier: Modifier,
    vertical: Boolean,
    enabled: Boolean,
    state: CamState,
    source: CameraSource,
    onSnapshot: () -> Unit,
) {
    @Composable fun buttons(m: Modifier) {
        ControlButton(m, if (state.recording) "Stop" else "Record", if (state.recording) Icons.Filled.Stop else Icons.Filled.FiberManualRecord,
            active = state.recording, activeColor = Red, enabled = enabled) { source.setRecording(!state.recording) }
        ControlButton(m, if (state.locked) "Protected" else "Protect clip", if (state.locked) Icons.Filled.Lock else Icons.Filled.LockOpen,
            active = state.locked, activeColor = Amber, enabled = enabled) { source.setLocked(!state.locked) }
        ControlButton(m, if (state.muted) "Mic off" else "Mic on", if (state.muted) Icons.Filled.MicOff else Icons.Filled.Mic,
            active = !state.muted, activeColor = Green, enabled = enabled) { source.setMuted(!state.muted) }
        ControlButton(m, "Snapshot", Icons.Filled.CameraAlt, active = false, activeColor = Amber, enabled = enabled, onClick = onSnapshot)
    }
    if (vertical) Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) { buttons(Modifier.weight(1f).fillMaxWidth()) }
    else Row(modifier, horizontalArrangement = Arrangement.spacedBy(12.dp)) { buttons(Modifier.weight(1f).fillMaxHeight()) }
}

@Composable
private fun ControlButton(
    modifier: Modifier, label: String, icon: ImageVector,
    active: Boolean, activeColor: Color, enabled: Boolean, onClick: () -> Unit,
) {
    val fg = when { !enabled -> Line; active -> activeColor; else -> Ink }
    Column(
        modifier.clip(RoundedCornerShape(14.dp))
            .background(if (active && enabled) activeColor.copy(alpha = 0.14f) else Panel)
            .border(1.dp, if (active && enabled) activeColor.copy(alpha = 0.6f) else Line, RoundedCornerShape(14.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(32.dp))
        Spacer(Modifier.height(6.dp))
        Text(label, color = if (enabled) Ink else Line, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun BigButton(label: String, color: Color, onClick: () -> Unit) {
    Text(label, color = Bg, fontWeight = FontWeight.SemiBold, fontSize = 16.sp,
        modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(color).clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 12.dp))
}

@Composable
private fun PrivacyFooter() {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(Icons.Filled.WifiOff, contentDescription = null, tint = Green, modifier = Modifier.size(18.dp))
        Text("No internet permission. Nothing leaves this device.", color = Muted, fontSize = 13.sp)
    }
}

@Composable
private fun SettingsScreen(
    settings: Settings,
    source: CameraSource,
    onBack: () -> Unit,
    onStampSpeedChanged: (Boolean) -> Unit,
    onDemoChanged: (Boolean) -> Unit,
) {
    val ctx = LocalContext.current
    var openOnAttach by remember { mutableStateOf(settings.openOnAttach) }
    var syncClock by remember { mutableStateOf(settings.syncClockOnConnect) }
    var demo by remember { mutableStateOf(settings.demoMode) }
    var stampSpeed by remember { mutableStateOf(settings.stampSpeed) }
    val status by source.status.collectAsState()
    val card by source.card.collectAsState()
    val stock = remember { StockApps.find(ctx) }
    val hasInternet = remember {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, PackageManager.GET_PERMISSIONS)
        info.requestedPermissions?.contains("android.permission.INTERNET") == true
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Filled.ArrowBack, contentDescription = "Back", tint = Ink,
                modifier = Modifier.size(44.dp).clip(CircleShape).clickable(onClick = onBack).padding(10.dp))
            Text("Settings", color = Ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
        }

        Card("Camera ownership") {
            if (stock.none { it.enabled }) {
                StatusLine(Green, "This app is the only one that handles the dashcam.")
            } else {
                stock.filter { it.enabled }.forEach { app ->
                    StatusLine(Red, "${app.label} (${app.pkg}) is still enabled and will fight for the camera.")
                    Text("Open its App info and tap Disable. If Disable is greyed out, tap \"Open by default\" and clear defaults, then pick Open Dashcam with \"Always\" next time you plug in the camera.",
                        color = Muted, fontSize = 14.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        BigButton("Open ${app.label} App info", Amber) { StockApps.openAppInfo(ctx, app.pkg) }
                    }
                    Text("From a computer: ${StockApps.adbDisableCommand(app.pkg)}", color = Muted, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
                }
            }
            stock.filter { !it.enabled }.forEach { StatusLine(Green, "${it.label} is installed but disabled.") }
        }

        Card("When the camera connects") {
            Toggle("Open this app", "Off by default, so the camera never covers CarPlay or maps when you start the car.", openOnAttach) {
                openOnAttach = it; settings.openOnAttach = it
            }
            Toggle("Set the camera's clock", "Copies the head unit's date and time to the camera so clip timestamps are right.", syncClock) {
                syncClock = it; settings.syncClockOnConnect = it
            }
        }

        Card("Camera") {
            val live = status as? CameraSource.Status.Live
            StatusLine(if (live != null) Green else Muted, when {
                live == null -> "Not connected."
                live.demo -> "Demo feed (no camera attached)."
                else -> "Connected. ID ${live.uid ?: "unknown"}"
            })
            card?.let { (total, free) ->
                StatusLine(Green, "SD card: capacity $total, free $free (raw values from the camera)")
            }
            Toggle("Stamp speed on video", "Sends your GPS speed to the camera so it appears on recordings. Speed only, never your location. Asks for location access.", stampSpeed) {
                stampSpeed = it; onStampSpeedChanged(it)
            }
        }

        Card("Privacy") {
            StatusLine(if (hasInternet) Red else Green,
                if (hasInternet) "This build requests internet access." else "No internet permission. Android blocks every network connection from this app.")
            StatusLine(Green, "USB access to the dashcam. Location only if you turn on the speed stamp. Snapshots go to Pictures/OpenDashcam.")
        }

        Card("Demo") {
            Toggle("Demo feed", "Shows a test road scene so you can try the app without a camera.", demo) {
                demo = it; onDemoChanged(it)
            }
        }
        Text("Open Dashcam 0.1.0 · github.com/RivasMario/open-jl-dashcam", color = Muted, fontSize = 12.sp)
    }
}

@Composable
private fun Card(title: String, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Panel).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(title.uppercase(), color = Amber, fontSize = 12.sp, fontFamily = FontFamily.Monospace, letterSpacing = 1.2.sp)
        content()
    }
}

@Composable
private fun StatusLine(color: Color, text: String) {
    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.padding(top = 6.dp).size(10.dp).clip(CircleShape).background(color))
        Text(text, color = Ink, fontSize = 15.sp)
    }
}

@Composable
private fun Toggle(title: String, body: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { onChange(!value) }.padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            Text(body, color = Muted, fontSize = 14.sp)
        }
        Switch(value, onCheckedChange = onChange,
            colors = SwitchDefaults.colors(checkedThumbColor = Bg, checkedTrackColor = Amber, uncheckedTrackColor = PanelHi))
    }
}
