package com.nuvio.app.features.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.features.autosync.AutoSyncStatusIndicator
import com.nuvio.app.features.autosync.AutoSyncedChip
import com.nuvio.app.features.sift.LastUsedMatcher
import com.nuvio.app.features.sift.SiftLastUsed
import com.nuvio.app.features.sift.SiftPreferencesRepository
import com.nuvio.app.features.sift.dubtitle.DubtitleScorer
import com.nuvio.app.features.sift.dubtitle.DubtitleStatus
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.core.ui.withDuplicateSafeLazyKeys
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.addon_title
import nuvio.composeapp.generated.resources.compose_player_built_in
import nuvio.composeapp.generated.resources.compose_player_no_subtitles_found
import nuvio.composeapp.generated.resources.compose_player_languages
import nuvio.composeapp.generated.resources.compose_player_none
import nuvio.composeapp.generated.resources.compose_player_style
import nuvio.composeapp.generated.resources.compose_player_subtitles
import nuvio.composeapp.generated.resources.settings_playback_option_forced
import nuvio.composeapp.generated.resources.subtitle_language_unknown
import org.jetbrains.compose.resources.stringResource

@Composable
fun SubtitleModal(
    visible: Boolean,
    subtitleTracks: List<SubtitleTrack>,
    selectedSubtitleIndex: Int,
    addonSubtitles: List<AddonSubtitle>,
    selectedAddonSubtitleId: String?,
    isLoadingAddonSubtitles: Boolean,
    preferredSubtitleLanguage: String,
    secondaryPreferredSubtitleLanguage: String?,
    subtitleStyle: SubtitleStyleState,
    subtitleDelayMs: Int,
    selectedAddonSubtitle: AddonSubtitle?,
    subtitleAutoSyncState: SubtitleAutoSyncUiState,
    onBuiltInTrackSelected: (Int) -> Unit,
    onAddonSubtitleSelected: (AddonSubtitle) -> Unit,
    onStyleChanged: (SubtitleStyleState) -> Unit,
    onSubtitleDelayChanged: (Int) -> Unit,
    onSubtitleDelayReset: () -> Unit,
    onAutoSyncCapture: () -> Unit,
    onAutoSyncCueSelected: (SubtitleSyncCue) -> Unit,
    onAutoSyncReload: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    supportsAssStyleCustomization: Boolean = false,
) {
    val dubtitleScores by DubtitleStatus.scores.collectAsStateWithLifecycle()
    val dubtitleProgress by DubtitleStatus.progress.collectAsStateWithLifecycle()
    val siftSettings by SiftPreferencesRepository.settings.collectAsStateWithLifecycle()
    val lastUsedRevision by SiftLastUsed.revision.collectAsStateWithLifecycle()
    val autoDubtitleActive by com.nuvio.app.features.sift.dubtitle.AutoDubtitle.isActiveFlow.collectAsStateWithLifecycle()
    val isAnimeContent = DubtitleStatus.isAnimeContent
    val aiCaptionSubtitle = remember(isAnimeContent) {
        com.nuvio.app.features.sift.dubtitle.AutoDubtitle.addonSubtitle(isAnimeContent)
    }
    val speechModelReady = remember(visible) { com.nuvio.app.features.sift.isSiftSpeechModelReady() }
    val effectiveAddonSubtitles = remember(
        addonSubtitles,
        siftSettings.dubtitles,
        autoDubtitleActive,
        speechModelReady,
        aiCaptionSubtitle,
    ) {
        val includeAiCaptions = siftSettings.dubtitles || autoDubtitleActive || speechModelReady
        if (includeAiCaptions && addonSubtitles.none { it.url == com.nuvio.app.features.sift.dubtitle.AutoDubtitle.URL }) {
            listOf(aiCaptionSubtitle) + addonSubtitles
        } else {
            addonSubtitles
        }
    }
    val effectiveSelectedAddonSubtitle = selectedAddonSubtitle
        ?: effectiveAddonSubtitles.findSelectedAddon(selectedAddonSubtitleId)
        ?: if (autoDubtitleActive) aiCaptionSubtitle else null
    val playbackLanguageKey = selectedSubtitleLanguageKey(
        subtitleTracks = subtitleTracks,
        selectedSubtitleIndex = selectedSubtitleIndex,
        selectedAddonSubtitle = effectiveSelectedAddonSubtitle,
    )
    val playbackOptionId = selectedSubtitleOptionId(
        subtitleTracks = subtitleTracks,
        selectedSubtitleIndex = selectedSubtitleIndex,
        selectedAddonSubtitle = effectiveSelectedAddonSubtitle,
    )
    val preferredLanguages = remember(preferredSubtitleLanguage, secondaryPreferredSubtitleLanguage) {
        preferredSubtitleTargets(preferredSubtitleLanguage, secondaryPreferredSubtitleLanguage)
    }
    val filtersToPreferredLanguages = subtitleStyle.showOnlyPreferredLanguages && preferredLanguages.isNotEmpty()
    val siftLastUsedEnabled = siftSettings.lastUsed
    val profanityFilterActive = siftSettings.effectiveRemoveProfanity(DubtitleStatus.isAnimeContent)
    val perAddonLimit = siftSettings.subtitlesPerAddon
    val showPresumedIncorrect = siftSettings.showPresumedIncorrectSubtitles
    val activeShowTitle = DubtitleStatus.showTitle
    val activeSeason = DubtitleStatus.season
    val activeEpisode = DubtitleStatus.episode
    val subtitleStructureKey = subtitleTracksStructureKey(subtitleTracks)
    val addonStructureKey = addonSubtitlesStructureKey(effectiveAddonSubtitles)
    val alwaysShownUrls = remember(dubtitleScores, effectiveSelectedAddonSubtitle) {
        buildSet {
            dubtitleScores.forEach { (url, score) ->
                if (score.percent >= DubtitleStatus.DUBTITLE_PERCENT) add(url)
            }
            effectiveSelectedAddonSubtitle?.url?.let { add(it) }
        }
    }
    val languageItems = remember(
        subtitleStructureKey,
        addonStructureKey,
        preferredLanguages,
        filtersToPreferredLanguages,
        playbackLanguageKey,
        perAddonLimit,
        alwaysShownUrls,
        showPresumedIncorrect,
        activeShowTitle,
        activeSeason,
        activeEpisode,
    ) {
        buildSubtitleLanguageItems(
            subtitleTracks = subtitleTracks,
            addonSubtitles = effectiveAddonSubtitles,
            preferredLanguages = preferredLanguages,
            showOnlyPreferredLanguages = filtersToPreferredLanguages,
            selectedLanguageKey = playbackLanguageKey,
            perAddonLimit = perAddonLimit,
            alwaysShownUrls = alwaysShownUrls,
            filterIncorrect = !showPresumedIncorrect,
            showTitle = activeShowTitle,
            season = activeSeason,
            episode = activeEpisode,
        )
    }
    var activeLanguageKey by remember(visible) {
        mutableStateOf(
            playbackLanguageKey.takeIf { key -> languageItems.any { it.key == key } }
                ?: languageItems.firstOrNull { it.key != SubtitleOffLanguageKey }?.key
                ?: SubtitleOffLanguageKey,
        )
    }
    var pendingOptionId by remember(visible) { mutableStateOf<String?>(playbackOptionId) }
    val selectedOptionId = pendingOptionId ?: playbackOptionId
    val lastUsedSubtitle = remember(visible, siftLastUsedEnabled, SiftLastUsed.currentShowKey, lastUsedRevision) {
        if (siftLastUsedEnabled) SiftLastUsed.subtitle(SiftLastUsed.currentShowKey) else null
    }
    val rawOptions = remember(activeLanguageKey, subtitleStructureKey, effectiveAddonSubtitles) {
        buildSubtitleSelectionOptions(activeLanguageKey, subtitleTracks, effectiveAddonSubtitles)
    }
    val lastUsedOptionId = remember(rawOptions, lastUsedSubtitle) {
        val last = lastUsedSubtitle ?: return@remember null
        rawOptions.filterIsInstance<SubtitleSelectionOption.Addon>()
            .map { opt ->
                val text = listOfNotNull(opt.subtitle.title, opt.subtitle.label, opt.subtitle.display).joinToString(" ")
                opt.id to LastUsedMatcher.score(last.addon, last.text, opt.subtitle.addonName, text)
            }
            .maxByOrNull { it.second }
            ?.takeIf { it.second >= LastUsedMatcher.SAME }
            ?.first
    }
    val bestDubtitleKey = remember(dubtitleScores) { DubtitleStatus.bestDubtitleUrl(dubtitleScores) }
    val (options, hiddenIncorrectCount) = remember(
        rawOptions,
        dubtitleScores,
        bestDubtitleKey,
        lastUsedOptionId,
        profanityFilterActive,
        perAddonLimit,
        showPresumedIncorrect,
        selectedOptionId,
        activeShowTitle,
        activeSeason,
        activeEpisode,
    ) {
        fun dubPercentOf(opt: SubtitleSelectionOption): Int = when (opt) {
            is SubtitleSelectionOption.Addon -> dubtitleScores[opt.subtitle.url]?.percent ?: -1
            is SubtitleSelectionOption.BuiltIn -> DubtitleStatus.embeddedKey(opt.track.id)?.let { dubtitleScores[it]?.percent } ?: -1
        }
        fun isBestDub(opt: SubtitleSelectionOption): Boolean = when (opt) {
            is SubtitleSelectionOption.Addon -> bestDubtitleKey != null && opt.subtitle.url == bestDubtitleKey
            is SubtitleSelectionOption.BuiltIn -> bestDubtitleKey != null && DubtitleStatus.embeddedKey(opt.track.id) == bestDubtitleKey
        }
        fun isSiftOpt(opt: SubtitleSelectionOption): Boolean =
            opt is SubtitleSelectionOption.Addon && opt.subtitle.isSiftSubtitle()
        fun isAutoDubOpt(opt: SubtitleSelectionOption): Boolean =
            opt is SubtitleSelectionOption.Addon && opt.subtitle.url == com.nuvio.app.features.sift.dubtitle.AutoDubtitle.URL

        var incorrectCount = 0
        val episodeFiltered = rawOptions.filter { opt ->
            if (opt !is SubtitleSelectionOption.Addon) return@filter true
            val isPinned = opt.id == selectedOptionId ||
                opt.id == lastUsedOptionId ||
                isAutoDubOpt(opt) ||
                dubPercentOf(opt) >= DubtitleStatus.DUBTITLE_PERCENT ||
                opt.subtitle.isSiftSubtitle()
            val incorrect = !isPinned && opt.subtitle.isPresumedIncorrectEpisode(
                showTitle = activeShowTitle,
                season = activeSeason,
                episode = activeEpisode,
            )
            if (incorrect) incorrectCount++
            showPresumedIncorrect || !incorrect
        }

        val sorted = episodeFiltered.sortedWith(
            compareBy<SubtitleSelectionOption>(
                { opt ->
                    when {
                        opt is SubtitleSelectionOption.BuiltIn -> 0
                        isBestDub(opt) -> 1
                        isAutoDubOpt(opt) -> 2
                        profanityFilterActive && isSiftOpt(opt) -> 3
                        opt.id == lastUsedOptionId -> 4
                        dubPercentOf(opt) >= DubtitleStatus.DUBTITLE_PERCENT -> 5
                        else -> 6
                    }
                },
                { opt -> -dubPercentOf(opt) },
            ),
        )

        val capped = if (perAddonLimit <= 0) {
            sorted
        } else {
            val seenByAddon = mutableMapOf<String, Int>()
            sorted.filter { opt ->
                if (opt !is SubtitleSelectionOption.Addon) return@filter true
                val isPinned = opt.id == selectedOptionId ||
                    opt.id == lastUsedOptionId ||
                    isAutoDubOpt(opt) ||
                    opt.subtitle.isSiftSubtitle() ||
                    dubPercentOf(opt) >= DubtitleStatus.DUBTITLE_PERCENT
                if (isPinned) return@filter true
                val addonKey = opt.subtitle.addonName ?: ""
                val count = seenByAddon[addonKey] ?: 0
                if (count < perAddonLimit) {
                    seenByAddon[addonKey] = count + 1
                    true
                } else {
                    false
                }
            }
        }
        capped to incorrectCount
    }
    val totalRawCount = rawOptions.size
    val keyedOptions = remember(options) { options.withDuplicateSafeLazyKeys { it.id } }
    val languageListState = rememberLazyListState()
    val optionsListState = rememberLazyListState()
    val styleVisible = activeLanguageKey != SubtitleOffLanguageKey &&
        selectedOptionId != null && options.any { it.id == selectedOptionId }

    LaunchedEffect(visible) {
        if (!visible) return@LaunchedEffect
        val languageIndex = languageItems.indexOfFirst { it.key == activeLanguageKey }
        if (languageIndex >= 0) {
            languageListState.scrollItemIntoViewIfNeeded(languageIndex)
        }
        val optionId = selectedOptionId ?: return@LaunchedEffect
        val optionIndex = options.indexOfFirst { it.id == optionId }
        if (optionIndex >= 0) {
            optionsListState.scrollItemIntoViewIfNeeded(optionIndex)
        }
    }

    LaunchedEffect(languageItems) {
        if (languageItems.none { it.key == activeLanguageKey }) {
            activeLanguageKey = playbackLanguageKey.takeIf { key -> languageItems.any { it.key == key } }
                ?: languageItems.firstOrNull { it.key != SubtitleOffLanguageKey }?.key
                ?: SubtitleOffLanguageKey
        }
    }

    LaunchedEffect(playbackLanguageKey, playbackOptionId) {
        if (playbackOptionId != null || playbackLanguageKey == SubtitleOffLanguageKey) {
            activeLanguageKey = playbackLanguageKey
            pendingOptionId = playbackOptionId
        }
    }

    PlayerOverlayScaffold(
        visible = visible,
        onDismiss = onDismiss,
        modifier = modifier,
        contentPadding = PaddingValues(start = 52.dp, end = 52.dp, top = 36.dp, bottom = 76.dp),
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val railMaxHeight = (maxHeight - 72.dp).coerceAtLeast(120.dp)

            Column(
                modifier = Modifier.align(Alignment.TopStart),
                verticalArrangement = Arrangement.Top,
            ) {
                Text(
                    text = stringResource(Res.string.compose_player_subtitles),
                    color = Color.White,
                    style = MaterialTheme.typography.headlineMedium,
                    modifier = Modifier.padding(bottom = 12.dp),
                )

                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    SubtitleRail(
                        title = stringResource(Res.string.compose_player_languages),
                        width = 200.dp,
                    ) {
                        LazyColumn(
                            state = languageListState,
                            modifier = Modifier.heightIn(max = railMaxHeight),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            contentPadding = PaddingValues(vertical = 8.dp),
                        ) {
                            items(languageItems, key = { it.key }) { item ->
                                SubtitleLanguageRow(
                                    item = item,
                                    selected = item.key == activeLanguageKey,
                                    onClick = {
                                        activeLanguageKey = item.key
                                        val availableOptions = buildSubtitleSelectionOptions(
                                            item.key,
                                            subtitleTracks,
                                            effectiveAddonSubtitles,
                                        )
                                        pendingOptionId = playbackOptionId?.takeIf { id ->
                                            availableOptions.any { it.id == id }
                                        }
                                        if (item.key == SubtitleOffLanguageKey) {
                                            onBuiltInTrackSelected(-1)
                                        }
                                    },
                                )
                            }
                        }
                    }

                    SubtitleRail(
                        title = if (activeLanguageKey != SubtitleOffLanguageKey && totalRawCount > 0) {
                            "${stringResource(Res.string.compose_player_subtitles)} (${options.size}/$totalRawCount)"
                        } else {
                            stringResource(Res.string.compose_player_subtitles)
                        },
                        width = 300.dp,
                    ) {
                        dubtitleProgress?.let { progressLine ->
                            Text(
                                text = progressLine,
                                color = MaterialTheme.nuvio.colors.textMuted,
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(bottom = 2.dp),
                            )
                        }
                        if (hiddenIncorrectCount > 0) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color.White.copy(alpha = 0.08f))
                                    .clickableIncludingFlingStop {
                                        SiftPreferencesRepository.setShowPresumedIncorrectSubtitles(!showPresumedIncorrect)
                                    }
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = if (showPresumedIncorrect) {
                                        "Hide presumed incorrect ($hiddenIncorrectCount)"
                                    } else {
                                        "Show presumed incorrect ($hiddenIncorrectCount)"
                                    },
                                    color = MaterialTheme.nuvio.colors.textMuted,
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    modifier = Modifier.basicMarquee(iterations = Int.MAX_VALUE),
                                )
                            }
                        }
                        when {
                            options.isEmpty() -> {
                                when (
                                    subtitleOptionsRailEmptyContent(
                                        selectedLanguageKey = activeLanguageKey,
                                        hasAvailableLanguages = languageItems.size > 1,
                                        isLoadingAddonSubtitles = isLoadingAddonSubtitles,
                                    )
                                ) {
                                    SubtitleOptionsRailEmptyContent.NONE -> {
                                        SubtitleRailEmptyState(
                                            text = stringResource(Res.string.compose_player_none),
                                        )
                                    }

                                    SubtitleOptionsRailEmptyContent.LOADING -> {
                                        PlayerModalLoading(modifier = Modifier.padding(vertical = 24.dp))
                                    }

                                    SubtitleOptionsRailEmptyContent.NO_SUBTITLES -> {
                                        SubtitleRailEmptyState(
                                            text = stringResource(Res.string.compose_player_no_subtitles_found),
                                        )
                                    }
                                }
                            }

                            else -> {
                                LazyColumn(
                                    state = optionsListState,
                                    modifier = Modifier.heightIn(max = railMaxHeight),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                    contentPadding = PaddingValues(vertical = 8.dp),
                                ) {
                                    items(keyedOptions, key = { it.lazyKey }) { keyedOption ->
                                        val option = keyedOption.value
                                        val dubtitleScore = when (option) {
                                            is SubtitleSelectionOption.Addon -> dubtitleScores[option.subtitle.url]
                                            is SubtitleSelectionOption.BuiltIn ->
                                                DubtitleStatus.embeddedKey(option.track.id)?.let { dubtitleScores[it] }
                                        }
                                        val isBestDubtitle = when (option) {
                                            is SubtitleSelectionOption.Addon -> bestDubtitleKey != null && option.subtitle.url == bestDubtitleKey
                                            is SubtitleSelectionOption.BuiltIn ->
                                                bestDubtitleKey != null && DubtitleStatus.embeddedKey(option.track.id) == bestDubtitleKey
                                        }
                                        SubtitleOptionRow(
                                            option = option,
                                            selected = option.id == selectedOptionId,
                                            dubtitleScore = dubtitleScore,
                                            isBestDubtitle = isBestDubtitle,
                                            isLastUsed = option.id == lastUsedOptionId,
                                            onClick = {
                                                pendingOptionId = option.id
                                                DubtitleStatus.onUserManualPick?.invoke()
                                                when (option) {
                                                    is SubtitleSelectionOption.BuiltIn -> {
                                                        onBuiltInTrackSelected(option.track.index)
                                                    }

                                                    is SubtitleSelectionOption.Addon -> {
                                                        val sub = option.subtitle
                                                        SiftLastUsed.rememberSubtitle(
                                                            showKey = SiftLastUsed.currentShowKey,
                                                            addon = sub.addonName.orEmpty(),
                                                            text = listOfNotNull(sub.title, sub.label, sub.display).joinToString(" "),
                                                            language = sub.language,
                                                        )
                                                        onAddonSubtitleSelected(sub)
                                                    }
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }

                    AnimatedVisibility(
                        visible = styleVisible,
                        enter = fadeIn(),
                        exit = fadeOut(),
                    ) {
                        SubtitleRail(
                            title = stringResource(Res.string.compose_player_style),
                            width = 280.dp,
                        ) {
                            Column(
                                modifier = Modifier
                                    .heightIn(max = railMaxHeight)
                                    .verticalScroll(rememberScrollState()),
                            ) {
                                SubtitleStylePanel(
                                    style = subtitleStyle,
                                    subtitleDelayMs = subtitleDelayMs,
                                    selectedAddonSubtitle = effectiveSelectedAddonSubtitle,
                                    subtitleAutoSyncState = subtitleAutoSyncState,
                                    isCompact = railMaxHeight < 420.dp,
                                    showHeader = false,
                                    supportsAssStyleCustomization = supportsAssStyleCustomization,
                                    onStyleChanged = onStyleChanged,
                                    onSubtitleDelayChanged = onSubtitleDelayChanged,
                                    onSubtitleDelayReset = onSubtitleDelayReset,
                                    onAutoSyncCapture = onAutoSyncCapture,
                                    onAutoSyncCueSelected = onAutoSyncCueSelected,
                                    onAutoSyncReload = onAutoSyncReload,
                                )
                            }
                        }
                    }
                }
            }

            AutoSyncStatusIndicator(
                subtitleUrl = effectiveSelectedAddonSubtitle?.url,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .offset(y = 40.dp),
            )
        }
    }
}

@Composable
private fun SubtitleRail(
    title: String,
    width: Dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val tokens = MaterialTheme.nuvio

    Column(
        modifier = Modifier.width(width),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = title,
            color = tokens.colors.textMuted,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        content()
    }
}

@Composable
private fun SubtitleLanguageRow(
    item: SubtitleLanguageItem,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val tokens = MaterialTheme.nuvio
    val label = when (item.key) {
        SubtitleOffLanguageKey -> stringResource(Res.string.compose_player_none)
        SubtitleUnknownLanguageKey -> stringResource(Res.string.subtitle_language_unknown)
        else -> languageLabelForCode(item.key)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) tokens.colors.accent else Color.Transparent)
            .clickableIncludingFlingStop(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            modifier = Modifier.weight(1f, fill = false),
            color = if (selected) tokens.colors.onAccent else Color.White,
            style = MaterialTheme.typography.bodyLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (item.count > 0) {
            Text(
                text = if (item.shown < item.count) "${item.shown}/${item.count}" else item.count.toString(),
                modifier = Modifier
                    .padding(start = 6.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(
                        if (selected) Color.White.copy(alpha = 0.18f)
                        else tokens.colors.accent.copy(alpha = 0.85f),
                    )
                    .padding(horizontal = 8.dp, vertical = 3.dp),
                color = tokens.colors.onAccent,
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

@Composable
private fun SubtitleOptionRow(
    option: SubtitleSelectionOption,
    selected: Boolean,
    dubtitleScore: DubtitleScorer.Score? = null,
    isBestDubtitle: Boolean = false,
    isLastUsed: Boolean = false,
    onClick: () -> Unit,
) {
    val tokens = MaterialTheme.nuvio
    val sourceLabel: String
    val title: String
    val metadata: String?
    val formatBadge: SubtitleFormatBadge?

    when (option) {
        is SubtitleSelectionOption.BuiltIn -> {
            formatBadge = option.track.formatBadge
            sourceLabel = stringResource(Res.string.compose_player_built_in)
            title = localizedTrackDisplayName(
                option.track.label,
                option.track.language,
                option.track.index,
            )
            metadata = if (option.track.isForced) {
                stringResource(Res.string.settings_playback_option_forced)
            } else {
                null
            }
        }

        is SubtitleSelectionOption.Addon -> {
            formatBadge = option.subtitle.formatBadge
            sourceLabel = option.subtitle.addonName ?: stringResource(Res.string.addon_title)
            title = option.subtitle.title ?: languageLabelForCode(option.subtitle.language)
            metadata = (option.subtitle.label ?: option.subtitle.display).takeIf { it.isNotBlank() && it != title }
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) tokens.colors.accent else Color.Transparent)
            .clickableIncludingFlingStop(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SubtitleSourceChip(
                    label = sourceLabel,
                    selected = selected,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (isLastUsed) {
                    SubtitleSiftBadgeChip(
                        label = "Last used",
                        highlight = true,
                        selected = selected,
                    )
                }
                (option as? SubtitleSelectionOption.Addon)?.let {
                    AutoSyncedChip(it.subtitle.url, selected) // AutoSync hook
                }
            }
            dubtitleScore?.let { score ->
                val isDubtitle = score.percent >= DubtitleStatus.DUBTITLE_PERCENT
                Text(
                    text = buildString {
                        if (isBestDubtitle) append("★ ")
                        append(if (isDubtitle) "Dubtitle" else "Match")
                        append(": ${score.percent}%")
                        if (isBestDubtitle) append(" · best match")
                    },
                    color = when {
                        selected -> tokens.colors.onAccent
                        isBestDubtitle -> Color(0xFF5BE38A)
                        isDubtitle -> Color(0xFFA7E8BD)
                        else -> tokens.colors.textMuted
                    },
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    modifier = Modifier.basicMarquee(iterations = Int.MAX_VALUE),
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = title,
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .basicMarquee(iterations = Int.MAX_VALUE),
                    color = if (selected) tokens.colors.onAccent else Color.White,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                )
                formatBadge?.let {
                    SubtitleFormatChip(label = it.label, selected = selected)
                }
            }
            metadata?.let {
                Text(
                    text = it,
                    color = if (selected) tokens.colors.onAccent.copy(alpha = 0.72f) else tokens.colors.textMuted,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (selected) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = null,
                tint = tokens.colors.onAccent,
                modifier = Modifier
                    .padding(start = 8.dp)
                    .size(20.dp),
            )
        }
    }
}

@Composable
private fun SubtitleSourceChip(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
) {
    val tokens = MaterialTheme.nuvio
    val shape = RoundedCornerShape(999.dp)

    Box(
        modifier = modifier
            .clip(shape)
            .background(
                if (selected) tokens.colors.onAccent.copy(alpha = 0.14f)
                else Color.White.copy(alpha = 0.08f),
            )
            .then(
                if (selected) {
                    Modifier.border(1.dp, tokens.colors.onAccent.copy(alpha = 0.22f), shape)
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(
            text = label,
            color = if (selected) tokens.colors.onAccent.copy(alpha = 0.9f) else Color.White.copy(alpha = 0.78f),
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SubtitleSiftBadgeChip(
    label: String,
    highlight: Boolean,
    selected: Boolean,
) {
    val tokens = MaterialTheme.nuvio
    val bg = when {
        selected -> tokens.colors.onAccent.copy(alpha = 0.22f)
        highlight -> Color(0xFF2E7D32).copy(alpha = 0.85f)
        else -> Color.White.copy(alpha = 0.12f)
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(
            text = label,
            color = if (selected) tokens.colors.onAccent else Color.White,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
        )
    }
}

@Composable
private fun SubtitleFormatChip(
    label: String,
    selected: Boolean,
) {
    val tokens = MaterialTheme.nuvio

    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(
                if (selected) tokens.colors.onAccent.copy(alpha = 0.14f)
                else Color.White.copy(alpha = 0.08f),
            )
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(
            text = label,
            color = if (selected) tokens.colors.onAccent.copy(alpha = 0.9f) else Color.White.copy(alpha = 0.78f),
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
        )
    }
}

@Composable
private fun SubtitleRailEmptyState(text: String) {
    Text(
        text = text,
        color = MaterialTheme.nuvio.colors.textMuted,
        style = MaterialTheme.typography.bodyLarge,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp, vertical = 10.dp),
    )
}

private suspend fun LazyListState.scrollItemIntoViewIfNeeded(targetIndex: Int) {
    if (targetIndex < 0) return
    if (layoutInfo.visibleItemsInfo.any { it.index == targetIndex }) return
    scrollToItem(targetIndex)
}
