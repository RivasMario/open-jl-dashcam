package io.github.rivasmario.opendashcam.sync

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.rivasmario.opendashcam.cam.CameraClip
import io.github.rivasmario.opendashcam.cam.CameraSource
import io.github.rivasmario.opendashcam.cam.DownloadSink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.time.YearMonth
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Opt-in home-server clip off-load controller for the `sync` build flavor.
 * Uses pure Java stdlib (`HttpURLConnection`) to PUT clips to the owner's WebDAV server
 * and optionally POST a plain-text completion summary to a self-hosted webhook (e.g. ntfy).
 */
class PlatformSyncController(ctx: Context) : ClipSyncController {
    private val appCtx = ctx.applicationContext
    private val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val running = AtomicBoolean(false)

    override val isSupported: Boolean = true
    private val _status = MutableStateFlow(SyncStatus())
    override val status: StateFlow<SyncStatus> = _status.asStateFlow()

    override fun loadConfig(): SyncSettings = SyncSettings(
        enabled = prefs.getBoolean(KEY_ENABLED, false),
        webDavUrl = prefs.getString(KEY_WEBDAV_URL, "") ?: "",
        username = prefs.getString(KEY_USERNAME, "") ?: "",
        password = prefs.getString(KEY_PASSWORD, "") ?: "",
        homeSsid = prefs.getString(KEY_HOME_SSID, "") ?: "",
        protectedOnly = prefs.getBoolean(KEY_PROTECTED_ONLY, true),
        allowCellular = prefs.getBoolean(KEY_ALLOW_CELLULAR, false),
        cellularCapMb = prefs.getInt(KEY_CELLULAR_CAP_MB, 100).coerceIn(1, 100_000),
        protectedOnlyOnCellular = true,
        notifyUrl = prefs.getString(KEY_NOTIFY_URL, "") ?: "",
    )

    override fun saveConfig(cfg: SyncSettings) {
        prefs.edit()
            .putBoolean(KEY_ENABLED, cfg.enabled)
            .putString(KEY_WEBDAV_URL, cfg.webDavUrl.trim())
            .putString(KEY_USERNAME, cfg.username.trim())
            .putString(KEY_PASSWORD, cfg.password)
            .putString(KEY_HOME_SSID, cfg.homeSsid.trim())
            .putBoolean(KEY_PROTECTED_ONLY, cfg.protectedOnly)
            .putBoolean(KEY_ALLOW_CELLULAR, cfg.allowCellular)
            .putInt(KEY_CELLULAR_CAP_MB, cfg.cellularCapMb.coerceIn(1, 100_000))
            .putString(KEY_NOTIFY_URL, cfg.notifyUrl.trim())
            .apply()
    }

    override fun clearUploadedHistory() {
        prefs.edit().remove(KEY_UPLOADED_CLIPS).apply()
        if (!running.get()) {
            _status.value = SyncStatus(
                state = SyncState.IDLE,
                lastSummary = "Uploaded clip history cleared.",
            )
        }
    }

    override fun triggerSync(source: CameraSource, scope: CoroutineScope, manual: Boolean) {
        if (!running.compareAndSet(false, true)) return
        scope.launch {
            try {
                runSync(source, manual)
            } catch (e: Exception) {
                val msg = e.message ?: "Sync failed"
                _status.value = _status.value.copy(
                    state = SyncState.ERROR,
                    currentClip = null,
                    lastSummary = msg,
                )
            } finally {
                running.set(false)
            }
        }
    }

