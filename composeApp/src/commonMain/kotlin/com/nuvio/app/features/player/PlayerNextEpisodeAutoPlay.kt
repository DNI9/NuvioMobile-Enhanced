package com.nuvio.app.features.player

import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.addons.enabledAddons
import com.nuvio.app.features.debrid.DebridSettingsRepository
import com.nuvio.app.features.debrid.DirectDebridPlayableResult
import com.nuvio.app.features.debrid.DirectDebridPlaybackResolver
import com.nuvio.app.features.debrid.toastMessage
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.downloads.DownloadItem
import com.nuvio.app.features.downloads.DownloadsRepository
import com.nuvio.app.features.downloads.DownloadsSettingsRepository
import com.nuvio.app.features.player.skip.NextEpisodeInfo
import com.nuvio.app.features.player.skip.PlayerNextEpisodeRules
import com.nuvio.app.features.streams.SmartStreamRanking
import com.nuvio.app.features.streams.SmartStreamSettings
import com.nuvio.app.features.streams.SmartStreamSettingsRepository
import com.nuvio.app.features.streams.StreamAutoPlayMode
import com.nuvio.app.features.streams.StreamAutoPlaySelector
import com.nuvio.app.features.streams.StreamAutoPlaySource
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.currentSmartDeviceProfile
import com.nuvio.app.features.usenet.UsenetPlayback
import com.nuvio.app.features.watching.domain.isShortPlaceholderDuration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal data class EffectiveNextEpisodeAutoPlayConfig(
    val smartSettings: SmartStreamSettings,
    val effectiveMode: StreamAutoPlayMode,
    val effectiveSource: StreamAutoPlaySource,
    val effectiveSelectedAddons: Set<String>,
    val effectiveSelectedPlugins: Set<String>,
    val effectiveRegex: String,
    val preferredBingeGroup: String?,
    val bingeGroupOnlyManualMode: Boolean,
    val preferBingeGroupInSelection: Boolean,
)

internal fun PlayerScreenRuntime.isAtNextEpisodeThreshold(): Boolean {
    if (playbackSnapshotKey != activePlaybackKey || playbackSnapshot.isLoading ||
        !initialSeekApplied || isScrubbingTimeline || errorMessage != null ||
        isShortPlaceholderDuration(playbackSnapshot.durationMs)
    ) return false

    evaluateNextEpisodePreloadWindow()

    return playbackSnapshot.isEnded || PlayerNextEpisodeRules.shouldShowNextEpisodeCard(
        positionMs = playbackSnapshot.positionMs,
        durationMs = playbackSnapshot.durationMs,
        skipIntervals = skipIntervals,
        thresholdMode = playerSettingsUiState.nextEpisodeThresholdMode,
        thresholdPercent = playerSettingsUiState.nextEpisodeThresholdPercent,
        thresholdMinutesBeforeEnd = playerSettingsUiState.nextEpisodeThresholdMinutesBeforeEnd,
    )
}

internal fun PlayerScreenRuntime.cancelNextEpisodeAutoPlay() {
    nextEpisodeAutoPlayJob?.cancel()
    nextEpisodeAutoPlayJob = null
    nextEpisodeAutoPlayAutomatic = false
    nextEpisodeAutoPlaySearching = false
    nextEpisodeAutoPlaySourceName = null
    nextEpisodeAutoPlayCountdown = null
}

