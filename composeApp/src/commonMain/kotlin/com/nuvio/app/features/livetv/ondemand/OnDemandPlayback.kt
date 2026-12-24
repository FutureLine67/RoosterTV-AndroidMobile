package com.nuvio.app.features.livetv.ondemand

import com.nuvio.app.features.player.PlayerLaunch
import com.nuvio.app.features.tmdb.TmdbService
import kotlinx.coroutines.withTimeoutOrNull
import com.nuvio.app.features.livetv.stalker.StalkerGateway
import com.nuvio.app.features.livetv.player.LivePlayRequest
import com.nuvio.stalker.StalkerStreamRef
import com.nuvio.stalker.StalkerException
import com.nuvio.stalker.StalkerError
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamProxyHeaders
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import com.nuvio.app.features.watched.WatchedItem
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.streams.StreamLaunch
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.livetv.data.LiveTvPreferences
import com.nuvio.app.features.livetv.parental.ParentalControls

/** Builds what the app's player (and the watched list) needs for an On Demand title. */
internal object OnDemandPlayback {
    const val PROVIDER_ID = "livetv-ondemand"

    private data class PortalPlayback(val sourceId: String, val ref: StalkerStreamRef, val videoId: String)
    private val portalLock = SynchronizedObject()
    private val portalPlaying = mutableMapOf<String, PortalPlayback>()
    private val portalRetried = mutableSetOf<String>()

    /** Shared by details, Continue watching, automatic next episode and the in-player picker. */
    suspend fun resolveStreamForPlayback(stream: StreamItem, videoId: String?): StreamItem {
        val ref = stream.stalkerStream ?: run {
            if (stream.url?.let(StalkerGateway::isLocator) == true) throw StalkerException(StalkerError.LINK_UNAVAILABLE)
            return stream
        }
        val sourceId = stream.stalkerSourceId?.takeIf { it.isNotBlank() } ?: throw StalkerException(StalkerError.STALE_SESSION)
        val resolved = StalkerGateway.resolve(sourceId, ref)
        synchronized(portalLock) {
            portalPlaying.clear(); portalRetried.clear()
            portalPlaying[resolved.url] = PortalPlayback(sourceId, ref, videoId ?: "$sourceId:${ref.providerId}:${ref.seriesSelector.orEmpty()}")
        }
        return stream.copy(url = resolved.url, streamType = resolved.streamType ?: streamType(resolved.url), stalkerMediaPolicy = resolved.mediaPolicy,
            behaviorHints = stream.behaviorHints.copy(proxyHeaders = StreamProxyHeaders(request = resolved.headers)))
    }

    fun resolutionError(failure: Throwable): String = if (com.nuvio.app.features.livetv.stalker.StalkerPlaybackSupport.isRestriction(failure.message))
        failure.message.orEmpty() else "The provider could not open this title. Check the source and ${if (com.nuvio.app.features.livetv.data.supportsVpnProfiles) "VPN" else "network"} settings."

    /** A create_link result can expire; renew once before showing the normal player error. */
    suspend fun fallbackFor(url: String): LivePlayRequest? {
        val context = synchronized(portalLock) {
            val current = portalPlaying[url] ?: return@synchronized null
            current.takeIf { portalRetried.add(it.videoId) }
        } ?: return null
        val stream = StalkerGateway.resolve(context.sourceId, context.ref)
        synchronized(portalLock) { portalPlaying[stream.url] = context }
        return LivePlayRequest(stream.url, stream.headers, stream.streamType ?: streamType(stream.url), stream.mediaPolicy)
    }

    private fun streamType(url: String): String? = when {
        url.substringBefore('?').endsWith(".m3u8", true) -> "hls"
        url.substringBefore('?').endsWith(".mpd", true) -> "dash"
        else -> null
    }

    private fun baseId(item: VodItem) = "$PROVIDER_ID:${item.uid}"

    /** Private or unmatched provider titles have no catalog progress identity. */
    fun neverSaves(videoId: String?): Boolean = videoId?.startsWith("$PROVIDER_ID:") == true

    /** The id a title is known by in the watched list: its TMDB match, else the provider's uid. */
    fun metaId(item: VodItem, match: VodMatch?): String =
        match?.tmdbId?.takeIf { it.isNotBlank() }?.let { "tmdb:$it" } ?: "$PROVIDER_ID:${item.uid}"

    fun isWatched(item: VodItem, match: VodMatch?, episode: VodEpisode? = null): Boolean =
        WatchedRepository.isWatched(id = metaId(item, match), type = item.kind.key, season = episode?.season, episode = episode?.episode)

    fun toggleWatched(item: VodItem, match: VodMatch?, episode: VodEpisode? = null, now: Long) {
        WatchedRepository.toggleWatched(
            WatchedItem(
                id = metaId(item, match),
                type = item.kind.key,
                name = match?.title ?: item.displayTitle,
                poster = match?.poster?.takeIf { it.isNotBlank() } ?: item.icon,
                releaseInfo = item.year?.toString(),
                season = episode?.season,
                episode = episode?.episode,
                videoId = videoId(item, episode),
                markedAtEpochMs = now,
            )
        )
    }

    fun videoId(item: VodItem, episode: VodEpisode?): String =
        if (episode == null) "$PROVIDER_ID:${item.uid}" else "$PROVIDER_ID:${item.uid}:${episode.season}:${episode.episode}"

    internal data class CatalogPlayback(val metaId: String, val videoId: String)

