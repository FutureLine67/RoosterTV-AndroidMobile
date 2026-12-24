package com.nuvio.app.features.player

import com.nuvio.app.connect.ConnectContent
import com.nuvio.app.connect.ConnectIds
import com.nuvio.app.connect.ConnectLocalPlayback
import com.nuvio.app.connect.ConnectMediaSource
import com.nuvio.app.connect.ConnectPlaybackBridge
import com.nuvio.app.connect.ConnectPreview
import com.nuvio.app.connect.ConnectTrack
import com.nuvio.app.connect.ConnectTracks
import com.nuvio.app.connect.ConnectTransferIntent
import com.nuvio.app.connect.sanitized
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Adapter between the local player and the Rooster TV Connect controller. The local player is
 * the single source of truth for content identity, position, track selection and the moment a
 * transfer starts. Only safe metadata crosses into [ConnectPlaybackBridge]; URLs, headers and
 * provider credentials never do.
 */
internal data class ConnectPublishSignal(
    val isPlaying: Boolean,
    val isLoading: Boolean,
    val isEnded: Boolean,
    val positionSeconds: Long,
    val durationMs: Long,
    val shouldPlay: Boolean,
    val audioTracks: List<AudioTrack>,
    val subtitleTracks: List<SubtitleTrack>,
    val selectedAudioIndex: Int,
    val selectedSubtitleIndex: Int,
    val sourceUrl: String,
    val videoId: String?,
    val season: Int?,
    val episode: Int?,
)

internal fun PlayerScreenRuntime.connectPublishSignal(): ConnectPublishSignal = ConnectPublishSignal(
    isPlaying = playbackSnapshot.isPlaying,
    isLoading = playbackSnapshot.isLoading,
    isEnded = playbackSnapshot.isEnded,
    positionSeconds = playbackSnapshot.positionMs / 1_000L,
    durationMs = playbackSnapshot.durationMs,
    shouldPlay = shouldPlay,
    audioTracks = audioTracks,
    subtitleTracks = subtitleTracks,
    selectedAudioIndex = selectedAudioIndex,
    selectedSubtitleIndex = selectedSubtitleIndex,
    sourceUrl = activeSourceUrl,
    videoId = activeVideoId,
    season = activeSeasonNumber,
    episode = activeEpisodeNumber,
)

internal fun PlayerScreenRuntime.connectContent(): ConnectContent {
    val kind = when {
        isLiveTv || contentType == "live" || contentType == "livetv" -> "live"
        activeSeasonNumber != null && activeEpisodeNumber != null -> "episode"
        parentMetaType == "series" -> "episode"
        else -> "movie"
    }
    return when (kind) {
        "live" -> ConnectContent(
            kind = "live",
            stationId = activeVideoId?.takeIf { it.isNotBlank() } ?: parentMetaId,
            feed = "main",
        ).sanitized()
        "episode" -> ConnectContent(
            kind = "episode",
            catalogId = parentMetaId,
            videoId = activeVideoId ?: "$parentMetaId:${activeSeasonNumber}:${activeEpisodeNumber}",
            season = activeSeasonNumber,
            episode = activeEpisodeNumber,
        ).sanitized()
        else -> ConnectContent(
            kind = "movie",
            catalogId = parentMetaId,
            videoId = activeVideoId?.takeIf { it.isNotBlank() } ?: parentMetaId,
        ).sanitized()
    }
}

/**
 * Turns a freshly selected phone launch into the handoff request used by full handoff mode.
 * The stream address and headers stay in memory and go only to the TV media reference call.
 */
internal fun PlayerLaunch.toConnectTransferIntent(): ConnectTransferIntent {
    val isLive = contentType.orEmpty() in setOf("live", "livetv")
    val isEpisode = seasonNumber != null && episodeNumber != null
    val content = when {
        isLive -> ConnectContent(
            kind = "live",
            stationId = videoId?.takeIf { it.isNotBlank() } ?: parentMetaId,
            feed = "main",
        ).sanitized()
        isEpisode -> ConnectContent(
            kind = "episode",
            catalogId = parentMetaId,
            videoId = videoId?.takeIf { it.isNotBlank() } ?: "$parentMetaId:$seasonNumber:$episodeNumber",
            season = seasonNumber,
            episode = episodeNumber,
        ).sanitized()
        else -> ConnectContent(
            kind = "movie",
            catalogId = parentMetaId,
            videoId = videoId?.takeIf { it.isNotBlank() } ?: parentMetaId,
        ).sanitized()
    }
    return ConnectTransferIntent(
        mode = "handoff",
        content = content,
        positionMs = if (isLive) 0L else initialPositionMs.coerceAtLeast(0L),
        // The item has not started on the phone; the TV starts it.
        playing = false,
        preview = ConnectIds.text(title, 120)?.let { ConnectPreview(title = it) },
        mediaRef = null,
        next = null,
        audioLanguage = null,
    )
}

