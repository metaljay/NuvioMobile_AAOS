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
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import java.io.File
import java.io.FileOutputStream

// AAOS C8/C9: what the car's play button does. Video must never start sound while Nuvio is off screen on the
// car (leaving the app pauses it, see PlayerEngine), so then the button shows the "Open Nuvio" prompt instead.
// Phones and the on-screen car are unchanged. Pure so it can be unit-tested.
internal enum class CarPlayDecision { PLAY, OPEN_APP_PROMPT }

internal fun decideCarPlay(isAutomotive: Boolean, appOnScreen: Boolean): CarPlayDecision =
    if (isAutomotive && !appOnScreen) CarPlayDecision.OPEN_APP_PROMPT else CarPlayDecision.PLAY

// AAOS C9: the line shown under the title on the car. Never blank: the episode or subtitle, else the app name.
internal fun cardSubtitle(subtitle: String?, appName: String): String =
    subtitle?.trim()?.takeIf(String::isNotEmpty) ?: appName

// AAOS C9: the car's bottom strip shows play/pause and one more listed button, and picks Stop when it is listed.
// Stop is left off the list so the strip can offer something useful (the car's radio gets Next there); the car
// still sends Stop when it switches apps, and the session still obeys it.
internal fun carStripActions(actions: Long): Long = actions and PlaybackState.ACTION_STOP.inv()

