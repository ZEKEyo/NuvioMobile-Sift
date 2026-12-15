package com.nuvio.app.features.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.audiosync.SubtitleSyncStatus
import com.nuvio.app.features.audiosync.ensureAudioSyncInitialized
import com.nuvio.app.features.player.PlayerSettingsRepository
import com.nuvio.app.features.sift.SiftDiagnostics
import com.nuvio.app.features.sift.SiftPreferencesRepository

internal fun LazyListScope.nuvioSiftSettingsContent(isTablet: Boolean) {
    item(key = "nuvio_sift_settings") {
        NuvioSiftSettingsPage(isTablet = isTablet)
    }
}

@Composable
internal fun NuvioSiftSettingsPage(isTablet: Boolean) {
    ensureAudioSyncInitialized()
    val playerSettings by remember {
        PlayerSettingsRepository.ensureLoaded()
        PlayerSettingsRepository.uiState
    }.collectAsStateWithLifecycle()
    val settings by remember {
        SiftPreferencesRepository.ensureLoaded()
        SiftPreferencesRepository.settings
    }.collectAsStateWithLifecycle()
    val model by SubtitleSyncStatus.speechModel.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current
    val enabled = !playerSettings.externalPlayerEnabled

    Column(verticalArrangement = Arrangement.spacedBy(if (isTablet) 18.dp else 12.dp)) {
        // 1. Quick Setup
        SettingsSection(title = "Quick Setup", isTablet = isTablet) {
            SettingsGroup(isTablet = isTablet) {
                SettingsNavigationRow(
                    title = "Use recommended settings",
                    description = "Turns on Remove Profanity, Listen to everything, Head start, anime profanity off, " +
                        "anime-only dubtitles (80%+ auto-switch), anime dub preference, last-used memory, and audio subtitle sync.",
                    enabled = enabled,
                    isTablet = isTablet,
                    trailingContent = { ValueBox(text = "Apply") },
                    onClick = {
                        SiftPreferencesRepository.applyRecommendedSettings()
                        com.nuvio.app.features.audiosync.AudioSyncSettings.setFallbackEnabled(true)
                        NuvioToastController.show("Recommended Nuvio Sift settings applied")
                    },
                )
                SettingsGroupDivider(isTablet = isTablet)
                SettingsNavigationRow(
                    title = if (model.sizeMb > 0) "English speech model (${model.sizeMb} MB)" else "English speech model",
                    description = when {
                        model.downloading -> "Downloading speech model… ${(model.progress * 100).toInt()}%"
                        model.downloaded -> "Downloaded and ready for word-exact profanity muting and dubtitles."
                        model.error != null -> "Download failed (${model.error}). Tap to retry."
                        !model.supported -> "Speech model not available on this platform."
                        else -> "Required for word-exact profanity muting, subtitles-off listening, and dubtitle matching."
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
            }
        }

        // 2. Profanity Filter
        SettingsSection(title = "Profanity Filter", isTablet = isTablet) {
            SettingsGroup(isTablet = isTablet) {
                SettingsSwitchRow(
                    title = "Remove Profanity",
                    description = "Censors profanity in addon and built-in subtitles as **** and enables profanity muting.",
                    checked = settings.removeProfanity,
                    enabled = enabled,
                    isTablet = isTablet,
                    onCheckedChange = SiftPreferencesRepository::setRemoveProfanity,
                )
                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = "Mute Profanity",
                    description = "Mutes profanity in the audio. With Listen to the audio on (and speech model downloaded), " +
                        "only the profanity word is muted; otherwise the whole line is muted.",
                    checked = settings.muteSwears,
                    enabled = enabled && settings.removeProfanity,
                    isTablet = isTablet,
                    onCheckedChange = SiftPreferencesRepository::setMuteSwears,
                )
                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = "Listen to the audio",
                    description = when {
                        model.downloaded -> "Speech model ready: listens ahead on-device and mutes only the profanity word, not the whole line."
                        else -> "Listens ahead on-device so only the profanity word is muted. Download the English speech model above first."
                    },
                    checked = settings.listenToAudio,
                    enabled = enabled && settings.removeProfanity && settings.muteSwears,
                    isTablet = isTablet,
                    onCheckedChange = SiftPreferencesRepository::setListenToAudio,
                )
                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = "Listen to everything",
                    description = "Transcribes all dialogue so it also catches profanity subtitles leave out and works with subtitles off. Uses more CPU.",
                    checked = settings.listenToEverything,
                    enabled = enabled && settings.removeProfanity && settings.muteSwears && settings.listenToAudio,
                    isTablet = isTablet,
                    onCheckedChange = SiftPreferencesRepository::setListenToEverything,
                )
                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = "Play it safe in noisy scenes",
                    description = "When loud music or crowds hide where profanity lands, mutes the short line so nothing slips through.",
                    checked = settings.noisySceneWholeLine,
                    enabled = enabled && settings.removeProfanity && settings.muteSwears && settings.listenToAudio,
                    isTablet = isTablet,
                    onCheckedChange = SiftPreferencesRepository::setNoisySceneWholeLine,
                )
                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = "Give Sift a head start",
                    description = "Briefly holds playback (up to 5 s) after a seek so Sift hears the next few lines before audio resumes.",
                    checked = settings.headStart,
                    enabled = enabled && settings.removeProfanity && settings.muteSwears && settings.listenToAudio,
                    isTablet = isTablet,
                    onCheckedChange = SiftPreferencesRepository::setHeadStart,
                )
                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = "Disable profanity filter for anime",
                    description = "Turns off profanity censoring and muting on anime. Dubtitles and AI Auto-Dubtitle run independently and are never affected by profanity settings.",
                    checked = settings.disableProfanityForAnime,
                    enabled = enabled && settings.removeProfanity,
                    isTablet = isTablet,
                    onCheckedChange = SiftPreferencesRepository::setDisableProfanityForAnime,
                )
            }
        }

        // 3. Dubtitles & Subtitles
        SettingsSection(title = "Dubtitles & Subtitles", isTablet = isTablet) {
            SettingsGroup(isTablet = isTablet) {
                SettingsNavigationRow(
                    title = "Dubtitle status & requirements",
                    description = when {
                        model.downloading -> "Downloading English speech model (${(model.progress * 100).toInt()}%)… Profanity Filter is NOT required."
                        model.downloaded -> "Ready: English speech model is installed. Works completely on its own — Profanity Filter and Audio Sync can both be OFF."
                        !model.supported -> "Speech model not available on this platform."
                        else -> "Only needs the English speech model (Profanity Filter is NOT required). Tap to download it now."
                    },
                    enabled = enabled && model.supported && !model.downloading && !model.downloaded,
                    isTablet = isTablet,
                    trailingContent = {
                        ValueBox(
                            text = when {
                                model.downloading -> "${(model.progress * 100).toInt()}%"
                                model.downloaded -> "Ready"
                                else -> "Download"
                            },
                        )
                    },
                    onClick = {
                        if (!model.downloaded) SubtitleSyncStatus.modelActions?.download()
                    },
                )
                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = "Find dubtitles",
                    description = "Compares built-in MKV and addon English subtitles against spoken dialogue (plus enables AI Auto-generated dubtitle). Independent of Profanity Filter.",
                    checked = settings.dubtitles,
                    enabled = enabled,
                    isTablet = isTablet,
                    onCheckedChange = SiftPreferencesRepository::setDubtitles,
                )
                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = "Only match dubtitles on anime",
                    description = "Skips dubtitle hunting and the corner progress meter on live-action movies and non-anime shows.",
                    checked = settings.dubtitlesAnimeOnly,
                    enabled = enabled && settings.dubtitles,
                    isTablet = isTablet,
                    onCheckedChange = SiftPreferencesRepository::setDubtitlesAnimeOnly,
                )
                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = "Auto-switch to best dubtitle",
                    description = "Automatically switches to a subtitle that matches the dub at 80%+ and syncs its timing.",
                    checked = settings.dubtitleAutoSwitch,
                    enabled = enabled && settings.dubtitles,
                    isTablet = isTablet,
                    onCheckedChange = SiftPreferencesRepository::setDubtitleAutoSwitch,
                )
                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = "Save & share AI dubtitles",
                    description = "Automatically saves completed AI dubtitles to the shared Sift Dubtitle Cache so future watches get instant dubtitles.",
                    checked = settings.shareAiDubtitles,
                    enabled = enabled && settings.dubtitles,
                    isTablet = isTablet,
                    onCheckedChange = SiftPreferencesRepository::setShareAiDubtitles,
                )
                SettingsGroupDivider(isTablet = isTablet)
                val options = SiftPreferencesRepository.SUBTITLES_PER_ADDON_OPTIONS
                val limitLabel = if (settings.subtitlesPerAddon == 0) "All" else settings.subtitlesPerAddon.toString()
                SettingsNavigationRow(
                    title = "Subtitles per addon",
                    description = "Maximum subtitles listed per addon for each language (built-in, Sift, Last used, and matched dubtitles always show). Tap to change.",
                    enabled = enabled,
                    isTablet = isTablet,
                    trailingContent = { ValueBox(text = limitLabel) },
                    onClick = {
                        val idx = options.indexOf(settings.subtitlesPerAddon)
                        val next = options[(idx + 1) % options.size]
                        SiftPreferencesRepository.setSubtitlesPerAddon(next)
                    },
                )
                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = "Show presumed incorrect subtitles",
                    description = "Off by default: hides addon subtitles whose episode or season does not appear to match the playing episode.",
                    checked = settings.showPresumedIncorrectSubtitles,
                    enabled = enabled,
                    isTablet = isTablet,
                    onCheckedChange = SiftPreferencesRepository::setShowPresumedIncorrectSubtitles,
                )
            }
        }

        // 4. Sources & Memory
        SettingsSection(title = "Sources & Memory", isTablet = isTablet) {
            SettingsGroup(isTablet = isTablet) {
                SettingsSwitchRow(
                    title = "Prefer English dub sources for anime",
                    description = "Lists Dual Audio, Dub, and captioned web-rip sources first within each addon (never floating wrong episodes or sequels).",
                    checked = settings.preferDubSources,
                    enabled = enabled,
                    isTablet = isTablet,
                    onCheckedChange = SiftPreferencesRepository::setPreferDubSources,
                )
                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = "Remember last used source and subtitle",
                    description = "For each show, floats the release and subtitle you picked last episode to the top, marked \"LAST USED\".",
                    checked = settings.lastUsed,
                    enabled = enabled,
                    isTablet = isTablet,
                    onCheckedChange = SiftPreferencesRepository::setLastUsed,
                )
            }
        }

        // 5. Diagnostics
        SettingsSection(title = "Diagnostics", isTablet = isTablet) {
            SettingsGroup(isTablet = isTablet) {
                SettingsNavigationRow(
                    title = "Copy Sift diagnostics",
                    description = "Copies a short log of recent audio tracks, anime detection, dubtitle scores, and profanity mute timings to your clipboard.",
                    enabled = true,
                    isTablet = isTablet,
                    trailingContent = { ValueBox(text = "Copy") },
                    onClick = {
                        clipboard.setText(AnnotatedString(SiftDiagnostics.dump()))
                        NuvioToastController.show("Sift diagnostics copied to clipboard")
                    },
                )
                SettingsGroupDivider(isTablet = isTablet)
                val lastAiSrt = com.nuvio.app.features.sift.dubtitle.AutoDubtitle.lastExportedSrt
                SettingsNavigationRow(
                    title = "Copy last AI dubtitle (.srt)",
                    description = if (lastAiSrt != null) {
                        "Copies the last generated AI dubtitle SRT transcript to your clipboard."
                    } else {
                        "Watch an episode with Auto-generated dubtitle (AI) enabled to capture an SRT file."
                    },
                    enabled = lastAiSrt != null,
                    isTablet = isTablet,
                    trailingContent = { ValueBox(text = if (lastAiSrt != null) "Copy SRT" else "None") },
                    onClick = {
                        val srt = com.nuvio.app.features.sift.dubtitle.AutoDubtitle.lastExportedSrt
                            ?: com.nuvio.app.features.sift.dubtitle.AutoDubtitle.exportSrt().first.takeIf { it.isNotBlank() }
                        if (srt != null) {
                            clipboard.setText(AnnotatedString(srt))
                            NuvioToastController.show("AI dubtitle (.srt) copied to clipboard")
                        }
                    },
                )
            }
        }
    }
}
