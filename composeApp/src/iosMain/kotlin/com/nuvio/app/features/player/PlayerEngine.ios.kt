package com.nuvio.app.features.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import androidx.compose.ui.interop.UIKitViewController
import androidx.compose.ui.platform.LocalDensity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import co.touchlab.kermit.Logger
import com.nuvio.app.features.audiosync.AudioSyncNativeRegistry
import com.nuvio.app.features.audiosync.IosAudioSyncRecognizers
import com.nuvio.app.features.audiosync.IosAudioSyncSpotReader
import com.nuvio.app.features.audiosync.SubtitleSyncStatus
import com.nuvio.app.features.audiosync.createIosAudioSyncFallback
import com.nuvio.app.features.audiosync.ensureAudioSyncInitialized
import com.nuvio.app.features.autosync.AutoSyncMpvCoordinator
import com.nuvio.app.features.autosync.AutoSyncMpvEngineController
import com.nuvio.app.features.autosync.AutomaticSubtitleSync
import com.nuvio.app.features.autosync.IosAutoSyncMpvPlatform
import com.nuvio.app.features.sift.CleanCue
import com.nuvio.app.features.sift.SiftAudioListener
import com.nuvio.app.features.sift.SiftContentClassifier
import com.nuvio.app.features.sift.SiftDiagnostics
import com.nuvio.app.features.sift.SiftEngine
import com.nuvio.app.features.sift.SiftMute
import com.nuvio.app.features.sift.SiftPreferencesRepository
import com.nuvio.app.features.sift.SiftSubtitleCensor
import com.nuvio.app.features.sift.dubtitle.DubtitleStatus
import com.nuvio.app.features.sift.dubtitle.SiftDubtitleCoordinator
import kotlin.math.abs
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_play
import nuvio.composeapp.generated.resources.player_error_mpv_unavailable
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.stringWithContentsOfFile

private const val TAG = "NuvioiOSPlayer"

