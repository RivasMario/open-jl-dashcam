package io.github.rivasmario.opendashcam.sync

import io.github.rivasmario.opendashcam.cam.CameraClip
import io.github.rivasmario.opendashcam.cam.ClipKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncPlannerTest {

    private fun clip(
        index: Int,
        name: String,
        kind: ClipKind,
        hour: Int,
        minute: Int,
        rear: Boolean = false,
    ): CameraClip = CameraClip(
        index = index,
        name = name,
        kind = kind,
        rearChannel = rear,
        year = 2026,
        month = 12,
        day = 11,
        hour = hour,
        minute = minute,
        second = 0,
    )

    private fun baseConfig(
        enabled: Boolean = true,
        webDavUrl: String = "https://nas.home.arpa/dashcam/",
        homeSsid: String = "MyHomeWiFi",
        protectedOnly: Boolean = false,
        allowCellular: Boolean = false,
        cellularCapMb: Int = 100,
    ): SyncSettings = SyncSettings(
        enabled = enabled,
        webDavUrl = webDavUrl,
        homeSsid = homeSsid,
        protectedOnly = protectedOnly,
        allowCellular = allowCellular,
        cellularCapMb = cellularCapMb,
    )

    @Test
    fun prioritizesProtectedClipsAheadOfNormalAndSortsNewestFirst() {
        val clips = listOf(
            clip(1, "MOV00010.AVI", ClipKind.VIDEO, hour = 10, minute = 30),
            clip(2, "LOK00001.AVI", ClipKind.LOCKED_VIDEO, hour = 9, minute = 0),
            clip(3, "PHO00005.jpg", ClipKind.PHOTO, hour = 11, minute = 0),
            clip(4, "LOB00002.AVI", ClipKind.LOCKED_VIDEO, hour = 9, minute = 45, rear = true),
            clip(5, "MOB00011.AVI", ClipKind.VIDEO, hour = 10, minute = 15, rear = true),
        )

        val plan = SyncPlanner.planUploads(
            clips = clips,
            alreadyUploaded = emptySet(),
            config = baseConfig(protectedOnly = false),
            onWifi = true,
            currentSsid = "\"MyHomeWiFi\"",
            cellularBytesUsed = 0L,
        )

        assertNull(plan.blockedReason)
        assertEquals(SyncTransport.WIFI, plan.transport)
        assertEquals(
            listOf("LOB00002.AVI", "LOK00001.AVI", "PHO00005.jpg", "MOV00010.AVI", "MOB00011.AVI"),
            plan.uploads.map { it.clip.name },
        )
        assertEquals("https://nas.home.arpa/dashcam/LOB00002.AVI", plan.uploads.first().targetUrl)
    }

    @Test
    fun filtersProtectedOnlyAndDeduplicatesAlreadyUploaded() {
        val clips = listOf(
            clip(1, "LOK00001.AVI", ClipKind.LOCKED_VIDEO, hour = 8, minute = 0),
            clip(2, "LOK00002.AVI", ClipKind.LOCKED_VIDEO, hour = 9, minute = 0),
            clip(3, "LOB00003.AVI", ClipKind.LOCKED_VIDEO, hour = 10, minute = 0, rear = true),
            clip(4, "MOV00004.AVI", ClipKind.VIDEO, hour = 11, minute = 0),
            clip(5, "PHO00005.jpg", ClipKind.PHOTO, hour = 11, minute = 5),
        )

        val plan = SyncPlanner.planUploads(
            clips = clips,
            alreadyUploaded = setOf("LOK00002.AVI", "MOV00004.AVI"),
            config = baseConfig(protectedOnly = true),
            onWifi = true,
            currentSsid = "myhomewifi",
            cellularBytesUsed = 0L,
        )

        assertNull(plan.blockedReason)
        assertEquals(listOf("LOB00003.AVI", "LOK00001.AVI"), plan.uploads.map { it.clip.name })
    }

    @Test
    fun wifiSsidMatchingStripsQuotesCaseInsensitiveAndBlocksMismatchOrUnknown() {
        assertTrue(SyncPlanner.ssidMatches("MyHomeWiFi", "\"myhomewifi\""))
        assertTrue(SyncPlanner.ssidMatches("  \"MyHomeWiFi\"  ", "MyHomeWiFi"))
        assertTrue(SyncPlanner.ssidMatches("", "<unknown ssid>"))
        assertFalse(SyncPlanner.ssidMatches("MyHomeWiFi", "<unknown ssid>"))
        assertFalse(SyncPlanner.ssidMatches("MyHomeWiFi", null))
        assertFalse(SyncPlanner.ssidMatches("MyHomeWiFi", "\"CoffeeShop\""))

        val sample = listOf(clip(1, "LOK00001.AVI", ClipKind.LOCKED_VIDEO, hour = 8, minute = 0))

        val mismatch = SyncPlanner.planUploads(
            clips = sample,
            alreadyUploaded = emptySet(),
            config = baseConfig(homeSsid = "MyHomeWiFi"),
            onWifi = true,
            currentSsid = "\"OtherNet\"",
            cellularBytesUsed = 0L,
        )
        assertEquals(SyncTransport.NONE, mismatch.transport)
        assertTrue(mismatch.uploads.isEmpty())
        assertTrue(mismatch.blockedReason!!.contains("OtherNet"))

        val unknown = SyncPlanner.planUploads(
            clips = sample,
            alreadyUploaded = emptySet(),
            config = baseConfig(homeSsid = "MyHomeWiFi"),
            onWifi = true,
            currentSsid = "<unknown ssid>",
            cellularBytesUsed = 0L,
        )
        assertEquals(SyncTransport.NONE, unknown.transport)
        assertTrue(unknown.uploads.isEmpty())
        assertTrue(unknown.blockedReason!!.contains("MyHomeWiFi"))

        val anyWifi = SyncPlanner.planUploads(
            clips = sample,
            alreadyUploaded = emptySet(),
            config = baseConfig(homeSsid = ""),
            onWifi = true,
            currentSsid = "<unknown ssid>",
            cellularBytesUsed = 0L,
        )
        assertNull(anyWifi.blockedReason)
        assertEquals(SyncTransport.WIFI, anyWifi.transport)
        assertEquals(1, anyWifi.uploads.size)
    }

    @Test
    fun cellularOptInByteCapAndProtectedOnlyEnforcement() {
        val clips = listOf(
            clip(1, "MOV00010.AVI", ClipKind.VIDEO, hour = 10, minute = 0),
            clip(2, "LOK00011.AVI", ClipKind.LOCKED_VIDEO, hour = 9, minute = 0),
        )

        // Cellular disabled by default -> blocked
        val blocked = SyncPlanner.planUploads(
            clips = clips,
            alreadyUploaded = emptySet(),
            config = baseConfig(protectedOnly = false, allowCellular = false, cellularCapMb = 50),
            onWifi = false,
            currentSsid = null,
            cellularBytesUsed = 0L,
        )
        assertEquals(SyncTransport.NONE, blocked.transport)
        assertTrue(blocked.uploads.isEmpty())
        assertTrue(blocked.blockedReason!!.contains("cellular", ignoreCase = true))

        // Cellular enabled under cap -> allowed, enforces protected-only by default even if protectedOnly=false
        val used = 10L * SyncPlanner.BYTES_PER_MIB
        val allowed = SyncPlanner.planUploads(
            clips = clips,
            alreadyUploaded = emptySet(),
            config = baseConfig(protectedOnly = false, allowCellular = true, cellularCapMb = 50),
            onWifi = false,
            currentSsid = null,
            cellularBytesUsed = used,
        )
        assertNull(allowed.blockedReason)
        assertEquals(SyncTransport.CELLULAR, allowed.transport)
        assertEquals(40L * SyncPlanner.BYTES_PER_MIB, allowed.remainingCellularBytes)
        assertEquals(listOf("LOK00011.AVI"), allowed.uploads.map { it.clip.name })

        // Cellular at or over cap -> blocked
        val exhausted = SyncPlanner.planUploads(
            clips = clips,
            alreadyUploaded = emptySet(),
            config = baseConfig(protectedOnly = true, allowCellular = true, cellularCapMb = 50),
            onWifi = false,
            currentSsid = null,
            cellularBytesUsed = 50L * SyncPlanner.BYTES_PER_MIB,
        )
        assertEquals(SyncTransport.NONE, exhausted.transport)
        assertTrue(exhausted.uploads.isEmpty())
        assertEquals(0L, exhausted.remainingCellularBytes)
        assertTrue(exhausted.blockedReason!!.contains("cap", ignoreCase = true))
    }

    @Test
    fun disabledConfigBlockedUnlessManualOverride() {
        val clips = listOf(clip(1, "LOK00001.AVI", ClipKind.LOCKED_VIDEO, hour = 8, minute = 0))

        val autoPlan = SyncPlanner.planUploads(
            clips = clips,
            alreadyUploaded = emptySet(),
            config = baseConfig(enabled = false),
            onWifi = true,
            currentSsid = "MyHomeWiFi",
            cellularBytesUsed = 0L,
            ignoreEnabledFlag = false,
        )
        assertEquals(SyncTransport.NONE, autoPlan.transport)
        assertTrue(autoPlan.uploads.isEmpty())

        val manualPlan = SyncPlanner.planUploads(
            clips = clips,
            alreadyUploaded = emptySet(),
            config = baseConfig(enabled = false),
            onWifi = true,
            currentSsid = "MyHomeWiFi",
            cellularBytesUsed = 0L,
            ignoreEnabledFlag = true,
        )
        assertNull(manualPlan.blockedReason)
        assertEquals(1, manualPlan.uploads.size)
    }

    @Test
    fun webDavUrlNormalizationAndUnsafeRejection() {
        assertEquals("https://nas.local/dashcam", SyncPlanner.normalizeBaseUrl("  https://nas.local/dashcam///  "))
        assertEquals("http://192.168.1.50:8080/clips", SyncPlanner.normalizeBaseUrl("http://192.168.1.50:8080/clips/"))

        val badUrls = listOf(
            "",
            "   ",
            "ftp://nas.local/dashcam",
            "smb://nas.local/dashcam",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "https://",
            "https://nas.local/dashcam?token=1",
            "https://nas.local/dashcam#frag",
            "https://nas.local/has space",
        )
        for (url in badUrls) {
            assertNull("Expected rejection for '$url'", SyncPlanner.normalizeBaseUrl(url))
        }

        // Valid join
        assertEquals(
            "https://nas.local/dashcam/LOK00042.AVI",
            SyncPlanner.buildTargetUrl("https://nas.local/dashcam/", "LOK00042.AVI"),
        )

        // Unsafe clip filenames rejected
        val badNames = listOf("", "../secret.avi", "sub/LOK00001.AVI", "a\\b.avi", "LOK00001.AVI?x=1", "LOK00001.AVI#a")
        for (name in badNames) {
            assertNull("Expected rejection for filename '$name'", SyncPlanner.buildTargetUrl("https://nas.local/dashcam", name))
        }

        // Notify URL allows query params (e.g. Gotify token) but rejects non-HTTP(S)
        assertEquals("https://gotify.home/message?token=abc", SyncPlanner.normalizeNotifyUrl("  https://gotify.home/message?token=abc  "))
        assertNull(SyncPlanner.normalizeNotifyUrl("file:///tmp/x"))
    }
}
