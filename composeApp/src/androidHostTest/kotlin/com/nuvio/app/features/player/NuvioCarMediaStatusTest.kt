package com.nuvio.app.features.player

import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// AAOS fork (C9): the read-only "Car media card" status block in Settings, About (cars only).
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NuvioCarMediaStatusTest {
    private lateinit var app: Application

    @Before
    fun prepare() {
        app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("nuvio_car_media_card", 0).edit().clear().commit()
        NuvioCarMediaSession.resetRelinkStateForTest()
    }

    private fun feature(name: String, on: Boolean = true) = shadowOf(app.packageManager).setSystemFeature(name, on)

    private fun car(mediaFeature: Boolean = true) {
        feature(PackageManager.FEATURE_AUTOMOTIVE)
        feature(NuvioCarMediaSession.FEATURE_CAR_TEMPLATES_HOST_MEDIA, mediaFeature)
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val info = ResolveInfo().apply { activityInfo = ActivityInfo().apply { packageName = "com.volvocars.launcher"; name = "Home" } }
        shadowOf(app.packageManager).addResolveInfoForIntent(home, info)
    }

    @Test
    fun notShownOffAutomotive() {
        feature(PackageManager.FEATURE_AUTOMOTIVE, on = false)
        feature(NuvioCarMediaSession.FEATURE_CAR_TEMPLATES_HOST_MEDIA)

        assertNull(NuvioCarMediaSession.statusText(app))
    }

    @Test
    fun listsTheClientsNewestFirstWithTheTime() {
        car()
        NuvioCarMediaSession.clockMs = { 1_000_000L }
        NuvioCarMediaSession.onRootClient(app, "com.android.bluetooth")
        NuvioCarMediaSession.clockMs = { 2_000_000L }
        NuvioCarMediaSession.onRootClient(app, "com.volvocars.launcher")

        val text = assertNotNull(NuvioCarMediaSession.statusText(app))

        assertTrue("Last apps that connected (2 of 6)" in text, text)
        assertTrue(text.indexOf("com.volvocars.launcher") < text.indexOf("com.android.bluetooth"), text)
        assertTrue("Home app: com.volvocars.launcher" in text, text)
    }

    @Test
    fun keepsOnlyTheLastSixClients() {
        car()
        (1..8).forEach { NuvioCarMediaSession.onRootClient(app, "pkg.n$it") }

        val text = assertNotNull(NuvioCarMediaSession.statusText(app))

        assertTrue("pkg.n8" in text && "pkg.n3" in text, text)
        assertTrue("pkg.n2," !in text && "pkg.n1," !in text, text)
    }

    @Test
    fun clientsSurviveARestart() {
        car()
        NuvioCarMediaSession.onRootClient(app, "com.android.bluetooth")

        NuvioCarMediaSession.resetRelinkStateForTest()

        assertTrue("com.android.bluetooth" in assertNotNull(NuvioCarMediaSession.statusText(app)))
    }

    @Test
    fun showsWhenTheTwinSwitchRan() {
        car()
        NuvioCarMediaSession.selectBrowseService(app)
        NuvioCarMediaSession.onRootClient(app, "com.android.bluetooth")

        assertTrue("not yet this session" in assertNotNull(NuvioCarMediaSession.statusText(app)))
        NuvioCarMediaSession.relinkIfNeeded(app)

        val text = assertNotNull(NuvioCarMediaSession.statusText(app))
        assertTrue("Twin switch this session: ran at" in text, text)
        assertTrue("Media service on: twin B" in text, text)
    }

    @Test
    fun showsWhyTheTwinSwitchWasSkipped() {
        car()
        NuvioCarMediaSession.selectBrowseService(app)
        NuvioCarMediaSession.onRootClient(app, "com.volvocars.launcher")

        NuvioCarMediaSession.relinkIfNeeded(app)

        val text = assertNotNull(NuvioCarMediaSession.statusText(app))
        assertTrue("skipped: car already linked by com.volvocars.launcher" in text, text)
    }

    @Test
    fun showsASkipWithoutTheCarMediaFeature() {
        car(mediaFeature = false)
        NuvioCarMediaSession.selectBrowseService(app)

        NuvioCarMediaSession.relinkIfNeeded(app)

        val text = assertNotNull(NuvioCarMediaSession.statusText(app))
        assertTrue("Car media feature: no" in text, text)
        assertTrue("skipped: no car media feature" in text, text)
        assertTrue("Media service on: plain" in text, text)
    }
}