@OptIn(ExperimentalForeignApi::class)
@Composable
actual fun PlatformPlayerSurface(
    sourceUrl: String,
    sourceAudioUrl: String?,
    sourceHeaders: Map<String, String>,
    sourceResponseHeaders: Map<String, String>,
    clearKeys: String?,
    externalSubtitles: List<com.nuvio.app.features.streams.StreamSubtitle>,
    streamType: String?,
    useYoutubeChunkedPlayback: Boolean,
    modifier: Modifier,
    playWhenReady: Boolean,
    initialPositionMs: Long?,
    initialPositionRequestKey: String?,
    resizeMode: PlayerResizeMode,
    playbackEngine: AndroidPlaybackEngine?,
    useNativeController: Boolean,
    onInitialPositionHandled: (key: String, handled: Boolean) -> Unit,
    onControllerReady: (PlayerEngineController) -> Unit,
    onSnapshot: (PlayerPlaybackSnapshot) -> Unit,
    onError: (String?) -> Unit,
) {
    sanitizePlaybackResponseHeaders(sourceResponseHeaders)
    val latestOnControllerReady = rememberUpdatedState(onControllerReady)
    val latestOnSnapshot = rememberUpdatedState(onSnapshot)
    val latestOnError = rememberUpdatedState(onError)
    val density = LocalDensity.current
    PlayerSettingsRepository.ensureLoaded()
    SiftPreferencesRepository.ensureLoaded()
    ensureAudioSyncInitialized()
    val playerSettings by PlayerSettingsRepository.uiState.collectAsStateWithLifecycle()
    val siftSettings by SiftPreferencesRepository.settings.collectAsStateWithLifecycle()
    val speechModel by SubtitleSyncStatus.speechModel.collectAsStateWithLifecycle()
    var isAnimeSession by remember(sourceUrl) { mutableStateOf(DubtitleStatus.isAnimeContent) }
    val removeProfanity = siftSettings.effectiveRemoveProfanity(isAnimeSession)
    val muteSwears = siftSettings.effectiveMuteProfanity(isAnimeSession)
    val latestPlayerSettings = rememberUpdatedState(playerSettings)
    val latestSiftSettings = rememberUpdatedState(siftSettings)
    val latestIsAnime = rememberUpdatedState(isAnimeSession)
    val latestSpeechModel = rememberUpdatedState(speechModel)
    val latestPlayWhenReady = rememberUpdatedState(playWhenReady)
    val latestExternalSubtitles = rememberUpdatedState(externalSubtitles)
    val coroutineScope = rememberCoroutineScope()
    var subtitleText by remember(sourceUrl) { mutableStateOf("") }
    var subtitleStyle by remember { mutableStateOf(SubtitleStyleState.DEFAULT) }
    val siftSubtitleJobHolder = remember(sourceUrl) { arrayOfNulls<Job>(1) }
    val siftHeadStartJobHolder = remember(sourceUrl) { arrayOfNulls<Job>(1) }

    val bridge = remember {
        NuvioPlayerBridgeFactory.create()
    }

    if (bridge == null) {
        LaunchedEffect(Unit) {
            latestOnError.value(getString(Res.string.player_error_mpv_unavailable))
        }
        return
    }

    val sanitizedSourceHeaders = remember(sourceHeaders) { sanitizePlaybackHeaders(sourceHeaders) }
    val siftEngine = remember(sourceUrl) {
        SiftEngine().apply {
            logger = { msg ->
                SiftDiagnostics.record("Engine", msg)
                Logger.d(TAG) { "[Sift] $msg" }
            }
        }
    }

    // Keep SiftEngine options in sync with settings + speech model readiness + anime flag.
    LaunchedEffect(siftEngine, siftSettings, speechModel.downloaded, isAnimeSession) {
        siftSettings.applyTo(siftEngine, modelReady = speechModel.downloaded, isAnime = isAnimeSession)
        DubtitleStatus.enabled = siftSettings.effectiveDubtitles(isAnimeSession)
        DubtitleStatus.autoSwitch = siftSettings.dubtitleAutoSwitch
        DubtitleStatus.siftListening = siftEngine.isListening()
        if (!siftSettings.effectiveMuteProfanity(isAnimeSession)) {
            bridge.setSiftMuted(false)
            bridge.setSiftMuteSchedule(emptyList())
        }
    }

    val dubtitleCoordinator = remember(sourceUrl, coroutineScope) {
        val contentKey = DubtitleStatus.currentContentKey
        com.nuvio.app.features.sift.dubtitle.EmbeddedMkvSubtitleStore.clearForSource(sourceUrl)
        SiftDubtitleCoordinator(
            scope = coroutineScope,
            initialContentKey = contentKey,
            sourceUrl = sourceUrl,
            onAutoSwitch = { bestUrl, score ->
                coroutineScope.launch(Dispatchers.Main) {
                    val delayMs = score.offsetMs.toInt().coerceIn(SUBTITLE_DELAY_MIN_MS, SUBTITLE_DELAY_MAX_MS)
                    val uiHandler = DubtitleStatus.onAutoSwitchRequested
                    if (uiHandler != null) {
                        uiHandler(bestUrl, delayMs, score.percent)
                    } else if (bestUrl.startsWith(DubtitleStatus.EMBEDDED_PREFIX)) {
                        val sid = bestUrl.removePrefix(DubtitleStatus.EMBEDDED_PREFIX).toIntOrNull()
                        if (sid != null) {
                            bridge.clearExternalSubtitleAndSelect(sid)
                            bridge.setSubtitleDelayMs(delayMs)
                        }
                    } else {
                        bridge.setSubtitleUrl(bestUrl)
                        bridge.setSubtitleDelayMs(delayMs)
                    }
                }
            },
            log = { msg -> Logger.d(TAG) { "[Dubtitle] $msg" } },
        )
    }

    DisposableEffect(dubtitleCoordinator) {
        DubtitleStatus.onUserManualPick = { dubtitleCoordinator.userManuallyPicked = true }
        onDispose {
            DubtitleStatus.onUserManualPick = null
            dubtitleCoordinator.release()
        }
    }

    LaunchedEffect(dubtitleCoordinator, isAnimeSession, siftSettings.dubtitles, siftSettings.dubtitlesAnimeOnly) {
        dubtitleCoordinator.setAnimeContent(isAnimeSession)
    }

    LaunchedEffect(sourceUrl, isAnimeSession, DubtitleStatus.showTitle, DubtitleStatus.currentContentKey) {
        com.nuvio.app.features.sift.dubtitle.SiftShowKnowledge.prepareForShow(
            scope = coroutineScope,
            showKey = com.nuvio.app.features.sift.SiftLastUsed.currentShowKey ?: DubtitleStatus.currentContentKey,
            showTitle = DubtitleStatus.showTitle,
            isAnime = isAnimeSession,
        )
    }

    LaunchedEffect(dubtitleCoordinator, externalSubtitles, siftSettings.showPresumedIncorrectSubtitles) {
        val headersByUrl = externalSubtitles.associate { it.url to it.headers.orEmpty() }
        SubtitleRepository.addonSubtitles.collect { addonSubs ->
            val merged = mergeStreamAndAddonSubtitles(addonSubs, externalSubtitles)
                .filter { sub ->
                    siftSettings.showPresumedIncorrectSubtitles ||
                        !sub.isPresumedIncorrectEpisode(
                            showTitle = DubtitleStatus.showTitle,
                            season = DubtitleStatus.season,
                            episode = DubtitleStatus.episode,
                        )
                }
            dubtitleCoordinator.updateCandidates(
                merged.map { sub ->
                    SiftDubtitleCoordinator.Candidate(
                        url = sub.url,
                        label = sub.addonName?.takeIf { it.isNotBlank() }?.let { "$it - ${sub.display}" } ?: sub.display,
                        language = sub.language,
                        headers = headersByUrl[sub.url].orEmpty(),
                    )
                },
            )
        }
    }

    val siftAudioListener = remember(sourceUrl, sanitizedSourceHeaders, siftEngine, dubtitleCoordinator) {
        val native = AudioSyncNativeRegistry.bridge
        if (native == null || !(sourceUrl.startsWith("http://", ignoreCase = true) || sourceUrl.startsWith("https://", ignoreCase = true))) {
            null
        } else {
            SiftAudioListener(
                engine = siftEngine,
                reader = IosAudioSyncSpotReader(native),
                recognizers = IosAudioSyncRecognizers(native),
                sourceUrl = sourceUrl,
                sourceHeaders = sanitizedSourceHeaders,
                selectedAudioLanguage = { bridge.selectedAudioLanguage() },
                isPlaying = { bridge.getIsPlaying() },
                isOpening = { bridge.getIsOpening() },
                durationMs = { bridge.getDurationMs() },
                wantsDubtitleAudio = { dubtitleCoordinator.wantsAudio() },
                isAutoDubtitleActive = { com.nuvio.app.features.sift.dubtitle.AutoDubtitle.active },
                onHeardWords = { words -> dubtitleCoordinator.onHeardWords(words) },
                onAudioUnavailable = { reason -> dubtitleCoordinator.onAudioUnavailable(reason) },
                log = { msg -> Logger.d(TAG) { "[SiftListener] $msg" } },
            )
        }
    }

    DisposableEffect(siftAudioListener) {
        siftAudioListener?.start()
        onDispose {
            siftHeadStartJobHolder[0]?.cancel()
            siftHeadStartJobHolder[0] = null
            siftAudioListener?.release()
        }
    }

    // Experimental iOS visual look-ahead scanner for Flagship #3 (off by default, low-power keyframe only).
    LaunchedEffect(sourceUrl, sanitizedSourceHeaders, siftSettings.sceneSkipEnabled, siftSettings.sceneSkipVisualExperimental) {
        if (!siftSettings.sceneSkipEnabled || !siftSettings.sceneSkipVisualExperimental) return@LaunchedEffect
        val native = AudioSyncNativeRegistry.bridge ?: return@LaunchedEffect
        if (!(sourceUrl.startsWith("http://", ignoreCase = true) || sourceUrl.startsWith("https://", ignoreCase = true))) {
            return@LaunchedEffect
        }
        var lastScannedUntilMs = -1L
        while (isActive) {
            delay(6_000L)
            if (!bridge.getIsPlaying() || bridge.getIsOpening()) continue
            val posMs = bridge.getPositionMs().coerceAtLeast(0L)
            val durMs = bridge.getDurationMs()
            if (durMs > 0L && posMs + 15_000L >= durMs) continue
            val winStart = maxOf(posMs + 15_000L, lastScannedUntilMs)
            val winEnd = (posMs + 38_000L).let { if (durMs > 0L) minOf(it, durMs) else it }
            if (winEnd - winStart < 8_000L) continue
            val hit = withContext(Dispatchers.Default) {
                runCatching {
                    native.scanVisualSceneAhead(
                        url = sourceUrl,
                        headers = sanitizedSourceHeaders,
                        startMs = winStart,
                        endMs = winEnd,
                    )
                }.getOrNull()
            }
            lastScannedUntilMs = winEnd
            if (hit != null) {
                com.nuvio.app.features.sift.SiftSceneSkip.addVisualDetection(
                    startMs = hit.startMs,
                    endMs = hit.endMs,
                    confidence = hit.confidence,
                )
            }
        }
    }

    fun triggerHeadStartIfEnabled(targetPosUs: Long, jumpDeltaMs: Long) {
        // Never hold/pause playback for short ±10 s skips or when Sift already transcribed ahead.
        if (abs(jumpDeltaMs) <= 20_000L) return
        val currentSettings = latestSiftSettings.value
        val listener = siftAudioListener ?: return
        if (
            !currentSettings.effectiveMuteProfanity(latestIsAnime.value) ||
            !currentSettings.listenToAudio ||
            !currentSettings.headStart ||
            !latestSpeechModel.value.downloaded
        ) {
            return
        }
        if (
            siftEngine.transcribedAheadUs(targetPosUs) >= 4_000_000L ||
            listener.hasCovered(targetPosUs + 5_000_000L)
        ) {
            return
        }
        // Capture whether playback was running BEFORE we pause, because bridge.pause() flips
        // mpv's paused property (and latestPlayWhenReady), which previously prevented resuming!
        val wasPlaying = bridge.getIsPlaying() || latestPlayWhenReady.value
        if (!wasPlaying) return
        siftHeadStartJobHolder[0]?.cancel()
        siftHeadStartJobHolder[0] = coroutineScope.launch {
            bridge.pause()
            var waitedMs = 0L
            while (isActive && waitedMs < 5_000L) {
                if (
                    siftEngine.transcribedAheadUs(targetPosUs) >= 4_000_000L ||
                    listener.hasCovered(targetPosUs + 6_000_000L)
                ) {
                    break
                }
                delay(100L)
                waitedMs += 100L
            }
            if (isActive) {
                bridge.play()
            }
        }
    }

    val controller = remember(bridge, siftEngine, siftAudioListener, dubtitleCoordinator) {
        object : PlayerEngineController, PlayerSystemControlSource {
            override val keepsPlaybackInBackground: Boolean
                get() = bridge.getKeepsPlaybackInBackground()

            override fun setSystemControlHandler(handler: PlayerSystemControlHandler?) {
                bridge.setSystemControlHandler(handler)
            }

            override fun play() {
                siftHeadStartJobHolder[0]?.cancel()
                siftHeadStartJobHolder[0] = null
                bridge.play()
            }

            override fun pause() {
                siftHeadStartJobHolder[0]?.cancel()
                siftHeadStartJobHolder[0] = null
                bridge.pause()
            }

            override fun seekTo(positionMs: Long) {
                val prevMs = bridge.getPositionMs()
                val targetMs = positionMs.coerceAtLeast(0L)
                val targetUs = targetMs * 1_000L
                val deltaMs = targetMs - prevMs
                siftEngine.onSeek(targetUs)
                siftAudioListener?.onSeek(targetUs)
                bridge.seekTo(targetMs)
                triggerHeadStartIfEnabled(targetUs, jumpDeltaMs = deltaMs)
            }

            override fun seekBy(offsetMs: Long) {
                val targetMs = (bridge.getPositionMs() + offsetMs).coerceAtLeast(0L)
                val targetUs = targetMs * 1_000L
                siftEngine.onSeek(targetUs)
                siftAudioListener?.onSeek(targetUs)
                bridge.seekBy(offsetMs)
                triggerHeadStartIfEnabled(targetUs, jumpDeltaMs = offsetMs)
            }

            override fun retry() {
                bridge.retry()
            }

            override fun updateNowPlayingMetadata(info: PlayerNowPlayingInfo) {
                runCatching {
                    bridge.updateNowPlayingMetadata(
                        title = info.title,
                        subtitle = info.subtitle,
                        artworkUrl = info.artworkUrl,
                    )
                }.onFailure { error ->
                    Logger.w(TAG, error) { "Failed to update iOS Now Playing metadata" }
                }
            }

            override fun clearNowPlayingInfo() {
                runCatching {
                    bridge.clearNowPlayingInfo()
                }.onFailure { error ->
                    Logger.w(TAG, error) { "Failed to clear iOS Now Playing metadata" }
                }
            }

            override fun configureIosVideoOutput(settings: PlayerSettingsUiState) {
                bridge.applyIosVideoOutputSettings(settings)
            }

            override fun setPlaybackSpeed(speed: Float) {
                bridge.setPlaybackSpeed(speed)
            }

            override fun setMuted(muted: Boolean) {
                bridge.setMuted(muted)
            }

            override fun getAudioTracks(): List<AudioTrack> {
                val count = bridge.getAudioTrackCount()
                return (0 until count).map { i ->
                    AudioTrack(
                        index = bridge.getAudioTrackIndex(i),
                        id = bridge.getAudioTrackId(i),
                        label = bridge.getAudioTrackLabel(i),
                        language = bridge.getAudioTrackLang(i),
                        isSelected = bridge.isAudioTrackSelected(i),
                    )
                }
            }

            override fun getSubtitleTracks(): List<SubtitleTrack> {
                val count = bridge.getSubtitleTrackCount()
                val tracks = (0 until count).map { i ->
                    val trackId = bridge.getSubtitleTrackId(i)
                    val trackLabel = bridge.getSubtitleTrackLabel(i)
                    val trackLanguage = bridge.getSubtitleTrackLang(i)
                    SubtitleTrack(
                        index = bridge.getSubtitleTrackIndex(i),
                        id = trackId,
                        label = trackLabel,
                        language = trackLanguage,
                        isSelected = bridge.isSubtitleTrackSelected(i),
                        isForced = inferForcedSubtitleTrack(
                            label = trackLabel,
                            language = trackLanguage,
                            trackId = trackId,
                        ),
                        formatBadge = subtitleFormatBadgeForCodec(bridge.getSubtitleTrackCodec(i)),
                    )
                }
                Logger.d(TAG) { "getSubtitleTracks: found ${tracks.size} tracks" }
                return tracks
            }

            override fun selectAudioTrack(index: Int) {
                // Convert from logical track index to mpv track id
                val count = bridge.getAudioTrackCount()
                if (count <= 0) return

                val trackId = (0 until count)
                    .firstNotNullOfOrNull { at ->
                        if (bridge.getAudioTrackIndex(at) == index) {
                            bridge.getAudioTrackId(at).toIntOrNull()
                        } else {
                            null
                        }
                    }
                    ?: if (index in 0 until count) {
                        bridge.getAudioTrackId(index).toIntOrNull() ?: (index + 1)
                    } else {
                        null
                    }

                if (trackId != null) {
                    bridge.selectAudioTrack(trackId)
                    val posUs = bridge.getPositionMs().coerceAtLeast(0L) * 1_000L
                    siftEngine.onSeek(posUs)
                    siftAudioListener?.onAudioTrackChanged(posUs)
                }
            }

            override fun applyAudioLanguagePreferences(languages: List<String>) {
                bridge.applyAudioLanguagePreferences(languages)
                val posUs = bridge.getPositionMs().coerceAtLeast(0L) * 1_000L
                siftAudioListener?.onAudioTrackChanged(posUs)
            }

            override suspend fun getMediaInfo(): PlayerMediaInfo =
                mpvMediaInfo { name -> bridge.getProperty(name).ifBlank { null } }

            override suspend fun getChapters(): List<PlayerChapter> =
                mpvChapters { name -> bridge.getProperty(name).ifBlank { null } }

            override fun selectSubtitleTrack(index: Int) {
                siftSubtitleJobHolder[0]?.cancel()
                siftSubtitleJobHolder[0] = null
                siftEngine.setCues(null)
                dubtitleCoordinator.activeSubtitleUrl = null
                if (index < 0) {
                    bridge.selectSubtitleTrack(-1) // disable
                } else {
                    val count = bridge.getSubtitleTrackCount()
                    if (count <= 0) return

                    val trackId = (0 until count)
                        .firstNotNullOfOrNull { at ->
                            if (bridge.getSubtitleTrackIndex(at) == index) {
                                bridge.getSubtitleTrackId(at).toIntOrNull()
                            } else {
                                null
                            }
                        }
                        ?: if (index in 0 until count) {
                            bridge.getSubtitleTrackId(index).toIntOrNull() ?: (index + 1)
                        } else {
                            null
                        }

                    if (trackId != null) {
                        bridge.selectSubtitleTrack(trackId)
                    }
                }
            }

            override fun setSubtitleUri(url: String) {
                Logger.d(TAG) { "setSubtitleUri: $url" }
                siftSubtitleJobHolder[0]?.cancel()
                siftSubtitleJobHolder[0] = null
                dubtitleCoordinator.activeSubtitleUrl = url
                bridge.setSubtitleUrl(url)
                val settingsForSub = latestSiftSettings.value
                val animeNow = latestIsAnime.value
                val wantCensor = settingsForSub.effectiveRemoveProfanity(animeNow)
                val wantReference = wantCensor ||
                    settingsForSub.effectiveDubtitles(animeNow) ||
                    com.nuvio.app.features.sift.dubtitle.AutoDubtitle.active
                if (
                    wantReference &&
                    (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true))
                ) {
                    val subtitleMeta = latestExternalSubtitles.value.firstOrNull { it.url == url }
                    val headers = subtitleMeta?.headers.orEmpty()
                    val languageHint = subtitleMeta?.language?.takeIf { it.isNotBlank() }
                        ?: latestPlayerSettings.value.preferredSubtitleLanguage
                    siftSubtitleJobHolder[0] = coroutineScope.launch {
                        try {
                            val body = AutomaticSubtitleSync.downloadSubtitleBody(
                                url = url,
                                headers = headers,
                                languageHint = languageHint,
                            )
                            // Feed raw (uncensored) cues into AutoDubtitle (for names, punctuation, SFX/signs)
                            // and into SiftEngine when profanity filtering is active.
                            val parsedCues = withContext(Dispatchers.Default) { CleanCue.parse(body) }
                            if (isActive && parsedCues.isNotEmpty()) {
                                com.nuvio.app.features.sift.dubtitle.AutoDubtitle.setReferenceCues(parsedCues)
                                com.nuvio.app.features.sift.SiftSceneSkip.setSubtitleCues(
                                    cues = parsedCues,
                                    detectClues = latestSiftSettings.value.sceneSkipSubtitleClues,
                                )
                                if (wantCensor) {
                                    siftEngine.setCues(parsedCues)
                                    siftAudioListener?.onSeek(bridge.getPositionMs().coerceAtLeast(0L) * 1_000L)
                                }
                            }
                            if (wantCensor) {
                                val censored = SiftSubtitleCensor.censorFile(
                                    content = body,
                                    matcher = SiftPreferencesRepository.matcher(),
                                )
                                val extension = when {
                                    censored.trimStart().startsWith("WEBVTT") -> "vtt"
                                    censored.contains("[Events]", ignoreCase = true) -> "ass"
                                    else -> "srt"
                                }
                                val prefix = "sift_${url.hashCode().toUInt().toString(16)}_"
                                val fileName = "$prefix${censored.hashCode().toUInt().toString(16)}.$extension"
                                val path = IosAutoSyncMpvPlatform.writeSubtitleFile(
                                    fileName = fileName,
                                    stalePrefix = prefix,
                                    content = censored,
                                )
                                if (path != null && isActive) {
                                    bridge.replaceExternalSubtitle(url, path)
                                }
                            }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (error: Exception) {
                            Logger.w(TAG, error) { "Failed to pre-load addon subtitle for Sift; falling back to live overlay" }
                        }
                    }
                }
            }

            override fun clearExternalSubtitle() {
                siftSubtitleJobHolder[0]?.cancel()
                siftSubtitleJobHolder[0] = null
                siftEngine.setCues(null)
                dubtitleCoordinator.activeSubtitleUrl = null
                bridge.clearExternalSubtitle()
            }

            override fun clearExternalSubtitleAndSelect(trackIndex: Int) {
                siftSubtitleJobHolder[0]?.cancel()
                siftSubtitleJobHolder[0] = null
                siftEngine.setCues(null)
                dubtitleCoordinator.activeSubtitleUrl = null
                val trackId = if (trackIndex < 0) {
                    -1
                } else {
                    val count = bridge.getSubtitleTrackCount()
                    if (count <= 0) {
                        trackIndex + 1
                    } else {
                        (0 until count)
                            .firstNotNullOfOrNull { at ->
                                if (bridge.getSubtitleTrackIndex(at) == trackIndex) {
                                    bridge.getSubtitleTrackId(at).toIntOrNull()
                                } else {
                                    null
                                }
                            }
                            ?: if (trackIndex in 0 until count) {
                                bridge.getSubtitleTrackId(trackIndex).toIntOrNull() ?: (trackIndex + 1)
                            } else {
                                trackIndex + 1
                            }
                    }
                }
                bridge.clearExternalSubtitleAndSelect(trackId)
            }

            override fun setSubtitleDelayMs(delayMs: Int) {
                val clamped = delayMs.coerceIn(SUBTITLE_DELAY_MIN_MS, SUBTITLE_DELAY_MAX_MS)
                siftEngine.setSubtitleDelayMs(clamped)
                bridge.setSubtitleDelayMs(clamped)
            }

            override val supportsAssStyleCustomization = true

            override val rendersAssNatively = true

            override fun applySubtitleStyle(style: SubtitleStyleState) {
                subtitleStyle = style
                bridge.applySubtitleStyle(
                    textColor = style.textColor.toMpvColorString(),
                    backgroundColor = style.backgroundColor.toMpvColorString(),
                    outlineColor = style.outlineColor.toMpvColorString(),
                    outlineSize = if (style.outlineEnabled) style.outlineWidth.toFloat() else 0f,
                    bold = style.bold,
                    fontSize = style.toMpvSubtitleFontSize(),
                    subPos = style.toMpvSubtitlePosition(),
                    stripSdh = style.stripSdh,
                    styledOverlay = style.usesStyledOverlay,
                    customizeAss = style.appearance.customizeAss,
                    assScale = style.assScale,
                )
            }
        }
    }

    // AutoSync: the original subtitle shows right away and a confident result replaces it.
    val autoSyncCoordinator = remember(sourceUrl, sanitizedSourceHeaders, coroutineScope) {
        val subtitleHeaders: (String) -> Map<String, String> = { subtitleUrl ->
            latestExternalSubtitles.value
                .firstOrNull { it.url == subtitleUrl }
                ?.headers
                .orEmpty()
        }
        AutoSyncMpvCoordinator(
            scope = coroutineScope,
            sourceUrl = sourceUrl,
            sourceHeaders = sanitizedSourceHeaders,
            getSubtitleHeaders = subtitleHeaders,
            getPreferredLanguage = { latestPlayerSettings.value.preferredSubtitleLanguage },
            platform = IosAutoSyncMpvPlatform,
            audioFallbackFactory = {
                createIosAudioSyncFallback(
                    scope = coroutineScope,
                    bridge = bridge,
                    sourceUrl = sourceUrl,
                    sourceHeaders = sanitizedSourceHeaders,
                    getSubtitleHeaders = subtitleHeaders,
                )
            },
        )
    }
    DisposableEffect(autoSyncCoordinator) {
        onDispose { autoSyncCoordinator.dispose() }
    }
    val autoSyncController = remember(controller, autoSyncCoordinator, siftEngine, siftAudioListener) {
        object :
            AutoSyncMpvEngineController(
                base = controller,
                coordinator = autoSyncCoordinator,
                replaceExternalSubtitle = { replacedUrl, path ->
                    siftSubtitleJobHolder[0]?.cancel()
                    siftSubtitleJobHolder[0] = null
                    // Keep SiftEngine cues aligned with the AutoSync'd subtitle timestamps.
                    val syncedBody = runCatching {
                        NSString.stringWithContentsOfFile(path, NSUTF8StringEncoding, null)
                    }.getOrNull()
                    val sNow = latestSiftSettings.value
                    val animeNow = latestIsAnime.value
                    val wantCensor = sNow.effectiveRemoveProfanity(animeNow)
                    if (!syncedBody.isNullOrEmpty() && (wantCensor || sNow.effectiveDubtitles(animeNow) || com.nuvio.app.features.sift.dubtitle.AutoDubtitle.active)) {
                        val cues = CleanCue.parse(syncedBody)
                        if (cues.isNotEmpty()) {
                            com.nuvio.app.features.sift.dubtitle.AutoDubtitle.setReferenceCues(cues)
                            if (wantCensor) {
                                siftEngine.setCues(cues)
                                siftAudioListener?.onSeek(bridge.getPositionMs().coerceAtLeast(0L) * 1_000L)
                            }
                        }
                    }
                    bridge.replaceExternalSubtitle(replacedUrl, path)
                },
            ),
            PlayerSystemControlSource by controller {}
    }

    LaunchedEffect(autoSyncController, sourceUrl, sourceAudioUrl, sourceHeaders, sourceResponseHeaders) {
        latestOnControllerReady.value(autoSyncController)
    }

    // Load file and set initial state
    LaunchedEffect(bridge, sourceUrl, sourceAudioUrl, sourceHeaders, clearKeys, externalSubtitles) {
        siftEngine.reset()
        com.nuvio.app.features.sift.dubtitle.AutoDubtitle.active = false
        com.nuvio.app.features.sift.dubtitle.AutoDubtitle.clearReference()
        com.nuvio.app.features.sift.dubtitle.AutoDubtitle.clearTranscript()
        latestSiftSettings.value.applyTo(
            siftEngine,
            modelReady = latestSpeechModel.value.downloaded,
            isAnime = latestIsAnime.value,
        )
        bridge.setSiftMuteSchedule(emptyList())
        bridge.setSiftMuted(false)
        bridge.applyIosVideoOutputSettings(latestPlayerSettings.value)
        bridge.applyIosBufferAndNetworkSettings(latestSiftSettings.value)
        bridge.loadFileWithAudio(
            videoUrl = sourceUrl,
            audioUrl = sourceAudioUrl,
            headersJson = encodePlaybackHeadersForBridge(sourceHeaders),
            subtitlesJson = encodeExternalSubtitlesForBridge(externalSubtitles),
            lavfOptions = clearKeys?.let(::clearKeyLavfOptions).orEmpty(),
        )
        if (playWhenReady) {
            bridge.play()
        } else {
            bridge.pause()
        }
    }

    // Update playWhenReady
    LaunchedEffect(bridge, playWhenReady) {
        if (playWhenReady) bridge.play() else bridge.pause()
    }

    // Update resize mode
    LaunchedEffect(bridge, resizeMode) {
        bridge.setResizeMode(
            when (resizeMode) {
                PlayerResizeMode.Fit -> 0
                PlayerResizeMode.Fill -> 1
                PlayerResizeMode.Zoom -> 2
            }
        )
    }

    LaunchedEffect(bridge, playerSettings) {
        bridge.applyIosVideoOutputSettings(playerSettings)
    }

    LaunchedEffect(
        bridge,
        siftSettings.mpvCacheEnabled,
        siftSettings.mpvDemuxerMaxBytesMb,
        siftSettings.mpvDemuxerMaxBackBytesMb,
        siftSettings.mpvReadaheadSecs,
        siftSettings.parallelConnectionsEnabled,
        siftSettings.parallelConnectionCount,
        siftSettings.parallelChunkSizeKb,
    ) {
        bridge.applyIosBufferAndNetworkSettings(siftSettings)
    }

    LaunchedEffect(bridge, removeProfanity) {
        bridge.setSiftCensorSubtitles(removeProfanity)
    }

    // Live visible-line mute hook: uses SiftEngine word-exact placement for built-in subtitles
    // when speech listening is active, and falls back to whole-line mute when unplaced or offline.
    val sceneSkipState by com.nuvio.app.features.sift.SiftSceneSkip.state.collectAsStateWithLifecycle()
    LaunchedEffect(bridge, siftEngine, subtitleText, removeProfanity, muteSwears, siftSettings.listenToAudio, speechModel.downloaded, sceneSkipState.muteAudio) {
        val sceneHideMute = sceneSkipState.muteAudio
        if (!removeProfanity || !muteSwears) {
            bridge.setSiftMuted(sceneHideMute)
            return@LaunchedEffect
        }
        val posUs = bridge.getPositionMs().coerceAtLeast(0L) * 1_000L
        if (siftEngine.cuesKnown()) {
            // Addon cues drive the millisecond schedule; only mute whole-line if schedule hasn't caught up yet.
            val fallback = !siftEngine.isListening() &&
                siftEngine.schedule.isEmpty &&
                SiftMute.shouldMute(subtitleText, SiftPreferencesRepository.matcher())
            bridge.setSiftMuted(fallback || sceneHideMute)
        } else {
            val beforeVersion = siftEngine.schedule.version
            val muteWholeLine = siftEngine.onVisibleLine(subtitleText, posUs)
            if (siftEngine.schedule.version != beforeVersion) {
                bridge.setSiftMuteSchedule(siftEngine.schedule.snapshotRangesMs().toList())
            }
            bridge.setSiftMuted(muteWholeLine || sceneHideMute)
        }
    }

    // Polling for snapshots + SiftEngine tick + schedule push
    LaunchedEffect(bridge, siftEngine, siftAudioListener, dubtitleCoordinator) {
        var lastReportedError: String? = null
        var lastPosMs = -1L
        var lastScheduleVersion = -1L
        var lastAudioTrackKey: String? = null
        var wasAutoDubActive = false
        while (isActive) {
            val isLoading = bridge.getIsLoading()
            val isOpening = bridge.getIsOpening()
            val isPlaying = bridge.getIsPlaying()
            val isEnded = bridge.getIsEnded()
            val durationMs = bridge.getDurationMs()
            val positionMs = bridge.getPositionMs()
            val bufferedMs = bridge.getBufferedMs()
            val speed = bridge.getPlaybackSpeed()

            val snapshot = PlayerPlaybackSnapshot(
                isLoading = isLoading,
                isOpening = isOpening,
                isPlaying = isPlaying,
                isEnded = isEnded,
                durationMs = durationMs,
                positionMs = positionMs,
                bufferedPositionMs = bufferedMs,
                playbackSpeed = speed,
            )
            latestOnSnapshot.value(snapshot)

            // Drive SiftEngine & SiftAudioListener with current playhead
            val posUs = positionMs.coerceAtLeast(0L) * 1_000L
            if (lastPosMs >= 0L && abs(positionMs - lastPosMs) > 2_500L) {
                siftEngine.onSeek(posUs)
                siftAudioListener?.onSeek(posUs)
            }
            lastPosMs = positionMs
            siftAudioListener?.playheadUs = posUs

            val audioTrackKey = bridge.selectedAudioTrackKey()
            val audioLang = bridge.selectedAudioLanguage()
            val bridgeAudioLangs = bridge.allAudioLanguages()
            DubtitleStatus.currentContentKey?.let { key -> dubtitleCoordinator.setContentKey(key) }
            val nextIsAnime = DubtitleStatus.isAnimeContent || SiftContentClassifier.isAnime(
                contentType = DubtitleStatus.contentType,
                videoId = DubtitleStatus.currentContentKey,
                parentMetaId = DubtitleStatus.parentMetaId,
                streamText = DubtitleStatus.sourceName,
                audioLanguages = bridgeAudioLangs,
            )
            if (nextIsAnime != isAnimeSession) {
                isAnimeSession = nextIsAnime
                dubtitleCoordinator.setAnimeContent(nextIsAnime)
            }
            if (audioTrackKey != null && audioTrackKey != lastAudioTrackKey) {
                val changedAfterStart = lastAudioTrackKey != null
                lastAudioTrackKey = audioTrackKey
                SiftDiagnostics.record("Player", "audio track -> $audioTrackKey (lang=${audioLang ?: "none"}, allLangs=${bridgeAudioLangs.joinToString(",")}, isAnime=$nextIsAnime)")
                if (changedAfterStart) {
                    siftEngine.onSeek(posUs)
                    siftAudioListener?.onAudioTrackChanged(posUs)
                }
            }
            dubtitleCoordinator.isEnglishAudio = SiftDubtitleCoordinator.isEnglishOrUnknownAudio(audioLang)

            val settingsNow = latestSiftSettings.value
            val autoDubNow = com.nuvio.app.features.sift.dubtitle.AutoDubtitle.active
            if (autoDubNow && !wasAutoDubActive) {
                dubtitleCoordinator.pauseForAutoDubtitle()
                siftAudioListener?.onAutoDubtitleActivated(posUs)
            }
            wasAutoDubActive = autoDubNow
            if (autoDubNow) {
                // Pass the full look-ahead heard timeline plus listener coverage so AutoDubtitle
                // builds stable complete sentences ahead of playback — never popping word by word.
                val recentWords = siftEngine.heardBetween(
                    (posUs - 20_000_000L).coerceAtLeast(0L),
                    Long.MAX_VALUE,
                )
                val censorFn = if (settingsNow.effectiveRemoveProfanity(nextIsAnime)) {
                    SiftPreferencesRepository.matcher()::censor
                } else {
                    null
                }
                com.nuvio.app.features.sift.dubtitle.AutoDubtitle.update(
                    words = recentWords,
                    playheadUs = posUs,
                    censor = censorFn,
                    coveredUntilUs = siftAudioListener?.coveredUntilUs ?: Long.MAX_VALUE,
                )
                com.nuvio.app.features.sift.dubtitle.SiftDubtitleCacheUploader.maybeUpload(
                    scope = coroutineScope,
                    contentKey = DubtitleStatus.currentContentKey,
                    durationMs = durationMs,
                    forceFinal = false,
                )
            }
            if (settingsNow.effectiveMuteProfanity(nextIsAnime)) {
                siftEngine.tick(posUs)
                val ver = siftEngine.schedule.version
                if (ver != lastScheduleVersion) {
                    lastScheduleVersion = ver
                    bridge.setSiftMuteSchedule(siftEngine.schedule.snapshotRangesMs().toList())
                }
            } else {
                if (autoDubNow) {
                    siftEngine.pruneHeardBefore(posUs - 25_000_000L)
                }
                if (lastScheduleVersion != 0L) {
                    lastScheduleVersion = 0L
                    bridge.setSiftMuteSchedule(emptyList())
                }
            }

            val errorMessage = bridge.getErrorMessage().ifBlank { null }
            if (errorMessage != lastReportedError) {
                lastReportedError = errorMessage
                latestOnError.value(errorMessage)
            }
            delay(250L)
        }
    }

    // Cleanup
    DisposableEffect(bridge) {
        bridge.setSubtitleTextHandler { subtitleText = it }
        onDispose {
            siftSubtitleJobHolder[0]?.cancel()
            siftSubtitleJobHolder[0] = null
            siftHeadStartJobHolder[0]?.cancel()
            siftHeadStartJobHolder[0] = null
            bridge.setSiftMuteSchedule(emptyList())
            bridge.setSiftMuted(false)
            bridge.setSubtitleTextHandler(null)
            com.nuvio.app.features.sift.dubtitle.SiftDubtitleCacheUploader.maybeUpload(
                scope = coroutineScope,
                contentKey = DubtitleStatus.currentContentKey,
                durationMs = bridge.getDurationMs(),
                forceFinal = true,
            )
            bridge.destroy()
        }
    }

    // Render the player view
    Box(modifier = modifier) {
        UIKitViewController(
            factory = { bridge.createPlayerViewController() },
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { size ->
                    if (size.width > 1 && size.height > 1) {
                        bridge.syncVideoSurfaceLayout(
                            width = with(density) { size.width.toDp().value.toDouble() },
                            height = with(density) { size.height.toDp().value.toDouble() },
                        )
                    }
                },
            onResize = { viewController, rect ->
                viewController.view.setFrame(rect)
                rect.useContents {
                    bridge.syncVideoSurfaceLayout(
                        width = size.width,
                        height = size.height,
                    )
                }
            },
            interactive = false,
        )
        val subtitleCues = remember(subtitleText, removeProfanity) {
            val displayText = if (removeProfanity && subtitleText.isNotEmpty()) {
                SiftSubtitleCensor.censorLinePreservingTags(
                    subtitleText,
                    SiftPreferencesRepository.matcher(),
                )
            } else {
                subtitleText
            }
            parseMpvSubtitleText(displayText)
        }
        StyledSubtitleOverlay(subtitleCues, subtitleStyle)
        
        if (useNativeController) {
            var isPlayingLocal by remember { mutableStateOf(playWhenReady) }
            
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(if (!isPlayingLocal) Color.Black.copy(alpha = 0.4f) else Color.Transparent)
                    .clickable {
                        if (isPlayingLocal) {
                            bridge.pause()
                            isPlayingLocal = false
                        } else {
                            bridge.play()
                            isPlayingLocal = true
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                if (!isPlayingLocal) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = stringResource(Res.string.action_play),
                        tint = Color.White,
                        modifier = Modifier.size(64.dp)
                    )
                }
            }
        }
    }
}

