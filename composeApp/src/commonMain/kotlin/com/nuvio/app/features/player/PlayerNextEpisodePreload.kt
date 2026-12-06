package com.nuvio.app.features.player

import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.downloads.DownloadItem
import com.nuvio.app.features.downloads.DownloadsRepository
import com.nuvio.app.features.downloads.DownloadsSettingsRepository
import com.nuvio.app.features.player.skip.PlayerNextEpisodeRules
import com.nuvio.app.features.player.skip.SkipIntroRepository
import com.nuvio.app.features.streams.CachedStreamLink
import com.nuvio.app.features.streams.SmartMobileData
import com.nuvio.app.features.streams.SmartStreamSettingsRepository
import com.nuvio.app.features.streams.StreamAutoPlayMode
import com.nuvio.app.features.streams.StreamBehaviorHints
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamLinkCacheRepository
import com.nuvio.app.features.streams.StreamProxyHeaders
import com.nuvio.app.features.streams.YouTubeStreamResolver
import com.nuvio.app.features.streams.currentSmartDeviceProfile
import com.nuvio.app.features.streams.epochMs
import com.nuvio.app.features.usenet.UsenetPlayback
import com.nuvio.app.isIos
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val PHASE_A_MIN_LEAD_MS = 45_000L
private const val PHASE_A_MAX_LEAD_MS = 90_000L
private const val PHASE_B_LEAD_MS = 20_000L
private const val PHASE_B_HYSTERESIS_MS = 15_000L
private const val PRELOAD_SKIP_INTRO_TIMEOUT_MS = 4_000L
private const val PRELOAD_SUBTITLE_TIMEOUT_MS = 6_000L
private const val MIN_MEDIA_PRELOAD_MEMORY_MB = 1536

internal enum class MediaPreloadStatus {
    Idle,
    Preloading,
    Ready,
    Failed,
}

internal data class AdoptedPreloadedAddonSubtitles(
    val sourceKey: PlaybackKey,
    val subtitles: List<AddonSubtitle>,
)

internal data class PreloadedNextEpisode(
    val episode: MetaVideo,
    val requestKey: String,
    val downloadItem: DownloadItem? = null,
    val stream: StreamItem? = null,
    val tried: PlayerSourceFallbackTried = PlayerSourceFallbackTried.None,
    val qualityState: PlayerQualitySelectionState? = null,
    val playbackUrl: String? = null,
    val targetAndroidEngine: AndroidPlaybackEngine? = null,
    val resumePositionMs: Long = 0L,
    val resumeFraction: Float? = null,
    val addonSubtitles: List<AddonSubtitle>? = null,
    val skipIntervalsReady: Boolean = false,
    val mediaPreloadStatus: MediaPreloadStatus = MediaPreloadStatus.Idle,
    val fromLinkCache: Boolean = false,
    val linkCacheKey: String? = null,
    val manualSelectionRequired: Boolean = false,
    val usenetPrefetchedUrl: String? = null,
)

internal fun nextEpisodePreloadRequestKey(
    episodeId: String,
    settings: PlayerSettingsUiState,
    currentStreamBingeGroup: String?,
    smartAutoPlay: Boolean,
): String = buildString {
    append(episodeId)
    append('|').append(if (settings.streamAutoPlayPreferBingeGroup) currentStreamBingeGroup.orEmpty() else "")
    append('|').append(smartAutoPlay)
    append('|').append(settings.streamAutoPlayMode.name)
    append('|').append(settings.streamAutoPlayNextEpisodeEnabled)
    append('|').append(settings.streamReuseLastLinkEnabled)
}

