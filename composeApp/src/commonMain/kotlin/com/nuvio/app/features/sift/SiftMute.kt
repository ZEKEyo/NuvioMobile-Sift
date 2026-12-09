package com.nuvio.app.features.sift

/**
 * Whole-line muting: the audio is muted while the subtitle line on screen has a swear.
 *
 * Works on raw and on already-censored lines, because the matcher also counts masks
 * (****, f**k) as swears. Lines arrive as mpv's sub-text, possibly with ASS tags ({\i1}),
 * HTML tags (<i>) and ASS line breaks (\N), which are removed before matching.
 */
object SiftMute {
    fun shouldMute(line: String, matcher: ProfanityMatcher = ProfanityMatcher.standard()): Boolean {
        if (line.isBlank()) return false
        return matcher.contains(visibleText(line))
    }

    internal fun visibleText(line: String): String {
        val out = StringBuilder(line.length)
        var i = 0
        val len = line.length
        while (i < len) {
            val ch = line[i]
            if (ch == '{' || ch == '<') {
                val end = line.indexOf(if (ch == '{') '}' else '>', startIndex = i + 1)
                if (end > i) {
                    i = end + 1
                    continue
                }
            }
            if (ch == '\\' && i + 1 < len && (line[i + 1] == 'N' || line[i + 1] == 'n' || line[i + 1] == 'h')) {
                out.append(' ')
                i += 2
                continue
            }
            out.append(ch)
            i++
        }
        return out.toString()
    }
}
