package com.nuvio.app.features.sift

import com.nuvio.app.core.network.createApiHttpClient
import com.nuvio.app.features.sift.dubtitle.SiftAiProofreader
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

enum class SceneSkipCategory(val id: String, val label: String) {
    NUDITY("nudity", "Nudity"),
    SEX("sex", "Adult scene"),
    INTIMATE("intimate", "Intimate scene");

    companion object {
        fun fromId(raw: String?): SceneSkipCategory = when (raw?.trim()?.lowercase()) {
            "nudity", "nude", "bare", "buttocks", "breasts", "frontal" -> NUDITY
            "intimate", "suggestive", "sensual", "kissing" -> INTIMATE
            else -> SEX
        }
    }
}

enum class SceneSkipSource(val id: String, val label: String, val priority: Int) {
    USER("user", "Flagged by you", 4),
    COMMUNITY("community", "Community", 3),
    SUBTITLE_CLUE("subtitle", "Subtitle clues", 2),
    VISUAL("visual", "Visual scan", 1);

    companion object {
        fun fromId(raw: String?): SceneSkipSource = when (raw?.trim()?.lowercase()) {
            "user" -> USER
            "community" -> COMMUNITY
            "visual" -> VISUAL
            else -> SUBTITLE_CLUE
        }
    }
}

enum class SceneSkipAction(val id: String, val label: String) {
    PROMPT("prompt", "Ask to skip"),
    AUTO_SKIP("auto_skip", "Auto-skip"),
    HIDE_MUTE("hide_mute", "Hide screen & mute");

    companion object {
        fun fromId(raw: String?): SceneSkipAction = entries.firstOrNull { it.id == raw } ?: PROMPT
    }
}

@Serializable
data class SceneSkipSegment(
    val id: String,
    val startMs: Long,
    val endMs: Long,
    val category: String = SceneSkipCategory.SEX.id,
    val source: String = SceneSkipSource.SUBTITLE_CLUE.id,
    val confidence: Float = 1f,
    val note: String? = null,
    val votes: Int = 1,
) {
    val categoryEnum: SceneSkipCategory get() = SceneSkipCategory.fromId(category)
    val sourceEnum: SceneSkipSource get() = SceneSkipSource.fromId(source)
    val durationSec: Int get() = ((endMs - startMs).coerceAtLeast(0L) / 1_000L).toInt()
}

data class SkippedSceneSummary(
    val segment: SceneSkipSegment,
    val missedDialogue: List<String>,
    val aiSummary: String? = null,
    val shownAtPositionMs: Long = 0L,
)

data class SceneSkipUiState(
    val enabled: Boolean = false,
    val upcomingPrompt: SceneSkipSegment? = null,
    val hiddenScene: SceneSkipSegment? = null,
    val activeMissedDialogue: List<String> = emptyList(),
    val activeAiSummary: String? = null,
    val skippedSummaryCard: SkippedSceneSummary? = null,
    val pendingAutoSeekMs: Long? = null,
    val muteAudio: Boolean = false,
    val flaggingStartMs: Long? = null,
    val segmentCount: Int = 0,
    val positionMs: Long = 0L,
)

/**
 * Nuvio Sift Flagship #3 — Adult Content Filter / Scene Skipping Engine.
 *
 * Layered, zero-cost-at-scale detection:
 * 1. Community & user skip lists (MovieContentFilter / VideoSkip parser + `sift-nuvio.vercel.app/scenes` hub)
 * 2. Subtitle & SDH clue clustering with combat/injury false-positive filtering
 * 3. In-player "Flag this scene" / "Flag last 30s" saved locally & shared to hub
 * 4. Optional experimental on-device visual nudity look-ahead detections (iPhone)
 */
object SiftSceneSkip {
    private const val HUB_ENDPOINT = "https://sift-nuvio.vercel.app/scenes"
    private const val STORE_KEY = "sift_scene_skip_user_v1"
    private const val MAX_STORED_TITLES = 60
    private const val LEAD_IN_PROMPT_MS = 5_000L
    private const val AUTO_SKIP_PAD_MS = 250L
    private const val SUMMARY_SHOW_WINDOW_MS = 12_000L

