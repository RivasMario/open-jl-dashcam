package io.github.rivasmario.opendashcam.sync

import io.github.rivasmario.opendashcam.cam.CameraClip
import io.github.rivasmario.opendashcam.cam.CameraSource
import io.github.rivasmario.opendashcam.cam.Protocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import java.net.URI

/** User configuration for opt-in home-server clip off-load (used only in the `sync` flavor). */
data class SyncSettings(
    val enabled: Boolean = false,
    val webDavUrl: String = "",
    val username: String = "",
    val password: String = "",
    val homeSsid: String = "",
    val protectedOnly: Boolean = true,
    val allowCellular: Boolean = false,
    val cellularCapMb: Int = 100,
    val protectedOnlyOnCellular: Boolean = true,
    val notifyUrl: String = "",
)

enum class SyncState {
    IDLE,
    RUNNING,
    DONE,
    ERROR,
}

data class SyncStatus(
    val state: SyncState = SyncState.IDLE,
    val currentClip: String? = null,
    val uploadedCount: Int = 0,
    val totalCount: Int = 0,
    val bytesUploaded: Long = 0L,
    val lastSummary: String = "",
)

enum class SyncTransport {
    WIFI,
    CELLULAR,
    NONE,
}

data class PlannedUpload(
    val clip: CameraClip,
    val targetUrl: String,
)

data class SyncPlan(
    val transport: SyncTransport,
    val uploads: List<PlannedUpload>,
    val blockedReason: String? = null,
    val remainingCellularBytes: Long? = null,
)

/**
 * Flavor-abstracted controller for clip off-load.
 * Implemented as a zero-network no-op in `offline` and as a pure-stdlib WebDAV uploader in `sync`.
 */
interface ClipSyncController {
    val isSupported: Boolean
    val status: StateFlow<SyncStatus>

    fun loadConfig(): SyncSettings
    fun saveConfig(cfg: SyncSettings)
    fun triggerSync(source: CameraSource, scope: CoroutineScope, manual: Boolean = false)
    fun clearUploadedHistory()
}

/**
 * Pure-Kotlin upload planner with zero Android dependencies so all filtering, prioritization,
 * SSID matching, cellular cap checks, and URL normalization are unit-tested on the JVM.
 */
object SyncPlanner {
    const val BYTES_PER_MIB: Long = 1024L * 1024L

    private const val UNKNOWN_SSID = "<unknown ssid>"
    private val UNSAFE_URL_FILENAME_CHARS = setOf('?', '#', '%', '@', ':', ';', '&', '=', '+')

    /**
     * Normalizes a Wi-Fi SSID reported by Android (`WifiInfo.ssid` wraps names in double quotes)
     * or entered by the user. Returns null when blank or unknown.
     */
    fun normalizeSsid(raw: String?): String? {
        if (raw == null) return null
        var s = raw.trim()
        if (s.length >= 2 && s.startsWith('"') && s.endsWith('"')) {
            s = s.substring(1, s.length - 1).trim()
        }
        if (s.isEmpty() || s.equals(UNKNOWN_SSID, ignoreCase = true) || s.equals("0x", ignoreCase = true)) {
            return null
        }
        return s
    }

    /**
     * Returns true when [currentSsid] matches [configuredSsid] (case-insensitive).
     * If [configuredSsid] is blank, any Wi-Fi network matches.
     * If [configuredSsid] is set and [currentSsid] is unknown/blank, returns false.
     */
    fun ssidMatches(configuredSsid: String, currentSsid: String?): Boolean {
        val wanted = normalizeSsid(configuredSsid) ?: return true
        val actual = normalizeSsid(currentSsid) ?: return false
        return wanted.equals(actual, ignoreCase = true)
    }

