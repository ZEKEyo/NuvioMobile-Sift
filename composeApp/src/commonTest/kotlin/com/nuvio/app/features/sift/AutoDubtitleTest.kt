package com.nuvio.app.features.sift

import com.nuvio.app.features.sift.dubtitle.AutoDubtitle
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AutoDubtitleTest {

    @BeforeTest
    fun setUp() {
        AutoDubtitle.active = false
        AutoDubtitle.clearReference()
        AutoDubtitle.clearTranscript()
    }

    @AfterTest
    fun tearDown() {
        AutoDubtitle.active = false
        AutoDubtitle.clearReference()
        AutoDubtitle.clearTranscript()
    }

    @Test
    fun wholeLineLookAheadNeverPopsWordByWord() {
        AutoDubtitle.active = true
        val partialWords = listOf(
            HeardWord(10_000_000L, 10_250_000L, "we"),
            HeardWord(10_300_000L, 10_600_000L, "have"),
        )
        // Coverage is still right on top of the sentence -> must NOT pop partial words early.
        AutoDubtitle.update(partialWords, playheadUs = 10_050_000L, coveredUntilUs = 10_700_000L)
        assertNull(AutoDubtitle.line.value)

        // Once look-ahead finishes the sentence (covered > endUs + 900 ms), whole line renders cleanly.
        val fullWords = partialWords + listOf(
            HeardWord(10_650_000L, 10_850_000L, "to"),
            HeardWord(10_900_000L, 11_300_000L, "hurry"),
        )
        AutoDubtitle.update(fullWords, playheadUs = 10_200_000L, coveredUntilUs = 15_000_000L)
        val displayed = AutoDubtitle.line.value
        assertEquals("We have to hurry.", displayed)

        // Even if another late word arrives nearby, the displayed line stays rock-solid (no mid-display mutation).
        val withLateWord = fullWords + HeardWord(11_400_000L, 11_650_000L, "now")
        AutoDubtitle.update(withLateWord, playheadUs = 10_500_000L, coveredUntilUs = 16_000_000L)
        assertEquals("We have to hurry.", AutoDubtitle.line.value)
    }

    @Test
    fun restoresTwoWordPhoneticNamesAndMultiWordGlossary() {
        AutoDubtitle.setReferenceCues(
            listOf(
                CleanCue(10_000_000L, 14_000_000L, "Watch out for Hisoka in the Leaf Village!"),
            ),
        )
        val formatted = AutoDubtitle.formatCue(
            words = listOf(
                HeardWord(10_200_000L, 10_400_000L, "hey"),
                HeardWord(10_500_000L, 10_700_000L, "he"),
                HeardWord(10_720_000L, 10_950_000L, "soca"),
                HeardWord(11_000_000L, 11_200_000L, "left"),
                HeardWord(11_250_000L, 11_450_000L, "leaf"),
                HeardWord(11_500_000L, 11_800_000L, "village"),
            ),
            startUs = 10_200_000L,
            endUs = 11_800_000L,
        )
        assertTrue(formatted.contains("Hisoka"), "Expected 'Hisoka' in: $formatted")
        assertTrue(formatted.contains("Leaf Village"), "Expected 'Leaf Village' in: $formatted")
        assertTrue(formatted.startsWith("Hey,"), "Expected comma after 'Hey' in: $formatted")
        assertTrue(formatted.endsWith("!"), "Expected '!' punctuation in: $formatted")
    }

    @Test
    fun snapsHighOverlapLinesAndSurfacesSoundEffectsAndSigns() {
        AutoDubtitle.active = true
        AutoDubtitle.setReferenceCues(
            listOf(
                CleanCue(2_000_000L, 4_000_000L, "{\\an8}HIDDEN LEAF VILLAGE"),
                CleanCue(6_000_000L, 7_500_000L, "[sighs]"),
                CleanCue(10_000_000L, 13_000_000L, "I'll never give up on becoming Hokage!"),
            ),
        )
        // High-overlap spoken cue missing short words ("on") snaps cleanly to reference formatting.
        val snapped = AutoDubtitle.formatCue(
            words = listOf(
                HeardWord(10_100_000L, 10_300_000L, "ill"),
                HeardWord(10_350_000L, 10_600_000L, "never"),
                HeardWord(10_650_000L, 10_900_000L, "give"),
                HeardWord(10_950_000L, 11_100_000L, "up"),
                HeardWord(11_200_000L, 11_600_000L, "becoming"),
                HeardWord(11_700_000L, 12_200_000L, "hokage"),
            ),
            startUs = 10_100_000L,
            endUs = 12_200_000L,
        )
        assertEquals("I'll never give up on becoming Hokage!", snapped)

        // When no dialogue is active, sound effect and sign cues still surface cleanly.
        AutoDubtitle.update(emptyList(), playheadUs = 6_500_000L, coveredUntilUs = 20_000_000L)
        assertEquals("[sighs]", AutoDubtitle.line.value)

        AutoDubtitle.update(emptyList(), playheadUs = 2_500_000L, coveredUntilUs = 20_000_000L)
        assertEquals("[HIDDEN LEAF VILLAGE]", AutoDubtitle.line.value)
    }

    @Test
    fun filtersHallucinationLoopsAndDeduplicatesOverlapWords() {
        AutoDubtitle.active = true
        val noisyWords = listOf(
            HeardWord(5_000_000L, 5_200_000L, "the"),
            HeardWord(5_050_000L, 5_220_000L, "the"), // overlap duplicate
            HeardWord(5_250_000L, 5_400_000L, "the"), // stutter loop
            HeardWord(5_450_000L, 5_600_000L, "the"), // stutter loop
            HeardWord(5_650_000L, 5_900_000L, "door"),
            HeardWord(5_950_000L, 6_200_000L, "opened"),
        )
        AutoDubtitle.update(noisyWords, playheadUs = 5_100_000L, coveredUntilUs = 12_000_000L)
        assertEquals("The door opened.", AutoDubtitle.line.value)
    }

    @Test
    fun slidingWindowNeverEmitsShrinkingDuplicateSrtCues() {
        AutoDubtitle.active = true
        val sentence = listOf(
            HeardWord(25_280_000L, 25_600_000L, "Damn,"),
            HeardWord(25_650_000L, 25_950_000L, "his"),
            HeardWord(26_000_000L, 26_300_000L, "legs"),
            HeardWord(26_350_000L, 26_650_000L, "are"),
            HeardWord(26_700_000L, 26_950_000L, "as"),
            HeardWord(27_000_000L, 27_350_000L, "hard"),
            HeardWord(27_400_000L, 27_650_000L, "as"),
            HeardWord(27_700_000L, 28_130_000L, "iron."),
        )
        // First tick commits the full sentence.
        AutoDubtitle.update(sentence, playheadUs = 25_500_000L, coveredUntilUs = 35_000_000L)
        assertEquals("Damn, his legs are as hard as iron.", AutoDubtitle.line.value)

        // Simulate posUs - 20 s sliding past the first words on later ticks.
        for (drop in 1 until sentence.size) {
            AutoDubtitle.update(
                sentence.drop(drop),
                playheadUs = 45_000_000L + drop * 500_000L,
                coveredUntilUs = 60_000_000L,
            )
        }
        val (srt, count) = AutoDubtitle.exportSrt()
        assertEquals(1, count, "Expected exactly 1 SRT cue, got $count:\n$srt")
        assertTrue(srt.contains("Damn, his legs are as hard as iron."))
    }

    @Test
    fun speakerChangeBreakSplitsDifferentCharactersIntoSeparateCues() {
        AutoDubtitle.active = true
        AutoDubtitle.recordSpeakerBreak(11_100_000L)
        val dialogue = listOf(
            HeardWord(10_000_000L, 10_300_000L, "Are"),
            HeardWord(10_350_000L, 10_600_000L, "you"),
            HeardWord(10_650_000L, 11_000_000L, "ready?"),
            HeardWord(11_200_000L, 11_550_000L, "Always"),
            HeardWord(11_600_000L, 12_000_000L, "ready."),
        )
        AutoDubtitle.update(dialogue, playheadUs = 10_200_000L, coveredUntilUs = 20_000_000L)
        assertEquals("Are you ready?", AutoDubtitle.line.value)

        AutoDubtitle.update(dialogue, playheadUs = 11_400_000L, coveredUntilUs = 20_000_000L)
        assertEquals("Always ready.", AutoDubtitle.line.value)
    }

    @Test
    fun suppressesShortGruntHallucinationsAndAppliesShowGlossaryAndCorrections() {
        AutoDubtitle.active = true
        AutoDubtitle.setShowGlossary(listOf("Killua", "Netero"))
        AutoDubtitle.setLearnedCorrections(mapOf("kelua" to "Killua", "natural" to "Netero"))

        val words = listOf(
            HeardWord(12_367_000L, 12_572_000L, "a"), // 205 ms grunt hallucination -> dropped
            HeardWord(13_472_000L, 13_732_000L, "us"), // 260 ms grunt hallucination -> dropped
            HeardWord(15_000_000L, 15_400_000L, "kelua"),
            HeardWord(15_450_000L, 15_800_000L, "watched"),
            HeardWord(15_850_000L, 16_300_000L, "natural"),
        )
        AutoDubtitle.update(words, playheadUs = 12_400_000L, coveredUntilUs = 25_000_000L)
        assertNull(AutoDubtitle.line.value)

        AutoDubtitle.update(words, playheadUs = 15_200_000L, coveredUntilUs = 25_000_000L)
        assertEquals("Killua watched Netero.", AutoDubtitle.line.value)
    }

    @Test
    fun voiceProfileDetectsDifferentSpeakersAndValidatesReCheck() {
        fun sine(freqHz: Double, seconds: Double = 0.5): FloatArray {
            val sr = 16_000
            val n = (sr * seconds).toInt()
            return FloatArray(n) { i ->
                (0.5 * kotlin.math.sin(2.0 * kotlin.math.PI * freqHz * i / sr)).toFloat()
            }
        }
        val lowVoice = SiftVoiceProfile.analyze(sine(120.0))
        val highVoice = SiftVoiceProfile.analyze(sine(260.0))
        assertTrue(SiftVoiceProfile.isDifferentSpeaker(lowVoice, highVoice))
        assertTrue(!SiftVoiceProfile.isDifferentSpeaker(lowVoice, lowVoice))
        assertTrue(!SiftVoiceProfile.reCheckConfirms(listOf("fish"), listOf("uh")))
        assertTrue(SiftVoiceProfile.reCheckConfirms(listOf("okay"), listOf("okay")))
    }

    @Test
    fun commonEnglishWordsAreNeverReplacedByAnimeCharacterNames() {
        AutoDubtitle.setShowGlossary(listOf("Gon", "Ging", "Killua", "Netero", "Silva", "Aunt", "Kite", "Palm"))
        // Common English words ("got", "going", "slowly", "amount", "matter") must NEVER become
        // character names ("Gon", "Ging", "Silva", "Aunt", "Master"), while real misheard names
        // ("kilo" -> "Killua", "netaro" -> "Netero", exact "gon" -> "Gon") still fix cleanly!
        val cue1 = AutoDubtitle.formatCue(
            words = listOf(
                HeardWord(1_000_000L, 1_200_000L, "We"),
                HeardWord(1_250_000L, 1_450_000L, "still"),
                HeardWord(1_500_000L, 1_750_000L, "got"),
                HeardWord(1_800_000L, 2_000_000L, "lots"),
                HeardWord(2_050_000L, 2_200_000L, "of"),
                HeardWord(2_250_000L, 2_500_000L, "time."),
            ),
            startUs = 1_000_000L,
            endUs = 2_500_000L,
        )
        assertEquals("We still got lots of time.", cue1)

        val cue2 = AutoDubtitle.formatCue(
            words = listOf(
                HeardWord(3_000_000L, 3_200_000L, "I'm"),
                HeardWord(3_250_000L, 3_550_000L, "going"),
                HeardWord(3_600_000L, 3_750_000L, "to"),
                HeardWord(3_800_000L, 4_100_000L, "bed."),
            ),
            startUs = 3_000_000L,
            endUs = 4_100_000L,
        )
        assertEquals("I'm going to bed.", cue2)

        val cue3 = AutoDubtitle.formatCue(
            words = listOf(
                HeardWord(5_000_000L, 5_300_000L, "Oh"),
                HeardWord(5_350_000L, 5_600_000L, "Man,"),
                HeardWord(5_650_000L, 5_950_000L, "kilo"),
                HeardWord(6_000_000L, 6_300_000L, "and"),
                HeardWord(6_350_000L, 6_700_000L, "netaro"),
                HeardWord(6_750_000L, 7_000_000L, "helped"),
                HeardWord(7_050_000L, 7_300_000L, "gon."),
            ),
            startUs = 5_000_000L,
            endUs = 7_300_000L,
        )
        assertEquals("Oh man, Killua and Netero helped Gon.", cue3)
    }

    @Test
    fun sentenceRefinerRepairsGrammarHomophonesAndStrayCaps() {
        val r1 = com.nuvio.app.features.sift.dubtitle.SiftSentenceRefiner.refine("You're never get the ball from him.")
        assertEquals("You'll never get the ball from him.", r1)

        val r2 = com.nuvio.app.features.sift.dubtitle.SiftSentenceRefiner.refine("We're only used half of the time limit.")
        assertEquals("We've only used half of the time limit.", r2)

        val r3 = com.nuvio.app.features.sift.dubtitle.SiftSentenceRefiner.refine("He's fainting for the ball, but he's really going for my stomach!")
        assertEquals("He's feinting for the ball, but he's really going for my stomach!", r3)

        val r4 = com.nuvio.app.features.sift.dubtitle.SiftSentenceRefiner.refine("As a Master of fact, where Are your manners, old Man?")
        assertEquals("As a matter of fact, where are your manners, old man?", r4)
    }
}