internal fun PlayerScreenRuntime.evaluateNextEpisodePreloadWindow() {
    if (!playerSettingsUiState.preloadNextEpisodeSources ||
        DownloadsSettingsRepository.smartDownloads.value.autoDownloadNext ||
        isPartyControlLocked ||
        nextEpisodeInfo == null ||
        isNetworkOffline()
    ) return

    val phaseALeadMs = maxOf(
        playerSettingsUiState.streamAutoPlayTimeoutSeconds.toLong() * 1_000L + 25_000L,
        PHASE_A_MIN_LEAD_MS,
    ).coerceAtMost(PHASE_A_MAX_LEAD_MS)

    if (!nextEpisodePreloadTriggered && isWithinPreloadLeadWindow(phaseALeadMs)) {
        preloadNextEpisodeSources()
    }

    if (isWithinPreloadLeadWindow(PHASE_B_LEAD_MS)) {
        if (!nextEpisodeMediaPreloadTriggered && preloadedNextEpisode != null) {
            maybeStartNextEpisodeMediaPreload()
        }
    } else if (nextEpisodeMediaPreloadTriggered &&
        !isWithinPreloadLeadWindow(PHASE_B_LEAD_MS + PHASE_B_HYSTERESIS_MS)
    ) {
        cancelNextEpisodeMediaPreload()
    }
}

private fun PlayerScreenRuntime.isWithinPreloadLeadWindow(leadMs: Long): Boolean {
    val positionMs = playbackSnapshot.positionMs
    val durationMs = playbackSnapshot.durationMs
    val byCard = PlayerNextEpisodeRules.shouldShowNextEpisodeCard(
        positionMs = positionMs + leadMs,
        durationMs = durationMs,
        skipIntervals = skipIntervals,
        thresholdMode = playerSettingsUiState.nextEpisodeThresholdMode,
        thresholdPercent = playerSettingsUiState.nextEpisodeThresholdPercent,
        thresholdMinutesBeforeEnd = playerSettingsUiState.nextEpisodeThresholdMinutesBeforeEnd,
    )
    val byEnd = durationMs > 0L && (durationMs - positionMs) <= leadMs
    return byCard || byEnd
}

internal fun PlayerScreenRuntime.preloadNextEpisodeSources() {
    if (nextEpisodePreloadTriggered) return
    if (!playerSettingsUiState.preloadNextEpisodeSources) return
    if (DownloadsSettingsRepository.smartDownloads.value.autoDownloadNext) return
    if (isPartyControlLocked) return
    val nextEp = nextEpisodeInfo ?: return
    if (nextEp.hasAired != true) return
    val nextVideo = playerMetaVideos.firstOrNull { it.id == nextEp.videoId } ?: return
    val type = (contentType?.takeIf { it.isNotBlank() } ?: parentMetaType).takeIf { it.isNotBlank() } ?: return
    // Offline: preloading streams is a network search; retry once connectivity returns.
    if (isNetworkOffline()) return

    val playbackKey = activePlaybackKey
    val settingsSnapshot = playerSettingsUiState
    val bingeGroupSnapshot = currentStreamBingeGroup
    val smartSettings = SmartStreamSettingsRepository.state.value
    val requestKey = nextEpisodePreloadRequestKey(
        episodeId = nextVideo.id,
        settings = settingsSnapshot,
        currentStreamBingeGroup = bingeGroupSnapshot,
        smartAutoPlay = smartSettings.autoPlay,
    )

    nextEpisodePreloadTriggered = true
    nextEpisodeMediaPreloadJob?.cancel()
    nextEpisodeMediaPreloadJob = null
    nextEpisodeMediaPreloadTriggered = false
    preloadedNextEpisode = null

    nextEpisodePreloadJob?.cancel()
    nextEpisodePreloadJob = scope.launch {
        runNextEpisodePhaseAPreload(
            playbackKey = playbackKey,
            nextVideo = nextVideo,
            type = type,
            requestKey = requestKey,
            settings = settingsSnapshot,
            bingeGroup = bingeGroupSnapshot,
        )
    }
}

