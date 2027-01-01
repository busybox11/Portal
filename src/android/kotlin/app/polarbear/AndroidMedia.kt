package app.polarbear

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.util.Log
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

/**
 * Granted Notification Access so Portal can observe active Android
 * MediaSessions and expose them to Linux over MPRIS2. Portal never reads
 * notification contents.
 */
class AndroidMediaListenerService : NotificationListenerService() {
    override fun onListenerConnected() {
        AndroidMedia.onListenerConnected(applicationContext)
    }

    override fun onListenerDisconnected() {
        AndroidMedia.onListenerDisconnected()
    }
}

/**
 * Mirrors active Android MediaSessions into the Linux session via DesktopBridge
 * so playerctl, desktop widgets and media keys can see and control them.
 */
internal object AndroidMedia {
    private const val TAG = "AndroidMedia"
    private const val ART_MAX_PIXELS = 512
    private const val DEBOUNCE_MS = 80L

    private val main = Handler(Looper.getMainLooper())
    private val artWorker = Executors.newSingleThreadExecutor {
        Thread(it, "android-media-art").apply { isDaemon = true }
    }
    private val connectionEpoch = AtomicLong(0L)

    // Accessed only on artWorker.
    private val sentArtKeys = HashMap<String, String>()

    // Accessed only on main thread.
    private var appContext: Context? = null
    private var desktopConnected = false
    private var watching = false
    private var nextSuffix = 2
    private val sessions = LinkedHashMap<MediaSession.Token, TrackedSession>()

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        syncSessions(controllers.orEmpty())
    }

    private class TrackedSession(
        val id: String,
        val packageName: String,
        val identity: String,
        val controller: MediaController,
        val callback: MediaController.Callback,
        var published: Boolean = false,
        var lastStatus: String = "Stopped",
        var lastTrackKey: String = "",
        var lastReportedPosMs: Long = 0L,
        var lastReportedAtMs: Long = 0L,
        var lastReportedRate: Float = 1f,
        var pendingPublish: Runnable? = null,
    )

    fun component(context: Context): ComponentName =
        ComponentName(context.packageName, AndroidMediaListenerService::class.java.name)

    fun hasAccess(context: Context): Boolean {
        val target = component(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            val granted = runCatching {
                context.getSystemService(NotificationManager::class.java)
                    ?.isNotificationListenerAccessGranted(target) == true
            }.getOrDefault(false)
            if (granted) return true
        }
        return Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners",
        )?.split(':')
            ?.any { ComponentName.unflattenFromString(it) == target } == true
    }

    fun openSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val details = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                .putExtra(
                    Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                    component(context).flattenToString(),
                )
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val opened = runCatching { context.startActivity(details) }.isSuccess
            if (opened) return
        }
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure { error ->
            Log.w(TAG, "Could not open notification listener settings", error)
        }
    }

    fun desktopStarted(context: Context) {
        val app = context.applicationContext
        connectionEpoch.incrementAndGet()
        artWorker.execute { sentArtKeys.clear() }
        main.post {
            appContext = app
            desktopConnected = true
            if (watching) {
                refreshActiveAndRepublish(app)
            } else {
                startWatching()
            }
        }
    }

    fun desktopStopped() {
        connectionEpoch.incrementAndGet()
        main.post {
            desktopConnected = false
            stopWatching(sendClear = false)
        }
    }

    fun onListenerConnected(context: Context) {
        val app = context.applicationContext
        main.post {
            appContext = app
            if (desktopConnected) startWatching()
        }
    }

    fun onListenerDisconnected() {
        main.post {
            stopWatching(sendClear = desktopConnected)
        }
    }

    fun refresh(context: Context) {
        val app = context.applicationContext
        main.post {
            appContext = app
            if (!desktopConnected) return@post
            if (hasAccess(app)) {
                startWatching()
            } else {
                stopWatching(sendClear = true)
            }
        }
    }

    private fun startWatching() {
        val app = appContext ?: return
        if (!desktopConnected || !hasAccess(app)) return
        val manager = app.getSystemService(MediaSessionManager::class.java) ?: return
        val listenerComponent = component(app)
        if (!watching) {
            try {
                manager.addOnActiveSessionsChangedListener(sessionsListener, listenerComponent, main)
                watching = true
            } catch (error: SecurityException) {
                Log.w(TAG, "Notification access denied for media sessions", error)
                return
            }
        }
        val active = try {
            manager.getActiveSessions(listenerComponent)
        } catch (error: SecurityException) {
            Log.w(TAG, "Could not query active media sessions", error)
            stopWatching(sendClear = true)
            return
        }
        syncSessions(active)
    }

    private fun refreshActiveAndRepublish(app: Context) {
        if (!hasAccess(app)) {
            stopWatching(sendClear = true)
            return
        }
        val manager = app.getSystemService(MediaSessionManager::class.java) ?: return
        val active = try {
            manager.getActiveSessions(component(app))
        } catch (error: SecurityException) {
            Log.w(TAG, "Could not refresh active media sessions", error)
            stopWatching(sendClear = true)
            return
        }
        syncSessions(active)
        for (tracked in sessions.values) {
            publishSession(tracked, forceArt = true)
        }
    }

    private fun stopWatching(sendClear: Boolean) {
        val app = appContext
        if (watching && app != null) {
            runCatching {
                app.getSystemService(MediaSessionManager::class.java)
                    ?.removeOnActiveSessionsChangedListener(sessionsListener)
            }
        }
        watching = false
        for (tracked in sessions.values) {
            tracked.pendingPublish?.let(main::removeCallbacks)
            tracked.pendingPublish = null
            runCatching { tracked.controller.unregisterCallback(tracked.callback) }
        }
        sessions.clear()
        artWorker.execute { sentArtKeys.clear() }
        if (sendClear) {
            DesktopBridge.send(JSONObject().put("type", "android-media-clear"))
        }
    }

    private fun syncSessions(controllers: List<MediaController>) {
        val app = appContext ?: return
        // Never mirror Portal's own DesktopMedia session back into Linux.
        val filtered = controllers.filter { it.packageName != app.packageName }
        val activeTokens = filtered.mapTo(HashSet()) { it.sessionToken }

        val iterator = sessions.entries.iterator()
        while (iterator.hasNext()) {
            val (token, tracked) = iterator.next()
            if (token in activeTokens) continue
            tracked.pendingPublish?.let(main::removeCallbacks)
            tracked.pendingPublish = null
            runCatching { tracked.controller.unregisterCallback(tracked.callback) }
            iterator.remove()
            val removedId = tracked.id
            artWorker.execute { sentArtKeys.remove(removedId) }
            if (tracked.published && desktopConnected) {
                DesktopBridge.send(
                    JSONObject()
                        .put("type", "android-media-remove")
                        .put("id", removedId),
                )
            }
        }

        val activeIds = sessions.values.mapTo(HashSet()) { it.id }
        for (controller in filtered) {
            val token = controller.sessionToken
            if (token in sessions) continue
            val pkg = controller.packageName
            val id = allocateSessionId(pkg, activeIds) { nextSuffix++ }
            activeIds.add(id)
            val identity = resolveAppLabel(app, pkg)
            lateinit var tracked: TrackedSession
            val callback = object : MediaController.Callback() {
                override fun onMetadataChanged(metadata: MediaMetadata?) {
                    schedulePublish(tracked, DEBOUNCE_MS)
                }

                override fun onPlaybackStateChanged(state: PlaybackState?) {
                    schedulePublish(tracked, DEBOUNCE_MS)
                }

                override fun onSessionDestroyed() {
                    main.post {
                        removeTracked(token)
                    }
                }
            }
            tracked = TrackedSession(
                id = id,
                packageName = pkg,
                identity = identity,
                controller = controller,
                callback = callback,
            )
            sessions[token] = tracked
            runCatching { controller.registerCallback(callback, main) }
            schedulePublish(tracked, 0L)
        }
    }

    private fun removeTracked(token: MediaSession.Token) {
        val tracked = sessions.remove(token) ?: return
        tracked.pendingPublish?.let(main::removeCallbacks)
        tracked.pendingPublish = null
        runCatching { tracked.controller.unregisterCallback(tracked.callback) }
        val removedId = tracked.id
        artWorker.execute { sentArtKeys.remove(removedId) }
        if (tracked.published && desktopConnected) {
            DesktopBridge.send(
                JSONObject()
                    .put("type", "android-media-remove")
                    .put("id", removedId),
            )
        }
    }

    private fun schedulePublish(tracked: TrackedSession, delayMs: Long) {
        if (!desktopConnected) return
        tracked.pendingPublish?.let(main::removeCallbacks)
        val task = Runnable {
            tracked.pendingPublish = null
            if (sessions[tracked.controller.sessionToken] === tracked) {
                publishSession(tracked, forceArt = false)
            }
        }
        tracked.pendingPublish = task
        if (delayMs <= 0L) {
            main.post(task)
        } else {
            main.postDelayed(task, delayMs)
        }
    }

    private fun publishSession(tracked: TrackedSession, forceArt: Boolean) {
        val app = appContext ?: return
        if (!desktopConnected) return

        val metadata = tracked.controller.metadata
        val state = tracked.controller.playbackState
        val title = firstNonEmpty(
            metadata?.getString(MediaMetadata.METADATA_KEY_TITLE),
            metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE),
        )
        val artist = firstNonEmpty(
            metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST),
            metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE),
        )
        val album = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty()
        val albumArtist = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST).orEmpty()
        val mediaId = metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID).orEmpty()
        val durationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION)
            ?.takeIf { it > 0L } ?: 0L

        if (isDormantSession(state?.state, title, artist, album)) {
            if (tracked.published) {
                tracked.published = false
                val removedId = tracked.id
                artWorker.execute { sentArtKeys.remove(removedId) }
                DesktopBridge.send(
                    JSONObject()
                        .put("type", "android-media-remove")
                        .put("id", removedId),
                )
            }
            return
        }

        val status = mprisPlaybackStatus(state?.state ?: AndroidMediaState.STATE_NONE, tracked.lastStatus)
        val isPlaying = status == "Playing"
        val rawRate = state?.playbackSpeed ?: 1f
        val rate = if (rawRate > 0f) rawRate else 1f
        val nowElapsed = SystemClock.elapsedRealtime()
        val positionMs = extrapolatePositionMs(
            rawPositionMs = state?.position ?: -1L,
            lastUpdateElapsedMs = state?.lastPositionUpdateTime ?: 0L,
            nowElapsedMs = nowElapsed,
            rate = rate,
            isPlaying = isPlaying,
            durationMs = durationMs,
        )

        val trackKey = "$mediaId|$title|$artist|$album"
        val seeked = isSeekJump(
            sameTrack = tracked.published && trackKey == tracked.lastTrackKey,
            statusUnchanged = status == tracked.lastStatus,
            prevPosMs = tracked.lastReportedPosMs,
            prevAtElapsedMs = tracked.lastReportedAtMs,
            prevRate = tracked.lastReportedRate,
            wasPlaying = tracked.lastStatus == "Playing",
            currentPosMs = positionMs,
            nowElapsedMs = nowElapsed,
        )
        tracked.published = true
        tracked.lastStatus = status
        tracked.lastTrackKey = trackKey
        tracked.lastReportedPosMs = positionMs
        tracked.lastReportedAtMs = nowElapsed
        tracked.lastReportedRate = rate

        val caps = decodeMediaCapabilities(state?.actions ?: 0L)
        val trackId = "/org/mpris/MediaPlayer2/portal_android/track/${sha256Hex16("${tracked.id}|$trackKey")}"
        val bitmap = metadata?.let {
            it.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: it.getBitmap(MediaMetadata.METADATA_KEY_ART)
                ?: it.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        }
        val artUri = firstNonEmpty(
            metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI),
            metadata?.getString(MediaMetadata.METADATA_KEY_ART_URI),
            metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI),
        )

        val payload = JSONObject()
            .put("type", "android-media-update")
            .put("id", tracked.id)
            .put("package", tracked.packageName)
            .put("identity", tracked.identity)
            .put("status", status)
            .put("title", title)
            .put("artist", artist)
            .put("album", album)
            .put("album_artist", albumArtist)
            .put("track_id", trackId)
            .put("duration_ms", durationMs)
            .put("position_ms", positionMs)
            .put("rate", rate.toDouble())
            .put("can_play", caps.canPlay)
            .put("can_pause", caps.canPause)
            .put("can_next", caps.canNext)
            .put("can_previous", caps.canPrevious)
            .put("can_seek", caps.canSeek)
            .put("seeked", seeked)

        val epoch = connectionEpoch.get()
        val sessionId = tracked.id
        artWorker.execute {
            if (epoch != connectionEpoch.get()) return@execute
            val (pngBytes, artHash, artUrl) = resolveArt(app, bitmap, artUri)
            if (epoch != connectionEpoch.get()) return@execute
            val artKey = artHash.ifEmpty { artUrl }
            val previousKey = sentArtKeys[sessionId]
            if (forceArt || artKey != previousKey) {
                sentArtKeys[sessionId] = artKey
                payload
                    .put("art_changed", true)
                    .put("art_hash", artHash)
                    .put("art_url", artUrl)
                DesktopBridge.send(payload, pngBytes)
            } else {
                payload
                    .put("art_changed", false)
                    .put("art_hash", artHash)
                    .put("art_url", "")
                DesktopBridge.send(payload, ByteArray(0))
            }
        }
    }

    fun command(message: JSONObject) {
        val id = message.optString("id")
        val tracked = sessions.values.firstOrNull { it.id == id } ?: return
        val controls = tracked.controller.transportControls
        when (message.optString("command")) {
            "play" -> controls.play()
            "pause" -> controls.pause()
            "play_pause" -> {
                if (isAndroidStatePlaying(tracked.controller.playbackState?.state ?: AndroidMediaState.STATE_NONE)) {
                    controls.pause()
                } else {
                    controls.play()
                }
            }
            "stop" -> controls.stop()
            "next" -> controls.skipToNext()
            "previous" -> controls.skipToPrevious()
            "seek" -> controls.seekTo(message.optLong("position_ms", 0L).coerceAtLeast(0L))
            "seek_by" -> {
                val state = tracked.controller.playbackState
                val metadata = tracked.controller.metadata
                val durationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION)
                    ?.takeIf { it > 0L } ?: 0L
                val isPlaying = state != null && isAndroidStatePlaying(state.state)
                val currentMs = extrapolatePositionMs(
                    rawPositionMs = state?.position ?: -1L,
                    lastUpdateElapsedMs = state?.lastPositionUpdateTime ?: 0L,
                    nowElapsedMs = SystemClock.elapsedRealtime(),
                    rate = state?.playbackSpeed ?: 1f,
                    isPlaying = isPlaying,
                    durationMs = durationMs,
                )
                val targetMs = (currentMs + message.optLong("offset_ms", 0L)).coerceAtLeast(0L)
                controls.seekTo(if (durationMs > 0L) targetMs.coerceAtMost(durationMs) else targetMs)
            }
        }
    }

    private data class ResolvedArt(
        val pngBytes: ByteArray,
        val artHash: String,
        val artUrl: String,
    )

    private fun resolveArt(context: Context, bitmap: Bitmap?, artUri: String): ResolvedArt {
        if (bitmap != null && !bitmap.isRecycled) {
            val png = encodeBitmapPng(bitmap)
            if (png.isNotEmpty()) {
                return ResolvedArt(png, sha256Hex16(png), "")
            }
        }
        if (artUri.startsWith("content://") || artUri.startsWith("android.resource://")) {
            val png = decodeUriPng(context, artUri)
            if (png.isNotEmpty()) {
                return ResolvedArt(png, sha256Hex16(png), "")
            }
        }
        if (artUri.startsWith("https://") || artUri.startsWith("http://")) {
            return ResolvedArt(ByteArray(0), "", artUri)
        }
        return ResolvedArt(ByteArray(0), "", "")
    }

    private fun encodeBitmapPng(source: Bitmap): ByteArray {
        return runCatching {
            val width = source.width
            val height = source.height
            if (width <= 0 || height <= 0) return@runCatching ByteArray(0)
            val maxSide = maxOf(width, height)
            val scaled = if (maxSide > ART_MAX_PIXELS) {
                val scale = ART_MAX_PIXELS.toFloat() / maxSide.toFloat()
                val targetW = (width * scale).toInt().coerceAtLeast(1)
                val targetH = (height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(source, targetW, targetH, true)
            } else {
                source
            }
            val output = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.PNG, 100, output)
            if (scaled !== source) scaled.recycle()
            output.toByteArray()
        }.getOrDefault(ByteArray(0))
    }

    private fun decodeUriPng(context: Context, uriString: String): ByteArray {
        return runCatching {
            val uri = Uri.parse(uriString)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching ByteArray(0)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= ART_MAX_PIXELS) {
                sample *= 2
            }
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, options)
            } ?: return@runCatching ByteArray(0)
            val png = encodeBitmapPng(decoded)
            decoded.recycle()
            png
        }.getOrDefault(ByteArray(0))
    }

    private fun resolveAppLabel(context: Context, packageName: String): String {
        return runCatching {
            val pm = context.packageManager
            val info = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(info).toString().ifBlank { packageName }
        }.getOrDefault(packageName)
    }

    private fun firstNonEmpty(first: String?, second: String?, third: String? = null): String =
        when {
            !first.isNullOrBlank() -> first
            !second.isNullOrBlank() -> second
            !third.isNullOrBlank() -> third
            else -> ""
        }

    private fun sha256Hex16(text: String): String = sha256Hex16(text.toByteArray(Charsets.UTF_8))

    private fun sha256Hex16(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val hex = CharArray(16)
        val digits = "0123456789abcdef"
        for (i in 0 until 8) {
            val b = digest[i].toInt() and 0xff
            hex[i * 2] = digits[b ushr 4]
            hex[i * 2 + 1] = digits[b and 0x0f]
        }
        return String(hex)
    }
}