    @Serializable
    private data class LocalStoreBlob(
        val titles: Map<String, List<SceneSkipSegment>> = emptyMap(),
    )

    @Serializable
    private data class CommunityGetResponse(
        val contentKey: String = "",
        val segments: List<SceneSkipSegment> = emptyList(),
    )

    @Serializable
    private data class CommunityPostPayload(
        val contentKey: String,
        val startMs: Long,
        val endMs: Long,
        val category: String,
        val note: String? = null,
    )

    private val lock = SynchronizedObject()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val http by lazy { createApiHttpClient() }
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var storeLoaded = false
    private val userStore = LinkedHashMap<String, List<SceneSkipSegment>>()
    private val communityCache = HashMap<String, List<SceneSkipSegment>>()
    private val fetchedKeys = HashSet<String>()

    private var activeContentKey: String? = null
    private var subtitleCues: List<CleanCue> = emptyList()
    private var subtitleSegments: List<SceneSkipSegment> = emptyList()
    private var communitySegments: List<SceneSkipSegment> = emptyList()
    private var userSegments: List<SceneSkipSegment> = emptyList()
    private var visualSegments: List<SceneSkipSegment> = emptyList()
    private var mergedSegments: List<SceneSkipSegment> = emptyList()

    private val dismissedIds = HashSet<String>()
    private val forcedHideIds = HashSet<String>()
    private val autoSkippedIds = HashSet<String>()
    private val aiSummaryCache = HashMap<String, String>()
    private val aiSummaryInFlight = HashSet<String>()
    private var flaggingStartMs: Long? = null
    private var activeSkippedCard: SkippedSceneSummary? = null
    private var pendingAutoSeek: Long? = null

    private val _state = MutableStateFlow(SceneSkipUiState())
    val state: StateFlow<SceneSkipUiState> = _state.asStateFlow()

    /** Starts or switches to a new movie/episode session. */
    fun prepareForContent(contentKey: String?, fetchCommunity: Boolean) {
        val normalized = contentKey?.trim()?.takeIf { it.isNotBlank() }
        var shouldFetch = false
        synchronized(lock) {
            if (activeContentKey == normalized && normalized != null) return
            activeContentKey = normalized
            subtitleCues = emptyList()
            subtitleSegments = emptyList()
            visualSegments = emptyList()
            dismissedIds.clear()
            forcedHideIds.clear()
            autoSkippedIds.clear()
            aiSummaryCache.clear()
            aiSummaryInFlight.clear()
            flaggingStartMs = null
            activeSkippedCard = null
            pendingAutoSeek = null
            ensureStoreLoadedLocked()
            userSegments = normalized?.let { userStore[it] }.orEmpty()
            communitySegments = normalized?.let { communityCache[it] }.orEmpty()
            rebuildMergedLocked()
            if (fetchCommunity && normalized != null && normalized !in fetchedKeys) {
                fetchedKeys.add(normalized)
                shouldFetch = true
            }
        }
        _state.value = SceneSkipUiState(
            enabled = SiftPreferencesRepository.settings.value.sceneSkipEnabled,
            segmentCount = synchronized(lock) { mergedSegments.size },
        )
        if (shouldFetch && normalized != null) {
            fetchCommunityScenesAsync(normalized)
        }
    }

    /** Feeds loaded subtitles for Layer 2 SDH/clue detection + Missed Dialogue / AI summaries. */
    fun setSubtitleCues(cues: List<CleanCue>, detectClues: Boolean) {
        val detected = if (detectClues) detectFromSubtitles(cues) else emptyList()
        synchronized(lock) {
            subtitleCues = cues
            subtitleSegments = detected
            rebuildMergedLocked()
        }
        if (detected.isNotEmpty()) {
            SiftDiagnostics.record("SceneSkip", "subtitle clues flagged ${detected.size} scene(s)")
        }
    }