internal fun resolveEffectiveNextEpisodeAutoPlayConfig(
    settings: PlayerSettingsUiState,
    currentStreamBingeGroup: String?,
    smartSettings: SmartStreamSettings,
): EffectiveNextEpisodeAutoPlayConfig {
    // Mirrors StreamAutoPlayPolicy.isEffectivelyEnabled so initial reuse-last-link / binge-group
    // selections keep seamless auto-pick on Next Episode too.
    val shouldAutoSelectInManualMode =
        settings.streamAutoPlayMode == StreamAutoPlayMode.MANUAL &&
            (
                settings.streamAutoPlayNextEpisodeEnabled ||
                    settings.streamAutoPlayPreferBingeGroup ||
                    settings.streamReuseLastLinkEnabled
                )
    val bingeGroupOnlyManualMode =
        shouldAutoSelectInManualMode &&
            (!settings.streamAutoPlayNextEpisodeEnabled ||
                !settings.streamAutoPlayNextEpisodeFallbackEnabled) &&
            settings.streamAutoPlayPreferBingeGroup

    val effectiveMode = if (shouldAutoSelectInManualMode) StreamAutoPlayMode.FIRST_STREAM else settings.streamAutoPlayMode
    val effectiveSource = if (shouldAutoSelectInManualMode) StreamAutoPlaySource.ALL_SOURCES else settings.streamAutoPlaySource
    val effectiveSelectedAddons = if (shouldAutoSelectInManualMode) emptySet() else settings.streamAutoPlaySelectedAddons
    val effectiveSelectedPlugins = if (shouldAutoSelectInManualMode) emptySet() else settings.streamAutoPlaySelectedPlugins
    val effectiveRegex = if (shouldAutoSelectInManualMode) "" else settings.streamAutoPlayRegex
    val preferredBingeGroup = if (settings.streamAutoPlayPreferBingeGroup) currentStreamBingeGroup else null

    return EffectiveNextEpisodeAutoPlayConfig(
        smartSettings = smartSettings,
        effectiveMode = effectiveMode,
        effectiveSource = effectiveSource,
        effectiveSelectedAddons = effectiveSelectedAddons,
        effectiveSelectedPlugins = effectiveSelectedPlugins,
        effectiveRegex = effectiveRegex,
        preferredBingeGroup = preferredBingeGroup,
        bingeGroupOnlyManualMode = bingeGroupOnlyManualMode,
        preferBingeGroupInSelection = settings.streamAutoPlayPreferBingeGroup,
    )
}

