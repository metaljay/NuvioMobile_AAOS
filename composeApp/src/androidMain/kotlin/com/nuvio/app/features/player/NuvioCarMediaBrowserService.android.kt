package com.nuvio.app.features.player

import android.media.browse.MediaBrowser
import android.os.Bundle
import android.service.media.MediaBrowserService

// AAOS fork: makes Nuvio a media source for the car (CarMediaService only accepts apps that
// expose a MediaBrowserService) and refills the shared session from disk when the car binds
// after the app was closed, so the home screen media card keeps showing the last item.
open class NuvioCarMediaBrowserService : MediaBrowserService() {
    override fun onCreate() {
        super.onCreate()
        NuvioCarMediaSession.restoreIfIdle(this)
        sessionToken = NuvioCarMediaSession.get(this).sessionToken
    }

    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?): BrowserRoot {
        NuvioCarMediaSession.onRootClient(this, clientPackageName) // AAOS C9: only the home screen and the car media app count as "car linked"
        val wantsRecent = rootHints?.getBoolean(BrowserRoot.EXTRA_RECENT) == true
        val extras = if (wantsRecent) Bundle().apply { putBoolean(BrowserRoot.EXTRA_RECENT, true) } else null
        return BrowserRoot(if (wantsRecent) RECENT_ROOT_ID else ROOT_ID, extras)
    }

    override fun onLoadChildren(parentId: String, result: Result<MutableList<MediaBrowser.MediaItem>>) {
        val items = when (parentId) {
            ROOT_ID -> listOf(NuvioCarMediaSession.continueWatchingFolder())
            RECENT_ROOT_ID, NuvioCarMediaSession.CONTINUE_WATCHING_ID ->
                listOfNotNull(NuvioCarMediaSession.lastPlayedBrowseItem(this))
            else -> emptyList()
        }
        result.sendResult(items.toMutableList())
    }

    private companion object {
        const val ROOT_ID = "nuvio_root"
        const val RECENT_ROOT_ID = "nuvio_recent"
    }
}

// AAOS fork: the same service, declared off in the manifest with androidx.car.app.launchable and
// androidx.car.app.media.CalMediaActivityComponent. NuvioCarMediaSession.selectBrowseService switches
// it on (and the plain one off) only on cars reporting android.software.car.templates_host.media,
// where the car's media app opens NuvioCarMediaEntryActivity instead of its own media screen.
// Opted-in sources are what lets the car's media card refill after a full restart.
class NuvioCarMediaLaunchableService : NuvioCarMediaBrowserService()

// AAOS C9: an identical twin, also off in the manifest. After a force-stop or update the car's link to
// the service is dead; naming a different switched-on service in the session (relinkIfNeeded) makes the
// car see a new media source and rebuild the card's link. Only one twin is on at a time.
class NuvioCarMediaLaunchableServiceB : NuvioCarMediaBrowserService()