    /** Adds an experimental on-device visual detection (Layer 4). */
    fun addVisualDetection(startMs: Long, endMs: Long, confidence: Float) {
        if (endMs - startMs < 4_000L || confidence < 0.70f) return
        val seg = SceneSkipSegment(
            id = "vis_${startMs / 1000}_${endMs / 1000}",
            startMs = (startMs - 1_500L).coerceAtLeast(0L),
            endMs = endMs + 2_000L,
            category = SceneSkipCategory.NUDITY.id,
            source = SceneSkipSource.VISUAL.id,
            confidence = confidence,
            note = "Visual look-ahead",
        )
        synchronized(lock) {
            visualSegments = mergeSegments(visualSegments + seg)
            rebuildMergedLocked()
        }
        SiftDiagnostics.record("SceneSkip", "visual look-ahead flagged ${formatClock(seg.startMs)}–${formatClock(seg.endMs)} (conf=${(confidence * 100).toInt()}%)")
    }

    /** Imports MovieContentFilter / VideoSkip / JSON skip text into the current title's segments. */
    fun importSkipText(raw: String): Int {
        val parsed = parseSkipFile(raw)
        if (parsed.isEmpty()) return 0
        synchronized(lock) {
            val key = activeContentKey
            userSegments = mergeSegments(userSegments + parsed)
            if (key != null) {
                ensureStoreLoadedLocked()
                userStore[key] = userSegments
                saveStoreLocked()
            }
            rebuildMergedLocked()
        }
        return parsed.size
    }

    /** Begins live in-player scene flagging at [posMs]. */
    fun beginFlagging(posMs: Long) {
        synchronized(lock) {
            flaggingStartMs = posMs.coerceAtLeast(0L)
        }
        _state.value = _state.value.copy(flaggingStartMs = posMs.coerceAtLeast(0L))
    }

    /** Finishes live flagging at [endMs], persists locally, and optionally uploads to community hub. */
    fun finishFlagging(
        endMs: Long,
        category: SceneSkipCategory = SceneSkipCategory.SEX,
        shareToCommunity: Boolean = SiftPreferencesRepository.settings.value.sceneSkipCommunity,
    ): SceneSkipSegment? {
        val start = synchronized(lock) {
            val s = flaggingStartMs
            flaggingStartMs = null
            s
        } ?: return null
        val sMs = min(start, endMs).coerceAtLeast(0L)
        val eMs = max(start, endMs).coerceAtLeast(sMs + 5_000L)
        return saveUserSegment(sMs, eMs, category, shareToCommunity)
    }

    /** 1-tap "Flag last 30s" for when an unexpected scene just passed or is happening now. */
    fun flagLast30Seconds(
        posMs: Long,
        category: SceneSkipCategory = SceneSkipCategory.SEX,
        shareToCommunity: Boolean = SiftPreferencesRepository.settings.value.sceneSkipCommunity,
    ): SceneSkipSegment {
        val endMs = posMs.coerceAtLeast(5_000L)
        val startMs = (endMs - 30_000L).coerceAtLeast(0L)
        return saveUserSegment(startMs, endMs, category, shareToCommunity)
    }

    fun cancelFlagging() {
        synchronized(lock) { flaggingStartMs = null }
        _state.value = _state.value.copy(flaggingStartMs = null)
    }

    /** Dismisses a specific flagged segment for this playback session ("Show"). */
    fun dismissSegment(segmentId: String) {
        synchronized(lock) {
            dismissedIds.add(segmentId)
            forcedHideIds.remove(segmentId)
        }
        _state.value = _state.value.copy(
            upcomingPrompt = _state.value.upcomingPrompt?.takeUnless { it.id == segmentId },
            hiddenScene = _state.value.hiddenScene?.takeUnless { it.id == segmentId },
            muteAudio = _state.value.hiddenScene?.let { it.id != segmentId } ?: false,
        )
    }

    /** User chose "Hide" on a prompt: activates dark screen + mute for this segment. */
    fun hideSegment(segmentId: String) {
        synchronized(lock) {
            dismissedIds.remove(segmentId)
            forcedHideIds.add(segmentId)
        }
    }

    /** Records a manual skip and pops the Missed Dialogue / AI Summary card. */
    fun recordManualSkip(segment: SceneSkipSegment, posMs: Long, settings: SiftSettingsSnapshot, censorFn: ((String) -> String)?) {
        val dialogue = extractMissedDialogue(segment, censorFn)
        val aiSummary = synchronized(lock) { aiSummaryCache[segment.id] }
        if (aiSummary == null && settings.sceneSkipAiSummary && dialogue.isNotEmpty()) {
            requestAiSummaryAsync(segment.id, dialogue)
        }
        synchronized(lock) {
            autoSkippedIds.add(segment.id)
            forcedHideIds.remove(segment.id)
            activeSkippedCard = SkippedSceneSummary(
                segment = segment,
                missedDialogue = dialogue,
                aiSummary = aiSummary,
                shownAtPositionMs = segment.endMs + AUTO_SKIP_PAD_MS,
            )
        }
    }

