package com.nuvio.app.features.sift

import com.nuvio.app.features.streams.AddonStreamGroup
import com.nuvio.app.features.streams.StreamBadge
import com.nuvio.app.features.streams.StreamDebridCacheState
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamsUiState
import com.nuvio.app.features.usenet.USENET_BADGE_STYLE_LABEL

enum class SiftStreamSort(val label: String) {
    DEFAULT("Smart"),
    DUAL_AUDIO("Dual Audio"),
    QUALITY("Quality"),
    SIZE_DESC("Size ↓"),
    SIZE_ASC("Size ↑"),
    MOST_BADGES("Most Badges"),
}

data class SiftBadgeFilterOption(
    val key: String,
    val label: String,
    val count: Int,
    val isFusionBadge: Boolean,
)

/**
 * Nuvio Sift: stream ordering for anime English dub sources, remembered "Last used" sources,
 * foreign-language-only sink-down, quality/size/badge sorting, and multi-badge AND filtering.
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
     * Parses file size in bytes from [StreamBehaviorHints.videoSize] first, falling back to a
     * linear scan for human-readable sizes (`14.2 GB`, `850 MB`, `1.2 GiB`, `2.1 TB`, etc.).
     * Returns `0L` if no size is found.
     */
    fun parseSizeBytes(stream: StreamItem): Long {
        stream.behaviorHints.videoSize?.takeIf { it > 0L }?.let { return it }
        return parseSizeBytesFromText(streamText(stream))
    }

    fun parseSizeBytesFromText(text: String): Long {
        var best = 0L
        var i = 0
        val n = text.length
        while (i < n) {
            if (text[i].isDigit()) {
                val start = i
                var dotSeen = false
                while (i < n && (text[i].isDigit() || (!dotSeen && text[i] == '.'))) {
                    if (text[i] == '.') dotSeen = true
                    i++
                }
                val numStr = text.substring(start, i)
                var j = i
                while (j < n && (text[j] == ' ' || text[j] == '\u00A0')) j++
                val unitStart = j
                while (j < n && text[j].isLetter()) j++
                val unit = text.substring(unitStart, j).lowercase()
                val mult = when (unit) {
                    "tb", "tib" -> 1_099_511_627_776.0
                    "gb", "gib" -> 1_073_741_824.0
                    "mb", "mib" -> 1_048_576.0
                    "kb", "kib" -> 1_024.0
                    else -> 0.0
                }
                if (mult > 0.0) {
                    val value = numStr.toDoubleOrNull()
                    if (value != null && value > 0.0 && value < 50_000.0) {
                        val bytes = (value * mult).toLong()
                        if (bytes > best) best = bytes
                    }
                }
            } else {
                i++
            }
        }
        return best
    }

    /** Normalized badge key for case-insensitive matching across Fusion and built-in tags. */
    fun normalizeBadgeKey(raw: String): String =
        raw.trim().lowercase().replace(Regex("\\s+"), " ")

    /** Returns all Fusion / StreamBadge keys plus detected built-in tags for [stream]. */
    fun streamBadgeKeys(stream: StreamItem): Set<String> {
        val out = LinkedHashSet<String>()
        for (badge in stream.badges) {
            val key = normalizeBadgeKey(badge.name)
            if (key.isNotEmpty() && key != "last used") {
                out.add(key)
            }
        }
        for (tag in detectBuiltInTags(stream)) {
            out.add(normalizeBadgeKey(tag))
        }
        return out
    }

    /**
     * Badge richness count for "Most Badges" sorting:
     * counts distinct Fusion/Stream badges (ignoring synthetic LAST USED), falling back to
     * built-in detected tags if the user hasn't imported Fusion badges yet.
     */
    fun badgeCount(stream: StreamItem): Int {
        val fusionKeys = LinkedHashSet<String>()
        for (badge in stream.badges) {
            val key = normalizeBadgeKey(badge.name)
            if (key.isNotEmpty() && key != "last used") fusionKeys.add(key)
        }
        if (fusionKeys.isNotEmpty()) return fusionKeys.size
        return detectBuiltInTags(stream).size
    }

    /** Collects selectable multi-filter badge chips from the currently visible groups. */
    fun availableBadgeOptions(
        uiState: StreamsUiState,
        selectedBadges: Set<String> = emptySet(),
    ): List<SiftBadgeFilterOption> {
        val groups = uiState.filteredGroups
        val fusionCounts = LinkedHashMap<String, Int>()
        val fusionLabels = LinkedHashMap<String, String>()
        val virtualCounts = LinkedHashMap<String, Int>()
        val virtualLabels = LinkedHashMap<String, String>()

        for (group in groups) {
            for (stream in group.streams) {
                val seenFusion = HashSet<String>()
                for (badge in stream.badges) {
                    val label = badge.name.trim()
                    val key = normalizeBadgeKey(label)
                    if (key.isEmpty() || key == "last used") continue
                    if (seenFusion.add(key)) {
                        fusionCounts[key] = (fusionCounts[key] ?: 0) + 1
                        if (key !in fusionLabels) fusionLabels[key] = label
                    }
                }
                val seenVirtual = HashSet<String>()
                for (tag in detectBuiltInTags(stream)) {
                    val key = normalizeBadgeKey(tag)
                    if (seenVirtual.add(key)) {
                        virtualCounts[key] = (virtualCounts[key] ?: 0) + 1
                        if (key !in virtualLabels) virtualLabels[key] = tag
                    }
                }
            }
        }

        val result = ArrayList<SiftBadgeFilterOption>()
        val usedKeys = HashSet<String>()
        fusionCounts.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .forEach { (key, count) ->
                usedKeys.add(key)
                result.add(
                    SiftBadgeFilterOption(
                        key = key,
                        label = fusionLabels[key] ?: key,
                        count = count,
                        isFusionBadge = true,
                    ),
                )
            }
        virtualCounts.entries
            .filter { it.key !in usedKeys }
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .forEach { (key, count) ->
                usedKeys.add(key)
                result.add(
                    SiftBadgeFilterOption(
                        key = key,
                        label = virtualLabels[key] ?: key,
                        count = count,
                        isFusionBadge = false,
                    ),
                )
            }
        // Keep any currently selected badges visible so the user can always uncheck them.
        for (sel in selectedBadges) {
            if (sel !in usedKeys) {
                usedKeys.add(sel)
                result.add(
                    0,
                    SiftBadgeFilterOption(
                        key = sel,
                        label = sel.replaceFirstChar { it.uppercaseChar() },
                        count = 0,
                        isFusionBadge = false,
                    ),
                )
            }
        }
        return result
    }

    private fun detectBuiltInTags(stream: StreamItem): List<String> {
        val lower = streamText(stream).lowercase()
        val tags = ArrayList<String>(8)
        if (stream.debridCacheStatus?.state == StreamDebridCacheState.CACHED) tags.add("Cached")
        val hasEnglish = hasEnglishAudioHint(lower)
        if (containsSeparatedPair(lower, "dual", "audio") || containsSeparatedPair(lower, "multi", "audio") ||
            containsPlusLang(lower, "eng", "jpn") || containsPlusLang(lower, "eng", "jap") ||
            containsPlusLang(lower, "en", "ja")
        ) {
            tags.add("Dual Audio")
        } else if (hasEnglishDubHint(lower, hasEnglish)) {
            tags.add("English Dub")
        }
        when {
            containsWord(lower, "2160p") || containsWord(lower, "4k") || containsWord(lower, "uhd") -> tags.add("4K")
            containsWord(lower, "1080p") -> tags.add("1080p")
            containsWord(lower, "720p") -> tags.add("720p")
        }
        if (containsWord(lower, "dv") || lower.contains("dolby vision") || containsWord(lower, "dovi")) tags.add("DV")
        if (containsWord(lower, "hdr10+") || lower.contains("hdr10plus")) {
            tags.add("HDR10+")
        } else if (containsWord(lower, "hdr") || containsWord(lower, "hdr10")) {
            tags.add("HDR")
        }
        if (containsWord(lower, "atmos")) tags.add("Atmos")
        if (containsWord(lower, "truehd")) tags.add("TrueHD")
        if (containsWord(lower, "dts") || lower.contains("dts-hd") || lower.contains("dts:x")) tags.add("DTS")
        when {
            containsWord(lower, "remux") || containsWord(lower, "bdremux") -> tags.add("REMUX")
            containsWord(lower, "bluray") || containsWord(lower, "blu-ray") || containsWord(lower, "bdrip") -> tags.add("BluRay")
            lower.contains("web-dl") || containsWord(lower, "webdl") -> tags.add("WEB-DL")
        }
        if (containsWord(lower, "hevc") || containsWord(lower, "x265") || containsWord(lower, "h265")) tags.add("HEVC")
        return tags
    }

    /**
     * Applies Sift ordering, user-chosen [sortMode], and strict AND [selectedBadges] filtering:
     * 1. Filters streams to only those matching ALL badges in [selectedBadges].
     * 2. Sorts by [sortMode] (`Smart`, `Dual Audio`, `Quality`, `Size ↓`, `Size ↑`, `Most Badges`),
     *    or keeps default Sift ordering (`Last Used` + anime English dub preference + quality).
     */
    fun applyToUiState(
        uiState: StreamsUiState,
        showKey: String?,
        wantedTitle: String?,
        wantedSeason: Int?,
        wantedEpisode: Int?,
        preferDubSources: Boolean,
        rememberLastUsed: Boolean,
        sortMode: SiftStreamSort = SiftStreamSort.DEFAULT,
        selectedBadges: Set<String> = emptySet(),
    ): StreamsUiState {
        if (uiState.groups.isEmpty()) return uiState
        if (!preferDubSources && !rememberLastUsed && sortMode == SiftStreamSort.DEFAULT && selectedBadges.isEmpty()) {
            return uiState
        }

        val lastEntry = if (rememberLastUsed) SiftLastUsed.source(showKey) else null
        val requiredBadges = if (selectedBadges.isEmpty()) {
            emptySet()
        } else {
            selectedBadges.mapTo(HashSet()) { normalizeBadgeKey(it) }
        }

        // Step 1: Apply strict AND multi-badge filter.
        var groups = if (requiredBadges.isEmpty()) {
            uiState.groups
        } else {
            uiState.groups.map { group ->
                if (group.streams.isEmpty()) {
                    group
                } else {
                    group.copy(
                        streams = group.streams.filter { stream ->
                            val keys = streamBadgeKeys(stream)
                            requiredBadges.all { it in keys }
                        },
                    )
                }
            }
        }

        // Step 2: Apply explicit sort mode or default Sift dub/quality ordering.
        groups = when (sortMode) {
            SiftStreamSort.DEFAULT -> if (preferDubSources) {
                groups.map { group ->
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
                groups
            }

            SiftStreamSort.DUAL_AUDIO -> sortGroupsWith(groups) { streams ->
                val dubs = streams.map { dubScore(it, wantedTitle, wantedSeason, wantedEpisode) }
                val quals = streams.map { qualityScore(it) }
                val sizes = streams.map { parseSizeBytes(it) }
                streams.indices.sortedWith(
                    compareByDescending<Int> { dubs[it] }
                        .thenByDescending { quals[it] }
                        .thenByDescending { sizes[it] },
                ).map { streams[it] }
            }.sortedByDescending { grp ->
                grp.streams.firstOrNull()?.let {
                    dubScore(it, wantedTitle, wantedSeason, wantedEpisode) * 1000 + qualityScore(it)
                } ?: Int.MIN_VALUE
            }

            SiftStreamSort.QUALITY -> sortGroupsWith(groups) { streams ->
                val quals = streams.map { qualityScore(it) }
                val sizes = streams.map { parseSizeBytes(it) }
                streams.indices.sortedWith(
                    compareByDescending<Int> { quals[it] }
                        .thenByDescending { sizes[it] },
                ).map { streams[it] }
            }.sortedByDescending { grp ->
                grp.streams.firstOrNull()?.let { qualityScore(it) } ?: Int.MIN_VALUE
            }

            SiftStreamSort.SIZE_DESC -> sortGroupsWith(groups) { streams ->
                val sizes = streams.map { parseSizeBytes(it) }
                val quals = streams.map { qualityScore(it) }
                streams.indices.sortedWith(
                    compareByDescending<Int> { sizes[it] }
                        .thenByDescending { quals[it] },
                ).map { streams[it] }
            }.sortedByDescending { grp ->
                grp.streams.firstOrNull()?.let { parseSizeBytes(it) } ?: -1L
            }

            SiftStreamSort.SIZE_ASC -> sortGroupsWith(groups) { streams ->
                val sizes = streams.map { parseSizeBytes(it) }
                val quals = streams.map { qualityScore(it) }
                streams.indices.sortedWith(
                    compareBy<Int> { if (sizes[it] > 0L) 0 else 1 }
                        .thenBy { sizes[it] }
                        .thenByDescending { quals[it] },
                ).map { streams[it] }
            }.sortedBy { grp ->
                val top = grp.streams.firstOrNull()?.let { parseSizeBytes(it) } ?: 0L
                if (top > 0L) top else Long.MAX_VALUE
            }

            SiftStreamSort.MOST_BADGES -> sortGroupsWith(groups) { streams ->
                val counts = streams.map { badgeCount(it) }
                val quals = streams.map { qualityScore(it) }
                val sizes = streams.map { parseSizeBytes(it) }
                streams.indices.sortedWith(
                    compareByDescending<Int> { counts[it] }
                        .thenByDescending { quals[it] }
                        .thenByDescending { sizes[it] },
                ).map { streams[it] }
            }.sortedByDescending { grp ->
                grp.streams.firstOrNull()?.let { badgeCount(it) * 1000 + qualityScore(it) } ?: Int.MIN_VALUE
            }
        }

        // Step 3: Tag the remembered "Last used" source (and float it to top in DEFAULT sort mode).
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
                if (sortMode == SiftStreamSort.DEFAULT) {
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
                } else {
                    val newStreams = targetGroup.streams.toMutableList()
                    newStreams[bestStreamIdx] = badged
                    val newGroups = groups.toMutableList()
                    newGroups[bestGroupIdx] = targetGroup.copy(streams = newStreams)
                    groups = newGroups
                }
            }
        }

        return uiState.copy(groups = groups)
    }

    private inline fun sortGroupsWith(
        groups: List<AddonStreamGroup>,
        reorder: (List<StreamItem>) -> List<StreamItem>,
    ): List<AddonStreamGroup> = groups.map { group ->
        if (group.streams.size <= 1) group else group.copy(streams = reorder(group.streams))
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
