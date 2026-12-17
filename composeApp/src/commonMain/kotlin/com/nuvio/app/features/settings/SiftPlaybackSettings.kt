package com.nuvio.app.features.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.audiosync.SubtitleSyncStatus
import com.nuvio.app.features.audiosync.ensureAudioSyncInitialized
import com.nuvio.app.features.player.PlayerSettingsRepository
import com.nuvio.app.features.sift.SiftDiagnostics
import com.nuvio.app.features.sift.SiftLastUsed
import com.nuvio.app.features.sift.SiftPreferencesRepository
import com.nuvio.app.features.sift.clearAllSiftCacheKeepingModels
import com.nuvio.app.features.sift.clearSiftTempSubtitles
import com.nuvio.app.features.sift.dubtitle.DubtitleMemory
import com.nuvio.app.features.sift.dubtitle.SiftShowKnowledge
import com.nuvio.app.features.sift.formatSiftBytes
import com.nuvio.app.features.sift.readSiftStorageSnapshot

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
    var storageRefresh by remember { mutableIntStateOf(0) }
    val storage = remember(storageRefresh, model.proDownloaded, model.compactDownloaded, model.downloading) {
        readSiftStorageSnapshot()
    }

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
                        com.nuvio.app.features.audiosync.AudioSyncSettings.setSamplingMode(
                            com.nuvio.app.features.audiosync.AudioSamplingMode.HIGH,
                        )
                        NuvioToastController.show("Recommended Nuvio Sift settings applied")
                    },
                )
                SettingsGroupDivider(isTablet = isTablet)
                val proDownloading = model.downloading && model.downloadingTier == "pro"
                SettingsNavigationRow(
                    title = "Parakeet Pro speech model (${model.proSizeMb} MB · Recommended)",
                    description = when {
                        proDownloading -> "Downloading Parakeet Pro… ${(model.progress * 100).toInt()}%"
                        model.proDownloaded -> "Active unified model with native punctuation & high accuracy. Replaces the 74 MB Compact model completely."
                        model.error != null && model.downloadingTier == null -> "Last download failed (${model.error}). Tap to retry."
                        !model.supported -> "Speech model not available on this platform."
                        else -> "Single unified model for AI dubtitles, dubtitle matching, and profanity muting. Native punctuation & capitalization."
                    },
                    enabled = enabled && model.supported && !model.downloading,
                    isTablet = isTablet,
                    trailingContent = {
                        ValueBox(
                            text = when {
                                proDownloading -> "${(model.progress * 100).toInt()}%"
                                model.proDownloaded -> "Active · Delete"
                                else -> "Download"
                            },
                        )
                    },
                    onClick = {
                        if (model.proDownloaded) {
                            SubtitleSyncStatus.modelActions?.deletePro()
                            storageRefresh++
                        } else {
                            SubtitleSyncStatus.modelActions?.downloadPro()
                        }
                    },
                )
                SettingsGroupDivider(isTablet = isTablet)
                val compactDownloading = model.downloading && model.downloadingTier == "compact"
                SettingsNavigationRow(
                    title = "Zipformer Compact speech model (${model.compactSizeMb} MB · Lightweight)",
                    description = when {
                        compactDownloading -> "Downloading Compact model… ${(model.progress * 100).toInt()}%"
                        model.compactDownloaded && model.proDownloaded -> "Installed, but unused while Parakeet Pro is active. Safe to delete to free 74 MB."
                        model.compactDownloaded -> "Active lightweight fallback model. Upgrade to Parakeet Pro above for much better AI dubtitles."
                        !model.supported -> "Speech model not available on this platform."
                        else -> "Smaller fallback model. Not needed if Parakeet Pro is installed."
                    },
                    enabled = enabled && model.supported && !model.downloading,
                    isTablet = isTablet,
                    trailingContent = {
                        ValueBox(
                            text = when {
                                compactDownloading -> "${(model.progress * 100).toInt()}%"
                                model.compactDownloaded && !model.proDownloaded -> "Active · Delete"
                                model.compactDownloaded -> "Delete"
                                else -> "Download"
                            },
                        )
                    },
                    onClick = {
                        if (model.compactDownloaded) {
                            SubtitleSyncStatus.modelActions?.deleteCompact()
                            storageRefresh++
                        } else {
                            SubtitleSyncStatus.modelActions?.downloadCompact()
                        }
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
                        model.downloading -> "Downloading speech model (${(model.progress * 100).toInt()}%)… Profanity Filter is NOT required."
                        model.downloaded -> "Ready (${model.activeModelName}). Works completely on its own — Profanity Filter and Audio Sync can both be OFF."
                        !model.supported -> "Speech model not available on this platform."
                        else -> "Only needs a speech model (Parakeet Pro recommended; Profanity Filter is NOT required). Tap to download Parakeet Pro."
                    },
                    enabled = enabled && model.supported && !model.downloading && !model.downloaded,
                    isTablet = isTablet,
                    trailingContent = {
                        ValueBox(
                            text = when {
                                model.downloading -> "${(model.progress * 100).toInt()}%"
                                model.downloaded -> "Ready"
                                else -> "Download Pro"
                            },
                        )
                    },
                    onClick = {
                        if (!model.downloaded) SubtitleSyncStatus.modelActions?.downloadPro()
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
                val lifecycleOwner = LocalLifecycleOwner.current
                var proofreaderCode by remember {
                    mutableStateOf(com.nuvio.app.features.sift.dubtitle.SiftAiProofreader.statusCode())
                }
                DisposableEffect(lifecycleOwner) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_RESUME) {
                            proofreaderCode = com.nuvio.app.features.sift.dubtitle.SiftAiProofreader.statusCode()
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                }
                LaunchedEffect(proofreaderCode) {
                    if (proofreaderCode == "model_not_ready") {
                        while (proofreaderCode == "model_not_ready") {
                            delay(3_000L)
                            proofreaderCode = com.nuvio.app.features.sift.dubtitle.SiftAiProofreader.statusCode()
                        }
                    }
                }
                val proofreaderDesc = when (proofreaderCode) {
                    "available" -> "Ready (Apple Intelligence 3B on-device). Proofreads AI dubtitles 30–50 s ahead of playback using show cast & episode context — 100% free & offline."
                    "apple_intelligence_disabled" -> "Turn on Apple Intelligence in iOS Settings to enable free on-device 3B AI dubtitle proofreading."
                    "model_not_ready" -> "Apple Intelligence on-device model is still preparing in iOS Settings. Will activate automatically once ready."
                    "device_not_eligible" -> "This device does not support Apple Intelligence. Uses Sift's fast rule-based anime refiner instead."
                    "requires_ios26" -> "Requires iOS 26+ with Apple Intelligence. Uses Sift's fast rule-based anime refiner instead."
                    else -> "Available on iOS 26+ Apple Intelligence devices. Uses Sift's fast rule-based anime refiner on this device."
                }
                SettingsSwitchRow(
                    title = "On-device AI proofreader (Apple Intelligence)",
                    description = proofreaderDesc,
                    checked = settings.aiProofreader && proofreaderCode == "available",
                    enabled = enabled && settings.dubtitles && proofreaderCode == "available",
                    isTablet = isTablet,
                    onCheckedChange = SiftPreferencesRepository::setAiProofreader,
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

        // 3b. Scene Skipping (Adult Content — Flagship #3)
        SettingsSection(title = "Scene Skipping (Adult Content)", isTablet = isTablet) {
            SettingsGroup(isTablet = isTablet) {
                SettingsSwitchRow(
                    title = "Filter adult & nudity scenes",
                    description = "Skips or hides nudity and sex scenes using community timestamps, subtitle SDH clues, and your own in-player scene flags.",
                    checked = settings.sceneSkipEnabled,
                    enabled = enabled,
                    isTablet = isTablet,
                    onCheckedChange = SiftPreferencesRepository::setSceneSkipEnabled,
                )
                SettingsGroupDivider(isTablet = isTablet)
                val actionOptions = com.nuvio.app.features.sift.SceneSkipAction.entries
                val currentAction = com.nuvio.app.features.sift.SceneSkipAction.fromId(settings.sceneSkipAction)
                SettingsNavigationRow(
                    title = "When an adult scene starts",
                    description = "Choose between an on-screen Skip/Hide/Show prompt, automatic skipping with a missed-dialogue summary, or a dark muted shield.",
                    enabled = enabled && settings.sceneSkipEnabled,
                    isTablet = isTablet,
                    trailingContent = { ValueBox(text = currentAction.label) },
                    onClick = {
                        val idx = actionOptions.indexOf(currentAction)
                        val next = actionOptions[(idx + 1) % actionOptions.size]
                        SiftPreferencesRepository.setSceneSkipAction(next.id)
                    },
                )
                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = "Detect from subtitle clues (SDH)",
                    description = "Scans loaded subtitles for adult audio cues ([moaning], etc.) while ignoring combat or injury scenes.",
                    checked = settings.sceneSkipSubtitleClues,
                    enabled = enabled && settings.sceneSkipEnabled,
                    isTablet = isTablet,
                    onCheckedChange = SiftPreferencesRepository::setSceneSkipSubtitleClues,
                )
                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = "Community scene timestamps",
                    description = "Fetches and shares scene timestamps via the free Sift community hub so flagged scenes sync across your devices.",
                    checked = settings.sceneSkipCommunity,
                    enabled = enabled && settings.sceneSkipEnabled,
                    isTablet = isTablet,
                    onCheckedChange = SiftPreferencesRepository::setSceneSkipCommunity,
                )
                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = "AI summary of missed dialogue",
                    description = "Uses free on-device Apple Intelligence (iOS 26+) to summarize plot-relevant dialogue from skipped scenes in 1–2 family-friendly sentences.",
                    checked = settings.sceneSkipAiSummary,
                    enabled = enabled && settings.sceneSkipEnabled,
                    isTablet = isTablet,
                    onCheckedChange = SiftPreferencesRepository::setSceneSkipAiSummary,
                )
                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = "Experimental: Visual nudity scan (iPhone)",
                    description = "Samples frames 15–25 s ahead on iPhone using low-power skin/silhouette heuristics. Throttled for battery & thermal safety; experimental.",
                    checked = settings.sceneSkipVisualExperimental,
                    enabled = enabled && settings.sceneSkipEnabled,
                    isTablet = isTablet,
                    onCheckedChange = SiftPreferencesRepository::setSceneSkipVisualExperimental,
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
                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = "Finish time overlay",
                    description = "Shows when the movie or episode will finish (e.g. Ends 9:42 PM) adjusted for playback speed.",
                    checked = settings.showFinishTime,
                    enabled = enabled,
                    isTablet = isTablet,
                    onCheckedChange = SiftPreferencesRepository::setShowFinishTime,
                )
                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = "Seek-bar preview thumbnails",
                    description = "Shows a live preview frame and time delta while scrubbing the timeline.",
                    checked = settings.seekThumbnails,
                    enabled = enabled,
                    isTablet = isTablet,
                    onCheckedChange = SiftPreferencesRepository::setSeekThumbnails,
                )
                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = "Auto-skip dead links",
                    description = "Automatically switches to the next working source if a manually picked or auto-selected link fails to open.",
                    checked = settings.deadLinkSkip,
                    enabled = enabled,
                    isTablet = isTablet,
                    onCheckedChange = SiftPreferencesRepository::setDeadLinkSkip,
                )
            }
        }

        // 5. Storage & Cache
        SettingsSection(
            title = "Storage & Cache (${formatSiftBytes(storage.totalBytes)})",
            isTablet = isTablet,
        ) {
            SettingsGroup(isTablet = isTablet) {
                SettingsNavigationRow(
                    title = "Parakeet Pro speech model",
                    description = if (storage.parakeetBytes > 0L) {
                        "Using ${formatSiftBytes(storage.parakeetBytes)} · Active high-accuracy model."
                    } else {
                        "Not downloaded (${model.proSizeMb} MB when installed)."
                    },
                    enabled = !model.downloading && storage.parakeetBytes > 0L,
                    isTablet = isTablet,
                    trailingContent = {
                        ValueBox(text = if (storage.parakeetBytes > 0L) "Delete" else "0 B")
                    },
                    onClick = {
                        SubtitleSyncStatus.modelActions?.deletePro()
                        storageRefresh++
                        NuvioToastController.show("Parakeet Pro model deleted")
                    },
                )
                SettingsGroupDivider(isTablet = isTablet)
                SettingsNavigationRow(
                    title = "Zipformer Compact speech model",
                    description = if (storage.compactBytes > 0L) {
                        val extra = if (model.proDownloaded) " Unused while Parakeet Pro is installed." else ""
                        "Using ${formatSiftBytes(storage.compactBytes)}.$extra"
                    } else {
                        "Not downloaded (${model.compactSizeMb} MB lightweight fallback)."
                    },
                    enabled = !model.downloading && storage.compactBytes > 0L,
                    isTablet = isTablet,
                    trailingContent = {
                        ValueBox(text = if (storage.compactBytes > 0L) "Delete" else "0 B")
                    },
                    onClick = {
                        SubtitleSyncStatus.modelActions?.deleteCompact()
                        storageRefresh++
                        NuvioToastController.show("Zipformer Compact model deleted")
                    },
                )
                SettingsGroupDivider(isTablet = isTablet)
                SettingsNavigationRow(
                    title = "Temp subtitle files",
                    description = "${storage.tempSubtitleFiles} cached files (${formatSiftBytes(storage.tempSubtitleBytes)}). Censored & retimed temp files.",
                    enabled = storage.tempSubtitleFiles > 0,
                    isTablet = isTablet,
                    trailingContent = { ValueBox(text = if (storage.tempSubtitleFiles > 0) "Clear" else "Empty") },
                    onClick = {
                        val removed = clearSiftTempSubtitles()
                        storageRefresh++
                        NuvioToastController.show("Cleared $removed temp subtitle files")
                    },
                )
                SettingsGroupDivider(isTablet = isTablet)
                SettingsNavigationRow(
                    title = "Anime cast & learned glossaries",
                    description = "${storage.knowledgeShows} shows · ${storage.knowledgeTerms} character names & learned dubtitle corrections (${formatSiftBytes(storage.knowledgeBytes)}).",
                    enabled = storage.knowledgeShows > 0 || storage.knowledgeBytes > 0L,
                    isTablet = isTablet,
                    trailingContent = { ValueBox(text = if (storage.knowledgeShows > 0) "Clear" else "Empty") },
                    onClick = {
                        SiftShowKnowledge.clearAll()
                        storageRefresh++
                        NuvioToastController.show("Cleared anime cast & learned glossaries")
                    },
                )
                SettingsGroupDivider(isTablet = isTablet)
                val historyItems = storage.memoryEpisodes + storage.lastUsedEntries
                val historyBytes = storage.memoryBytes + storage.lastUsedBytes
                SettingsNavigationRow(
                    title = "Dubtitle scores & last-used history",
                    description = "${storage.memoryEpisodes} episode scores · ${storage.lastUsedEntries} last-used picks (${formatSiftBytes(historyBytes)}).",
                    enabled = historyItems > 0 || historyBytes > 0L,
                    isTablet = isTablet,
                    trailingContent = { ValueBox(text = if (historyItems > 0) "Clear" else "Empty") },
                    onClick = {
                        DubtitleMemory.clearAll()
                        SiftLastUsed.clearAll()
                        storageRefresh++
                        NuvioToastController.show("Cleared dubtitle scores & last-used history")
                    },
                )
                SettingsGroupDivider(isTablet = isTablet)
                SettingsNavigationRow(
                    title = "Clear all Sift cache (keeps speech model)",
                    description = "Clears temp subtitles, cast glossaries, dubtitle scores, and last-used history (${formatSiftBytes(storage.totalCacheBytes)}). Keeps your downloaded speech model.",
                    enabled = storage.totalCacheBytes > 0L || storage.tempSubtitleFiles > 0 || historyItems > 0 || storage.knowledgeShows > 0,
                    isTablet = isTablet,
                    trailingContent = { ValueBox(text = "Clear all") },
                    onClick = {
                        clearAllSiftCacheKeepingModels()
                        storageRefresh++
                        NuvioToastController.show("Cleared all Sift cache (kept speech model)")
                    },
                )
            }
        }

        // 6. Phone ↔ TV Companion & Remote
        SettingsSection(title = "TV Companion & Remote", isTablet = isTablet) {
            val companionState by com.nuvio.app.features.sift.SiftTvCompanionClient.uiState.collectAsStateWithLifecycle()
            SettingsGroup(isTablet = isTablet) {
                SettingsNavigationRow(
                    title = if (companionState.isConnected) {
                        "Connected: ${companionState.status?.deviceName ?: "Nuvio TV"}"
                    } else {
                        "Connect to Nuvio TV"
                    },
                    description = if (companionState.isConnected) {
                        "Browse independently while controlling what's playing on TV (${companionState.connectedAddress})."
                    } else {
                        "Enter your TV box's Wi-Fi IP (shown in Nuvio TV → Sift Settings) for the live Now Playing drawer and D-pad TV remote."
                    },
                    enabled = true,
                    isTablet = isTablet,
                    trailingContent = {
                        ValueBox(text = if (companionState.isConnected) "Now Playing" else "Connect")
                    },
                    onClick = {
                        if (companionState.isConnected) {
                            com.nuvio.app.features.sift.SiftTvCompanionClient.openNowPlaying()
                        } else {
                            com.nuvio.app.features.sift.SiftTvCompanionClient.openDevicePicker()
                        }
                    },
                )
                if (companionState.isConnected) {
                    SettingsGroupDivider(isTablet = isTablet)
                    SettingsNavigationRow(
                        title = "Open TV Remote (D-pad)",
                        description = "Control Up/Down/Left/Right/OK, Back, Home, and playback on your connected Nuvio TV box.",
                        enabled = true,
                        isTablet = isTablet,
                        trailingContent = { ValueBox(text = "Remote") },
                        onClick = { com.nuvio.app.features.sift.SiftTvCompanionClient.openTvRemote() },
                    )
                }
            }
        }

        // 7. Diagnostics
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