internal suspend fun awaitSelectedStreamFromEpisodeState(
    settings: PlayerSettingsUiState,
    config: EffectiveNextEpisodeAutoPlayConfig,
    currentStreamBingeGroup: String?,
): StreamItem? = coroutineScope {
    val installedAddonNames = AddonRepository.uiState.value.addons
        .enabledAddons()
        .map { it.displayTitle }
        .toSet() + UsenetPlayback.autoPlayAddonNames()
    val debridSettings = DebridSettingsRepository.snapshot()

    val timeoutSeconds = settings.streamAutoPlayTimeoutSeconds
    var autoSelectTriggered = false
    var timeoutElapsed = false
    var selectedStream: StreamItem? = null
    val autoSelectSettled = CompletableDeferred<Unit>()

    fun selectByRule(streams: List<StreamItem>, bingeGroupOnly: Boolean): StreamItem? =
        StreamAutoPlaySelector.selectAutoPlayStream(
            streams = streams,
            mode = config.effectiveMode,
            regexPattern = config.effectiveRegex,
            source = config.effectiveSource,
            installedAddonNames = installedAddonNames,
            selectedAddons = config.effectiveSelectedAddons,
            selectedPlugins = config.effectiveSelectedPlugins,
            preferredBingeGroup = config.preferredBingeGroup,
            preferBingeGroupInSelection = if (bingeGroupOnly) true else config.preferBingeGroupInSelection,
            bingeGroupOnly = bingeGroupOnly,
            debridEnabled = debridSettings.canResolvePlayableLinks,
            activeResolverProviderId = debridSettings.activeResolverProviderId,
        )

    fun trySelectStream(streams: List<StreamItem>): StreamItem? =
        if (config.smartSettings.autoPlay) {
            SmartStreamRanking.rankForAutoPlay(
                streams = streams,
                settings = config.smartSettings,
                device = currentSmartDeviceProfile(),
                debridEnabled = debridSettings.canResolvePlayableLinks,
                isEpisode = true,
                preferredBingeGroup = currentStreamBingeGroup,
            ).ranked.firstOrNull()?.stream
        } else {
            selectByRule(streams, bingeGroupOnly = config.bingeGroupOnlyManualMode)
        }

    fun selectStream(stream: StreamItem) {
        autoSelectTriggered = true
        selectedStream = stream
        if (!autoSelectSettled.isCompleted) autoSelectSettled.complete(Unit)
    }

    fun finishWithoutSelection() {
        autoSelectTriggered = true
        if (!autoSelectSettled.isCompleted) autoSelectSettled.complete(Unit)
    }

    val innerJob = launch {
        PlayerStreamsRepository.episodeStreamsState.collectLatest { state ->
            if (state.groups.isEmpty() && state.isAnyLoading) return@collectLatest
            val allStreams = state.groups.flatMap { it.streams }

            if (!autoSelectTriggered && allStreams.isNotEmpty()) {
                val match = if (timeoutElapsed) {
                    trySelectStream(allStreams)
                } else if (config.preferredBingeGroup != null && config.preferBingeGroupInSelection) {
                    selectByRule(allStreams, bingeGroupOnly = true)
                } else {
                    null
                }
                match?.let(::selectStream)
            }

            if (!autoSelectTriggered && !state.isAnyLoading) {
                if (allStreams.isNotEmpty()) trySelectStream(allStreams)?.let(::selectStream)
                if (!autoSelectTriggered) finishWithoutSelection()
                return@collectLatest
            }
        }
    }

    val timeoutMs = timeoutSeconds * 1_000L
    if (timeoutSeconds in 1..30) {
        val settled = withTimeoutOrNull(timeoutMs) { autoSelectSettled.await() }
        if (settled == null) {
            timeoutElapsed = true
            if (!autoSelectTriggered) {
                val allStreams = PlayerStreamsRepository.episodeStreamsState.value.groups.flatMap { it.streams }
                if (allStreams.isNotEmpty()) trySelectStream(allStreams)?.let(::selectStream)
            }
        }
        innerJob.cancel()
        if (selectedStream == null && !autoSelectTriggered) finishWithoutSelection()
    } else {
        timeoutElapsed = true
        if (!autoSelectTriggered) {
            val allStreams = PlayerStreamsRepository.episodeStreamsState.value.groups.flatMap { it.streams }
            if (allStreams.isNotEmpty()) trySelectStream(allStreams)?.let(::selectStream)
        }
        val completed = withTimeoutOrNull(NEXT_EPISODE_HARD_TIMEOUT_MS) { autoSelectSettled.await() }
        innerJob.cancel()
        if (completed == null && !autoSelectTriggered) {
            val allStreams = PlayerStreamsRepository.episodeStreamsState.value.groups.flatMap { it.streams }
            if (allStreams.isNotEmpty()) selectedStream = trySelectStream(allStreams)
            finishWithoutSelection()
        }
    }

    selectedStream
}

internal suspend fun resolveNextEpisodeStreamWithDebridFallback(
    selectedStream: StreamItem,
    type: String,
    parentMetaId: String,
    nextVideo: MetaVideo,
    settings: PlayerSettingsUiState,
    showFailureToast: Boolean,
): PlayerSourceFallbackRun<StreamItem, DirectDebridPlayableResult> {
    val run = resolveWithSourceFallback<StreamItem, DirectDebridPlayableResult>(
        first = selectedStream,
        maxSources = if (settings.streamAutoPlayFallbackActive) settings.streamAutoPlayFallbackMaxSources else 0,
        resolve = { candidate ->
            when (
                val result = DirectDebridPlaybackResolver.resolveToPlayableStream(
                    candidate,
                    nextVideo.season,
                    nextVideo.episode,
                )
            ) {
                is DirectDebridPlayableResult.Success -> PlayerSourceResolveAttempt.Resolved(result.stream)
                else -> PlayerSourceResolveAttempt.Failed(result)
            }
        },
        nextCandidate = { failed, triedKeys ->
            nextSourceFallbackCandidate(
                streams = PlayerStreamsRepository.episodeStreamsState.value.groups.flatMap { it.streams },
                settings = settings,
                triedKeys = triedKeys,
                failedAddonId = failed.addonId,
                failedInfoHash = failed.p2pInfoHash,
                isEpisode = true,
            )
        },
    )
    if (run.failure != null) {
        if (showFailureToast) {
            run.failure.toastMessage()?.let { NuvioToastController.show(it) }
        }
        PlayerStreamsRepository.loadEpisodeStreams(
            type = type,
            parentMetaId = parentMetaId,
            videoId = nextVideo.id,
            season = nextVideo.season,
            episode = nextVideo.episode,
            forceRefresh = true,
        )
    }
    return run
}

