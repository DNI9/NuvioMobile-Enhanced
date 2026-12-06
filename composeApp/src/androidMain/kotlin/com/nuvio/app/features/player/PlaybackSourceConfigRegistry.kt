@file:OptIn(UnstableApi::class)

package com.nuvio.app.features.player

import android.content.Context
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.preload.DefaultPreloadManager
import androidx.media3.exoplayer.source.preload.PreloadException
import androidx.media3.exoplayer.source.preload.PreloadManagerListener
import androidx.media3.exoplayer.source.preload.TargetPreloadStatusControl
import androidx.media3.exoplayer.upstream.CmcdConfiguration
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import com.nuvio.app.features.audiosync.AudioSyncFallback
import com.nuvio.app.features.audiosync.AudioSyncSettings
import com.nuvio.app.features.audiosync.AudioSyncTaps
import com.nuvio.app.features.autosync.AutoSyncExtractorsFactory
import com.nuvio.app.features.autosync.AutoSyncPreferencesRepository
import com.nuvio.app.features.player.aiostreams.AiostreamsAssEngine
import com.nuvio.app.features.streams.StreamSubtitle
import com.nuvio.app.features.streams.normalizeStreamType
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal data class PlaybackSourceConfig(
    val sourceUrl: String,
    val sourceAudioUrl: String? = null,
    val requestHeaders: Map<String, String> = emptyMap(),
    val responseHeaders: Map<String, String> = emptyMap(),
    val clearKeys: String? = null,
    val externalSubtitles: List<StreamSubtitle> = emptyList(),
    val streamType: String? = null,
    val useYoutubeChunkedPlayback: Boolean = false,
    val liveStream: Boolean = false,
    val isPreloadOnly: Boolean = false,
)

/**
 * Thread-safe per-URL playback configuration registry so a single reused ExoPlayer and
 * DefaultPreloadManager can resolve item-specific HTTP headers, response overrides,
 * ClearKey/DRM handlers, external subtitles, and caching flags concurrently.
 */
internal class PlaybackSourceConfigRegistry {
    private val configsByUrl = ConcurrentHashMap<String, PlaybackSourceConfig>()

    fun register(config: PlaybackSourceConfig) {
        if (config.sourceUrl.isBlank()) return
        configsByUrl[config.sourceUrl] = config
    }

    fun get(sourceUrl: String): PlaybackSourceConfig? = configsByUrl[sourceUrl]

    fun getForMediaItem(mediaItem: MediaItem): PlaybackSourceConfig? {
        val mediaIdKey = mediaItem.mediaId.takeIf { it.isNotBlank() }
        if (mediaIdKey != null) {
            configsByUrl[mediaIdKey]?.let { return it }
        }
        val uriKey = mediaItem.localConfiguration?.uri?.toString().orEmpty()
        return if (uriKey.isNotBlank()) configsByUrl[uriKey] else null
    }

    fun removeIfUnused(sourceUrl: String, activeUrl: String?) {
        if (sourceUrl != activeUrl) {
            configsByUrl.remove(sourceUrl)
        }
    }

    fun retainOnly(urls: Set<String>) {
        configsByUrl.keys.retainAll(urls)
    }

    fun clear() {
        configsByUrl.clear()
    }
}

internal fun createConfiguredExtractorsFactory(
    context: Context,
    sourceUrl: String,
    liveStream: Boolean,
    isPreloadOnly: Boolean,
    aiostreamsAss: AiostreamsAssEngine?,
    assExtractorDecorator: ((ExtractorsFactory) -> ExtractorsFactory)? = null,
): ExtractorsFactory = DefaultExtractorsFactory()
    .setTsExtractorFlags(
        DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS or liveTsExtractorFlags(liveStream),
    )
    .setTsExtractorTimestampSearchBytes(1500 * TsExtractor.TS_PACKET_SIZE)
    .let { factory ->
        if (isPreloadOnly) return@let factory
        AutoSyncPreferencesRepository.ensureLoaded()
        if (AutoSyncPreferencesRepository.preferredSubtitleAutoSyncOnStart.value) {
            AudioSyncFallback.initialize(context)
            val audioDelegate = if (AudioSyncSettings.fallbackEnabled.value) {
                AudioSyncTaps.wrapExtractors(factory, sourceUrl)
            } else {
                factory
            }
            AutoSyncExtractorsFactory(audioDelegate, sourceUrl)
        } else {
            factory
        }
    }
    .let { factory -> aiostreamsAss?.extractors(factory) ?: factory }
    .let { factory -> assExtractorDecorator?.invoke(factory) ?: factory }

