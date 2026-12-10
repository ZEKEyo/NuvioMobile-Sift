package com.nuvio.app.features.sift

import com.nuvio.app.features.streams.AddonStreamGroup
import com.nuvio.app.features.streams.StreamBehaviorHints
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamsUiState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LastUsedAndEpisodeMatcherTest {
    @Test
    fun lastUsedMatcherMatchesNextEpisodeFromSameReleaseGroup() {
        val ep11 = "[Judas] Naruto - 011 [1080p][HEVC x265 10bit][Dual-Audio].mkv"
        val ep12 = "[Judas] Naruto - 012 [1080p][HEVC x265 10bit][Dual-Audio].mkv"
        val other = "[SubsPlease] Naruto - 012 (720p) [x264].mkv"

        val sameScore = LastUsedMatcher.score("Torrentio", ep11, "Torrentio", ep12)
        val diffScore = LastUsedMatcher.score("Torrentio", ep11, "Comet", other)
        assertTrue(sameScore >= LastUsedMatcher.SAME, "Expected >= ${LastUsedMatcher.SAME}, got $sameScore")
        assertTrue(diffScore < LastUsedMatcher.SAME, "Expected < ${LastUsedMatcher.SAME}, got $diffScore")

        assertEquals("tt0409591", LastUsedMatcher.showKey("tt0409591:1:12"))
        assertEquals("kitsu:6448", LastUsedMatcher.showKey("kitsu:6448:12"))
    }

    @Test
    fun sourceEpisodeMatcherDistinguishesSequelsBatchesAndEpisodes() {
        assertEquals(
            SourceEpisodeMatcher.MISMATCH,
            SourceEpisodeMatcher.match("Naruto Shippuden S01E12 Dual Audio", "Naruto", 1, 12),
        )
        assertEquals(
            SourceEpisodeMatcher.MATCH,
            SourceEpisodeMatcher.match("[Judas] Naruto - 012 [1080p][Dual Audio]", "Naruto", 1, 12),
        )
        assertEquals(
            SourceEpisodeMatcher.MISMATCH,
            SourceEpisodeMatcher.match("[Judas] Naruto - 013 [1080p][Dual Audio]", "Naruto", 1, 12),
        )
        assertEquals(
            SourceEpisodeMatcher.UNKNOWN,
            SourceEpisodeMatcher.match("Naruto Complete 001-220 Dual Audio 1080p", "Naruto", 1, 12),
        )
        assertEquals(
            SourceEpisodeMatcher.MISMATCH,
            SourceEpisodeMatcher.match("Naruto S02 Complete Dual Audio", "Naruto", 1, 12),
        )
    }

    @Test
    fun streamOrderingFloatsDubSourcesAndLastUsedWithoutFloatingMismatches() {
        val rawSub = StreamItem(
            name = "Torrentio 1080p",
            title = "[SubsPlease] Naruto - 012 (1080p).mkv",
            addonName = "Torrentio",
            addonId = "addon:torrentio",
            url = "https://example.com/1",
        )
        val wrongSequelDub = StreamItem(
            name = "Torrentio 1080p",
            title = "Naruto Shippuden - 012 Dual Audio Hulu WEB-DL.mkv",
            addonName = "Torrentio",
            addonId = "addon:torrentio",
            url = "https://example.com/2",
        )
        val captionedDub = StreamItem(
            name = "Torrentio 1080p",
            title = "[Judas] Naruto - 012 [1080p][Dual Audio][Eng Subs] Hulu WEB-DL.mkv",
            addonName = "Torrentio",
            addonId = "addon:torrentio",
            url = "https://example.com/3",
            behaviorHints = StreamBehaviorHints(filename = "Naruto - 012 Dual Audio Hulu WEB-DL.mkv"),
        )

        val state = StreamsUiState(
            groups = listOf(
                AddonStreamGroup(
                    addonName = "Torrentio",
                    addonId = "addon:torrentio",
                    streams = listOf(rawSub, wrongSequelDub, captionedDub),
                ),
            ),
        )

        val ordered = SiftStreamOrdering.applyToUiState(
            uiState = state,
            showKey = null,
            wantedTitle = "Naruto",
            wantedSeason = 1,
            wantedEpisode = 12,
            preferDubSources = true,
            rememberLastUsed = false,
        )
        val result = ordered.groups.first().streams
        assertEquals("https://example.com/3", result[0].url)
        assertEquals("https://example.com/1", result[1].url)
        assertEquals("https://example.com/2", result[2].url)
    }
}