/** Opaque local media handle kept for safe UI metadata. Handoff registers the real source. */
internal fun PlayerScreenRuntime.connectMediaRef(): String? =
    activeVideoId?.takeIf { it.isNotBlank() } ?: parentMetaId.takeIf { it.isNotBlank() }

/** Transient source for the handoff registration call only; never stored in UI state. */
internal fun PlayerScreenRuntime.connectMediaSource(): ConnectMediaSource? {
    val url = activeSourceUrl.trim()
    if (url.isBlank()) return null
    return ConnectMediaSource(url = url, headers = activeSourceHeaders.toMap())
}

internal fun PlayerScreenRuntime.connectTracksSnapshot(): ConnectTracks {
    val audio = audioTracks.map { track ->
        ConnectTrack(
            id = track.id.takeIf { it.isNotBlank() } ?: "a-${track.index}",
            label = track.label.take(64).takeIf { it.isNotBlank() },
            language = track.language?.take(64)?.takeIf { it.isNotBlank() },
            selected = track.isSelected || track.index == selectedAudioIndex,
        )
    }
    val subtitles = subtitleTracks.map { track ->
        ConnectTrack(
            id = track.id.takeIf { it.isNotBlank() } ?: "s-${track.index}",
            label = track.label.take(64).takeIf { it.isNotBlank() },
            language = track.language?.take(64)?.takeIf { it.isNotBlank() },
            selected = track.isSelected || track.index == selectedSubtitleIndex,
        )
    }
    return ConnectTracks(audio = audio.take(32), subtitles = subtitles.take(32))
}

internal fun PlayerScreenRuntime.publishConnectPlayback() {
    val content = connectContent()
    // The service accepts only BCP-47-like language tags; raw track values such as a language
    // name or "en_US" would reject the whole prepare request.
    val selectedAudioLanguage = ConnectIds.language(
        audioTracks.firstOrNull { it.isSelected || it.index == selectedAudioIndex }?.language,
    )
    ConnectPlaybackBridge.updateMediaSource(connectMediaSource())
    ConnectPlaybackBridge.update(
        ConnectLocalPlayback(
            content = content,
            title = liveTitleOr(title),
            positionMs = playbackSnapshot.positionMs.coerceAtLeast(0L),
            playing = shouldPlay || (playbackSnapshot.isPlaying && !playbackSnapshot.isLoading && !playbackSnapshot.isEnded),
            mediaRef = connectMediaRef(),
            durationMs = playbackSnapshot.durationMs.takeIf { it > 0L },
            tracks = connectTracksSnapshot(),
            audioLanguage = selectedAudioLanguage,
            staged = false,
        ),
    )
}

/**
 * Called at the cutover boundary only: after the TV has approved and prepared the request, and
 * immediately before the phone asks the TV to commit. Fully stops local playback by taking the
 * player surface out of composition, which releases the engine and closes its stream
 * connection. Many IPTV providers allow one connection per line, so a paused phone player that
 * still holds the stream would make the TV go black after it starts. A failed commit reopens
 * the stream at the saved position.
 */
internal suspend fun PlayerScreenRuntime.releaseForConnectCutover() = withContext(Dispatchers.Main.immediate) {
    connectResumeAfterCutover = shouldPlay || playbackSnapshot.isPlaying
    connectResumePositionMs = playbackSnapshot.positionMs.coerceAtLeast(0L)
    connectCutoverReleased = true
    cancelNextEpisodeAutoPlay()
    cancelLiveEndReconnect(resetAttempts = true)
    flushWatchProgress()
    shouldPlay = false
    playerController?.pause()
    playerController = null
    playerControllerSourceUrl = null
    connectLocalDetached = true
    initialLoadCompleted = true
    playbackSnapshot = playbackSnapshot.copy(isPlaying = false, isLoading = false, isEnded = false)
    publishConnectPlayback()
}

internal suspend fun PlayerScreenRuntime.restoreAfterFailedConnectCutover() = withContext(Dispatchers.Main.immediate) {
    if (!connectCutoverReleased) return@withContext
    connectCutoverReleased = false
    val resumePositionMs = connectResumePositionMs
    connectResumePositionMs = 0L
    // Live TV has no position to keep; VOD reopens where it stopped.
    if (resumePositionMs > 0L && !isLiveTv && !isContinuousLivePlayback) {
        activeInitialPositionMs = resumePositionMs
        activeInitialProgressFraction = null
        initialSeekApplied = false
    }
    connectLocalDetached = false
    if (connectResumeAfterCutover) {
        shouldPlay = true
    }
    connectResumeAfterCutover = false
    publishConnectPlayback()
}
