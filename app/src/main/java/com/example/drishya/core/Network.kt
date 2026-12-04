package com.example.drishya.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/** Connectivity checks for features that have an offline fallback. */
object Network {

    /**
     * True when the active network has validated internet access. Lets a cloud call be
     * skipped at once in airplane mode or a dead zone, instead of waiting out its timeouts
     * while the user stands there in silence. If the state can't be read, assumes online —
     * the caller's own timeouts still bound the wait.
     */
    fun isOnline(context: Context): Boolean = try {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        caps != null &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    } catch (e: Exception) {
        true
    }
}
