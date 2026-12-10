package com.nuvio.app.features.sift

import com.nuvio.app.features.streams.AddonStreamGroup
import com.nuvio.app.features.streams.StreamBadge
import com.nuvio.app.features.streams.StreamDebridCacheState
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamsUiState
import com.nuvio.app.features.usenet.USENET_BADGE_STYLE_LABEL

/**
 * Nuvio Sift: stream ordering for anime English dub sources, remembered "Last used" sources,
 * foreign-language-only sink-down, and quality ordering right underneath.
 *
 * Uses pure linear scans (zero recursive regexes) so it is fast and safe on iOS Kotlin/Native.
 */
object SiftStreamOrdering {
    private val LAST_USED_BADGE = StreamBadge(
        name = "LAST USED",
        tagColor = "#2E7D32",
        tagStyle = USENET_BADGE_STYLE_LABEL,
        textColor = "#FFFFFF",
    )

    private val STREAMING_SERVICES = arrayOf(
        "hulu", "hu", "funi", "funimation", "amzn", "nf", "netflix", "dsnp", "hidive", "hidi",
    )

    /** Explicit non-English language tags that indicate a foreign-only dub/release when English is not mentioned. */
    private val FOREIGN_LANG_WORDS = arrayOf(
        "latino", "castellano", "espanol", "español", "spanish", "esp", "lat", "cast",
        "vostfr", "french", "francais", "français", "vf", "vf2", "vff", "vfq",
        "german", "deutsch", "ger",
        "italian", "italiano", "ita",
        "russian", "rus",
        "hindi", "hin",
        "portuguese", "dublado", "ptbr", "pt-br",
        "arabic", "ara",
        "turkish", "tur",
        "polish", "pol",
        "korean", "kor",
        "chinese", "chi",
        "indonesian", "vietnamese", "thai",
        "subtitulado",
    )

    fun streamText(stream: StreamItem): String =
        listOfNotNull(
            stream.name,
            stream.title,
            stream.description,
            stream.behaviorHints.filename,
        ).joinToString("\n")

    /**
     * Scores a source for English dub preference:
     * - `-1`: wrong show (e.g. Shippuden for Naruto), wrong episode, OR foreign-language-only audio (e.g. Spanish/French/Italian/Hindi dub with no English)
     * - `0`: regular / neutral source (no English dub hint)
     * - `1+`: English Dual Audio / English Dub (+1 English subs, +2 captioned web rip, +1 exact episode match)
     */
    fun dubScore(
        text: String,
        wantedTitle: String?,
        wantedSeason: Int?,
        wantedEpisode: Int?,
    ): Int {
        val episodeMatch = SourceEpisodeMatcher.match(text, wantedTitle, wantedSeason, wantedEpisode)
        if (episodeMatch == SourceEpisodeMatcher.MISMATCH) return -1
        val lower = text.lowercase()
        val hasEnglish = hasEnglishAudioHint(lower)
        val hasForeign = hasForeignOnlyLanguageHint(lower, hasEnglish)
        if (hasForeign) return -1
        if (!hasEnglishDubHint(lower, hasEnglish)) return 0
        var score = 1
        if (hasEnglishSubHint(lower)) score += 1
        if (hasCaptionedWebRipHint(lower)) score += 2
        if (episodeMatch == SourceEpisodeMatcher.MATCH) score += 1
        return score
    }

    fun dubScore(
        stream: StreamItem,
        wantedTitle: String?,
        wantedSeason: Int?,
        wantedEpisode: Int?,
    ): Int = dubScore(streamText(stream), wantedTitle, wantedSeason, wantedEpisode)

