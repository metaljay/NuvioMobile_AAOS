package com.nuvio.app

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

class AndroidPlatform(context: Context? = null) : Platform {
    private val appContext: Context? = context?.applicationContext // AAOS C9
    override val name: String = "Android ${Build.VERSION.SDK_INT}"
    override val isAutomotive: Boolean =
        context?.packageManager?.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE) ?: true
    override val carMediaCardStatus: String?
        get() = appContext?.let { com.nuvio.app.features.player.NuvioCarMediaSession.statusText(it) } // AAOS C9
}

private var platformInstance: AndroidPlatform? = null

fun initializePlatform(context: Context) {
    if (platformInstance == null) {
        platformInstance = AndroidPlatform(context)
    }
    com.nuvio.app.features.player.NuvioCarMediaSession.selectBrowseService(context) // AAOS C9
}

actual fun getPlatform(): Platform = platformInstance ?: AndroidPlatform()

internal actual val isIos: Boolean = false

internal actual val supportsPosterNavigationMotion: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