    private suspend fun runSync(source: CameraSource, manual: Boolean) {
        val cfg = loadConfig()
        if (source.status.value !is CameraSource.Status.Live) {
            _status.value = SyncStatus(
                state = SyncState.ERROR,
                lastSummary = "Camera is not connected.",
            )
            return
        }

        val net = detectNetwork()
        if (source.clips.value.isEmpty()) {
            _status.value = SyncStatus(
                state = SyncState.RUNNING,
                lastSummary = "Reading SD card clip list…",
            )
            source.refreshClips()
            withTimeoutOrNull(CLIP_LIST_TIMEOUT_MS) {
                source.clipsLoading.first { !it }
            }
        }

        val clips = source.clips.value
        val alreadyUploaded = getUploadedClips()
        val cellularUsedStart = getCellularBytesUsed()

        val plan = SyncPlanner.planUploads(
            clips = clips,
            alreadyUploaded = alreadyUploaded,
            config = cfg,
            onWifi = net.onWifi,
            currentSsid = net.ssid,
            cellularBytesUsed = cellularUsedStart,
            onCellular = net.onCellular,
            ignoreEnabledFlag = manual,
        )

        if (plan.blockedReason != null) {
            _status.value = SyncStatus(
                state = if (manual) SyncState.ERROR else SyncState.IDLE,
                lastSummary = plan.blockedReason,
            )
            return
        }

        if (plan.uploads.isEmpty()) {
            val summary = "All eligible clips are already uploaded."
            _status.value = SyncStatus(
                state = SyncState.DONE,
                lastSummary = summary,
            )
            return
        }

        val total = plan.uploads.size
        var uploadedCount = 0
        var bytesUploaded = 0L
        var remainingCellular = plan.remainingCellularBytes
        var capHit = false
        val failedNames = mutableListOf<String>()

        _status.value = SyncStatus(
            state = SyncState.RUNNING,
            currentClip = plan.uploads.first().clip.name,
            uploadedCount = 0,
            totalCount = total,
            bytesUploaded = 0L,
            lastSummary = "Starting sync of $total clip(s)…",
        )

        for (item in plan.uploads) {
            _status.value = SyncStatus(
                state = SyncState.RUNNING,
                currentClip = item.clip.name,
                uploadedCount = uploadedCount,
                totalCount = total,
                bytesUploaded = bytesUploaded,
                lastSummary = "Downloading ${item.clip.name} (${uploadedCount + 1}/$total)…",
            )

            val tempFile = try {
                downloadClipToTempFile(source, item.clip)
            } catch (e: Exception) {
                failedNames.add("${item.clip.name} (${e.message ?: "download error"})")
                continue
            }

            try {
                val fileSize = tempFile.length()
                if (plan.transport == SyncTransport.CELLULAR) {
                    val budget = remainingCellular ?: 0L
                    if (fileSize > budget) {
                        capHit = true
                        break
                    }
                }

                _status.value = SyncStatus(
                    state = SyncState.RUNNING,
                    currentClip = item.clip.name,
                    uploadedCount = uploadedCount,
                    totalCount = total,
                    bytesUploaded = bytesUploaded,
                    lastSummary = "Uploading ${item.clip.name} (${uploadedCount + 1}/$total)…",
                )

                withContext(Dispatchers.IO) {
                    uploadFileWebDav(tempFile, item.clip, item.targetUrl, cfg)
                }

                recordUploadedClip(item.clip.name)
                uploadedCount++
                bytesUploaded += fileSize
                if (plan.transport == SyncTransport.CELLULAR) {
                    addCellularBytesUsed(fileSize)
                    remainingCellular = ((remainingCellular ?: 0L) - fileSize).coerceAtLeast(0L)
                }
            } catch (e: Exception) {
                failedNames.add("${item.clip.name} (${e.message ?: "upload error"})")
            } finally {
                runCatching { tempFile.delete() }
            }
        }

        val summary = buildString {
            append("Uploaded $uploadedCount/$total clip(s) (${formatMiB(bytesUploaded)})")
            if (plan.transport == SyncTransport.CELLULAR) append(" over cellular")
            if (capHit) append("; stopped at monthly cellular cap")
            if (failedNames.isNotEmpty()) append("; ${failedNames.size} failed: ${failedNames.first()}")
            append(".")
        }

        val finalState = if (uploadedCount == 0 && failedNames.isNotEmpty()) SyncState.ERROR else SyncState.DONE
        _status.value = SyncStatus(
            state = finalState,
            currentClip = null,
            uploadedCount = uploadedCount,
            totalCount = total,
            bytesUploaded = bytesUploaded,
            lastSummary = summary,
        )

        postLocalNotification(
            title = if (finalState == SyncState.ERROR) "Dashcam sync failed" else "Dashcam sync complete",
            body = summary,
        )

        val notifyUrl = SyncPlanner.normalizeNotifyUrl(cfg.notifyUrl)
        if (notifyUrl != null) {
            withContext(Dispatchers.IO) {
                runCatching { postWebhookSummary(notifyUrl, summary) }
            }
        }
    }