private fun NuvioPlayerBridge.selectedAudioLanguage(): String? =
    (0 until getAudioTrackCount())
        .firstOrNull { isAudioTrackSelected(it) }
        ?.let { getAudioTrackLang(it) }
        ?.takeIf { it.isNotBlank() }

private fun NuvioPlayerBridge.selectedAudioTrackKey(): String? =
    (0 until getAudioTrackCount())
        .firstOrNull { isAudioTrackSelected(it) }
        ?.let { "${getAudioTrackId(it)}:${getAudioTrackLang(it)}" }

private fun NuvioPlayerBridge.allAudioLanguages(): List<String> =
    (0 until getAudioTrackCount())
        .mapNotNull { getAudioTrackLang(it).takeIf { lang -> lang.isNotBlank() } }

private fun NuvioPlayerBridge.applyIosVideoOutputSettings(settings: PlayerSettingsUiState) {
    configureAudioOutput(audioOutput = settings.iosAudioOutputMode.mpvValue)
    configureVideoOutput(
        hardwareDecoder = settings.iosHardwareDecoderMode.mpvValue,
        targetColorspaceHint = settings.iosTargetColorspaceHintEnabled,
        toneMapping = settings.iosToneMappingMode.mpvValue,
        hdrComputePeak = settings.iosHdrComputePeakEnabled,
        targetPrimaries = settings.iosTargetPrimaries.mpvValue,
        targetTransfer = settings.iosTargetTransfer.mpvValue,
        extendedDynamicRange = settings.iosExtendedDynamicRangeEnabled,
        deband = settings.iosDebandEnabled,
        interpolation = settings.iosInterpolationEnabled,
        brightness = settings.iosBrightness,
        contrast = settings.iosContrast,
        saturation = settings.iosSaturation,
        gamma = settings.iosGamma,
    )
}

