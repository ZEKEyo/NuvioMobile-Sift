package com.nuvio.app.features.sift

/** A word the speech recogniser heard, on the media timeline (microseconds). */
data class HeardWord(
    val startUs: Long,
    val endUs: Long,
    val text: String,
    /** Edges were snapped onto the quiet gaps around the word, so little padding is needed. */
    val exactEdges: Boolean = false,
) {
    override fun toString(): String = "$text@${startUs / 1000}-${endUs / 1000}"
}
