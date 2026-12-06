package com.nuvio.app.core.ui

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.roundToInt

// AAOS fork-owned file (C5 AAOS readability, plus the C6 dock padding at the end): applies the Automotive scale (AaosScale.kt) to the
// activity itself, by raising the screen density its resources report. Everything the activity
// draws follows it: the main screen and every dialog, menu, bottom sheet and pop-up window, which
// each read the density from the activity. MainActivity calls this from attachBaseContext.
internal fun Context.withAaosUiScale(): Context {
    val scale = aaosUiScale(packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE))
    if (scale == 1f) return this
    val override = Configuration().apply {
        densityDpi = (resources.configuration.densityDpi * scale).roundToInt()
    }
    return createConfigurationContext(override)
}

// C6 display safe area: the car's dock is a navigation bar that the app draws under (edge-to-edge), and
// the parent's screens leave their last rows and buttons behind it, where a tap reaches the dock instead.
// On Automotive the app's content stops at the top of the navigation bar, as a non-edge-to-edge app does,
// and the screens below see no bottom navigation bar inset (so they add no second gap). When the player
// hides the system bars the inset is 0 and the video fills the screen again. MainActivity calls this after
// setContent; phones and tablets keep the parent's edge-to-edge layout.
internal fun Activity.keepContentAboveAaosDock() {
    if (!packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE)) return
    val content = findViewById<View>(android.R.id.content) ?: return
    ViewCompat.setOnApplyWindowInsetsListener(content) { view, insets ->
        val dock = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
        view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, dock)
        insets.inset(0, 0, 0, dock)
    }
    // While the keyboard or the system bars animate, the screens get the moving insets by another path:
    // take the same padding off those too, so nothing jumps by a dock height mid-animation.
    ViewCompat.setWindowInsetsAnimationCallback(
        content,
        object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
            override fun onProgress(
                insets: WindowInsetsCompat,
                runningAnimations: MutableList<WindowInsetsAnimationCompat>,
            ): WindowInsetsCompat = insets.inset(0, 0, 0, content.paddingBottom)
        },
    )
    ViewCompat.requestApplyInsets(content)
}
