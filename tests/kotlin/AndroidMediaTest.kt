package app.polarbear

fun main() {
    // Status mapping and flicker preservation across transient buffering states.
    check(mprisPlaybackStatus(AndroidMediaState.STATE_PLAYING, "Stopped") == "Playing")
    check(mprisPlaybackStatus(AndroidMediaState.STATE_FAST_FORWARDING, "Paused") == "Playing")
    check(mprisPlaybackStatus(AndroidMediaState.STATE_REWINDING, "Stopped") == "Playing")
    check(mprisPlaybackStatus(AndroidMediaState.STATE_PAUSED, "Playing") == "Paused")
    check(mprisPlaybackStatus(AndroidMediaState.STATE_BUFFERING, "Playing") == "Playing")
    check(mprisPlaybackStatus(AndroidMediaState.STATE_CONNECTING, "Playing") == "Playing")
    check(mprisPlaybackStatus(AndroidMediaState.STATE_SKIPPING_TO_NEXT, "Playing") == "Playing")
    check(mprisPlaybackStatus(AndroidMediaState.STATE_SKIPPING_TO_PREVIOUS, "Paused") == "Paused")
    check(mprisPlaybackStatus(AndroidMediaState.STATE_SKIPPING_TO_QUEUE_ITEM, "Stopped") == "Paused")
    check(mprisPlaybackStatus(AndroidMediaState.STATE_STOPPED, "Playing") == "Stopped")
    check(mprisPlaybackStatus(AndroidMediaState.STATE_NONE, "Playing") == "Stopped")
    check(mprisPlaybackStatus(AndroidMediaState.STATE_ERROR, "Playing") == "Stopped")
    check(isAndroidStatePlaying(AndroidMediaState.STATE_PLAYING))
    check(!isAndroidStatePlaying(AndroidMediaState.STATE_PAUSED))

    // Position extrapolation and clamping.
    check(extrapolatePositionMs(-100L, 1000L, 3000L, 1f, true, 60_000L) == 0L)
    check(extrapolatePositionMs(10_000L, 1000L, 3500L, 1f, true, 60_000L) == 12_500L)
    check(extrapolatePositionMs(10_000L, 1000L, 3000L, 1.5f, true, 60_000L) == 13_000L)
    check(extrapolatePositionMs(58_000L, 1000L, 10_000L, 1f, true, 60_000L) == 60_000L)
    check(extrapolatePositionMs(10_000L, 1000L, 5000L, 1f, false, 60_000L) == 10_000L)
    check(extrapolatePositionMs(10_000L, 0L, 5000L, 1f, true, 60_000L) == 10_000L)
    check(extrapolatePositionMs(10_000L, 1000L, 2000L, 0f, true, 0L) == 11_000L)

    // Seek-jump detection.
    check(!isSeekJump(false, true, 10_000L, 1000L, 1f, true, 30_000L, 2000L))
    check(!isSeekJump(true, false, 10_000L, 1000L, 1f, true, 30_000L, 2000L))
    check(!isSeekJump(true, true, 10_000L, 1000L, 1f, true, 12_500L, 2000L))
    check(isSeekJump(true, true, 10_000L, 1000L, 1f, true, 14_000L, 2000L))
    check(isSeekJump(true, true, 20_000L, 1000L, 1f, false, 10_000L, 2000L))

    // Capabilities bitmasks.
    val empty = decodeMediaCapabilities(0L)
    check(empty == MediaCapabilities(canPlay = true, canPause = true, canNext = false, canPrevious = false, canSeek = false))

    val toggleOnly = decodeMediaCapabilities(AndroidMediaState.ACTION_PLAY_PAUSE)
    check(toggleOnly == MediaCapabilities(canPlay = true, canPause = true, canNext = false, canPrevious = false, canSeek = false))

    val full = decodeMediaCapabilities(
        AndroidMediaState.ACTION_PLAY or
            AndroidMediaState.ACTION_PAUSE or
            AndroidMediaState.ACTION_SKIP_TO_NEXT or
            AndroidMediaState.ACTION_SKIP_TO_PREVIOUS or
            AndroidMediaState.ACTION_SEEK_TO,
    )
    check(full == MediaCapabilities(canPlay = true, canPause = true, canNext = true, canPrevious = true, canSeek = true))

    val nextOnly = decodeMediaCapabilities(AndroidMediaState.ACTION_SKIP_TO_NEXT)
    check(nextOnly == MediaCapabilities(canPlay = false, canPause = false, canNext = true, canPrevious = false, canSeek = false))

    // Dormant session filtering.
    check(isDormantSession(null, "", "", ""))
    check(isDormantSession(AndroidMediaState.STATE_NONE, "", "", ""))
    check(!isDormantSession(AndroidMediaState.STATE_PAUSED, "", "", ""))
    check(!isDormantSession(AndroidMediaState.STATE_NONE, "Track", "", ""))

    // Unique session ID allocation.
    var suffix = 2
    val active = mutableSetOf<String>()
    val first = allocateSessionId("com.spotify.music", active) { suffix++ }
    active.add(first)
    val second = allocateSessionId("com.spotify.music", active) { suffix++ }
    active.add(second)
    val third = allocateSessionId("com.spotify.music", active) { suffix++ }
    check(first == "com.spotify.music")
    check(second == "com.spotify.music_2")
    check(third == "com.spotify.music_3")

    println("AndroidMediaTest passed")
}