private suspend fun PlayerScreenRuntime.runNextEpisodePhaseAPreload(
    playbackKey: PlaybackKey,
    nextVideo: MetaVideo,
    type: String,
    requestKey: String,
    settings: PlayerSettingsUiState,
    bingeGroup: String?,
) {
    val isStillTarget = { playbackKey == activePlaybackKey && nextEpisodeInfo?.videoId == nextVideo.id }
    val startedMs = epochMs()
    InAppLogger.info(
        "Player/Preload",
        "preload_phase_a_start videoId=${nextVideo.id} s=${nextVideo.season} e=${nextVideo.episode}",
    )

    val downloaded = DownloadsRepository.findPlayableDownload(
        parentMetaId = parentMetaId,
        seasonNumber = nextVideo.season,
        episodeNumber = nextVideo.episode,
        videoId = nextVideo.id,
    )
    if (downloaded != null) {
        preloadSkipIntervalsForEpisode(nextVideo)
        if (isStillTarget()) {
            val resume = resolveEpisodeResume(nextVideo.id, nextVideo)
            preloadedNextEpisode = PreloadedNextEpisode(
                episode = nextVideo,
                requestKey = requestKey,
                downloadItem = downloaded,
                resumePositionMs = resume.positionMs,
                resumeFraction = resume.fraction,
                skipIntervalsReady = true,
                mediaPreloadStatus = MediaPreloadStatus.Ready,
            )
        }
        return
    }

    val candidate = resolvePhaseACandidateStream(
        type = type,
        nextVideo = nextVideo,
        requestKey = requestKey,
        settings = settings,
        bingeGroup = bingeGroup,
        isStillTarget = isStillTarget,
    ) ?: return

    val playableStream = if (candidate.stream.youTubeIdToResolve != null) {
        YouTubeStreamResolver.Default.resolve(candidate.stream) ?: return
    } else {
        candidate.stream
    }
    if (!isStillTarget()) return

    val built = buildPreloadedNextEpisodeAssets(
        nextVideo = nextVideo,
        requestKey = requestKey,
        stream = playableStream,
        tried = candidate.tried,
        fromLinkCache = candidate.fromLinkCache,
        linkCacheKey = candidate.linkCacheKey,
        preResolvedQuality = candidate.preResolvedQuality,
    )
    if (!isStillTarget()) return

    preloadedNextEpisode = built
    val elapsedMs = (epochMs() - startedMs).coerceAtLeast(0L)
    InAppLogger.info(
        "Player/Preload",
        "preload_phase_a_ready videoId=${nextVideo.id} elapsedMs=$elapsedMs " +
            "hasUrl=${built.playbackUrl != null} hlsVariants=${built.qualityState?.variants?.size ?: 0} " +
            "addonSubs=${built.addonSubtitles?.size ?: -1} skipReady=${built.skipIntervalsReady}",
    )

    if (isWithinPreloadLeadWindow(PHASE_B_LEAD_MS)) {
        maybeStartNextEpisodeMediaPreload()
    }
}

private data class PhaseACandidateResult(
    val stream: StreamItem,
    val tried: PlayerSourceFallbackTried,
    val fromLinkCache: Boolean,
    val linkCacheKey: String?,
    val preResolvedQuality: PlayerQualitySelectionState? = null,
)

