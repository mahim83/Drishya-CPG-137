package com.example.drishya

import android.app.Application
import com.example.drishya.core.GoogleApiHeaders

/**
 * Process-wide setup that must exist before ANY component runs — including the foreground
 * service, which can be started or restarted without MainActivity ever being created.
 *
 * Keep this tiny: everything here sits on the cold-start path (see CLAUDE.md, "Prefer lazy
 * init"). Reading our own package signature is a single local PackageManager call.
 */
class DrishyaApp : Application() {
    override fun onCreate() {
        super.onCreate()
        GoogleApiHeaders.init(this)
    }
}
