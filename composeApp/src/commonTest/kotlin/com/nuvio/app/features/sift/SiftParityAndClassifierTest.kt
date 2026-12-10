package com.nuvio.app.features.sift

import com.nuvio.app.features.player.AddonSubtitle
import com.nuvio.app.features.player.buildSubtitleLanguageItems
import com.nuvio.app.features.player.isPresumedIncorrectEpisode
import com.nuvio.app.features.player.isSiftSubtitle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SiftParityAndClassifierTest {

    @Test
    fun wolfOfWallStreetIsNotClassifiedAsAnime() {
        assertFalse(
            SiftContentClassifier.isAnime(
                contentType = "movie",
                videoId = "tt0993846",
                parentMetaId = "tt0993846",
                genres = listOf("Biography", "Comedy", "Crime", "Drama"),
                streamText = "The.Wolf.of.Wall.Street.2013.2160p.UHD.BluRay.REMUX.TrueHD.Atmos.7.1",
                audioLanguages = listOf("en"),
            ),
        )
    }

    @Test
    fun narutoCinemetaWithJapaneseAudioOrDualAudioIsClassifiedAsAnime() {
        assertTrue(
            SiftContentClassifier.isAnime(
                contentType = "series",
                videoId = "tt0409591:1:48",
                parentMetaId = "tt0409591",
                genres = listOf("Animation", "Action", "Adventure"),
                streamText = "[Judas] Naruto - 048 [1080p][Dual Audio]",
                audioLanguages = listOf("ja", "en"),
            ),
        )
        assertTrue(
            SiftContentClassifier.isAnime(
                contentType = "series",
                videoId = "tt0409591:1:48",
                parentMetaId = "tt0409591",
                genres = emptyList(),
                streamText = "Naruto.048.1080p.WEB-DL",
                audioLanguages = listOf("jpn", "eng"),
            ),
        )
        assertTrue(
            SiftContentClassifier.isAnime(
                contentType = "series",
                videoId = "kitsu:11:48",
                parentMetaId = "kitsu:11",
            ),
        )
    }

    @Test
    fun animeProfanityDisableAndDubtitleAnimeOnlyWorkIndependently() {
        val snap = SiftSettingsSnapshot(
            removeProfanity = true,
            muteSwears = true,
            disableProfanityForAnime = true,
            dubtitles = true,
            dubtitlesAnimeOnly = true,
        )
        // Live action movie: profanity filter ON, dubtitles OFF
        assertTrue(snap.effectiveRemoveProfanity(isAnime = false))
        assertTrue(snap.effectiveMuteProfanity(isAnime = false))
        assertFalse(snap.effectiveDubtitles(isAnime = false))

        // Anime: profanity filter OFF, dubtitles ON
        assertFalse(snap.effectiveRemoveProfanity(isAnime = true))
        assertFalse(snap.effectiveMuteProfanity(isAnime = true))
        assertTrue(snap.effectiveDubtitles(isAnime = true))
    }

    @Test
    fun filtersWrongEpisodeNarutoSeason8Ep200WhenPlayingEp48() {
        val wrong = AddonSubtitle(
            id = "sub-1",
            url = "https://example.com/Naruto.S08E200.en.srt",
            language = "en",
            display = "Naruto Season 8 Episode 200",
            title = "Naruto S08E200",
            addonName = "OpenSubtitles",
        )
        val right = AddonSubtitle(
            id = "sub-2",
            url = "https://example.com/Naruto.S01E48.en.srt",
            language = "en",
            display = "Naruto S01E48",
            title = "Naruto S01E48",
            addonName = "OpenSubtitles",
        )
        val generic = AddonSubtitle(
            id = "sub-3",
            url = "https://example.com/subtitles/991827/download",
            language = "en",
            display = "English",
            title = "English",
            addonName = "SubDL",
        )
        val sift = AddonSubtitle(
            id = "sift-48",
            url = "https://sift-nuvio.example/sub.srt",
            language = "en",
            display = "English",
            addonName = "Sift",
        )

        assertTrue(wrong.isPresumedIncorrectEpisode("Naruto", 1, 48))
        assertFalse(right.isPresumedIncorrectEpisode("Naruto", 1, 48))
        assertFalse(generic.isPresumedIncorrectEpisode("Naruto", 1, 48))
        assertFalse(sift.isPresumedIncorrectEpisode("Naruto", 1, 48))
        assertTrue(sift.isSiftSubtitle())
    }

    @Test
    fun languageItemTracksShownVsTotalWithPerAddonCap() {
        val subs = (1..10).map { i ->
            AddonSubtitle(
                id = "os-$i",
                url = "https://example.com/$i.srt",
                language = "en",
                display = "English #$i",
                addonName = "OpenSubtitles",
            )
        }
        val items = buildSubtitleLanguageItems(
            subtitleTracks = emptyList(),
            addonSubtitles = subs,
            preferredLanguages = listOf("en"),
            showOnlyPreferredLanguages = true,
            selectedLanguageKey = "__off__",
            perAddonLimit = 3,
        )
        val en = items.first { it.key == "en" }
        assertEquals(10, en.count)
        assertEquals(3, en.shown)
    }

    @Test
    fun bufferAndNetworkSettingsPersistAndClampCleanly() {
        val bools = mutableMapOf<String, Boolean>()
        val strings = mutableMapOf<String, String>()
        SiftPreferencesRepository.installPersistence(
            load = { bools[it] },
            save = { k, v -> bools[k] = v },
            loadString = { strings[it] },
            saveString = { k, v -> strings[k] = v },
        )
        SiftPreferencesRepository.ensureLoaded()
        SiftPreferencesRepository.setParallelConnectionsEnabled(true)
        SiftPreferencesRepository.setParallelConnectionCount(99)
        SiftPreferencesRepository.setParallelChunkSizeKb(8192)
        SiftPreferencesRepository.setMpvDemuxerMaxBytesMb(1000)
        SiftPreferencesRepository.setMpvDemuxerMaxBackBytesMb(5)
        SiftPreferencesRepository.setMpvReadaheadSecs(600)

        val snap = SiftPreferencesRepository.settings.value
        assertTrue(snap.parallelConnectionsEnabled)
        assertEquals(12, snap.parallelConnectionCount)
        assertEquals(8192, snap.parallelChunkSizeKb)
        assertEquals(512, snap.mpvDemuxerMaxBytesMb)
        assertEquals(16, snap.mpvDemuxerMaxBackBytesMb)
        assertEquals(300, snap.mpvReadaheadSecs)

        SiftPreferencesRepository.resetBufferAndNetworkDefaults()
        val reset = SiftPreferencesRepository.settings.value
        assertFalse(reset.parallelConnectionsEnabled)
        assertEquals(4, reset.parallelConnectionCount)
        assertEquals(4096, reset.parallelChunkSizeKb)
        assertTrue(reset.mpvCacheEnabled)
        assertEquals(150, reset.mpvDemuxerMaxBytesMb)
        assertEquals(50, reset.mpvDemuxerMaxBackBytesMb)
        assertEquals(60, reset.mpvReadaheadSecs)
    }
}