    private suspend fun downloadClipToTempFile(source: CameraSource, clip: CameraClip): File {
        if (source.download.value is CameraSource.DownloadState.Running) {
            throw IOException("Another clip download is already in progress")
        }
        source.clearDownloadStatus()
        val safeSuffix = clip.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val tempFile = withContext(Dispatchers.IO) {
            File.createTempFile("sync_", "_$safeSuffix", appCtx.cacheDir)
        }
        val fosRef = AtomicReference<FileOutputStream?>(null)
        try {
            source.downloadClip(clip) {
                val out = FileOutputStream(tempFile)
                fosRef.set(out)
                object : DownloadSink {
                    override val displayLocation: String = tempFile.absolutePath
                    override fun write(buf: ByteArray, off: Int, len: Int) = out.write(buf, off, len)
                    override fun finish() {
                        out.flush()
                        out.close()
                    }
                    override fun abort() {
                        runCatching { out.close() }
                        runCatching { tempFile.delete() }
                    }
                }
            }
            val terminal = withTimeoutOrNull(DOWNLOAD_TIMEOUT_MS) {
                source.download.first { it !is CameraSource.DownloadState.Running }
            } ?: run {
                source.cancelDownload()
                throw IOException("Timed out reading ${clip.name} from camera")
            }
            return when (terminal) {
                is CameraSource.DownloadState.Done -> {
                    if (terminal.clipName != clip.name || !tempFile.exists()) {
                        throw IOException("Download incomplete for ${clip.name}")
                    }
                    tempFile
                }
                is CameraSource.DownloadState.Failed -> throw IOException(terminal.message)
                CameraSource.DownloadState.Idle -> throw IOException("Download cancelled")
                is CameraSource.DownloadState.Running -> throw IOException("Download did not finish")
            }
        } catch (e: Exception) {
            runCatching { fosRef.get()?.close() }
            runCatching { tempFile.delete() }
            throw e
        } finally {
            source.clearDownloadStatus()
        }
    }

