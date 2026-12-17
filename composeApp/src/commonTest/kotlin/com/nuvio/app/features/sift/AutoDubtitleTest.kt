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

    @Test
    fun repairsAnimeSenseiJargonDoublePunctuationAndPrefixStutters() {
        AutoDubtitle.active = true
        AutoDubtitle.setReferenceCues(
            listOf(
                CleanCue(10_000_000L, 14_000_000L, "Guy Sensei! What about the Chunin exams and the strongest Genin?"),
            ),
            replaceExisting = true,
        )
        // Lowercase episode jargon ("sensei", "chunin", "genin") repairs Naruto Ep 22 mishearings!
        val refiner = com.nuvio.app.features.sift.dubtitle.SiftSentenceRefiner
        val jargon = setOf("sensei", "chunin", "genin")
        assertEquals(
            "And what about the Chunin exams?",
            refiner.refine("And what about the tuning exams?", episodeJargon = jargon),
        )
        assertEquals(
            "I am the best Genin here.",
            refiner.refine("I am the best guinea in here.", episodeJargon = jargon),
        )
        assertEquals(
            "Guy Sensei!",
            refiner.refine("Guys and safe!", episodeJargon = jargon),
        )
        assertEquals(
            "I am sorry, Sensei.",
            refiner.refine("I am sorry, since it's.", episodeJargon = jargon),
        )
        assertEquals(
            "Could that be his sensei?",
            refiner.refine("Could that be isense?", episodeJargon = jargon),
        )
        assertEquals(
            "Same super bowl haircut and even bushier eyebrows.",
            refiner.refine("Same super Bowl haircut and even pushier eyebrows."),
        )
        assertEquals(
            "Good eye.",
            refiner.refine("Good aye."),
        )
        assertEquals(
            "Next time I'll drive him to his knees.",
            refiner.refine("Next time time I'll drive him to his knees."),
        )
        // Comma-separated natural repeats, emphasis words, and proper names must stay intact!
        assertEquals("Now, now, calm down.", refiner.refine("Now, now, calm down."))
        assertEquals("There, there.", refiner.refine("There, there."))
        assertEquals("Well, well, well.", refiner.refine("Well, well, well."))
        assertEquals("Bye bye!", refiner.refine("Bye bye!"))
        assertEquals(
            "Sasuke, Sasuke, wake up!",
            refiner.refine("Sasuke, Sasuke, wake up!", allowedProperNounsLower = setOf("sasuke")),
        )

        // Trailing comma + period must never emit "drops,." and prefix stutter "Kakai Kakashi" collapses cleanly.
        val words = listOf(
            HeardWord(20_000_000L, 20_200_000L, "This"),
            HeardWord(20_250_000L, 20_450_000L, "is"),
            HeardWord(20_500_000L, 20_750_000L, "Kakai"),
            HeardWord(20_800_000L, 21_200_000L, "Kakashi"),
            HeardWord(21_250_000L, 21_600_000L, "drops,"),
        )
        AutoDubtitle.update(words, playheadUs = 20_400_000L, coveredUntilUs = 30_000_000L)
        assertEquals("This is Kakashi drops.", AutoDubtitle.line.value)

        // Plurals/possessives ("Hokage Hokages", "Naruto Naruto's") and punctuated repeats ("Now, now") survive sanitizeHeardWords!
        val preservedWords = listOf(
            HeardWord(30_000_000L, 30_200_000L, "Now,"),
            HeardWord(30_250_000L, 30_450_000L, "now,"),
            HeardWord(30_500_000L, 30_750_000L, "Hokage"),
            HeardWord(30_800_000L, 31_100_000L, "Hokages"),
            HeardWord(31_150_000L, 31_400_000L, "and"),
            HeardWord(31_450_000L, 31_700_000L, "Naruto"),
            HeardWord(31_750_000L, 32_100_000L, "Naruto's."),
        )
        AutoDubtitle.update(preservedWords, playheadUs = 30_300_000L, coveredUntilUs = 40_000_000L)
        assertEquals("Now, now, Hokage Hokages and Naruto Naruto's.", AutoDubtitle.line.value?.replace('\n', ' '))

        // Two-speaker cue with trailing comma on speaker 1 must never emit "- Wait,."!
        AutoDubtitle.setReferenceCues(
            listOf(
                CleanCue(40_000_000L, 43_000_000L, "- Wait.\n- What?"),
            ),
            replaceExisting = true,
        )
        val twoSpeakerCue = AutoDubtitle.formatCue(
            words = listOf(
                HeardWord(40_000_000L, 40_300_000L, "wait,"),
                HeardWord(40_350_000L, 40_600_000L, "hold"),
                HeardWord(41_000_000L, 41_300_000L, "what"),
                HeardWord(41_350_000L, 41_700_000L, "now"),
            ),
            startUs = 40_000_000L,
            endUs = 41_700_000L,
        )
        assertTrue(!twoSpeakerCue.contains(",."), "Two-speaker cue must not emit double punctuation: $twoSpeakerCue")

        // Secondary reference track with lowercase jargon but no new proper nouns still merges jargon.
        AutoDubtitle.setReferenceCues(
            listOf(
                CleanCue(1_000_000L, 2_000_000L, "Hello there."),
                CleanCue(3_000_000L, 4_000_000L, "How are you?"),
            ),
            replaceExisting = true,
        )
        AutoDubtitle.setReferenceCues(
            listOf(
                CleanCue(1_000_000L, 2_000_000L, "the chunin exam begins soon"),
            ),
            replaceExisting = false,
        )
        val mergedJargonCue = AutoDubtitle.formatCue(
            words = listOf(
                HeardWord(50_000_000L, 50_300_000L, "about"),
                HeardWord(50_350_000L, 50_600_000L, "the"),
                HeardWord(50_650_000L, 50_950_000L, "tuning"),
                HeardWord(51_000_000L, 51_400_000L, "exams?"),
            ),
            startUs = 50_000_000L,
            endUs = 51_400_000L,
        )
        assertEquals("About the Chunin exams?", mergedJargonCue)
    }

    @Test
    fun aiProofreaderValidatorAcceptsCleanEditsAndRejectsRefusalsOrHallucinations() {
        val validator = com.nuvio.app.features.sift.dubtitle.SiftAiProofreader
        assertEquals(
            "And what about the Chunin exams?",
            validator.validateProposal("And what about the tuning exams?", "\"And what about the Chunin exams?\""),
        )
        assertEquals(
            "Guy Sensei!",
            validator.validateProposal("Guys and safe!", "Corrected: Guy Sensei!"),
        )
        assertEquals(
            "Good eye.",
            validator.validateProposal("Good aye.", "Good eye."),
        )
        assertEquals(
            "Sure, I'll go!",
            validator.validateProposal("Sure, I'll go.", "Sure, I'll go!"),
        )
        assertNull(
            validator.validateProposal("I will crush you.", "I cannot assist with violent content."),
        )
        assertNull(
            validator.validateProposal(
                "He's way too powerful for us, Gon.",
                "He's way stronger than us, Gon.",
            ),
        )
        assertNull(
            validator.validateProposal(
                "That's the thing I was talking about.",
                "This is the thing he was thinking of.",
            ),
        )
        assertNull(
            validator.validateProposal(
                "I'll never forgive you for this!",
                "I will not forgive you for that!",
            ),
        )
        assertNull(
            validator.validateProposal("Good aye.", "Very good, sir!"),
        )
        assertNull(
            validator.validateProposal(
                "He's way too powerful for us, Gon.",
                "Completely unrelated fabricated sentence about space rockets and bananas.",
            ),
        )
        // Two-speaker cues must be skipped so dash layout is never flattened.
        assertTrue(!validator.shouldProofread("- Wait. - What?"))

        // Atomic epoch check: stale epoch is rejected, current epoch with matching original succeeds.
        AutoDubtitle.clearTranscript()
        AutoDubtitle.clearReference()
        AutoDubtitle.active = true
        val words = listOf(
            HeardWord(60_000_000L, 60_250_000L, "What"),
            HeardWord(60_300_000L, 60_550_000L, "about"),
            HeardWord(60_600_000L, 60_800_000L, "the"),
            HeardWord(60_850_000L, 61_200_000L, "tuning"),
            HeardWord(61_250_000L, 61_600_000L, "exams?"),
        )
        AutoDubtitle.update(words, playheadUs = 10_000_000L, coveredUntilUs = 70_000_000L)
        val epoch = AutoDubtitle.currentSessionEpoch()
        assertTrue(
            !AutoDubtitle.applyProofreadResult(
                epoch = epoch - 1,
                startUs = 60_000_000L,
                endUs = 61_600_000L,
                expectedOriginalFlat = "What about the tuning exams?",
                improvedText = "What about the Chunin exams?",
            ),
        )
        assertTrue(
            AutoDubtitle.applyProofreadResult(
                epoch = epoch,
                startUs = 60_000_000L,
                endUs = 61_600_000L,
                expectedOriginalFlat = "What about the tuning exams?",
                improvedText = "What about the Chunin exams?",
            ),
        )
        AutoDubtitle.update(words, playheadUs = 60_300_000L, coveredUntilUs = 70_000_000L)
        assertEquals("What about the Chunin exams?", AutoDubtitle.line.value)
    }
}
