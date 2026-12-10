package com.nuvio.app.features.sift

import kotlin.math.min

/**
 * Nuvio Sift: how alike two sources (or two subtitles) of a show are, ignoring episode numbers and
 * titles, so the one you used for episode 11 is found again for episode 12: same addon, same
 * release group, same resolution and the same release words (WEB-DL, Dual Audio, x265...).
 *
 * Uses pure linear scans (no regex) so it is safe on iOS Kotlin/Native worker threads.
 */
object LastUsedMatcher {
    /** Score at or above which a candidate counts as "the same as last time". */
    const val SAME = 7

    private val RESOLUTIONS: Set<String> = hashSetOf(
        "2160p", "1080p", "720p", "576p", "480p", "4k", "uhd",
    )

    private val RELEASE_WORDS: Set<String> = hashSetOf(
        "web", "webdl", "webrip", "bluray", "bdrip", "remux", "hdtv", "dual", "audio", "multi", "dub", "dubbed",
        "x264", "x265", "h264", "h265", "hevc", "avc", "10bit", "hdr", "dv", "aac", "ac3", "eac3", "dts",
        "flac", "opus", "atmos", "hulu", "amzn", "nf", "dsnp", "funi", "cr", "hidive", "sdh", "cc",
    )

    /**
     * @param addonA addon name of the remembered one; textA its name/title/description/file name
     * @param addonB addon name of the candidate; textB its text
     * @return a score: addon +3, release group +4, resolution +2, each shared release word +1 (max 4)
     */
    fun score(addonA: String?, textA: String?, addonB: String?, textB: String?): Int =
        score(addonA, textA, null, addonB, textB, null)

    fun score(
        addonA: String?,
        textA: String?,
        bingeGroupA: String?,
        addonB: String?,
        textB: String?,
        bingeGroupB: String?,
    ): Int {
        var score = 0
        if (!addonA.isNullOrBlank() && addonA.equals(addonB, ignoreCase = true)) score += 3
        if (!bingeGroupA.isNullOrBlank() && bingeGroupA.equals(bingeGroupB, ignoreCase = true)) score += 6
        val a = norm(textA)
        val b = norm(textB)
        val groupA = group(a)
        if (groupA != null && groupA == group(b)) score += 4
        val resA = firstResolution(a)
        if (resA != null && resA == firstResolution(b)) score += 2
        val wordsA = releaseWords(a)
        val wordsB = releaseWords(b)
        var shared = 0
        for (w in wordsA) if (w in wordsB) shared++
        score += min(4, shared)
        return score
    }

    private fun norm(text: String?): String =
        text.orEmpty().lowercase().replace('_', ' ')

    /** "[Judas] Naruto - 012" -> judas; "Naruto.S01E12.1080p.WEB-DL-NTb.mkv" -> ntb. */
    internal fun group(text: String): String? {
        val lines = text.split('\n')
        for (line in lines) {
            val trimmed = line.trimStart()
            if (trimmed.startsWith('[')) {
                val close = trimmed.indexOf(']', 1)
                if (close in 3..31) {
                    val inner = trimmed.substring(1, close).trim()
                    if (inner.length >= 2) return inner
                }
            }
        }
        for (line in lines) {
            var trimmed = line.trim()
            for (ext in listOf(".mkv", ".mp4", ".avi")) {
                if (trimmed.endsWith(ext)) {
                    trimmed = trimmed.substring(0, trimmed.length - ext.length)
                    break
                }
            }
            val dash = trimmed.lastIndexOf('-')
            if (dash >= 0 && dash + 1 < trimmed.length) {
                val g = trimmed.substring(dash + 1)
                if (g.length in 2..20 && g.all { it in 'a'..'z' || it in '0'..'9' }) {
                    val isDigitsP = g.dropLast(if (g.endsWith('p')) 1 else 0).let { it.isNotEmpty() && it.all(Char::isDigit) }
                    if (g !in RELEASE_WORDS && !isDigitsP) return g
                }
            }
        }
        return null
    }

    private fun firstResolution(text: String): String? {
        var i = 0
        while (i < text.length) {
            if (text[i].isLetterOrDigit()) {
                val start = i
                while (i < text.length && text[i].isLetterOrDigit()) i++
                val tok = text.substring(start, i)
                if (tok in RESOLUTIONS) return tok
            } else {
                i++
            }
        }
        return null
    }

    private fun releaseWords(text: String): Set<String> {
        val cleaned = text.replace("web-dl", "webdl").replace("dual audio", "dual")
        val out = HashSet<String>()
        var i = 0
        while (i < cleaned.length) {
            val c = cleaned[i]
            if (c in 'a'..'z' || c in '0'..'9' || c == '+') {
                val start = i
                while (i < cleaned.length && (cleaned[i] in 'a'..'z' || cleaned[i] in '0'..'9' || cleaned[i] == '+')) i++
                if (i - start >= 2) {
                    val tok = cleaned.substring(start, i)
                    if (tok in RELEASE_WORDS) out.add(tok)
                }
            } else {
                i++
            }
        }
        return out
    }

    /** The show a video id belongs to: "tt123:1:5" -> "tt123", "kitsu:6448:12" -> "kitsu:6448". */
    fun showKey(videoId: String?): String? {
        if (videoId.isNullOrEmpty()) return null
        val parts = videoId.split(':')
        val p = parts[0].lowercase()
        val prefixed = p == "kitsu" || p == "mal" || p == "anilist" || p == "anidb" || p == "tmdb"
        return if (prefixed && parts.size >= 2) "${parts[0]}:${parts[1]}" else parts[0]
    }
}
