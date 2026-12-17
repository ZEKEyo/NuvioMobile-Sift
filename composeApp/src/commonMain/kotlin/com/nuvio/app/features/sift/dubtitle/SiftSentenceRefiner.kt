package com.nuvio.app.features.sift.dubtitle

import kotlin.math.abs
import kotlin.math.min

/**
 * Lightweight, zero-latency on-device English sanity & grammar post-processor for AI Auto-Dubtitle.
 *
 * 1. **Common-word shield (`isCommonEnglishWord`):** Prevents anime character glossaries (e.g.
 *    "Gon", "Ging", "Silva", "Aunt", "Kite", "Palm", "Wing") from ever overwriting normal English
 *    words heard accurately by Parakeet ("got", "going", "slowly", "amount", "matter", "year").
 * 2. **Contextual "read-back" refiner (`refine`):** Reads each finished cue and fixes high-confidence
 *    ASR grammar/homophone slips ("You're never get" -> "You'll never get", "We're only used" ->
 *    "We've only used", "fainting for the ball" -> "feinting for the ball", "As a master of fact" ->
 *    "As a matter of fact") plus stray mid-sentence capitalization on common words.
 */
internal object SiftSentenceRefiner {

    /**
     * True when [lower] is a standard English word (or obvious inflected form like `-s`, `-ed`,
     * `-ing`, `-er`, `-ly`, contraction) that must NEVER be fuzzy-replaced by a character name.
     */
    fun isCommonEnglishWord(lower: String): Boolean {
        val w = lower.trim { !it.isLetter() && it != '\'' }
        if (w.length <= 2) return true
        if (w in COMMON_WORDS) return true
        // Contractions (e.g. "haven't", "guy's", "that's", "he'll", "don't", "wouldn't")
        val apo = w.indexOf('\'')
        if (apo > 0) {
            val base = w.substring(0, apo)
            val suffix = w.substring(apo + 1)
            if (suffix in CONTRACTION_SUFFIXES && (base.length <= 2 || base in COMMON_WORDS)) return true
        }
        // Simple English morphological inflections
        if (w.length >= 4 && w.endsWith("s") && !w.endsWith("ss")) {
            val stem = w.dropLast(1)
            if (stem in COMMON_WORDS) return true
            if (w.endsWith("es") && w.length >= 5 && w.dropLast(2) in COMMON_WORDS) return true
            if (w.endsWith("ies") && w.length >= 5 && (w.dropLast(3) + "y") in COMMON_WORDS) return true
        }
        if (w.length >= 5 && w.endsWith("ed")) {
            val d2 = w.dropLast(2)
            val d1 = w.dropLast(1)
            if (d2 in COMMON_WORDS || d1 in COMMON_WORDS) return true
            if (d2.length >= 3 && d2.last() == d2[d2.length - 2] && d2.dropLast(1) in COMMON_WORDS) return true
        }
        if (w.length >= 5 && w.endsWith("ing")) {
            val stem = w.dropLast(3)
            if (stem in COMMON_WORDS || (stem + "e") in COMMON_WORDS) return true
            if (stem.length >= 3 && stem.last() == stem[stem.length - 2] && stem.dropLast(1) in COMMON_WORDS) return true
        }
        if (w.length >= 5 && w.endsWith("er")) {
            val stem = w.dropLast(2)
            if (stem in COMMON_WORDS || (stem + "e") in COMMON_WORDS) return true
        }
        if (w.length >= 5 && w.endsWith("ly")) {
            val stem = w.dropLast(2)
            if (stem in COMMON_WORDS || (stem + "e") in COMMON_WORDS) return true
            if (w.endsWith("ily") && (w.dropLast(3) + "y") in COMMON_WORDS) return true
        }
        if (w.length >= 6 && w.endsWith("ness")) {
            val stem = w.dropLast(4)
            if (stem in COMMON_WORDS || (stem + "e") in COMMON_WORDS) return true
            if (w.endsWith("iness") && (w.dropLast(5) + "y") in COMMON_WORDS) return true
        }
        if (w.length >= 6 && w.endsWith("ment")) {
            val stem = w.dropLast(4)
            if (stem in COMMON_WORDS || (stem + "e") in COMMON_WORDS) return true
        }
        if (w.length >= 6 && (w.endsWith("ful") || w.endsWith("est"))) {
            val stem = w.dropLast(3)
            if (stem in COMMON_WORDS || (stem + "e") in COMMON_WORDS) return true
            if (w.endsWith("iest") && (w.dropLast(4) + "y") in COMMON_WORDS) return true
        }
        if (w.length >= 7 && (w.endsWith("less") || w.endsWith("able") || w.endsWith("ible"))) {
            val stem = w.dropLast(4)
            if (stem in COMMON_WORDS || (stem + "e") in COMMON_WORDS) return true
        }
        return false
    }

