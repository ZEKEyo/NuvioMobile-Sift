package com.nuvio.app.features.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.features.sift.SiftPreferencesRepository

@Composable
internal fun SiftPlaybackSettingsRows(
    isTablet: Boolean,
    enabled: Boolean,
) {
    val removeProfanity by remember {
        SiftPreferencesRepository.ensureLoaded()
        SiftPreferencesRepository.removeProfanity
    }.collectAsStateWithLifecycle()
    val muteSwears by SiftPreferencesRepository.muteSwears.collectAsStateWithLifecycle()

    SettingsSwitchRow(
        title = "Remove Profanity (Nuvio Sift)",
        description = "Censors swear words in addon and built-in subtitles as ****.",
        checked = removeProfanity,
        enabled = enabled,
        isTablet = isTablet,
        onCheckedChange = SiftPreferencesRepository::setRemoveProfanity,
    )
    SettingsSwitchRow(
        title = "Mute Swears (Nuvio Sift)",
        description = "Mutes the audio while a subtitle line with a swear is on screen. " +
            "Needs Remove Profanity and a text subtitle turned on.",
        checked = muteSwears,
        enabled = enabled && removeProfanity,
        isTablet = isTablet,
        onCheckedChange = SiftPreferencesRepository::setMuteSwears,
    )
}
