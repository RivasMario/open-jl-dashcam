package io.github.rivasmario.opendashcam.ui

import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SdStorage
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.rivasmario.opendashcam.Settings
import io.github.rivasmario.opendashcam.StockApps
import io.github.rivasmario.opendashcam.cam.CamState
import io.github.rivasmario.opendashcam.cam.CameraClip
import io.github.rivasmario.opendashcam.cam.CameraSource
import io.github.rivasmario.opendashcam.cam.ClipKind
import io.github.rivasmario.opendashcam.sync.ClipSyncController
import io.github.rivasmario.opendashcam.sync.SyncSettings
import io.github.rivasmario.opendashcam.sync.SyncState
import kotlinx.coroutines.CoroutineScope

// High-contrast car-cockpit palette: dark matte panel, warm amber accent, clear red/green tell-tales.
private val Bg = Color(0xFF0F1318)
private val Panel = Color(0xFF181E26)
private val PanelHi = Color(0xFF222A35)
private val Line = Color(0xFF333D4B)
private val Ink = Color(0xFFEDF1F7)
private val Muted = Color(0xFF9DA7B5)
private val Amber = Color(0xFFF5AD42)
private val Red = Color(0xFFFF665E)
private val Green = Color(0xFF5BD08A)

private const val ROUTE_LIVE = "live"
private const val ROUTE_CLIPS = "clips"
private const val ROUTE_SETTINGS = "settings"

private const val FILTER_ALL = "all"
private const val FILTER_LOCKED = "locked"
private const val FILTER_PHOTOS = "photos"

@Composable
fun AppScreen(
    source: CameraSource,
    settings: Settings,
    syncController: ClipSyncController,
    onRequestPermission: () -> Unit,
    onSnapshot: () -> Unit,
    onDownloadClip: (CameraClip) -> Unit,
    onStampSpeedChanged: (Boolean) -> Unit,
    onCameraStampChanged: (Boolean) -> Unit,
    onDemoChanged: (Boolean) -> Unit,
) {
    var route by rememberSaveable { mutableStateOf(ROUTE_LIVE) }
    val appScope = rememberCoroutineScope()
    val status by source.status.collectAsState()

    LaunchedEffect(source, status is CameraSource.Status.Live) {
        if (syncController.isSupported && status is CameraSource.Status.Live && syncController.loadConfig().enabled) {
            syncController.triggerSync(source, appScope, manual = false)
        }
    }

    BackHandler(enabled = route != ROUTE_LIVE) {
        route = ROUTE_LIVE
    }

    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Amber,
            onPrimary = Bg,
            background = Bg,
            onBackground = Ink,
            surface = Panel,
            onSurface = Ink,
            error = Red,
        )
    ) {
        Box(Modifier.fillMaxSize().background(Bg).safeDrawingPadding()) {
            when (route) {
                ROUTE_SETTINGS -> SettingsScreen(
                    settings = settings,
                    source = source,
                    syncController = syncController,
                    syncScope = appScope,
                    onBack = { route = ROUTE_LIVE },
                    onStampSpeedChanged = onStampSpeedChanged,
                    onCameraStampChanged = onCameraStampChanged,
                    onDemoChanged = onDemoChanged,
                )
                ROUTE_CLIPS -> ClipBrowserScreen(
                    source = source,
                    onBack = { route = ROUTE_LIVE },
                    onPlayClip = { clip -> source.playClip(clip); route = ROUTE_LIVE },
                    onDownloadClip = onDownloadClip,
                )
                else -> LiveScreen(
                    source = source,
                    isSyncFlavor = syncController.isSupported,
                    onRequestPermission = onRequestPermission,
                    onSnapshot = onSnapshot,
                    onOpenClips = { route = ROUTE_CLIPS },
                    onOpenSettings = { route = ROUTE_SETTINGS },
                )
            }
        }
    }
}

@Composable
private fun LiveScreen(
    source: CameraSource,
    isSyncFlavor: Boolean,
    onRequestPermission: () -> Unit,
    onSnapshot: () -> Unit,
    onOpenClips: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val status by source.status.collectAsState()
    val state by source.state.collectAsState()
    val frame by source.frame.collectAsState()
    val fps by source.fps.collectAsState()
    val playing by source.playingClip.collectAsState()
    val live = status is CameraSource.Status.Live

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth > maxHeight
        if (wide) {
            Row(Modifier.fillMaxSize().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    StatusBar(status, state, fps, live, compact = false, onOpenClips, onOpenSettings, playing)
                    Viewport(Modifier.weight(1f).fillMaxWidth(), status, frame, onRequestPermission)
                }
                Controls(Modifier.width(136.dp).fillMaxHeight(), vertical = true, live, state, source, onSnapshot)
            }
        } else {
            Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                StatusBar(status, state, fps, live, compact = true, onOpenClips, onOpenSettings, playing)
                Viewport(Modifier.fillMaxWidth().aspectRatio(16f / 9f), status, frame, onRequestPermission)
                Controls(Modifier.fillMaxWidth().height(120.dp), vertical = false, live, state, source, onSnapshot)
                Spacer(Modifier.weight(1f))
                PrivacyFooter(isSyncFlavor = isSyncFlavor)
            }
        }
    }
}