    fun dismissSummaryCard() {
        synchronized(lock) { activeSkippedCard = null }
        _state.value = _state.value.copy(skippedSummaryCard = null)
    }

    fun consumePendingAutoSeek(): Long? = synchronized(lock) {
        val target = pendingAutoSeek
        pendingAutoSeek = null
        target
    }

    /** Called on every playback tick (~250 ms) to compute active prompts, dark shield, mute, or auto-skip. */
    fun tick(
        posMs: Long,
        settings: SiftSettingsSnapshot,
        censorFn: ((String) -> String)? = null,
    ): SceneSkipUiState {
        if (!settings.sceneSkipEnabled) {
            val off = SceneSkipUiState(enabled = false, positionMs = posMs)
            _state.value = off
            return off
        }
        val action = SceneSkipAction.fromId(settings.sceneSkipAction)
        var upcoming: SceneSkipSegment? = null
        var hidden: SceneSkipSegment? = null
        var summaryCard: SkippedSceneSummary? = null
        var autoSeekTarget: Long? = null
        var dialogue: List<String> = emptyList()
        var aiSum: String? = null
        var flagStart: Long? = null
        var count = 0

        synchronized(lock) {
            flagStart = flaggingStartMs
            count = mergedSegments.size

            // Expire post-skip summary card after 12 s of playback past the skip point (or if user rewound before it).
            activeSkippedCard?.let { card ->
                val elapsed = posMs - card.shownAtPositionMs
                if (elapsed > SUMMARY_SHOW_WINDOW_MS || posMs < card.segment.startMs) {
                    activeSkippedCard = null
                } else {
                    val freshSummary = aiSummaryCache[card.segment.id]
                    if (freshSummary != null && card.aiSummary != freshSummary) {
                        activeSkippedCard = card.copy(aiSummary = freshSummary)
                    }
                }
            }

            // Find active or upcoming (within 5 s) non-dismissed segment
            val activeSeg = mergedSegments.firstOrNull { seg ->
                seg.id !in dismissedIds && posMs >= seg.startMs && posMs < seg.endMs
            }
            val leadSeg = activeSeg ?: mergedSegments.firstOrNull { seg ->
                seg.id !in dismissedIds && posMs >= (seg.startMs - LEAD_IN_PROMPT_MS) && posMs < seg.startMs
            }

            // Pre-warm AI summary 5 s ahead so it's instant when the scene skips/hides!
            if (leadSeg != null && settings.sceneSkipAiSummary && leadSeg.id !in aiSummaryCache && leadSeg.id !in aiSummaryInFlight) {
                val preLines = extractMissedDialogueLocked(leadSeg, censorFn)
                if (preLines.isNotEmpty()) {
                    aiSummaryInFlight.add(leadSeg.id)
                    requestAiSummaryAsync(leadSeg.id, preLines)
                }
            }

            if (activeSeg != null) {
                val forceHide = activeSeg.id in forcedHideIds
                when {
                    forceHide || action == SceneSkipAction.HIDE_MUTE -> {
                        hidden = activeSeg
                        dialogue = extractMissedDialogueLocked(activeSeg, censorFn)
                        aiSum = aiSummaryCache[activeSeg.id]
                    }
                    action == SceneSkipAction.AUTO_SKIP && activeSeg.id !in autoSkippedIds -> {
                        autoSkippedIds.add(activeSeg.id)
                        val jumpTo = activeSeg.endMs + AUTO_SKIP_PAD_MS
                        pendingAutoSeek = jumpTo
                        autoSeekTarget = jumpTo
                        val lines = extractMissedDialogueLocked(activeSeg, censorFn)
                        activeSkippedCard = SkippedSceneSummary(
                            segment = activeSeg,
                            missedDialogue = lines,
                            aiSummary = aiSummaryCache[activeSeg.id],
                            shownAtPositionMs = jumpTo,
                        )
                    }
                    else -> {
                        upcoming = activeSeg
                    }
                }
            } else if (leadSeg != null && action != SceneSkipAction.AUTO_SKIP) {
                upcoming = leadSeg
            }

            summaryCard = activeSkippedCard
            if (autoSeekTarget == null) autoSeekTarget = pendingAutoSeek
        }

        val next = SceneSkipUiState(
            enabled = true,
            upcomingPrompt = upcoming,
            hiddenScene = hidden,
            activeMissedDialogue = dialogue,
            activeAiSummary = aiSum,
            skippedSummaryCard = summaryCard,
            pendingAutoSeekMs = autoSeekTarget,
            muteAudio = hidden != null,
            flaggingStartMs = flagStart,
            segmentCount = count,
            positionMs = posMs,
        )
        _state.value = next
        return next
    }

