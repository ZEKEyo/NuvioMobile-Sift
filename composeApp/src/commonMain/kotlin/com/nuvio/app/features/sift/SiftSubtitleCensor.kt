package com.nuvio.app.features.sift

/**
 * Censors profanity in full subtitle files (SRT, WebVTT, ASS/SSA) and live mpv subtitle lines,
 * preserving timestamps, ASS headers, and inline styling tags (`<i>...</i>`, `{\i1}`).
 */
object SiftSubtitleCensor {

    /** Censors a full SRT, WebVTT, or ASS/SSA subtitle file body. */
    fun censorFile(content: String, matcher: ProfanityMatcher = ProfanityMatcher.standard()): String {
        if (content.isEmpty()) return content
        val normalized = content.replace("\r\n", "\n").replace('\r', '\n')
        return if (normalized.contains("[Events]", ignoreCase = true) ||
            normalized.trimStart().startsWith("[Script Info]", ignoreCase = true)
        ) {
            censorAss(normalized, matcher)
        } else {
            censorSrtVtt(normalized, matcher)
        }
    }

    /** Censors visible text in a single live mpv subtitle line while preserving `{...}` and `<...>` tags. */
    fun censorLinePreservingTags(line: String, matcher: ProfanityMatcher = ProfanityMatcher.standard()): String {
        if (line.isEmpty()) return line
        if (!line.contains('<') && !line.contains('{')) {
            return matcher.censor(line)
        }
        val out = StringBuilder(line.length)
        var i = 0
        val len = line.length
        while (i < len) {
            val ch = line[i]
            if (ch == '{' || ch == '<') {
                val close = if (ch == '{') '}' else '>'
                val end = line.indexOf(close, startIndex = i + 1)
                if (end > i) {
                    out.append(line, i, end + 1)
                    i = end + 1
                    continue
                }
            }
            val nextTag = nextTagStart(line, i)
            val chunk = line.substring(i, nextTag)
            out.append(matcher.censor(chunk))
            i = nextTag
        }
        return out.toString()
    }

    private fun nextTagStart(text: String, from: Int): Int {
        var idx = from
        val len = text.length
        while (idx < len) {
            val c = text[idx]
            if (c == '{' || c == '<') return idx
            idx++
        }
        return len
    }

    private fun censorSrtVtt(text: String, matcher: ProfanityMatcher): String {
        val lines = text.split('\n')
        val out = StringBuilder(text.length)
        var inCueBody = false
        for (i in lines.indices) {
            if (i > 0) out.append('\n')
            val line = lines[i]
            when {
                line.isBlank() -> {
                    inCueBody = false
                    out.append(line)
                }
                line.contains("-->") -> {
                    inCueBody = true
                    out.append(line)
                }
                inCueBody -> {
                    out.append(censorLinePreservingTags(line, matcher))
                }
                else -> {
                    out.append(line)
                }
            }
        }
        return out.toString()
    }

    private fun censorAss(text: String, matcher: ProfanityMatcher): String {
        val lines = text.split('\n')
        val out = StringBuilder(text.length)
        var inEvents = false
        var textColumnIndex = 9
        for (i in lines.indices) {
            if (i > 0) out.append('\n')
            val line = lines[i]
            val trimmed = line.trim()
            if (trimmed.startsWith("[")) {
                inEvents = trimmed.equals("[Events]", ignoreCase = true)
                out.append(line)
                continue
            }
            if (inEvents && line.startsWith("Format:", ignoreCase = true)) {
                val columns = line.substring(7).split(',').map { it.trim().lowercase() }
                val idx = columns.indexOf("text")
                if (idx >= 0) textColumnIndex = idx
                out.append(line)
                continue
            }
            if (inEvents && line.startsWith("Dialogue:", ignoreCase = true)) {
                val splitPos = nthCommaIndex(line, start = 9, commaCount = textColumnIndex)
                if (splitPos >= 0) {
                    out.append(line, 0, splitPos + 1)
                    out.append(censorLinePreservingTags(line.substring(splitPos + 1), matcher))
                    continue
                }
            }
            out.append(line)
        }
        return out.toString()
    }

    private fun nthCommaIndex(line: String, start: Int, commaCount: Int): Int {
        if (commaCount <= 0) return start - 1
        var seen = 0
        for (i in start until line.length) {
            if (line[i] == ',') {
                seen++
                if (seen == commaCount) return i
            }
        }
        return -1
    }
}
