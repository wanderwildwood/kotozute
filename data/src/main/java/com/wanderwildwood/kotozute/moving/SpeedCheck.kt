package com.wanderwildwood.kotozute.moving

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import androidx.core.content.ContextCompat
import timber.log.Timber
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Asks the phone's GPS once how fast it is going. The answer is yes or no; no place is kept. */
object SpeedCheck {

    /** GPS that has been off needs a while to find itself. */
    private const val WAIT_SECONDS = 90L

    fun hasLocation(context: Context) = granted(context, Manifest.permission.ACCESS_FINE_LOCATION)

    /** Without "all the time" the phone answers nothing while this app is not on screen. */
    fun hasBackground(context: Context) = hasLocation(context) &&
        (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            granted(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION))

    fun isGpsOn(context: Context): Boolean = runCatching {
        manager(context).isProviderEnabled(LocationManager.GPS_PROVIDER)
    }.getOrDefault(false)

    /** Blocks for up to [WAIT_SECONDS]; never on the main thread. */
    @SuppressLint("MissingPermission")
    fun isMoving(context: Context): Boolean {
        if (!hasBackground(context) || !isGpsOn(context)) return false
        val answered = CountDownLatch(1)
        val moving = AtomicBoolean(false)
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (!location.hasSpeed()) return
                // The first fixes after a while off can be rough: wait for a good one.
                if (!location.hasAccuracy() || location.accuracy > MovingReply.WIDEST_FIX_METERS) return
                moving.set(
                    MovingReply.isMoving(
                        hasSpeed = true,
                        speed = location.speed,
                        accuracyMeters = location.accuracy.takeIf { location.hasAccuracy() },
                        speedAccuracy = location.speedAccuracyMetersPerSecond.takeIf { location.hasSpeedAccuracy() }
                    )
                )
                answered.countDown()
            }

            // Declared without a body before API 30, so an older phone calls these.
            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
            override fun onProviderEnabled(provider: String) = Unit
            override fun onProviderDisabled(provider: String) = answered.countDown()
        }
        return try {
            manager(context).requestLocationUpdates(
                LocationManager.GPS_PROVIDER, 1_000L, 0f, listener, Looper.getMainLooper()
            )
            answered.await(WAIT_SECONDS, TimeUnit.SECONDS)
            moving.get()
        } catch (e: Exception) {
            Timber.w(e, "moving reply: no speed")
            false
        } finally {
            runCatching { manager(context).removeUpdates(listener) }
        }
    }

    private fun manager(context: Context) =
        context.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    private fun granted(context: Context, permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}