    /**
     * Quality rank used right below Last Used and Dub/Dual-Audio tiers (and to break ties within each tier):
     * higher resolution, better source (Remux/BluRay/WEB-DL), HDR/DV/modern codecs, and cached debrid first.
     */
    fun qualityScore(stream: StreamItem): Int {
        val lower = streamText(stream).lowercase()
        var score = 0
        if (stream.debridCacheStatus?.state == StreamDebridCacheState.CACHED) score += 15
        score += when {
            containsWord(lower, "2160p") || containsWord(lower, "4k") || containsWord(lower, "uhd") -> 40
            containsWord(lower, "1080p") -> 30
            containsWord(lower, "720p") -> 20
            containsWord(lower, "576p") || containsWord(lower, "480p") -> 10
            else -> 0
        }
        score += when {
            containsWord(lower, "remux") || containsWord(lower, "bdremux") -> 12
            containsWord(lower, "bluray") || containsWord(lower, "blu-ray") || containsWord(lower, "bdrip") -> 10
            lower.contains("web-dl") || containsWord(lower, "webdl") -> 8
            containsWord(lower, "webrip") || containsWord(lower, "web") -> 6
            containsWord(lower, "hdtv") -> 3
            containsWord(lower, "cam") || containsWord(lower, "hdcam") || containsWord(lower, "telesync") -> -20
            else -> 0
        }
        if (containsWord(lower, "dv") || lower.contains("dolby vision") || containsWord(lower, "hdr") || containsWord(lower, "hdr10")) {
            score += 4
        }
        if (containsWord(lower, "hevc") || containsWord(lower, "x265") || containsWord(lower, "h265") || containsWord(lower, "10bit") || containsWord(lower, "av1")) {
            score += 2
        }
        return score
    }

    /**
     * Applies Sift ordering:
     * 1. Floats the remembered "Last used" source for [showKey] to the very top with a visible "LAST USED" badge.
     * 2. Within each addon group, floats English Dual Audio / Dub / captioned web-rip sources first,
     *    breaks ties by best quality, puts best-quality regular sources right underneath, and sinks
     *    non-English-only foreign dubs and mismatched episodes/sequels to the bottom.
     */
    fun applyToUiState(
        uiState: StreamsUiState,
        showKey: String?,
        wantedTitle: String?,
        wantedSeason: Int?,
        wantedEpisode: Int?,
        preferDubSources: Boolean,
        rememberLastUsed: Boolean,
    ): StreamsUiState {
        if (uiState.groups.isEmpty()) return uiState
        if (!preferDubSources && !rememberLastUsed) return uiState

        val lastEntry = if (rememberLastUsed) SiftLastUsed.source(showKey) else null

        var groups = if (preferDubSources) {
            uiState.groups.map { group ->
                if (group.streams.size <= 1) {
                    group
                } else {
                    val dubScores = group.streams.map { dubScore(it, wantedTitle, wantedSeason, wantedEpisode) }
                    val qualityScores = group.streams.map { qualityScore(it) }
                    if (dubScores.any { it != 0 } || qualityScores.any { it != qualityScores[0] }) {
                        val reordered = group.streams.indices
                            .sortedWith(
                                compareByDescending<Int> { dubScores[it] }
                                    .thenByDescending { qualityScores[it] },
                            )
                            .map { group.streams[it] }
                        group.copy(streams = reordered)
                    } else {
                        group
                    }
                }
            }
        } else {
            uiState.groups
        }

        if (lastEntry != null) {
            var bestGroupIdx = -1
            var bestStreamIdx = -1
            var bestScore = LastUsedMatcher.SAME - 1
            for (gi in groups.indices) {
                val streams = groups[gi].streams
                for (si in streams.indices) {
                    val stream = streams[si]
                    val text = streamText(stream)
                    if (
                        SourceEpisodeMatcher.match(text, wantedTitle, wantedSeason, wantedEpisode) ==
                        SourceEpisodeMatcher.MISMATCH
                    ) {
                        continue
                    }
                    val sc = LastUsedMatcher.score(
                        addonA = lastEntry.addon,
                        textA = lastEntry.text,
                        bingeGroupA = lastEntry.bingeGroup,
                        addonB = stream.addonName,
                        textB = text,
                        bingeGroupB = stream.behaviorHints.bingeGroup,
                    )
                    if (sc > bestScore) {
                        bestScore = sc
                        bestGroupIdx = gi
                        bestStreamIdx = si
                    }
                }
            }
            if (bestGroupIdx >= 0 && bestStreamIdx >= 0) {
                val targetGroup = groups[bestGroupIdx]
                val matched = targetGroup.streams[bestStreamIdx]
                val badged = if (matched.badges.any { it.name.equals(LAST_USED_BADGE.name, ignoreCase = true) }) {
                    matched
                } else {
                    matched.copy(badges = listOf(LAST_USED_BADGE) + matched.badges)
                }
                val newStreams = ArrayList<StreamItem>(targetGroup.streams.size)
                newStreams.add(badged)
                for (i in targetGroup.streams.indices) {
                    if (i != bestStreamIdx) newStreams.add(targetGroup.streams[i])
                }
                val updatedGroup = targetGroup.copy(streams = newStreams)
                val newGroups = ArrayList<AddonStreamGroup>(groups.size)
                newGroups.add(updatedGroup)
                for (i in groups.indices) {
                    if (i != bestGroupIdx) newGroups.add(groups[i])
                }
                groups = newGroups
            }
        }

        return uiState.copy(groups = groups)
    }

