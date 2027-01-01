package app.polarbear

import kotlin.math.abs

/**
 * Pure state/math helpers for mirroring Android MediaSessions to Linux MPRIS2.
 * Kept free of android.* imports so it runs under host-side kotlinc tests.
 */
internal object AndroidMediaState {
    // Matches android.media.session.PlaybackState constants.
    const val STATE_NONE = 0
    const val STATE_STOPPED = 1
    const val STATE_PAUSED = 2
    const val STATE_PLAYING = 3
    const val STATE_FAST_FORWARDING = 4
    const val STATE_REWINDING = 5
    const val STATE_BUFFERING = 6
    const val STATE_ERROR = 7
    const val STATE_CONNECTING = 8
    const val STATE_SKIPPING_TO_PREVIOUS = 9
    const val STATE_SKIPPING_TO_NEXT = 10
    const val STATE_SKIPPING_TO_QUEUE_ITEM = 11

    // Matches android.media.session.PlaybackState.ACTION_* constants.
    const val ACTION_STOP = 1L
    const val ACTION_PAUSE = 2L
    const val ACTION_PLAY = 4L
    const val ACTION_SKIP_TO_PREVIOUS = 16L
    const val ACTION_SKIP_TO_NEXT = 32L
    const val ACTION_SEEK_TO = 256L
    const val ACTION_PLAY_PAUSE = 512L
}

internal data class MediaCapabilities(
    val canPlay: Boolean,
    val canPause: Boolean,
    val canNext: Boolean,
    val canPrevious: Boolean,
    val canSeek: Boolean,
)

internal fun isAndroidStatePlaying(androidState: Int): Boolean =
    androidState == AndroidMediaState.STATE_PLAYING ||
        androidState == AndroidMediaState.STATE_FAST_FORWARDING ||
        androidState == AndroidMediaState.STATE_REWINDING

internal fun mprisPlaybackStatus(androidState: Int, previousStatus: String): String =
    when (androidState) {
        AndroidMediaState.STATE_PLAYING,
        AndroidMediaState.STATE_FAST_FORWARDING,
        AndroidMediaState.STATE_REWINDING,
        -> "Playing"
        AndroidMediaState.STATE_PAUSED -> "Paused"
        AndroidMediaState.STATE_BUFFERING,
        AndroidMediaState.STATE_CONNECTING,
        AndroidMediaState.STATE_SKIPPING_TO_PREVIOUS,
        AndroidMediaState.STATE_SKIPPING_TO_NEXT,
        AndroidMediaState.STATE_SKIPPING_TO_QUEUE_ITEM,
        -> if (previousStatus == "Playing") "Playing" else "Paused"
        AndroidMediaState.STATE_STOPPED,
        AndroidMediaState.STATE_NONE,
        AndroidMediaState.STATE_ERROR,
        -> "Stopped"
        else -> "Stopped"
    }

internal fun extrapolatePositionMs(
    rawPositionMs: Long,
    lastUpdateElapsedMs: Long,
    nowElapsedMs: Long,
    rate: Float,
    isPlaying: Boolean,
    durationMs: Long,
): Long {
    if (rawPositionMs < 0L) return 0L
    val effectiveRate = if (rate > 0f) rate else 1f
    val pos = if (isPlaying && lastUpdateElapsedMs > 0L) {
        val elapsed = (nowElapsedMs - lastUpdateElapsedMs).coerceAtLeast(0L)
        (rawPositionMs + (elapsed * effectiveRate).toLong()).coerceAtLeast(0L)
    } else {
        rawPositionMs
    }
    return if (durationMs > 0L) pos.coerceAtMost(durationMs) else pos
}

internal fun isSeekJump(
    sameTrack: Boolean,
    statusUnchanged: Boolean,
    prevPosMs: Long,
    prevAtElapsedMs: Long,
    prevRate: Float,
    wasPlaying: Boolean,
    currentPosMs: Long,
    nowElapsedMs: Long,
    thresholdMs: Long = 2000L,
): Boolean {
    if (!sameTrack || !statusUnchanged || prevAtElapsedMs <= 0L) return false
    val expectedPosMs = extrapolatePositionMs(
        rawPositionMs = prevPosMs,
        lastUpdateElapsedMs = prevAtElapsedMs,
        nowElapsedMs = nowElapsedMs,
        rate = prevRate,
        isPlaying = wasPlaying,
        durationMs = 0L,
    )
    return abs(currentPosMs - expectedPosMs) > thresholdMs
}

internal fun decodeMediaCapabilities(actions: Long): MediaCapabilities {
    if (actions == 0L) {
        return MediaCapabilities(
            canPlay = true,
            canPause = true,
            canNext = false,
            canPrevious = false,
            canSeek = false,
        )
    }
    return MediaCapabilities(
        canPlay = (actions and (AndroidMediaState.ACTION_PLAY or AndroidMediaState.ACTION_PLAY_PAUSE)) != 0L,
        canPause = (actions and (AndroidMediaState.ACTION_PAUSE or AndroidMediaState.ACTION_PLAY_PAUSE)) != 0L,
        canNext = (actions and AndroidMediaState.ACTION_SKIP_TO_NEXT) != 0L,
        canPrevious = (actions and AndroidMediaState.ACTION_SKIP_TO_PREVIOUS) != 0L,
        canSeek = (actions and AndroidMediaState.ACTION_SEEK_TO) != 0L,
    )
}

internal fun isDormantSession(
    androidState: Int?,
    title: String,
    artist: String,
    album: String,
): Boolean =
    (androidState == null || androidState == AndroidMediaState.STATE_NONE) &&
        title.isEmpty() &&
        artist.isEmpty() &&
        album.isEmpty()

internal fun allocateSessionId(
    packageName: String,
    activeIds: Set<String>,
    nextSuffix: () -> Int,
): String = if (packageName !in activeIds) packageName else "${packageName}_${nextSuffix()}"
