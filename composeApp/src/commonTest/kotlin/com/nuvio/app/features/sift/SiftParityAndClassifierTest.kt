package com.nuvio.app.features.sift

import com.nuvio.app.features.player.AddonSubtitle
import com.nuvio.app.features.player.buildSubtitleLanguageItems
import com.nuvio.app.features.player.isPresumedIncorrectEpisode
import com.nuvio.app.features.player.isRawTimestampChapterTitle
import com.nuvio.app.features.player.isSiftSubtitle
import com.nuvio.app.features.sift.dubtitle.AutoDubtitle
import com.nuvio.app.features.sift.dubtitle.DubtitleStatus
import com.nuvio.app.features.sift.dubtitle.EmbeddedMkvSubtitleStore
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

    @Test
    fun rawTimestampChapterTitlesAreFilteredOut() {
        assertTrue(isRawTimestampChapterTitle("01:19:49.868"))
        assertTrue(isRawTimestampChapterTitle("00:00:00.000"))
        assertTrue(isRawTimestampChapterTitle("12:34"))
        assertFalse(isRawTimestampChapterTitle("Opening"))
        assertFalse(isRawTimestampChapterTitle("Chapter 4"))
        assertFalse(isRawTimestampChapterTitle("12:34 - The Heist"))
    }

    @Test
    fun autoDubtitleRestoresCharacterNamesContractionsAndPunctuation() {
        AutoDubtitle.clearReference()
        AutoDubtitle.setReferenceCues(
            listOf(
                CleanCue(10_000_000L, 14_000_000L, "Hey Gon, where is Killua?"),
                CleanCue(20_000_000L, 24_000_000L, "Watch out for Hisoka!"),
            ),
        )
        val formatted = AutoDubtitle.formatCue(
            words = listOf(
                HeardWord(10_200_000L, 10_400_000L, "im"),
                HeardWord(10_500_000L, 10_800_000L, "looking"),
                HeardWord(10_900_000L, 11_100_000L, "for"),
                HeardWord(11_200_000L, 11_500_000L, "gone"),
                HeardWord(11_600_000L, 11_800_000L, "and"),
                HeardWord(11_900_000L, 12_300_000L, "kilua"),
            ),
            startUs = 10_200_000L,
            endUs = 12_300_000L,
        )
        assertTrue(formatted.startsWith("I'm looking for"), "Expected contraction: $formatted")
        assertTrue(formatted.contains("Gon"), "Expected character name Gon: $formatted")
        assertTrue(formatted.contains("Killua"), "Expected character name Killua: $formatted")
        assertTrue(formatted.endsWith("?"), "Expected aligned question punctuation: $formatted")
        AutoDubtitle.clearReference()
    }

    @Test
    fun tightEstimateSpansNarrowsNonSiftSubtitlesInsteadOfWholeLine() {
        val spans = SiftEngine.estimateSpans(
            text = "What the fuck are you doing right now",
            startUs = 10_000_000L,
            endUs = 11_800_000L,
            matcher = ProfanityMatcher.standard(),
            tight = true,
        )
        assertEquals(1, spans.size)
        val widthUs = spans.first().last - spans.first().first
        assertTrue(widthUs < 1_000_000L, "Expected tight word window (< 1s), got ${widthUs / 1000}ms")
    }

    @Test
    fun defaultTestingSettingsAnd80PercentDubtitleThresholdAreSet() {
        val defaults = SiftSettingsSnapshot()
        assertTrue(defaults.removeProfanity)
        assertTrue(defaults.muteSwears)
        assertTrue(defaults.listenToAudio)
        assertTrue(defaults.listenToEverything)
        assertFalse(defaults.noisySceneWholeLine)
        assertTrue(defaults.headStart)
        assertTrue(defaults.disableProfanityForAnime)
        assertTrue(defaults.dubtitles)
        assertTrue(defaults.dubtitlesAnimeOnly)
        assertTrue(defaults.dubtitleAutoSwitch)
        assertEquals(0, defaults.subtitlesPerAddon)
        assertFalse(defaults.showPresumedIncorrectSubtitles)
        assertTrue(defaults.preferDubSources)
        assertTrue(defaults.lastUsed)
        assertTrue(defaults.shareAiDubtitles)
        assertEquals(80, DubtitleStatus.AUTO_SWITCH_PERCENT)
    }

    @Test
    fun embeddedMkvSubtitleStoreCapturesAndExportsAutoDubtitleSrt() {
        val url = "https://example.com/hxh_02.mkv"
        EmbeddedMkvSubtitleStore.clearForSource(null)
        for (i in 1..6) {
            EmbeddedMkvSubtitleStore.recordCue(
                sourceUrl = url,
                subtitleId = 2,
                language = "eng",
                title = "English [CC]",
                startUs = i * 3_000_000L,
                endUs = i * 3_000_000L + 2_000_000L,
                text = "{\\an8}Hey Gon, line $i!",
            )
        }
        val tracks = EmbeddedMkvSubtitleStore.tracksForSource(url)
        assertEquals(1, tracks.size)
        assertEquals(2, tracks.first().subtitleId)
        assertEquals(6, tracks.first().cues.size)
        assertFalse(tracks.first().cues.first().text.contains("{\\an8}"))

        AutoDubtitle.clearTranscript()
        AutoDubtitle.active = true
        AutoDubtitle.update(
            words = listOf(
                HeardWord(1_000_000L, 1_300_000L, "hey"),
                HeardWord(1_400_000L, 1_800_000L, "gon"),
                HeardWord(5_000_000L, 5_300_000L, "lets"),
                HeardWord(5_400_000L, 5_800_000L, "go"),
            ),
            playheadUs = 1_500_000L,
        )
        val (srt, count) = AutoDubtitle.exportSrt()
        assertEquals(2, count)
        assertTrue(srt.contains("00:00:01,000 -->"), srt)
        assertTrue(srt.contains("Let's go."), srt)
        AutoDubtitle.active = false
        AutoDubtitle.clearTranscript()
    }
}
