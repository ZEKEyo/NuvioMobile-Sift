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

    SettingsSwitchRow(
        title = "Remove Profanity (Nuvio Sift)",
        description = "Censors swear words in addon and built-in subtitles as ****.",
        checked = removeProfanity,
        enabled = enabled,
        isTablet = isTablet,
        onCheckedChange = SiftPreferencesRepository::setRemoveProfanity,
    )
}