private suspend fun PlayerScreenRuntime.resolvePhaseACandidateStream(
    type: String,
    nextVideo: MetaVideo,
    requestKey: String,
    settings: PlayerSettingsUiState,
    bingeGroup: String?,
    isStillTarget: () -> Boolean,
): PhaseACandidateResult? {
    val smartSettings = SmartStreamSettingsRepository.state.value
    val config = resolveEffectiveNextEpisodeAutoPlayConfig(settings, bingeGroup, smartSettings)

    if (settings.streamReuseLastLinkEnabled) {
        val cachedLink = findReusableNextEpisodeCachedLink(type, nextVideo, settings)
        if (cachedLink != null) {
            val (key, candidateStream) = cachedLink
            val candidateUrl = candidateStream.playableDirectUrl
            var preResolvedQuality: PlayerQualitySelectionState? = null
            val hlsValid = if (candidateUrl != null && candidateUrl.contains(".m3u8", ignoreCase = true) && !isLiveTvPlayback) {
                val quality = PlayerQualityResolver.resolve(
                    sourceUrl = candidateUrl,
                    requestHeaders = sanitizePlaybackHeaders(candidateStream.behaviorHints.proxyHeaders?.request),
                )
                if (quality.errorMessage != null) {
                    StreamLinkCacheRepository.remove(key)
                    false
                } else {
                    preResolvedQuality = quality
                    true
                }
            } else {
                true
            }
            if (hlsValid) {
                return PhaseACandidateResult(
                    stream = candidateStream,
                    tried = PlayerSourceFallbackTried.None,
                    fromLinkCache = true,
                    linkCacheKey = key,
                    preResolvedQuality = preResolvedQuality,
                )
            }
        }
    }

    PlayerStreamsRepository.loadEpisodeStreams(
        type = type,
        parentMetaId = parentMetaId,
        videoId = nextVideo.id,
        season = nextVideo.season,
        episode = nextVideo.episode,
    )

    if (config.effectiveMode == StreamAutoPlayMode.MANUAL && !smartSettings.autoPlay) {
        preloadSkipIntervalsForEpisode(nextVideo)
        if (isStillTarget()) {
            preloadedNextEpisode = PreloadedNextEpisode(
                episode = nextVideo,
                requestKey = requestKey,
                skipIntervalsReady = true,
                manualSelectionRequired = true,
            )
        }
        return null
    }

    val autoPicked = awaitSelectedStreamFromEpisodeState(settings, config, bingeGroup) ?: return null
    val resolvedRun = resolveNextEpisodeStreamWithDebridFallback(
        selectedStream = autoPicked,
        type = type,
        parentMetaId = parentMetaId,
        nextVideo = nextVideo,
        settings = settings,
        showFailureToast = false,
    )
    val resolvedStream = resolvedRun.resolved ?: return null
    return PhaseACandidateResult(
        stream = resolvedStream,
        tried = resolvedRun.tried,
        fromLinkCache = false,
        linkCacheKey = null,
    )
}

private suspend fun PlayerScreenRuntime.buildPreloadedNextEpisodeAssets(
    nextVideo: MetaVideo,
    requestKey: String,
    stream: StreamItem,
    tried: PlayerSourceFallbackTried,
    fromLinkCache: Boolean,
    linkCacheKey: String?,
    preResolvedQuality: PlayerQualitySelectionState? = null,
): PreloadedNextEpisode = kotlinx.coroutines.coroutineScope {
    val directUrl = stream.playableDirectUrl
    val requestHeaders = sanitizePlaybackHeaders(stream.behaviorHints.proxyHeaders?.request)
    val resume = resolveEpisodeResume(nextVideo.id, nextVideo)
    val targetEngine = resolvePreloadedTargetAndroidEngine(stream, nextVideo)

    val qualityDeferred = async {
        when {
            preResolvedQuality != null && preResolvedQuality.sourceUrl == directUrl -> preResolvedQuality
            directUrl != null && directUrl.contains(".m3u8", ignoreCase = true) && !isLiveTvPlayback -> runCatching {
                PlayerQualityResolver.resolve(sourceUrl = directUrl, requestHeaders = requestHeaders)
            }.getOrNull()
            else -> null
        }
    }
    val skipDeferred = async { preloadSkipIntervalsForEpisode(nextVideo) }
    val subtitlesDeferred = async {
        val subType = activeAddonSubtitleType.takeIf { it.isNotBlank() } ?: return@async null
        val extras = SubtitleRequestExtras.from(stream.behaviorHints, directUrl)
        withTimeoutOrNull(PRELOAD_SUBTITLE_TIMEOUT_MS) {
            runCatching {
                SubtitleRepository.fetchAddonSubtitlesSnapshot(
                    type = subType,
                    videoId = nextVideo.id,
                    extras = extras,
                )
            }.onFailure { if (it is CancellationException) throw it }.getOrNull()
        }
    }

    val qualityState = qualityDeferred.await()
    val skipReady = skipDeferred.await()
    val addonSubs = subtitlesDeferred.await()
    PreloadedNextEpisode(
        episode = nextVideo,
        requestKey = requestKey,
        stream = stream,
        tried = tried,
        qualityState = qualityState,
        playbackUrl = qualityState?.playbackUrlFor(null) ?: directUrl,
        targetAndroidEngine = targetEngine,
        resumePositionMs = resume.positionMs,
        resumeFraction = resume.fraction,
        addonSubtitles = addonSubs,
        skipIntervalsReady = skipReady,
        fromLinkCache = fromLinkCache,
        linkCacheKey = linkCacheKey,
    )
}