@Composable
private fun StatusBar(
    status: CameraSource.Status,
    state: CamState,
    fps: Float,
    clipsEnabled: Boolean,
    compact: Boolean,
    onOpenClips: () -> Unit,
    onOpenSettings: () -> Unit,
    playing: String? = null,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Panel)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Open Dashcam", color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, maxLines = 1)
            val (label, color) = when (status) {
                is CameraSource.Status.Live -> when {
                    playing != null -> "PLAYBACK" to Amber
                    status.demo -> "DEMO" to Amber
                    else -> "LIVE" to Green
                }
                CameraSource.Status.Connecting -> "CONNECTING" to Amber
                CameraSource.Status.NeedsPermission -> "NEEDS USB" to Amber
                CameraSource.Status.NoCamera -> "NO CAMERA" to Muted
                is CameraSource.Status.Error -> "ERROR" to Red
            }
            Pill(label, color)
            Spacer(Modifier.weight(1f))
            if (!compact && status is CameraSource.Status.Live) {
                Lamp("REC", state.recording, Red)
                Lamp("LOCK", state.locked, Amber)
                Lamp("MIC", !state.muted, Green)
                Lamp("SD", state.sdPresent && state.tfOk, Green)
                Text("%.0f fps".format(fps), color = Muted, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
            }
            Row(
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (clipsEnabled) PanelHi else Bg)
                    .border(1.dp, if (clipsEnabled) Amber.copy(alpha = 0.5f) else Line, RoundedCornerShape(10.dp))
                    .clickable(enabled = clipsEnabled, role = Role.Button, onClick = onOpenClips)
                    .semantics { contentDescription = "Open clip browser" }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(Icons.Filled.Folder, contentDescription = null, tint = if (clipsEnabled) Amber else Line, modifier = Modifier.size(22.dp))
                Text("Clips", color = if (clipsEnabled) Ink else Line, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            }
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onOpenSettings)
                    .semantics { contentDescription = "Open settings" },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Filled.Settings, contentDescription = null, tint = Ink, modifier = Modifier.size(26.dp))
            }
        }
        if (compact && status is CameraSource.Status.Live) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Lamp("REC", state.recording, Red)
                Lamp("LOCK", state.locked, Amber)
                Lamp("MIC", !state.muted, Green)
                Lamp("SD", state.sdPresent && state.tfOk, Green)
                Spacer(Modifier.weight(1f))
                Text("%.0f fps".format(fps), color = Muted, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun Pill(text: String, color: Color) {
    Text(
        text,
        color = color,
        fontSize = 12.sp,
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(color.copy(alpha = 0.16f))
            .padding(horizontal = 10.dp, vertical = 4.dp),
    )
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
    Box(
        modifier
            .clip(RoundedCornerShape(14.dp))
            .background(Color.Black)
            .border(1.dp, Line, RoundedCornerShape(14.dp)),
        contentAlignment = Alignment.Center,
    ) {
        if (frame != null) {
            Image(
                frame.asImageBitmap(),
                contentDescription = "Live dashcam video feed",
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            val (icon, title, body) = when (status) {
                CameraSource.Status.NoCamera -> Triple(
                    Icons.Filled.Usb,
                    "Plug in the dashcam",
                    "The camera shows up as USB device 1902:3241. When Android asks which app to use, pick Open Dashcam and tap Always.",
                )
                CameraSource.Status.NeedsPermission -> Triple(
                    Icons.Filled.Usb,
                    "Allow USB access",
                    "Tap the button, then allow Open Dashcam to use the camera.",
                )
                CameraSource.Status.Connecting -> Triple(
                    Icons.Filled.Usb,
                    "Connecting",
                    "Reading the camera's sector map…",
                )
                is CameraSource.Status.Error -> Triple(Icons.Filled.Usb, "Camera error", status.message)
                is CameraSource.Status.Live -> Triple(Icons.Filled.CameraAlt, "Waiting for the first frame", "")
            }
            Column(
                Modifier.padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(icon, contentDescription = null, tint = Amber, modifier = Modifier.size(44.dp))
                Text(title, color = Ink, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                if (body.isNotEmpty()) Text(body, color = Muted, fontSize = 15.sp)
                if (status == CameraSource.Status.NeedsPermission) {
                    BigButton("Allow USB access", Amber, onClick = onRequestPermission)
                }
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
    val playing by source.playingClip.collectAsState()
    val paused by source.playbackPaused.collectAsState()
    @Composable
    fun playbackButtons(m: Modifier) {
        ControlButton(
            m,
            if (paused) "Play" else "Pause",
            if (paused) Icons.Filled.PlayArrow else Icons.Filled.Pause,
            active = !paused,
            activeColor = Green,
            enabled = enabled,
            contentDesc = if (paused) "Resume playback" else "Pause playback",
        ) { source.setPlaybackPaused(!paused) }
        ControlButton(
            m,
            "Live",
            Icons.Filled.Videocam,
            active = false,
            activeColor = Red,
            enabled = enabled,
            contentDesc = "Stop playback and return to live video",
        ) { source.stopPlayback() }
    }
    @Composable
    fun buttons(m: Modifier) {
        if (playing != null) { playbackButtons(m); return }
        ControlButton(
            m,
            if (state.recording) "Stop" else "Record",
            if (state.recording) Icons.Filled.Stop else Icons.Filled.FiberManualRecord,
            active = state.recording,
            activeColor = Red,
            enabled = enabled,
            contentDesc = if (state.recording) "Stop recording" else "Start recording",
        ) { source.setRecording(!state.recording) }
        ControlButton(
            m,
            if (state.locked) "Protected" else "Protect clip",
            if (state.locked) Icons.Filled.Lock else Icons.Filled.LockOpen,
            active = state.locked,
            activeColor = Amber,
            enabled = enabled,
            contentDesc = if (state.locked) "Unprotect current clip" else "Protect current clip",
        ) { source.setLocked(!state.locked) }
        ControlButton(
            m,
            if (state.muted) "Mic off" else "Mic on",
            if (state.muted) Icons.Filled.MicOff else Icons.Filled.Mic,
            active = !state.muted,
            activeColor = Green,
            enabled = enabled,
            contentDesc = if (state.muted) "Unmute microphone" else "Mute microphone",
        ) { source.setMuted(!state.muted) }
        ControlButton(
            m,
            "Snapshot",
            Icons.Filled.CameraAlt,
            active = false,
            activeColor = Amber,
            enabled = enabled,
            contentDesc = "Save snapshot photo",
            onClick = onSnapshot,
        )
    }
    if (vertical) Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) { buttons(Modifier.weight(1f).fillMaxWidth()) }
    else Row(modifier, horizontalArrangement = Arrangement.spacedBy(12.dp)) { buttons(Modifier.weight(1f).fillMaxHeight()) }
}

@Composable
private fun ControlButton(
    modifier: Modifier,
    label: String,
    icon: ImageVector,
    active: Boolean,
    activeColor: Color,
    enabled: Boolean,
    contentDesc: String,
    onClick: () -> Unit,
) {
    val fg = when {
        !enabled -> Line
        active -> activeColor
        else -> Ink
    }
    Column(
        modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (active && enabled) activeColor.copy(alpha = 0.16f) else Panel)
            .border(1.dp, if (active && enabled) activeColor.copy(alpha = 0.65f) else Line, RoundedCornerShape(14.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = contentDesc }
            .padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(32.dp))
        Spacer(Modifier.height(6.dp))
        Text(label, color = if (enabled) Ink else Line, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

@Composable
private fun BigButton(
    label: String,
    color: Color,
    enabled: Boolean = true,
    textColor: Color = Bg,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (enabled) color else PanelHi)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (enabled) textColor else Muted,
            fontWeight = FontWeight.SemiBold,
            fontSize = 16.sp,
        )
    }
}

@Composable
private fun PrivacyFooter(isSyncFlavor: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (isSyncFlavor) {
            Icon(Icons.Filled.CloudUpload, contentDescription = null, tint = Amber, modifier = Modifier.size(18.dp))
            Text("Home-sync build — uploads only to your own WebDAV server & optional webhook.", color = Muted, fontSize = 13.sp)
        } else {
            Icon(Icons.Filled.WifiOff, contentDescription = null, tint = Green, modifier = Modifier.size(18.dp))
            Text("Offline by design — no internet permission. Nothing leaves this device.", color = Muted, fontSize = 13.sp)
        }
    }
}

@Composable
private fun ClipBrowserScreen(
    source: CameraSource,
    onBack: () -> Unit,
    onPlayClip: (CameraClip) -> Unit,
    onDownloadClip: (CameraClip) -> Unit,
) {
    val clips by source.clips.collectAsState()
    val loading by source.clipsLoading.collectAsState()
    val error by source.clipsError.collectAsState()
    val download by source.download.collectAsState()
    val state by source.state.collectAsState()
    val status by source.status.collectAsState()

    var filter by rememberSaveable { mutableStateOf(FILTER_ALL) }
    var pendingDelete by remember { mutableStateOf<CameraClip?>(null) }

    LaunchedEffect(Unit) {
        source.refreshClips()
    }

    val lockedCount = remember(clips) { clips.count { it.isLocked } }
    val photoCount = remember(clips) { clips.count { it.isPhoto } }
    val filtered = remember(clips, filter) {
        when (filter) {
            FILTER_LOCKED -> clips.filter { it.isLocked }
            FILTER_PHOTOS -> clips.filter { it.isPhoto }
            else -> clips
        }
    }
    val isDownloading = download is CameraSource.DownloadState.Running

    Column(
        Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Header bar with car-safe 48dp buttons
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Panel)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onBack)
                    .semantics { contentDescription = "Back to live camera" },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, tint = Ink, modifier = Modifier.size(26.dp))
            }
            Column(Modifier.weight(1f)) {
                Text("Clips on SD card", color = Ink, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                val sub = when {
                    (status as? CameraSource.Status.Live)?.demo == true -> "Demo SD card · ${clips.size} items"
                    !state.sdPresent -> "No SD card detected"
                    else -> "${clips.size} items"
                }
                Text(sub, color = Muted, fontSize = 13.sp)
            }
            Row(
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(PanelHi)
                    .border(1.dp, Line, RoundedCornerShape(10.dp))
                    .clickable(enabled = !loading && !isDownloading, role = Role.Button) { source.refreshClips() }
                    .semantics { contentDescription = "Refresh clip list" }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (loading) {
                    CircularProgressIndicator(color = Amber, strokeWidth = 2.5.dp, modifier = Modifier.size(18.dp))
                } else {
                    Icon(Icons.Filled.Refresh, contentDescription = null, tint = Amber, modifier = Modifier.size(20.dp))
                }
                Text("Refresh", color = Ink, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            }
        }

        // Large car-safe filter tabs
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            FilterTab(
                modifier = Modifier.weight(1f),
                label = "All (${clips.size})",
                selected = filter == FILTER_ALL,
                accent = Amber,
                onClick = { filter = FILTER_ALL },
            )
            FilterTab(
                modifier = Modifier.weight(1f),
                label = "Locked ($lockedCount)",
                selected = filter == FILTER_LOCKED,
                accent = Amber,
                onClick = { filter = FILTER_LOCKED },
            )
            FilterTab(
                modifier = Modifier.weight(1f),
                label = "Photos ($photoCount)",
                selected = filter == FILTER_PHOTOS,
                accent = Green,
                onClick = { filter = FILTER_PHOTOS },
            )
        }

        // Download status / progress banner
        DownloadBanner(
            state = download,
            onCancel = { source.cancelDownload() },
            onDismiss = { source.clearDownloadStatus() },
        )

        if (error != null) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Red.copy(alpha = 0.14f))
                    .border(1.dp, Red.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(Icons.Filled.Warning, contentDescription = null, tint = Red, modifier = Modifier.size(22.dp))
                Text(error ?: "", color = Ink, fontSize = 14.sp, modifier = Modifier.weight(1f))
            }
        }

        when {
            loading && clips.isEmpty() -> {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        CircularProgressIndicator(color = Amber, strokeWidth = 3.dp, modifier = Modifier.size(36.dp))
                        Text("Reading SD card directory…", color = Muted, fontSize = 15.sp)
                    }
                }
            }
            filtered.isEmpty() -> {
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Panel)
                        .border(1.dp, Line, RoundedCornerShape(14.dp))
                        .padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Filled.SdStorage, contentDescription = null, tint = Muted, modifier = Modifier.size(40.dp))
                        Text(
                            if (clips.isEmpty()) "No clips found on SD card" else "No clips match this filter",
                            color = Ink,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            if (clips.isEmpty()) "Record video or tap Refresh to query the camera."
                            else "Switch to All to see every file on the card.",
                            color = Muted,
                            fontSize = 14.sp,
                        )
                    }
                }
            }
            else -> {
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 12.dp),
                ) {
                    items(filtered, key = { "${it.index}:${it.name}" }) { clip ->
                        ClipRow(
                            clip = clip,
                            actionsEnabled = !isDownloading,
                            onDownload = { onDownloadClip(clip) },
                            onPlay = { onPlayClip(clip) },
                            onToggleLock = { source.toggleClipLock(clip) },
                            onDelete = { pendingDelete = clip },
                        )
                    }
                }
            }
        }
    }

    pendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            containerColor = Panel,
            titleContentColor = Ink,
            textContentColor = Ink,
            icon = { Icon(Icons.Filled.Delete, contentDescription = null, tint = Red, modifier = Modifier.size(28.dp)) },
            title = { Text("Delete clip?", fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Remove ${target.name} (${target.formattedTimestamp()}) from the dashcam's SD card?", color = Ink, fontSize = 15.sp)
                    if (target.isLocked) {
                        Text("This clip is currently marked as protected.", color = Amber, fontSize = 14.sp)
                    }
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingDelete = null },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text("Cancel", color = Ink, fontSize = 15.sp)
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        source.deleteClip(target)
                        pendingDelete = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Red, contentColor = Bg),
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text("Delete", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                }
            },
        )
    }
}

