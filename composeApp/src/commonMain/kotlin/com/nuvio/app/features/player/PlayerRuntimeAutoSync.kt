package com.nuvio.app.features.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.autosync.AutoSyncPlayerController
import com.nuvio.app.features.autosync.AutoSyncPreferencesRepository
import com.nuvio.app.features.autosync.AutoSyncSubtitleCandidate
import com.nuvio.app.features.sift.LastUsedMatcher
import com.nuvio.app.features.sift.SiftContentClassifier
import com.nuvio.app.features.sift.SiftDiagnostics
import com.nuvio.app.features.sift.SiftLastUsed
import com.nuvio.app.features.sift.dubtitle.DubtitleStatus
import kotlinx.coroutines.flow.collect

private fun List<AddonSubtitle>.toAutoSyncCandidates(
    headersByUrl: Map<String, Map<String, String>> = emptyMap(),
): List<AutoSyncSubtitleCandidate> =
    map { subtitle ->
        AutoSyncSubtitleCandidate(
            url = subtitle.url,
            language = subtitle.language,
            name = subtitle.addonName?.takeIf { it.isNotBlank() } ?: subtitle.display,
            headers = headersByUrl[subtitle.url].orEmpty(),
        )
    }

private fun PlayerScreenRuntime.externalSubtitleHeadersByUrl(): Map<String, Map<String, String>> =
    externalSubtitles.associate { it.url to it.headers.orEmpty() }

private fun PlayerScreenRuntime.currentAutoSyncCandidates(): List<AutoSyncSubtitleCandidate> =
    addonSubtitles.toAutoSyncCandidates(externalSubtitleHeadersByUrl())

internal fun PlayerScreenRuntime.configureAutoSyncController(
    controller: PlayerEngineController,
) {
    controller.setAutoSyncContent(
        contentType = activeAddonSubtitleType.takeIf { it.isNotBlank() },
        videoId = activeVideoId?.takeIf { it.isNotBlank() },
    )
    controller.setAutoSyncSubtitleCandidates(currentAutoSyncCandidates())
    controller.setAutoSyncAppliedListener { subtitleUrl, delayMs ->
        val appliedSubtitle = addonSubtitles.firstOrNull { it.url == subtitleUrl }
        selectedAddonSubtitleId = appliedSubtitle?.selectionKey ?: subtitleUrl
        selectedSubtitleIndex = -1
        useCustomSubtitles = true
        preferredSubtitleSelectionApplied = true
        if (appliedSubtitle != null && isUserExplicitSubtitleSelection) {
            persistAddonSubtitlePreference(appliedSubtitle)
        }

        val appliedDelayMs = delayMs.coerceIn(
            SUBTITLE_DELAY_MIN_MS,
            SUBTITLE_DELAY_MAX_MS,
        )
        subtitleDelayMs = appliedDelayMs
        PlayerTrackPreferenceStorage.saveSubtitleDelayMs(
            playbackSession.videoId,
            appliedDelayMs,
        )
    }
}

