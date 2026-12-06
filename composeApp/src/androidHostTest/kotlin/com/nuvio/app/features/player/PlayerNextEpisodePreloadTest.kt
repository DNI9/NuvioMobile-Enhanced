package com.nuvio.app.features.player

import android.app.Application
import android.content.Context
import androidx.compose.ui.Modifier
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.downloads.DownloadsSettingsRepository
import com.nuvio.app.features.downloads.DownloadsSettingsStorage
import com.nuvio.app.features.downloads.DownloadsStorage
import com.nuvio.app.features.player.skip.NextEpisodeInfo
import com.nuvio.app.features.player.skip.NextEpisodeThresholdMode
import com.nuvio.app.features.streams.SmartStreamSettings
import com.nuvio.app.features.streams.SmartStreamSettingsRepository
import com.nuvio.app.features.streams.SmartStreamSettingsStorage
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamLinkCacheStorage
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.WatchProgressStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PlayerNextEpisodePreloadTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @Before
    fun initialize() {
        val context = RuntimeEnvironment.getApplication()
        listOf(
            "nuvio_player_settings",
            "nuvio_player_track_preferences",
            "nuvio_watch_progress",
            "nuvio_stream_link_cache",
            "nuvio_smart_stream_settings",
            "nuvio_downloads",
            "nuvio_downloads_settings",
        ).forEach { name ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        PlayerSettingsStorage.initialize(context)
        PlayerTrackPreferenceStorage.initialize(context)
        WatchProgressStorage.initialize(context)
        StreamLinkCacheStorage.initialize(context)
        SmartStreamSettingsStorage.initialize(context)
        DownloadsStorage.initialize(context)
        DownloadsSettingsStorage.initialize(context)
        WatchProgressRepository.clearLocalState()
        DownloadsSettingsRepository.ensureLoaded()
        DownloadsSettingsRepository.setSmartAutoDownloadNext(false)
        SmartStreamSettingsRepository.update { SmartStreamSettings() }
    }

    @After
    fun cleanup() {
        scope.cancel()
        WatchProgressRepository.clearLocalState()
        DownloadsSettingsRepository.setSmartAutoDownloadNext(false)
        SmartStreamSettingsRepository.update { SmartStreamSettings() }
    }

    @Test
    fun requestKeyReflectsRelevantAutoPlaySettings() {
        val base = PlayerSettingsUiState(
            streamAutoPlayPreferBingeGroup = true,
            streamAutoPlayNextEpisodeEnabled = true,
            streamReuseLastLinkEnabled = true,
        )
        val initial = nextEpisodePreloadRequestKey(
            episodeId = "tt1:1:2",
            settings = base,
            currentStreamBingeGroup = "group-a",
            smartAutoPlay = false,
        )
        assertNotEquals(
            initial,
            nextEpisodePreloadRequestKey(
                episodeId = "tt1:1:2",
                settings = base,
                currentStreamBingeGroup = "group-b",
                smartAutoPlay = false,
            ),
        )
        assertEquals(
            nextEpisodePreloadRequestKey(
                episodeId = "tt1:1:2",
                settings = base.copy(streamAutoPlayPreferBingeGroup = false),
                currentStreamBingeGroup = "group-a",
                smartAutoPlay = false,
            ),
            nextEpisodePreloadRequestKey(
                episodeId = "tt1:1:2",
                settings = base.copy(streamAutoPlayPreferBingeGroup = false),
                currentStreamBingeGroup = "group-b",
                smartAutoPlay = false,
            ),
        )
        assertNotEquals(
            initial,
            nextEpisodePreloadRequestKey(
                episodeId = "tt1:1:2",
                settings = base,
                currentStreamBingeGroup = "group-a",
                smartAutoPlay = true,
            ),
        )
    }

    @Test
    fun playbackTokenRejectsStaleSurfaceSnapshots() {
        val runtime = runtime()
        runtime.resetIdentityStateIfNeeded()
        val firstToken = runtime.playbackTransitionToken

        runtime.switchToEpisodeStream(
            stream = episodeStream(2),
            episode = episodeMeta(2),
        )
        val secondToken = runtime.playbackTransitionToken
        assertTrue(secondToken > firstToken)

        assertFalse(
            runtime.updatePlaybackSnapshot(
                PlayerPlaybackSnapshot(
                    playbackToken = firstToken,
                    isLoading = false,
                    isEnded = true,
                    durationMs = 100_000L,
                    positionMs = 100_000L,
                ),
                expectedKey = runtime.activePlaybackKey,
            ),
        )
        assertEquals(0L, runtime.playbackSnapshot.positionMs)

        assertTrue(
            runtime.updatePlaybackSnapshot(
                PlayerPlaybackSnapshot(
                    playbackToken = secondToken,
                    isLoading = false,
                    durationMs = 100_000L,
                    positionMs = 12_000L,
                ),
                expectedKey = runtime.activePlaybackKey,
            ),
        )
        assertEquals(12_000L, runtime.playbackSnapshot.positionMs)
    }

    @Test
    fun phaseBMediaPreloadStartsNearEndAndCancelsOnSeekBackHysteresis() {
        val controller = RecordingPreloadController()
        val runtime = runtime(controller = controller)
        val ep2 = episodeMeta(2)
        val stream2 = episodeStream(2)
        val requestKey = nextEpisodePreloadRequestKey(
            episodeId = ep2.id,
            settings = runtime.playerSettingsUiState,
            currentStreamBingeGroup = runtime.currentStreamBingeGroup,
            smartAutoPlay = false,
        )
        runtime.nextEpisodeInfo = nextEpisodeInfo(2)
        runtime.nextEpisodePreloadTriggered = true
        runtime.preloadedNextEpisode = PreloadedNextEpisode(
            episode = ep2,
            requestKey = requestKey,
            stream = stream2,
            playbackUrl = stream2.url,
            targetAndroidEngine = AndroidPlaybackEngine.ExoPlayer,
        )
        runtime.resolvedAndroidPlaybackEngine = AndroidPlaybackEngine.ExoPlayer
        runtime.initialSeekApplied = true

        // 100s remaining: outside 20s Phase B lead window.
        runtime.updatePlaybackSnapshot(
            PlayerPlaybackSnapshot(
                playbackToken = runtime.playbackTransitionToken,
                isLoading = false,
                durationMs = 1_000_000L,
                positionMs = 900_000L,
            ),
            expectedKey = runtime.activePlaybackKey,
        )
        runtime.evaluateNextEpisodePreloadWindow()
        assertTrue(controller.preloadedRequests.isEmpty())
        assertFalse(runtime.nextEpisodeMediaPreloadTriggered)

        // 15s remaining: inside 20s Phase B lead window -> triggers media preload.
        runtime.updatePlaybackSnapshot(
            PlayerPlaybackSnapshot(
                playbackToken = runtime.playbackTransitionToken,
                isLoading = false,
                durationMs = 1_000_000L,
                positionMs = 985_000L,
            ),
            expectedKey = runtime.activePlaybackKey,
        )
        runtime.evaluateNextEpisodePreloadWindow()
        assertEquals(listOf(stream2.url), controller.preloadedRequests.map { it.sourceUrl })
        assertEquals(MediaPreloadStatus.Ready, runtime.preloadedNextEpisode?.mediaPreloadStatus)

        // Seek back to 60s remaining (beyond 20s + 15s hysteresis) -> cancels Phase B only.
        runtime.updatePlaybackSnapshot(
            PlayerPlaybackSnapshot(
                playbackToken = runtime.playbackTransitionToken,
                isLoading = false,
                durationMs = 1_000_000L,
                positionMs = 940_000L,
            ),
            expectedKey = runtime.activePlaybackKey,
        )
        runtime.evaluateNextEpisodePreloadWindow()
        assertFalse(runtime.nextEpisodeMediaPreloadTriggered)
        assertEquals(listOf<String?>(requestKey), controller.clearedRequestKeys)
        assertNotNull(runtime.preloadedNextEpisode)
        assertEquals(MediaPreloadStatus.Idle, runtime.preloadedNextEpisode?.mediaPreloadStatus)
    }

    @Test
    fun phaseBMediaPreloadRespectsGates() {
        val controller = RecordingPreloadController()
        val runtime = runtime(controller = controller)
        val ep2 = episodeMeta(2)
        val stream2 = episodeStream(2)
        val requestKey = nextEpisodePreloadRequestKey(
            episodeId = ep2.id,
            settings = runtime.playerSettingsUiState,
            currentStreamBingeGroup = runtime.currentStreamBingeGroup,
            smartAutoPlay = false,
        )
        runtime.nextEpisodeInfo = nextEpisodeInfo(2)
        runtime.preloadedNextEpisode = PreloadedNextEpisode(
            episode = ep2,
            requestKey = requestKey,
            stream = stream2,
            playbackUrl = stream2.url,
            targetAndroidEngine = AndroidPlaybackEngine.ExoPlayer,
        )
        runtime.resolvedAndroidPlaybackEngine = AndroidPlaybackEngine.ExoPlayer

        // 1. Toggle disabled
        runtime.playerSettingsUiState = runtime.playerSettingsUiState.copy(preloadNextEpisodeSources = false)
        runtime.maybeStartNextEpisodeMediaPreload()
        assertTrue(controller.preloadedRequests.isEmpty())

        // 2. Still Watching prompt threshold reached
        runtime.playerSettingsUiState = runtime.playerSettingsUiState.copy(
            preloadNextEpisodeSources = true,
            stillWatchingEnabled = true,
            stillWatchingEpisodeThreshold = 2,
        )
        runtime.consecutiveAutoPlayCount = 2
        runtime.maybeStartNextEpisodeMediaPreload()
        assertTrue(controller.preloadedRequests.isEmpty())
        runtime.consecutiveAutoPlayCount = 0
        runtime.playerSettingsUiState = runtime.playerSettingsUiState.copy(stillWatchingEnabled = false)

        // 3. Engine mismatch (ExoPlayer active vs libmpv target)
        runtime.preloadedNextEpisode = runtime.preloadedNextEpisode?.copy(
            targetAndroidEngine = AndroidPlaybackEngine.Libmpv,
        )
        runtime.maybeStartNextEpisodeMediaPreload()
        assertTrue(controller.preloadedRequests.isEmpty())

        // 4. P2P stream blocked from Phase B media buffering
        runtime.preloadedNextEpisode = runtime.preloadedNextEpisode?.copy(
            targetAndroidEngine = AndroidPlaybackEngine.ExoPlayer,
            stream = StreamItem(
                infoHash = "0123456789abcdef0123456789abcdef01234567",
                addonName = "Torrent",
                addonId = "torrent",
            ),
        )
        runtime.maybeStartNextEpisodeMediaPreload()
        assertTrue(controller.preloadedRequests.isEmpty())

        // 5. Smart Downloads auto-download-next takes ownership and suppresses Phase A/B preload.
        runtime.preloadedNextEpisode = runtime.preloadedNextEpisode?.copy(stream = stream2)
        DownloadsSettingsRepository.setSmartAutoDownloadNext(true)
        runtime.initialSeekApplied = true
        runtime.updatePlaybackSnapshot(
            PlayerPlaybackSnapshot(
                playbackToken = runtime.playbackTransitionToken,
                isLoading = false,
                durationMs = 1_000_000L,
                positionMs = 985_000L,
            ),
            expectedKey = runtime.activePlaybackKey,
        )
        runtime.evaluateNextEpisodePreloadWindow()
        assertTrue(controller.preloadedRequests.isEmpty())
    }

    @Test
    fun consumePreloadedRequiresExactEpisodeAndUrlMatch() {
        val runtime = runtime()
        val ep2 = episodeMeta(2)
        val stream2 = episodeStream(2)
        runtime.preloadedNextEpisode = PreloadedNextEpisode(
            episode = ep2,
            requestKey = "req-ep2",
            stream = stream2,
            playbackUrl = stream2.url,
            mediaPreloadStatus = MediaPreloadStatus.Ready,
        )

        assertNull(runtime.consumePreloadedNextEpisodeForSwitch("tt1:1:3", assertNotNull(stream2.url)))
        assertNull(runtime.consumePreloadedNextEpisodeForSwitch(ep2.id, "https://example.com/other.mp4"))
        assertFalse(runtime.isSmoothTransitionPending)
        assertNotNull(runtime.consumePreloadedNextEpisodeForSwitch(ep2.id, assertNotNull(stream2.url)))
        assertTrue(runtime.isSmoothTransitionPending)
    }

    @Test
    fun switchToPreloadedEpisodeAdoptsQualitySubtitlesAndKeepsPreloadedMedia() {
        val controller = RecordingPreloadController()
        val runtime = runtime(controller = controller)
        val ep2 = episodeMeta(2)
        val masterUrl2 = "https://example.com/episode-2-master.m3u8"
        val variantUrl2 = "https://example.com/episode-2-1080p.m3u8"
        val stream2 = StreamItem(
            name = "1080p",
            url = masterUrl2,
            addonName = "TestAddon",
            addonId = "test-addon",
        )
        val requestKey = nextEpisodePreloadRequestKey(
            episodeId = ep2.id,
            settings = runtime.playerSettingsUiState,
            currentStreamBingeGroup = runtime.currentStreamBingeGroup,
            smartAutoPlay = false,
        )
        val subtitle2 = AddonSubtitle(
            id = "sub-2",
            url = "https://example.com/sub-2.srt",
            language = "en",
            display = "English",
            addonName = "SubAddon",
        )
        val variant2 = PlayerQualityVariant(
            id = "1080p",
            name = "1080p",
            width = 1920,
            height = 1080,
            bandwidth = 5_000_000L,
            codecs = "avc1",
            audioGroupId = null,
            absoluteUri = variantUrl2,
            playbackUrl = variantUrl2,
        )
        val qualityState2 = PlayerQualitySelectionState(
            isLoading = false,
            sourceUrl = masterUrl2,
            variants = listOf(variant2),
            recommendedVariantId = variant2.id,
        )

        runtime.preloadedNextEpisode = PreloadedNextEpisode(
            episode = ep2,
            requestKey = requestKey,
            stream = stream2,
            playbackUrl = variantUrl2,
            qualityState = qualityState2,
            addonSubtitles = listOf(subtitle2),
            targetAndroidEngine = AndroidPlaybackEngine.ExoPlayer,
            mediaPreloadStatus = MediaPreloadStatus.Ready,
        )
        runtime.resolvedAndroidPlaybackEngine = AndroidPlaybackEngine.ExoPlayer
        runtime.nextEpisodePreloadTriggered = true

        runtime.switchToEpisodeStream(stream = stream2, episode = ep2)

        assertTrue(runtime.isSmoothTransitionPending)
        assertEquals(qualityState2, runtime.playerQualityState)
        assertEquals(variantUrl2, runtime.activePlaybackSourceUrl)
        assertEquals(qualityState2, runtime.adoptedPreloadedQualityState)
        assertEquals(listOf(subtitle2), runtime.adoptedPreloadedAddonSubtitles?.subtitles)
        assertNull(runtime.preloadedNextEpisode)
        assertFalse(runtime.nextEpisodePreloadTriggered)
        assertTrue(controller.clearedRequestKeys.isEmpty())

        // Resetting addon subtitle state for the new episode preserves the preloaded list synchronously.
        runtime.resetAddonSubtitlesIfSourceChanged()
        assertEquals(listOf(subtitle2), runtime.addonSubtitles)
        assertNull(runtime.adoptedPreloadedAddonSubtitles)
    }

    @Test
    fun manualSwitchToDifferentUrlClearsPreloadAndSkipsSmoothPending() {
        val controller = RecordingPreloadController()
        val runtime = runtime(controller = controller)
        val ep2 = episodeMeta(2)
        val preloadedStream = episodeStream(2)
        val manualOtherStream = StreamItem(
            url = "https://example.com/episode-2-alternate.mp4",
            addonName = "Alt",
            addonId = "alt",
        )
        runtime.preloadedNextEpisode = PreloadedNextEpisode(
            episode = ep2,
            requestKey = "req-1",
            stream = preloadedStream,
            playbackUrl = preloadedStream.url,
            mediaPreloadStatus = MediaPreloadStatus.Ready,
        )

        runtime.switchToEpisodeStream(stream = manualOtherStream, episode = ep2)

        assertFalse(runtime.isSmoothTransitionPending)
        assertEquals(manualOtherStream.url, runtime.activePlaybackSourceUrl)
        assertNull(runtime.adoptedPreloadedQualityState)
        assertNull(runtime.adoptedPreloadedAddonSubtitles)
        assertEquals(listOf<String?>("req-1"), controller.clearedRequestKeys)

        // Switching to a non-preloaded HLS stream pauses surface URL atomically instead of leaking Ep1's URL.
        runtime.switchToEpisodeStream(
            stream = StreamItem(url = "https://example.com/episode-2-nonpreloaded.m3u8", addonName = "Alt", addonId = "alt"),
            episode = ep2,
        )
        assertNull(runtime.activePlaybackSourceUrl)
        assertTrue(runtime.playerQualityState.isLoading)
    }

    @Test
    fun autoPlayUsesPreloadedStreamImmediatelyOnEofWithoutSearching() = runTest {
        val ep2 = episodeMeta(2)
        val stream2 = episodeStream(2)
        val settings = PlayerSettingsUiState(
            preloadNextEpisodeSources = true,
            streamAutoPlayNextEpisodeEnabled = true,
        )
        val requestKey = nextEpisodePreloadRequestKey(
            episodeId = ep2.id,
            settings = settings,
            currentStreamBingeGroup = null,
            smartAutoPlay = false,
        )
        val preloaded = PreloadedNextEpisode(
            episode = ep2,
            requestKey = requestKey,
            stream = stream2,
            playbackUrl = stream2.url,
            mediaPreloadStatus = MediaPreloadStatus.Ready,
        )

        val searchingEvents = mutableListOf<Boolean>()
        val countdowns = mutableListOf<Int?>()
        var selectedUrl: String? = null

        val eofJob = launchPlayerNextEpisodeAutoPlay(
            previousJob = null,
            nextEpisodeInfo = nextEpisodeInfo(2),
            allEpisodes = listOf(episodeMeta(1), ep2),
            parentMetaId = "tt1",
            parentMetaType = "series",
            contentType = "series",
            settings = settings,
            currentStreamBingeGroup = null,
            onDownloadedEpisodeSelected = { _, _ -> },
            onEpisodeStreamSelected = { item, _, _ -> selectedUrl = item.url },
            onManualSelectionRequired = {},
            onSearchingChanged = { searchingEvents += it },
            onSourceNameChanged = {},
            onCountdownChanged = { countdowns += it },
            onNextEpisodeCardVisibleChanged = {},
            preloadedEpisodeProvider = { preloaded },
            isPlaybackEnded = true,
        )
        assertNotNull(eofJob)
        runCurrent()

        assertEquals(stream2.url, selectedUrl)
        assertFalse(true in searchingEvents)
        assertTrue(countdowns.none { it != null })

        // Pre-EOF threshold keeps the 3-2-1 countdown while still avoiding "Finding source...".
        val preEofSearching = mutableListOf<Boolean>()
        val preEofCountdowns = mutableListOf<Int?>()
        var preEofSelected: String? = null
        launchPlayerNextEpisodeAutoPlay(
            previousJob = null,
            nextEpisodeInfo = nextEpisodeInfo(2),
            allEpisodes = listOf(episodeMeta(1), ep2),
            parentMetaId = "tt1",
            parentMetaType = "series",
            contentType = "series",
            settings = settings,
            currentStreamBingeGroup = null,
            onDownloadedEpisodeSelected = { _, _ -> },
            onEpisodeStreamSelected = { item, _, _ -> preEofSelected = item.url },
            onManualSelectionRequired = {},
            onSearchingChanged = { preEofSearching += it },
            onSourceNameChanged = {},
            onCountdownChanged = { preEofCountdowns += it },
            onNextEpisodeCardVisibleChanged = {},
            preloadedEpisodeProvider = { preloaded },
            isPlaybackEnded = false,
        )
        advanceTimeBy(3_500L)
        runCurrent()

        assertEquals(stream2.url, preEofSelected)
        assertFalse(true in preEofSearching)
        assertEquals(listOf(3, 2, 1, null), preEofCountdowns.dropWhile { it == null })
    }

    private fun episodeMeta(episode: Int) = MetaVideo(
        id = "tt1:1:$episode",
        title = "Episode $episode",
        season = 1,
        episode = episode,
    )

    private fun episodeStream(episode: Int) = StreamItem(
        name = "1080p",
        url = "https://example.com/episode-$episode.mp4",
        addonName = "TestAddon",
        addonId = "test-addon",
    )

    private fun nextEpisodeInfo(episode: Int) = NextEpisodeInfo(
        videoId = "tt1:1:$episode",
        season = 1,
        episode = episode,
        title = "Episode $episode",
        thumbnail = null,
        overview = null,
        released = null,
        hasAired = true,
        isWatched = false,
        unairedMessage = null,
    )

    private fun runtime(controller: RecordingPreloadController = RecordingPreloadController()): PlayerScreenRuntime {
        val ep1 = episodeMeta(1)
        val ep2 = episodeMeta(2)
        return PlayerScreenRuntime(
            PlayerScreenArgs(
                profileId = 1,
                title = "Show",
                sourceUrl = "https://example.com/episode-1.mp4",
                sourceAudioUrl = null,
                sourceHeaders = emptyMap(),
                sourceResponseHeaders = emptyMap(),
                streamType = null,
                providerName = "TestAddon",
                streamTitle = "Episode 1",
                streamSubtitle = null,
                initialBingeGroup = null,
                pauseDescription = null,
                onBack = {},
                onOpenInExternalPlayer = null,
                onOpenExternalUrl = null,
                modifier = Modifier,
                logo = null,
                poster = null,
                background = null,
                seasonNumber = 1,
                episodeNumber = 1,
                episodeTitle = "Episode 1",
                episodeThumbnail = null,
                contentType = "series",
                videoId = ep1.id,
                parentMetaId = "tt1",
                parentMetaType = "series",
                providerAddonId = "test-addon",
                torrentInfoHash = null,
                torrentFileIdx = null,
                torrentFilename = null,
                torrentTrackers = emptyList(),
                initialPositionMs = 0L,
                initialProgressFraction = null,
            ),
        ).apply {
            this.scope = this@PlayerNextEpisodePreloadTest.scope
            playerMetaVideos = listOf(ep1, ep2)
            playerController = controller
            playerSettingsUiState = PlayerSettingsUiState(
                preloadNextEpisodeSources = true,
                nextEpisodeThresholdMode = NextEpisodeThresholdMode.PERCENTAGE,
                nextEpisodeThresholdPercent = 99f,
            )
            resetIdentityStateIfNeeded()
        }
    }

    private class RecordingPreloadController(
        private val preloadResult: Boolean = true,
    ) : PlayerEngineController {
        val preloadedRequests = mutableListOf<PreloadMediaRequest>()
        val clearedRequestKeys = mutableListOf<String?>()

        override fun preloadNextEpisode(request: PreloadMediaRequest, onReady: (Boolean) -> Unit) {
            preloadedRequests += request
            onReady(preloadResult)
        }

        override fun clearPreloadedNextEpisode(requestKey: String?) {
            clearedRequestKeys += requestKey
        }

        override fun getAudioTracks() = emptyList<AudioTrack>()
        override fun getSubtitleTracks() = emptyList<SubtitleTrack>()
        override fun setSubtitleUri(url: String) = Unit
        override fun selectSubtitleTrack(index: Int) = Unit
        override fun play() = Unit
        override fun pause() = Unit
        override fun seekTo(positionMs: Long) = Unit
        override fun seekBy(offsetMs: Long) = Unit
        override fun retry() = Unit
        override fun setPlaybackSpeed(speed: Float) = Unit
        override fun applyAudioLanguagePreferences(languages: List<String>) = Unit
        override fun selectAudioTrack(index: Int) = Unit
        override fun clearExternalSubtitle() = Unit
        override fun clearExternalSubtitleAndSelect(trackIndex: Int) = Unit
    }
}