@Composable
private fun FilterTab(
    modifier: Modifier,
    label: String,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .heightIn(min = 52.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) accent.copy(alpha = 0.18f) else Panel)
            .border(1.dp, if (selected) accent else Line, RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (selected) accent else Ink,
            fontSize = 15.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun DownloadBanner(
    state: CameraSource.DownloadState,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    when (state) {
        CameraSource.DownloadState.Idle -> Unit
        is CameraSource.DownloadState.Running -> {
            val fraction = if (state.totalBytes > 0L) {
                (state.bytesRead.toFloat() / state.totalBytes.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
            val pct = (fraction * 100f).toInt()
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Panel)
                    .border(1.dp, Amber.copy(alpha = 0.6f), RoundedCornerShape(12.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(Icons.Filled.Download, contentDescription = null, tint = Amber, modifier = Modifier.size(22.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Downloading ${state.clipName}", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        val progressText = if (state.totalBytes > 0L) {
                            "${formatBytes(state.bytesRead)} / ${formatBytes(state.totalBytes)} ($pct%)"
                        } else {
                            "Opening clip on camera…"
                        }
                        Text(progressText, color = Muted, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
                    }
                    BigButton("Cancel", PanelHi, textColor = Ink, onClick = onCancel)
                }
                if (state.totalBytes > 0L) {
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
                        color = Amber,
                        trackColor = PanelHi,
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
                        color = Amber,
                        trackColor = PanelHi,
                    )
                }
            }
        }
        is CameraSource.DownloadState.Done -> {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Green.copy(alpha = 0.14f))
                    .border(1.dp, Green.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = Green, modifier = Modifier.size(22.dp))
                Column(Modifier.weight(1f)) {
                    Text("Saved ${state.clipName}", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text(state.savedLocation, color = Muted, fontSize = 13.sp)
                }
                Box(
                    Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClick = onDismiss)
                        .semantics { contentDescription = "Dismiss download notice" },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Filled.Close, contentDescription = null, tint = Ink, modifier = Modifier.size(22.dp))
                }
            }
        }
        is CameraSource.DownloadState.Failed -> {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Red.copy(alpha = 0.14f))
                    .border(1.dp, Red.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(Icons.Filled.Warning, contentDescription = null, tint = Red, modifier = Modifier.size(22.dp))
                Column(Modifier.weight(1f)) {
                    Text("Couldn't download ${state.clipName}", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text(state.message, color = Muted, fontSize = 13.sp)
                }
                Box(
                    Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClick = onDismiss)
                        .semantics { contentDescription = "Dismiss error notice" },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Filled.Close, contentDescription = null, tint = Ink, modifier = Modifier.size(22.dp))
                }
            }
        }
    }
}

