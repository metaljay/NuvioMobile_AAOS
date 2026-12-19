package com.nuvio.app.features.player

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaDescription
import android.media.MediaMetadata
import android.media.browse.MediaBrowser
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.FileOutputStream

// AAOS fork: one process-wide MediaSession shared by the in-app player and
// NuvioCarMediaBrowserService. AAOS only treats apps with a MediaBrowserService as media
// sources, and its media card reads the session token handed out by that service, so the
// player must publish to this same session. The last item is saved to disk so the card can
// be refilled, without network, after the app process has been closed.
internal object NuvioCarMediaSession {
    private const val TAG = "NuvioCarMediaSession"
    private const val PREFS_NAME = "nuvio_car_media_card"
    private const val KEY_TITLE = "title"
    private const val KEY_SUBTITLE = "subtitle"
    private const val KEY_ARTWORK_URL = "artwork_url"
    private const val KEY_POSITION_MS = "position_ms"
    private const val KEY_DURATION_MS = "duration_ms"
    private const val KEY_ROOT_CLIENTS = "root_clients" // AAOS C9: "package|wallClockMs" lines, newest last
    private const val KEY_RELINK_OUTCOME = "relink_outcome" // AAOS C9: "ran|ms" or "skipped|reason"
    private const val KEY_RESTORED_AT_MS = "restored_at_ms" // AAOS C9
    private const val MAX_ROOT_CLIENTS = 6 // AAOS C9
    private const val ARTWORK_FILE_NAME = "car_media_card_artwork.png"
    private const val POSITION_SAVE_INTERVAL_MS = 5_000L

    // Car.CAR_EXTRA_BROWSE_SERVICE_FOR_SESSION: tells CarMediaService which browse service owns this session.
    private const val CAR_EXTRA_BROWSE_SERVICE_FOR_SESSION = "android.media.session.BROWSE_SERVICE"

    // Cars with this feature run a car media app that opens the activity named in the service's
    // androidx.car.app.media.CalMediaActivityComponent meta-data instead of its own media screen.
    internal const val FEATURE_CAR_TEMPLATES_HOST_MEDIA = "android.software.car.templates_host.media"

    // androidx.media.utils.MediaConstants: AAOS shows a button that launches this PendingIntent.
    private const val EXTRA_ERROR_RESOLUTION_ACTION_LABEL = "android.media.extras.ERROR_RESOLUTION_ACTION_LABEL"
    private const val EXTRA_ERROR_RESOLUTION_ACTION_INTENT = "android.media.extras.ERROR_RESOLUTION_ACTION_INTENT"
    private const val OPEN_APP_PROMPT_MS = 15_000L
    private val PROMPT_TOKEN = Any()

    const val LAST_PLAYED_MEDIA_ID = "nuvio_last_played"
    const val CONTINUE_WATCHING_ID = "nuvio_continue_watching"

