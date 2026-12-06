@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.nuvio.app.features.player

import android.app.Application
import androidx.media3.common.MediaItem
import com.nuvio.app.features.streams.StreamSubtitle
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PlaybackSourceConfigRegistryTest {

    @Test
    fun registerLooksUpByUrlMediaIdAndFallbackUri() {
        val registry = PlaybackSourceConfigRegistry()
        val url = "https://cdn.example.com/ep2.mkv"
        val config = PlaybackSourceConfig(
            sourceUrl = url,
            requestHeaders = mapOf("Authorization" to "Bearer secret"),
            externalSubtitles = listOf(
                StreamSubtitle(url = "https://cdn.example.com/ep2.srt", language = "en", name = "English"),
            ),
            isPreloadOnly = true,
        )
        registry.register(config)
        assertEquals(config, registry.get(url))

        val byMediaId = MediaItem.Builder()
            .setUri("https://other.example.com/ignored.mkv")
            .setMediaId(url)
            .build()
        assertEquals(config, registry.getForMediaItem(byMediaId))

        val byUriOnly = MediaItem.Builder()
            .setUri(url)
            .build()
        assertEquals(config, registry.getForMediaItem(byUriOnly))
    }

    @Test
    fun blankUrlIsIgnored() {
        val registry = PlaybackSourceConfigRegistry()
        registry.register(PlaybackSourceConfig(sourceUrl = "  "))
        assertNull(registry.get("  "))
        assertNull(registry.get(""))
    }

    @Test
    fun removeIfUnusedAndRetainOnlyProtectActiveAndPendingUrls() {
        val registry = PlaybackSourceConfigRegistry()
        val ep1 = "https://cdn.example.com/ep1.mkv"
        val ep2 = "https://cdn.example.com/ep2.mkv"
        val ep3 = "https://cdn.example.com/ep3.mkv"

        registry.register(PlaybackSourceConfig(sourceUrl = ep1))
        registry.register(PlaybackSourceConfig(sourceUrl = ep2, isPreloadOnly = true))
        registry.register(PlaybackSourceConfig(sourceUrl = ep3, isPreloadOnly = true))

        // Active URL is protected from accidental eviction.
        registry.removeIfUnused(ep1, activeUrl = ep1)
        assertNotNull(registry.get(ep1))

        // Inactive URL is removed cleanly.
        registry.removeIfUnused(ep3, activeUrl = ep1)
        assertNull(registry.get(ep3))

        // Retaining only ep2 drops ep1 after transition completes.
        registry.retainOnly(setOf(ep2))
        assertNull(registry.get(ep1))
        assertNotNull(registry.get(ep2))
    }

    @Test
    fun preloadCoordinatorHandlesUnattachedManagerSafely() {
        val registry = PlaybackSourceConfigRegistry()
        val coordinator = ExoPreloadCoordinator(registry)
        val callbackResults = mutableListOf<Boolean>()

        coordinator.startPreload(
            request = PreloadMediaRequest(
                requestKey = "req-1",
                sourceUrl = "https://cdn.example.com/ep2.mkv",
            ),
            onReady = { callbackResults += it },
        )

        assertEquals(listOf(false), callbackResults)
        assertNull(coordinator.consumeIfMatches("https://cdn.example.com/ep2.mkv"))
        registry.register(PlaybackSourceConfig(sourceUrl = "https://cdn.example.com/ep2.mkv"))
        coordinator.onActiveSourceReplaced("https://cdn.example.com/ep1.mkv")
        assertNull(registry.get("https://cdn.example.com/ep2.mkv"))

        // Rejects preloading the currently playing active source URL so its config is never downgraded.
        registry.register(PlaybackSourceConfig(sourceUrl = "https://cdn.example.com/ep1.mkv", isPreloadOnly = false))
        val sameUrlResults = mutableListOf<Boolean>()
        coordinator.startPreload(
            request = PreloadMediaRequest(
                requestKey = "req-same",
                sourceUrl = "https://cdn.example.com/ep1.mkv",
            ),
            onReady = { sameUrlResults += it },
        )
        assertEquals(listOf(false), sameUrlResults)
        assertFalse(assertNotNull(registry.get("https://cdn.example.com/ep1.mkv")).isPreloadOnly)
    }
}