    /** Clears all locally flagged scenes & caches (for Storage & Cache screen). */
    fun clearAll() {
        synchronized(lock) {
            userStore.clear()
            communityCache.clear()
            fetchedKeys.clear()
            userSegments = emptyList()
            communitySegments = emptyList()
            visualSegments = emptyList()
            rebuildMergedLocked()
            storeLoaded = true
            SiftPreferencesRepository.writeString(STORE_KEY, "")
        }
        _state.value = SceneSkipUiState(enabled = SiftPreferencesRepository.settings.value.sceneSkipEnabled)
    }

    private fun saveUserSegment(
        startMs: Long,
        endMs: Long,
        category: SceneSkipCategory,
        shareToCommunity: Boolean,
    ): SceneSkipSegment {
        val seg = SceneSkipSegment(
            id = "usr_${startMs / 1000}_${endMs / 1000}",
            startMs = startMs,
            endMs = endMs,
            category = category.id,
            source = SceneSkipSource.USER.id,
            confidence = 1f,
            note = "Flagged by user",
        )
        val key = synchronized(lock) {
            val k = activeContentKey
            userSegments = mergeSegments(userSegments + seg)
            if (k != null) {
                ensureStoreLoadedLocked()
                userStore[k] = userSegments
                saveStoreLocked()
            }
            rebuildMergedLocked()
            k
        }
        SiftDiagnostics.record("SceneSkip", "flagged ${formatClock(startMs)}–${formatClock(endMs)} (${category.label})")
        if (shareToCommunity && key != null) {
            uploadFlaggedSceneAsync(key, seg)
        }
        return seg
    }

    private fun extractMissedDialogue(segment: SceneSkipSegment, censorFn: ((String) -> String)?): List<String> =
        synchronized(lock) { extractMissedDialogueLocked(segment, censorFn) }

    private fun extractMissedDialogueLocked(segment: SceneSkipSegment, censorFn: ((String) -> String)?): List<String> {
        val startUs = segment.startMs * 1_000L
        val endUs = segment.endMs * 1_000L
        val out = ArrayList<String>()
        for (cue in subtitleCues) {
            if (cue.endUs < startUs || cue.startUs > endUs) continue
            val raw = cue.text.replace('\n', ' ').trim()
            if (raw.isEmpty()) continue
            val clean = censorFn?.invoke(raw) ?: raw
            if (out.lastOrNull() != clean) out.add(clean)
            if (out.size >= 16) break
        }
        return out
    }

    private fun requestAiSummaryAsync(segmentId: String, dialogueLines: List<String>) {
        bgScope.launch {
            val summary = runCatching { SiftAiProofreader.summarizeSkippedScene(dialogueLines) }.getOrNull()
            synchronized(lock) {
                aiSummaryInFlight.remove(segmentId)
                if (!summary.isNullOrBlank()) {
                    aiSummaryCache[segmentId] = summary
                }
            }
        }
    }

    private fun fetchCommunityScenesAsync(contentKey: String) {
        bgScope.launch {
            runCatching {
                val resp = http.get(HUB_ENDPOINT) {
                    parameter("id", contentKey)
                }
                if (resp.status.value in 200..299) {
                    val parsed = json.decodeFromString<CommunityGetResponse>(resp.bodyAsText())
                    val valid = parsed.segments.filter { it.endMs > it.startMs + 2_000L }
                    synchronized(lock) {
                        communityCache[contentKey] = valid
                        if (activeContentKey == contentKey) {
                            communitySegments = valid
                            rebuildMergedLocked()
                        }
                    }
                    if (valid.isNotEmpty()) {
                        SiftDiagnostics.record("SceneSkip", "loaded ${valid.size} community scene(s) for $contentKey")
                    }
                }
            }
        }
    }