    private fun uploadFileWebDav(file: File, clip: CameraClip, targetUrl: String, cfg: SyncSettings) {
        val conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "PUT"
            doOutput = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = UPLOAD_READ_TIMEOUT_MS
            setFixedLengthStreamingMode(file.length())
            setRequestProperty("Content-Type", if (clip.isPhoto) "image/jpeg" else "video/x-msvideo")
            if (cfg.username.isNotBlank() || cfg.password.isNotEmpty()) {
                val raw = "${cfg.username}:${cfg.password}".toByteArray(StandardCharsets.UTF_8)
                val token = Base64.getEncoder().encodeToString(raw)
                setRequestProperty("Authorization", "Basic $token")
            }
        }
        try {
            file.inputStream().use { input ->
                conn.outputStream.use { output ->
                    input.copyTo(output, bufferSize = 32 * 1024)
                }
            }
            val code = conn.responseCode
            if (code !in SUCCESS_HTTP_CODES) {
                throw IOException("HTTP $code from WebDAV server")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun postWebhookSummary(notifyUrl: String, summary: String) {
        val payload = summary.toByteArray(StandardCharsets.UTF_8)
        val conn = (URL(notifyUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = WEBHOOK_READ_TIMEOUT_MS
            setFixedLengthStreamingMode(payload.size)
            setRequestProperty("Content-Type", "text/plain; charset=utf-8")
            setRequestProperty("Title", "Open Dashcam Sync")
        }
        try {
            conn.outputStream.use { it.write(payload) }
            conn.responseCode
        } finally {
            conn.disconnect()
        }
    }

    private fun postLocalNotification(title: String, body: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                appCtx,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Home-server clip sync",
                NotificationManager.IMPORTANCE_DEFAULT,
            )
            nm.createNotificationChannel(channel)
            val notification = NotificationCompat.Builder(appCtx, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIFICATION_ID, notification)
        }
    }

    private data class NetworkSnapshot(
        val onWifi: Boolean,
        val onCellular: Boolean,
        val ssid: String?,
    )

    private fun detectNetwork(): NetworkSnapshot {
        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val active = cm?.activeNetwork
        val caps = if (active != null) cm.getNetworkCapabilities(active) else null
        val onWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val onCellular = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        val ssid = if (onWifi) readWifiSsid(caps) else null
        return NetworkSnapshot(onWifi = onWifi, onCellular = onCellular, ssid = ssid)
    }

    private fun readWifiSsid(caps: NetworkCapabilities?): String? {
        val fromCaps = runCatching { (caps?.transportInfo as? WifiInfo)?.ssid }.getOrNull()
        if (SyncPlanner.normalizeSsid(fromCaps) != null) return fromCaps
        return runCatching {
            @Suppress("DEPRECATION")
            val wm = appCtx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            wm?.connectionInfo?.ssid
        }.getOrNull()
    }

    private fun getUploadedClips(): Set<String> =
        HashSet(prefs.getStringSet(KEY_UPLOADED_CLIPS, emptySet()) ?: emptySet())

    private fun recordUploadedClip(name: String) {
        val updated = getUploadedClips().toMutableSet()
        updated.add(name)
        prefs.edit().putStringSet(KEY_UPLOADED_CLIPS, updated).apply()
    }

    private fun getCellularBytesUsed(): Long {
        val month = YearMonth.now().toString()
        val storedMonth = prefs.getString(KEY_CELLULAR_MONTH, null)
        return if (storedMonth == month) prefs.getLong(KEY_CELLULAR_BYTES, 0L) else 0L
    }

    private fun addCellularBytesUsed(delta: Long) {
        if (delta <= 0L) return
        val month = YearMonth.now().toString()
        val next = getCellularBytesUsed() + delta
        prefs.edit()
            .putString(KEY_CELLULAR_MONTH, month)
            .putLong(KEY_CELLULAR_BYTES, next)
            .apply()
    }

    private fun formatMiB(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> "%.1f KB".format(bytes / 1024.0)
        else -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    }

    companion object {
        private const val PREFS_NAME = "home_sync"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_WEBDAV_URL = "webdav_url"
        private const val KEY_USERNAME = "username"
        private const val KEY_PASSWORD = "password"
        private const val KEY_HOME_SSID = "home_ssid"
        private const val KEY_PROTECTED_ONLY = "protected_only"
        private const val KEY_ALLOW_CELLULAR = "allow_cellular"
        private const val KEY_CELLULAR_CAP_MB = "cellular_cap_mb"
        private const val KEY_NOTIFY_URL = "notify_url"
        private const val KEY_UPLOADED_CLIPS = "uploaded_clips"
        private const val KEY_CELLULAR_MONTH = "cellular_month"
        private const val KEY_CELLULAR_BYTES = "cellular_bytes"

        private const val CHANNEL_ID = "home_sync"
        private const val NOTIFICATION_ID = 3001
        private const val CLIP_LIST_TIMEOUT_MS = 10_000L
        private const val DOWNLOAD_TIMEOUT_MS = 5 * 60_000L
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val UPLOAD_READ_TIMEOUT_MS = 60_000
        private const val WEBHOOK_READ_TIMEOUT_MS = 15_000
        private val SUCCESS_HTTP_CODES = setOf(200, 201, 204)
    }
}