@Composable
private fun ClipRow(
    clip: CameraClip,
    actionsEnabled: Boolean,
    onDownload: () -> Unit,
    onPlay: () -> Unit,
    onToggleLock: () -> Unit,
    onDelete: () -> Unit,
) {
    val (typeIcon, typeColor, typeTag) = when (clip.kind) {
        ClipKind.LOCKED_VIDEO -> Triple(Icons.Filled.Lock, Amber, "LOCKED")
        ClipKind.PHOTO -> Triple(Icons.Filled.Image, Green, "PHOTO")
        ClipKind.VIDEO -> Triple(Icons.Filled.Videocam, Red, "VIDEO")
        ClipKind.OTHER -> Triple(Icons.Filled.Folder, Muted, "FILE")
    }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Panel)
            .border(1.dp, if (clip.isLocked) Amber.copy(alpha = 0.45f) else Line, RoundedCornerShape(14.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(
                Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(typeColor.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(typeIcon, contentDescription = null, tint = typeColor, modifier = Modifier.size(24.dp))
            }
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        clip.name,
                        color = Ink,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Pill(typeTag, typeColor)
                    if (clip.rearChannel) Pill("REAR", Muted)
                }
                Text(clip.formattedTimestamp(), color = Muted, fontSize = 14.sp, fontFamily = FontFamily.Monospace)
            }
        }

        // Large car-safe action row
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!clip.isPhoto) {
                ClipActionButton(
                    modifier = Modifier.weight(1f),
                    label = "Play",
                    icon = Icons.Filled.PlayArrow,
                    tint = Green,
                    enabled = actionsEnabled,
                    contentDesc = "Play ${clip.name}",
                    onClick = onPlay,
                )
            }
            ClipActionButton(
                modifier = Modifier.weight(1f),
                label = "Save",
                icon = Icons.Filled.Download,
                tint = Amber,
                enabled = actionsEnabled,
                contentDesc = "Download ${clip.name} to device",
                onClick = onDownload,
            )
            if (!clip.isPhoto) {
                ClipActionButton(
                    modifier = Modifier.weight(1f),
                    label = if (clip.isLocked) "Unlock" else "Lock",
                    icon = if (clip.isLocked) Icons.Filled.LockOpen else Icons.Filled.Lock,
                    tint = if (clip.isLocked) Ink else Amber,
                    enabled = actionsEnabled,
                    contentDesc = if (clip.isLocked) "Unlock ${clip.name}" else "Lock ${clip.name}",
                    onClick = onToggleLock,
                )
            }
            ClipActionButton(
                modifier = Modifier.weight(1f),
                label = "Delete",
                icon = Icons.Filled.Delete,
                tint = Red,
                enabled = actionsEnabled,
                contentDesc = "Delete ${clip.name} from SD card",
                onClick = onDelete,
            )
        }
    }
}

