package com.example.drishya.core

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import java.net.HttpURLConnection
import java.security.MessageDigest

/**
 * Identifies this app to Google's REST APIs so the Maps key can be locked down.
 *
 * The Maps key has to ship inside the APK (Routes, Places, Geocoding and Cloud Vision are
 * all called straight from the phone), so anyone can extract it. The defence is to restrict
 * the key in Google Cloud Console to "Android apps → com.example.drishya + <SHA-1>". The
 * Maps SDK sends that identity automatically — but our plain HttpURLConnection calls don't,
 * and Google rejects a restricted key without it. These two headers are how a REST call
 * proves which app it came from:
 *
 *   X-Android-Package: com.example.drishya
 *   X-Android-Cert:    <SHA-1 of the signing certificate, uppercase hex, no colons>
 *
 * Sending them is harmless while the key is still unrestricted, so this can ship first and
 * the key be locked afterwards.
 *
 * Initialised once from [com.example.drishya.DrishyaApp]. Until then (or in JVM tests)
 * [apply] simply adds nothing.
 */
object GoogleApiHeaders {

    private const val TAG = "GoogleApiHeaders"

    @Volatile private var packageName: String? = null
    @Volatile private var certSha1: String? = null

    fun init(context: Context) {
        if (packageName != null) return
        packageName = context.packageName
        certSha1 = try {
            signingCertSha1(context)
        } catch (e: Exception) {
            // Never fatal: an unrestricted key still works without the header, and a
            // restricted one will fail loudly (the callers already speak a fallback).
            Log.w(TAG, "Could not read signing certificate: ${e.message}")
            null
        }
    }

    /** Adds the identity headers to [connection]. Call before connecting. */
    fun apply(connection: HttpURLConnection) {
        val pkg = packageName ?: return
        val cert = certSha1 ?: return
        connection.setRequestProperty("X-Android-Package", pkg)
        connection.setRequestProperty("X-Android-Cert", cert)
    }

    private fun signingCertSha1(context: Context): String? {
        val pm = context.packageManager
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            val signing = info.signingInfo ?: return null
            if (signing.hasMultipleSigners()) signing.apkContentsSigners
            else signing.signingCertificateHistory
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES).signatures
        }
        // With key rotation, the history's first entry is the ORIGINAL cert — the one whose
        // SHA-1 was registered against the key. Without rotation there is only one.
        val cert = signatures?.firstOrNull()?.toByteArray() ?: return null
        return sha1Hex(cert)
    }

    /** Uppercase hex with no separators — the format Google expects. Visible for tests. */
    fun sha1Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-1").digest(bytes)
            .joinToString("") { "%02X".format(it) }
}