internal fun createConfiguredDataSourceFactory(
    context: Context,
    config: PlaybackSourceConfig,
    playerSettings: PlayerSettingsUiState,
    networkBytesRead: AtomicLong,
): DataSource.Factory {
    val sanitizedRequestHeaders = sanitizePlaybackHeaders(config.requestHeaders)
    val sanitizedResponseHeaders = sanitizePlaybackResponseHeaders(config.responseHeaders)
    val normalizedStreamType = normalizeStreamType(config.streamType)
    val loopbackSource = isLoopbackPlaybackSource(config.sourceUrl)

    val bufferedUrls = if (config.liveStream || config.useYoutubeChunkedPlayback || loopbackSource) {
        emptySet()
    } else {
        listOfNotNull(config.sourceUrl, config.sourceAudioUrl?.takeIf { it.isNotBlank() })
            .filter {
                isProgressivePlaybackSource(it, sanitizedResponseHeaders, normalizedStreamType)
            }
            .toSet()
    }

    return PlatformPlaybackDataSourceFactory.create(
        context = context,
        defaultRequestHeaders = sanitizedRequestHeaders,
        defaultResponseHeaders = sanitizedResponseHeaders,
        useYoutubeChunkedPlayback = config.useYoutubeChunkedPlayback,
        useLongReadTimeout = loopbackSource,
        externalSubtitles = config.externalSubtitles,
    ).let { factory ->
        val hls = playbackMediaItemFromUrl(
            url = config.sourceUrl,
            responseHeaders = sanitizedResponseHeaders,
            streamType = normalizedStreamType,
        ).localConfiguration?.mimeType == MimeTypes.APPLICATION_M3U8
        if (hls) HlsParameterSetInitDataSource.Factory(factory) else factory
    }.withPlaybackBuffering(
        context = context,
        settings = playerSettings,
        bufferedUrls = bufferedUrls,
        allowNativeReadAhead = !config.isPreloadOnly,
    ).countingNetworkBytes(networkBytesRead)
}

internal fun createConfiguredDrmSessionManagerProvider(
    config: PlaybackSourceConfig,
): DrmSessionManagerProvider? {
    val sanitizedRequestHeaders = sanitizePlaybackHeaders(config.requestHeaders)
    val playbackDrm = PlaybackDrmRegistry.forUrl(config.sourceUrl)
    return playbackDrm?.exoDrmSessionManagerProvider(sanitizedRequestHeaders)
        ?: config.clearKeys?.takeIf { it.isNotBlank() }?.let { keys ->
            Log.i("NuvioPlayer", "DRM: ClearKey with ${keys.count { it == ',' } + 1} key(s)")
            DrmSessionManagerProvider { ClearKeyDrmSessionManager(keys) }
        }
}

/**
 * MediaSource.Factory that looks up per-item configuration from [configRegistry] when
 * ExoPlayer or DefaultPreloadManager instantiates a MediaSource.
 */
