package com.nuvio.app.features.sift

import com.nuvio.app.features.sift.dubtitle.AutoDubtitle
import com.nuvio.app.features.sift.dubtitle.SiftShowKnowledge
import com.nuvio.app.features.streams.AddonStreamGroup
import com.nuvio.app.features.streams.StreamBadge
import com.nuvio.app.features.streams.StreamBehaviorHints
import com.nuvio.app.features.streams.StreamDebridCacheState
import com.nuvio.app.features.streams.StreamDebridCacheStatus
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamsUiState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SiftStreamSortFilterTest {

    private fun makeStream(
        name: String,
        description: String = "",
        addon: String = "Torrentio",
        sizeBytes: Long? = null,
        cached: Boolean = false,
        badges: List<String> = emptyList(),
    ): StreamItem = StreamItem(
        name = name,
        title = name,
        description = description,
        url = "https://example.com/${name.hashCode()}",
        addonName = addon,
        addonId = "addon:${addon.lowercase()}",
        behaviorHints = StreamBehaviorHints(videoSize = sizeBytes, filename = name),
        debridCacheStatus = if (cached) {
            StreamDebridCacheStatus(providerId = "rd", providerName = "RD", state = StreamDebridCacheState.CACHED)
        } else {
            null
        },
        badges = badges.map { StreamBadge(name = it) },
    )

    @Test
    fun aiCaptionsUsesNonDubtitleNameForMoviesAndTv() {
        val movieSub = AutoDubtitle.addonSubtitle(isAnime = false)
        assertEquals("AI Live Captions", movieSub.display)
        assertFalse(movieSub.display.contains("dubtitle", ignoreCase = true))
        assertEquals(AutoDubtitle.URL, movieSub.url)

        val animeSub = AutoDubtitle.addonSubtitle(isAnime = true)
        assertTrue(animeSub.display.contains("dubtitle", ignoreCase = true))
    }

    @Test
    fun titleGlossaryExtractsProperNounsForNonAnimeHotwords() {
        val terms = SiftShowKnowledge.extractTitleGlossaryTerms("Oppenheimer: The Dark Night (2023)")
        assertTrue("Oppenheimer" in terms)
        assertFalse("Dark" in terms)
        assertFalse("Night" in terms)
    }

    @Test
    fun parsesSizeFromBehaviorHintsAndText() {
        val fromHints = makeStream("Movie.1080p.mkv", sizeBytes = 4_500_000_000L)
        assertEquals(4_500_000_000L, SiftStreamOrdering.parseSizeBytes(fromHints))

        val fromText = makeStream("Movie.2160p.REMUX", description = "💾 54.5 GB · 4K DV")
        val parsed = SiftStreamOrdering.parseSizeBytes(fromText)
        assertTrue(parsed > 54L * 1_000_000_000L && parsed < 60L * 1_000_000_000L)
    }

    @Test
    fun sortBySizeDescAndSizeAscPutUnknownSizesLast() {
        val small = makeStream("Small.720p.mkv", description = "850 MB")
        val large = makeStream("Large.2160p.mkv", description = "18.5 GB")
        val unknown = makeStream("Unknown.1080p.mkv", description = "No size listed")
        val state = StreamsUiState(
            groups = listOf(AddonStreamGroup("addon:t", "Torrentio", streams = listOf(unknown, small, large))),
        )

        val desc = SiftStreamOrdering.applyToUiState(
            uiState = state,
            showKey = null,
            wantedTitle = "Movie",
            wantedSeason = null,
            wantedEpisode = null,
            preferDubSources = false,
            rememberLastUsed = false,
            sortMode = SiftStreamSort.SIZE_DESC,
        )
        assertEquals(listOf("Large.2160p.mkv", "Small.720p.mkv", "Unknown.1080p.mkv"), desc.groups.first().streams.map { it.name })

        val asc = SiftStreamOrdering.applyToUiState(
            uiState = state,
            showKey = null,
            wantedTitle = "Movie",
            wantedSeason = null,
            wantedEpisode = null,
            preferDubSources = false,
            rememberLastUsed = false,
            sortMode = SiftStreamSort.SIZE_ASC,
        )
        assertEquals(listOf("Small.720p.mkv", "Large.2160p.mkv", "Unknown.1080p.mkv"), asc.groups.first().streams.map { it.name })
    }

    @Test
    fun sortByMostBadgesCountsFusionBadgesAndIgnoresLastUsed() {
        val few = makeStream("Few.1080p.mkv", badges = listOf("LAST USED", "1080p"))
        val many = makeStream("Many.4K.mkv", badges = listOf("4K", "DV", "Atmos", "REMUX", "Dual Audio"))
        val mid = makeStream("Mid.1080p.mkv", badges = listOf("1080p", "HDR", "Cached"))
        val state = StreamsUiState(
            groups = listOf(AddonStreamGroup("addon:t", "Torrentio", streams = listOf(few, mid, many))),
        )

        val sorted = SiftStreamOrdering.applyToUiState(
            uiState = state,
            showKey = null,
            wantedTitle = "Movie",
            wantedSeason = null,
            wantedEpisode = null,
            preferDubSources = false,
            rememberLastUsed = false,
            sortMode = SiftStreamSort.MOST_BADGES,
        )
        assertEquals(listOf("Many.4K.mkv", "Mid.1080p.mkv", "Few.1080p.mkv"), sorted.groups.first().streams.map { it.name })
    }

    @Test
    fun multiBadgeFilterUsesStrictAndLogic() {
        val both = makeStream("Show.2160p.DV.Dual.Audio.mkv", cached = true, badges = listOf("4K", "DV", "Dual Audio"))
        val only4k = makeStream("Show.2160p.DV.mkv", cached = true, badges = listOf("4K", "DV"))
        val onlyDual = makeStream("Show.1080p.Dual.Audio.mkv", cached = false, badges = listOf("1080p", "Dual Audio"))
        val state = StreamsUiState(
            groups = listOf(AddonStreamGroup("addon:t", "Torrentio", streams = listOf(only4k, onlyDual, both))),
        )

        val filtered = SiftStreamOrdering.applyToUiState(
            uiState = state,
            showKey = null,
            wantedTitle = "Show",
            wantedSeason = null,
            wantedEpisode = null,
            preferDubSources = false,
            rememberLastUsed = false,
            selectedBadges = setOf("4k", "dual audio", "cached"),
        )
        assertEquals(listOf("Show.2160p.DV.Dual.Audio.mkv"), filtered.groups.first().streams.map { it.name })
    }
}