internal fun PlayerScreenRuntime.maybeStartNextEpisodeMediaPreload() {
    if (nextEpisodeMediaPreloadTriggered) return
    if (!canRunMediaPreload()) return
    val preloaded = preloadedNextEpisode ?: return
    val stream = preloaded.stream ?: return
    val controller = playerController ?: return
    val playbackKey = activePlaybackKey
    val requestKey = preloaded.requestKey

    nextEpisodeMediaPreloadTriggered = true
    preloadedNextEpisode = preloaded.copy(mediaPreloadStatus = MediaPreloadStatus.Preloading)

    nextEpisodeMediaPreloadJob?.cancel()
    nextEpisodeMediaPreloadJob = scope.launch {
        val phaseBStartMs = epochMs()
        InAppLogger.info(
            "Player/Preload",
            "preload_phase_b_start videoId=${preloaded.episode.id} usenet=${stream.needsUsenetPreparation}",
        )

        var effectiveStream = stream
        var effectiveUrl = preloaded.playbackUrl
        var usenetUrl: String? = null

        if (stream.needsUsenetPreparation) {
            val preparedUsenet = runCatching {
                UsenetPlayback.prefetchNextEpisode(
                    owner = this@maybeStartNextEpisodeMediaPreload,
                    stream = stream,
                    season = preloaded.episode.season,
                    episode = preloaded.episode.episode,
                )
            }.onFailure { if (it is CancellationException) throw it }.getOrNull()

            if (playbackKey != activePlaybackKey || preloadedNextEpisode?.requestKey != requestKey) {
                UsenetPlayback.cancelPrefetch(this@maybeStartNextEpisodeMediaPreload)
                return@launch
            }
            val localUrl = preparedUsenet?.playableDirectUrl
            if (preparedUsenet == null || localUrl.isNullOrBlank()) {
                preloadedNextEpisode = preloadedNextEpisode?.takeIf { it.requestKey == requestKey }
                    ?.copy(mediaPreloadStatus = MediaPreloadStatus.Failed)
                return@launch
            }
            effectiveStream = preparedUsenet
            effectiveUrl = localUrl
            usenetUrl = localUrl
            preloadedNextEpisode = preloadedNextEpisode?.takeIf { it.requestKey == requestKey }?.copy(
                stream = preparedUsenet,
                playbackUrl = localUrl,
                usenetPrefetchedUrl = localUrl,
            )
        }

        val url = effectiveUrl?.takeIf { it.isNotBlank() } ?: run {
            preloadedNextEpisode = preloadedNextEpisode?.takeIf { it.requestKey == requestKey }
                ?.copy(mediaPreloadStatus = MediaPreloadStatus.Failed)
            return@launch
        }

        val request = PreloadMediaRequest(
            requestKey = requestKey,
            sourceUrl = url,
            sourceAudioUrl = null,
            sourceHeaders = sanitizePlaybackHeaders(effectiveStream.behaviorHints.proxyHeaders?.request),
            sourceResponseHeaders = sanitizePlaybackResponseHeaders(effectiveStream.behaviorHints.proxyHeaders?.response),
            clearKeys = effectiveStream.behaviorHints.clearKeys,
            externalSubtitles = effectiveStream.externalSubtitles,
            streamType = effectiveStream.streamType,
            startPositionMs = preloaded.resumePositionMs.coerceAtLeast(0L),
        )

        controller.preloadNextEpisode(request) { ready ->
            scope.launch {
                val current = preloadedNextEpisode
                if (playbackKey != activePlaybackKey || current == null || current.requestKey != requestKey) {
                    if (ready) controller.clearPreloadedNextEpisode(requestKey)
                    return@launch
                }
                if (!ready && current.fromLinkCache && current.linkCacheKey != null) {
                    StreamLinkCacheRepository.remove(current.linkCacheKey)
                    preloadedNextEpisode = null
                    nextEpisodePreloadTriggered = false
                    nextEpisodeMediaPreloadTriggered = false
                    return@launch
                }
                preloadedNextEpisode = current.copy(
                    mediaPreloadStatus = if (ready) MediaPreloadStatus.Ready else MediaPreloadStatus.Failed,
                )
                val phaseBElapsedMs = (epochMs() - phaseBStartMs).coerceAtLeast(0L)
                InAppLogger.info(
                    "Player/Preload",
                    "preload_phase_b_ready videoId=${current.episode.id} ready=$ready elapsedMs=$phaseBElapsedMs " +
                        "usenet=${usenetUrl != null}",
                )
            }
        }
    }
}