internal class RoutingMediaSourceFactory(
    private val context: Context,
    private val playerSettings: PlayerSettingsUiState,
    private val configRegistry: PlaybackSourceConfigRegistry,
    private val networkBytesRead: AtomicLong,
    private val fallbackConfigProvider: () -> PlaybackSourceConfig,
    private val aiostreamsAss: AiostreamsAssEngine? = null,
    private val assExtractorDecorator: ((ExtractorsFactory) -> ExtractorsFactory)? = null,
    private var defaultSubtitleParserFactory: SubtitleParser.Factory? = null,
) : MediaSource.Factory {
    private var cmcdConfigurationFactory: CmcdConfiguration.Factory? = null
    private var customDrmProvider: DrmSessionManagerProvider? = null
    private var loadErrorHandlingPolicy: LoadErrorHandlingPolicy? = null
    private val baseSupportedTypes: IntArray by lazy {
        DefaultMediaSourceFactory(context).supportedTypes
    }

    override fun setCmcdConfigurationFactory(cmcdConfigurationFactory: CmcdConfiguration.Factory): MediaSource.Factory =
        apply { this.cmcdConfigurationFactory = cmcdConfigurationFactory }

    override fun setDrmSessionManagerProvider(drmSessionManagerProvider: DrmSessionManagerProvider): MediaSource.Factory =
        apply { this.customDrmProvider = drmSessionManagerProvider }

    override fun setLoadErrorHandlingPolicy(loadErrorHandlingPolicy: LoadErrorHandlingPolicy): MediaSource.Factory =
        apply { this.loadErrorHandlingPolicy = loadErrorHandlingPolicy }

    override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): MediaSource.Factory =
        apply { this.defaultSubtitleParserFactory = subtitleParserFactory }

    override fun getSupportedTypes(): IntArray = baseSupportedTypes

    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        val itemUri = mediaItem.localConfiguration?.uri?.toString().orEmpty()
        val mediaId = mediaItem.mediaId
        val fallback = fallbackConfigProvider().takeIf { cfg ->
            cfg.sourceUrl == mediaId ||
                (itemUri.isNotBlank() && (cfg.sourceUrl == itemUri || cfg.sourceAudioUrl == itemUri))
        }
        val config = configRegistry.getForMediaItem(mediaItem)
            ?: fallback
            ?: PlaybackSourceConfig(sourceUrl = itemUri.ifBlank { mediaId }, isPreloadOnly = true)
        val dataSourceFactory = createConfiguredDataSourceFactory(
            context = context,
            config = config,
            playerSettings = playerSettings,
            networkBytesRead = networkBytesRead,
        )
        val extractorsFactory = createConfiguredExtractorsFactory(
            context = context,
            sourceUrl = config.sourceUrl,
            liveStream = config.liveStream,
            isPreloadOnly = config.isPreloadOnly,
            aiostreamsAss = aiostreamsAss,
            assExtractorDecorator = assExtractorDecorator,
        )
        val factory = DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)
        (aiostreamsAss?.scripts() ?: defaultSubtitleParserFactory)?.let(factory::setSubtitleParserFactory)
        (createConfiguredDrmSessionManagerProvider(config) ?: customDrmProvider)?.let(factory::setDrmSessionManagerProvider)
        cmcdConfigurationFactory?.let(factory::setCmcdConfigurationFactory)
        loadErrorHandlingPolicy?.let(factory::setLoadErrorHandlingPolicy)
        return factory.createMediaSource(mediaItem)
    }
}

/**
 * Coordinates Media3 [DefaultPreloadManager] lifecycle alongside a reused [ExoPlayer] instance so
 * next-episode PreloadMediaSources stay isolated per URL, hand off seamlessly on switch, and are
 * never released while still actively playing.
 */
