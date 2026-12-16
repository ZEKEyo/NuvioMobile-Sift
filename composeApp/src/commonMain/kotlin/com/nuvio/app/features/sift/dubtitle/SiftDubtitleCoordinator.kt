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
    private var totalAllSubtitlesCount: Int = 0
    private val parsedCandidates = HashMap<String, List<DubtitleScorer.Word>>()
    private val parsedCuesByUrl = HashMap<String, List<CleanCue>>()
    private val bodyHashToUrl = HashMap<Int, String>()
    private val duplicateOfUrl = HashMap<String, String>()
    private val failedUrls = HashSet<String>()
    private var learnedFromMatchDone = false
    private var bestRefUrlSeeded: String? = null
    private var huntStartedMark: kotlin.time.TimeSource.Monotonic.ValueTimeMark? = null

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
            parsedCuesByUrl.clear()
            bodyHashToUrl.clear()
            duplicateOfUrl.clear()
            failedUrls.clear()
            lastScoredUseful = 0
            learnedFromMatchDone = false
            bestRefUrlSeeded = null
            huntStartedMark = null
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

    /** Immediately cancels external subtitle downloading/scoring so 100% CPU goes to AI Auto-Dubtitle. */
    fun pauseForAutoDubtitle() {
        scoreJob?.cancel()
        scoreJob = null
        DubtitleStatus.hunting = false
        DubtitleStatus.publishMeter(null)
    }

    fun updateCandidates(allSubtitles: List<Candidate>) {
        if (released) return
        val english = allSubtitles
            .filter { isEnglishLanguage(it.language) && it.url.startsWith("http", ignoreCase = true) }
            .distinctBy { it.url }
            .sortedByDescending { DubtitleStatus.nameMatch(it.label) }

        var shouldTriggerAutoSwitchFromRecall: Pair<String, DubtitleScorer.Score>? = null
        var currentUseful = 0
        synchronized(lock) {
            candidates = english
            totalAllSubtitlesCount = allSubtitles.size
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
        if (released || done || AutoDubtitle.active) return false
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
        if (AutoDubtitle.active) {
            DubtitleStatus.publishMeter(null)
            return
        }
        val (snapshotCandidates, snapshotHeard, snapshotUseful, totalAll) = synchronized(lock) {
            if (huntStartedMark == null) huntStartedMark = kotlin.time.TimeSource.Monotonic.markNow()
            Quad(candidates.toList(), heardList.toList(), usefulCount, totalAllSubtitlesCount)
        }
        val embeddedTracks = if (!sourceUrl.isNullOrBlank()) {
            EmbeddedMkvSubtitleStore.tracksForSource(sourceUrl)
        } else {
            emptyList()
        }
        if (released || (snapshotCandidates.isEmpty() && embeddedTracks.isEmpty()) || snapshotUseful < FIRST_LOOK_WORDS) return

        val totalEnglish = snapshotCandidates.size + embeddedTracks.size
        val scores = LinkedHashMap<String, DubtitleScorer.Score>()
        val scoresLock = SynchronizedObject()
        var checkedUnique = 0

        fun publishProgressNow(doneNow: Boolean) {
            val (dups, fails, scoredCount) = synchronized(lock) {
                Triple(duplicateOfUrl.size, failedUrls.size, scores.size)
            }
            val checkedTotal = (scoredCount + fails).coerceAtMost(totalEnglish)
            val nonEngOrDup = (totalAll - snapshotCandidates.size).coerceAtLeast(0) + dups
            DubtitleStatus.publishCoverage(
                DubtitleStatus.Coverage(
                    checked = checkedTotal,
                    totalEnglish = totalEnglish,
                    duplicates = dups,
                    failed = fails,
                    totalAll = totalAll,
                    done = doneNow,
                ),
            )
            val bestNow = synchronized(scoresLock) { scores.values.maxOfOrNull { it.percent } ?: 0 }
            val msg = if (doneNow) {
                val base = "Checked all $checkedTotal/$totalEnglish English subtitles" +
                    if (nonEngOrDup > 0) " ($nonEngOrDup non-English/dups)" else ""
                if (bestNow >= DubtitleStatus.DUBTITLE_PERCENT) "$base · Best $bestNow%" else "$base · No dubtitle (best $bestNow%)"
            } else {
                "Checking dubtitles: $checkedTotal/$totalEnglish English subs… best $bestNow%"
            }
            DubtitleStatus.publishProgress(msg)
        }

        // Score any embedded MKV/MP4 English text subtitle tracks right away (zero network cost).
        for (track in embeddedTracks) {
            val subWords = DubtitleScorer.cuesToWords(track.cues)
            if (subWords.isEmpty()) continue
            val sc = DubtitleScorer.score(snapshotHeard, subWords, minUseful = FIRST_LOOK_WORDS)
            if (sc != null) {
                val key = DubtitleStatus.EMBEDDED_PREFIX + track.subtitleId
                synchronized(scoresLock) {
                    scores[key] = sc
                    checkedUnique++
                }
            }
        }
        if (embeddedTracks.isNotEmpty()) {
            val snap = synchronized(scoresLock) { HashMap(scores) }
            if (snap.isNotEmpty()) DubtitleStatus.publish(snap)
        }

        // Check ALL English subtitles in waves: Wave 1 = top 12 best-named (instant match for common
        // dubtitles); if no 80%+ match yet, automatically sweep all remaining English subtitles in
        // waves of 16 (deduplicating identical subtitle bodies so mirrors cost 0 ms)!
        val waves = ArrayList<List<Candidate>>()
        if (snapshotCandidates.isNotEmpty()) {
            waves.add(snapshotCandidates.take(WAVE_ONE_SIZE))
            var offset = WAVE_ONE_SIZE
            while (offset < snapshotCandidates.size) {
                val end = (offset + WAVE_NEXT_SIZE).coerceAtMost(snapshotCandidates.size)
                waves.add(snapshotCandidates.subList(offset, end))
                offset = end
            }
        }

        val sem = Semaphore(MAX_CONCURRENT_DOWNLOADS)
        for ((waveIdx, wave) in waves.withIndex()) {
            if (released || AutoDubtitle.active) return
            coroutineScope {
                wave.map { candidate ->
                    async(Dispatchers.Default) {
                        if (released || AutoDubtitle.active) return@async
                        val (existingWords, dupTarget) = synchronized(lock) {
                            when {
                                candidate.url in duplicateOfUrl -> null to duplicateOfUrl[candidate.url]
                                candidate.url in parsedCandidates -> parsedCandidates[candidate.url] to null
                                candidate.url in failedUrls -> emptyList<DubtitleScorer.Word>() to null
                                else -> null to null
                            }
                        }
                        if (dupTarget != null) {
                            val dupScore = synchronized(scoresLock) { scores[dupTarget] }
                            if (dupScore != null) {
                                synchronized(scoresLock) { scores[candidate.url] = dupScore }
                            }
                            return@async
                        }
                        val subWords = existingWords ?: sem.withPermit {
                            if (released || AutoDubtitle.active) return@withPermit null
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
                            if (downloaded.isNullOrBlank()) {
                                synchronized(lock) { failedUrls.add(candidate.url) }
                                return@withPermit emptyList()
                            }
                            val bodyHash = downloaded.trim().hashCode()
                            val canonicalUrl = synchronized(lock) {
                                val existing = bodyHashToUrl[bodyHash]
                                if (existing != null && existing != candidate.url) {
                                    duplicateOfUrl[candidate.url] = existing
                                    existing
                                } else {
                                    bodyHashToUrl[bodyHash] = candidate.url
                                    null
                                }
                            }
                            if (canonicalUrl != null) {
                                val dupScore = synchronized(scoresLock) { scores[canonicalUrl] }
                                if (dupScore != null) {
                                    synchronized(scoresLock) { scores[candidate.url] = dupScore }
                                }
                                return@withPermit emptyList()
                            }
                            val cues = CleanCue.parse(downloaded)
                            val parsed = DubtitleScorer.cuesToWords(cues)
                            synchronized(lock) {
                                if (parsed.isNotEmpty()) {
                                    parsedCandidates[candidate.url] = parsed
                                    if (parsedCuesByUrl.size < MAX_CACHED_CUE_TRACKS) {
                                        parsedCuesByUrl[candidate.url] = cues
                                    }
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
                                    checkedUnique++
                                    HashMap(scores) to checkedUnique
                                }
                                DubtitleStatus.publish(liveSnapshot.first)
                                publishProgressNow(doneNow = false)
                                val frac = 0.50f + 0.45f * (liveSnapshot.second.toFloat() / totalEnglish.coerceAtLeast(1))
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
            // If Wave 1 (or any wave) already found a conclusive 80-100% dubtitle, stop early!
            val bestSoFar = synchronized(scoresLock) { scores.values.maxOfOrNull { it.percent } ?: 0 }
            if (bestSoFar >= DubtitleStatus.AUTO_SWITCH_PERCENT && snapshotUseful >= DubtitleStatus.INSTANT_LOCK_WORDS) {
                SiftDiagnostics.record("Dubtitle", "wave ${waveIdx + 1}/${waves.size} hit ${bestSoFar}% -> stopping remaining waves early")
                break
            }
        }

        if (released || AutoDubtitle.active) {
            if (AutoDubtitle.active) DubtitleStatus.publishMeter(null)
            return
        }
        // Backfill any duplicate subtitle URLs whose canonical twin finished later in the wave,
        // so checked count reaches 100% cleanly (never stuck at 101/102).
        val dupSnapshot = synchronized(lock) { HashMap(duplicateOfUrl) }
        if (dupSnapshot.isNotEmpty()) {
            synchronized(scoresLock) {
                for ((dupUrl, canonUrl) in dupSnapshot) {
                    if (dupUrl !in scores) {
                        scores[canonUrl]?.let { scores[dupUrl] = it }
                    }
                }
            }
        }
        val finalScores = synchronized(scoresLock) { HashMap(scores) }
        if (finalScores.isEmpty()) {
            val failed = synchronized(lock) { failedUrls.size }
            SiftDiagnostics.record("Dubtitle", "0 scores (useful=$snapshotUseful, candidates=$totalEnglish, failed=$failed)")
            publishProgressNow(doneNow = failed >= totalEnglish)
            if (failed >= totalEnglish) {
                DubtitleStatus.publishMeter(DubtitleStatus.Meter(1f, "Dubtitle check unavailable", done = true))
            }
            return
        }

        DubtitleStatus.publish(finalScores)
        val candidateByUrl = snapshotCandidates.associateBy { it.url }
        val sorted = finalScores.entries.sortedWith(
            compareByDescending<Map.Entry<String, DubtitleScorer.Score>> { it.value.percent }
                .thenByDescending { candidateByUrl[it.key]?.label?.contains("sift", ignoreCase = true) == true }
                .thenBy { kotlin.math.abs(it.value.offsetMs) }
                .thenByDescending { candidateByUrl[it.key]?.let { c -> DubtitleStatus.nameMatch(c.label) } ?: 0 },
        )
        val best = sorted.first()
        val second = sorted.getOrNull(1)
        val clearLead = second == null || (best.value.percent - second.value.percent) >= DubtitleStatus.CLEAR_LEAD
        val strongMatchReady =
            (best.value.percent >= DubtitleStatus.INSTANT_LOCK_PERCENT && snapshotUseful >= DubtitleStatus.INSTANT_LOCK_WORDS) ||
                (best.value.percent >= DubtitleStatus.AUTO_SWITCH_PERCENT && snapshotUseful >= DubtitleStatus.SWITCH_WORDS)
        val confident = snapshotUseful >= DubtitleStatus.CONFIDENT_WORDS ||
            strongMatchReady ||
            (snapshotUseful >= DubtitleStatus.SWITCH_WORDS &&
                best.value.percent >= DubtitleStatus.DUBTITLE_PERCENT &&
                clearLead)

        val (dupsCount, failCount) = synchronized(lock) { duplicateOfUrl.size to failedUrls.size }
        SiftDiagnostics.record(
            "Dubtitle",
            "scored ${finalScores.size}/$totalEnglish English subs (of $totalAll total, dups=$dupsCount, failed=$failCount, words=$snapshotUseful): best=${best.value.percent}% offset=${best.value.offsetMs}ms confident=$confident",
        )

        // Only seed AutoDubtitle reference cues/SFX from a VERIFIED matching subtitle for THIS episode
        // (>= 45% match), never from unscored or wrong-episode addon subtitles.
        if (best.value.percent >= MIN_VERIFIED_REF_PERCENT && bestRefUrlSeeded != best.key) {
            val bestCues = synchronized(lock) { parsedCuesByUrl[best.key] }
                ?: embeddedTracks.firstOrNull { DubtitleStatus.EMBEDDED_PREFIX + it.subtitleId == best.key }?.cues
            if (!bestCues.isNullOrEmpty()) {
                bestRefUrlSeeded = best.key
                AutoDubtitle.setReferenceCues(bestCues, replaceExisting = true)
            }
        }

        // Self-improve: whenever we hit a 90–100% dubtitle match, mine ASR corrections & benchmark!
        if (best.value.percent >= 90 && !learnedFromMatchDone) {
            val bestWords = synchronized(lock) { parsedCandidates[best.key] }
                ?: embeddedTracks.firstOrNull { DubtitleStatus.EMBEDDED_PREFIX + it.subtitleId == best.key }
                    ?.let { DubtitleScorer.cuesToWords(it.cues) }
            if (!bestWords.isNullOrEmpty()) {
                learnedFromMatchDone = true
                val showKey = com.nuvio.app.features.sift.SiftLastUsed.currentShowKey ?: contentKey
                SiftShowKnowledge.learnFromHighMatch(
                    showKey = showKey,
                    heardWords = snapshotHeard,
                    dubWords = bestWords,
                    offsetMs = best.value.offsetMs,
                    matchPercent = best.value.percent,
                )
            }
        }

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

        val huntTimedOut = synchronized(lock) {
            huntStartedMark?.elapsedNow()?.inWholeMilliseconds?.let { it >= MAX_HUNT_DURATION_MS } == true
        }
        if (confident || huntTimedOut) {
            done = true
            DubtitleStatus.hunting = false
            DubtitleMemory.remember(contentKey, finalScores)
            publishProgressNow(doneNow = true)
            val text = when {
                didAutoSwitch -> "Dubtitle matched: ${best.value.percent}%"
                best.value.percent >= DubtitleStatus.DUBTITLE_PERCENT -> "Dubtitle found: ${best.value.percent}% match"
                else -> "Checked all $totalEnglish subs · best ${best.value.percent}%"
            }
            DubtitleStatus.publishMeter(DubtitleStatus.Meter(1f, text, done = true))
        } else {
            publishProgressNow(doneNow = false)
            val frac = (0.55f + 0.35f * (snapshotUseful.toFloat() / DubtitleStatus.CONFIDENT_WORDS)).coerceIn(0.55f, 0.92f)
            val text = if (best.value.percent >= DubtitleStatus.DUBTITLE_PERCENT) {
                "Checking dubtitles… best ${best.value.percent}% ($snapshotUseful words)"
            } else {
                "Finding dubtitle… ($snapshotUseful/${DubtitleStatus.CONFIDENT_WORDS} words)"
            }
            DubtitleStatus.publishMeter(DubtitleStatus.Meter(frac, text, done = false))
        }
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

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
        private const val WAVE_ONE_SIZE = 12
        private const val WAVE_NEXT_SIZE = 16
        private const val MAX_CONCURRENT_DOWNLOADS = 6
        private const val CANDIDATE_DOWNLOAD_TIMEOUT_MS = 6_000L
        private const val MAX_HUNT_DURATION_MS = 35_000L
        private const val MAX_CACHED_CUE_TRACKS = 24
        private const val MIN_VERIFIED_REF_PERCENT = 45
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
