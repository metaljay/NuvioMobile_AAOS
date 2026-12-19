package com.nuvio.app

interface Platform {
    val name: String
    val isAutomotive: Boolean get() = false
    val carMediaCardStatus: String? get() = null // AAOS C9: read-only status for Settings, About (cars only)
}

expect fun getPlatform(): Platform

internal expect val isIos: Boolean

internal expect val supportsPosterNavigationMotion: Boolean
