package io.github.rivasmario.opendashcam.sync

import android.content.Context
import io.github.rivasmario.opendashcam.cam.CameraSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * No-op sync controller for the default `offline` build flavor.
 * Contains zero network imports so the default APK stays strictly offline by design.
 */
class PlatformSyncController(@Suppress("UNUSED_PARAMETER") ctx: Context) : ClipSyncController {
    override val isSupported: Boolean = false
    private val _status = MutableStateFlow(SyncStatus())
    override val status: StateFlow<SyncStatus> = _status.asStateFlow()

    override fun loadConfig(): SyncSettings = SyncSettings()
    override fun saveConfig(cfg: SyncSettings) {}
    override fun triggerSync(source: CameraSource, scope: CoroutineScope, manual: Boolean) {}
    override fun clearUploadedHistory() {}
}