@Composable
internal fun PlayerScreenRuntime.BindAutoSyncRuntimeEffects() {
    val activeController = playerController
    DisposableEffect(activeController) {
        // Runs once playerController is set, which Nuvio only does for the live playback key.
        activeController?.let { configureAutoSyncController(it) }
        DubtitleStatus.onAutoSwitchRequested = { bestUrl, delayMs, percent ->
            if (
                activeController != null &&
                !com.nuvio.app.features.sift.dubtitle.AutoDubtitle.active &&
                !isUserExplicitSubtitleSelection
            ) {
                val clampedDelay = delayMs.coerceIn(SUBTITLE_DELAY_MIN_MS, SUBTITLE_DELAY_MAX_MS)
                if (bestUrl.startsWith(DubtitleStatus.EMBEDDED_PREFIX)) {
                    val embeddedId = bestUrl.removePrefix(DubtitleStatus.EMBEDDED_PREFIX)
                    val matchedBuiltIn = subtitleTracks.firstOrNull {
                        DubtitleStatus.embeddedKey(it.id) == bestUrl || it.id == embeddedId
                    }
                    if (matchedBuiltIn != null) {
                        com.nuvio.app.features.sift.dubtitle.AutoDubtitle.active = false
                        selectedSubtitleIndex = matchedBuiltIn.index
                        selectedAddonSubtitleId = null
                        useCustomSubtitles = false
                        preferredSubtitleSelectionApplied = true
                        activeController.clearExternalSubtitleAndSelect(matchedBuiltIn.index)
                        subtitleDelayMs = clampedDelay
                        activeController.setSubtitleDelayMs(clampedDelay)
                        NuvioToastController.show("Built-in dubtitle matched ($percent%)")
                    }
                } else {
                    val matchedSub = addonSubtitles.firstOrNull { it.url == bestUrl }
                    if (matchedSub != null) {
                        com.nuvio.app.features.sift.dubtitle.AutoDubtitle.active = false
                        selectedAddonSubtitleId = matchedSub.selectionKey
                        selectedSubtitleIndex = -1
                        useCustomSubtitles = true
                        preferredSubtitleSelectionApplied = true
                        activeController.setSubtitleUri(bestUrl)
                        subtitleDelayMs = clampedDelay
                        activeController.setSubtitleDelayMs(clampedDelay)
                        NuvioToastController.show("Dubtitle matched ($percent%)")
                    }
                }
            }
        }
        onDispose {
            DubtitleStatus.onAutoSwitchRequested = null
            activeController?.setAutoSyncAppliedListener(null)
        }
    }
    LaunchedEffect(
        activeVideoId,
        parentMetaId,
        parentMetaType,
        activeStreamTitle,
        activeSeasonNumber,
        activeEpisodeNumber,
        currentStreamFilename,
        activeStreamFilename,
        playerMeta,
        audioTracks,
    ) {
        val id = activeVideoId?.takeIf { it.isNotBlank() } ?: parentMetaId.takeIf { it.isNotBlank() }
        if (id != null && DubtitleStatus.currentContentKey != id) {
            DubtitleStatus.clear()
            com.nuvio.app.features.sift.dubtitle.AutoDubtitle.active = false
            com.nuvio.app.features.sift.dubtitle.AutoDubtitle.clearReference()
        }
        com.nuvio.app.features.sift.SiftSceneSkip.prepareForContent(
            contentKey = id,
            fetchCommunity = com.nuvio.app.features.sift.SiftPreferencesRepository.settings.value.sceneSkipCommunity,
        )
        SiftLastUsed.currentShowKey = LastUsedMatcher.showKey(id)
        DubtitleStatus.currentContentKey = id
        DubtitleStatus.showTitle = playerMeta?.name?.takeIf { it.isNotBlank() } ?: activeStreamTitle.takeIf { it.isNotBlank() }
        DubtitleStatus.season = activeSeasonNumber
        DubtitleStatus.episode = activeEpisodeNumber
        DubtitleStatus.contentType = parentMetaType.takeIf { it.isNotBlank() } ?: contentType
        DubtitleStatus.parentMetaId = parentMetaId.takeIf { it.isNotBlank() }
        val streamText = listOfNotNull(
            currentStreamFilename,
            activeStreamFilename,
            activeStream?.title,
            activeStream?.name,
            activeStreamSubtitle,
        ).joinToString(" ")
        val trackLangs = audioTracks.mapNotNull { it.language?.takeIf { lang -> lang.isNotBlank() } }
        val detectedAnime = SiftContentClassifier.isAnime(
            contentType = parentMetaType.takeIf { it.isNotBlank() } ?: contentType,
            videoId = activeVideoId,
            parentMetaId = parentMetaId,
            genres = playerMeta?.genres.orEmpty(),
            streamText = streamText,
            audioLanguages = trackLangs,
        )
        if (DubtitleStatus.isAnimeContent != detectedAnime) {
            SiftDiagnostics.record(
                "Session",
                "isAnime=$detectedAnime (type=${parentMetaType}, id=${id ?: "-"}, title=${DubtitleStatus.showTitle ?: "-"}, tracks=${trackLangs.joinToString(",")})",
            )
        }
        DubtitleStatus.isAnimeContent = detectedAnime
    }
    LaunchedEffect(playerController, playbackSnapshot.isLoading, isLoadingAddonSubtitles, addonSubtitles) {
        // Add-ons can finish after Nuvio has completed its first track scan with no subtitle.
        // Retry that automatic pick only for AutoSync, while the user still has no selection.
        if (playerController !is AutoSyncPlayerController || playbackSnapshot.isLoading) return@LaunchedEffect
        if (!AutoSyncPreferencesRepository.preferredSubtitleAutoSyncOnStart.value) return@LaunchedEffect
        if (isLoadingAddonSubtitles || addonSubtitles.isEmpty()) return@LaunchedEffect
        if (!preferredSubtitleSelectionApplied || isUserExplicitSubtitleSelection) return@LaunchedEffect
        if (selectedSubtitleIndex >= 0 || selectedAddonSubtitleId != null) return@LaunchedEffect
        preferredSubtitleSelectionApplied = false
        refreshTracks()
    }
    LaunchedEffect(playerController, activeAddonSubtitleType, activeVideoId) {
        playerController?.setAutoSyncContent(
            contentType = activeAddonSubtitleType.takeIf { it.isNotBlank() },
            videoId = activeVideoId?.takeIf { it.isNotBlank() },
        )
    }
    LaunchedEffect(playerController, externalSubtitles) {
        val controller = playerController ?: return@LaunchedEffect
        val headersByUrl = externalSubtitleHeadersByUrl()
        SubtitleRepository.addonSubtitles.collect { repositorySubtitles ->
            controller.setAutoSyncSubtitleCandidates(
                mergeStreamAndAddonSubtitles(
                    repositorySubtitles,
                    externalSubtitles,
                ).toAutoSyncCandidates(headersByUrl),
            )
        }
    }
}