private fun PlayerScreenRuntime.canRunMediaPreload(): Boolean {
    if (!playerSettingsUiState.preloadNextEpisodeSources) return false
    if (DownloadsSettingsRepository.smartDownloads.value.autoDownloadNext) return false
    val preloaded = preloadedNextEpisode ?: return false
    if (preloaded.downloadItem != null || preloaded.manualSelectionRequired) return false
    val stream = preloaded.stream ?: return false
    if (nextEpisodeInfo?.videoId != preloaded.episode.id) return false
    if (isPartyControlLocked || isNetworkOffline()) return false
    if (shouldEnterStillWatchingPrompt(
            stillWatchingEnabled = playerSettingsUiState.stillWatchingEnabled,
            autoPlayNextEpisodeEnabled = playerSettingsUiState.streamAutoPlayNextEpisodeEnabled,
            nextEpisodeHasAired = nextEpisodeInfo?.hasAired == true,
            consecutiveAutoPlayCount = consecutiveAutoPlayCount,
            threshold = playerSettingsUiState.stillWatchingEpisodeThreshold,
        )
    ) return false

    val smartSettings = SmartStreamSettingsRepository.state.value
    val device = currentSmartDeviceProfile()
    if (!device.onWifi && smartSettings.mobileData == SmartMobileData.SAVE_DATA) return false
    if (device.memoryMb in 1 until MIN_MEDIA_PRELOAD_MEMORY_MB) return false
    if (stream.needsServerPreparation || isP2pStream(stream) || stream.shouldOpenExternally) return false

    if (!isIos) {
        val currentEngine = currentActiveAndroidEngine()
        val targetEngine = preloaded.targetAndroidEngine
        if (currentEngine != null && targetEngine != null && currentEngine != targetEngine) {
            return false
        }
    }
    return true
}

internal fun PlayerScreenRuntime.cancelNextEpisodeMediaPreload() {
    nextEpisodeMediaPreloadJob?.cancel()
    nextEpisodeMediaPreloadJob = null
    nextEpisodeMediaPreloadTriggered = false
    val current = preloadedNextEpisode ?: return
    playerController?.clearPreloadedNextEpisode(current.requestKey)
    if (current.usenetPrefetchedUrl != null) {
        UsenetPlayback.cancelPrefetch(this)
    }
    preloadedNextEpisode = current.copy(
        mediaPreloadStatus = MediaPreloadStatus.Idle,
        usenetPrefetchedUrl = null,
    )
}