    internal fun hasEnglishAudioHint(lower: String): Boolean {
        if (containsWord(lower, "english") || containsWord(lower, "eng")) return true
        if (containsPlusLang(lower, "eng", "jpn") || containsPlusLang(lower, "eng", "jap") || containsPlusLang(lower, "en", "ja")) return true
        if (containsSeparatedPair(lower, "dual", "audio")) return true
        return false
    }

    internal fun hasForeignOnlyLanguageHint(lower: String, hasEnglish: Boolean): Boolean {
        if (hasEnglish) return false
        for (tag in FOREIGN_LANG_WORDS) {
            if (containsWord(lower, tag)) return true
        }
        return false
    }

    internal fun hasEnglishDubHint(lower: String, hasEnglish: Boolean): Boolean {
        if (containsSeparatedPair(lower, "dual", "audio")) return true
        if (containsPlusLang(lower, "eng", "jpn") || containsPlusLang(lower, "eng", "jap") || containsPlusLang(lower, "en", "ja")) return true
        if (containsSeparatedPair(lower, "multi", "audio")) {
            // Only float Multi Audio if not explicitly tagged foreign-only (already filtered above).
            return true
        }
        if (containsWord(lower, "dub") || containsWord(lower, "dubbed") || containsWord(lower, "dubs")) {
            return hasEnglish || !hasForeignOnlyLanguageHint(lower, false)
        }
        return false
    }

    internal fun hasEnglishSubHint(lower: String): Boolean {
        if (containsSeparatedPair(lower, "eng", "sub") || containsSeparatedPair(lower, "eng", "subs")) return true
        if (containsSeparatedPair(lower, "english", "sub") || containsSeparatedPair(lower, "english", "subs")) return true
        if (containsSeparatedPair(lower, "multi", "sub") || containsSeparatedPair(lower, "multi", "subs")) return true
        if (containsSeparatedPair(lower, "sub", "eng") || containsSeparatedPair(lower, "subs", "eng")) return true
        return false
    }

    internal fun hasCaptionedWebRipHint(lower: String): Boolean {
        if (containsWord(lower, "cc") || containsWord(lower, "sdh")) return true
        if (!lower.contains("web")) return false
        return STREAMING_SERVICES.any { containsWord(lower, it) }
    }

    private fun containsSeparatedPair(s: String, first: String, second: String): Boolean {
        var from = 0
        while (true) {
            val i = s.indexOf(first, from)
            if (i < 0) return false
            val startOk = i == 0 || !s[i - 1].isLetterOrDigit()
            if (startOk) {
                var p = i + first.length
                if (p < s.length && (s[p] == ' ' || s[p] == '.' || s[p] == '_' || s[p] == '-')) p++
                if (s.startsWith(second, p)) {
                    val end = p + second.length
                    if (end >= s.length || !s[end].isLetterOrDigit()) return true
                }
            }
            from = i + 1
        }
    }

    private fun containsPlusLang(s: String, a: String, b: String): Boolean {
        var from = 0
        while (true) {
            val i = s.indexOf(a, from)
            if (i < 0) return false
            val startOk = i == 0 || !s[i - 1].isLetterOrDigit()
            if (startOk) {
                var p = i + a.length
                while (p < s.length && s[p] == ' ') p++
                if (p < s.length && s[p] == '+') {
                    p++
                    while (p < s.length && s[p] == ' ') p++
                    if (s.startsWith(b, p)) {
                        val end = p + b.length
                        if (end >= s.length || !s[end].isLetterOrDigit()) return true
                    }
                }
            }
            from = i + 1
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
}