    private fun uploadFlaggedSceneAsync(contentKey: String, seg: SceneSkipSegment) {
        bgScope.launch {
            runCatching {
                val payload = CommunityPostPayload(
                    contentKey = contentKey,
                    startMs = seg.startMs,
                    endMs = seg.endMs,
                    category = seg.category,
                    note = seg.note,
                )
                http.post(HUB_ENDPOINT) {
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(payload))
                }
                SiftDiagnostics.record("SceneSkip", "shared scene timestamp for $contentKey")
            }
        }
    }

    private fun rebuildMergedLocked() {
        mergedSegments = mergeSegments(userSegments + communitySegments + subtitleSegments + visualSegments)
    }

    private fun ensureStoreLoadedLocked() {
        if (storeLoaded) return
        storeLoaded = true
        val raw = SiftPreferencesRepository.readString(STORE_KEY) ?: return
        runCatching {
            val blob = json.decodeFromString<LocalStoreBlob>(raw)
            userStore.clear()
            userStore.putAll(blob.titles)
        }
    }

    private fun saveStoreLocked() {
        while (userStore.size > MAX_STORED_TITLES) {
            val oldest = userStore.keys.firstOrNull() ?: break
            userStore.remove(oldest)
        }
        val encoded = runCatching { json.encodeToString(LocalStoreBlob(LinkedHashMap(userStore))) }.getOrNull() ?: return
        SiftPreferencesRepository.writeString(STORE_KEY, encoded)
    }

    // -----------------------------------------------------------------------
    // Pure, unit-testable detection & skip-file parsing
    // -----------------------------------------------------------------------

    /**
     * Layer 2: Detects adult/sex scenes from SDH/CC subtitle tags & clustered intimate clues
     * while aggressively guarding against combat/injury false positives (e.g. `[panting]` in a fight).
     */
    internal fun detectFromSubtitles(cues: List<CleanCue>): List<SceneSkipSegment> {
        if (cues.isEmpty()) return emptyList()
        data class ClueHit(val startMs: Long, val endMs: Long, val strong: Boolean, val category: SceneSkipCategory)
        val hits = ArrayList<ClueHit>()

        for (i in cues.indices) {
            val text = cues[i].text.trim()
            if (text.isEmpty()) continue
            val lower = text.lowercase()

            val isStrongSdh = STRONG_SEXUAL_SDH.any { lower.contains(it) }
            if (isStrongSdh) {
                hits.add(ClueHit(cues[i].startUs / 1_000L, cues[i].endUs / 1_000L, strong = true, category = SceneSkipCategory.SEX))
                continue
            }

            val isSoftSdh = SOFT_INTIMATE_SDH.any { lower.contains(it) }
            if (isSoftSdh) {
                // Check 20 s surrounding window for combat / pain / sports context -> skip if found!
                val centerUs = cues[i].startUs
                var hasCombatContext = false
                var j = (i - 6).coerceAtLeast(0)
                val maxJ = (i + 6).coerceAtMost(cues.lastIndex)
                while (j <= maxJ) {
                    if (abs(cues[j].startUs - centerUs) <= 20_000_000L) {
                        val nearbyLower = cues[j].text.lowercase()
                        if (COMBAT_OR_INJURY_WORDS.any { containsWord(nearbyLower, it) }) {
                            hasCombatContext = true
                            break
                        }
                    }
                    j++
                }
                if (!hasCombatContext) {
                    hits.add(ClueHit(cues[i].startUs / 1_000L, cues[i].endUs / 1_000L, strong = false, category = SceneSkipCategory.INTIMATE))
                }
            }
        }
        if (hits.isEmpty()) return emptyList()

        // Cluster hits within 18 s; require either >=1 strong hit OR >=2 soft hits in a cluster.
        val segments = ArrayList<SceneSkipSegment>()
        var clusterStart = hits[0].startMs
        var clusterEnd = hits[0].endMs
        var hasStrong = hits[0].strong
        var hitCount = 1

        fun flushCluster() {
            if (hasStrong || hitCount >= 2) {
                val paddedStart = (clusterStart - 2_000L).coerceAtLeast(0L)
                val paddedEnd = max(clusterEnd + 3_000L, paddedStart + 6_000L)
                segments.add(
                    SceneSkipSegment(
                        id = "sub_${paddedStart / 1000}_${paddedEnd / 1000}",
                        startMs = paddedStart,
                        endMs = paddedEnd,
                        category = if (hasStrong) SceneSkipCategory.SEX.id else SceneSkipCategory.INTIMATE.id,
                        source = SceneSkipSource.SUBTITLE_CLUE.id,
                        confidence = if (hasStrong) 0.90f else 0.72f,
                        note = "Detected from subtitle cues",
                    ),
                )
            }
        }

        for (k in 1 until hits.size) {
            val h = hits[k]
            if (h.startMs - clusterEnd <= 18_000L) {
                clusterEnd = max(clusterEnd, h.endMs)
                if (h.strong) hasStrong = true
                hitCount++
            } else {
                flushCluster()
                clusterStart = h.startMs
                clusterEnd = h.endMs
                hasStrong = h.strong
                hitCount = 1
            }
        }
        flushCluster()
        return mergeSegments(segments)
    }

    /**
     * Parses MovieContentFilter / VideoSkip style skip files OR JSON segment lists.
     * Supports lines like:
     * - `00:12:34 - 00:13:18 | Nudity | Optional note`
     * - `00:12:34.500 --> 00:13:18.000, sex`
     * - `754,798,nudity` (seconds)
     */
    internal fun parseSkipFile(raw: String): List<SceneSkipSegment> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()
        if (trimmed.startsWith("[") || trimmed.startsWith("{")) {
            runCatching {
                return if (trimmed.startsWith("[")) {
                    json.decodeFromString<List<SceneSkipSegment>>(trimmed)
                } else {
                    json.decodeFromString<CommunityGetResponse>(trimmed).segments
                }.filter { it.endMs > it.startMs }
            }
        }
        val out = ArrayList<SceneSkipSegment>()
        for (line in trimmed.lines()) {
            val l = line.trim()
            if (l.isEmpty() || l.startsWith("#") || l.startsWith("//")) continue
            val m = SKIP_LINE_TIMESTAMP_REGEX.find(l)
            if (m != null) {
                val startMs = parseTimestampMs(m.groupValues[1]) ?: continue
                val endMs = parseTimestampMs(m.groupValues[2]) ?: continue
                if (endMs <= startMs) continue
                val rest = l.substring(m.range.last + 1).trim(' ', '|', ',', '-', ':')
                val parts = rest.split('|', ',').map { it.trim() }.filter { it.isNotEmpty() }
                val cat = SceneSkipCategory.fromId(parts.firstOrNull())
                val note = parts.drop(1).joinToString(" · ").takeIf { it.isNotBlank() }
                out.add(
                    SceneSkipSegment(
                        id = "imp_${startMs / 1000}_${endMs / 1000}",
                        startMs = startMs,
                        endMs = endMs,
                        category = cat.id,
                        source = SceneSkipSource.COMMUNITY.id,
                        confidence = 0.95f,
                        note = note,
                    ),
                )
            }
        }
        return mergeSegments(out)
    }

    internal fun mergeSegments(input: List<SceneSkipSegment>): List<SceneSkipSegment> {
        if (input.size <= 1) return input.sortedBy { it.startMs }
        val sorted = input
            .filter { it.endMs > it.startMs + 1_000L }
            .sortedWith(compareBy<SceneSkipSegment> { it.startMs }.thenByDescending { it.sourceEnum.priority })
        if (sorted.isEmpty()) return emptyList()
        val merged = ArrayList<SceneSkipSegment>()
        var cur = sorted[0]
        for (i in 1 until sorted.size) {
            val nxt = sorted[i]
            if (nxt.startMs <= cur.endMs + 4_000L) {
                val winner = if (nxt.sourceEnum.priority > cur.sourceEnum.priority) nxt else cur
                cur = winner.copy(
                    startMs = min(cur.startMs, nxt.startMs),
                    endMs = max(cur.endMs, nxt.endMs),
                    confidence = max(cur.confidence, nxt.confidence),
                    votes = max(cur.votes, nxt.votes),
                )
            } else {
                merged.add(cur)
                cur = nxt
            }
        }
        merged.add(cur)
        return merged
    }

    internal fun formatClock(ms: Long): String {
        val totalSec = (ms / 1_000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        val sPad = if (s < 10) "0$s" else "$s"
        return if (h > 0L) {
            val mPad = if (m < 10) "0$m" else "$m"
            "$h:$mPad:$sPad"
        } else {
            "$m:$sPad"
        }
    }

    private fun parseTimestampMs(raw: String): Long? {
        val parts = raw.trim().replace(',', '.').split(':')
        return when (parts.size) {
            3 -> {
                val h = parts[0].toLongOrNull() ?: return null
                val m = parts[1].toLongOrNull() ?: return null
                val s = parts[2].toDoubleOrNull() ?: return null
                ((h * 3600L + m * 60L) * 1_000L) + (s * 1_000.0).toLong()
            }
            2 -> {
                val m = parts[0].toLongOrNull() ?: return null
                val s = parts[1].toDoubleOrNull() ?: return null
                (m * 60L * 1_000L) + (s * 1_000.0).toLong()
            }
            else -> null
        }
    }

    private fun containsWord(text: String, word: String): Boolean {
        var from = 0
        while (true) {
            val i = text.indexOf(word, from)
            if (i < 0) return false
            val startOk = i == 0 || !text[i - 1].isLetterOrDigit()
            val end = i + word.length
            val endOk = end >= text.length || !text[end].isLetterOrDigit()
            if (startOk && endOk) return true
            from = i + 1
        }
    }

    private val SKIP_LINE_TIMESTAMP_REGEX = Regex(
        "(\\d{1,2}:\\d{2}(?::\\d{2})?(?:[.,]\\d{1,3})?)\\s*(?:-->|->|-|to)\\s*(\\d{1,2}:\\d{2}(?::\\d{2})?(?:[.,]\\d{1,3})?)",
        RegexOption.IGNORE_CASE,
    )

    private val STRONG_SEXUAL_SDH = listOf(
        "[moaning]", "(moaning)", "[moans]", "(moans)",
        "[sexual moaning]", "(sexual moaning)", "[sensual moaning]", "(sensual moaning)",
        "[ecstatic moaning]", "[soft moaning]", "(soft moaning)", "[heavy moaning]", "(heavy moaning)",
        "[groaning passionately]", "[panting passionately]", "[kissing passionately]", "(kissing passionately)",
        "[bed squeaking]", "(bed squeaking)", "[bedsqueaking]", "[beds creaking]", "[bed creaking]",
        "[lovemaking]", "(lovemaking)", "[making love]", "(making love)",
        "[orgasm]", "(orgasm)", "[climaxing]", "[sighs passionately]", "[moaning softly]",
        "(moaning softly)", "[moaning loudly]", "(moaning loudly)", "[rhythmic thumping]",
        "[sensual music]", "(sensual music)", "[erotic moaning]", "[sexual grunting]",
    )

    private val SOFT_INTIMATE_SDH = listOf(
        "[panting]", "(panting)", "[heavy breathing]", "(heavy breathing)",
        "[kissing]", "(kissing)", "[smooching]", "[breathless]", "[gasping softly]",
        "[whispering intimately]", "[sighing softly]", "(sighing softly)", "[clothes rustling]",
        "[zipper]", "(zipper)", "[unzipping]", "[grunting softly]",
    )

    private val COMBAT_OR_INJURY_WORDS = listOf(
        "fight", "fighting", "punch", "kick", "shoot", "shot", "gun", "bullet", "sword", "knife",
        "blood", "bleeding", "hurt", "wound", "doctor", "hospital", "ambulance", "medic",
        "run", "running", "chase", "chasing", "monster", "attack", "kill", "killing", "dying",
        "battle", "enemy", "enemies", "army", "soldier", "police", "bomb", "explosion", "fire",
        "train", "training", "workout", "race", "finish line", "CPR", "breathe", "inhaler",
    )
}
