package com.carettafriends.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.carettafriends.domain.DeviceFix
import com.carettafriends.domain.GeoPoint
import com.carettafriends.domain.bestFix
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withTimeoutOrNull

/** How long to look for the place of a photo just taken. The volunteer still stands at the nest. */
private const val LOOK_FOR_FIX_MS = 20_000L

/** Where the phone is, from what it knows already, or null if that is nothing [bestFix] accepts. */
internal fun knownFix(context: Context): GeoPoint? {
    val lm = locationManager(context) ?: return null
    return bestFix(lm.getProviders(true).mapNotNull { lastKnown(lm, it)?.asFix() })
}

/** Ask the location service and wait for a good answer. Null: none came in time. */
internal suspend fun lookForFix(context: Context): GeoPoint? {
    val lm = locationManager(context) ?: return null
    return withTimeoutOrNull(LOOK_FOR_FIX_MS) {
        updates(lm).mapNotNull { bestFix(listOf(it.asFix())) }.firstOrNull()
    }
}

/** Null without the permission: then there is nothing to ask. */
private fun locationManager(context: Context): LocationManager? {
    val allowed = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        .any { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
    return if (allowed) context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager else null
}

// The permission is checked in locationManager(); a provider that wants the finer one throws.
@SuppressLint("MissingPermission")
private fun lastKnown(lm: LocationManager, provider: String): Location? =
    runCatching { lm.getLastKnownLocation(provider) }.getOrNull()

@SuppressLint("MissingPermission")
private fun updates(lm: LocationManager) = callbackFlow {
    // All four spelled out: before Android 11 the interface has no defaults for the last three.
    val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) { trySend(location) }
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
        @Deprecated("Called by Android 9 and older")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    }
    lm.getProviders(true).forEach { provider ->
        runCatching { lm.requestLocationUpdates(provider, 0L, 0f, listener, Looper.getMainLooper()) }
    }
    awaitClose { lm.removeUpdates(listener) }
}

private fun Location.asFix() = DeviceFix(
    GeoPoint(latitude, longitude),
    // Not from the clock on the wall, which the volunteer can change.
    ageMillis = (SystemClock.elapsedRealtimeNanos() - elapsedRealtimeNanos) / 1_000_000,
    accuracyM = if (hasAccuracy()) accuracy.toDouble() else -1.0,
)
