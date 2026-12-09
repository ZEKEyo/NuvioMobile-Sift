package com.nuvio.app.features.streams

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSMakeRange
import platform.Foundation.NSRegularExpression
import platform.Foundation.NSRegularExpressionCaseInsensitive
import platform.Foundation.NSRegularExpressionOptions
import platform.Foundation.firstMatchInString

@OptIn(ExperimentalForeignApi::class)
actual class StreamRegex private constructor(
    private val nativeRegex: NSRegularExpression?,
    private val fallbackRegex: Regex?,
) {
    actual fun containsMatchIn(input: String): Boolean {
        val nsRegex = nativeRegex
        if (nsRegex != null) {
            return nsRegex.firstMatchInString(
                input,
                0uL,
                NSMakeRange(0uL, input.length.toULong()),
            ) != null
        }
        return fallbackRegex?.containsMatchIn(input) == true
    }

    actual companion object {
        actual fun compileOrNull(pattern: String, ignoreCase: Boolean): StreamRegex? {
            val options: NSRegularExpressionOptions =
                if (ignoreCase) NSRegularExpressionCaseInsensitive else 0uL
            val nsRegex = NSRegularExpression.regularExpressionWithPattern(
                pattern,
                options,
                null,
            )
            if (nsRegex != null) {
                return StreamRegex(nativeRegex = nsRegex, fallbackRegex = null)
            }
            val fallback = runCatching {
                if (ignoreCase) Regex(pattern, RegexOption.IGNORE_CASE) else Regex(pattern)
            }.getOrNull() ?: return null
            return StreamRegex(nativeRegex = null, fallbackRegex = fallback)
        }
    }
}
