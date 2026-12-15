package com.nuvio.app.features.sift.dubtitle

import com.nuvio.app.features.autosync.AutomaticSubtitleSync
import com.nuvio.app.features.sift.CleanCue
import com.nuvio.app.features.sift.HeardWord
import com.nuvio.app.features.sift.SiftDiagnostics
import com.nuvio.app.features.sift.SiftPreferencesRepository
import com.nuvio.app.features.sift.isSiftSpeechModelReady
import kotlin.concurrent.Volatile
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Coordinates dubtitle detection and auto-switching for the active playback session.
 *
 * Collects heard words from [com.nuvio.app.features.sift.SiftAudioListener] (both fast scattered
 * episode spots and live look-ahead speech), downloads top English addon subtitle candidates in
 * parallel with tight timeouts, publishes live `%` scores and corner [DubtitleMeter] progress as
 * each candidate finishes, remembers scores in [DubtitleMemory], and triggers [onAutoSwitch] when
 * a clear dubtitle match is found.
 */
internal class SiftDubtitleCoordinator(
    private val scope: CoroutineScope,
    initialContentKey: String?,
    private val sourceUrl: String? = null,
    private val onAutoSwitch: (url: String, score: DubtitleScorer.Score) -> Unit,
    private val log: (String) -> Unit = {},
) {
    data class Candidate(
        val url: String,
        val label: String,
        val language: String,
        val headers: Map<String, String> = emptyMap(),
    )

    private val lock = SynchronizedObject()
    private val heardByMs = HashMap<Long, DubtitleScorer.Word>()
    private val heardList = ArrayList<DubtitleScorer.Word>()
    private var usefulCount = 0

    @Volatile
    private var contentKey: String? = initialContentKey

    private var candidates: List<Candidate> = emptyList()
    private val parsedCandidates = HashMap<String, List<DubtitleScorer.Word>>()
    private val failedUrls = HashSet<String>()

    @Volatile
    var isEnglishAudio: Boolean = true

    @Volatile
    var isAnimeContent: Boolean = DubtitleStatus.isAnimeContent
        private set

    @Volatile
    var activeSubtitleUrl: String? = null

    @Volatile
    var userManuallyPicked: Boolean = false

    @Volatile
    private var done: Boolean = false

    @Volatile
    private var autoSwitched: Boolean = false

    @Volatile
    private var released: Boolean = false

    private var lastScoredUseful = 0
    private var scoreJob: Job? = null

    init {
        DubtitleStatus.clear()
        if (isDubtitleAllowed() && !contentKey.isNullOrBlank()) {
            recallRememberedIfAvailable()
        }
    }

    /**
     * Updates the episode/movie key once player metadata resolves, resetting any stale state
     * if the user switched to a different show or episode.
     */
    fun setContentKey(newKey: String?) {
        if (released || newKey.isNullOrBlank()) return
        if (contentKey == newKey) return
        val previous = contentKey
        contentKey = newKey
        scoreJob?.cancel()
        scoreJob = null
        synchronized(lock) {
            heardByMs.clear()
            heardList.clear()
            usefulCount = 0
            parsedCandidates.clear()
            failedUrls.clear()
            lastScoredUseful = 0
        }
        done = false
        autoSwitched = false
        DubtitleStatus.clear()
        SiftDiagnostics.record("Dubtitle", "content key changed: ${previous ?: "-"} -> $newKey")
        if (isDubtitleAllowed()) {
            recallRememberedIfAvailable()
        }
    }

    private fun isDubtitleAllowed(): Boolean =
        SiftPreferencesRepository.settings.value.effectiveDubtitles(isAnimeContent)

    fun setAnimeContent(isAnime: Boolean) {
        if (released) return
        val changed = isAnimeContent != isAnime
        isAnimeContent = isAnime
        DubtitleStatus.isAnimeContent = isAnime
        if (!isDubtitleAllowed()) {
            DubtitleStatus.hunting = false
            DubtitleStatus.publishMeter(null)
            DubtitleStatus.publishProgress(null)
            return
        }
        if (changed) {
            SiftDiagnostics.record("Dubtitle", "anime detected -> enabling dubtitle matching")
            recallRememberedIfAvailable()
            val (hasCandidates, currentUseful) = synchronized(lock) {
                candidates.isNotEmpty() to usefulCount
            }
            if (hasCandidates && !done && isEnglishAudio) {
                if (!isSiftSpeechModelReady()) {
                    DubtitleStatus.publishProgress("Download English speech model in Settings to match dubtitles")
                } else if (currentUseful >= FIRST_LOOK_WORDS) {
                    scheduleScoring()
                } else {
                    val frac = (currentUseful.toFloat() / DubtitleStatus.CONFIDENT_WORDS).coerceIn(0.06f, 0.45f)
                    DubtitleStatus.publishProgress("Finding dubtitle… listening to audio ($currentUseful words)")
                    DubtitleStatus.publishMeter(
                        DubtitleStatus.Meter(frac, "Finding dubtitle… ${(frac * 100).toInt()}%", done = false),
                    )
                }
            }
        }
    }

    fun onAudioUnavailable(reason: String) {
        if (released || done) return
        if (!isDubtitleAllowed()) {
            DubtitleStatus.publishMeter(null)
            return
        }
        DubtitleStatus.hunting = false
        SiftDiagnostics.record("Dubtitle", "audio unavailable: $reason")
        DubtitleStatus.publishProgress("Dubtitle check unavailable ($reason)")
        DubtitleStatus.publishMeter(DubtitleStatus.Meter(1f, "Dubtitle check unavailable", done = true))
    }

    private fun recallRememberedIfAvailable() {
        val recalled = DubtitleMemory.recall(contentKey)
        if (!recalled.isNullOrEmpty()) {
            DubtitleStatus.publish(recalled)
            val best = recalled.values.maxByOrNull { it.percent }
            // Only lock "done" from memory when a real dubtitle match (80%+) was remembered;
            // low/failed runs stay re-checkable when new subtitle addons or streams arrive.
            if (best != null && best.percent >= DubtitleStatus.AUTO_SWITCH_PERCENT && best.heardWords >= DubtitleStatus.INSTANT_LOCK_WORDS) {
                done = true
                val msg = "Dubtitle: ${best.percent}% match"
                DubtitleStatus.publishProgress(msg)
                DubtitleStatus.publishMeter(DubtitleStatus.Meter(1f, msg, done = true))
                SiftDiagnostics.record("Dubtitle", "recalled ${recalled.size} scores for $contentKey (best=${best.percent}%)")
            }
        }
    }

    fun updateCandidates(allSubtitles: List<Candidate>) {
        if (released) return
        val english = allSubtitles
            .filter { isEnglishLanguage(it.language) && it.url.startsWith("http", ignoreCase = true) }
            .distinctBy { it.url }
            .sortedByDescending { DubtitleStatus.nameMatch(it.label) }
            .take(MAX_CANDIDATES)

        var shouldTriggerAutoSwitchFromRecall: Pair<String, DubtitleScorer.Score>? = null
        var currentUseful = 0
        synchronized(lock) {
            candidates = english
            currentUseful = usefulCount
            if (done && !autoSwitched && !userManuallyPicked && SiftPreferencesRepository.dubtitleAutoSwitch.value) {
                val recalled = DubtitleStatus.scores.value
                val availableUrls = english.map { it.url }.toSet()
                val bestEntry = recalled.entries
                    .filter { it.key in availableUrls }
                    .maxByOrNull { it.value.percent }
                if (bestEntry != null && qualifiesForAutoSwitch(bestEntry.key, bestEntry.value, recalled)) {
                    autoSwitched = true
                    shouldTriggerAutoSwitchFromRecall = bestEntry.key to bestEntry.value
                }
            }
        }
        SiftDiagnostics.record("Dubtitle", "candidates updated: ${english.size} English (of ${allSubtitles.size} total)")
        shouldTriggerAutoSwitchFromRecall?.let { (url, score) ->
            log("Dubtitle remembered auto-switch -> $score")
            SiftDiagnostics.record("Dubtitle", "recalled auto-switch: ${score.percent}% offset=${score.offsetMs}ms")
            onAutoSwitch(url, score)
        }

        if (english.isNotEmpty() && !done && isDubtitleAllowed() && isEnglishAudio) {
            if (!isSiftSpeechModelReady()) {
                DubtitleStatus.publishProgress("Download English speech model in Settings to match dubtitles")
                return
            }
            if (currentUseful >= FIRST_LOOK_WORDS) {
                scheduleScoring()
            } else {
                val frac = (currentUseful.toFloat() / DubtitleStatus.CONFIDENT_WORDS).coerceIn(0.06f, 0.45f)
                DubtitleStatus.publishProgress("Finding dubtitle… listening to audio ($currentUseful words)")
                DubtitleStatus.publishMeter(
                    DubtitleStatus.Meter(frac, "Finding dubtitle… ${(frac * 100).toInt()}%", done = false),
                )
            }
        } else if (!isDubtitleAllowed()) {
            DubtitleStatus.hunting = false
            DubtitleStatus.publishMeter(null)
            DubtitleStatus.publishProgress(null)
        }
    }

    /** True when the audio listener should gather speech specifically for dubtitle scoring. */
    fun wantsAudio(): Boolean {
        if (released || done) return false
        if (!isDubtitleAllowed()) return false
        if (!isEnglishAudio) return false
        val hasEnoughWords = synchronized(lock) { usefulCount >= DubtitleStatus.CONFIDENT_WORDS }
        if (hasEnoughWords) return false
        val hasAddon = synchronized(lock) { candidates.isNotEmpty() }
        val hasEmbedded = !sourceUrl.isNullOrBlank() && EmbeddedMkvSubtitleStore.tracksForSource(sourceUrl).isNotEmpty()
        return hasAddon || hasEmbedded
    }

    fun onHeardWords(words: List<HeardWord>) {
        if (released || done || words.isEmpty()) return
        if (!isDubtitleAllowed() || !isEnglishAudio) return

        val (currentUseful, hasCandidates) = synchronized(lock) {
            for (w in words) {
                val ms = w.startUs / 1_000L
                val dw = DubtitleScorer.Word(ms, w.text)
                if (dw.text.isEmpty()) continue
                if (heardByMs.put(ms, dw) == null) {
                    heardList.add(dw)
                    if (dw.text.length >= 2 && dw.text !in DubtitleScorer.STOP) {
                        usefulCount++
                    }
                }
            }
            val embeddedAvail = !sourceUrl.isNullOrBlank() && EmbeddedMkvSubtitleStore.tracksForSource(sourceUrl).isNotEmpty()
            usefulCount to (candidates.isNotEmpty() || embeddedAvail)
        }

        if (!hasCandidates) return

        DubtitleStatus.hunting = currentUseful < DubtitleStatus.CONFIDENT_WORDS
        if (currentUseful < FIRST_LOOK_WORDS) {
            val frac = (currentUseful.toFloat() / DubtitleStatus.CONFIDENT_WORDS).coerceIn(0.08f, 0.45f)
            DubtitleStatus.publishProgress("Listening to find dubtitles… ($currentUseful/$FIRST_LOOK_WORDS words)")
            DubtitleStatus.publishMeter(
                DubtitleStatus.Meter(frac, "Finding dubtitle… ${(frac * 100).toInt()}%", done = false),
            )
            return
        }

        val crossedThreshold =
            (lastScoredUseful < FIRST_LOOK_WORDS && currentUseful >= FIRST_LOOK_WORDS) ||
                (lastScoredUseful < DubtitleStatus.INSTANT_LOCK_WORDS && currentUseful >= DubtitleStatus.INSTANT_LOCK_WORDS) ||
                (lastScoredUseful < DubtitleStatus.SWITCH_WORDS && currentUseful >= DubtitleStatus.SWITCH_WORDS) ||
                (lastScoredUseful < DubtitleStatus.CONFIDENT_WORDS && currentUseful >= DubtitleStatus.CONFIDENT_WORDS) ||
                (currentUseful - lastScoredUseful >= 8)

        if (crossedThreshold) {
            lastScoredUseful = currentUseful
            scheduleScoring()
        }
    }

    private fun scheduleScoring() {
        if (released) return
        if (scoreJob?.isActive == true) return
        scoreJob = scope.launch(Dispatchers.Default) {
            runScoringPass()
        }
    }

    private suspend fun runScoringPass() {
        val (snapshotCandidates, snapshotHeard, snapshotUseful) = synchronized(lock) {
            Triple(candidates.toList(), heardList.toList(), usefulCount)
        }
        val embeddedTracks = if (!sourceUrl.isNullOrBlank()) {
            EmbeddedMkvSubtitleStore.tracksForSource(sourceUrl)
        } else {
            emptyList()
        }
        if (released || (snapshotCandidates.isEmpty() && embeddedTracks.isEmpty()) || snapshotUseful < FIRST_LOOK_WORDS) return

        val total = snapshotCandidates.size + embeddedTracks.size
        DubtitleStatus.publishProgress("Comparing $total English subtitles with audio…")
        DubtitleStatus.publishMeter(
            DubtitleStatus.Meter(0.55f, "Finding dubtitle… 55%", done = false),
        )

        val scores = LinkedHashMap<String, DubtitleScorer.Score>()
        val scoresLock = SynchronizedObject()
        var finishedCount = 0

        // Score any embedded MKV/MP4 English text subtitle tracks right away (zero network cost).
        for (track in embeddedTracks) {
            val subWords = DubtitleScorer.cuesToWords(track.cues)
            if (subWords.isEmpty()) continue
            val sc = DubtitleScorer.score(snapshotHeard, subWords, minUseful = FIRST_LOOK_WORDS)
            if (sc != null) {
                val key = DubtitleStatus.EMBEDDED_PREFIX + track.subtitleId
                synchronized(scoresLock) {
                    scores[key] = sc
                    finishedCount++
                }
            }
        }
        if (embeddedTracks.isNotEmpty()) {
            val snap = synchronized(scoresLock) { HashMap(scores) }
            if (snap.isNotEmpty()) DubtitleStatus.publish(snap)
        }

        // Download & parse missing candidates in parallel with tight per-request timeout,
        // publishing live scores as each candidate finishes so badges appear right away.
        val sem = Semaphore(MAX_CONCURRENT_DOWNLOADS)
        coroutineScope {
            snapshotCandidates.map { candidate ->
                async(Dispatchers.Default) {
                    if (released) return@async
                    val existingWords = synchronized(lock) {
                        when {
                            candidate.url in parsedCandidates -> parsedCandidates[candidate.url]
                            candidate.url in failedUrls -> emptyList()
                            else -> null
                        }
                    }
                    val subWords = existingWords ?: sem.withPermit {
                        if (released) return@withPermit null
                        val downloaded = try {
                            withTimeoutOrNull(CANDIDATE_DOWNLOAD_TIMEOUT_MS) {
                                AutomaticSubtitleSync.downloadSubtitleBody(
                                    url = candidate.url,
                                    headers = candidate.headers,
                                    languageHint = candidate.language,
                                )
                            }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            null
                        }
                        val parsed = if (!downloaded.isNullOrBlank()) {
                            val cues = CleanCue.parse(downloaded)
                            if (cues.isNotEmpty()) {
                                // AutoDubtitle automatically picks the richest dialogue reference
                                // and merges signs/SFX from secondary tracks.
                                AutoDubtitle.setReferenceCues(cues)
                            }
                            DubtitleScorer.cuesToWords(cues)
                        } else {
                            emptyList()
                        }
                        synchronized(lock) {
                            if (parsed.isNotEmpty()) {
                                parsedCandidates[candidate.url] = parsed
                            } else {
                                failedUrls.add(candidate.url)
                            }
                        }
                        parsed
                    }

                    if (!subWords.isNullOrEmpty() && !released) {
                        val sc = DubtitleScorer.score(snapshotHeard, subWords, minUseful = FIRST_LOOK_WORDS)
                        if (sc != null) {
                            val liveSnapshot = synchronized(scoresLock) {
                                scores[candidate.url] = sc
                                finishedCount++
                                HashMap(scores) to finishedCount
                            }
                            DubtitleStatus.publish(liveSnapshot.first)
                            val frac = 0.55f + 0.40f * (liveSnapshot.second.toFloat() / total.coerceAtLeast(1))
                            val bestNow = liveSnapshot.first.values.maxOfOrNull { it.percent } ?: 0
                            DubtitleStatus.publishMeter(
                                DubtitleStatus.Meter(
                                    frac.coerceAtMost(0.95f),
                                    if (bestNow >= DubtitleStatus.DUBTITLE_PERCENT) {
                                        "Checking dubtitles… best $bestNow%"
                                    } else {
                                        "Finding dubtitle… ${(frac * 100).toInt()}%"
                                    },
                                    done = false,
                                ),
                            )
                        }
                    }
                }
            }.awaitAll()
        }

        if (released) return
        val finalScores = synchronized(scoresLock) { HashMap(scores) }
        if (finalScores.isEmpty()) {
            val failed = synchronized(lock) { failedUrls.size }
            SiftDiagnostics.record("Dubtitle", "0 scores (useful=$snapshotUseful, candidates=$total, failed=$failed)")
            if (failed >= total) {
                DubtitleStatus.publishProgress("Could not download English addon subtitles to compare")
                DubtitleStatus.publishMeter(DubtitleStatus.Meter(1f, "Dubtitle check unavailable", done = true))
            }
            return
        }

        DubtitleStatus.publish(finalScores)
        val candidateByUrl = snapshotCandidates.associateBy { it.url }
        // Tie-break deterministically when multiple addons serve the same 100% dubtitle:
        // highest %, then Sift addon, then smallest offset, then name match bonus.
        val sorted = finalScores.entries.sortedWith(
            compareByDescending<Map.Entry<String, DubtitleScorer.Score>> { it.value.percent }
                .thenByDescending { candidateByUrl[it.key]?.label?.contains("sift", ignoreCase = true) == true }
                .thenBy { kotlin.math.abs(it.value.offsetMs) }
                .thenByDescending { candidateByUrl[it.key]?.let { c -> DubtitleStatus.nameMatch(c.label) } ?: 0 },
        )
        val best = sorted.first()
        val second = sorted.getOrNull(1)
        val clearLead = second == null || (best.value.percent - second.value.percent) >= DubtitleStatus.CLEAR_LEAD
        // A strong 80-100% match is conclusive even when two duplicate addons both score 100%,
        // so we never stay stuck on "Checking dubtitles... best 100%" waiting for a lead margin.
        val strongMatchReady =
            (best.value.percent >= DubtitleStatus.INSTANT_LOCK_PERCENT && snapshotUseful >= DubtitleStatus.INSTANT_LOCK_WORDS) ||
                (best.value.percent >= DubtitleStatus.AUTO_SWITCH_PERCENT && snapshotUseful >= DubtitleStatus.SWITCH_WORDS)
        val confident = snapshotUseful >= DubtitleStatus.CONFIDENT_WORDS ||
            strongMatchReady ||
            (snapshotUseful >= DubtitleStatus.SWITCH_WORDS &&
                best.value.percent >= DubtitleStatus.DUBTITLE_PERCENT &&
                clearLead)

        SiftDiagnostics.record(
            "Dubtitle",
            "scored ${finalScores.size}/$total subs ($snapshotUseful words): best=${best.value.percent}% offset=${best.value.offsetMs}ms confident=$confident",
        )

        var didAutoSwitch = false
        if (
            !autoSwitched &&
            !userManuallyPicked &&
            SiftPreferencesRepository.dubtitleAutoSwitch.value &&
            qualifiesForAutoSwitch(best.key, best.value, finalScores)
        ) {
            autoSwitched = true
            didAutoSwitch = true
            log("Dubtitle auto-switch -> ${best.value}")
            SiftDiagnostics.record("Dubtitle", "auto-switching to ${best.value.percent}% offset=${best.value.offsetMs}ms")
            onAutoSwitch(best.key, best.value)
        }

        if (confident) {
            done = true
            DubtitleStatus.hunting = false
            DubtitleMemory.remember(contentKey, finalScores)
            val text = when {
                didAutoSwitch -> "Dubtitle matched: ${best.value.percent}%"
                best.value.percent >= DubtitleStatus.DUBTITLE_PERCENT -> "Dubtitle found: ${best.value.percent}% match"
                else -> "No dubtitle found (best ${best.value.percent}%)"
            }
            DubtitleStatus.publishProgress(text)
            DubtitleStatus.publishMeter(DubtitleStatus.Meter(1f, text, done = true))
        } else {
            val frac = (0.55f + 0.35f * (snapshotUseful.toFloat() / DubtitleStatus.CONFIDENT_WORDS)).coerceIn(0.55f, 0.92f)
            val text = if (best.value.percent >= DubtitleStatus.DUBTITLE_PERCENT) {
                "Checking dubtitles… best ${best.value.percent}% ($snapshotUseful words)"
            } else {
                "Finding dubtitle… ($snapshotUseful/${DubtitleStatus.CONFIDENT_WORDS} words)"
            }
            DubtitleStatus.publishProgress(text)
            DubtitleStatus.publishMeter(DubtitleStatus.Meter(frac, text, done = false))
        }
    }

    private fun qualifiesForAutoSwitch(
        bestUrl: String,
        bestScore: DubtitleScorer.Score,
        allScores: Map<String, DubtitleScorer.Score>,
    ): Boolean {
        if (bestScore.percent < DubtitleStatus.AUTO_SWITCH_PERCENT) return false
        val minWords = if (bestScore.percent >= DubtitleStatus.INSTANT_LOCK_PERCENT) {
            DubtitleStatus.INSTANT_LOCK_WORDS
        } else {
            DubtitleStatus.SWITCH_WORDS
        }
        if (bestScore.heardWords < minWords) return false
        val currentUrl = activeSubtitleUrl
        if (currentUrl == bestUrl) return false
        val currentPercent = currentUrl?.let { allScores[it]?.percent }
        if (currentPercent != null && bestScore.percent - currentPercent < MIN_SWITCH_MARGIN) return false
        return true
    }

    fun release() {
        released = true
        scoreJob?.cancel()
        scoreJob = null
        DubtitleStatus.hunting = false
    }

    companion object {
        private const val MAX_CANDIDATES = 12
        private const val MAX_CONCURRENT_DOWNLOADS = 5
        private const val CANDIDATE_DOWNLOAD_TIMEOUT_MS = 6_000L
        private const val MIN_SWITCH_MARGIN = 15
        private const val FIRST_LOOK_WORDS = 12

        private val UNKNOWN_LANG_CODES = hashSetOf("und", "mul", "zxx", "mis", "unknown", "")

        internal fun isEnglishLanguage(lang: String?): Boolean {
            val code = normalizeLangToken(lang)
            return code == "en" || code == "eng" || code == "english"
        }

        /**
         * True when the playing audio track is English or untagged ("und" / blank / unknown).
         * Only returns false for tracks explicitly tagged as another language (e.g. "jpn", "spa").
         */
        internal fun isEnglishOrUnknownAudio(lang: String?): Boolean {
            val code = normalizeLangToken(lang)
            return code in UNKNOWN_LANG_CODES || isEnglishLanguage(code)
        }

        private fun normalizeLangToken(lang: String?): String {
            val raw = lang?.trim()?.lowercase().orEmpty()
            var end = 0
            while (end < raw.length && raw[end].isLetter()) end++
            return raw.substring(0, end)
        }
    }
}