internal class ExoPreloadCoordinator(
    private val configRegistry: PlaybackSourceConfigRegistry,
) : TargetPreloadStatusControl<Int, DefaultPreloadManager.PreloadStatus>, PreloadManagerListener {
    data class Entry(
        val requestKey: String,
        val sourceUrl: String,
        val mediaItem: MediaItem,
        val rankingIndex: Int,
        val startPositionMs: Long,
        private val callback: (Boolean) -> Unit,
    ) {
        private val notified = AtomicBoolean(false)

        fun notifyOnce(ready: Boolean) {
            if (notified.compareAndSet(false, true)) {
                callback(ready)
            }
        }
    }

    private var preloadManager: DefaultPreloadManager? = null
    private var nextRankingIndex = 1
    @Volatile
    private var pendingEntry: Entry? = null
    private var activePlayingItem: MediaItem? = null
    private var lastRetireableItem: MediaItem? = null
    @Volatile
    private var currentActiveSourceUrl: String? = null
    private val released = AtomicBoolean(false)

    fun attach(manager: DefaultPreloadManager) {
        preloadManager = manager
        manager.addListener(this)
    }

    override fun getTargetPreloadStatus(rankingData: Int): DefaultPreloadManager.PreloadStatus? {
        val pending = pendingEntry ?: return null
        return if (rankingData == pending.rankingIndex) {
            DefaultPreloadManager.PreloadStatus.specifiedRangeLoaded(
                pending.startPositionMs.coerceAtLeast(0L),
                PRELOAD_RANGE_DURATION_MS,
            )
        } else {
            null
        }
    }

    override fun onCompleted(mediaItem: MediaItem) {
        val pending = pendingEntry ?: return
        if (pending.mediaItem == mediaItem || pending.mediaItem.mediaId == mediaItem.mediaId) {
            pending.notifyOnce(true)
        }
    }

    override fun onError(exception: PreloadException) {
        val failedItem = exception.mediaItem
        val pending = pendingEntry
        if (pending != null && (pending.mediaItem == failedItem || pending.mediaItem.mediaId == failedItem.mediaId)) {
            pendingEntry = null
            pending.notifyOnce(false)
            preloadManager?.remove(failedItem)
            configRegistry.removeIfUnused(pending.sourceUrl, activeUrl = currentActiveSourceUrl)
        } else {
            preloadManager?.remove(failedItem)
        }
    }

    fun startPreload(
        request: PreloadMediaRequest,
        onReady: (Boolean) -> Unit,
    ) {
        if (released.get() || request.sourceUrl.isBlank() || request.sourceUrl == currentActiveSourceUrl) {
            onReady(false)
            return
        }
        val manager = preloadManager ?: run {
            onReady(false)
            return
        }
        clearPending(requestKey = null)

        val responseHeaders = sanitizePlaybackResponseHeaders(request.sourceResponseHeaders)
        val normalizedType = normalizeStreamType(request.streamType)
        val mediaItem = playbackMediaItemFromUrl(
            url = request.sourceUrl,
            responseHeaders = responseHeaders,
            streamType = normalizedType,
        ).buildUpon()
            .setMediaId(request.sourceUrl)
            .apply {
                val subConfigs = startupSubtitleConfigurations(request.externalSubtitles)
                if (subConfigs.isNotEmpty()) setSubtitleConfigurations(subConfigs)
            }
            .build()

        configRegistry.register(
            PlaybackSourceConfig(
                sourceUrl = request.sourceUrl,
                sourceAudioUrl = request.sourceAudioUrl,
                requestHeaders = sanitizePlaybackHeaders(request.sourceHeaders),
                responseHeaders = responseHeaders,
                clearKeys = request.clearKeys,
                externalSubtitles = request.externalSubtitles,
                streamType = request.streamType,
                useYoutubeChunkedPlayback = false,
                liveStream = false,
                isPreloadOnly = true,
            ),
        )

        val rankingIndex = nextRankingIndex++
        val entry = Entry(
            requestKey = request.requestKey,
            sourceUrl = request.sourceUrl,
            mediaItem = mediaItem,
            rankingIndex = rankingIndex,
            startPositionMs = request.startPositionMs.coerceAtLeast(0L),
            callback = onReady,
        )
        pendingEntry = entry
        manager.setCurrentPlayingIndex(rankingIndex - 1)
        manager.add(mediaItem, rankingIndex)
        manager.invalidate()
    }

    fun consumeIfMatches(sourceUrl: String): MediaSource? {
        if (released.get()) return null
        val manager = preloadManager ?: return null
        val pending = pendingEntry ?: return null
        if (pending.sourceUrl != sourceUrl) return null
        val preloadedSource = manager.getMediaSource(pending.mediaItem) ?: return null
        pendingEntry = null
        lastRetireableItem = activePlayingItem
        activePlayingItem = pending.mediaItem
        return preloadedSource
    }

    fun onActiveSourceReplaced(activeSourceUrl: String) {
        currentActiveSourceUrl = activeSourceUrl
        val manager = preloadManager
        if (manager != null) {
            lastRetireableItem?.let { oldItem ->
                if (oldItem.mediaId != activePlayingItem?.mediaId) {
                    manager.remove(oldItem)
                }
            }
            lastRetireableItem = null
            activePlayingItem?.takeIf { it.mediaId != activeSourceUrl }?.let { finished ->
                manager.remove(finished)
                activePlayingItem = null
            }
        }
        val keepUrls = buildSet {
            add(activeSourceUrl)
            pendingEntry?.sourceUrl?.let(::add)
        }
        configRegistry.retainOnly(keepUrls)
    }

    fun clearPending(requestKey: String?) {
        val manager = preloadManager ?: return
        val pending = pendingEntry ?: return
        if (requestKey != null && pending.requestKey != requestKey) return
        pendingEntry = null
        pending.notifyOnce(false)
        manager.remove(pending.mediaItem)
        configRegistry.removeIfUnused(pending.sourceUrl, activeUrl = currentActiveSourceUrl)
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        pendingEntry?.notifyOnce(false)
        pendingEntry = null
        activePlayingItem = null
        lastRetireableItem = null
        preloadManager?.clearListeners()
        preloadManager?.release()
        preloadManager = null
    }

    companion object {
        private const val PRELOAD_RANGE_DURATION_MS = 5_000L
    }
}