    /**
     * Validates and normalizes a WebDAV base folder URL.
     * Accepts only `http://` and `https://` URLs with a non-blank host and no query/fragment.
     * Strips trailing slashes so clip filenames can be appended cleanly.
     */
    fun normalizeBaseUrl(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it.code <= 0x20 || it.code == 0x7F }) return null
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrBlank()) return null
        if (uri.rawQuery != null || uri.rawFragment != null) return null
        return trimmed.trimEnd('/')
    }

    /**
     * Validates an optional notification webhook URL (e.g. self-hosted ntfy or Gotify).
     * Accepts only `http://` and `https://` URLs with a non-blank host (query params allowed).
     */
    fun normalizeNotifyUrl(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it.code <= 0x20 || it.code == 0x7F }) return null
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrBlank()) return null
        return trimmed
    }

    /** Joins a validated WebDAV base URL and a validated dashcam clip filename. */
    fun buildTargetUrl(baseUrl: String, clipName: String): String? {
        val base = normalizeBaseUrl(baseUrl) ?: return null
        val validName = try {
            Protocol.validateFilename(clipName)
            true
        } catch (_: IllegalArgumentException) {
            false
        }
        if (!validName) return null
        if (clipName.any { it in UNSAFE_URL_FILENAME_CHARS }) return null
        return "$base/$clipName"
    }

    /** Returns true for protected/locked dashcam clips (`LOK` front, `LOB` rear). */
    fun isProtectedClip(clip: CameraClip): Boolean =
        clip.isLocked ||
            clip.name.startsWith("LOK", ignoreCase = true) ||
            clip.name.startsWith("LOB", ignoreCase = true)

    /**
     * Plans which clips should be uploaded right now, in priority order:
     * 1. Checks enabled flag (unless [ignoreEnabledFlag] is true for manual trigger).
     * 2. Validates WebDAV base URL.
     * 3. Selects transport: matching home Wi-Fi SSID, or opt-in cellular under the monthly cap.
     * 4. Filters out already-uploaded clips and applies protected-only rules (always enforced on
     *    cellular when [SyncSettings.protectedOnlyOnCellular] is true).
     * 5. Orders protected (`LOK`/`LOB`) clips first, then newest-first.
     */
    fun planUploads(
        clips: List<CameraClip>,
        alreadyUploaded: Set<String>,
        config: SyncSettings,
        onWifi: Boolean,
        currentSsid: String?,
        cellularBytesUsed: Long = 0L,
        onCellular: Boolean = !onWifi,
        ignoreEnabledFlag: Boolean = false,
    ): SyncPlan {
        if (!ignoreEnabledFlag && !config.enabled) {
            return SyncPlan(
                transport = SyncTransport.NONE,
                uploads = emptyList(),
                blockedReason = "Home-server sync is disabled.",
            )
        }

        val baseUrl = normalizeBaseUrl(config.webDavUrl)
            ?: return SyncPlan(
                transport = SyncTransport.NONE,
                uploads = emptyList(),
                blockedReason = "Enter a valid http:// or https:// WebDAV URL.",
            )

        val transport: SyncTransport
        var remainingCellular: Long? = null

        if (onWifi) {
            if (!ssidMatches(config.homeSsid, currentSsid)) {
                val expected = normalizeSsid(config.homeSsid) ?: config.homeSsid.trim()
                val actual = normalizeSsid(currentSsid)
                val reason = if (actual == null) {
                    "Home Wi-Fi SSID \"$expected\" could not be verified (SSID unavailable; grant location permission or leave SSID blank)."
                } else {
                    "Connected to \"$actual\", waiting for home Wi-Fi \"$expected\"."
                }
                return SyncPlan(
                    transport = SyncTransport.NONE,
                    uploads = emptyList(),
                    blockedReason = reason,
                )
            }
            transport = SyncTransport.WIFI
        } else if (onCellular) {
            if (!config.allowCellular) {
                return SyncPlan(
                    transport = SyncTransport.NONE,
                    uploads = emptyList(),
                    blockedReason = "Not on Wi-Fi and cellular upload is off.",
                )
            }
            val capBytes = config.cellularCapMb.coerceAtLeast(0).toLong() * BYTES_PER_MIB
            val used = cellularBytesUsed.coerceAtLeast(0L)
            val remaining = (capBytes - used).coerceAtLeast(0L)
            if (remaining <= 0L) {
                return SyncPlan(
                    transport = SyncTransport.NONE,
                    uploads = emptyList(),
                    blockedReason = "Monthly cellular cap reached (${config.cellularCapMb} MB).",
                    remainingCellularBytes = 0L,
                )
            }
            transport = SyncTransport.CELLULAR
            remainingCellular = remaining
        } else {
            return SyncPlan(
                transport = SyncTransport.NONE,
                uploads = emptyList(),
                blockedReason = "No Wi-Fi or cellular network available.",
            )
        }

        val onlyProtected = config.protectedOnly ||
            (transport == SyncTransport.CELLULAR && config.protectedOnlyOnCellular)

        val planned = clips
            .asSequence()
            .filter { it.name !in alreadyUploaded }
            .filter { !onlyProtected || isProtectedClip(it) }
            .sortedWith(
                compareByDescending<CameraClip> { isProtectedClip(it) }
                    .thenByDescending { it.sortableKey() }
                    .thenByDescending { it.index }
            )
            .mapNotNull { clip ->
                val url = buildTargetUrl(baseUrl, clip.name) ?: return@mapNotNull null
                PlannedUpload(clip = clip, targetUrl = url)
            }
            .toList()

        return SyncPlan(
            transport = transport,
            uploads = planned,
            blockedReason = null,
            remainingCellularBytes = remainingCellular,
        )
    }
}
