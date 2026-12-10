package com.nuvio.app.features.sift

import com.nuvio.app.features.streams.AddonStreamGroup
import com.nuvio.app.features.streams.StreamBadge
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamsUiState

/**
 * Nuvio Sift: stream ordering for anime dub sources and remembered "Last used" sources.
 * Uses pure linear scans (zero recursive regexes) so it is fast and safe on iOS Kotlin/Native.
 */
object SiftStreamOrdering {
    private val LAST_USED_BADGE = StreamBadge(
        name = "Last used",
        tagColor = "#2E7D32",
        textColor = "#FFFFFF",
    )

    private val STREAMING_SERVICES = arrayOf(
        "hulu", "hu", "funi", "funimation", "amzn", "nf", "netflix", "dsnp", "hidive", "hidi",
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
     * - `-1`: wrong show (e.g. Shippuden for Naruto) or wrong episode -> never floated
     * - `0`: no English dub hint
     * - `1+`: Dual Audio / Multi Audio / Dub (+1 English subs, +2 captioned web rip, +1 exact episode match)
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
        if (!hasDubHint(lower)) return 0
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
     * Applies Sift dub-source ordering (within each addon group) and floats the remembered
     * "Last used" source for [showKey] to the front with a "Last used" badge.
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

        // Step 1: apply dub ordering within each addon group (stable sort keeps original ties intact)
        var groups = if (preferDubSources) {
            uiState.groups.map { group ->
                if (group.streams.size <= 1) {
                    group
                } else {
                    val scores = group.streams.map { dubScore(it, wantedTitle, wantedSeason, wantedEpisode) }
                    if (scores.any { it != 0 }) {
                        val reordered = group.streams.indices
                            .sortedByDescending { scores[it] }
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

        // Step 2: find best "Last used" match across all groups (excluding mismatched episodes)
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
                    val sc = LastUsedMatcher.score(lastEntry.addon, lastEntry.text, stream.addonName, text)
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
                val badged = if (matched.badges.any { it.name.equals("Last used", ignoreCase = true) }) {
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

    internal fun hasDubHint(lower: String): Boolean {
        if (containsSeparatedPair(lower, "dual", "audio")) return true
        if (containsSeparatedPair(lower, "multi", "audio")) return true
        if (containsWord(lower, "dub") || containsWord(lower, "dubbed") || containsWord(lower, "dubs")) return true
        if (containsPlusLang(lower, "eng", "jpn") || containsPlusLang(lower, "eng", "jap") || containsPlusLang(lower, "en", "ja")) return true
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
