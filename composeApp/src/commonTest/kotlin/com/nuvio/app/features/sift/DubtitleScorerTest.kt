package com.nuvio.app.features.sift

import com.nuvio.app.features.sift.dubtitle.DubtitleScorer
import com.nuvio.app.features.sift.dubtitle.DubtitleStatus
import com.nuvio.app.features.sift.dubtitle.SiftDubtitleCoordinator
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DubtitleScorerTest {
    private val sampleScript = listOf(
        "believe" to 1_000L, "naruto" to 1_600L, "village" to 2_400L, "hidden" to 3_000L,
        "leaves" to 3_600L, "sasuke" to 5_000L, "training" to 5_700L, "tomorrow" to 6_500L,
        "mission" to 8_000L, "bridge" to 8_700L, "builder" to 9_300L, "protect" to 10_200L,
        "kakashi" to 11_500L, "sensei" to 12_100L, "sharingan" to 13_000L, "chakra" to 14_200L,
        "forest" to 15_500L, "shadow" to 16_200L, "clone" to 16_800L, "jutsu" to 17_500L,
        "sakura" to 19_000L, "scroll" to 19_800L, "tower" to 20_500L, "exam" to 21_400L,
        "hokage" to 23_000L, "stronger" to 23_800L, "promise" to 24_500L, "never" to 25_200L,
    )

    @Test
    fun findsOffsetAndScoresMatchingDubtitleHigh() {
        val offsetMs = 3_500L
        val heard = sampleScript.map { (w, ms) -> DubtitleScorer.Word(ms + offsetMs, w) }
        val subtitle = sampleScript.map { (w, ms) -> DubtitleScorer.Word(ms, w) }

        val score = DubtitleScorer.score(heard, subtitle)
        assertNotNull(score)
        assertTrue(score.percent >= 95, "Expected >=95%, got ${score.percent}%")
        assertTrue(abs(score.offsetMs - offsetMs) <= 500L, "Expected offset near $offsetMs, got ${score.offsetMs}")
    }

    @Test
    fun scoresDifferentTranslationLow() {
        val heard = sampleScript.map { (w, ms) -> DubtitleScorer.Word(ms, w) }
        val translated = sampleScript.mapIndexed { idx, (_, ms) -> DubtitleScorer.Word(ms, "altword$idx") }

        val score = DubtitleScorer.score(heard, translated)
        assertNotNull(score)
        assertTrue(score.percent < 15, "Expected low score, got ${score.percent}%")
    }

    @Test
    fun returnsNullWhenTooFewUsefulWords() {
        val heard = listOf(DubtitleScorer.Word(1_000L, "the"), DubtitleScorer.Word(1_500L, "village"))
        val subtitle = listOf(DubtitleScorer.Word(1_000L, "village"))
        assertNull(DubtitleScorer.score(heard, subtitle))
    }

    @Test
    fun nameBonusAndNameMatchBoostDubtitlesAndPenalizeForced() {
        assertTrue(DubtitleScorer.nameBonus("Naruto.Dubtitle.Eng.srt", "Naruto Dual Audio") > 0)
        assertTrue(DubtitleScorer.nameBonus("Naruto.Signs.Forced.ass", "Naruto Dual Audio") < 0)

        DubtitleStatus.sourceName = "[Judas] Naruto - 012 [1080p][Dual Audio]"
        DubtitleStatus.episode = 12
        val good = DubtitleStatus.nameMatch("Judas Naruto 12 Dubtitle")
        val poor = DubtitleStatus.nameMatch("Random Forced Signs")
        assertTrue(good > poor)
    }

    @Test
    fun englishOrUnknownAudioAllowsUntaggedAndBlocksForeignTracks() {
        assertTrue(SiftDubtitleCoordinator.isEnglishOrUnknownAudio(null))
        assertTrue(SiftDubtitleCoordinator.isEnglishOrUnknownAudio(""))
        assertTrue(SiftDubtitleCoordinator.isEnglishOrUnknownAudio("und"))
        assertTrue(SiftDubtitleCoordinator.isEnglishOrUnknownAudio("unknown"))
        assertTrue(SiftDubtitleCoordinator.isEnglishOrUnknownAudio("eng"))
        assertTrue(SiftDubtitleCoordinator.isEnglishOrUnknownAudio("en-US"))
        assertTrue(SiftDubtitleCoordinator.isEnglishOrUnknownAudio("English"))

        assertFalse(SiftDubtitleCoordinator.isEnglishOrUnknownAudio("jpn"))
        assertFalse(SiftDubtitleCoordinator.isEnglishOrUnknownAudio("spa"))
        assertFalse(SiftDubtitleCoordinator.isEnglishOrUnknownAudio("fre"))
        assertFalse(SiftDubtitleCoordinator.isEnglishOrUnknownAudio("ita"))
    }

    @Test
    fun contractionsPossessivesNumbersAndSpotDriftScoreNear100ForTrueDubtitles() {
        val sub = ArrayList<DubtitleScorer.Word>()
        // Spot 1 (at 100s) and Spot 2 (at 300s, shifted +1.5s like a commercial-break cut)
        DubtitleScorer.cueWords(100_000L, 104_000L, "Do not worry, Alicia has five hundred twenty cents already.", sub)
        DubtitleScorer.cueWords(104_500L, 108_000L, "Everyone knows Yusuke cannot back down from training.", sub)
        DubtitleScorer.cueWords(300_000L, 304_000L, "It is already too late to stop Ichigo from fighting.", sub)
        DubtitleScorer.cueWords(304_500L, 308_000L, "We are going to protect the entire Soul Society tonight.", sub)

        val heard = ArrayList<DubtitleScorer.Word>()
        // Global offset = +2000ms, Spot 2 has extra +1500ms commercial shift, contractions/possessives/digits/1-edit ASR slip!
        DubtitleScorer.cueWords(102_000L, 106_000L, "Don't worry, Alicia's 520 cents already.", heard)
        DubtitleScorer.cueWords(106_500L, 110_000L, "Everybody knows Yuske can't back down from training.", heard)
        DubtitleScorer.cueWords(303_500L, 307_500L, "It's already too late to stop Ichigo's fighting.", heard)
        DubtitleScorer.cueWords(308_000L, 311_500L, "We're gonna protect the entire Soul Society tonight.", heard)

        val score = DubtitleScorer.score(heard, sub, minUseful = 12)
        assertNotNull(score)
        assertTrue(score.percent >= 92, "True dubtitle with contractions/numbers/commercial shift should score >=92%, got ${score.percent}%")
    }
}