/** The user picked an addon subtitle: let AutoSync check it without replacing their choice. */
internal fun PlayerScreenRuntime.attachSelectedAddonSubtitleWithAutoSync(url: String) {
    subtitleAutoSyncState = SubtitleAutoSyncUiState()
    playerController?.setSubtitleUriWithSelectedAutoSync(url)
}

/**
 * The user's own pick for this content: try it first and keep it if it fits; only when it does
 * not, look for another same-language subtitle that does.
 */
internal fun PlayerScreenRuntime.maybeAutoSyncRestoredSubtitleAtStart(url: String): Boolean {
    val controller = playerController ?: return false
    if (controller !is AutoSyncPlayerController) return false
    if (!AutoSyncPreferencesRepository.claimStartupRun(hashCode(), activePlaybackIdentity)) {
        return false
    }
    controller.setSubtitleUriWithRestoredAutoSync(url)
    return true
}

internal fun PlayerScreenRuntime.maybeAutoSyncPreferredSubtitleAtStart(
    subtitle: AddonSubtitle,
): Boolean {
    if (isUserExplicitSubtitleSelection) return false
    val preferredLanguage =
        normalizeLanguageCode(playerSettingsUiState.preferredSubtitleLanguage) ?: return false
    if (
        preferredLanguage.isBlank() ||
        preferredLanguage == SubtitleLanguageOption.NONE ||
        preferredLanguage == SubtitleLanguageOption.FORCED
    ) {
        return false
    }

    val controller = playerController ?: return false
    if (controller !is AutoSyncPlayerController) return false
    if (!AutoSyncPreferencesRepository.claimStartupRun(hashCode(), activePlaybackIdentity)) {
        return false
    }
    controller.setSubtitleUriWithAutoSync(subtitle.url)
    return true
}