    internal suspend fun catalogPlayback(item: VodItem, episode: VodEpisode?, match: VodMatch?): CatalogPlayback? {
        val tmdb = (match?.tmdbId ?: item.tmdbId ?: withTimeoutOrNull(1500) {
            OnDemandRepository.match(item)?.tmdbId
        })?.toIntOrNull()?.takeIf { it > 0 } ?: return null
        val tmdbId = "tmdb:$tmdb"
        val mediaType = if (item.kind == VodKind.SERIES) "tv" else "movie"
        val imdb = withTimeoutOrNull(2000) { TmdbService.tmdbToImdb(tmdb, mediaType) }
        val canonical = imdb?.takeIf { it.matches(Regex("tt[0-9]+")) } ?: tmdbId
        val video = if (episode == null) canonical else "$canonical:${episode.season}:${episode.episode}"
        return CatalogPlayback(canonical, video)
    }

    /** Source selection uses catalog identity only; it never opens the provider stream first. */
    suspend fun streamSelection(item: VodItem, episode: VodEpisode?, match: VodMatch?, profileId: Int): StreamLaunch? {
        if (profileId != ProfileRepository.activeProfileId || profileId != LiveTvPreferences.activeProfile.value) return null
        if (OnDemandRepository.playlist(item.playlistId)?.let { it.enabled && it.importVod } != true) return null
        val category = "${item.kind.key}:${item.playlistId}:${item.categoryId}"
        val user = LiveTvPreferences.currentUserState()
        if (user.hidesVodCategory(category)) return null
        if (ParentalControls.isLocked("vod:$category", item.genre.orEmpty(), LiveTvPreferences.currentSettings(), user.lockedGroups)) return null
        val catalog = catalogPlayback(item, episode, match)
        if (profileId != ProfileRepository.activeProfileId || profileId != LiveTvPreferences.activeProfile.value) return null
        val parentId = catalog?.metaId ?: baseId(item)
        val selectedVideoId = catalog?.videoId ?: videoId(item, episode)
        val title = match?.title ?: item.displayTitle
        OnDemandStreams.rememberTitle(parentId, selectedVideoId, title)
        val resume = (WatchProgressRepository.progressForVideo(selectedVideoId)
            ?: WatchProgressRepository.progressForVideo(videoId(item, episode)))?.takeIf { it.isResumable }
        val poster = match?.poster?.takeIf { it.isNotBlank() } ?: item.icon
        return StreamLaunch(
            profileId = profileId, type = item.kind.key, videoId = selectedVideoId,
            parentMetaId = parentId, parentMetaType = item.kind.key, title = title, poster = poster, background = poster,
            seasonNumber = episode?.season, episodeNumber = episode?.episode, episodeTitle = episode?.title,
            episodeThumbnail = episode?.image, pauseDescription = item.plot,
            resumePositionMs = resume?.lastPositionMs, resumeProgressFraction = resume?.progressFraction,
            manualSelection = true,
        )
    }

    /**
     * The player launch for a movie, or for one [episode] of a series. Null when the title has no link.
     * An [adult] title plays under its provider id only (not its TMDB match) and is never saved.
     */
    suspend fun launch(item: VodItem, episode: VodEpisode?, match: VodMatch?, profileId: Int, adult: Boolean = false): PlayerLaunch? {
        val identity = if (adult) null else catalogPlayback(item, episode, match)
        if (profileId != ProfileRepository.activeProfileId) return null
        val ref = episode?.stalker ?: if (episode == null) item.stalker else null
        val portalStream = ref?.let { StalkerGateway.resolve(item.playlistId, it) }
        val url = portalStream?.url ?: (if (episode != null) episode.url else OnDemandRepository.movieUrl(item)) ?: return null
        if (StalkerGateway.isLocator(url)) return null
        if (profileId != ProfileRepository.activeProfileId) return null
        val title = match?.title ?: item.displayTitle
        val providerVideoId = videoId(item, episode)
        val videoId = identity?.videoId ?: providerVideoId
        if (ref != null) synchronized(portalLock) {
            portalPlaying.clear(); portalRetried.clear()
            portalPlaying[url] = PortalPlayback(item.playlistId, ref, videoId)
        }
        val resume = if (adult) null else
            (WatchProgressRepository.progressForVideo(videoId)
                ?: WatchProgressRepository.progressForVideo(providerVideoId))?.takeIf { it.isResumable }
        val poster = match?.poster?.takeIf { it.isNotBlank() } ?: item.icon
        return PlayerLaunch(
            profileId = profileId,
            title = title,
            sourceUrl = url,
            sourceHeaders = portalStream?.headers ?: OnDemandRepository.headersFor(item),
            stalkerMediaPolicy = portalStream?.mediaPolicy,
            streamType = portalStream?.streamType ?: streamType(url),
            poster = poster,
            background = poster,
            seasonNumber = episode?.season,
            episodeNumber = episode?.episode,
            episodeTitle = episode?.title,
            episodeThumbnail = episode?.image,
            streamTitle = if (episode != null) "S${episode.season} E${episode.episode} · ${episode.title}" else title,
            streamSubtitle = OnDemandRepository.playlist(item.playlistId)?.name,
            providerName = OnDemandRepository.playlist(item.playlistId)?.name ?: "On Demand",
            providerAddonId = PROVIDER_ID,
            contentType = item.kind.key,
            videoId = videoId,
            parentMetaId = identity?.metaId ?: baseId(item),
            parentMetaType = item.kind.key,
            initialPositionMs = resume?.lastPositionMs?.takeIf { it > 0L } ?: 0L,
            initialProgressFraction = resume?.progressFraction?.takeIf { it > 0f },
            stream = StreamItem(
                url = url, name = title, addonId = PROVIDER_ID,
                addonName = OnDemandRepository.playlist(item.playlistId)?.name ?: "On Demand",
                playlistDownloadUid = item.uid, playlistDownloadEpisodeId = episode?.id,
            ),
            sourceFilename = if (portalStream != null) null else url.substringBefore('?').substringAfterLast('/'),
        )
    }
}