internal fun PlayerScreenRuntime.cancelNextEpisodePreload(
    keepRequestKey: String? = null,
    keepUsenetUrl: String? = null,
) {
    nextEpisodePreloadJob?.cancel()
    nextEpisodePreloadJob = null
    nextEpisodeMediaPreloadJob?.cancel()
    nextEpisodeMediaPreloadJob = null
    nextEpisodePreloadTriggered = false
    nextEpisodeMediaPreloadTriggered = false
    val existing = preloadedNextEpisode
    preloadedNextEpisode = null
    if (keepRequestKey == null || existing?.requestKey != keepRequestKey) {
        playerController?.clearPreloadedNextEpisode(existing?.requestKey)
    }
    val shouldCancelUsenet = existing?.usenetPrefetchedUrl != null && existing.usenetPrefetchedUrl != keepUsenetUrl
    if (shouldCancelUsenet || keepUsenetUrl == null) {
        UsenetPlayback.cancelPrefetch(this)
    }
}

internal fun PlayerScreenRuntime.consumePreloadedNextEpisodeForSwitch(
    episodeId: String,
    targetSourceUrl: String,
): PreloadedNextEpisode? {
    val preloaded = preloadedNextEpisode ?: return null
    val urlMatches = preloaded.playbackUrl == targetSourceUrl ||
        preloaded.stream?.playableDirectUrl == targetSourceUrl ||
        preloaded.usenetPrefetchedUrl == targetSourceUrl ||
        preloaded.downloadItem?.let { DownloadsRepository.playableLocalFileUri(it) } == targetSourceUrl
    if (preloaded.episode.id != episodeId || !urlMatches) {
        return null
    }

    val newSourceKey = PlaybackKey(
        sourceIdentity = targetSourceUrl,
        videoId = episodeId,
        seasonNumber = preloaded.episode.season,
        episodeNumber = preloaded.episode.episode,
    )
    preloaded.qualityState?.takeIf { it.sourceUrl == targetSourceUrl }?.let {
        adoptedPreloadedQualityState = it
    }
    preloaded.addonSubtitles?.let {
        adoptedPreloadedAddonSubtitles = AdoptedPreloadedAddonSubtitles(newSourceKey, it)
    }
    if (preloaded.fromLinkCache) {
        linkCacheSourceUrl = targetSourceUrl
    }

    val sameEngine = isIos ||
        preloaded.targetAndroidEngine == null ||
        currentActiveAndroidEngine() == null ||
        preloaded.targetAndroidEngine == currentActiveAndroidEngine()
    val mediaReady = preloaded.mediaPreloadStatus == MediaPreloadStatus.Ready || preloaded.downloadItem != null
    if (sameEngine && mediaReady) {
        isSmoothTransitionPending = true
    }

    return preloaded
}

private fun PlayerScreenRuntime.currentActiveAndroidEngine(): AndroidPlaybackEngine? {
    if (isIos) return null
    return playbackEngineOverride
        ?: playerController?.playbackEngine
        ?: resolvedAndroidPlaybackEngine
        ?: playerSettingsUiState.androidPlaybackEngine.takeIf { it != AndroidPlaybackEngine.Auto }
}

private fun PlayerScreenRuntime.resolvePreloadedTargetAndroidEngine(
    stream: StreamItem,
    nextEpisode: MetaVideo,
): AndroidPlaybackEngine? {
    if (isIos) return null
    val setting = playerSettingsUiState.androidPlaybackEngine
    if (setting != AndroidPlaybackEngine.Auto) return setting
    return resolveAutoPlaybackEngine(
        playbackEngineSetting = AndroidPlaybackEngine.Auto,
        videoId = nextEpisode.id,
        streamFilename = stream.behaviorHints.filename,
        streamName = stream.name,
        streamDescription = stream.description,
        contentTitle = title,
        genres = playerMeta?.genres.orEmpty(),
        country = playerMeta?.country,
    )
}

