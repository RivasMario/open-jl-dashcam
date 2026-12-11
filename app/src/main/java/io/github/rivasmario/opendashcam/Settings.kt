package io.github.rivasmario.opendashcam

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings as AndroidSettings

/** Small key-value settings. Local to the device; nothing leaves it. */
class Settings(ctx: Context) {
    private val p = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var openOnAttach: Boolean
        get() = p.getBoolean("open_on_attach", false)
        set(v) = p.edit().putBoolean("open_on_attach", v).apply()

    var syncClockOnConnect: Boolean
        get() = p.getBoolean("sync_clock", true)
        set(v) = p.edit().putBoolean("sync_clock", v).apply()

    var stampSpeed: Boolean
        get() = p.getBoolean("stamp_speed", false)
        set(v) = p.edit().putBoolean("stamp_speed", v).apply()

    /** Speed stamp units. Defaults to mph where the device locale uses miles (US, UK, Liberia, Myanmar). */
    var speedMph: Boolean
        get() = p.getBoolean("speed_mph", java.util.Locale.getDefault().country in setOf("US", "GB", "LR", "MM"))
        set(v) = p.edit().putBoolean("speed_mph", v).apply()

    /** Camera's own burned-in date/speed stamp. Its unit label is fixed to km/h by firmware. */
    var cameraStamp: Boolean
        get() = p.getBoolean("camera_stamp", true)
        set(v) = p.edit().putBoolean("camera_stamp", v).apply()

    var demoMode: Boolean
        get() = p.getBoolean("demo", false)
        set(v) = p.edit().putBoolean("demo", v).apply()
}

/**
 * The stock vendor apps that also claim this camera. If one is still enabled, Android
 * asks which app should open the camera, or the stock app may grab it first.
 */
object StockApps {
    val PACKAGES = listOf("com.fvision.camera", "com.fvacv.camera")

    data class Found(val pkg: String, val label: String, val enabled: Boolean)

    fun find(ctx: Context): List<Found> = PACKAGES.mapNotNull { pkg ->
        try {
            val ai = ctx.packageManager.getApplicationInfo(pkg, 0)
            Found(pkg, ctx.packageManager.getApplicationLabel(ai).toString(), ai.enabled)
        } catch (_: PackageManager.NameNotFoundException) { null }
    }

    /** Opens the system "App info" page for [pkg], where the user can Disable it or clear its defaults. */
    fun openAppInfo(ctx: Context, pkg: String) {
        ctx.startActivity(Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun adbDisableCommand(pkg: String) = "adb shell pm disable-user --user 0 $pkg"
}
