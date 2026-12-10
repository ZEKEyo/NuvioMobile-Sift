package com.nuvio.app.features.sift

/**
 * Classifies whether the active playback item is anime (or a Japanese-dubbed release) so:
 * - Dubtitle hunting and the corner DubtitleMeter only run where dubtitles actually exist
 *   (skipping live-action Hollywood films like *The Wolf of Wall Street*).
 * - "Disable profanity filter for anime" can turn off profanity censoring and muting on anime
 *   while keeping speech recognition, AudioSync, and Dubtitles active.
 *
 * Uses pure linear string checks (no regex) so it is fast and stack-safe on iOS Kotlin/Native.
 */
object SiftContentClassifier {
    private val ANIME_ID_PREFIXES = arrayOf("kitsu:", "mal:", "anilist:", "anidb:")
    private val JAPANESE_CODES = hashSetOf("ja", "jpn", "jp", "japanese")
    private val STRONG_STREAM_HINTS = arrayOf(
        "dual audio", "dual-audio", "dualaudio",
        "eng+jpn", "jpn+eng", "en+ja", "ja+en", "eng/jpn", "jpn/eng",
        "english dub", "eng dub", "dubbed", "dubtitle",
        "crunchyroll", "funimation", "hidive", "subsplease", "erai-raws",
        "horriblesubs", "judas", "ember", "anime",
    )

    fun isAnime(
        contentType: String? = null,
        videoId: String? = null,
        parentMetaId: String? = null,
        genres: Collection<String> = emptyList(),
        streamText: String? = null,
        audioLanguages: Collection<String> = emptyList(),
    ): Boolean {
        if (contentType.equals("anime", ignoreCase = true)) return true
        if (hasAnimeIdPrefix(videoId) || hasAnimeIdPrefix(parentMetaId)) return true
        if (genres.any { it.trim().equals("anime", ignoreCase = true) }) return true

        // Japanese audio track alongside English (or Japanese original track) strongly indicates anime.
        if (audioLanguages.any { normalizeLang(it) in JAPANESE_CODES }) return true

        val lowerStream = streamText?.lowercase().orEmpty()
        if (lowerStream.isNotEmpty() && STRONG_STREAM_HINTS.any { lowerStream.contains(it) }) {
            return true
        }

        val isAnimation = genres.any { it.trim().equals("animation", ignoreCase = true) }
        if (isAnimation && audioLanguages.mapNotNull { normalizeLang(it) }.distinct().size >= 2) {
            return true
        }

        return false
    }

    private fun hasAnimeIdPrefix(id: String?): Boolean {
        val lower = id?.trim()?.lowercase() ?: return false
        return ANIME_ID_PREFIXES.any { lower.startsWith(it) }
    }

    private fun normalizeLang(lang: String?): String? {
        val raw = lang?.trim()?.lowercase().orEmpty()
        if (raw.isEmpty()) return null
        var end = 0
        while (end < raw.length && raw[end].isLetter()) end++
        return if (end > 0) raw.substring(0, end) else null
    }
}
