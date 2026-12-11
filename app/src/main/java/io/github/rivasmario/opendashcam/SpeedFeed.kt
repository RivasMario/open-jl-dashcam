package io.github.rivasmario.opendashcam

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper

/**
 * GPS speed feed. The camera always gets km/h, because its firmware labels the stamp "km/h".
 * [onSpeed] also gets the value in the user's unit (mph or km/h) for the speed log.
 * Off unless the user turns on "Stamp speed on video" and grants location.
 * Only speed is sent, never coordinates, and nothing leaves the device.
 */
class SpeedFeed(private val ctx: Context, private val mph: () -> Boolean, private val onSpeed: (value: Int, kmh: Int) -> Unit) {
    private val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val listener = LocationListener { loc: Location ->
        val mps = if (loc.hasSpeed()) loc.speed else 0f
        onSpeed(Math.round(mps * if (mph()) 2.23694f else 3.6f), Math.round(mps * 3.6f))
    }
    private var running = false

    fun hasPermission() =
        ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun start() {
        if (running || !hasPermission() || !lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) return
        lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener, Looper.getMainLooper())
        running = true
    }

    fun stop() {
        if (!running) return
        lm.removeUpdates(listener)
        running = false
    }
}