private fun NuvioPlayerBridge.applyIosBufferAndNetworkSettings(settings: com.nuvio.app.features.sift.SiftSettingsSnapshot) {
    configureBufferAndNetwork(
        cacheEnabled = settings.mpvCacheEnabled,
        demuxerMaxBytesMb = settings.mpvDemuxerMaxBytesMb,
        demuxerMaxBackBytesMb = settings.mpvDemuxerMaxBackBytesMb,
        readaheadSecs = settings.mpvReadaheadSecs,
        parallelConnectionsEnabled = settings.parallelConnectionsEnabled,
        parallelConnectionCount = settings.parallelConnectionCount,
        parallelChunkSizeKb = settings.parallelChunkSizeKb,
    )
}

private fun Color.toMpvColorString(): String {
    val alphaInt = (alpha * 255f).toInt().coerceIn(0, 255)
    val redInt = (red * 255f).toInt().coerceIn(0, 255)
    val greenInt = (green * 255f).toInt().coerceIn(0, 255)
    val blueInt = (blue * 255f).toInt().coerceIn(0, 255)
    return buildString {
        append('#')
        append(alphaInt.toHexByte())
        append(redInt.toHexByte())
        append(greenInt.toHexByte())
        append(blueInt.toHexByte())
    }
}

private fun SubtitleStyleState.toMpvSubtitlePosition(): Int =
    (100 - (bottomOffset / 2)).coerceIn(0, 150)

private fun SubtitleStyleState.toMpvSubtitleFontSize(): Float =
    (fontSizeSp * 3f).coerceIn(18f, 96f)

private fun Int.toHexByte(): String {
    val digits = "0123456789ABCDEF"
    val value = coerceIn(0, 255)
    return buildString {
        append(digits[value / 16])
        append(digits[value % 16])
    }
}

private fun encodeExternalSubtitlesForBridge(subtitles: List<com.nuvio.app.features.streams.StreamSubtitle>): String? {
    if (subtitles.isEmpty()) return null
    return runCatching {
        Json.encodeToString(subtitles)
    }.getOrNull()
}

private fun encodePlaybackHeadersForBridge(headers: Map<String, String>): String? {
    val sanitized = sanitizePlaybackHeaders(headers)
    if (sanitized.isEmpty()) {
        return null
    }
    return runCatching {
        Json.encodeToString(sanitized)
    }.getOrNull()
}
