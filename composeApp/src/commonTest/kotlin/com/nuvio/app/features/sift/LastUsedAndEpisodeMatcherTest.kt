package com.nuvio.app.features.sift

import com.nuvio.app.features.streams.AddonStreamGroup
import com.nuvio.app.features.streams.StreamBehaviorHints
import com.nuvio.app.features.streams.StreamDebridCacheState
import com.nuvio.app.features.streams.StreamDebridCacheStatus
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamsUiState
import com.nuvio.app.features.usenet.isLabelBadge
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

    @Test
    fun foreignNonEnglishDubsSinkAndBestQualityFloatsRightUnderEnglishDubs() {
        val spanishDub = StreamItem(
            name = "Torrentio 1080p",
            title = "Naruto - 012 [Spanish Latino Dub] 1080p.mkv",
            addonName = "Torrentio",
            addonId = "addon:torrentio",
            url = "https://example.com/es",
        )
        val frenchDub = StreamItem(
            name = "Torrentio 1080p",
            title = "Naruto - 012 [VF French Dub] 1080p.mkv",
            addonName = "Torrentio",
            addonId = "addon:torrentio",
            url = "https://example.com/fr",
        )
        val lowResRegular = StreamItem(
            name = "Torrentio 480p",
            title = "Naruto - 012 480p HDTV.mkv",
            addonName = "Torrentio",
            addonId = "addon:torrentio",
            url = "https://example.com/480",
        )
        val highResRegular = StreamItem(
            name = "Torrentio 4K",
            title = "Naruto - 012 2160p BluRay Remux HDR.mkv",
            addonName = "Torrentio",
            addonId = "addon:torrentio",
            url = "https://example.com/4k",
            debridCacheStatus = StreamDebridCacheStatus("rd", "RD", StreamDebridCacheState.CACHED),
        )
        val engDualAudio = StreamItem(
            name = "Torrentio 1080p",
            title = "[Judas] Naruto - 012 [1080p][Dual Audio].mkv",
            addonName = "Torrentio",
            addonId = "addon:torrentio",
            url = "https://example.com/dual",
        )

        val state = StreamsUiState(
            groups = listOf(
                AddonStreamGroup(
                    addonName = "Torrentio",
                    addonId = "addon:torrentio",
                    streams = listOf(spanishDub, lowResRegular, frenchDub, highResRegular, engDualAudio),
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
        ).groups.first().streams

        assertEquals("https://example.com/dual", ordered[0].url) // English Dual Audio first
        assertEquals("https://example.com/4k", ordered[1].url) // Best quality regular right underneath
        assertEquals("https://example.com/480", ordered[2].url) // Lower quality regular next
        assertTrue(ordered[3].url in setOf("https://example.com/es", "https://example.com/fr")) // Foreign dubs sunk
        assertTrue(ordered[4].url in setOf("https://example.com/es", "https://example.com/fr"))
    }

    @Test
    fun lastUsedBadgeIsRenderableLabelBadgeAndMatchesByBingeGroup() {
        val store = HashMap<String, String>()
        SiftPreferencesRepository.installPersistence(
            load = { null },
            save = { _, _ -> },
            loadString = { store[it] },
            saveString = { k, v -> store[k] = v },
        )
        SiftPreferencesRepository.ensureLoaded()
        SiftPreferencesRepository.setLastUsed(true)

        SiftLastUsed.rememberSource(
            showKey = "tt0409591",
            addon = "Torrentio",
            text = "Naruto S01E11 1080p",
            bingeGroup = "torrentio|judas|1080p",
        )

        val other = StreamItem(
            name = "Comet 4K",
            title = "Naruto S01E12 2160p Dual Audio.mkv",
            addonName = "Comet",
            addonId = "addon:comet",
            url = "https://example.com/other",
        )
        val matchingNextEp = StreamItem(
            name = "Torrentio 1080p",
            title = "Naruto S01E12 1080p.mkv",
            addonName = "Torrentio",
            addonId = "addon:torrentio",
            url = "https://example.com/ep12",
            behaviorHints = StreamBehaviorHints(bingeGroup = "torrentio|judas|1080p"),
        )

        val ordered = SiftStreamOrdering.applyToUiState(
            uiState = StreamsUiState(
                groups = listOf(
                    AddonStreamGroup("Comet", "addon:comet", listOf(other)),
                    AddonStreamGroup("Torrentio", "addon:torrentio", listOf(matchingNextEp)),
                ),
            ),
            showKey = "tt0409591",
            wantedTitle = "Naruto",
            wantedSeason = 1,
            wantedEpisode = 12,
            preferDubSources = true,
            rememberLastUsed = true,
        )

        val topStream = ordered.groups.first().streams.first()
        assertEquals("https://example.com/ep12", topStream.url)
        val badge = topStream.badges.firstOrNull { it.name.equals("LAST USED", ignoreCase = true) }
        assertTrue(badge != null, "Expected LAST USED badge on floated stream")
        assertTrue(badge.isLabelBadge(), "Expected LAST USED badge to pass StreamBadge.isLabelBadge() so StreamCard renders it")
    }
}
