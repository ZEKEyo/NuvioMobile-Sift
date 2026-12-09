package com.nuvio.app.features.sift

import kotlin.math.max
import kotlin.math.roundToLong

/**
 * A subtitle line on the media timeline (microseconds), plus a lightweight SRT / VTT / ASS reader.
 * Ported from NuvioTV-Sift's CleanCue.java for Kotlin Multiplatform.
 */
data class CleanCue(
    val startUs: Long,
    val endUs: Long,
    val text: String,
    /** Sift addon marker spans inside this line ([startUs, endUs] pairs), when it came from the addon. */
    val markerSpans: List<LongRange> = emptyList(),
) {
    override fun toString(): String = "${startUs / 1000}-${endUs / 1000} $text"

    companion object {
        private val TIME_PATTERN = Regex(
            """((?:\d+:)?\d{1,2}:\d{2}[.,]\d{1,3})\s*-->\s*((?:\d+:)?\d{1,2}:\d{2}[.,]\d{1,3})""",
        )
        private val TAGS_PATTERN = Regex("""<[^>]*>|\{[^}]*\}""")
        private val BLOCK_SPLIT = Regex("""\n[ \t]*\n""")

        fun parseTimeUs(raw: String): Long {
            val normalized = raw.trim().replace(',', '.')
            val parts = normalized.split(':')
            var seconds = 0.0
            for (part in parts) {
                seconds = seconds * 60.0 + part.toDouble()
            }
            return (seconds * 1_000_000.0).roundToLong()
        }

        fun stripTags(text: String): String =
            TAGS_PATTERN.replace(text, "").replace("\\N", "\n").replace("\\n", "\n")

        /** Parses SRT, WebVTT, or ASS/SSA text. Cues come back sorted with marker splits joined. */
        fun parse(rawText: String?): List<CleanCue> {
            if (rawText.isNullOrEmpty()) return emptyList()
            val text = rawText.replace("\uFEFF", "").replace("\r\n", "\n").replace('\r', '\n')
            val cues = if (text.contains("[Events]") || text.startsWith("[Script Info]")) {
                parseAss(text)
            } else {
                parseSrtVtt(text)
            }
            return joinMarkerSplits(cues.sortedBy { it.startUs })
        }

        private fun parseSrtVtt(text: String): List<CleanCue> {
            val cues = ArrayList<CleanCue>()
            for (block in text.split(BLOCK_SPLIT)) {
                val lines = block.split('\n')
                for (i in lines.indices) {
                    val match = TIME_PATTERN.find(lines[i]) ?: continue
                    val body = buildString {
                        for (j in (i + 1) until lines.size) {
                            if (isNotEmpty()) append('\n')
                            append(lines[j])
                        }
                    }
                    val plain = stripTags(body).trim()
                    if (plain.isNotEmpty() || body.contains(ProfanityMatcher.MUTE_MARK)) {
                        runCatching {
                            cues.add(
                                CleanCue(
                                    startUs = parseTimeUs(match.groupValues[1]),
                                    endUs = parseTimeUs(match.groupValues[2]),
                                    text = plain,
                                ),
                            )
                        }
                    }
                    break
                }
            }
            return cues
        }

        private fun parseAss(text: String): List<CleanCue> {
            val cues = ArrayList<CleanCue>()
            var format: List<String>? = null
            var inEvents = false
            for (line in text.split('\n')) {
                if (line.trim().equals("[Events]", ignoreCase = true)) {
                    inEvents = true
                    continue
                }
                if (!inEvents) continue
                if (line.startsWith("Format:", ignoreCase = true)) {
                    format = line.substring(7).split(',').map { it.trim().lowercase() }
                    continue
                }
                val columns = format ?: continue
                if (!line.startsWith("Dialogue:", ignoreCase = true)) continue
                val parts = line.substring(9).split(',', limit = columns.size)
                val s = columns.indexOf("start")
                val e = columns.indexOf("end")
                val t = columns.indexOf("text")
                if (s < 0 || e < 0 || t < 0 || parts.size <= t) continue
                runCatching {
                    cues.add(
                        CleanCue(
                            startUs = parseTimeUs(parts[s]),
                            endUs = parseTimeUs(parts[e]),
                            text = stripTags(parts[t]).trim(),
                        ),
                    )
                }
            }
            return cues
        }

        /** The Sift addon splits a line around each swear; put pieces back into one cue. */
        fun joinMarkerSplits(cues: List<CleanCue>): List<CleanCue> {
            val out = ArrayList<CleanCue>()
            for (cue in cues) {
                val marked = cue.text.contains(ProfanityMatcher.MUTE_MARK)
                val plain = cue.text.replace(ProfanityMatcher.MUTE_MARK.toString(), "")
                val spans = if (marked) listOf(cue.startUs..cue.endUs) else emptyList()
                val last = out.lastOrNull()
                if (last != null && last.text == plain && cue.startUs - last.endUs <= 20_000L) {
                    out[out.lastIndex] = CleanCue(
                        startUs = last.startUs,
                        endUs = max(last.endUs, cue.endUs),
                        text = plain,
                        markerSpans = last.markerSpans + spans,
                    )
                } else {
                    out.add(CleanCue(cue.startUs, cue.endUs, plain, spans))
                }
            }
            return out
        }
    }
}