// AAOS C9: the buttons the session offers the car, for the status block.
internal fun carButtonNames(actions: Long): String =
    listOf(
        PlaybackState.ACTION_PLAY_PAUSE to "play/pause",
        PlaybackState.ACTION_REWIND to "rewind",
        PlaybackState.ACTION_FAST_FORWARD to "fast forward",
        PlaybackState.ACTION_SKIP_TO_PREVIOUS to "previous",
        PlaybackState.ACTION_SKIP_TO_NEXT to "next",
        PlaybackState.ACTION_STOP to "stop",
    ).filter { (flag, _) -> actions and flag != 0L }
        .joinToString(", ") { it.second }
        .ifEmpty { "none" }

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
    private const val KEY_COMMANDS = "car_commands" // AAOS C9 probe: "command|package|wallClockMs" lines, newest last
    private const val KEY_LEFT_SCREEN = "left_screen" // AAOS C9 probe: "wallClockMs|title|state"
    private const val KEY_OFFSCREEN_PLAY = "offscreen_play" // AAOS C9 probe: "wallClockMs|package|result"
    private const val MAX_COMMANDS = 6 // AAOS C9
    internal const val ACTIVE_QUEUE_ITEM_ID = 1L // AAOS C9: the one-item queue some car strips read instead of the metadata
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
    private var playerRepublish: (() -> Unit)? = null // AAOS C9: puts the player's own state back after the open-app prompt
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
            observeLeavingScreen(appContext) // AAOS C9 probe
        }
    }

    // AAOS C9 probe: remember when the whole app left the screen and what the session was doing then.
    private var screenObserverAdded = false

    private fun observeLeavingScreen(appContext: Context) {
        if (screenObserverAdded) return
        screenObserverAdded = true
        runCatching {
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_STOP) recordLeftScreen(appContext)
                },
            )
        }.onFailure { error -> Log.w(TAG, "Could not watch the app leaving the screen", error) }
    }

    /** True while any Nuvio activity is on screen (process lifecycle at least STARTED). Main thread. */
    fun isAppOnScreen(): Boolean =
        runCatching { ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) }
            .getOrDefault(true)

    /** The decision for a play press from the car or a notification (callers on the main thread). */
    fun decidePlay(context: Context): CarPlayDecision =
        decideCarPlay(
            isAutomotive = context.packageManager.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE),
            appOnScreen = isAppOnScreen(),
        )

    /** Package that sent the transport command being handled now (API 29+), or "unknown". */
    private fun callerPackage(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { session?.currentControllerInfo?.packageName }.getOrNull() ?: "unknown"
        } else {
            "unknown"
        }

    /** AAOS C9 probe: remember a transport command and who sent it (last 6, in the card's preferences). */
    fun recordCommand(context: Context, command: String) {
        val appContext = context.applicationContext
        val lines = prefs(appContext).getString(KEY_COMMANDS, null).orEmpty().lines().filter(String::isNotBlank)
        val next = (lines + "$command|${callerPackage()}|${clockMs()}").takeLast(MAX_COMMANDS)
        prefs(appContext).edit().putString(KEY_COMMANDS, next.joinToString("\n")).apply()
    }

    private fun recordLeftScreen(appContext: Context) {
        val controller = session?.controller
        val title = controller?.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)?.takeIf(String::isNotBlank)
        val state = stateName(controller?.playbackState?.state)
        prefs(appContext).edit()
            .putString(KEY_LEFT_SCREEN, "${clockMs()}|${title ?: "nothing"}|$state")
            .apply()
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
            append(probeText(appContext, ::at)) // AAOS C9 probes
        }
    }

    /** AAOS C9: the four read-only probe groups appended to the status block. */
    private fun probeText(appContext: Context, at: (Long) -> String): String = buildString {
        val controller = session?.controller
        val metadata = controller?.metadata
        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)?.takeIf(String::isNotBlank)
        fun has(key: String) = metadata?.getString(key).isNullOrBlank().not()
        val pictures = buildList {
            if (artworkContentUri(appContext) != null && has(MediaMetadata.METADATA_KEY_ART_URI)) add("file")
            if (metadata?.getBitmap(MediaMetadata.METADATA_KEY_ART) != null ||
                metadata?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON) != null
            ) {
                add("bitmap")
            }
        }.ifEmpty { listOf("none") }
        appendLine()
        appendLine("Sending now:")
        appendLine("  title: ${title?.take(40)?.let { "\"$it\"" } ?: "none"}")
        appendLine("  subtitle: ${if (has(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)) "yes" else "no"}, album: ${if (has(MediaMetadata.METADATA_KEY_ALBUM)) "yes" else "no"}")
        appendLine("  picture: ${pictures.joinToString(" + ")}")
        appendLine("  state: ${if (session == null) "not created" else stateName(controller?.playbackState?.state)}, queue: ${if (controller?.queue.isNullOrEmpty()) "no" else "yes"}")
        appendLine("  buttons: ${carButtonNames(controller?.playbackState?.actions ?: 0L)}")
        val commands = prefs(appContext).getString(KEY_COMMANDS, null).orEmpty().lines().filter(String::isNotBlank)
        appendLine("Last commands (${commands.size} of $MAX_COMMANDS):")
        if (commands.isEmpty()) appendLine("  none yet")
        commands.asReversed().forEach { line ->
            val parts = line.split('|')
            appendLine("  ${parts.getOrNull(0)} from ${parts.getOrNull(1)}, ${at(parts.getOrNull(2)?.toLongOrNull() ?: 0L)}")
        }
        val left = prefs(appContext).getString(KEY_LEFT_SCREEN, null)?.split('|')
        if (left == null || left.size < 3) {
            appendLine("App last left the screen: not yet")
        } else {
            appendLine("App last left the screen: ${at(left[0].toLongOrNull() ?: 0L)}, ${left[1]}, ${left[2]}")
        }
        val play = prefs(appContext).getString(KEY_OFFSCREEN_PLAY, null)?.split('|')
        if (play == null || play.size < 3) {
            append("Last play from the car while off screen: none yet")
        } else {
            append("Last play from the car while off screen: ${at(play[0].toLongOrNull() ?: 0L)}, ${play[1]}, ${play[2]}")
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
    fun attachPlayer(context: Context, owner: Any, callback: MediaSession.Callback, republish: () -> Unit = {}) {
        playerOwner = owner
        playerRepublish = republish
        get(context).setCallback(callback, mainHandler)
    }

    /** The player is gone; keep the metadata and let play requests reopen the app. Main thread only. */
    fun detachPlayer(context: Context, owner: Any) {
        if (playerOwner !== owner) return
        playerOwner = null
        playerRepublish = null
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
        // AAOS C9: artist, album and display subtitle are always filled (episode or subtitle, else the app name).
        val line = cardSubtitle(saved.subtitle, appName(context))
        val builder = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, LAST_PLAYED_MEDIA_ID)
            .putString(MediaMetadata.METADATA_KEY_TITLE, saved.title)
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, saved.title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, line)
            .putString(MediaMetadata.METADATA_KEY_ALBUM, line)
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, line)
        saved.subtitle?.takeIf(String::isNotBlank)?.let { subtitle ->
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

        publishQueue(context, saved.title, line) // AAOS C9
        publishIdlePausedState(mediaSession, saved.positionMs)
        mediaSession.isActive = true
        prefs(context).edit().putLong(KEY_RESTORED_AT_MS, clockMs()).apply() // AAOS C9
    }

    /** The app's label (falls back to "Nuvio"). */
    fun appName(context: Context): String =
        runCatching { context.applicationInfo.loadLabel(context.packageManager).toString() }
            .getOrNull()?.takeIf(String::isNotBlank) ?: "Nuvio"

    private var lastQueueKey: String? = null

    /**
     * AAOS C9: some car media strips read the queue instead of the metadata, so publish a one-item queue
     * (title, subtitle, picture) and let the playback state point at it. Only writes when something changed.
     */
    fun publishQueue(context: Context, title: String, subtitle: String) {
        val iconUri = artworkContentUri(context)
        val key = "$title|$subtitle|$iconUri"
        if (key == lastQueueKey) return
        val description = MediaDescription.Builder()
            .setMediaId(LAST_PLAYED_MEDIA_ID)
            .setTitle(title)
            .setSubtitle(subtitle)
            .setIconUri(iconUri)
            .build()
        runCatching { get(context).setQueue(listOf(MediaSession.QueueItem(description, ACTIVE_QUEUE_ITEM_ID))) }
            .onSuccess { lastQueueKey = key }
            .onFailure { error -> Log.w(TAG, "Failed to publish the queue", error) }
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
        override fun onPlay() {
            recordCommand(appContext, "play")
            showOpenAppPrompt(appContext)
        }

        override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) {
            recordCommand(appContext, "playFromMediaId")
            showOpenAppPrompt(appContext)
        }
    }

    /**
     * Video can only play inside the app, and Android blocks a background app from opening its own
     * activity. Following the AAOS media error guidance, show a message with an "Open Nuvio" button
     * whose PendingIntent the car UI launches, then fall back to the paused card.
     */
    fun showOpenAppPrompt(appContext: Context) {
        val mediaSession = get(appContext)
        prefs(appContext).edit() // AAOS C9 probe: who pressed play while the app was off screen, and what happened
            .putString(KEY_OFFSCREEN_PLAY, "${clockMs()}|${callerPackage()}|prompt shown, nothing played")
            .apply()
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
                .setActiveQueueItemId(ACTIVE_QUEUE_ITEM_ID)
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
                if (mediaSession.controller.playbackState?.state == PlaybackState.STATE_ERROR) {
                    // AAOS C9: with a player attached (Nuvio left the screen, so it is paused) its own state comes back.
                    playerRepublish?.takeIf { playerOwner != null }?.invoke() ?: publishIdlePausedState(mediaSession, positionMs)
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
                .setActiveQueueItemId(ACTIVE_QUEUE_ITEM_ID)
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