@Composable
private fun ClipActionButton(
    modifier: Modifier,
    label: String,
    icon: ImageVector,
    tint: Color,
    enabled: Boolean,
    contentDesc: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(PanelHi)
            .border(1.dp, if (enabled) tint.copy(alpha = 0.4f) else Line, RoundedCornerShape(10.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = contentDesc }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = if (enabled) tint else Line, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(6.dp))
        Text(label, color = if (enabled) Ink else Line, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

@Composable
private fun SettingsScreen(
    settings: Settings,
    source: CameraSource,
    syncController: ClipSyncController,
    syncScope: CoroutineScope,
    onBack: () -> Unit,
    onStampSpeedChanged: (Boolean) -> Unit,
    onCameraStampChanged: (Boolean) -> Unit,
    onDemoChanged: (Boolean) -> Unit,
) {
    val ctx = LocalContext.current
    var openOnAttach by remember { mutableStateOf(settings.openOnAttach) }
    var syncClock by remember { mutableStateOf(settings.syncClockOnConnect) }
    var demo by remember { mutableStateOf(settings.demoMode) }
    var stampSpeed by remember { mutableStateOf(settings.stampSpeed) }
    var formatConfirmStep by remember { mutableIntStateOf(0) }
    val status by source.status.collectAsState()
    val state by source.state.collectAsState()
    val card by source.card.collectAsState()
    val stock = remember { StockApps.find(ctx) }
    val hasInternet = remember {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, PackageManager.GET_PERMISSIONS)
        info.requestedPermissions?.contains("android.permission.INTERNET") == true
    }
    val appVersion = remember {
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: "0.3.0"
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onBack)
                    .semantics { contentDescription = "Back to live camera" },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, tint = Ink, modifier = Modifier.size(26.dp))
            }
            Text("Settings", color = Ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
        }

        Card("Camera ownership") {
            if (stock.none { it.enabled }) {
                StatusLine(Green, "This app is the only one that handles the dashcam.")
            } else {
                stock.filter { it.enabled }.forEach { app ->
                    StatusLine(Red, "${app.label} (${app.pkg}) is still enabled and will fight for the camera.")
                    Text(
                        "Open its App info and tap Disable. If Disable is greyed out, tap \"Open by default\" and clear defaults, then pick Open Dashcam with \"Always\" next time you plug in the camera.",
                        color = Muted,
                        fontSize = 14.sp,
                    )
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

        Card("Camera & SD card") {
            val live = status as? CameraSource.Status.Live
            StatusLine(
                if (live != null) Green else Muted,
                when {
                    live == null -> "Not connected."
                    live.demo -> "Demo feed (no camera attached)."
                    else -> "Connected. ID ${live.uid ?: "unknown"}"
                },
            )
            if (live != null && state.firmwareVersion.isNotEmpty()) {
                StatusLine(Muted, "Camera firmware: ${state.firmwareVersion}")
            }
            card?.let { (total, free) ->
                StatusLine(Green, "SD card: capacity $total, free $free (raw values from camera)")
            }
            if (state.formatting) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    CircularProgressIndicator(color = Amber, strokeWidth = 2.5.dp, modifier = Modifier.size(18.dp))
                    Text("Formatting SD card…", color = Amber, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                }
            }
            Toggle(
                "Log GPS speed",
                "Saves your speed to a subtitle file next to each hour of driving, and sends it to the camera's stamp. Speed only, never your location. Asks for location access.",
                stampSpeed,
            ) {
                stampSpeed = it; onStampSpeedChanged(it)
            }
            var mph by remember { mutableStateOf(settings.speedMph) }
            Toggle(
                "Speed log in mph",
                if (mph) "The speed log uses miles per hour. Turn off for km/h." else "The speed log uses km/h. Turn on for miles per hour.",
                mph,
            ) {
                mph = it; settings.speedMph = it
            }
            var camStamp by remember { mutableStateOf(settings.cameraStamp) }
            Toggle(
                "Camera date and speed stamp",
                "The camera burns the date and speed into the video, always labelled km/h. Turn off for a clean picture; the speed log keeps the real speed.",
                camStamp,
            ) {
                camStamp = it; settings.cameraStamp = it; onCameraStampChanged(it)
            }
            val canFormat = live != null && state.sdPresent && !state.formatting
            Row(
                Modifier.fillMaxWidth().padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Format SD card", color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                    Text("Erases all videos, locked clips, and photos on the camera's SD card.", color = Muted, fontSize = 14.sp)
                }
                BigButton(
                    label = "Format",
                    color = Red,
                    enabled = canFormat,
                    textColor = Bg,
                    onClick = { formatConfirmStep = 1 },
                )
            }
        }

        if (syncController.isSupported) {
            HomeSyncCard(
                syncController = syncController,
                source = source,
                syncScope = syncScope,
            )
        }

        Card("App info & privacy") {
            if (syncController.isSupported) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(Icons.Filled.CloudUpload, contentDescription = null, tint = Amber, modifier = Modifier.size(22.dp))
                    Text(
                        "Home-sync build — opt-in server off-load",
                        color = Amber,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                StatusLine(
                    Green,
                    "Home-sync build — network access is used only to upload clips to your own WebDAV server and optional push webhook.",
                )
                StatusLine(
                    Green,
                    "Permissions: USB host for the dashcam, optional GPS speed-only, plus network & notifications for your home server. Zero analytics or third-party cloud.",
                )
            } else {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(Icons.Filled.WifiOff, contentDescription = null, tint = if (hasInternet) Red else Green, modifier = Modifier.size(22.dp))
                    Text(
                        if (hasInternet) "Warning: build requests internet access."
                        else "Offline by design — no internet permission",
                        color = if (hasInternet) Red else Green,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                StatusLine(
                    if (hasInternet) Red else Green,
                    if (hasInternet) "This build declares android.permission.INTERNET."
                    else "Android blocks every network socket from this app at the OS level. Zero analytics, zero telemetry, zero cloud servers.",
                )
                StatusLine(
                    Green,
                    "Permissions: USB host for the dashcam, plus optional GPS speed-only (off by default, coordinates never sent or stored).",
                )
            }
            StatusLine(
                Green,
                "Saved files stay local: snapshots and photos in Pictures/OpenDashcam, downloaded video clips in Download/OpenDashcam.",
            )
            Row(
                Modifier.fillMaxWidth().padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Icons.Filled.Info, contentDescription = null, tint = Muted, modifier = Modifier.size(18.dp))
                Text(
                    "Open Dashcam $appVersion · Open-source (MIT) · github.com/RivasMario/open-jl-dashcam",
                    color = Muted,
                    fontSize = 13.sp,
                )
            }
        }

        Card("Demo") {
            Toggle("Demo feed", "Shows a test road scene and sample SD clips so you can try every feature without a camera.", demo) {
                demo = it; onDemoChanged(it)
            }
        }
    }

    // Two-step confirmation for Format SD Card
    if (formatConfirmStep == 1) {
        AlertDialog(
            onDismissRequest = { formatConfirmStep = 0 },
            containerColor = Panel,
            titleContentColor = Ink,
            textContentColor = Ink,
            icon = { Icon(Icons.Filled.SdStorage, contentDescription = null, tint = Amber, modifier = Modifier.size(28.dp)) },
            title = { Text("Format SD card? (Step 1 of 2)", fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    "Formatting wipes every normal video, locked/protected clip, and photo on the dashcam's SD card. Download any clips you want to keep before continuing.",
                    color = Ink,
                    fontSize = 15.sp,
                )
            },
            dismissButton = {
                TextButton(onClick = { formatConfirmStep = 0 }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Cancel", color = Ink, fontSize = 15.sp)
                }
            },
            confirmButton = {
                Button(
                    onClick = { formatConfirmStep = 2 },
                    colors = ButtonDefaults.buttonColors(containerColor = Amber, contentColor = Bg),
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text("Continue", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                }
            },
        )
    } else if (formatConfirmStep == 2) {
        AlertDialog(
            onDismissRequest = { formatConfirmStep = 0 },
            containerColor = Panel,
            titleContentColor = Ink,
            textContentColor = Ink,
            icon = { Icon(Icons.Filled.Warning, contentDescription = null, tint = Red, modifier = Modifier.size(28.dp)) },
            title = { Text("Erase everything? (Step 2 of 2)", fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    "All recordings and locked clips on the camera's SD card will be permanently erased. This cannot be undone.",
                    color = Ink,
                    fontSize = 15.sp,
                )
            },
            dismissButton = {
                TextButton(onClick = { formatConfirmStep = 0 }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Cancel", color = Ink, fontSize = 15.sp)
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        formatConfirmStep = 0
                        source.formatSd()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Red, contentColor = Bg),
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text("Erase SD card", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                }
            },
        )
    }
}

