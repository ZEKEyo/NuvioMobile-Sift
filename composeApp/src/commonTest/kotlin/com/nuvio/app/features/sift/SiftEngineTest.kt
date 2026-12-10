package com.nuvio.app.features.sift

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SiftEngineTest {
    private val matcher = ProfanityMatcher.standard()

    @Test
    fun muteScheduleMergesRemovesAndAllowsCleanly() {
        val schedule = MuteSchedule()
        val v0 = schedule.version
        schedule.add(1_000_000L, 1_500_000L)
        schedule.add(1_400_000L, 2_000_000L)
        assertTrue(schedule.version > v0)
        assertTrue(schedule.isMuted(1_200_000L))
        assertTrue(schedule.isMuted(1_800_000L))
        assertFalse(schedule.isMuted(999_999L))
        assertFalse(schedule.isMuted(2_000_000L))

        val snap = schedule.snapshotRangesMs()
        assertEquals(listOf(1000L, 2000L), snap.toList())

        // Allow carves a hole out of the middle
        schedule.allow("allow:1", 1_300_000L, 1_600_000L)
        assertTrue(schedule.isMuted(1_100_000L))
        assertFalse(schedule.isMuted(1_400_000L))
        assertTrue(schedule.isMuted(1_700_000L))

        // Keyed ranges replace and remove cleanly
        schedule.set("line:1", listOf(5_000_000L until 5_400_000L))
        assertTrue(schedule.isMuted(5_200_000L))
        schedule.remove("line:1")
        assertFalse(schedule.isMuted(5_200_000L))
    }

    @Test
    fun wordLocatorPlacesExactAndMisheardSwear() {
        val heard = listOf(
            HeardWord(1_000_000L, 1_200_000L, "what"),
            HeardWord(1_250_000L, 1_400_000L, "the"),
            HeardWord(1_450_000L, 1_800_000L, "duck"), // misheard "fuck"
            HeardWord(1_850_000L, 2_100_000L, "man"),
        )
        val spans = WordLocator.locate("What the fuck man", 900_000L, 2_200_000L, heard, matcher)
        assertNotNull(spans)
        assertEquals(1, spans.size)
        assertEquals(1_450_000L, spans[0].first)
        assertEquals(1_800_000L, spans[0].second)
    }

    @Test
    fun siftEnginePlacesSwearWordExactInGuidedMode() {
        val engine = SiftEngine()
        engine.setOptions(matcher, listening = true, listenAll = false, padMs = 100L)
        engine.setCues(
            listOf(
                CleanCue(10_000_000L, 13_000_000L, "Oh fuck what happened"),
            ),
        )
        assertTrue(engine.upcomingFlaggedCues(0L, 20_000_000L).size == 1)

        engine.onHeard(
            listOf(
                HeardWord(10_100_000L, 10_300_000L, "oh"),
                HeardWord(10_350_000L, 10_700_000L, "fuck", exactEdges = true),
                HeardWord(10_750_000L, 11_000_000L, "what"),
                HeardWord(11_050_000L, 11_600_000L, "happened"),
            ),
        )

        // Swear word muted, rest of the line NOT muted
        assertTrue(engine.schedule.isMuted(10_500_000L))
        assertFalse(engine.schedule.isMuted(11_200_000L))
        assertFalse(engine.schedule.isMuted(12_500_000L))
    }

    @Test
    fun siftEngineListenAllMutesHeardSwearWithoutSubtitles() {
        val engine = SiftEngine()
        engine.setOptions(matcher, listening = true, listenAll = true, padMs = 100L)
        engine.setCues(null)

        engine.onHeard(
            listOf(
                HeardWord(4_000_000L, 4_300_000L, "shit", exactEdges = true),
            ),
        )
        assertTrue(engine.schedule.isMuted(4_150_000L))
        assertFalse(engine.schedule.isMuted(4_600_000L))
    }

    @Test
    fun siftEngineVisibleLinePlacesWordExactWhenHeardAndFallsBackOtherwise() {
        val engine = SiftEngine()
        engine.setOptions(matcher, listening = true, listenAll = false, padMs = 80L)
        engine.setCues(null)

        // Not heard yet -> short line falls back to whole-line mute (returns true)
        assertTrue(engine.onVisibleLine("Fuck you", 2_000_000L))

        // Heard ahead -> places word-exact into schedule and does NOT whole-line mute (returns false)
        engine.onHeard(
            listOf(
                HeardWord(8_100_000L, 8_400_000L, "fuck", exactEdges = true),
                HeardWord(8_450_000L, 8_700_000L, "you"),
            ),
        )
        assertFalse(engine.onVisibleLine("Fuck you", 8_000_000L))
        assertTrue(engine.schedule.isMuted(8_250_000L))
        assertFalse(engine.schedule.isMuted(8_600_000L))
    }

    @Test
    fun speechBurstsAndEdgeSnapperLocateQuietGaps() {
        val rate = 16_000
        // 1 second of silence, loud tone in [300ms..600ms], silence after
        val pcm = FloatArray(rate)
        for (i in (rate * 3 / 10) until (rate * 6 / 10)) {
            pcm[i] = if (i % 2 == 0) 0.5f else -0.5f
        }
        val bursts = SpeechBursts.find(pcm, rate, 1_000_000L)
        assertEquals(1, bursts.size)
        assertTrue(bursts[0].first in 1_250_000L..1_350_000L)
        assertTrue(bursts[0].second in 1_550_000L..1_650_000L)

        val snapped = EdgeSnapper.snap(
            samples = pcm,
            sampleRate = rate,
            segStartUs = 1_000_000L,
            startUs = 1_320_000L,
            endUs = 1_580_000L,
            limitStartUs = 1_050_000L,
            limitEndUs = 1_900_000L,
            minEndUs = 1_500_000L,
        )
        assertTrue(snapped.exact)
        assertTrue(snapped.startUs <= 1_320_000L)
        assertTrue(snapped.endUs >= 1_580_000L)
    }

    @Test
    fun coalesceCueWindowsMergesNearbySwearsAndSplitsDistantOnes() {
        val cues = listOf(
            CleanCue(10_000_000L, 12_000_000L, "damn"),
            CleanCue(15_000_000L, 17_000_000L, "shit"),
            CleanCue(60_000_000L, 62_000_000L, "fuck"),
        )
        val windows = SiftAudioListener.coalesceCueWindows(cues, minStartUs = 0L)
        assertEquals(2, windows.size)
        assertTrue(windows[0].first <= 10_000_000L && windows[0].second >= 17_000_000L)
        assertTrue(windows[1].first <= 60_000_000L && windows[1].second >= 62_000_000L)
    }

    @Test
    fun subtitleDelayShiftsCueWindowsAndPlanDubtitleSpotsSkipsOpeningSong() {
        val engine = SiftEngine()
        engine.setOptions(matcher, listening = true, listenAll = false, padMs = 85L)
        engine.setCues(listOf(CleanCue(10_000_000L, 12_000_000L, "What the fuck")))
        engine.setSubtitleDelayMs(2_000) // shifted to [12s..14s]

        val shifted = engine.upcomingFlaggedCues(11_500_000L, 15_000_000L)
        assertEquals(1, shifted.size)
        assertEquals(12_000_000L, shifted[0].startUs)

        // Spots for a 24-minute anime episode must skip the 0..1:30 opening song and ending credits
        val spots = SiftAudioListener.planDubtitleSpots(24L * 60_000L)
        assertEquals(4, spots.size)
        assertTrue(spots.first() >= 180_000L, "First spot should be past opening song, got ${spots.first()}ms")
        assertTrue(spots.last() <= 21L * 60_000L, "Last spot should be before ending credits, got ${spots.last()}ms")
    }
}
