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
        // Two-speaker cues and already-clean normal English lines must be skipped.
        assertTrue(!validator.shouldProofread("- Wait. - What?"))
        assertTrue(!validator.shouldProofread("Now he's apologizing to a turtle.", listOf("Naruto", "Sensei", "Lee")))
        assertTrue(!validator.shouldProofread("Did something happen to you?", listOf("Shinichi", "Izumi", "Migi", "Kana")))
        // Garbled unknown word ("Shamiti!") triggers proofreading!
        assertTrue(validator.shouldProofread("Shamiti!", listOf("Shinichi", "Izumi", "Migi", "Kana")))

        // Real Naruto Ep 22 & Parasyte Ep 13 hallucinated insertions / character swaps MUST ALL BE REJECTED!
        val narutoCtx = setOf("Naruto", "Sasuke", "Lee", "Kakashi", "Hatake", "Sensei", "Genin", "Chunin")
        val parasyteCtx = setOf("Shinichi", "Izumi", "Migi", "Kana")
        assertNull(validator.validateProposal("Now he's apologizing to a turtle.", "Now he's apologizing to a turtle, Sensei.", narutoCtx))
        assertNull(validator.validateProposal("Well, excuse me for not noticing his greatness.", "Well, excuse me for not noticing his greatness. Lee", narutoCtx))
        assertNull(validator.validateProposal("Now for your punishment.", "Now for your punishment, Sensei!", narutoCtx))
        assertNull(validator.validateProposal("Uh all the Sensei.", "Uh all the Sensei-sensei.", narutoCtx))
        assertNull(validator.validateProposal("Do I know Kakashi?", "Do I know Hatake Kakashi?", narutoCtx))
        assertNull(validator.validateProposal("Forgive me, sir.", "Forgive me, Sensei.", narutoCtx))
        assertNull(validator.validateProposal("How are you doing, everybody?", "How are you doing, everyone?", narutoCtx))
        assertNull(validator.validateProposal("For her, I need to try to...", "For her, I need to try to Izumi-kun...", parasyteCtx))
        assertNull(validator.validateProposal("But I want to be able to mourn Kana's death.", "But I want to be able to mourn Migi's death.", parasyteCtx))
        assertNull(validator.validateProposal("It would be too late to catch him now anyway.", "It would be too late to catch Izumi now anyway.", parasyteCtx))
        assertNull(validator.validateProposal("Did something happen to you?", "Did something happen to you, Izumi-kun?", parasyteCtx))

        // Genuine ASR repairs MUST PASS!
        assertEquals("Dancing Leaf Shadow.", validator.validateProposal("Dancing leaf shadow.", "Dancing Leaf Shadow.", narutoCtx))
        assertEquals(
            "A ninja's actions always speak louder than words.",
            validator.validateProposal("A Ninjas actions always speak louder than words.", "A ninja's actions always speak louder than words.", narutoCtx),
        )
        assertEquals("Shinichi!", validator.validateProposal("Shamiti!", "Shinichi!", parasyteCtx))
        assertEquals("Sasuke.", validator.validateProposal("Sasuke.", "Sasuke", narutoCtx))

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

    @Test
    fun realNarutoAndParasyteTranscriptEdgeCasesAreFixedDeterministically() {
        AutoDubtitle.clearTranscript()
        AutoDubtitle.clearReference()
        AutoDubtitle.active = true
        AutoDubtitle.setShowGlossary(listOf("Shinichi", "Izumi", "Migi", "Kana", "Lee", "Kakashi"))

        // Coarse phonetic cast matching: "Shamiti!" -> "Shinichi!" automatically without any LLM.
        val shamiti = AutoDubtitle.formatCue(
            words = listOf(HeardWord(10_000_000L, 10_600_000L, "Shamiti!")),
            startUs = 10_000_000L,
            endUs = 10_600_000L,
        )
        assertEquals("Shinichi!", shamiti)

        val refiner = com.nuvio.app.features.sift.dubtitle.SiftSentenceRefiner
        // Missing -ness derivational cap strip ("Sadness" -> "sadness") & case-insensitive "Super Bowl haircut".
        assertEquals("Don't want to forget what sadness feels like.", refiner.refine("Don't want to forget what Sadness feels like."))
        assertEquals(
            "Same super bowl haircut and even bushier eyebrows.",
            refiner.refine("Same Super Bowl haircut and even pushier eyebrows."),
        )
        assertEquals("Guy Sensei!", refiner.refine("Guys sense!", episodeJargon = setOf("sensei")))
        assertEquals("Hi, Lee!", refiner.refine("Highly!", allowedProperNounsLower = setOf("lee")))
        assertEquals("That's where Lee gets it from.", refiner.refine("That that's where Lee gets it from."))
        assertEquals("If that man turns out to be a police officer or someone", refiner.refine("If that man turns out to be a police officer, officer or someone"))
        assertEquals("What are you doing, brat!", refiner.refine("What you're doing, brat!"))

        // Contextual recent-cue echo repair ("lab rats" -> "Lap rats." becomes "Lab rats.")
        val echoWords = listOf(
            HeardWord(20_000_000L, 20_300_000L, "We'll"),
            HeardWord(20_350_000L, 20_550_000L, "be"),
            HeardWord(20_600_000L, 20_850_000L, "made"),
            HeardWord(20_900_000L, 21_100_000L, "into"),
            HeardWord(21_150_000L, 21_400_000L, "lab"),
            HeardWord(21_450_000L, 21_800_000L, "rats."),
            HeardWord(22_600_000L, 22_900_000L, "Lap"),
            HeardWord(22_950_000L, 23_350_000L, "rats."),
        )
        AutoDubtitle.update(echoWords, playheadUs = 22_700_000L, coveredUntilUs = 30_000_000L)
        assertEquals("Lab rats.", AutoDubtitle.line.value)

        // 2-word chunk-overlap phrase stutter ("the body the body mass") collapses cleanly.
        val stutterWords = listOf(
            HeardWord(30_000_000L, 30_200_000L, "I"),
            HeardWord(30_250_000L, 30_450_000L, "need"),
            HeardWord(30_500_000L, 30_700_000L, "the"),
            HeardWord(30_750_000L, 31_000_000L, "body"),
            HeardWord(31_050_000L, 31_250_000L, "the"),
            HeardWord(31_300_000L, 31_550_000L, "body"),
            HeardWord(31_600_000L, 31_950_000L, "mass."),
        )
        AutoDubtitle.update(stutterWords, playheadUs = 30_300_000L, coveredUntilUs = 40_000_000L)
        assertEquals("I need the body mass.", AutoDubtitle.line.value)

        // SpeechSegmenter.flushOrDeferUnfinished discards mid-sentence chunk-edge speech and returns startFrame.
        var emitted = 0
        val seg = com.nuvio.app.features.audiosync.asr.SpeechSegmenter(
            speechThreshold = 0.36f,
            onsetThreshold = 0.55f,
            prerollFrames = 2,
            tailFrames = 2,
            hangoverFrames = 8,
            minSpeechFrames = 2,
        ) { _, _ -> emitted++ }
        val frameSamples = FloatArray(com.nuvio.app.features.audiosync.SileroVad.CHUNK_SAMPLES)
        seg.onChunk(100, frameSamples, 0.9f)
        seg.onChunk(101, frameSamples, 0.9f)
        seg.onChunk(102, frameSamples, 0.9f)
        val deferredFrame = seg.flushOrDeferUnfinished()
        assertEquals(100, deferredFrame)
        assertEquals(0, emitted)

        // Selecting Auto-generated dubtitle (AI) MUST stay pinned to English ("en") and selected,
        // never falling back to a built-in Unknown track or Off/unselected!
        val unknownBuiltIn = com.nuvio.app.features.player.SubtitleTrack(
            index = 0,
            id = "sub-0",
            label = "Track 1",
            language = "und",
            isSelected = true,
        )
        val langKey = com.nuvio.app.features.player.selectedSubtitleLanguageKey(
            subtitleTracks = listOf(unknownBuiltIn),
            selectedSubtitleIndex = -1,
            selectedAddonSubtitle = AutoDubtitle.ADDON_SUBTITLE,
        )
        val optId = com.nuvio.app.features.player.selectedSubtitleOptionId(
            subtitleTracks = listOf(unknownBuiltIn),
            selectedSubtitleIndex = -1,
            selectedAddonSubtitle = AutoDubtitle.ADDON_SUBTITLE,
        )
        assertEquals("en", langKey)
        assertTrue(optId != null && optId.contains(AutoDubtitle.URL))

        // Parakeet TDT per-stream BPE hotword encoder splits anime names cleanly into valid subwords.
        val sampleVocab = setOf("\u2581J", "ir", "a", "i", "y", "\u2581T", "s", "un", "ade", "\u2581R", "in", "ne", "gan")
        val encoder = com.nuvio.app.features.audiosync.asr.AsrHotwordEncoder(sampleVocab)
        assertEquals("\u2581J ir a i y a", encoder.encodePhrase("Jiraiya"))
        assertEquals("\u2581T s un ade/\u2581R in ne gan", encoder.encode(listOf("Tsunade", "Rinnegan")))
        assertTrue("Shinichi" in AutoDubtitle.currentAsrHotwords())
    }
}
