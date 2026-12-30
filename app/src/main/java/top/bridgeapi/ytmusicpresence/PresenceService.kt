package top.bridgeapi.ytmusicpresence

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import java.util.concurrent.atomic.AtomicBoolean

/** Monitors supported media players' Android MediaSessions (Auto or pinned) and mirrors state to Discord. */
class PresenceService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val bridge by lazy { DiscordBridge() }
    private val stopped = AtomicBoolean(false)
    private val controllers = mutableMapOf<MediaSession.Token, ControllerRegistration>()
    private var selectionMode: PlayerSelectionMode = PlayerSelectionMode.AUTO
    private var activePlayer: MediaPlayerSource = MediaPlayerSource.YOUTUBE_MUSIC
    private var selectedToken: MediaSession.Token? = null
    private var activeSnapshot: Playback? = null
    private var manager: MediaSessionManager? = null
    private var sessionsListener: MediaSessionManager.OnActiveSessionsChangedListener? = null
    private var listenerRegistered = false
    private var sdkReady = false
    private var artworkRequest = 0L
    private var discordArtworkRequest = 0L
    private var discordArtworkAttemptKey: String? = null
    private var deferredPublishRunnable: Runnable? = null
    private var deferredPublishTrackId: String? = null
    private var deferredClearRunnable: Runnable? = null
    private lateinit var artworkCache: ArtworkCache
    private lateinit var discordArtworkResolver: DiscordArtworkResolver

    private data class ControllerRegistration(
        val controller: MediaController,
        val callback: MediaController.Callback
    )

    private val callbackPump = object : Runnable {
        override fun run() {
            if (stopped.get()) return
            runCatching { bridge.nativePump() }
                .onFailure { Log.e(TAG, "Discord SDK callback pump failed", it) }
            // The Social SDK is callback-driven. This pumps SDK completions; it does not
            // poll playback or issue network requests.
            main.postDelayed(this, CALLBACK_PUMP_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        artworkCache = ArtworkCache(applicationContext)
        discordArtworkResolver = DiscordArtworkResolver()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSharing("Stopped by user")
                return START_NOT_STICKY
            }
            ACTION_ACCESS_REVOKED -> {
                stopSharing("Notification Access was revoked")
                return START_NOT_STICKY
            }
            ACTION_ACCESS_GRANTED -> {
                if (!getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("enabled", false)) {
                    return START_NOT_STICKY
                }
            }
            ACTION_PLAYER_CHANGED -> {
                val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
                val nextMode = PlayerSelectionMode.fromPref(prefs.getString(PlayerSelectionMode.PREF_KEY, null))
                if (stopped.get() || !prefs.getBoolean("enabled", false)) {
                    selectionMode = nextMode
                    nextMode.pinnedPlayer?.let { activePlayer = it }
                    return START_NOT_STICKY
                }
                if (nextMode != selectionMode) {
                    applySelectionMode(nextMode)
                }
                return START_NOT_STICKY
            }
        }
        if (!hasNotificationAccess()) {
            Log.w(TAG, "Cannot start monitoring: Notification Access is not enabled")
            stopped.set(true)
            artworkCache.close()
            discordArtworkResolver.close()
            saveState("Notification Access is required", null, sharing = false)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        stopped.set(false)
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        selectionMode = PlayerSelectionMode.fromPref(prefs.getString(PlayerSelectionMode.PREF_KEY, null))
        activePlayer = selectionMode.pinnedPlayer ?: MediaPlayerSource.YOUTUBE_MUSIC
        prefs.edit()
            .putBoolean("enabled", true)
            .putString(MediaPlayerSource.ACTIVE_PREF_KEY, selectionMode.pinnedPlayer?.prefValue.orEmpty())
            .apply()
        val waitingLabel = selectionMode.pinnedPlayer?.displayName ?: "media"
        startForeground(NOTIFICATION_ID, notification("Waiting for $waitingLabel"))
        sdkReady = runCatching { bridge.nativeStart(activePlayer.discordApplicationId) }
            .onFailure { Log.e(TAG, "Discord Social SDK initialization failed", it) }
            .getOrDefault(false)
        Log.i(TAG, "Discord Social SDK initialized=$sdkReady mode=${selectionMode.prefValue} activePlayer=${activePlayer.displayName} appId=${activePlayer.discordApplicationId}")
        if (sdkReady) {
            // The service may have been process-killed while Discord retained its last
            // activity. Start from a known empty state before inspecting current sessions.
            runCatching { bridge.nativeClear() }
                .onFailure { Log.w(TAG, "Could not clear stale Discord activity on service start", it) }
        }
        main.removeCallbacks(callbackPump)
        main.post(callbackPump)
        registerMediaSessionMonitoring()
        if (listenerRegistered) refreshActiveSessions()
        return START_NOT_STICKY
    }

    private fun applySelectionMode(nextMode: PlayerSelectionMode) {
        Log.i(TAG, "Switching detection mode from ${selectionMode.prefValue} to ${nextMode.prefValue}")
        clearDiscordActivity("changed detection mode to ${nextMode.menuLabel}")
        controllers.values.forEach { runCatching { it.controller.unregisterCallback(it.callback) } }
        controllers.clear()
        selectedToken = null
        activeSnapshot = null
        lastPublishedSignature = null
        lastPublishedTrackId = null
        lastPublishedStartMs = 0L
        lastPublishedEndMs = 0L
        cancelDeferredPublish()
        cancelDeferredClear()
        artworkRequest++
        discordArtworkRequest++
        discordArtworkAttemptKey = null
        persistArtworkPath(null)

        selectionMode = nextMode
        val initialPlayer = nextMode.pinnedPlayer ?: activePlayer
        ensureActiveDiscordPlayer(initialPlayer, forceClear = true)
        persistActivePlayer(nextMode.pinnedPlayer)
        val waitingLabel = nextMode.pinnedPlayer?.displayName ?: "media"
        saveState("Sharing — waiting for $waitingLabel", null, sharing = true)
        if (listenerRegistered) refreshActiveSessions() else registerMediaSessionMonitoring()
    }

    private fun ensureActiveDiscordPlayer(player: MediaPlayerSource, forceClear: Boolean = false) {
        val playerChanged = activePlayer != player
        if (!playerChanged && sdkReady && !forceClear) return
        if (playerChanged) {
            Log.i(TAG, "Smart/active player switch: ${activePlayer.displayName} -> ${player.displayName}")
            clearDiscordActivity("switched active player to ${player.displayName}")
            activeSnapshot = null
            artworkRequest++
            discordArtworkRequest++
            discordArtworkAttemptKey = null
            persistArtworkPath(null)
        }
        activePlayer = player
        sdkReady = runCatching { bridge.nativeStart(activePlayer.discordApplicationId) }
            .onFailure { Log.e(TAG, "Discord Social SDK initialization failed for ${activePlayer.displayName}", it) }
            .getOrDefault(false)
        Log.i(TAG, "Discord Social SDK ready=$sdkReady player=${activePlayer.displayName} appId=${activePlayer.discordApplicationId}")
        if (sdkReady && (playerChanged || forceClear)) {
            runCatching { bridge.nativeClear() }
                .onFailure { Log.w(TAG, "Could not clear stale Discord activity after player switch", it) }
        }
    }

    private fun registerMediaSessionMonitoring() {
        if (listenerRegistered || stopped.get()) return
        try {
            val mediaSessionManager = getSystemService(MediaSessionManager::class.java)
            val listenerComponent = ComponentName(this, MediaSessionAccessListener::class.java)
            val listener = MediaSessionManager.OnActiveSessionsChangedListener { active ->
                main.post { if (!stopped.get()) updateControllers(active.orEmpty()) }
            }
            mediaSessionManager.addOnActiveSessionsChangedListener(listener, listenerComponent, main)
            manager = mediaSessionManager
            sessionsListener = listener
            listenerRegistered = true
            updateControllers(mediaSessionManager.getActiveSessions(listenerComponent))
            Log.i(TAG, "Registered MediaSessionManager active-session listener (mode=${selectionMode.prefValue})")
        } catch (security: SecurityException) {
            Log.e(TAG, "MediaSession access denied; verify Notification Access", security)
            stopSharing("Notification Access is unavailable")
        } catch (error: Exception) {
            Log.e(TAG, "Could not register MediaSession listener", error)
            saveState("Could not monitor media sessions", null, sharing = true)
        }
    }

    private fun updateControllers(active: List<MediaController>) {
        if (stopped.get()) return
        val matchingControllers = active.filter { selectionMode.acceptsPackage(it.packageName) }
        val tokens = matchingControllers.mapTo(mutableSetOf()) { it.sessionToken }

        controllers.keys.toList().filterNot(tokens::contains).forEach { token ->
            controllers.remove(token)?.let { registration ->
                runCatching { registration.controller.unregisterCallback(registration.callback) }
            }
        }
        matchingControllers.forEach { controller ->
            val token = controller.sessionToken
            if (!controllers.containsKey(token)) {
                val callback = object : MediaController.Callback() {
                    override fun onPlaybackStateChanged(state: PlaybackState?) {
                        main.post { if (!stopped.get()) refreshSelectedController() }
                    }

                    override fun onExtrasChanged(extras: android.os.Bundle?) {
                        main.post { if (!stopped.get()) refreshSelectedController() }
                    }

                    override fun onQueueChanged(queue: List<MediaSession.QueueItem>?) {
                        main.post { if (!stopped.get()) refreshSelectedController() }
                    }

                    override fun onMetadataChanged(metadata: MediaMetadata?) {
                        main.post { if (!stopped.get()) refreshSelectedController() }
                    }

                    override fun onSessionDestroyed() {
                        main.post { if (!stopped.get()) refreshActiveSessions() }
                    }
                }
                controllers[token] = ControllerRegistration(controller, callback)
                runCatching { controller.registerCallback(callback, main) }
                    .onFailure { Log.e(TAG, "Could not register controller callback for ${controller.packageName}", it) }
            }
        }

        val selected = chooseController(matchingControllers)
        if (selected == null) {
            if (selectedToken != null || activeSnapshot != null) {
                Log.i(TAG, "No active supported MediaSession; clearing Discord activity")
                selectedToken = null
                activeSnapshot = null
                artworkRequest++
                discordArtworkRequest++
                discordArtworkAttemptKey = null
                clearDiscordActivity("MediaSession disappeared")
                persistArtworkPath(null)
            }
            persistActivePlayer(selectionMode.pinnedPlayer)
            val waitingLabel = selectionMode.pinnedPlayer?.displayName ?: "media"
            saveState("Sharing — waiting for $waitingLabel", null, sharing = true)
            return
        }

        selectedToken = selected.sessionToken
        publishController(selected)
    }

    private fun chooseController(candidates: List<MediaController>): MediaController? {
        if (candidates.isEmpty()) return null
        val currentToken = selectedToken
        val currentPlayerPkg = activePlayer.packageName
        return candidates.maxWithOrNull(
            compareBy<MediaController> { controller ->
                when (controller.playbackState?.state) {
                    PlaybackState.STATE_PLAYING,
                    PlaybackState.STATE_FAST_FORWARDING,
                    PlaybackState.STATE_REWINDING -> 5
                    PlaybackState.STATE_BUFFERING,
                    PlaybackState.STATE_CONNECTING -> 4
                    PlaybackState.STATE_PAUSED -> 3
                    PlaybackState.STATE_STOPPED -> 2
                    PlaybackState.STATE_NONE,
                    null -> 1
                    else -> 2
                }
            }.thenBy { controller ->
                // Within the same state (e.g. YouTube briefly PAUSED while seeking alongside an old
                // paused session from another player), prefer the currently active player/session.
                when {
                    currentToken != null && controller.sessionToken == currentToken -> 2
                    controller.packageName == currentPlayerPkg -> 1
                    else -> 0
                }
            }.thenBy { controller ->
                controller.playbackState?.lastPositionUpdateTime ?: 0L
            }
        )
    }

    private fun refreshSelectedController() {
        val candidates = controllers.values
            .map { it.controller }
            .filter { selectionMode.acceptsPackage(it.packageName) }
        val selected = chooseController(candidates)
        if (selected == null) refreshActiveSessions() else {
            selectedToken = selected.sessionToken
            publishController(selected)
        }
    }

    private fun refreshActiveSessions() {
        if (stopped.get()) return
        val mediaSessionManager = manager ?: return
        try {
            val component = ComponentName(this, MediaSessionAccessListener::class.java)
            updateControllers(mediaSessionManager.getActiveSessions(component))
        } catch (error: SecurityException) {
            Log.e(TAG, "Notification Access was revoked while monitoring", error)
            stopSharing("Notification Access was revoked")
        }
    }

    private fun publishController(controller: MediaController) {
        if (!selectionMode.acceptsPackage(controller.packageName)) return
        val targetPlayer = MediaPlayerSource.fromPackageName(controller.packageName) ?: return
        ensureActiveDiscordPlayer(targetPlayer)
        persistActivePlayer(targetPlayer)
        val raw = Playback.from(controller, targetPlayer) ?: run {
            clearIfNoUsableState("${targetPlayer.displayName} has no readable playback state")
            return
        }
        val old = activeSnapshot
        val sameTrack = old != null && old.player == raw.player && old.sessionToken == raw.sessionToken && old.trackKey == raw.trackKey
        val snapshot = raw.withMissingMetadataFrom(old?.takeIf { sameTrack })

        // Keep logs useful without recording the user's listening history.
        Log.i(TAG, "${targetPlayer.displayName} MediaSession: state=${snapshot.state} titlePresent=${snapshot.title.isNotBlank()} artistPresent=${snapshot.artist.isNotBlank()} albumPresent=${snapshot.album.isNotBlank()} positionMs=${snapshot.currentPositionMs()} durationMs=${snapshot.durationMs ?: -1}")
        when (snapshot.state) {
            Playback.State.NONE, Playback.State.STOPPED -> {
                clearIfNoUsableState("${targetPlayer.displayName} state=${snapshot.state}")
                return
            }
            Playback.State.PLAYING, Playback.State.PAUSED, Playback.State.BUFFERING -> Unit
        }
        val notPlaying = snapshot.state != Playback.State.PLAYING
        if (notPlaying) {
            val reason = if (snapshot.state == Playback.State.PAUSED) "playback paused" else "playback buffering"
            if (targetPlayer == MediaPlayerSource.YOUTUBE) {
                // YouTube briefly reports PAUSED/BUFFERING during timeline scrubbing/seeking.
                // Hold the clear briefly so quick seeks update timestamps seamlessly without dropping the card.
                scheduleDeferredClear(reason)
            } else {
                clearDiscordActivity(reason)
            }
        } else {
            cancelDeferredClear()
        }
        if (snapshot.title.isBlank()) {
            if (!sameTrack) persistArtworkPath(null)
            if (!sameTrack && lastPublishedSignature != null) {
                Log.i(TAG, "Clearing previous Discord activity while waiting for new track metadata")
                clearDiscordActivity("waiting for new track metadata")
                persistArtworkPath(null)
            }
            activeSnapshot = snapshot
            saveState(artworkPresenceStatus(snapshot, "${targetPlayer.displayName} - waiting for track metadata"), snapshot, sharing = true)
            return
        }

        activeSnapshot = snapshot
        val request = ++artworkRequest
        val localArtwork = snapshot.cachedArtworkPath
        if (localArtwork != null) {
            persistArtworkPath(localArtwork)
        } else {
            // Do not leave the previous track's cached image visible while new artwork
            // is being read or downloaded (or if the new image cannot be cached).
            persistArtworkPath(null)
            if (snapshot.artworkUri.isNotBlank() || snapshot.artworkBitmap != null) {
                artworkCache.cache(snapshot.artworkUri, snapshot.artworkBitmap, snapshot.trackKey) { path ->
                    main.post {
                        if (request != artworkRequest || stopped.get()) return@post
                        if (path != null) {
                            val updatedSnapshot = activeSnapshot?.copy(cachedArtworkPath = path)
                            activeSnapshot = updatedSnapshot
                            persistArtworkPath(path)
                            updatedSnapshot?.let { saveState(artworkPresenceStatus(it), it, sharing = true) }
                        }
                    }
                }
            }
        }

        // The SDK has timestamp set/clear operations but no paused-timer mode. Discord
        // can keep interpolating the old start/end pair after a partial timestamp clear.
        // Match the reference extension's intentional idle behavior: retain the track in
        // our UI, hide Discord presence while paused/buffering, and republish a complete
        // activity from MediaSession's latest position when playback resumes.
        if (notPlaying) {
            Log.i(TAG, "Discord activity hidden: state=${snapshot.state}; track remains available in app UI")
            saveState(artworkPresenceStatus(snapshot), snapshot, sharing = true)
            return
        }

        val position = snapshot.currentPositionMs()
        val duration = snapshot.durationMs ?: 0L
        val (start, end) = if (position != null) {
            val startTime = (System.currentTimeMillis() - position).coerceAtLeast(1L)
            startTime to if (duration > 0L) startTime + duration else 0L
        } else 0L to 0L

        val trackId = "${targetPlayer.prefValue}|${snapshot.sessionToken.hashCode()}|${snapshot.trackKey}|${snapshot.title}|${snapshot.artist}"
        val baseSignature = "$trackId|${snapshot.album}|${snapshot.discordArtworkUrl}|${snapshot.detailsUrl}|${snapshot.stateUrl}|${snapshot.largeUrl}|${snapshot.state.name}"
        val timestampsChanged = (start == 0L) != (lastPublishedStartMs == 0L) ||
            (end == 0L) != (lastPublishedEndMs == 0L) ||
            kotlin.math.abs(start - lastPublishedStartMs) > TIMESTAMP_DRIFT_TOLERANCE_MS ||
            kotlin.math.abs(end - lastPublishedEndMs) > TIMESTAMP_DRIFT_TOLERANCE_MS
        val isDuplicate = baseSignature == lastPublishedSignature && !timestampsChanged

        val needsArtwork = snapshot.discordArtworkUrl.isBlank()
        val needsLinks = snapshot.detailsUrl.isBlank() || snapshot.stateUrl.isBlank()

        if (needsArtwork || needsLinks) {
            val lookupKey = "$trackId|$needsArtwork|$needsLinks|${snapshot.artworkBitmap != null}"
            val waitingForFirstMetadata = lastPublishedTrackId != trackId
            if (lookupKey != discordArtworkAttemptKey) {
                discordArtworkAttemptKey = lookupKey
                val resolveId = ++discordArtworkRequest
                discordArtworkResolver.resolve(
                    player = targetPlayer,
                    title = snapshot.title,
                    artist = snapshot.artist,
                    album = snapshot.album,
                    durationMs = snapshot.durationMs,
                    bitmap = if (needsArtwork) snapshot.artworkBitmap else null,
                    needsArtwork = needsArtwork,
                    needsLinks = needsLinks
                ) { resolved ->
                    main.post {
                        if (resolveId != discordArtworkRequest || stopped.get()) return@post
                        val current = activeSnapshot ?: return@post
                        if (current.player != targetPlayer || current.trackKey != snapshot.trackKey) return@post

                        val nextArtworkUrl = if (current.discordArtworkUrl.isBlank() && !resolved?.url.isNullOrBlank()) {
                            resolved!!.url!!
                        } else {
                            current.discordArtworkUrl
                        }
                        val nextArtworkSource = if (current.discordArtworkUrl.isBlank() && resolved?.source != null && !resolved.url.isNullOrBlank()) {
                            resolved.source
                        } else {
                            current.artworkSource
                        }
                        val nextDetailsUrl = current.detailsUrl.ifBlank { resolved?.detailsUrl.orEmpty() }
                        val nextStateUrl = current.stateUrl.ifBlank { resolved?.stateUrl.orEmpty() }
                        val nextLargeUrl = current.largeUrl.ifBlank { resolved?.largeUrl.orEmpty() }
                        val changed = nextArtworkUrl != current.discordArtworkUrl ||
                            nextDetailsUrl != current.detailsUrl ||
                            nextStateUrl != current.stateUrl ||
                            nextLargeUrl != current.largeUrl

                        if (changed) {
                            cancelDeferredPublish()
                            val updated = current.copy(
                                discordArtworkUrl = nextArtworkUrl,
                                artworkSource = nextArtworkSource,
                                detailsUrl = nextDetailsUrl,
                                stateUrl = nextStateUrl,
                                largeUrl = nextLargeUrl
                            )
                            activeSnapshot = updated
                            if (updated.state == Playback.State.PLAYING) {
                                publishLiveSnapshot(targetPlayer, updated)
                            }
                            saveState(artworkPresenceStatus(updated), updated, sharing = true)
                        } else if (deferredPublishTrackId == trackId) {
                            // Lookup finished without adding new fields; publish immediately instead of waiting.
                            cancelDeferredPublish()
                            if (current.state == Playback.State.PLAYING) {
                                publishLiveSnapshot(targetPlayer, current)
                            }
                        }
                    }
                }
            }

            if (waitingForFirstMetadata) {
                // Hold the initial update briefly so Discord's presence rate limit isn't burned
                // before our cover art & clickable link lookup completes.
                scheduleDeferredPublish(targetPlayer, trackId)
            } else if (!isDuplicate) {
                cancelDeferredPublish()
                publishToDiscord(targetPlayer, snapshot, position, start, end, trackId, baseSignature)
            } else {
                Log.d(TAG, "Skipping duplicate MediaSession activity update")
            }
        } else {
            cancelDeferredPublish()
            if (!isDuplicate) {
                publishToDiscord(targetPlayer, snapshot, position, start, end, trackId, baseSignature)
            } else {
                Log.d(TAG, "Skipping duplicate MediaSession activity update")
            }
        }

        val playbackStatus = when (snapshot.state) {
            Playback.State.PLAYING -> "Sharing — Playing"
            Playback.State.PAUSED -> "Sharing — Paused"
            Playback.State.BUFFERING -> "Sharing — Buffering"
            else -> "Sharing"
        }
        val localArtworkNotice = if (snapshot.discordArtworkUrl.isBlank() &&
            snapshot.trackArtworkAvailable) {
            " — resolving Discord cover"
        } else ""
        val status = artworkPresenceStatus(snapshot, playbackStatus, localArtworkNotice)
        saveState(status, snapshot, sharing = true)
    }

    private fun scheduleDeferredPublish(targetPlayer: MediaPlayerSource, trackId: String) {
        if (deferredPublishTrackId == trackId && deferredPublishRunnable != null) return
        cancelDeferredPublish()
        deferredPublishTrackId = trackId
        val runnable = Runnable {
            deferredPublishRunnable = null
            deferredPublishTrackId = null
            if (stopped.get()) return@Runnable
            val current = activeSnapshot ?: return@Runnable
            if (current.player != targetPlayer || current.state != Playback.State.PLAYING) return@Runnable
            val currentTrackId = "${targetPlayer.prefValue}|${current.sessionToken.hashCode()}|${current.trackKey}|${current.title}|${current.artist}"
            if (currentTrackId != trackId) return@Runnable
            Log.i(TAG, "Cover grace window elapsed; publishing ${targetPlayer.displayName} activity")
            publishLiveSnapshot(targetPlayer, current)
        }
        deferredPublishRunnable = runnable
        main.postDelayed(runnable, COVER_GRACE_DELAY_MS)
    }

    private fun cancelDeferredPublish() {
        deferredPublishRunnable?.let { main.removeCallbacks(it) }
        deferredPublishRunnable = null
        deferredPublishTrackId = null
    }

    private fun scheduleDeferredClear(reason: String) {
        cancelDeferredPublish()
        if (lastPublishedSignature == null || deferredClearRunnable != null) return
        val runnable = Runnable {
            deferredClearRunnable = null
            if (stopped.get()) return@Runnable
            val current = activeSnapshot
            if (current != null && current.player == activePlayer && current.state == Playback.State.PLAYING) {
                return@Runnable
            }
            clearDiscordActivity(reason)
        }
        deferredClearRunnable = runnable
        main.postDelayed(runnable, YOUTUBE_PAUSE_CLEAR_DELAY_MS)
    }

    private fun cancelDeferredClear() {
        deferredClearRunnable?.let { main.removeCallbacks(it) }
        deferredClearRunnable = null
    }

    private fun publishLiveSnapshot(targetPlayer: MediaPlayerSource, snapshot: Playback) {
        val livePos = snapshot.currentPositionMs()
        val liveDur = snapshot.durationMs ?: 0L
        val (liveStart, liveEnd) = if (livePos != null) {
            val st = (System.currentTimeMillis() - livePos).coerceAtLeast(1L)
            st to if (liveDur > 0L) st + liveDur else 0L
        } else 0L to 0L
        val trackId = "${targetPlayer.prefValue}|${snapshot.sessionToken.hashCode()}|${snapshot.trackKey}|${snapshot.title}|${snapshot.artist}"
        val baseSignature = "$trackId|${snapshot.album}|${snapshot.discordArtworkUrl}|${snapshot.detailsUrl}|${snapshot.stateUrl}|${snapshot.largeUrl}|${snapshot.state.name}"
        publishToDiscord(targetPlayer, snapshot, livePos, liveStart, liveEnd, trackId, baseSignature)
    }

    private fun publishToDiscord(
        targetPlayer: MediaPlayerSource,
        snapshot: Playback,
        position: Long?,
        start: Long,
        end: Long,
        trackId: String,
        baseSignature: String
    ) {
        lastPublishedSignature = baseSignature
        lastPublishedTrackId = trackId
        lastPublishedStartMs = start
        lastPublishedEndMs = end
        if (sdkReady) {
            Log.i(TAG, "Discord artwork selection: source=${snapshot.artworkSource} urlPresent=${snapshot.discordArtworkUrl.isNotBlank()}")
            Log.i(
                TAG,
                "Publishing Discord activity: player=${targetPlayer.displayName} type=${targetPlayer.activityType} " +
                    "state=${snapshot.state} detailsUrl=${snapshot.detailsUrl.isNotBlank()} " +
                    "stateUrl=${snapshot.stateUrl.isNotBlank()} largeUrl=${snapshot.largeUrl.isNotBlank()} " +
                    "positionMs=${position ?: -1} startMs=$start endMs=$end"
            )
            runCatching {
                bridge.nativePublish(
                    targetPlayer.displayName,
                    targetPlayer.activityType,
                    targetPlayer.useDetailsStatusDisplay,
                    targetPlayer.playBadgeAssetId,
                    snapshot.title,
                    snapshot.artist,
                    snapshot.album,
                    snapshot.discordArtworkUrl,
                    snapshot.detailsUrl,
                    snapshot.stateUrl,
                    snapshot.largeUrl,
                    start,
                    end
                )
            }.onFailure { Log.e(TAG, "Discord Rich Presence update failed", it) }
        } else {
            Log.e(TAG, "Discord Rich Presence not published: Social SDK client did not initialize")
        }
    }

    private fun artworkPresenceStatus(
        snapshot: Playback,
        playbackStatus: String = when (snapshot.state) {
            Playback.State.PLAYING -> "Sharing - Playing"
            Playback.State.PAUSED -> "Sharing - Paused (Discord activity hidden)"
            Playback.State.BUFFERING -> "Sharing - Buffering (Discord activity hidden)"
            else -> "Sharing"
        },
        localArtworkNotice: String = ""
    ): String {
        val localArtworkStatus = if (snapshot.cachedArtworkPath != null || snapshot.artworkBitmap != null ||
            snapshot.trackArtworkAvailable || localArtworkNotice.isNotBlank()) {
            "Local artwork available"
        } else {
            "No local artwork available"
        }
        val discordArtworkStatus = when (snapshot.artworkSource) {
            Playback.ArtworkSource.HTTPS_METADATA -> "Discord image: HTTPS artwork URL"
            Playback.ArtworkSource.YOUTUBE_THUMBNAIL -> "Discord image: derived YouTube thumbnail URL"
            Playback.ArtworkSource.QUEUE_ARTWORK -> "Discord image: matched MediaSession queue artwork URL"
            Playback.ArtworkSource.REMOTE_LOOKUP -> "Discord image: matched public lookup artwork URL"
            Playback.ArtworkSource.UPLOADED_ARTWORK -> "Discord image: uploaded local cover artwork URL"
            Playback.ArtworkSource.LOCAL_ONLY -> "Discord image unavailable (local artwork only)"
            Playback.ArtworkSource.NONE -> "Discord image unavailable (no artwork source)"
        }
        val status = "$playbackStatus | $localArtworkStatus | $discordArtworkStatus"
        return if (sdkReady) status else "Discord SDK unavailable | $status"
    }

    private var lastPublishedSignature: String? = null
    private var lastPublishedTrackId: String? = null
    private var lastPublishedStartMs: Long = 0L
    private var lastPublishedEndMs: Long = 0L

    /** Clears only a submitted Discord activity; repeated paused callbacks do no work. */
    private fun clearDiscordActivity(reason: String) {
        cancelDeferredPublish()
        cancelDeferredClear()
        if (lastPublishedSignature == null) return
        Log.i(TAG, "Clearing Discord Rich Presence: $reason")
        runCatching { bridge.nativeClear() }
            .onFailure { Log.e(TAG, "Discord Rich Presence clear failed: $reason", it) }
        lastPublishedSignature = null
        lastPublishedTrackId = null
        lastPublishedStartMs = 0L
        lastPublishedEndMs = 0L
    }

    private fun clearIfNoUsableState(reason: String) {
        clearDiscordActivity(reason)
        activeSnapshot = null
        lastPublishedSignature = null
        lastPublishedTrackId = null
        lastPublishedStartMs = 0L
        lastPublishedEndMs = 0L
        artworkRequest++
        discordArtworkRequest++
        discordArtworkAttemptKey = null
        persistArtworkPath(null)
        saveState("Sharing — $reason", null, sharing = true)
    }

    private fun persistArtworkPath(path: String?) {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        if (prefs.getString("artworkPath", null) == path) return
        prefs.edit().putString("artworkPath", path).apply()
        sendStateChanged()
    }

    private fun persistActivePlayer(player: MediaPlayerSource?) {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val value = player?.prefValue.orEmpty()
        if (prefs.getString(MediaPlayerSource.ACTIVE_PREF_KEY, "") == value) return
        prefs.edit().putString(MediaPlayerSource.ACTIVE_PREF_KEY, value).apply()
        sendStateChanged()
    }

    private fun saveState(status: String, snapshot: Playback?, sharing: Boolean) {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val title = snapshot?.title.orEmpty()
        val artist = snapshot?.artist.orEmpty()
        val album = snapshot?.album.orEmpty()
        val playbackState = snapshot?.state?.name.orEmpty()
        val track = listOfNotNull(snapshot?.title, snapshot?.artist?.takeIf(String::isNotBlank)).joinToString(" — ")
        val changed = prefs.getBoolean("enabled", false) != sharing ||
            prefs.getString("status", null) != status || prefs.getString("title", null) != title ||
            prefs.getString("artist", null) != artist || prefs.getString("album", null) != album ||
            prefs.getString("playbackState", null) != playbackState || prefs.getString("track", null) != track
        if (!changed) return
        prefs.edit()
            .putBoolean("enabled", sharing)
            .putString("status", status)
            .putString("title", title)
            .putString("artist", artist)
            .putString("album", album)
            .putString("playbackState", playbackState)
            .putString("track", track)
            .apply()
        if (sharing) getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(status))
        sendStateChanged()
    }

    private fun sendStateChanged() {
        sendBroadcast(Intent(ACTION_STATE_CHANGED).setPackage(packageName))
    }

    private fun notification(text: String): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, PresenceService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Media Presence")
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(0, "Stop sharing", stopIntent)
            .build()
    }

    private fun stopSharing(reason: String) {
        if (!stopped.compareAndSet(false, true)) return
        unregisterMediaSessionMonitoring()
        main.removeCallbacks(callbackPump)
        controllers.values.forEach { runCatching { it.controller.unregisterCallback(it.callback) } }
        controllers.clear()
        selectedToken = null
        activeSnapshot = null
        lastPublishedSignature = null
        lastPublishedTrackId = null
        lastPublishedStartMs = 0L
        lastPublishedEndMs = 0L
        cancelDeferredPublish()
        cancelDeferredClear()
        artworkRequest++
        discordArtworkRequest++
        discordArtworkAttemptKey = null
        runCatching { bridge.nativeStop() }
            .onFailure { Log.e(TAG, "Discord SDK shutdown failed", it) }
        artworkCache.close()
        discordArtworkResolver.close()
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putBoolean("enabled", false)
            .putString("status", reason)
            .putString("title", "")
            .putString("artist", "")
            .putString("album", "")
            .putString("track", "")
            .putString("playbackState", "")
            .putString("artworkPath", "")
            .putString(MediaPlayerSource.ACTIVE_PREF_KEY, "")
            .apply()
        sendStateChanged()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun unregisterMediaSessionMonitoring() {
        if (!listenerRegistered) return
        runCatching {
            sessionsListener?.let { manager?.removeOnActiveSessionsChangedListener(it) }
        }.onFailure { Log.w(TAG, "Could not unregister active-session listener", it) }
        sessionsListener = null
        manager = null
        listenerRegistered = false
    }

    private fun hasNotificationAccess(): Boolean = MediaSessionAccessListener.isEnabled(this)

    override fun onDestroy() {
        if (!stopped.get()) stopSharing("Sharing stopped")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL = "music_presence"
        const val PREFS = "presence"
        const val ACTION_STATE_CHANGED = "top.bridgeapi.ytmusicpresence.STATE_CHANGED"
        const val ACTION_ACCESS_REVOKED = "top.bridgeapi.ytmusicpresence.ACCESS_REVOKED"
        const val ACTION_ACCESS_GRANTED = "top.bridgeapi.ytmusicpresence.ACCESS_GRANTED"
        const val ACTION_PLAYER_CHANGED = "top.bridgeapi.ytmusicpresence.PLAYER_CHANGED"
        private const val ACTION_STOP = "top.bridgeapi.ytmusicpresence.STOP"
        private const val NOTIFICATION_ID = 37
        private const val CALLBACK_PUMP_INTERVAL_MS = 250L
        private const val COVER_GRACE_DELAY_MS = 1_800L
        private const val YOUTUBE_PAUSE_CLEAR_DELAY_MS = 2_000L
        private const val TIMESTAMP_DRIFT_TOLERANCE_MS = 1_500L
        private const val TAG = "YTMusicPresence"

        fun requestStop(context: android.content.Context) {
            context.startService(Intent(context, PresenceService::class.java).setAction(ACTION_STOP))
        }

        fun notifyPlayerChanged(context: android.content.Context) {
            context.startService(Intent(context, PresenceService::class.java).setAction(ACTION_PLAYER_CHANGED))
        }
    }
}
