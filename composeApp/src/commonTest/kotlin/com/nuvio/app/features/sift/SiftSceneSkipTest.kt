package com.nuvio.app.features.sift

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SiftSceneSkipTest {

    @Test
    fun detectsStrongSexualSdhAndIgnoresCombatPanting() {
        val cues = listOf(
            // Combat scene with [panting] -> MUST NOT trigger!
            CleanCue(10_000_000L, 12_000_000L, "He's bleeding, grab the gun!"),
            CleanCue(13_000_000L, 15_000_000L, "[panting]"),
            CleanCue(16_000_000L, 18_000_000L, "[heavy breathing]"),
            CleanCue(19_000_000L, 21_000_000L, "Keep running, the enemy is behind us!"),
            // Genuine adult scene SDH -> MUST trigger!
            CleanCue(120_000_000L, 123_000_000L, "[moaning softly]"),
            CleanCue(126_000_000L, 129_000_000L, "We have to leave town tomorrow."),
            CleanCue(132_000_000L, 136_000_000L, "[bed squeaking]"),
        )
        val detected = SiftSceneSkip.detectFromSubtitles(cues)
        assertEquals(1, detected.size)
        val seg = detected.first()
        assertTrue(seg.startMs in 117_000L..120_000L)
        assertTrue(seg.endMs >= 138_000L)
        assertEquals(SceneSkipCategory.SEX, seg.categoryEnum)
    }

    @Test
    fun parsesMovieContentFilterAndVideoSkipLines() {
        val sample = """
            # MovieContentFilter sample
            00:12:34 - 00:13:18 | Nudity | Brief shower scene
            01:02:10.500 --> 01:03:05.000, sex
        """.trimIndent()
        val parsed = SiftSceneSkip.parseSkipFile(sample)
        assertEquals(2, parsed.size)
        assertEquals(SceneSkipCategory.NUDITY, parsed[0].categoryEnum)
        assertEquals(754_000L, parsed[0].startMs)
        assertEquals(798_000L, parsed[0].endMs)
        assertEquals("Brief shower scene", parsed[0].note)
        assertEquals(SceneSkipCategory.SEX, parsed[1].categoryEnum)
    }

    @Test
    fun promptAutoSkipAndHideMuteModesWorkWithMissedDialogue() {
        SiftSceneSkip.clearAll()
        SiftSceneSkip.prepareForContent("tt9999999", fetchCommunity = false)
        val cues = listOf(
            CleanCue(60_000_000L, 63_000_000L, "[moaning]"),
            CleanCue(64_000_000L, 68_000_000L, "Meet me at the docks at midnight."),
            CleanCue(70_000_000L, 73_000_000L, "[kissing passionately]"),
        )
        SiftSceneSkip.setSubtitleCues(cues, detectClues = true)

        // 1. Prompt mode: 3 s before start shows upcoming prompt
        val promptSettings = SiftSettingsSnapshot(
            sceneSkipEnabled = true,
            sceneSkipAction = SceneSkipAction.PROMPT.id,
            sceneSkipAiSummary = false,
        )
        val leadState = SiftSceneSkip.tick(55_500L, promptSettings)
        assertNotNull(leadState.upcomingPrompt)
        assertFalse(leadState.muteAudio)

        // 2. Hide + Mute mode: inside scene activates dark shield, mutes audio, and surfaces missed dialogue
        val hideSettings = promptSettings.copy(sceneSkipAction = SceneSkipAction.HIDE_MUTE.id)
        val hideState = SiftSceneSkip.tick(65_000L, hideSettings)
        assertNotNull(hideState.hiddenScene)
        assertTrue(hideState.muteAudio)
        assertTrue(hideState.activeMissedDialogue.any { it.contains("docks at midnight") })

        // 3. Auto-skip mode: seeks past endMs and displays post-skip summary card
        val autoSettings = promptSettings.copy(sceneSkipAction = SceneSkipAction.AUTO_SKIP.id)
        val autoState = SiftSceneSkip.tick(62_000L, autoSettings)
        assertNotNull(autoState.pendingAutoSeekMs)
        assertTrue(autoState.pendingAutoSeekMs!! >= 76_000L)
        assertNotNull(autoState.skippedSummaryCard)
        assertTrue(autoState.skippedSummaryCard!!.missedDialogue.any { it.contains("docks at midnight") })
        assertNotNull(SiftSceneSkip.consumePendingAutoSeek())
        assertNull(SiftSceneSkip.consumePendingAutoSeek())

        SiftSceneSkip.clearAll()
    }
}
