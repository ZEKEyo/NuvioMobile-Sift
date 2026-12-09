package com.nuvio.app.features.sift

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProfanityMatcherTest {

    @Test
    fun standardFilterCensorsModerateAndStrongWordsOnly() {
        val matcher = ProfanityMatcher.standard()

        assertEquals("What the **** is this ****?", matcher.censor("What the fuck is this shit?"))
        assertEquals("You *******!", matcher.censor("You asshole!"))
        assertEquals("That's ********!", matcher.censor("That's bullshit!"))
        assertEquals("Stop ******* around", matcher.censor("Stop fuckin' around"))
        assertEquals("He's a *****!", matcher.censor("He's a bitch!"))
        // Exact word boundaries: innocent substrings must stay untouched
        assertEquals("classic assassin cocktail", matcher.censor("classic assassin cocktail"))
        // Mild and blasphemy stay untouched under standard()
        assertEquals("Damn, oh my god, what the hell", matcher.censor("Damn, oh my god, what the hell"))
    }

    @Test
    fun mildAndBlasphemyWorkWhenEnabled() {
        val matcher = ProfanityMatcher(mild = true, moderate = true, strong = true, blasphemy = true)

        assertEquals("****, ** ** ***, what the ****", matcher.censor("Damn, oh my god, what the hell"))
        assertEquals("***** ******!", matcher.censor("Jesus Christ!"))
        assertEquals("He's a ******", matcher.censor("He's a badass"))
        assertEquals("classic pass", matcher.censor("classic pass"))
    }

    @Test
    fun alreadyMaskedSwearsAreDetected() {
        val matcher = ProfanityMatcher.standard()

        assertTrue(matcher.contains("f**k"))
        assertTrue(matcher.contains("sh*t"))
        assertTrue(matcher.contains("b*tch"))
        assertTrue(matcher.contains("b!#ch"))
        assertTrue(matcher.contains("****"))
        assertEquals("What the ****!", matcher.censor("What the f**k!"))
        assertFalse(matcher.contains("No!Way"))
        assertFalse(matcher.contains("hello*"))
    }

    @Test
    fun singleQuotesAroundSwearArePreserved() {
        val matcher = ProfanityMatcher.standard()
        assertEquals("He said '****' loudly", matcher.censor("He said 'fuck' loudly"))
    }

    @Test
    fun srtCensorPreservesTimestampsAndHtmlTags() {
        val srt = """
            1
            00:00:01,000 --> 00:00:04,000
            <i>What the fuck</i> is going on?

            2
            00:00:05,000 --> 00:00:08,000
            Everything is fine here.
        """.trimIndent()

        val censored = SiftSubtitleCensor.censorFile(srt)
        assertTrue(censored.contains("00:00:01,000 --> 00:00:04,000"))
        assertTrue(censored.contains("<i>What the ****</i> is going on?"))
        assertTrue(censored.contains("Everything is fine here."))
    }

    @Test
    fun assCensorPreservesHeadersStylesAndOverrideTags() {
        val ass = """
            [Script Info]
            Title: Test Shit Movie

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.00,0:00:04.00,Default,,0,0,0,,{\i1}Holy shit!{\i0}
        """.trimIndent()

        val censored = SiftSubtitleCensor.censorFile(ass)
        assertTrue(censored.contains("Title: Test Shit Movie"))
        assertTrue(censored.contains("""Dialogue: 0,0:00:01.00,0:00:04.00,Default,,0,0,0,,{\i1}Holy ****!{\i0}"""))
    }

    @Test
    fun cleanCueParsesSrtAndJoinsMarkerSplits() {
        val m = ProfanityMatcher.MUTE_MARK
        val srt = """
            1
            00:00:01,000 --> 00:00:02,000
            What the ****

            2
            00:00:02,010 --> 00:00:03,000
            What the $m****
        """.trimIndent()

        val cues = CleanCue.parse(srt)
        assertEquals(1, cues.size)
        assertEquals(1_000_000L, cues[0].startUs)
        assertEquals(3_000_000L, cues[0].endUs)
        assertEquals("What the ****", cues[0].text)
        assertEquals(1, cues[0].markerSpans.size)
    }
}
