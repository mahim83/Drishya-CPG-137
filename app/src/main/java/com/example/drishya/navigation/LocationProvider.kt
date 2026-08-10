package com.example.drishya.navigation

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.os.Looper
import android.util.Log
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority

/**
 * Wraps Fused Location Provider Services to deliver real-time coordinate updates.
 */
class LocationProvider(context: Context) {

    private val fusedLocationClient: FusedLocationProviderClient =
        LocationServices.getFusedLocationProviderClient(context.applicationContext)

    private var locationCallback: LocationCallback? = null
    private var isRequestingUpdates = false

    /**
     * Registers listener and starts location updates.
     * Permission checking is handled at the Activity/UI layer.
     */
    @SuppressLint("MissingPermission")
    fun startLocationUpdates(onLocationUpdate: (Location) -> Unit) {
        if (isRequestingUpdates) {
            Log.w("LocationProvider", "Location updates already started")
            return
        }

        // Configure request properties for outdoor navigation feedback loop
        val locationRequest = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 5000L).apply {
            setMinUpdateIntervalMillis(2000L)
        }.build()

        locationCallback = object : LocationCallback() {
            override fun onLocationResult(locationResult: LocationResult) {
                locationResult.locations.forEach { location ->
                    onLocationUpdate(location)
                }
            }
        }

        try {
            fusedLocationClient.requestLocationUpdates(
                locationRequest,
                locationCallback!!,
                Looper.getMainLooper()
            )
            isRequestingUpdates = true
            Log.d("LocationProvider", "Started Fused Location Provider client requests")
        } catch (e: SecurityException) {
            Log.e("LocationProvider", "Security exception requesting locations: ${e.message}")
        }
    }

    /**
     * Stops requesting location updates.
     */
    fun stopLocationUpdates() {
        if (!isRequestingUpdates || locationCallback == null) {
            return
        }
        fusedLocationClient.removeLocationUpdates(locationCallback!!)
        locationCallback = null
        isRequestingUpdates = false
        Log.d("LocationProvider", "Stopped location updates client requests")
    }
}
