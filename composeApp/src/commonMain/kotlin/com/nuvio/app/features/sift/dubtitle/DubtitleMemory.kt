package com.nuvio.app.features.sift.dubtitle

import com.nuvio.app.features.sift.SiftPreferencesRepository
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Nuvio Sift: dubtitle scores remembered per episode (by title/episode key), so resuming or
 * rewatching shows the labels and picks the dubtitle right away instead of listening again.
 */
object DubtitleMemory {
    private const val INDEX_KEY = "sift_dubtitle_index_v1"
    private const val ENTRY_PREFIX = "sift_dubtitle_entry_"
    private const val MAX = 120

    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class StoredScore(val p: Int, val o: Long, val w: Int)

    @Serializable
    private data class StoredEntry(val scores: Map<String, StoredScore>)

    fun remember(contentKey: String?, scores: Map<String, DubtitleScorer.Score>) {
        if (contentKey.isNullOrBlank() || scores.isEmpty()) return
        runCatching {
            val encoded = json.encodeToString(
                StoredEntry(scores.mapValues { (_, s) -> StoredScore(s.percent, s.offsetMs, s.heardWords) }),
            )
            val entryKey = ENTRY_PREFIX + contentKey
            SiftPreferencesRepository.writeString(entryKey, encoded)

            val index = loadIndex().toMutableList()
            index.remove(contentKey)
            index.add(contentKey)
            while (index.size > MAX) {
                val dropped = index.removeAt(0)
                SiftPreferencesRepository.writeString(ENTRY_PREFIX + dropped, "")
            }
            SiftPreferencesRepository.writeString(INDEX_KEY, json.encodeToString(index))
        }
    }

    fun recall(contentKey: String?): Map<String, DubtitleScorer.Score>? {
        if (contentKey.isNullOrBlank()) return null
        return runCatching {
            val raw = SiftPreferencesRepository.readString(ENTRY_PREFIX + contentKey)
            if (raw.isNullOrBlank()) return null
            val entry = json.decodeFromString<StoredEntry>(raw)
            entry.scores.mapValues { (_, s) -> DubtitleScorer.Score(s.p, s.o, s.w) }
        }.getOrNull()
    }

    /** Returns `(episodeCount, approxBytes)` for the Sift Storage & Cache screen. */
    fun storageStats(): Pair<Int, Long> {
        val index = loadIndex()
        var bytes = (SiftPreferencesRepository.readString(INDEX_KEY)?.length ?: 0).toLong()
        var count = 0
        for (key in index) {
            val raw = SiftPreferencesRepository.readString(ENTRY_PREFIX + key)
            if (!raw.isNullOrBlank()) {
                count++
                bytes += raw.length.toLong()
            }
        }
        return count to bytes
    }

    /** Clears all remembered per-episode dubtitle scores. */
    fun clearAll() {
        val index = loadIndex()
        for (key in index) {
            SiftPreferencesRepository.writeString(ENTRY_PREFIX + key, "")
        }
        SiftPreferencesRepository.writeString(INDEX_KEY, "")
    }

    private fun loadIndex(): List<String> {
        val raw = SiftPreferencesRepository.readString(INDEX_KEY) ?: return emptyList()
        return runCatching { json.decodeFromString<List<String>>(raw) }.getOrDefault(emptyList())
    }
}
