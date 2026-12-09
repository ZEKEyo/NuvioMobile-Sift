package com.nuvio.app.features.streams

actual class StreamRegex private constructor(
    private val regex: Regex,
) {
    actual fun containsMatchIn(input: String): Boolean = regex.containsMatchIn(input)

    actual companion object {
        actual fun compileOrNull(pattern: String, ignoreCase: Boolean): StreamRegex? {
            val compiled = runCatching {
                if (ignoreCase) Regex(pattern, RegexOption.IGNORE_CASE) else Regex(pattern)
            }.getOrNull() ?: return null
            return StreamRegex(compiled)
        }
    }
}
