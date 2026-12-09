package com.lonny.sensorwidget

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper

/** Thin wrapper over the platform GNSS provider (no Google Play services needed). */
class Locator(private val ctx: Context, private val minTimeMs: Long, private val onLocation: (Location) -> Unit) {
    private val lm = ctx.getSystemService(LocationManager::class.java)
    private val listener = LocationListener { onLocation(it) }

    val gpsEnabled: Boolean get() = lm.isProviderEnabled(LocationManager.GPS_PROVIDER)

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (!hasPermission(ctx)) return false
        lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, minTimeMs, 0f, listener, Looper.getMainLooper())
        return true
    }

    fun stop() = lm.removeUpdates(listener)

    companion object {
        fun hasPermission(ctx: Context) =
            ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

        fun hasBackground(ctx: Context) = android.os.Build.VERSION.SDK_INT < 29 ||
            ctx.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
    }
}