private fun PlayerScreenRuntime.findReusableNextEpisodeCachedLink(
    type: String,
    nextVideo: MetaVideo,
    settings: PlayerSettingsUiState,
): Pair<String, StreamItem>? {
    val cacheKey = StreamLinkCacheRepository.contentKey(
        type = type,
        videoId = nextVideo.id,
        parentMetaId = parentMetaId,
        season = nextVideo.season,
        episode = nextVideo.episode,
    )
    val maxAgeMs = settings.streamReuseLastLinkCacheHours * 60L * 60L * 1000L
    val cached = StreamLinkCacheRepository.getValid(cacheKey, maxAgeMs) ?: return null
    if (!cached.nzbUrl.isNullOrBlank()) {
        val restored = UsenetPlayback.restoreForReuse(
            cached = cached,
            series = !type.equals("movie", ignoreCase = true),
        ) ?: return null
        return cacheKey to restored
    }
    if (cached.url.isNotBlank()) {
        return cacheKey to cachedLinkToStreamItem(cached)
    }
    return null
}

private fun cachedLinkToStreamItem(cached: CachedStreamLink): StreamItem = StreamItem(
    name = cached.streamName,
    description = cached.streamDescription,
    url = cached.url,
    infoHash = cached.infoHash,
    fileIdx = cached.fileIdx,
    sources = cached.sources,
    addonName = cached.addonName,
    addonId = cached.addonId,
    addonLogo = cached.addonLogo,
    streamType = cached.streamType,
    behaviorHints = StreamBehaviorHints(
        filename = cached.filename,
        videoSize = cached.videoSize,
        videoHash = cached.videoHash,
        bingeGroup = cached.bingeGroup,
        clearKeys = cached.clearKeys,
        proxyHeaders = if (cached.requestHeaders.isNotEmpty() || cached.responseHeaders.isNotEmpty()) {
            StreamProxyHeaders(
                request = cached.requestHeaders.takeIf { it.isNotEmpty() },
                response = cached.responseHeaders.takeIf { it.isNotEmpty() },
            )
        } else {
            null
        },
    ),
)

private suspend fun PlayerScreenRuntime.preloadSkipIntervalsForEpisode(episode: MetaVideo): Boolean {
    if (!playerSettingsUiState.skipIntroEnabled) return false
    val season = episode.season ?: return false
    val episodeNumber = episode.episode ?: return false
    val vid = episode.id.takeIf { it.isNotBlank() } ?: return false
    val imdbFromContent = parentMetaId.takeIf { it.startsWith("tt") }
        ?: (metaUiState.meta ?: playerMeta)
            ?.takeIf { it.id == parentMetaId }
            ?.imdbId
            ?.takeIf { it.startsWith("tt") }
    return withTimeoutOrNull(PRELOAD_SKIP_INTRO_TIMEOUT_MS) {
        runCatching {
            when {
                vid.startsWith("mal:") -> SkipIntroRepository.getSkipIntervalsForMal(
                    malId = vid.removePrefix("mal:").substringBefore(':'),
                    episode = episodeNumber,
                    imdbId = imdbFromContent,
                    imdbSeason = season,
                    imdbEpisode = episodeNumber,
                )
                vid.startsWith("kitsu:") -> SkipIntroRepository.getSkipIntervalsForKitsu(
                    kitsuId = vid.removePrefix("kitsu:").substringBefore(':'),
                    episode = episodeNumber,
                    imdbId = imdbFromContent,
                    imdbSeason = season,
                    imdbEpisode = episodeNumber,
                )
                else -> SkipIntroRepository.getSkipIntervals(
                    imdbId = vid.substringBefore(':').takeIf { it.startsWith("tt") },
                    season = season,
                    episode = episodeNumber,
                )
            }
            true
        }.onFailure { if (it is CancellationException) throw it }.getOrDefault(false)
    } ?: false
}