@Composable
private fun HomeSyncCard(
    syncController: ClipSyncController,
    source: CameraSource,
    syncScope: CoroutineScope,
) {
    val initial = remember { syncController.loadConfig() }
    var enabled by remember { mutableStateOf(initial.enabled) }
    var webDavUrl by remember { mutableStateOf(initial.webDavUrl) }
    var username by remember { mutableStateOf(initial.username) }
    var password by remember { mutableStateOf(initial.password) }
    var homeSsid by remember { mutableStateOf(initial.homeSsid) }
    var protectedOnly by remember { mutableStateOf(initial.protectedOnly) }
    var allowCellular by remember { mutableStateOf(initial.allowCellular) }
    var cellularCapText by remember { mutableStateOf(initial.cellularCapMb.toString()) }
    var notifyUrl by remember { mutableStateOf(initial.notifyUrl) }

    val syncStatus by syncController.status.collectAsState()
    val isRunning = syncStatus.state == SyncState.RUNNING

    fun saveNow(
        nextEnabled: Boolean = enabled,
        nextUrl: String = webDavUrl,
        nextUser: String = username,
        nextPass: String = password,
        nextSsid: String = homeSsid,
        nextProtected: Boolean = protectedOnly,
        nextCellular: Boolean = allowCellular,
        nextCapText: String = cellularCapText,
        nextNotify: String = notifyUrl,
    ) {
        val capMb = nextCapText.toIntOrNull()?.coerceIn(1, 100_000) ?: 100
        syncController.saveConfig(
            SyncSettings(
                enabled = nextEnabled,
                webDavUrl = nextUrl,
                username = nextUser,
                password = nextPass,
                homeSsid = nextSsid,
                protectedOnly = nextProtected,
                allowCellular = nextCellular,
                cellularCapMb = capMb,
                protectedOnlyOnCellular = true,
                notifyUrl = nextNotify,
            )
        )
    }

    Card("Home Server Off-Load (Sync)") {
        Toggle(
            "Enable automatic sync",
            "Uploads new clips when the camera is connected on your home Wi-Fi (or cellular if enabled).",
            enabled,
        ) {
            enabled = it
            saveNow(nextEnabled = it)
        }
        SyncField(
            label = "WebDAV folder URL",
            placeholder = "https://nas.home/dashcam",
            value = webDavUrl,
            onValueChange = { webDavUrl = it; saveNow(nextUrl = it) },
        )
        SyncField(
            label = "Username (optional)",
            placeholder = "dashcam",
            value = username,
            onValueChange = { username = it; saveNow(nextUser = it) },
        )
        SyncField(
            label = "Password (optional)",
            placeholder = "••••••••",
            value = password,
            isPassword = true,
            onValueChange = { password = it; saveNow(nextPass = it) },
        )
        SyncField(
            label = "Home Wi-Fi SSID (blank = any Wi-Fi)",
            placeholder = "MyHomeWiFi",
            value = homeSsid,
            onValueChange = { homeSsid = it; saveNow(nextSsid = it) },
        )
        Toggle(
            "Protected clips only",
            "Uploads locked (LOK/LOB) clips first and skips regular loop videos.",
            protectedOnly,
        ) {
            protectedOnly = it
            saveNow(nextProtected = it)
        }
        Toggle(
            "Allow cellular upload",
            "Uses cellular SIM for protected clips only, up to the monthly cap below.",
            allowCellular,
        ) {
            allowCellular = it
            saveNow(nextCellular = it)
        }
        if (allowCellular) {
            SyncField(
                label = "Monthly cellular cap (MB)",
                placeholder = "100",
                value = cellularCapText,
                keyboardType = KeyboardType.Number,
                onValueChange = { raw ->
                    val digits = raw.filter { it.isDigit() }.take(6)
                    cellularCapText = digits
                    saveNow(nextCapText = digits)
                },
            )
        }
        SyncField(
            label = "Push webhook URL (optional, e.g. ntfy)",
            placeholder = "https://ntfy.home/dashcam",
            value = notifyUrl,
            onValueChange = { notifyUrl = it; saveNow(nextNotify = it) },
        )

        if (isRunning) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CircularProgressIndicator(color = Amber, strokeWidth = 2.5.dp, modifier = Modifier.size(18.dp))
                Text(
                    syncStatus.lastSummary.ifBlank {
                        "Uploading ${syncStatus.currentClip ?: "clips"} (${syncStatus.uploadedCount}/${syncStatus.totalCount})…"
                    },
                    color = Amber,
                    fontSize = 14.sp,
                )
            }
        } else if (syncStatus.lastSummary.isNotBlank()) {
            val dotColor = when (syncStatus.state) {
                SyncState.DONE -> Green
                SyncState.ERROR -> Red
                else -> Muted
            }
            StatusLine(dotColor, syncStatus.lastSummary)
        }

        Row(
            Modifier.fillMaxWidth().padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            BigButton(
                label = if (isRunning) "Syncing…" else "Sync Now",
                color = Amber,
                enabled = !isRunning,
                modifier = Modifier.weight(1f),
                onClick = {
                    saveNow()
                    syncController.triggerSync(source, syncScope, manual = true)
                },
            )
            BigButton(
                label = "Reset history",
                color = PanelHi,
                textColor = Ink,
                enabled = !isRunning,
                modifier = Modifier.weight(1f),
                onClick = { syncController.clearUploadedHistory() },
            )
        }
    }
}

@Composable
private fun SyncField(
    label: String,
    placeholder: String,
    value: String,
    isPassword: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    onValueChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        placeholder = { Text(placeholder) },
        singleLine = true,
        visualTransformation = if (isPassword) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(
            keyboardType = if (isPassword) KeyboardType.Password else keyboardType,
        ),
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = Ink,
            unfocusedTextColor = Ink,
            focusedBorderColor = Amber,
            unfocusedBorderColor = Line,
            focusedLabelColor = Amber,
            unfocusedLabelColor = Muted,
            focusedPlaceholderColor = Muted,
            unfocusedPlaceholderColor = Muted,
            cursorColor = Amber,
            focusedContainerColor = Bg,
            unfocusedContainerColor = Bg,
        ),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun Card(title: String, content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Panel)
            .border(1.dp, Line.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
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
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(role = Role.Switch) { onChange(!value) }
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Ink, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            Text(body, color = Muted, fontSize = 14.sp)
        }
        Switch(
            value,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(checkedThumbColor = Bg, checkedTrackColor = Amber, uncheckedTrackColor = PanelHi),
        )
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> "%.1f KB".format(bytes / 1024.0)
    else -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
}
