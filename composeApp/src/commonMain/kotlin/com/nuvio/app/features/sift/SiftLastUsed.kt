package com.nuvio.app.features.sift

import kotlin.concurrent.Volatile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Nuvio Sift: remembers the source and subtitle last used for each show (or film), so the next
 * episode offers the same release and subtitle first, marked "Last used" (see [LastUsedMatcher]).
 */
object SiftLastUsed {
    @Serializable
    data class Entry(
        val addon: String,
        val text: String,
        val language: String? = null,
        val bingeGroup: String? = null,
    )

    private const val INDEX_KEY = "sift_last_used_index_v1"
    private const val SOURCE_PREFIX = "sift_last_source_"
    private const val SUBTITLE_PREFIX = "sift_last_subtitle_"
    private const val MAX_TRACKED_KEYS = 200
    private val json = Json { ignoreUnknownKeys = true }

    private val _revision = MutableStateFlow(0)
    /** Increments whenever any last-used source or subtitle is saved so UI re-sorts immediately. */
    val revision: StateFlow<Int> = _revision.asStateFlow()

    /** The show currently playing (set by the player), for the subtitle list. */
    @Volatile
    var currentShowKey: String? = null

    fun rememberSource(showKey: String?, addon: String, text: String, bingeGroup: String? = null) {
        SiftPreferencesRepository.ensureLoaded()
        if (!SiftPreferencesRepository.lastUsed.value || showKey.isNullOrBlank()) return
        put(SOURCE_PREFIX + showKey, Entry(addon, text, bingeGroup = bingeGroup?.takeIf { it.isNotBlank() }))
    }

    fun source(showKey: String?): Entry? {
        SiftPreferencesRepository.ensureLoaded()
        if (!SiftPreferencesRepository.lastUsed.value || showKey.isNullOrBlank()) return null
        return get(SOURCE_PREFIX + showKey)
    }

    fun rememberSubtitle(showKey: String?, addon: String, text: String, language: String?) {
        SiftPreferencesRepository.ensureLoaded()
        if (!SiftPreferencesRepository.lastUsed.value || showKey.isNullOrBlank()) return
        put(SUBTITLE_PREFIX + showKey, Entry(addon, text, language))
    }

    fun subtitle(showKey: String?): Entry? {
        SiftPreferencesRepository.ensureLoaded()
        if (!SiftPreferencesRepository.lastUsed.value || showKey.isNullOrBlank()) return null
        return get(SUBTITLE_PREFIX + showKey)
    }

    /** Returns `(entryCount, approxBytes)` for the Sift Storage & Cache screen. */
    fun storageStats(): Pair<Int, Long> {
        val index = loadIndex()
        var bytes = (SiftPreferencesRepository.readString(INDEX_KEY)?.length ?: 0).toLong()
        var count = 0
        for (key in index) {
            val raw = SiftPreferencesRepository.readString(key)
            if (!raw.isNullOrBlank()) {
                count++
                bytes += raw.length.toLong()
            }
        }
        return count to bytes
    }

    /** Clears all saved last-used source & subtitle memories. */
    fun clearAll() {
        val index = loadIndex()
        for (key in index) {
            SiftPreferencesRepository.writeString(key, "")
        }
        SiftPreferencesRepository.writeString(INDEX_KEY, "")
        _revision.value = _revision.value + 1
    }

    private fun put(key: String, entry: Entry) {
        runCatching {
            SiftPreferencesRepository.writeString(key, json.encodeToString(entry))
            val index = loadIndex().toMutableList()
            index.remove(key)
            index.add(key)
            while (index.size > MAX_TRACKED_KEYS) {
                val dropped = index.removeAt(0)
                SiftPreferencesRepository.writeString(dropped, "")
            }
            SiftPreferencesRepository.writeString(INDEX_KEY, json.encodeToString(index))
            _revision.value = _revision.value + 1
        }
    }

    private fun loadIndex(): List<String> {
        val raw = SiftPreferencesRepository.readString(INDEX_KEY) ?: return emptyList()
        return runCatching { json.decodeFromString<List<String>>(raw) }.getOrDefault(emptyList())
    }

    private fun get(key: String): Entry? = runCatching {
        val raw = SiftPreferencesRepository.readString(key)
        if (raw.isNullOrBlank()) return null
        json.decodeFromString<Entry>(raw)
    }.getOrNull()
}