    /**
     * Reads back a finalized English cue and repairs clear grammar/homophone slips, contextual
     * idioms, and stray mid-sentence capitalizations without altering genuine anime names.
     */
    fun refine(
        sentence: String,
        allowedProperNounsLower: Set<String> = emptySet(),
        nearbyRefWords: Set<String> = emptySet(),
        episodeJargon: Set<String> = emptySet(),
        recentCueWords: List<String> = emptyList(),
    ): String {
        if (sentence.isBlank()) return sentence
        var out = sentence

        // 1) Contextual idiom, anime jargon ("Sensei" / "Chunin" / "Genin"), & homophone repairs.
        out = MASTER_OF_FACT_REGEX.replace(out) { m ->
            preserveLeadCase(m.value, "as a matter of fact")
        }
        out = KEEP_AT_THE_FOR_REGEX.replace(out) { m ->
            preserveLeadCase(m.value, "keep at it for")
        }
        out = ENTIRE_YEAH_REGEX.replace(out) { m ->
            preserveLeadCase(m.value, "an entire year")
        }
        out = PRETTY_CLICK_REGEX.replace(out) { m ->
            preserveLeadCase(m.value, "pretty slick about")
        }
        out = GOOD_AYE_REGEX.replace(out) { m ->
            preserveLeadCase(m.value, "good eye")
        }
        out = SUPER_BOWL_HAIRCUT_REGEX.replace(out) { m ->
            preserveLeadCase(m.value, "super bowl haircut")
        }
        out = PUSHIER_EYEBROWS_REGEX.replace(out) { m ->
            preserveLeadCase(m.value, if (m.value.endsWith("s", ignoreCase = true)) "bushier eyebrows" else "bushier eyebrow")
        }
        out = WHAT_YOURE_DOING_REGEX.replace(out) { m ->
            preserveLeadCase(m.value, "what are you doing")
        }
        if ("lee" in allowedProperNounsLower || "lee" in nearbyRefWords) {
            out = HIGHLY_LEE_REGEX.replace(out) { m ->
                "Hi, Lee${m.groupValues[1]}"
            }
        }
        out = AUNT_OF_REGEX.replace(out) { m ->
            val adj = m.groupValues[1]
            "$adj amount of"
        }
        if (COMBAT_CONTEXT_REGEX.containsMatchIn(out)) {
            out = FAINTING_REGEX.replace(out) { m ->
                preserveLeadCase(m.value, "feinting")
            }
        }

        // Anime honorific & show jargon repairs (gated on the show/episode actually using these terms).
        val hasSenseiContext = "sensei" in episodeJargon ||
            "sensei" in nearbyRefWords ||
            "sensei" in allowedProperNounsLower ||
            out.contains("sensei", ignoreCase = true)
        if (hasSenseiContext) {
            out = GAISENSEI_REGEX.replace(out, "Gai Sensei")
            out = GUYS_AND_SAFE_REGEX.replace(out) { m -> preserveLeadCase(m.value, "Guy Sensei") }
            out = ISENSE_REGEX.replace(out) { m -> preserveLeadCase(m.value, "his sensei") }
            out = SINCE_I_END_REGEX.replace(out) { m ->
                val prefix = m.groupValues[1]
                "${prefix}Sensei"
            }
            if ("sensei" in nearbyRefWords) {
                out = SO_I_SAID_END_REGEX.replace(out) { m ->
                    preserveLeadCase(m.value, "Sensei") + m.groupValues[1]
                }
            }
        }
        if ("chunin" in episodeJargon || "chunin" in nearbyRefWords || "chunin" in allowedProperNounsLower) {
            out = TUNING_EXAMS_REGEX.replace(out) { m ->
                val plural = m.groupValues[1]
                "Chunin exam$plural"
            }
        }
        if ("genin" in episodeJargon || "genin" in nearbyRefWords || "genin" in allowedProperNounsLower) {
            out = GUINEA_IN_REGEX.replace(out, "Genin")
        }

        // Collapse accidental unpunctuated stutter duplicates ("rule rule", "the the"),
        // contraction stutters ("That that's" -> "That's"), and lowercase 5+ letter noun/verb
        // comma stutters ("officer, officer"), while preserving natural speech ("Now, now",
        // "There, there", "Well, well, well", "Sasuke, Sasuke").
        out = CONTRACTION_STUTTER_REGEX.replace(out) { m ->
            val base = m.groupValues[1]
            val suffix = m.groupValues[2]
            preserveLeadCase(m.value, "${base.lowercase()}'${suffix.lowercase()}")
        }
        out = DUPLICATE_WORD_REGEX.replace(out) { m ->
            val word = m.groupValues[1]
            val lower = word.lowercase()
            if (lower in ALLOWED_DUPLICATE_WORDS || lower in allowedProperNounsLower) m.value else word
        }
        out = COMMA_NOUN_STUTTER_REGEX.replace(out) { m ->
            val word = m.groupValues[1]
            if (word in ALLOWED_DUPLICATE_WORDS || word in allowedProperNounsLower) m.value else word
        }

        // 2) Syntactic grammar self-check: "You're never <baseVerb>" -> "You'll never <baseVerb>"
        //    and "We're only used <det>" -> "We've only used <det>".
        out = YOURE_NEVER_VERB_REGEX.replace(out) { m ->
            val subj = m.groupValues[1]
            val verb = m.groupValues[2]
            if (verb.lowercase() in BASE_VERBS_AFTER_WILL_NEVER) {
                val fixedSubj = when (subj.lowercase()) {
                    "you're" -> if (subj[0].isUpperCase()) "You'll" else "you'll"
                    "we're" -> if (subj[0].isUpperCase()) "We'll" else "we'll"
                    "they're" -> if (subj[0].isUpperCase()) "They'll" else "they'll"
                    else -> subj
                }
                "$fixedSubj never $verb"
            } else {
                m.value
            }
        }
        out = WERE_ONLY_USED_REGEX.replace(out) { m ->
            val subj = m.groupValues[1]
            val rest = m.groupValues[2]
            val fixedSubj = when (subj.lowercase()) {
                "we're" -> if (subj[0].isUpperCase()) "We've" else "we've"
                "you're" -> if (subj[0].isUpperCase()) "You've" else "you've"
                "they're" -> if (subj[0].isUpperCase()) "They've" else "they've"
                else -> subj
            }
            "$fixedSubj only used $rest"
        }

        // 3) Token-level pass: fix stray mid-sentence capitalization on common words
        //    (e.g. "just Now" -> "just now", "old Man" -> "old man", "where Are" -> "where are")
        //    and optionally repair a single non-common ASR near-miss against nearby reference cues.
        val rawTokens = out.split(' ')
        if (rawTokens.isEmpty()) return out
        val fixed = ArrayList<String>(rawTokens.size)
        var afterSentenceEnd = true
        for (idx in rawTokens.indices) {
            var tok = rawTokens[idx]
            if (tok.isEmpty()) continue
            val leadPunct = tok.takeWhile { !it.isLetterOrDigit() }
            val trailPunct = tok.takeLastWhile { !it.isLetterOrDigit() }
            val core = if (leadPunct.length + trailPunct.length < tok.length) {
                tok.substring(leadPunct.length, tok.length - trailPunct.length)
            } else {
                ""
            }
            if (core.isNotEmpty()) {
                val lower = core.lowercase()
                val isTitle = lower in HONORIFICS
                val isFirstPerson = lower == "i" || lower.startsWith("i'")
                val isAllCapsAcronym = core.length in 2..4 && core.all { it.isUpperCase() } && lower !in COMMON_WORDS
                var nextCore = core

                // Reference-assisted single-word repair:
                // 1) Unknown/non-common near-miss against nearby reference words, OR
                // 2) Common-word phonetic slip (e.g. "pushier" -> "bushier") when a distinctive
                //    nearby reference word is 1 edit away and shares the same ending.
                if (nearbyRefWords.isNotEmpty() && lower.length >= 4 && lower !in nearbyRefWords && lower !in allowedProperNounsLower) {
                    val refMatch = if (!isCommonEnglishWord(lower)) {
                        findCloseReferenceWord(lower, nearbyRefWords, requireNonCommonCand = false)
                    } else if (lower.length >= 6) {
                        findCloseReferenceWord(lower, nearbyRefWords, requireNonCommonCand = true)
                    } else {
                        null
                    }
                    if (refMatch != null) {
                        nextCore = if (core[0].isUpperCase()) {
                            refMatch.replaceFirstChar { it.uppercaseChar() }
                        } else {
                            refMatch
                        }
                    }
                }

                // Strip stray mid-sentence capitalization on common English words (never proper nouns).
                if (
                    !afterSentenceEnd &&
                    !isFirstPerson &&
                    !isTitle &&
                    !isAllCapsAcronym &&
                    nextCore[0].isUpperCase() &&
                    nextCore.drop(1).all { !it.isLetter() || it.isLowerCase() } &&
                    isCommonEnglishWord(nextCore.lowercase()) &&
                    nextCore.lowercase() !in allowedProperNounsLower &&
                    nextCore.lowercase() !in ALWAYS_CAPITALIZED_WORDS
                ) {
                    // Keep capitalized only if immediately preceded by an honorific ("Mr. Master").
                    val prevLower = fixed.lastOrNull()?.trimEnd('.', ',', '!', '?')?.lowercase()
                    if (prevLower !in HONORIFICS) {
                        nextCore = nextCore.lowercase()
                    }
                }
                tok = leadPunct + nextCore + trailPunct
            }
            fixed.add(tok)
            val endsSentence = tok.endsWith('.') && tok.trimEnd('.').lowercase() !in HONORIFICS
            afterSentenceEnd = endsSentence || tok.endsWith('?') || tok.endsWith('!') || tok.endsWith('…') || tok == "-"
        }
        // 4) Contextual recent-cue echo repair (e.g. previous line said "lab rats", next line heard "Lap rats.").
        if (recentCueWords.size >= 2 && fixed.size >= 2) {
            for (idx in 0 until fixed.size - 1) {
                val t0 = fixed[idx]
                val t1 = fixed[idx + 1]
                val lead0 = t0.takeWhile { !it.isLetterOrDigit() }
                val trail0 = t0.takeLastWhile { !it.isLetterOrDigit() }
                val core0 = if (lead0.length + trail0.length < t0.length) t0.substring(lead0.length, t0.length - trail0.length) else ""
                val core1Lower = t1.trim { !it.isLetterOrDigit() && it != '\'' }.lowercase()
                val core0Lower = core0.lowercase()
                if (core0Lower.length < 3 || core1Lower.length < 3 || core0Lower in allowedProperNounsLower) continue
                for (r in 0 until recentCueWords.size - 1) {
                    if (recentCueWords[r + 1] == core1Lower) {
                        val target = recentCueWords[r]
                        if (
                            target.length >= 3 &&
                            target != core0Lower &&
                            target[0] == core0Lower[0] &&
                            editDistance(core0Lower, target, 2) == 1
                        ) {
                            val replacement = if (core0[0].isUpperCase()) {
                                target.replaceFirstChar { it.uppercaseChar() }
                            } else {
                                target
                            }
                            fixed[idx] = lead0 + replacement + trail0
                            break
                        }
                    }
                }
            }
        }
        return fixed.joinToString(" ")
    }

