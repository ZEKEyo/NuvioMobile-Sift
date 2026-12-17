package com.nuvio.app.features.audiosync.asr

/**
 * Pure-Kotlin greedy SentencePiece/BPE encoder backed directly by a model's `tokens.txt`
 * vocabulary. Encodes anime character names and jargon (e.g. `"Jiraiya"`, `"Tsunade"`,
 * `"Akatsuki"`, `"Rinnegan"`, `"Chunin"`, `"Genin"`, `"Sensei"`) into valid Parakeet TDT
 * subword pieces separated by `/` for sherpa-onnx `modified_beam_search` per-stream hotwords.
 */
internal class AsrHotwordEncoder(private val vocab: Set<String>) {
    private var lastKey: Int = 0
    private var lastEncoded: String = ""

    fun encode(phrases: Collection<String>, maxPhrases: Int = MAX_HOTWORDS): String {
        if (phrases.isEmpty() || vocab.isEmpty()) return ""
        val key = phrases.hashCode()
        if (key == lastKey && lastEncoded.isNotEmpty()) return lastEncoded
        val out = ArrayList<String>(minOf(phrases.size, maxPhrases))
        val seen = HashSet<String>()
        for (raw in phrases) {
            if (out.size >= maxPhrases) break
            val cleaned = raw.trim()
            if (cleaned.length < 3 || cleaned.length > 32) continue
            if (!seen.add(cleaned.lowercase())) continue
            val encoded = encodePhrase(cleaned) ?: continue
            out.add(encoded)
        }
        val joined = out.joinToString("/")
        lastKey = key
        lastEncoded = joined
        return joined
    }

    internal fun encodePhrase(phrase: String): String? {
        val words = phrase.trim().split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        if (words.isEmpty()) return null
        val pieces = ArrayList<String>(words.size * 4)
        for (word in words) {
            val s = WORD_PREFIX + word
            var i = 0
            while (i < s.length) {
                var matched: String? = null
                val maxEnd = minOf(s.length, i + MAX_PIECE_LEN)
                var j = maxEnd
                while (j > i) {
                    val sub = s.substring(i, j)
                    if (sub in vocab) {
                        matched = sub
                        break
                    }
                    j--
                }
                if (matched == null) return null
                pieces.add(matched)
                i += matched.length
            }
        }
        return if (pieces.isEmpty()) null else pieces.joinToString(" ")
    }

    companion object {
        private const val WORD_PREFIX = "\u2581"
        private const val MAX_PIECE_LEN = 16
        private const val MAX_HOTWORDS = 45
        const val PARAKEET_HOTWORDS_SCORE = 1.25f
        private val WHITESPACE_REGEX = Regex("\\s+")

        fun fromTokensText(contents: String): AsrHotwordEncoder {
            val vocab = HashSet<String>(1280)
            for (line in contents.lineSequence()) {
                val space = line.indexOf(' ')
                if (space > 0) {
                    vocab.add(line.substring(0, space))
                }
            }
            return AsrHotwordEncoder(vocab)
        }
    }
}
