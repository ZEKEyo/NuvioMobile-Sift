package com.nuvio.app.features.streams

/**
 * Compiled regex matcher for user-supplied stream badge and auto-play patterns.
 * Uses NSRegularExpression (ICU) on iOS so complex lookahead/quantifier patterns do not
 * overflow iOS worker thread stacks in Kotlin/Native's recursive regex engine.
 */
expect class StreamRegex {
    fun containsMatchIn(input: String): Boolean

    companion object {
        fun compileOrNull(pattern: String, ignoreCase: Boolean = false): StreamRegex?
    }
}