    private fun findCloseReferenceWord(
        lower: String,
        nearbyRefWords: Set<String>,
        requireNonCommonCand: Boolean,
    ): String? {
        var best: String? = null
        var bestDist = 2
        for (cand in nearbyRefWords) {
            if (cand.length < 4 || abs(cand.length - lower.length) > 1) continue
            if (requireNonCommonCand) {
                if (isCommonEnglishWord(cand)) continue
                val sameStart = cand[0] == lower[0]
                val sameTail = cand.length >= 5 && lower.length >= 5 && cand.takeLast(4) == lower.takeLast(4)
                if (!sameStart && !sameTail) continue
            } else if (cand[0] != lower[0]) {
                continue
            }
            val d = editDistance(lower, cand, bestDist)
            if (d < bestDist) {
                bestDist = d
                best = cand
            }
        }
        return best
    }

    private fun editDistance(a: String, b: String, cap: Int): Int {
        val m = a.length
        val n = b.length
        if (abs(m - n) >= cap) return cap
        var prev = IntArray(n + 1) { it }
        var curr = IntArray(n + 1)
        for (i in 1..m) {
            curr[0] = i
            var rowMin = i
            val ca = a[i - 1]
            for (j in 1..n) {
                val cost = if (ca == b[j - 1]) 0 else 1
                val v = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
                curr[j] = v
                if (v < rowMin) rowMin = v
            }
            if (rowMin >= cap) return cap
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[n]
    }

    private fun preserveLeadCase(original: String, replacement: String): String =
        if (original.firstOrNull()?.isUpperCase() == true) {
            replacement.replaceFirstChar { it.uppercaseChar() }
        } else {
            replacement
        }

    private val MASTER_OF_FACT_REGEX = Regex("\\bas a master of fact\\b", RegexOption.IGNORE_CASE)
    private val KEEP_AT_THE_FOR_REGEX = Regex("\\bkeep at the for\\b", RegexOption.IGNORE_CASE)
    private val ENTIRE_YEAH_REGEX = Regex("\\ban entire yeah\\b", RegexOption.IGNORE_CASE)
    private val PRETTY_CLICK_REGEX = Regex("\\bpretty click about\\b", RegexOption.IGNORE_CASE)
    private val GOOD_AYE_REGEX = Regex("\\bgood aye\\b", RegexOption.IGNORE_CASE)
    private val SUPER_BOWL_HAIRCUT_REGEX = Regex("\\bsuper bowl haircut\\b", RegexOption.IGNORE_CASE)
    private val PUSHIER_EYEBROWS_REGEX = Regex("\\bpushier eyebrows?\\b", RegexOption.IGNORE_CASE)
    private val WHAT_YOURE_DOING_REGEX = Regex("\\bwhat you're doing\\b", RegexOption.IGNORE_CASE)
    private val HIGHLY_LEE_REGEX = Regex("^highly([!?.…]*)$", RegexOption.IGNORE_CASE)
    private val GAISENSEI_REGEX = Regex("\\bgaisensei\\b", RegexOption.IGNORE_CASE)
    private val GUYS_AND_SAFE_REGEX = Regex("\\bguys? (?:and safe|sense)\\b", RegexOption.IGNORE_CASE)
    private val ISENSE_REGEX = Regex("\\bisense\\b", RegexOption.IGNORE_CASE)
    private val SINCE_I_END_REGEX = Regex("\\b(sir,\\s*|sorry,\\s*|forgive me,\\s*|excuse me,\\s*|hey,\\s*|uh\\s+|oh,?\\s+|all the\\s+)since (?:i|it'?s)(?=[.?!,\\s]*$)", RegexOption.IGNORE_CASE)
    private val SO_I_SAID_END_REGEX = Regex("^so i said([?!.…]*)$", RegexOption.IGNORE_CASE)
    private val TUNING_EXAMS_REGEX = Regex("\\btuning exam(s?)\\b", RegexOption.IGNORE_CASE)
    private val GUINEA_IN_REGEX = Regex("\\bguinea in\\b", RegexOption.IGNORE_CASE)
    private val CONTRACTION_STUTTER_REGEX = Regex("\\b(that|it|he|she|we|they|you|i)\\s+\\1'(s|m|re|ll|ve|d)\\b", RegexOption.IGNORE_CASE)
    private val DUPLICATE_WORD_REGEX = Regex("\\b([a-zA-Z]{2,})\\s+\\1\\b(?!['’])", RegexOption.IGNORE_CASE)
    private val COMMA_NOUN_STUTTER_REGEX = Regex("\\b([a-z]{5,}),\\s+\\1\\b(?!['’])")
    private val ALLOWED_DUPLICATE_WORDS = setOf(
        "ha", "no", "wait", "hey", "go", "yes", "oh", "yeah", "stop", "run", "very", "really", "that", "had",
        "now", "there", "well", "bye", "okay", "sorry", "please", "come", "hurry", "fine", "right", "so", "far", "many",
    )
    private val AUNT_OF_REGEX = Regex("\\b(incredible|huge|large|small|great|vast|certain|fair|good|tiny|massive|tremendous|enormous|right|same|whole|total) aunt of\\b", RegexOption.IGNORE_CASE)
    private val COMBAT_CONTEXT_REGEX = Regex("\\b(ball|stomach|attack|punch|kick|guard|dodge|block|left|right|head|body|feint|sword|blade)\\b", RegexOption.IGNORE_CASE)
    private val FAINTING_REGEX = Regex("\\bfainting\\b", RegexOption.IGNORE_CASE)
    private val YOURE_NEVER_VERB_REGEX = Regex("\\b(you're|we're|they're) never ([a-z]+)\\b", RegexOption.IGNORE_CASE)
    private val WERE_ONLY_USED_REGEX = Regex("\\b(we're|you're|they're) only used (half|part|one|two|some|that|this|the|a|an)\\b", RegexOption.IGNORE_CASE)

    private val HONORIFICS = setOf("mr", "mrs", "ms", "dr", "prof", "sir", "lord", "lady", "captain", "sensei", "master")
    private val ALWAYS_CAPITALIZED_WORDS = setOf(
        "i", "monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday",
        "january", "february", "march", "april", "june", "july", "august", "september",
        "october", "november", "december", "god", "jesus", "christmas", "english", "japanese",
        "earth", "america", "japan", "tokyo", "ok",
    )
    private val CONTRACTION_SUFFIXES = setOf("s", "t", "re", "ve", "ll", "d", "m")
    private val BASE_VERBS_AFTER_WILL_NEVER = setOf(
        "get", "make", "beat", "win", "catch", "find", "reach", "see", "know", "stop",
        "leave", "escape", "survive", "understand", "believe", "forget", "forgive",
        "lose", "give", "take", "let", "have", "pass", "fail", "learn", "change", "hear",
    )

    // High-frequency spoken English vocabulary (~950 roots + inflections via isCommonEnglishWord)
    // to shield normal words from being overwritten by anime character names.
    private val COMMON_WORDS: Set<String> = (
        "the and for are but not you all can had her was one our out day get has him his how man new now old " +
            "see two way who boy did its let put say she too use dad mom guy kid god yes yea yeah nah nope " +
            "got going gonna wanna gotta kinda sorta outta bout cause cuz till til aint cant dont wont didnt " +
            "doesnt isnt arent wasnt werent wouldnt couldnt shouldnt havent hasnt hadnt youre were theyre " +
            "weve youve theyve thats whats whos wheres whens whys hows theres heres lets hes shes " +
            "about above across act action actually add afraid after again against age ago agree ahead air " +
            "alive all almost alone along already alright also always amazing amount and angry animal another " +
            "answer any anybody anymore anyone anything anyway anywhere apart appear area arm army around " +
            "arrive art ask asleep attack attention aunt avoid awake away awesome awful back bad bag balance " +
            "ball band bank bare barely base basic battle bear beat beautiful became because become bed been " +
            "before began begin behind being believe belong below beneath beside besides best bet better " +
            "between beyond big bill bird bit bite black blade blame blank blast bleed blind block blood blow " +
            "blue board boat body bone book boost boot border bore born boss both bother bottle bottom bought " +
            "bound box boy bowl brain branch brave break breath breathe bridge brief bright bring broad broke " +
            "broken brother brought brown brush buddy budget build built bunch burn burst bury bus bush bushy " +
            "business busy buy buyer cabin cage cake call calm came camp can cancel cancer candy cap capable " +
            "captain capture car card care careful careless carry case cash cast cat catch caught cause cave " +
            "cease ceiling center central century certain chain chair challenge champion chance change channel " +
            "chaos chapter character charge charm chase cheap cheat check cheek cheer cheese chest chicken " +
            "chief child children chill chin chip choice choose chose chosen church circle city claim clap " +
            "class classic clean clear clearly clerk clever click cliff climb cling clock close closely closer " +
            "closest cloth clothes cloud clown club clue clueless coach coast coat code coffee coin cold " +
            "collapse collar collect college color column comb combat come comfort command comment common " +
            "company compare compete complain complete completely complex concentrate concern condition conduct " +
            "confess confidence confident confirm confuse connect connection conscious consider consist constant " +
            "contact contain content contest continue control convenient conversation convince cook cool copy " +
            "core corner correct cost cotton couch could council count counter country couple courage course " +
            "court cousin cover cow coward crack craft crash crawl crazy create creature credit creep crew " +
            "crime criminal crisis crisp critic crop cross crowd crown crucial cruel crush cry crystal cube " +
            "culture cup cure curious curl current curse curtain curve custom cut cute cycle daily damage " +
            "damn dance danger dangerous dare dark darkness darling dash data date daughter dawn day dead " +
            "deaf deal dealer dear death debate debt decade decide decision deck declare decline decorate " +
            "decrease deep deeply defeat defend defense define definitely degree delay delete delicate delight " +
            "deliver demand demon deny depart depend dependent deposit depress depth deputy derive describe " +
            "desert deserve design desire desk desperate despite destroy destruction detail detect determine " +
            "develop device devil devote diamond diary dice die diet differ difference different difficult " +
            "difficulty dig digital dignity dim dimension dinner dip direct direction directly director dirt " +
            "dirty disable disagree disappear disappoint disaster disc discipline discover discovery discuss " +
            "disease dish disk dismiss display distance distant distinct distract distribute district disturb " +
            "dive divide divine division divorce dizzy dock doctor document dodge dog doll dollar domain " +
            "domestic dominant dominate donate done donkey doom door dose double doubt down dozen draft drag " +
            "dragon drain drama dramatic draw drawer dread dream dress drift drill drink drip drive driver " +
            "drop drown drug drum drunk dry duck dude due dull dumb dump dune during dust duty dwarf dwell " +
            "dye dying each eager eagle ear early earn earth ease easily east eastern easy eat echo edge edit " +
            "educate education effect effective effort egg eight either elbow elder elect electric elegant " +
            "element elephant elevate eleven eliminate elite else elsewhere email embarrass embrace emerge " +
            "emergency emotion emphasis empire employ employee empty enable encounter encourage end endless " +
            "endure enemy energy enforce engage engine engineer enhance enjoy enormous enough ensure enter " +
            "entertain enthusiasm entire entirely entitle entrance entry envelope envy episode equal equip " +
            "era erase erect error escape especially essay essence essential establish estate estimate eternal " +
            "even evening event eventually ever every everybody everyday everyone everything everywhere evidence " +
            "evil exact exactly exam examine example exceed excellent except exception exchange excite excited " +
            "exciting exclude excuse execute exercise exhaust exhibit exist existence exit expand expect " +
            "expense expensive experience experiment expert explain explode exploit explore explosion expose " +
            "express extend extent external extra extraordinary extreme eye eyebrow face facility fact factor " +
            "factory fade fail failure faint fair fairly faith fake fall false fame familiar family famous " +
            "fan fancy fang fantastic fantasy far fare farm farmer farther fashion fast fasten fat fatal fate " +
            "father fault favor favorite fear feast feather feature federal fee feed feel feeling feet fell " +
            "fellow female fence festival fetch fever few fiber fiction field fierce fifteen fifth fifty fight " +
            "fighter figure file fill film filter final finally finance find fine finger finish fire firm " +
            "first fish fist fit five fix flag flame flash flat flavor flaw flee fleet flesh flexible flight " +
            "fling flip float flock flood floor flour flow flower flu fluid flush flute fly foam focus fog " +
            "fold folk follow fond food fool foolish foot football forbid force forecast foreign forest " +
            "forever forget forgive fork form formal format former formula fort forth fortune forty forward " +
            "fossil foster fought foul found foundation fountain four fourth fox fraction fragile frame " +
            "frank free freedom freeze freight frequent fresh friction friday friend friendly friendship " +
            "frighten frog from front frost frown froze frozen fruit frustrate fry fuel fulfill full fully " +
            "fun function fund fundamental funeral funny fur furious furnace furnish furniture further fury " +
            "fuse fuss future gain galaxy gallery gamble game gang gap garage garbage garden garlic gas gasp " +
            "gate gather gauge gave gay gaze gear gem gender general generally generate generous genius " +
            "gentle gentleman genuine gesture get ghost giant gift giggle girl give given glad glance glare " +
            "glass gleam glide glimpse glitter globe gloom glory glove glow glue goal goat god gold golden " +
            "golf gone good goodbye goods goose gorgeous gossip got govern government grab grace grade " +
            "gradual grain grand grandfather grandmother grant grape graph grasp grass grateful grave gravel " +
            "gravity gray graze grease great greatly greed greedy green greet grief grill grim grin grind " +
            "grip groan grocery groom groove gross ground group grow growl growth grudge guarantee guard " +
            "guess guest guide guild guilt guilty guitar gulf gum gun gut guy gym habit hack hail hair half " +
            "hall halt hammer hand handful handle handsome hang happen happily happy harbor hard hardly " +
            "harm harmony harness harsh harvest haste hat hatch hate haul haunt have haven hawk hay hazard " +
            "head headache heal health healthy heap hear heard heart heat heaven heavy hedge heel height " +
            "heir held helicopter hell hello helmet help helpful helpless hence her herb herd here hero " +
            "heroic hesitate hey hidden hide high highway hike hill him himself hint hip hire his history " +
            "hit hive hobby hockey hold hole holiday hollow holy home honest honey honor hood hook hoop hop " +
            "hope hopeful hopeless horizon horn horrible horror horse hose hospital host hostage hostile " +
            "hot hotel hound hour house hover how however howl hub hug huggy huge huh human humble humor hundred " +
            "hung hunger hungry hunt hunter hurl hurry hurt husband hush hut hybrid ice icon idea ideal " +
            "identical identify identity idle idol ignore ill illegal illness illusion illustrate image " +
            "imagine imitate immediate immediately immense immune impact impair impatient imply import " +
            "important impose impossible impress impression impressive improve impulse inch incident include " +
            "income increase incredible indeed independent index indicate individual indoor induce industry " +
            "inevitable infant infect infer infinite inflame inflate influence inform information ingredient " +
            "inhabit inhale inherit initial inject injure injury ink inn inner innocent input inquire insect " +
            "insert inside insight insist inspect inspire install instance instant instead instinct institute " +
            "instruct instrument insult insurance intact integrate intellect intelligence intelligent intend " +
            "intense intent interact interest interfere interior internal international internet interpret " +
            "interrupt interval interview intimate into introduce invade invalid invent invest investigate " +
            "invite involve inward iron irony island isolate issue item itself ivory jab jacket jade jail " +
            "jam jar jaw jazz jealous jeans jeep jelly jerk jersey jest jet jewel job join joint joke jolly " +
            "journal journey joy judge judgment juice juicy jump junction jungle junior junk jury just " +
            "justice justify keen keep keeper kept kernel kettle key keyboard kick kid kidnap kidney kill " +
            "killer kin kind kindly kindness king kingdom kiss kit kitchen kite kitten knee kneel knew knife " +
            "knight knit knob knock knot know knowledge known label labor lace lack lad ladder lady lag laid " +
            "lake lamb lame lamp lance land lane language lantern lap lapse large largely laser lash last " +
            "late lately later latest latter laugh launch laundry lava law lawn lawsuit lawyer lay layer lazy " +
            "lead leader leaf league leak lean leap learn least leather leave lecture led ledge left leg " +
            "legacy legal legend leisure lemon lend length lens less lesson lest let letter level lever " +
            "liable liar liberal liberty library license lick lid lie life lift light lightning like likely " +
            "limb lime limit limp line linear linen linger link lion lip liquid list listen lit literal " +
            "literary literature little live lively liver living load loaf loan lobby local locate location " +
            "lock lodge loft log logic logical lone lonely long longer look loop loose loot lord lose loser " +
            "loss lost lot loud lounge love lovely lover low lower loyal luck lucky luggage lukewarm lumber " +
            "lump lunar lunch lung lure lurk lush lust luxury lying machine mad madam made magic magical " +
            "magnet magnificent maid mail main mainly maintain major majority make maker male mall mama " +
            "mammal man manage manager manly manner mansion manual many map maple marble march margin marine mark " +
            "market marriage marry marsh martial mask mass massive master mat match mate material math " +
            "matter mature maximum may maybe mayor maze meadow meal mean meaning meant meanwhile measure " +
            "meat mechanic medal media medical medicine medium meet meeting melt member memory men menace " +
            "mend mental mention menu merchant mercy mere merely merge merit merry mesh mess message metal " +
            "meter method metric middle midnight might mighty mild mile military milk mill million mimic " +
            "mind mine mineral mingle mini minimum minor minority minus minute miracle mirror misery miss " +
            "missile mission mist mistake mister mix mixture moan mob mobile mock mode model moderate modern " +
            "modest modify module moist mold molecule mom moment monday money monitor monkey monster month " +
            "mood moon mop moral more moreover morning mortal mosaic mosquito most mostly motel mother " +
            "motion motive motor motto mound mount mountain mourn mouse mouth move movement movie much mud " +
            "muffin mug multiple multiply mumble murder murmur muscle museum mushroom music musical must " +
            "mustard mute mutter mutual muzzle myself mystery mystic myth nag nail naive naked name nap " +
            "narrow nasty nation national native natural nature naughty naval navigate navy near nearby " +
            "nearly neat necessary neck need needle negative neglect negotiate neighbor neither nephew " +
            "nerve nervous nest net network neutral never nevertheless new newly news next nice nick niece " +
            "night nightmare nine nineteen ninety ninja ninth nitrogen no noble nobody nod noise noisy none noodle " +
            "noon nor norm normal north northern nose not notable note nothing notice notify notion noun " +
            "novel now nowhere nuclear nude nuisance numb number numerous nurse nut oak oar oath obey object " +
            "oblige obscure observe obsession obstacle obtain obvious occasion occupy occur ocean odd odor " +
            "off offend offense offer office officer official often oh oil okay old olive olympic omit once " +
            "one onion online only onto onward ooze open opera operate opinion opponent opportunity oppose " +
            "opposite opt optical option oral orange orbit orchard order ordinary organ organic organism " +
            "organize orient origin original ornament orphan other otherwise ought ounce our ourselves out " +
            "outcome outdoor outer outfit outing outlet outline outlook output outrage outside oval oven " +
            "over overall overcome overflow overhead overlap overlook overnight oversee overtake overwhelm " +
            "owe owl own owner ox oxygen oyster pace pack package packet pact pad paddle page paid pail pain " +
            "painful paint pair palace pale palm pan panel panic pant paper parade parcel pardon parent park " +
            "parliament parrot part partial particle particular partly partner party pass passage passenger " +
            "passion passive past paste pat patch patent path patience patient patrol patron pattern pause " +
            "pave paw pay payment peace peaceful peach peak peanut pear pearl peasant pebble peculiar pedal " +
            "peek peel peep peer peg penalty pencil pending penetrate penguin penny people pepper per " +
            "perceive percent perception perch perfect perform perhaps peril period perish permanent permit " +
            "persist person personal persuade pest pet petal petition petrol petty phantom phase phenomenon " +
            "philosophy phone photo phrase physical piano pick pickle picnic picture pie piece pierce pig " +
            "pigeon pile pill pillar pillow pilot pin pinch pine pink pint pioneer pipe pirate piss pit " +
            "pitch pity pivot pizza place plague plain plan plane planet plank plant plastic plate platform " +
            "play player playmate plaza plea plead pleasant please pleasure pledge plenty plight plot plow " +
            "pluck plug plum plumb plump plunge plural plus plush pocket pod poem poet poetry point pointless " +
            "poise poison poke polar pole police policy polish polite politics poll pollute polo pond ponder " +
            "pony pool poor pop pope popular population porch pore pork port portable portal portion portrait " +
            "pose position positive possess possible post poster pot potato potential potion pottery pouch " +
            "poultry pounce pound pour pout powder power powerful practical practice praise prank pray prayer " +
            "preach precede precious precise predict prefer pregnant prejudice preliminary premier premise " +
            "premium prepare prescribe presence present preserve preside press pressure presume pretend " +
            "pretty prevail prevent previous prey price pride priest primary prime primitive prince princess " +
            "principal principle print prior prison prisoner privacy private privilege prize pro probable " +
            "probably probe problem proceed process proclaim produce product profession professor profile " +
            "profit profound program progress project prolong prominent promise promote prompt prone proof " +
            "prop proper properly property prophet proportion propose prospect protect protein protest proud " +
            "prove provide province provision provoke prowl prune pry psalm pub public publish puck pudding " +
            "puddle puff pull pulp pulse pump pumpkin punch punctual punish pupil puppet puppy purchase pure " +
            "purge purple purpose purse pursue push put puzzle pyramid qualify quality quantity quarrel " +
            "quarter quartz queen queer quench query quest question queue quick quickly quiet quietly quilt " +
            "quit quite quiver quiz quota quote rabbit race rack radar radial radio radish radius raffle " +
            "raft rag rage raid rail rain rainbow raise rake rally ram ramble ramp ranch random range rank " +
            "ransom rant rap rapid rare rarely rash rat rate rather ratio ration rattle rave raven raw ray " +
            "razor reach react reaction read reader readily ready real realize really realm reap rear reason " +
            "rebel rebound recall receipt receive recent recently reception recipe reckon recognize recommend " +
            "record recover recruit red reduce reed reef reel refer reference reflect reform refresh refuge " +
            "refund refuse regain regard regime region register regret regular regulate reign reinforce " +
            "reject rejoice relate relation relative relax release relevant reliable relief relieve religion " +
            "relish reluctant rely remain remark remedy remember remind remnant remote remove render renew " +
            "rent repair repeat repel repent replace reply report represent reproduce republic request " +
            "require rescue research resemble resent reserve reside resident resign resist resolve resort " +
            "resource respect respond response rest restaurant restore restrain restrict result resume " +
            "retail retain retire retreat return reveal revenge revenue reverse review revise revive revolt " +
            "reward rhythm rib ribbon rice rich rid riddle ride ridge rifle rift rig right rigid rim ring " +
            "rinse riot rip ripe ripple rise risk ritual rival river road roam roar roast rob robe robot " +
            "robust rock rocket rod rode rogue role roll roman romance roof rook room root rope rose rot " +
            "rotate rotten rough round route routine row royal rub rubber rubbish ruby rudder rude rug ruin " +
            "rule ruler rumble rumor run rung runner runway rural rush rust rustic ruthless sack sacred " +
            "sacrifice sad saddle safe safety sag sage said sail sailor saint sake salad salary sale salmon " +
            "salon salt salute same sample sand sandal sandwich sane sang sank santa sap sapphire sarcasm " +
            "sash sat satan satellite satin satisfy sauce saucer sausage savage save savor saw say scale " +
            "scalp scam scan scandal scar scarce scare scarf scarlet scatter scene scent schedule scheme " +
            "scholar school science scissors scold scoop scope scorch score scorn scout scowl scramble scrap " +
            "scrape scratch scream screen screw scribble script scroll scrub scrutiny sculpt sea seal seam " +
            "search season seat second secret section sector secure security see seed seek seem seen seep " +
            "segment seize seldom select self sell senate send senior sense sensible sensitive sentence " +
            "separate sequence serene serial series serious seriously sermon serpent servant serve service " +
            "session set settle seven seventeen seventh seventy several severe sew sex shade shadow shaft " +
            "shake shall shallow sham shame shampoo shape share shark sharp shatter shave shawl she shed " +
            "sheep sheer sheet shelf shell shelter shepherd sheriff shield shift shimmer shin shine shiny " +
            "ship shirt shiver shock shoe shone shook shoot shop shore short shortly shot should shoulder " +
            "shout shove shovel show shower shown shred shrewd shriek shrill shrimp shrine shrink shroud " +
            "shrub shrug shudder shuffle shun shut shutter shuttle shy sibling sick side siege sigh sight " +
            "sign signal signature silence silent silk silly silver similar simple simply sin since sincere " +
            "sing singer single sink sip sir siren sister sit site situate six sixteen sixth sixty size " +
            "skate skeleton sketch ski skid skill skillet skim skin skip skirt skull sky slab slack slam " +
            "slang slant slap slash slate slaughter slave slay sled sleek sleep sleeve slender swept slice " +
            "slick slid slide slight slightly slim slime sling slip slipper slit slogan slope slot slow " +
            "slower slowly slug slumber slump slur slush sly smack small smart smash smear smell smile smirk " +
            "smith smoke smooth smother smudge smug snack snag snail snake snap snare snarl snatch sneak " +
            "sneer sneeze sniff snip snob snoop snore snort snout snow snug soak soap soar sob sober soccer " +
            "social society sock socket soda sofa soft soften softly soil solar sold soldier sole solemn " +
            "solid solo solution solve some somebody somehow someone something sometime sometimes somewhat " +
            "somewhere son song soon soothe sore sorrow sorry sort soul sound soup sour source south southern " +
            "sovereign sow space spade span spare spark sparkle sparrow sparse spasm spatial spawn speak " +
            "speaker spear special species specific specify specimen spectacle spectrum speech speed spell " +
            "spend spent sphere spice spicy spider spike spill spin spine spiral spirit spit spite splash " +
            "splendid splice splinter split spoil spoke spoken sponge sponsor spontaneous spook spool spoon " +
            "sport spot spouse spout sprain sprawl spray spread spree spring sprinkle sprint sprout spruce " +
            "spur spurn spy squad square squash squat squeak squeal squeeze squid squint squirm squirrel " +
            "squirt stab stable stack stadium staff stage stagger stain stair stake stale stalk stall " +
            "stammer stamp stance stand standard staple star starch stare stark start startle starve state " +
            "statement static station statue status stay steady steak steal steam steel steep steer stem " +
            "stench step stereo stern stew stick sticky stiff stifle still stilt stimulate sting stink stint " +
            "stir stitch stock stomach stone stood stool stoop stop storage store stork storm story stout " +
            "stove stow straight strain strand strange stranger strap straw strawberry stray streak stream " +
            "street strength stress stretch strict stride strife strike string strip stripe strive stroke " +
            "stroll strong struck structure struggle strum strut stub stubborn stuck student studio study " +
            "stuff stumble stump stun stung stunt stupid sturdy stutter style subject submit subtle subtract " +
            "suburb succeed success such suck sudden suddenly sue suffer sufficient sugar suggest suit " +
            "suitable suite sulk sulfur sullen sum summary summer summit summon sun sunday sung sunk sunny " +
            "sunrise sunset super superb superior supervise supper supply support suppose supreme sure " +
            "surely surf surface surge surgeon surgery surname surplus surprise surrender surround survey " +
            "survive suspect suspend sustain swallow swamp swan swap swarm sway swear sweat sweater sweep " +
            "sweet swell swept swift swim swing swipe swirl switch sword swore sworn swung symbol symmetry " +
            "sympathy symptom syndicate syndrome synergy synonym syntax synthesis syrup system table tablet " +
            "tackle tact tactic tag tail tailor taint take tale talent talk tall tame tan tangle tank tap " +
            "tape taper tar target tariff tarnish tart task taste tasty tatter tattoo taught taunt tavern " +
            "tax taxi tea teach teacher team tear tease tech technical technique teddy tedious teen teenager " +
            "teeth tell temper temple tempo temporary tempt ten tenant tend tender tennis tense tension tent " +
            "tenth tenure term terminal terrace terrain terrible terrific terrify territory terror test " +
            "testify testimony text texture than thank thanks that thaw the theater theft their them theme " +
            "themselves then theory therapy there therefore thermal these they thick thief thigh thin thing " +
            "think third thirst thirteen thirty this thorn thorough those though thought thousand thrash " +
            "thread threat threaten three threshold threw thrift thrill thrive throat throb throne throng " +
            "throttle through throughout throw thrown thrust thud thug thumb thump thunder thursday thus " +
            "tick ticket tickle tide tidy tie tier tiger tight tighten tile till tilt timber time timid tin " +
            "tingle tinker tinsel tint tiny tip tiptoe tire tired tissue title toad toast tobacco today toe " +
            "tofu together toil toilet token told tolerate toll tomato tomb tomorrow ton tone tongue tonight " +
            "too took tool toot tooth top topic topple torch tore torment tornado torpedo torrent tortoise " +
            "toss total totally tote touch tough tour tourist tournament tow toward towards towel tower town " +
            "toxic toy trace track tract trade tradition traffic tragedy trail train training trait traitor " +
            "tramp trample trance tranquil transact transfer transform transit translate transmit transparent " +
            "transport trap trash trauma travel tray tread treasure treat treaty tree trek tremble " +
            "tremendous tremor trench trend trial triangle tribe tribute trick trickle trifle trigger trim " +
            "trinity trio trip triple triumph trivial troll troop trophy tropic trot trouble trough troupe " +
            "trousers trout truce truck trudge true truly trump trumpet trunk trust truth try tub tube tuck " +
            "tuesday tuft tug tulip tumble tummy tumor tuna tune tunnel turban turbine turf turkey turmoil " +
            "turn turnip turret turtle tusk tutor tuxedo tweed tweet twelve twenty twice twig twilight twin " +
            "twine twinge twinkle twirl twist twitch two type typical tyrant ugly ultimate umbrella umpire " +
            "unable unaware uncle uncover under undergo underground underline underlying undermine underneath " +
            "understand undertake undo uneasy uneven unfair unfold unfortunate unhappy uniform unify union " +
            "unique unit unite unity universe university unjust unkind unknown unless unlike unlikely unload " +
            "unlock unlucky unnecessary unpack unpleasant unplug unreal unrest unsafe unseen until untold " +
            "unusual unveil unwind unwise unworthy up update upgrade uphold upon upper upright uproar upset " +
            "upside upstairs upstream uptake upward urban urge urgent us usage use used useful useless user " +
            "usual usually utensil utility utilize utmost utter vacant vacate vacation vaccine vacuum vague " +
            "vain vale valid valley valor valuable value valve vampire van vanish vanity vapor variable " +
            "variety various varnish vary vase vast vat vault veal vector veer vegetable vehicle veil vein " +
            "velvet vendor veneer vengeance venom vent venture venue verb verbal verdict verge verify verse " +
            "version versus vertical very vessel vest veteran veto vex via viable vibrant vibrate vice " +
            "vicinity vicious victim victor victory video view vigil vigor viking vile villa village villain " +
            "vine vinegar vintage violate violence violent violet violin viper viral virgin virtual virtue " +
            "virus visa visible vision visit visitor visor vista visual vital vitamin vivid vocal vocation " +
            "vodka vogue voice void volatile volcano volley volt voltage volume voluntary volunteer vomit " +
            "voodoo vote voter vouch vow vowel voyage vulgar vulnerable vulture wade wafer waffle wag wage " +
            "wager wagon wail waist wait waiter waive wake walk walker wall wallet wallow walnut walrus wand " +
            "wander wane want war ward warden wardrobe ware warehouse warfare warm warmth warn warp warrant " +
            "warrior wart wary was wash wasp waste watch water waterfall watt wave waver wax way weak weaken " +
            "wealth wealthy weapon wear weary weather weave web wed wedding wedge wednesday weed week " +
            "weekend weekly weep weigh weight weird welcome weld welfare well went wept were west western " +
            "wet whack whale wharf what whatever wheat wheel wheeze when whenever where whereas wherever " +
            "whether which whiff while whim whimper whine whip whirl whisk whisker whiskey whisper whistle " +
            "white whittle who whoever whole whom whoop whose why wick wicked wide widen widespread widow " +
            "width wield wife wig wiggle wild wilderness wildlife wile will willing willow wilt wily win " +
            "wince winch wind window wine wing wink winner winter wipe wire wisdom wise wish wisp wistful " +
            "wit witch with withdraw wither withhold within without witness witty wizard wobble woe woke " +
            "wolf woman women won wonder wonderful wont woo wood wooden wool word work worker world worm " +
            "worn worry worse worship worst worth worthy would wound wove wrangle wrap wrath wreak wreath " +
            "wreck wrench wrest wrestle wretch wriggle wring wrinkle wrist write writer writhe wrong wrote " +
            "wrought wrung wry yacht yak yam yank yap yard yarn yawn yea yeah year yearn yeast yell yellow " +
            "haircut shinobi disobey disrupt apologize shaken eyebrow " +
            "yelp yes yesterday yet yield yoga yogurt yoke yolk yonder you young youngster your yours " +
            "yourself youth yowl zeal zebra zenith zero zest zigzag zinc zip zipper zombie zone zoo zoom"
        ).split(' ').toHashSet()
}