    internal data class SavedItem(
        val title: String,
        val subtitle: String?,
        val artworkUrl: String?,
        val positionMs: Long,
        val durationMs: Long,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private var session: MediaSession? = null
    private var playerOwner: Any? = null
    private var lastSavedPositionMs = Long.MIN_VALUE

    /** Must be called on the main thread. */
    fun get(context: Context): MediaSession {
        session?.let { return it }
        val appContext = context.applicationContext
        return MediaSession(appContext, NOW_PLAYING_TAG).apply {
            setFlags(
                MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                    MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS,
            )
            setExtras(browseServiceExtras(appContext).also { lastNamedBrowseService = namedService(it) })
            buildLaunchIntent(appContext)?.let { intent ->
                setSessionActivity(
                    android.app.PendingIntent.getActivity(
                        appContext,
                        0,
                        intent,
                        android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
                    ),
                )
            }
            setCallback(idleCallback(appContext), mainHandler)
            session = this
        }
    }

    /**
     * Start-up choice of browse service. On cars whose media app redirects to NuvioCarMediaEntryActivity
     * (feature android.software.car.templates_host.media) one of the two launchable twins is on and the
     * plain service is off: whichever twin is on now is kept (neither: twin A). It never swaps twins,
     * because the car may be binding at this moment; that is relinkIfNeeded's job. Without the feature
     * all three go back to their manifest default, so the app icon always opens Nuvio. Only writes when
     * the state differs. Called when Nuvio opens (initializePlatform), never from a service the car is binding.
     */
    fun selectBrowseService(context: Context) {
        val optIn = context.packageManager.hasSystemFeature(FEATURE_CAR_TEMPLATES_HOST_MEDIA)
        if (optIn) {
            val current = currentTwin(context)
            setComponentState(context, current, PackageManager.COMPONENT_ENABLED_STATE_ENABLED)
            setComponentState(context, otherTwin(current), PackageManager.COMPONENT_ENABLED_STATE_DISABLED)
            setComponentState(context, NuvioCarMediaBrowserService::class.java, PackageManager.COMPONENT_ENABLED_STATE_DISABLED)
        } else {
            setComponentState(context, NuvioCarMediaLaunchableService::class.java, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
            setComponentState(context, NuvioCarMediaLaunchableServiceB::class.java, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
            setComponentState(context, NuvioCarMediaBrowserService::class.java, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
        }
        session?.setExtras(browseServiceExtras(context).also { lastNamedBrowseService = namedService(it) })
    }

    /** The browse service that is switched on now (a launchable twin only after selectBrowseService). */
    internal fun activeBrowseServiceClass(context: Context): Class<out NuvioCarMediaBrowserService> = when {
        isEnabled(context, NuvioCarMediaLaunchableServiceB::class.java) -> NuvioCarMediaLaunchableServiceB::class.java
        isEnabled(context, NuvioCarMediaLaunchableService::class.java) -> NuvioCarMediaLaunchableService::class.java
        else -> NuvioCarMediaBrowserService::class.java
    }

    /** Set by NuvioCarMediaBrowserService.onGetRoot when a client other than this app binds (the car). */
    @Volatile
    private var carLinked = false
    private var relinkDone = false

    /** The browse service class name last written to the session extras (kept for the host tests). */
    internal var lastNamedBrowseService: String? = null
        private set

    private fun namedService(extras: Bundle) = extras.getString(CAR_EXTRA_BROWSE_SERVICE_FOR_SESSION)

    internal fun markCarLinked() {
        carLinked = true
    }

    // AAOS C9: the car side of the media service is the home-screen app and the car media app only.
    // The Bluetooth service (com.android.bluetooth) also binds the service and must not count.
    internal const val CAR_MEDIA_PACKAGE = "com.android.car.media"

    /** Wall clock, replaceable in host tests. */
    internal var clockMs: () -> Long = { System.currentTimeMillis() }

    @Volatile
    private var carLinkedBy: String? = null

    @Volatile
    private var relinkOutcome: String? = null

    /** The package of the default home-screen app, or null when it cannot be resolved. */
    internal fun homePackage(context: Context): String? {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolved = runCatching {
            context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        }.getOrNull()
        return resolved?.takeIf { it != "android" }
    }

    /** True for the home-screen app (the default one, or any client that itself offers a HOME screen) and the car media app. */
    internal fun isCarClient(context: Context, clientPackage: String): Boolean {
        if (clientPackage == context.packageName) return false
        if (clientPackage == CAR_MEDIA_PACKAGE) return true
        if (clientPackage == homePackage(context)) return true
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setPackage(clientPackage)
        return runCatching { context.packageManager.queryIntentActivities(homeIntent, 0).isNotEmpty() }
            .getOrDefault(false)
    }

    /**
     * Called by NuvioCarMediaBrowserService.onGetRoot (binder thread). Remembers the client (last 6, kept in the
     * card's preferences) and counts it as the car only when it is the home-screen app or the car media app.
     */
    @Synchronized
    internal fun onRootClient(context: Context, clientPackage: String) {
        val appContext = context.applicationContext
        val entries = readRootClients(appContext) + (clientPackage to clockMs())
        prefs(appContext).edit()
            .putString(KEY_ROOT_CLIENTS, entries.takeLast(MAX_ROOT_CLIENTS).joinToString("\n") { "${it.first}|${it.second}" })
            .apply()
        if (isCarClient(appContext, clientPackage)) {
            carLinkedBy = clientPackage
            markCarLinked()
        }
    }

    private fun readRootClients(context: Context): List<Pair<String, Long>> =
        prefs(context).getString(KEY_ROOT_CLIENTS, null).orEmpty().lines().mapNotNull { line ->
            val at = line.lastIndexOf('|')
            val time = if (at > 0) line.substring(at + 1).toLongOrNull() else null
            if (time == null) null else line.substring(0, at) to time
        }

    private fun recordRelinkOutcome(context: Context, outcome: String) {
        relinkOutcome = outcome
        prefs(context).edit().putString(KEY_RELINK_OUTCOME, outcome).apply()
    }

    /**
     * Plain-English status for the "Car media card" block in Settings, About. Null unless this is a car
     * (feature android.hardware.type.automotive), so phones never show it. Read-only; sends nothing.
     */
    fun statusText(context: Context): String? {
        val appContext = context.applicationContext
        val pm = appContext.packageManager
        if (!pm.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE)) return null
        val time = java.text.SimpleDateFormat("d MMM HH:mm:ss", java.util.Locale.US)
        fun at(ms: Long) = time.format(java.util.Date(ms))
        val prefs = prefs(appContext)
        val clients = readRootClients(appContext)
        val service = when (activeBrowseServiceClass(appContext)) {
            NuvioCarMediaLaunchableServiceB::class.java -> "twin B"
            NuvioCarMediaLaunchableService::class.java -> "twin A"
            else -> "plain"
        }
        val outcome = relinkOutcome
        val lastOutcome = prefs.getString(KEY_RELINK_OUTCOME, null)
        fun describe(raw: String): String {
            val kind = raw.substringBefore('|')
            val rest = raw.substringAfter('|', "")
            return if (kind == "ran") "ran at ${at(rest.toLongOrNull() ?: 0L)}" else "skipped: $rest"
        }
        val switchLine = when {
            outcome != null -> "Twin switch this session: ${describe(outcome)}"
            lastOutcome != null -> "Twin switch: not yet this session (last: ${describe(lastOutcome)})"
            else -> "Twin switch: not yet this session"
        }
        val restored = prefs.getLong(KEY_RESTORED_AT_MS, 0L)
        val state = session?.controller?.playbackState?.state
        val hasTitle = session?.controller?.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).isNullOrBlank().not()
        return buildString {
            appendLine("Car media feature: ${if (pm.hasSystemFeature(FEATURE_CAR_TEMPLATES_HOST_MEDIA)) "yes" else "no"}")
            appendLine("Media service on: $service")
            appendLine("Home app: ${homePackage(appContext) ?: "unknown"}")
            appendLine("Last apps that connected (${clients.size} of $MAX_ROOT_CLIENTS):")
            if (clients.isEmpty()) appendLine("  none yet")
            clients.asReversed().forEach { (pkg, ms) -> appendLine("  $pkg, ${at(ms)}") }
            appendLine(switchLine)
            appendLine("Saved item restored: ${if (restored > 0L) at(restored) else "not yet"}")
            append("Session: ${if (session == null) "not created" else stateName(state)}, title: ${if (hasTitle) "yes" else "no"}")
        }
    }

    private fun stateName(state: Int?): String = when (state) {
        PlaybackState.STATE_PLAYING -> "playing"
        PlaybackState.STATE_PAUSED -> "paused"
        PlaybackState.STATE_BUFFERING -> "buffering"
        PlaybackState.STATE_ERROR -> "error"
        PlaybackState.STATE_NONE, null -> "no state"
        else -> "state $state"
    }

    /**
     * Google's CarMediaService only treats a session as a new media source (so the launcher rebuilds
     * the home-screen card's link) when it names a different switched-on browse service than the current
     * source. After a force-stop or app update that link is dead and the card stays blank, so the first
     * time this process is about to publish a playing or buffering state and the car has not bound our
     * service, switch on the other twin, name it in the session extras, then switch the old one off.
     * Once per process; cars without the feature are untouched. Main thread only.
     */
    fun relinkIfNeeded(context: Context) {
        if (relinkDone) return
        relinkDone = true
        if (carLinked) {
            recordRelinkOutcome(context, "skipped|car already linked by ${carLinkedBy ?: "unknown"}") // AAOS C9
            return
        }
        if (!context.packageManager.hasSystemFeature(FEATURE_CAR_TEMPLATES_HOST_MEDIA)) {
            recordRelinkOutcome(context, "skipped|no car media feature") // AAOS C9
            return
        }
        val old = currentTwin(context)
        val new = otherTwin(old)
        setComponentState(context, new, PackageManager.COMPONENT_ENABLED_STATE_ENABLED)
        val extras = Bundle().apply { putString(CAR_EXTRA_BROWSE_SERVICE_FOR_SESSION, new.name) }
        get(context).setExtras(extras)
        lastNamedBrowseService = new.name
        setComponentState(context, old, PackageManager.COMPONENT_ENABLED_STATE_DISABLED)
        recordRelinkOutcome(context, "ran|${clockMs()}") // AAOS C9
    }

    internal fun resetRelinkStateForTest() {
        carLinked = false
        carLinkedBy = null
        relinkOutcome = null
        relinkDone = false
        clockMs = { System.currentTimeMillis() }
    }

    private fun isEnabled(context: Context, service: Class<*>): Boolean {
        val component = ComponentName(context.packageName, service.name)
        return runCatching { context.packageManager.getComponentEnabledSetting(component) }
            .getOrDefault(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
    }

    /** The launchable twin that is on now; twin A when neither is (first install). */
    private fun currentTwin(context: Context): Class<out NuvioCarMediaBrowserService> =
        if (isEnabled(context, NuvioCarMediaLaunchableServiceB::class.java)) {
            NuvioCarMediaLaunchableServiceB::class.java
        } else {
            NuvioCarMediaLaunchableService::class.java
        }

    private fun otherTwin(twin: Class<out NuvioCarMediaBrowserService>): Class<out NuvioCarMediaBrowserService> =
        if (twin == NuvioCarMediaLaunchableService::class.java) {
            NuvioCarMediaLaunchableServiceB::class.java
        } else {
            NuvioCarMediaLaunchableService::class.java
        }

    private fun browseServiceExtras(context: Context) = Bundle().apply {
        putString(CAR_EXTRA_BROWSE_SERVICE_FOR_SESSION, activeBrowseServiceClass(context).name)
    }

    private fun setComponentState(context: Context, service: Class<*>, state: Int) {
        val component = ComponentName(context.packageName, service.name)
        val packageManager = context.packageManager
        runCatching {
            if (packageManager.getComponentEnabledSetting(component) != state) {
                packageManager.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
            }
        }.onFailure { error -> Log.w(TAG, "Failed to set $component to $state", error) }
    }

    /** The in-app player takes over the session's transport controls. Main thread only. */
    fun attachPlayer(context: Context, owner: Any, callback: MediaSession.Callback) {
        playerOwner = owner
        get(context).setCallback(callback, mainHandler)
    }

    /** The player is gone; keep the metadata and let play requests reopen the app. Main thread only. */
    fun detachPlayer(context: Context, owner: Any) {
        if (playerOwner !== owner) return
        playerOwner = null
        get(context).setCallback(idleCallback(context.applicationContext), mainHandler)
    }

    /**
     * Called when the car binds the browse service with no player in this process: refills the
     * session from disk so the media card shows the last item, paused.
     */
    fun restoreIfIdle(context: Context) {
        if (playerOwner != null) return
        val mediaSession = get(context)
        if (mediaSession.controller.metadata != null) return
        val saved = loadSaved(context) ?: return
        val builder = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, LAST_PLAYED_MEDIA_ID)
            .putString(MediaMetadata.METADATA_KEY_TITLE, saved.title)
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, saved.title)
        saved.subtitle?.let { subtitle ->
            builder.putString(MediaMetadata.METADATA_KEY_ARTIST, subtitle)
            builder.putString(MediaMetadata.METADATA_KEY_ALBUM, subtitle)
            builder.putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, subtitle)
            builder.putString(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION, subtitle)
        }
        artworkContentUri(context)?.toString()?.let { uri ->
            builder.putString(MediaMetadata.METADATA_KEY_ART_URI, uri)
            builder.putString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI, uri)
            builder.putString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI, uri)
        }
        if (saved.durationMs > 0L) builder.putLong(MediaMetadata.METADATA_KEY_DURATION, saved.durationMs)
        runCatching { mediaSession.setMetadata(builder.build()) }
            .onFailure { error -> Log.w(TAG, "Failed to restore metadata", error) }

        publishIdlePausedState(mediaSession, saved.positionMs)
        mediaSession.isActive = true
        prefs(context).edit().putLong(KEY_RESTORED_AT_MS, clockMs()).apply() // AAOS C9
    }

    /** Root folder so the car's media screen shows a "Continue watching" tab instead of an empty list. */
    fun continueWatchingFolder(): MediaBrowser.MediaItem =
        MediaBrowser.MediaItem(
            MediaDescription.Builder()
                .setMediaId(CONTINUE_WATCHING_ID)
                .setTitle("Continue watching")
                .build(),
            MediaBrowser.MediaItem.FLAG_BROWSABLE,
        )

    /** Browse item for the car's media browser and the system's "recent" query. */
    fun lastPlayedBrowseItem(context: Context): MediaBrowser.MediaItem? {
        val saved = loadSaved(context) ?: return null
        val description = MediaDescription.Builder()
            .setMediaId(LAST_PLAYED_MEDIA_ID)
            .setTitle(saved.title)
            .setSubtitle(saved.subtitle)
            .setIconUri(artworkContentUri(context))
            .build()
        return MediaBrowser.MediaItem(description, MediaBrowser.MediaItem.FLAG_PLAYABLE)
    }

    fun saveItem(context: Context, title: String, subtitle: String?, artworkUrl: String?) {
        val prefs = prefs(context)
        val sameItem = prefs.getString(KEY_TITLE, null) == title &&
            prefs.getString(KEY_SUBTITLE, null) == subtitle
        val editor = prefs.edit()
            .putString(KEY_TITLE, title)
            .putString(KEY_SUBTITLE, subtitle)
            .putString(KEY_ARTWORK_URL, artworkUrl)
        if (!sameItem) {
            editor.putLong(KEY_POSITION_MS, 0L).putLong(KEY_DURATION_MS, 0L)
            lastSavedPositionMs = Long.MIN_VALUE
        }
        if (prefs.getString(KEY_ARTWORK_URL, null) != artworkUrl) {
            runCatching { artworkFile(context).delete() }
        }
        editor.apply()
    }

    fun savePlayback(context: Context, positionMs: Long, durationMs: Long, force: Boolean) {
        if (!force && lastSavedPositionMs != Long.MIN_VALUE &&
            kotlin.math.abs(positionMs - lastSavedPositionMs) < POSITION_SAVE_INTERVAL_MS
        ) {
            return
        }
        lastSavedPositionMs = positionMs
        prefs(context).edit()
            .putLong(KEY_POSITION_MS, positionMs.coerceAtLeast(0L))
            .putLong(KEY_DURATION_MS, durationMs.coerceAtLeast(0L))
            .apply()
    }

    /** Call off the main thread. */
    fun saveArtwork(context: Context, bitmap: Bitmap) {
        runCatching {
            FileOutputStream(artworkFile(context)).use { output ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            }
        }.onFailure { error -> Log.w(TAG, "Failed to save artwork", error) }
    }

    private fun loadSaved(context: Context): SavedItem? {
        val prefs = prefs(context)
        val title = prefs.getString(KEY_TITLE, null)?.takeIf(String::isNotBlank) ?: return null
        return SavedItem(
            title = title,
            subtitle = prefs.getString(KEY_SUBTITLE, null),
            artworkUrl = prefs.getString(KEY_ARTWORK_URL, null),
            positionMs = prefs.getLong(KEY_POSITION_MS, 0L),
            durationMs = prefs.getLong(KEY_DURATION_MS, 0L),
        )
    }

    /**
     * content:// URI of the saved artwork (served by NuvioCarMediaArtworkProvider), or null until it
     * has been downloaded. The path changes with the image so the car does not show a stale cached one.
     */
    fun artworkContentUri(context: Context): android.net.Uri? {
        val file = artworkFile(context)
        if (!file.exists()) return null
        return android.net.Uri.Builder()
            .scheme(android.content.ContentResolver.SCHEME_CONTENT)
            .authority(context.packageName + ".carmediaart")
            .appendPath("artwork-${file.lastModified()}.png")
            .build()
    }

    internal fun artworkFileForProvider(context: Context): File = artworkFile(context)

    private fun idleCallback(appContext: Context) = object : MediaSession.Callback() {
        override fun onPlay() = showOpenAppPrompt(appContext)

        override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) = showOpenAppPrompt(appContext)
    }

    /**
     * Video can only play inside the app, and Android blocks a background app from opening its own
     * activity. Following the AAOS media error guidance, show a message with an "Open Nuvio" button
     * whose PendingIntent the car UI launches, then fall back to the paused card.
     */
    private fun showOpenAppPrompt(appContext: Context) {
        val mediaSession = get(appContext)
        val launchIntent = buildLaunchIntent(appContext) ?: return
        val pendingIntent = android.app.PendingIntent.getActivity(
            appContext,
            1,
            launchIntent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        val appName = appContext.applicationInfo.loadLabel(appContext.packageManager).toString()
        val positionMs = mediaSession.controller.playbackState?.position ?: 0L
        mediaSession.setPlaybackState(
            PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_FROM_MEDIA_ID)
                .setState(PlaybackState.STATE_ERROR, positionMs, 0f, SystemClock.elapsedRealtime())
                .setErrorMessage("Open $appName to continue watching")
                .setExtras(
                    Bundle().apply {
                        putString(EXTRA_ERROR_RESOLUTION_ACTION_LABEL, "Open $appName")
                        putParcelable(EXTRA_ERROR_RESOLUTION_ACTION_INTENT, pendingIntent)
                    },
                )
                .build(),
        )
        mainHandler.removeCallbacksAndMessages(PROMPT_TOKEN)
        mainHandler.postAtTime(
            {
                if (playerOwner == null && mediaSession.controller.playbackState?.state == PlaybackState.STATE_ERROR) {
                    publishIdlePausedState(mediaSession, positionMs)
                }
            },
            PROMPT_TOKEN,
            SystemClock.uptimeMillis() + OPEN_APP_PROMPT_MS,
        )
    }

    private fun publishIdlePausedState(mediaSession: MediaSession, positionMs: Long) {
        mediaSession.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or
                        PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_PLAY_FROM_MEDIA_ID,
                )
                .setState(PlaybackState.STATE_PAUSED, positionMs.coerceAtLeast(0L), 0f, SystemClock.elapsedRealtime())
                .build(),
        )
    }

    internal fun buildLaunchIntent(context: Context): Intent? =
        context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun artworkFile(context: Context) = File(context.applicationContext.filesDir, ARTWORK_FILE_NAME)
}