private suspend fun runNextEpisodeCountdownAndSelect(
    selected: StreamItem,
    nextVideo: MetaVideo,
    tried: PlayerSourceFallbackTried,
    isPlaybackEnded: Boolean,
    onSourceNameChanged: (String?) -> Unit,
    onCountdownChanged: (Int?) -> Unit,
    onEpisodeStreamSelected: (StreamItem, MetaVideo, PlayerSourceFallbackTried) -> Unit,
    onNextEpisodeCardVisibleChanged: (Boolean) -> Unit,
) {
    onSourceNameChanged((selected.name?.takeIf { it.isNotBlank() } ?: selected.addonName).trim())
    if (!isPlaybackEnded) {
        for (i in 3 downTo 1) {
            onCountdownChanged(i)
            delay(1000)
        }
    }
    onEpisodeStreamSelected(selected, nextVideo, tried)
    onNextEpisodeCardVisibleChanged(false)
    onCountdownChanged(null)
    onSourceNameChanged(null)
}

internal fun CoroutineScope.launchPlayerNextEpisodeAutoPlay(
    previousJob: Job?,
    nextEpisodeInfo: NextEpisodeInfo?,
    allEpisodes: List<MetaVideo>,
    parentMetaId: String,
    parentMetaType: String,
    contentType: String?,
    settings: PlayerSettingsUiState,
    currentStreamBingeGroup: String?,
    onDownloadedEpisodeSelected: (DownloadItem, MetaVideo) -> Unit,
    /** The source auto-play picked, the episode, and the sources tried before the source. */
    onEpisodeStreamSelected: (StreamItem, MetaVideo, PlayerSourceFallbackTried) -> Unit,
    onManualSelectionRequired: (MetaVideo) -> Unit,
    onSearchingChanged: (Boolean) -> Unit,
    onSourceNameChanged: (String?) -> Unit,
    onCountdownChanged: (Int?) -> Unit,
    onNextEpisodeCardVisibleChanged: (Boolean) -> Unit,
    preloadedEpisodeProvider: () -> PreloadedNextEpisode? = { null },
    preloadJob: Job? = null,
    isPlaybackEnded: Boolean = false,
): Job? {
    val nextVideoId = nextEpisodeInfo?.videoId ?: return null
    val nextVideo = allEpisodes.firstOrNull { video -> video.id == nextVideoId } ?: return null
    if (nextEpisodeInfo.hasAired != true) return null

    val expectedRequestKey = nextEpisodePreloadRequestKey(
        episodeId = nextVideo.id,
        settings = settings,
        currentStreamBingeGroup = currentStreamBingeGroup,
        smartAutoPlay = SmartStreamSettingsRepository.state.value.autoPlay,
    )
    val readyPreload = preloadedEpisodeProvider()?.takeIf {
        it.episode.id == nextVideo.id && it.requestKey == expectedRequestKey
    }
    if (readyPreload?.downloadItem != null) {
        onDownloadedEpisodeSelected(readyPreload.downloadItem, nextVideo)
        return null
    }
    if (readyPreload?.manualSelectionRequired == true) {
        onSearchingChanged(false)
        onNextEpisodeCardVisibleChanged(false)
        onManualSelectionRequired(nextVideo)
        return null
    }

    val downloadedNextEpisode = DownloadsRepository.findPlayableDownload(
        parentMetaId = parentMetaId,
        seasonNumber = nextVideo.season,
        episodeNumber = nextVideo.episode,
        videoId = nextVideo.id,
    )
    if (downloadedNextEpisode != null) {
        onDownloadedEpisodeSelected(downloadedNextEpisode, nextVideo)
        return null
    }

    // Offline: the auto-play fan-out is a network search, so skip it entirely.
    if (isNetworkOffline()) return null

    previousJob?.cancel()
    val readyStream = readyPreload?.stream
    if (readyStream != null) {
        onSearchingChanged(false)
        onCountdownChanged(null)
        return launch {
            runNextEpisodeCountdownAndSelect(
                selected = readyStream,
                nextVideo = nextVideo,
                tried = readyPreload.tried,
                isPlaybackEnded = isPlaybackEnded,
                onSourceNameChanged = onSourceNameChanged,
                onCountdownChanged = onCountdownChanged,
                onEpisodeStreamSelected = onEpisodeStreamSelected,
                onNextEpisodeCardVisibleChanged = onNextEpisodeCardVisibleChanged,
            )
        }
    }

    onSearchingChanged(true)
    onSourceNameChanged(null)
    onCountdownChanged(null)

    val type = contentType ?: parentMetaType
    val smartSettings = SmartStreamSettingsRepository.state.value
    val config = resolveEffectiveNextEpisodeAutoPlayConfig(settings, currentStreamBingeGroup, smartSettings)

    return launch {
        if (preloadJob?.isActive == true) {
            withTimeoutOrNull(4_000L) { preloadJob.join() }
            val joinedPreload = preloadedEpisodeProvider()?.takeIf {
                it.episode.id == nextVideo.id && it.requestKey == expectedRequestKey
            }
            if (joinedPreload?.manualSelectionRequired == true) {
                onSearchingChanged(false)
                onNextEpisodeCardVisibleChanged(false)
                onManualSelectionRequired(nextVideo)
                return@launch
            }
            val joinedStream = joinedPreload?.stream
            if (joinedStream != null) {
                onSearchingChanged(false)
                runNextEpisodeCountdownAndSelect(
                    selected = joinedStream,
                    nextVideo = nextVideo,
                    tried = joinedPreload.tried,
                    isPlaybackEnded = isPlaybackEnded,
                    onSourceNameChanged = onSourceNameChanged,
                    onCountdownChanged = onCountdownChanged,
                    onEpisodeStreamSelected = onEpisodeStreamSelected,
                    onNextEpisodeCardVisibleChanged = onNextEpisodeCardVisibleChanged,
                )
                return@launch
            }
        }

        // Connectivity may have dropped between the request and the actual search.
        if (isNetworkOffline()) {
            onSearchingChanged(false)
            return@launch
        }

        PlayerStreamsRepository.loadEpisodeStreams(
            type = type,
            parentMetaId = parentMetaId,
            videoId = nextVideo.id,
            season = nextVideo.season,
            episode = nextVideo.episode,
        )

        if (config.effectiveMode == StreamAutoPlayMode.MANUAL && !smartSettings.autoPlay) {
            onSearchingChanged(false)
            onNextEpisodeCardVisibleChanged(false)
            onManualSelectionRequired(nextVideo)
            return@launch
        }

        val selectedStream = awaitSelectedStreamFromEpisodeState(settings, config, currentStreamBingeGroup)
        val resolveRun = selectedStream?.let { stream ->
            resolveNextEpisodeStreamWithDebridFallback(
                selectedStream = stream,
                type = type,
                parentMetaId = parentMetaId,
                nextVideo = nextVideo,
                settings = settings,
                showFailureToast = true,
            )
        }
        val selected = resolveRun?.resolved
        onSearchingChanged(false)
        if (selected != null) {
            runNextEpisodeCountdownAndSelect(
                selected = selected,
                nextVideo = nextVideo,
                tried = resolveRun.tried,
                isPlaybackEnded = isPlaybackEnded,
                onSourceNameChanged = onSourceNameChanged,
                onCountdownChanged = onCountdownChanged,
                onEpisodeStreamSelected = onEpisodeStreamSelected,
                onNextEpisodeCardVisibleChanged = onNextEpisodeCardVisibleChanged,
            )
        } else {
            onManualSelectionRequired(nextVideo)
            onNextEpisodeCardVisibleChanged(false)
        }
    }
}
