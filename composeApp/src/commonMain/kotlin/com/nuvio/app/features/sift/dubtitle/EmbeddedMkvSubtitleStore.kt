package com.nuvio.app.features.sift.dubtitle

import com.nuvio.app.features.sift.CleanCue
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * Nuvio Sift (iOS): stores text subtitle cues extracted opportunistically from embedded MKV/MP4
 * subtitle streams while FFmpeg is already reading audio packets for AudioSync/Sift.
 *
 * Zero extra network bandwidth — lets [SiftDubtitleCoordinator] score built-in English [CC]/Dub
 * tracks alongside addon subtitles and seeds [AutoDubtitle] with character names & punctuation.
 */
object EmbeddedMkvSubtitleStore {
    data class TrackSnapshot(
        val subtitleId: Int,
        val language: String?,
        val title: String?,
        val cues: List<CleanCue>,
    )

    private class MutableTrack(
        val subtitleId: Int,
        var language: String?,
        var title: String?,
    ) {
        val cuesByStart = LinkedHashMap<Long, CleanCue>()
        val rawCuesByStart = LinkedHashMap<Long, CleanCue>()
        var lastSeededCount: Int = 0
    }

    private val lock = SynchronizedObject()
    private var activeSourceUrl: String? = null
    private val tracksById = LinkedHashMap<Int, MutableTrack>()

    fun clearForSource(sourceUrl: String?) {
        synchronized(lock) {
            if (sourceUrl != null && sourceUrl == activeSourceUrl) return
            activeSourceUrl = sourceUrl
            tracksById.clear()
        }
    }

    fun recordCue(
        sourceUrl: String,
        subtitleId: Int,
        language: String?,
        title: String?,
        startUs: Long,
        endUs: Long,
        text: String,
    ) {
        val cleaned = CleanCue.stripTags(text).trim()
        if (cleaned.isEmpty() || subtitleId <= 0 || startUs < 0L) return
        val safeEndUs = if (endUs > startUs) endUs else startUs + 2_500_000L
        var cuesToSeed: List<CleanCue>? = null

        synchronized(lock) {
            if (activeSourceUrl != sourceUrl) {
                activeSourceUrl = sourceUrl
                tracksById.clear()
            }
            val track = tracksById.getOrPut(subtitleId) {
                MutableTrack(subtitleId, language, title)
            }
            if (track.language.isNullOrBlank() && !language.isNullOrBlank()) track.language = language
            if (track.title.isNullOrBlank() && !title.isNullOrBlank()) track.title = title
            if (track.cuesByStart.size < MAX_CUES_PER_TRACK) {
                // Bucket by 250ms to avoid duplicating identical packets across overlapping spot reads.
                val bucketKey = startUs / 250_000L
                track.cuesByStart[bucketKey] = CleanCue(startUs, safeEndUs, cleaned)
                track.rawCuesByStart[bucketKey] = CleanCue(startUs, safeEndUs, text.trim())
            }
            val count = track.cuesByStart.size
            if (count >= 8 && (track.lastSeededCount == 0 || count - track.lastSeededCount >= 20)) {
                track.lastSeededCount = count
                cuesToSeed = track.rawCuesByStart.values.sortedBy { it.startUs }
            }
        }

        cuesToSeed?.let { AutoDubtitle.setReferenceCues(it) }
    }

    fun tracksForSource(sourceUrl: String): List<TrackSnapshot> = synchronized(lock) {
        if (activeSourceUrl != sourceUrl) return emptyList()
        tracksById.values
            .filter { it.cuesByStart.size >= MIN_CUES_TO_SCORE }
            .map { t ->
                TrackSnapshot(
                    subtitleId = t.subtitleId,
                    language = t.language,
                    title = t.title,
                    cues = t.cuesByStart.values.sortedBy { it.startUs },
                )
            }
    }

    private const val MIN_CUES_TO_SCORE = 4
    private const val MAX_CUES_PER_TRACK = 1_200
}
