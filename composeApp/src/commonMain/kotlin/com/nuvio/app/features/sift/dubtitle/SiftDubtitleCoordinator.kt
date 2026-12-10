package com.nuvio.app.features.sift.dubtitle

import com.nuvio.app.features.autosync.AutomaticSubtitleSync
import com.nuvio.app.features.sift.CleanCue
import com.nuvio.app.features.sift.HeardWord
import com.nuvio.app.features.sift.SiftPreferencesRepository
import kotlin.concurrent.Volatile
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Coordinates dubtitle detection and auto-switching for the active playback session.
 *
 * Collects heard words from [com.nuvio.app.features.sift.SiftAudioListener], downloads top
 * English addon subtitle candidates lazily, scores each with [DubtitleScorer], persists results
 * in [DubtitleMemory], publishes live progress/scores to [DubtitleStatus], and triggers
 * [onAutoSwitch] when a clear dubtitle match is found.
 */
internal class SiftDubtitleCoordinator(
    private val scope: CoroutineScope,
    private val contentKey: String?,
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

    private var candidates: List<Candidate> = emptyList()
    private val parsedCandidates = HashMap<String, List<DubtitleScorer.Word>>()
    private val failedUrls = HashSet<String>()

    @Volatile
    var isEnglishAudio: Boolean = true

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
        val recalled = if (SiftPreferencesRepository.dubtitles.value) DubtitleMemory.recall(contentKey) else null
        if (!recalled.isNullOrEmpty()) {
            DubtitleStatus.publish(recalled)
            val best = recalled.values.maxByOrNull { it.percent }
            if (best != null && best.heardWords >= DubtitleStatus.CONFIDENT_WORDS) {
                done = true
                DubtitleStatus.publishProgress(
                    if (best.percent >= DubtitleStatus.DUBTITLE_PERCENT) {
                        "Dubtitle remembered: ${best.percent}% match"
                    } else {
                        "No dubtitle match remembered (best ${best.percent}%)"
                    },
                )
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
        synchronized(lock) {
            candidates = english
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
        shouldTriggerAutoSwitchFromRecall?.let { (url, score) ->
            log("Dubtitle remembered auto-switch -> $score")
            onAutoSwitch(url, score)
        }
        if (english.isNotEmpty() && !done && usefulCount >= DubtitleStatus.FIRST_LOOK_WORDS) {
            scheduleScoring()
        }
    }

    /** True when the audio listener should keep gathering speech specifically for dubtitle scoring. */
    fun wantsAudio(): Boolean {
        if (released || done) return false
        if (!SiftPreferencesRepository.dubtitles.value) return false
        if (!isEnglishAudio) return false
        return synchronized(lock) { candidates.isNotEmpty() }
    }

    fun onHeardWords(words: List<HeardWord>) {
        if (released || done || words.isEmpty()) return
        if (!SiftPreferencesRepository.dubtitles.value || !isEnglishAudio) return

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
            usefulCount to candidates.isNotEmpty()
        }

        if (!hasCandidates) return

        DubtitleStatus.hunting = currentUseful < DubtitleStatus.CONFIDENT_WORDS
        if (currentUseful < DubtitleStatus.FIRST_LOOK_WORDS) {
            DubtitleStatus.publishProgress(
                "Listening to find dubtitles… ($currentUseful/${DubtitleStatus.FIRST_LOOK_WORDS} words)",
            )
            return
        }

        val crossedThreshold =
            (lastScoredUseful < DubtitleStatus.FIRST_LOOK_WORDS && currentUseful >= DubtitleStatus.FIRST_LOOK_WORDS) ||
                (lastScoredUseful < DubtitleStatus.SWITCH_WORDS && currentUseful >= DubtitleStatus.SWITCH_WORDS) ||
                (lastScoredUseful < DubtitleStatus.CONFIDENT_WORDS && currentUseful >= DubtitleStatus.CONFIDENT_WORDS) ||
                (currentUseful - lastScoredUseful >= 15)

        if (crossedThreshold) {
            lastScoredUseful = currentUseful
            scheduleScoring()
        }
    }

    private fun scheduleScoring() {
        if (released || scoreJob?.isActive == true) return
        scoreJob = scope.launch(Dispatchers.Default) {
            runScoringPass()
        }
    }

    private suspend fun runScoringPass() {
        val (snapshotCandidates, snapshotHeard, snapshotUseful) = synchronized(lock) {
            Triple(candidates.toList(), heardList.toList(), usefulCount)
        }
        if (released || snapshotCandidates.isEmpty() || snapshotUseful < DubtitleStatus.FIRST_LOOK_WORDS) return

        DubtitleStatus.publishProgress("Comparing ${snapshotCandidates.size} English subtitles with audio…")

        for (candidate in snapshotCandidates) {
            if (released) return
            val alreadyLoaded = synchronized(lock) {
                candidate.url in parsedCandidates || candidate.url in failedUrls
            }
            if (alreadyLoaded) continue
            try {
                val body = AutomaticSubtitleSync.downloadSubtitleBody(
                    url = candidate.url,
                    headers = candidate.headers,
                    languageHint = candidate.language,
                )
                val cues = CleanCue.parse(body)
                val words = DubtitleScorer.cuesToWords(cues)
                synchronized(lock) {
                    if (words.isNotEmpty()) {
                        parsedCandidates[candidate.url] = words
                    } else {
                        failedUrls.add(candidate.url)
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                synchronized(lock) { failedUrls.add(candidate.url) }
            }
        }

        val scores = LinkedHashMap<String, DubtitleScorer.Score>()
        val parsedSnapshot = synchronized(lock) { HashMap(parsedCandidates) }
        for (candidate in snapshotCandidates) {
            val subWords = parsedSnapshot[candidate.url] ?: continue
            val sc = DubtitleScorer.score(snapshotHeard, subWords, minUseful = DubtitleStatus.FIRST_LOOK_WORDS)
            if (sc != null) {
                scores[candidate.url] = sc
            }
        }
        if (scores.isEmpty()) return

        DubtitleStatus.publish(scores)
        val sorted = scores.entries.sortedByDescending { it.value.percent }
        val best = sorted.first()
        val second = sorted.getOrNull(1)
        val clearLead = second == null || (best.value.percent - second.value.percent) >= DubtitleStatus.CLEAR_LEAD
        val confident = snapshotUseful >= DubtitleStatus.CONFIDENT_WORDS ||
            (snapshotUseful >= DubtitleStatus.SWITCH_WORDS &&
                best.value.percent >= DubtitleStatus.AUTO_SWITCH_PERCENT &&
                clearLead)

        if (confident) {
            done = true
            DubtitleStatus.hunting = false
            DubtitleMemory.remember(contentKey, scores)
            DubtitleStatus.publishProgress(
                if (best.value.percent >= DubtitleStatus.DUBTITLE_PERCENT) {
                    "Dubtitle found: ${best.value.percent}% match"
                } else {
                    "No dubtitle found (best ${best.value.percent}%)"
                },
            )
        } else {
            DubtitleStatus.publishProgress(
                if (best.value.percent >= DubtitleStatus.DUBTITLE_PERCENT) {
                    "Checking dubtitles… best ${best.value.percent}% ($snapshotUseful words)"
                } else {
                    "Checking dubtitles… ($snapshotUseful/${DubtitleStatus.CONFIDENT_WORDS} words)"
                },
            )
        }

        if (
            !autoSwitched &&
            !userManuallyPicked &&
            SiftPreferencesRepository.dubtitleAutoSwitch.value &&
            qualifiesForAutoSwitch(best.key, best.value, scores)
        ) {
            autoSwitched = true
            log("Dubtitle auto-switch -> ${best.value}")
            onAutoSwitch(best.key, best.value)
        }
    }

    private fun qualifiesForAutoSwitch(
        bestUrl: String,
        bestScore: DubtitleScorer.Score,
        allScores: Map<String, DubtitleScorer.Score>,
    ): Boolean {
        if (bestScore.percent < DubtitleStatus.AUTO_SWITCH_PERCENT) return false
        if (bestScore.heardWords < DubtitleStatus.SWITCH_WORDS) return false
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
        private const val MIN_SWITCH_MARGIN = 15

        internal fun isEnglishLanguage(lang: String?): Boolean {
            val code = lang?.trim()?.lowercase()?.substringBefore('-')?.substringBefore('_').orEmpty()
            return code == "en" || code == "eng" || code == "english"
        }
    }
}
