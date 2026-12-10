package com.nuvio.app.features.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.audiosync.SubtitleSyncStatus
import com.nuvio.app.features.audiosync.ensureAudioSyncInitialized
import com.nuvio.app.features.sift.SiftDiagnostics
import com.nuvio.app.features.sift.SiftPreferencesRepository

@Composable
internal fun SiftPlaybackSettingsRows(
    isTablet: Boolean,
    enabled: Boolean,
) {
    ensureAudioSyncInitialized()
    val settings by remember {
        SiftPreferencesRepository.ensureLoaded()
        SiftPreferencesRepository.settings
    }.collectAsStateWithLifecycle()
    val model by SubtitleSyncStatus.speechModel.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current

    SettingsNavigationRow(
        title = "Use recommended settings (Nuvio Sift)",
        description = "Turns on Remove Profanity, word-exact audio listening, noisy-scene safety, dubtitles, " +
            "anime dub preference, and last-used memory. Download the speech model below for word-exact muting.",
        enabled = enabled,
        isTablet = isTablet,
        trailingContent = { ValueBox(text = "Apply") },
        onClick = {
            SiftPreferencesRepository.applyRecommendedSettings()
            NuvioToastController.show("Recommended Nuvio Sift settings applied")
        },
    )
    SettingsGroupDivider(isTablet = isTablet)

    SettingsSwitchRow(
        title = "Remove Profanity (Nuvio Sift)",
        description = "Censors swear words in addon and built-in subtitles as **** and enables swear muting.",
        checked = settings.removeProfanity,
        enabled = enabled,
        isTablet = isTablet,
        onCheckedChange = SiftPreferencesRepository::setRemoveProfanity,
    )
    SettingsGroupDivider(isTablet = isTablet)

    SettingsSwitchRow(
        title = "Mute Swears (Nuvio Sift)",
        description = "Mutes swear words in the audio. With Listen to the audio on (and speech model downloaded), " +
            "only the swear word is muted; otherwise the whole line is muted.",
        checked = settings.muteSwears,
        enabled = enabled && settings.removeProfanity,
        isTablet = isTablet,
        onCheckedChange = SiftPreferencesRepository::setMuteSwears,
    )
    SettingsGroupDivider(isTablet = isTablet)

    SettingsSwitchRow(
        title = "Listen to the audio (Nuvio Sift)",
        description = when {
            model.downloaded -> "Speech model ready: listens ahead on-device and mutes only the swear word, not the whole line."
            else -> "Listens ahead on-device so only the swear word is muted. Download the English speech model below first."
        },
        checked = settings.listenToAudio,
        enabled = enabled && settings.removeProfanity && settings.muteSwears,
        isTablet = isTablet,
        onCheckedChange = SiftPreferencesRepository::setListenToAudio,
    )
    SettingsGroupDivider(isTablet = isTablet)

    SettingsNavigationRow(
        title = if (model.sizeMb > 0) "English speech model (${model.sizeMb} MB)" else "English speech model",
        description = when {
            model.downloading -> "Downloading speech model… ${(model.progress * 100).toInt()}%"
            model.downloaded -> "Downloaded and ready for word-exact muting and dubtitles."
            model.error != null -> "Download failed (${model.error}). Tap to retry."
            !model.supported -> "Speech model not available on this platform."
            else -> "Required for word-exact swear muting, subtitles-off listening, and dubtitle matching."
        },
        enabled = enabled && model.supported && !model.downloading,
        isTablet = isTablet,
        trailingContent = {
            ValueBox(
                text = when {
                    model.downloading -> "${(model.progress * 100).toInt()}%"
                    model.downloaded -> "Delete"
                    else -> "Download"
                },
            )
        },
        onClick = {
            if (model.downloaded) SubtitleSyncStatus.modelActions?.delete()
            else SubtitleSyncStatus.modelActions?.download()
        },
    )
    SettingsGroupDivider(isTablet = isTablet)

    SettingsSwitchRow(
        title = "Listen to everything (Nuvio Sift)",
        description = "Transcribes all dialogue so it also catches swears subtitles leave out and works with subtitles off. Uses more CPU.",
        checked = settings.listenToEverything,
        enabled = enabled && settings.removeProfanity && settings.muteSwears && settings.listenToAudio,
        isTablet = isTablet,
        onCheckedChange = SiftPreferencesRepository::setListenToEverything,
    )
    SettingsGroupDivider(isTablet = isTablet)

    SettingsSwitchRow(
        title = "Play it safe in noisy scenes (Nuvio Sift)",
        description = "When loud music or crowds hide where a swear lands, mutes the short line so nothing slips through.",
        checked = settings.noisySceneWholeLine,
        enabled = enabled && settings.removeProfanity && settings.muteSwears && settings.listenToAudio,
        isTablet = isTablet,
        onCheckedChange = SiftPreferencesRepository::setNoisySceneWholeLine,
    )
    SettingsGroupDivider(isTablet = isTablet)

    SettingsSwitchRow(
        title = "Give Sift a head start (Nuvio Sift)",
        description = "Briefly holds playback (up to 5 s) after a seek so Sift hears the next few lines before audio resumes.",
        checked = settings.headStart,
        enabled = enabled && settings.removeProfanity && settings.muteSwears && settings.listenToAudio,
        isTablet = isTablet,
        onCheckedChange = SiftPreferencesRepository::setHeadStart,
    )
    SettingsGroupDivider(isTablet = isTablet)

    SettingsSwitchRow(
        title = "Find dubtitles (Nuvio Sift)",
        description = "With English audio, compares English addon subtitles against spoken dialogue and badges each with its match %.",
        checked = settings.dubtitles,
        enabled = enabled,
        isTablet = isTablet,
        onCheckedChange = SiftPreferencesRepository::setDubtitles,
    )
    SettingsGroupDivider(isTablet = isTablet)

    SettingsSwitchRow(
        title = "Auto-switch to best dubtitle (Nuvio Sift)",
        description = "Automatically switches to a subtitle that matches the dub at 85%+ and syncs its timing.",
        checked = settings.dubtitleAutoSwitch,
        enabled = enabled && settings.dubtitles,
        isTablet = isTablet,
        onCheckedChange = SiftPreferencesRepository::setDubtitleAutoSwitch,
    )
    SettingsGroupDivider(isTablet = isTablet)

    SettingsSwitchRow(
        title = "Prefer English dub sources for anime (Nuvio Sift)",
        description = "Lists Dual Audio, Dub, and captioned web-rip sources first within each addon (never floating wrong episodes or sequels).",
        checked = settings.preferDubSources,
        enabled = enabled,
        isTablet = isTablet,
        onCheckedChange = SiftPreferencesRepository::setPreferDubSources,
    )
    SettingsGroupDivider(isTablet = isTablet)

    SettingsSwitchRow(
        title = "Remember last used source and subtitle (Nuvio Sift)",
        description = "For each show, floats the release and subtitle you picked last episode to the top, marked \"LAST USED\".",
        checked = settings.lastUsed,
        enabled = enabled,
        isTablet = isTablet,
        onCheckedChange = SiftPreferencesRepository::setLastUsed,
    )
    SettingsGroupDivider(isTablet = isTablet)

    SettingsNavigationRow(
        title = "Copy Sift diagnostics (Nuvio Sift)",
        description = "Copies a short log of recent audio tracks, dubtitle scores, and swear mute timings to your clipboard for troubleshooting.",
        enabled = enabled,
        isTablet = isTablet,
        trailingContent = { ValueBox(text = "Copy") },
        onClick = {
            clipboard.setText(AnnotatedString(SiftDiagnostics.dump()))
            NuvioToastController.show("Sift diagnostics copied to clipboard")
        },
    )
}
