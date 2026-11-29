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

    private val appContext = context.applicationContext

    private val fusedLocationClient: FusedLocationProviderClient =
        LocationServices.getFusedLocationProviderClient(appContext)

    private var locationCallback: LocationCallback? = null
    private var isRequestingUpdates = false

    // ── Satellites ──────────────────────────────────────────────────────────────────
    //
    // Reported accuracy alone cannot tell you whether a position is real. The field device
    // was handing the app a fix it called 20 m while the GNSS chip reported
    // `satellites=0, maxCn0=0` — no lock at all. That position came from WiFi and cell
    // triangulation, which lands on the registered position of an access point and can sit
    // a street away from the user. It is why the blue dot appeared somewhere they were not.
    //
    // The satellite count says plainly what accuracy only implies: with zero satellites the
    // app is guessing, and it should say so rather than presenting a confident wrong answer
    // to somebody who cannot look out of a window to check.

    private val locationManager =
        appContext.getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager

    /**
     * Satellites actually used in the current fix. 0 means a live GNSS engine confirmed
     * none; [EnvironmentDetector.UNKNOWN_SATELLITES] means no GNSS status has arrived to
     * confirm anything either way.
     *
     * ── Why the distinction is load-bearing ──
     *
     * EnvironmentDetector trusts a satellite count over GPS accuracy outright — see its
     * "a confident accuracy figure with no satellites is treated as indoors" rule, which
     * exists because a WiFi-triangulated fix can claim a plausible 20 m of accuracy while
     * being nowhere near where the phone actually is. That rule is only sound if "0" means
     * a running GNSS receiver genuinely used none. It is NOT sound if "0" merely means the
     * callback below hasn't reported yet — which is true for several real seconds after
     * startLocationUpdates() on every cold start, and can be true FOREVER if location mode
     * is "Battery saving"/"Device only" (the GPS chip is never powered on, so this callback
     * never fires) or a OEM background policy suppresses it. This device is an OPPO/Realme
     * ColorOS phone (CPH2467), which is exactly the kind of platform known for the latter.
     *
     * Defaulting this field to a real 0 made those cases indistinguishable from "confirmed
     * roof", and because satellites are checked before accuracy, EnvironmentDetector would
     * lock INDOOR from the very first fixes and could never accumulate the outdoor votes
     * needed to leave — regardless of how good the accuracy readings arriving alongside it
     * were. Reported in the field as guidance staying "indoors" while genuinely outside.
     */
    @Volatile
    var satellitesInFix: Int = EnvironmentDetector.UNKNOWN_SATELLITES
        private set

    /** Satellites visible at all, whether or not they contributed. */
    @Volatile
    var satellitesVisible: Int = 0
        private set

    private var gnssCallback: android.location.GnssStatus.Callback? = null

    /**
     * True when the position is good enough to guide someone by.
     *
     * Deliberately generous on accuracy and strict on provenance: a 30 m fix from real
     * satellites is far more trustworthy than a 20 m one from a WiFi lookup, because the
     * satellite fix is wrong by a known amount in a random direction while the WiFi fix can
     * be systematically wrong by the distance to whoever registered the access point.
     */
    val hasSatelliteFix: Boolean get() = satellitesInFix >= MIN_SATELLITES_FOR_FIX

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

        val locationRequest = buildRequest(navigationMode)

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
            startGnssMonitoring()
        } catch (e: SecurityException) {
            Log.e("LocationProvider", "Security exception requesting locations: ${e.message}")
        }
    }

    /** True while a walking route is being guided: fixes every second instead of every five. */
    var navigationMode: Boolean = false
        private set

    /**
     * Switches the fix rate. Idle, a fix every 5 s is plenty to tell indoors from outdoors
     * and saves battery. Guiding a walk, it is not: at walking pace 5 s is 6–7 m between
     * fixes, so the blue dot jumps and a turn call can land a stride late. Google Maps
     * navigates at about one fix a second; so does this while a route is active.
     *
     * Re-requesting with the SAME callback replaces the existing request in the fused
     * provider, so no fixes are lost or duplicated across the switch.
     */
    @SuppressLint("MissingPermission")
    fun setNavigationMode(enabled: Boolean) {
        if (enabled == navigationMode) return
        navigationMode = enabled
        val callback = locationCallback ?: return
        try {
            fusedLocationClient.requestLocationUpdates(buildRequest(enabled), callback, Looper.getMainLooper())
            Log.d("LocationProvider", "Navigation mode ${if (enabled) "on (1 s fixes)" else "off (5 s fixes)"}")
        } catch (e: SecurityException) {
            Log.e("LocationProvider", "Security exception changing location rate: ${e.message}")
        }
    }

    private fun buildRequest(navigating: Boolean): LocationRequest =
        if (navigating) {
            LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000L)
                .setMinUpdateIntervalMillis(500L)
                .build()
        } else {
            LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 5000L)
                .setMinUpdateIntervalMillis(2000L)
                .build()
        }

    /** Watches the GNSS constellation so callers can tell a real fix from a WiFi guess. */
    @SuppressLint("MissingPermission")
    private fun startGnssMonitoring() {
        if (gnssCallback != null) return
        val callback = object : android.location.GnssStatus.Callback() {
            override fun onSatelliteStatusChanged(status: android.location.GnssStatus) {
                var used = 0
                for (i in 0 until status.satelliteCount) {
                    if (status.usedInFix(i)) used++
                }
                satellitesInFix = used
                satellitesVisible = status.satelliteCount
            }

            override fun onStopped() {
                // The GNSS engine no longer running is not the same fact as "it ran and
                // found nothing" — see the field note on the property above. A stale
                // confirmed 0 left here would keep outvoting perfectly good accuracy
                // readings from the fused provider even after the receiver stops.
                satellitesInFix = EnvironmentDetector.UNKNOWN_SATELLITES
                satellitesVisible = 0
            }
        }
        try {
            locationManager.registerGnssStatusCallback(callback, android.os.Handler(Looper.getMainLooper()))
            gnssCallback = callback
            Log.d("LocationProvider", "GNSS status monitoring started")
        } catch (e: SecurityException) {
            Log.w("LocationProvider", "Cannot monitor GNSS status: ${e.message}")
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
        gnssCallback?.let {
            locationManager.unregisterGnssStatusCallback(it)
            gnssCallback = null
        }
        // Same reasoning as onStopped() above: updates being off is not a confirmed
        // reading of zero satellites, and must not be read as one when they resume.
        satellitesInFix = EnvironmentDetector.UNKNOWN_SATELLITES
        satellitesVisible = 0
        Log.d("LocationProvider", "Stopped location updates client requests")
    }

    companion object {
        /**
         * Satellites needed before a position counts as a real GNSS fix. Four is the
         * geometric minimum for a 3D solution; below it the position came from somewhere
         * else, whatever accuracy figure was attached to it.
         */
        const val MIN_SATELLITES_FOR_FIX = 4
    }
}
