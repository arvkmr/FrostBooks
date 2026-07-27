package com.example.pocket_tts_engine

/**
 * Stateless, Android-free text processing for TTS input.
 *
 * Handles URL stripping, Markdown cleanup, contraction expansion,
 * number verbalization, and sentence chunking — all pure functions operating on strings.
 */
object TtsTextProcessor {

    // ---- URLs (TTS reads them character by character; usually best to drop) ---
    private val URL_REGEX = Regex("""\b(?:https?://|www\.)\S+""", RegexOption.IGNORE_CASE)

    // ---- Markdown structures: strip the syntax, keep the visible text --------
    private val MD_CODE_FENCE   = Regex("""```[\s\S]*?```""")
    private val MD_INLINE_CODE  = Regex("""`([^`\n]+)`""")
    private val MD_LINK         = Regex("""!?\[([^\]]*)\]\([^)]*\)""")
    private val MD_HEADER       = Regex("""^\s{0,3}#{1,6}\s+""", RegexOption.MULTILINE)
    private val MD_BLOCKQUOTE   = Regex("""^\s{0,3}>+\s*""", RegexOption.MULTILINE)
    private val MD_LIST_MARKER  = Regex("""^\s*(?:[-*+]|\d+\.)\s+""", RegexOption.MULTILINE)
    private val HORIZONTAL_RULE = Regex("""^\s*[-*=_─━═▬]{3,}\s*$""", RegexOption.MULTILINE)

    // ---- Pause-friendly substitutions ----------------------------------------
    private val ELLIPSIS   = Regex("""\.{3,}|…""")          // ...  …
    private val EM_EN_DASH = Regex("""\s*[–—]\s*""")   // –  —

    // ---- The whitelist: anything outside this becomes a space ----------------
    private val NON_SPEAKABLE = Regex("""[^\p{L}\p{N}\s.,!?;:'\-]""")

    // ---- Cleanup -------------------------------------------------------------
    private val REPEATED_PUNCT     = Regex("""([.,!?;:])[.,!?;:]+""")
    private val SPACE_BEFORE_PUNCT = Regex("""\s+([.,!?;:])""")
    private val MULTIPLE_SPACES    = Regex("""[ \t]+""")
    private val MULTIPLE_NEWLINES  = Regex("""\n{3,}""")

    // ---- Contraction expansion lookup tables ---------------------------------

    private val PERFECT_ADVERBS = setOf(
        "never", "already", "just", "ever", "always", "still",
        "barely", "hardly", "scarcely", "often", "sometimes",
        "recently", "finally", "actually", "really", "probably",
        "definitely", "certainly", "almost", "nearly"
    )

    private val PAST_PARTICIPLES = setOf(
        "been", "gone", "done", "seen", "taken", "made", "said", "had",
        "got", "gotten", "come", "become", "given", "found", "known",
        "thought", "told", "left", "felt", "brought", "kept", "held",
        "written", "eaten", "broken", "chosen", "spoken", "driven",
        "ridden", "fallen", "risen", "forgotten", "hidden", "stolen",
        "shown", "drawn", "flown", "grown", "thrown", "blown", "worn",
        "sworn", "torn", "born", "beaten", "bitten", "lost", "met",
        "paid", "sat", "stood", "won", "begun", "run", "sung", "swum",
        "rung", "drunk", "sunk", "caught", "taught", "bought", "sought",
        "fought", "built", "spent", "sent", "lent", "meant", "dealt",
        "slept", "swept", "wept", "crept", "spread", "shed", "fled",
        "led", "bled", "bred", "fed", "put", "set", "let", "cut", "hit",
        "hurt", "cost", "shut", "burst", "read", "heard", "lit",
        "swung", "stuck", "struck", "dug", "hung", "sold",
        "understood", "withstood", "forgiven", "forbidden"
    )

    private val WH_WORDS    = setOf("who", "what", "where", "when", "why", "how", "which")
    private val PRONOUNS_D  = setOf("i", "you", "he", "she", "it", "we", "they", "that", "there")
    private val PRONOUNS_S  = setOf("he", "she", "it", "that", "there", "here", "this")
    private val SUBJECT_PRONOUNS = setOf("he", "she", "it", "i", "you", "we", "they")

    private val UNAMBIGUOUS_CONTRACTIONS = mapOf(
        "i'm" to "I am",
        "it's" to "its",
        "he's" to "he is",
        "she's" to "she is",
         "we're" to "we are", "you're" to "you are", "they're" to "they are",
        "who're" to "who are", "what're" to "what are", "where're" to "where are",
        "there're" to "there are", "how're" to "how are",
        "i've" to "I have", "we've" to "we have", "you've" to "you have",
        "they've" to "they have", "who've" to "who have", "what've" to "what have",
        "where've" to "where have", "there've" to "there have",
        "would've" to "would have", "could've" to "could have",
        "should've" to "should have", "might've" to "might have",
        "must've" to "must have",
        "i'll" to "I will", "we'll" to "we will", "you'll" to "you will",
        "he'll" to "he will", "she'll" to "she will", "it'll" to "it will",
        "they'll" to "they will", "who'll" to "who will",
        "what'll" to "what will", "that'll" to "that will",
        "there'll" to "there will",
        "can't" to "cannot", "don't" to "do not", "doesn't" to "does not",
        "didn't" to "did not", "won't" to "will not", "wouldn't" to "would not",
        "shouldn't" to "should not", "couldn't" to "could not",
        "isn't" to "is not", "aren't" to "are not", "wasn't" to "was not",
        "weren't" to "were not", "hasn't" to "has not", "haven't" to "have not",
        "hadn't" to "had not", "mustn't" to "must not", "shan't" to "shall not",
        "mightn't" to "might not", "needn't" to "need not",
        "oughtn't" to "ought not", "daren't" to "dare not",
        "ain't" to "is not",
        "let's" to "lets", "y'all" to "you all",
        "ma'am" to "maam", "o'clock" to "o clock"
    )

    private val UNAMBIGUOUS_REGEX = Regex(
        "\\b(${UNAMBIGUOUS_CONTRACTIONS.keys.joinToString("|") { Regex.escape(it) }})\\b",
        RegexOption.IGNORE_CASE
    )

    private val APOSTROPHE_D_REGEX = Regex(
        """\b(\w+)'d\b(?:(?=\s+(\w+)(?:\s+(\w+))?))?""",
        RegexOption.IGNORE_CASE
    )

    private val APOSTROPHE_S_REGEX = Regex("""\b(\w+)'s\b""", RegexOption.IGNORE_CASE)

    private val POSSESSIVE_S_APOSTROPHE = Regex("""([A-Za-z])s'\b""")
    private val POSSESSIVE_APOSTROPHE_S = Regex("""([A-Za-z])'s\b""")

    // Match every number expression after Unicode decimal digits are normalized
    // to ASCII. Signs are consumed only when they are not acting as a hyphen in
    // an identifier or range (for example, 10-12).
    private val ORDINAL_NUMBER = Regex(
        """((?:(?<![\p{L}\p{N}])[+-])?(?:(?:[0-9]{1,3}(?:,[0-9]{3})+)|[0-9]+))(?:st|nd|rd|th)\b""",
        RegexOption.IGNORE_CASE
    )
    private val CARDINAL_NUMBER = Regex(
        """((?:(?<![\p{L}\p{N}])[+-])?(?:(?:[0-9]{1,3}(?:,[0-9]{3})+)|[0-9]+)(?:\.[0-9]+)*)"""
    )

    private val SMALL_NUMBERS = arrayOf(
        "zero", "one", "two", "three", "four", "five", "six", "seven", "eight",
        "nine", "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen",
        "sixteen", "seventeen", "eighteen", "nineteen"
    )
    private val TENS = arrayOf(
        "", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy",
        "eighty", "ninety"
    )
    private val THOUSAND_SCALES = arrayOf(
        "", "thousand", "million", "billion", "trillion", "quadrillion",
        "quintillion", "sextillion", "septillion", "octillion", "nonillion",
        "decillion"
    )
    private val ORDINAL_WORDS = mapOf(
        "zero" to "zeroth", "one" to "first", "two" to "second",
        "three" to "third", "four" to "fourth", "five" to "fifth",
        "six" to "sixth", "seven" to "seventh", "eight" to "eighth",
        "nine" to "ninth", "ten" to "tenth", "eleven" to "eleventh",
        "twelve" to "twelfth", "thirteen" to "thirteenth",
        "fourteen" to "fourteenth", "fifteen" to "fifteenth",
        "sixteen" to "sixteenth", "seventeen" to "seventeenth",
        "eighteen" to "eighteenth", "nineteen" to "nineteenth",
        "twenty" to "twentieth", "thirty" to "thirtieth", "forty" to "fortieth",
        "fifty" to "fiftieth", "sixty" to "sixtieth", "seventy" to "seventieth",
        "eighty" to "eightieth", "ninety" to "ninetieth",
        "hundred" to "hundredth", "thousand" to "thousandth",
        "million" to "millionth", "billion" to "billionth",
        "trillion" to "trillionth", "quadrillion" to "quadrillionth",
        "quintillion" to "quintillionth", "sextillion" to "sextillionth",
        "septillion" to "septillionth", "octillion" to "octillionth",
        "nonillion" to "nonillionth", "decillion" to "decillionth"
    )

    // ---- Public API ---------------------------------------------------------

    /**
     * Strips URLs, markdown syntax, and non-speakable characters from [text],
     * leaving clean, readable text for the TTS engine.
     */
    fun stripUnspokenCharacters(text: String): String {
        if (text.isEmpty()) return text

        var out = text

        out = out.replace(URL_REGEX, " ")
        out = out.replace(MD_CODE_FENCE, " ")
        out = out.replace(MD_INLINE_CODE, "$1")
        out = out.replace(MD_LINK, "$1")
        out = out.replace(MD_HEADER, "")
        out = out.replace(MD_BLOCKQUOTE, "")
        out = out.replace(MD_LIST_MARKER, "")
        out = out.replace(HORIZONTAL_RULE, "")
        out = out.replace(ELLIPSIS, ",")
        out = out.replace(EM_EN_DASH, ", ")
        // URLs and Markdown destinations must be removed first. Expanding a digit
        // inside a URL would introduce spaces and leave part of that URL audible.
        out = verbalizeNumbers(out)
        out = out.replace(NON_SPEAKABLE, " ")
        out = out.replace(REPEATED_PUNCT, "$1")
        out = out.replace(SPACE_BEFORE_PUNCT, "$1")
        out = out.replace(MULTIPLE_SPACES, " ")
        out = out.replace(MULTIPLE_NEWLINES, "\n\n")

        return out.trim()
    }

    /**
     * Expands English contractions using context-aware rules and cleans up
     * possessives so the TTS engine pronounces natural spelling.
     */
    fun preprocessText(text: String): String {
        if (text.isEmpty()) return text

        val normalized = text.replace("[‘’`]".toRegex(), "'")

        var out = UNAMBIGUOUS_REGEX.replace(normalized) { m ->
            val expansion = UNAMBIGUOUS_CONTRACTIONS[m.value.lowercase()] ?: m.value
            applyCase(m.value, expansion)
        }

        out = APOSTROPHE_D_REGEX.replace(out) { m ->
            val word = m.groupValues[1]
            val key = word.lowercase()
            val w1 = m.groupValues.getOrNull(2)?.lowercase().orEmpty()
            val w2 = m.groupValues.getOrNull(3)?.lowercase().orEmpty()
            val effectiveNext = if (w1 in PERFECT_ADVERBS) w2 else w1

            val resolved = when {
                w1 == "better" -> "$word had"
                w1 == "rather" -> "$word would"
                key in WH_WORDS ->
                    if (looksLikePastParticiple(effectiveNext)) "$word had"
                    else "$word did"
                key in PRONOUNS_D ->
                    if (looksLikePastParticiple(effectiveNext)) "$word had"
                    else "$word would"
                else -> "${word}d"
            }
            applyCase(m.value, resolved)
        }

        out = APOSTROPHE_S_REGEX.replace(out) { m ->
            val word = m.groupValues[1]
            val key = word.lowercase()
            val w1 = m.groupValues.getOrNull(2)?.lowercase().orEmpty()
            val w2 = m.groupValues.getOrNull(3)?.lowercase().orEmpty()
            val effectiveNext = when {
                w1 in PERFECT_ADVERBS -> w2
                key in WH_WORDS && w1 in SUBJECT_PRONOUNS -> w2
                else -> w1
            }
            val resolved = when {
                looksLikePastParticiple(effectiveNext) -> "$word has"
                effectiveNext == "got" || effectiveNext == "gotten" -> "$word has"
                key in PRONOUNS_S || key in WH_WORDS -> "${word}s"
                word.endsWith("s", ignoreCase = true) -> word
                else -> "${word}s"
            }
            applyCase(m.value, resolved)
        }

        out = out.replace(POSSESSIVE_S_APOSTROPHE, "$1s")
        out = out.replace(POSSESSIVE_APOSTROPHE_S, "$1s")

        return out.replace("'", "")
    }

    /**
     * Converts English number expressions into speech-friendly words, including
     * numeric runs embedded in identifiers so no unsupported decimal digits remain.
     *
     * Uses the American style expected by the bundled voices (no "and" and no
     * hyphens): `698` becomes `six hundred ninety eight`. Comma-grouped integers,
     * signs, decimals, and numeric ordinals are supported. Values through decillion
     * use scale names; still-larger values and leading-zero identifiers are read one
     * digit at a time instead of overflowing a machine integer.
     */
    fun verbalizeNumbers(text: String): String {
        if (text.none(Char::isDigit)) return text

        val normalizedDigits = buildString(text.length) {
            text.forEach { character ->
                val digit = Character.digit(character, 10)
                if (digit >= 0) append(digit) else append(character)
            }
        }

        val withOrdinals = ORDINAL_NUMBER.replace(normalizedDigits) { match ->
            val cardinal = numberExpressionToWords(match.groupValues[1])
            padForAdjacentLetters(normalizedDigits, match, cardinalToOrdinal(cardinal))
        }
        return CARDINAL_NUMBER.replace(withOrdinals) { match ->
            padForAdjacentLetters(
                withOrdinals,
                match,
                numberExpressionToWords(match.groupValues[1])
            )
        }
    }

    /**
     * Splits [text] into sentence groups of at least 5 words each, using
     * sentence-ending punctuation as split points.
     */
    fun chunkText(text: String): List<String> {
        val sentenceRegex = "(?<=[.!?\\u3002\\uff01\\uff1f;:])\\s+".toRegex()
        val rawChunks = text.split(sentenceRegex).filter { it.isNotBlank() }

        if (rawChunks.isEmpty()) return emptyList()

        val stableChunks = mutableListOf<String>()
        var currentBuffer = ""

        rawChunks.forEach { chunk ->
            if (currentBuffer.isEmpty()) {
                currentBuffer = chunk
            } else {
                currentBuffer += " $chunk"
            }
            val wordCount = currentBuffer.trim().split("\\s+".toRegex()).size
            if (wordCount >= 5) {
                stableChunks.add(currentBuffer)
                currentBuffer = ""
            }
        }

        if (currentBuffer.isNotEmpty()) {
            if (stableChunks.isNotEmpty()) {
                val lastIdx = stableChunks.size - 1
                stableChunks[lastIdx] = stableChunks[lastIdx] + " " + currentBuffer
            } else {
                stableChunks.add(currentBuffer)
            }
        }

        return stableChunks
    }

    // ---- Private helpers ----------------------------------------------------

    private fun looksLikePastParticiple(word: String): Boolean {
        if (word.isBlank()) return false
        val w = word.lowercase()
        return w in PAST_PARTICIPLES || (w.length > 2 && w.endsWith("ed"))
    }

    private fun numberExpressionToWords(expression: String): String {
        val sign = when (expression.firstOrNull()) {
            '-' -> "minus "
            '+' -> "plus "
            else -> ""
        }
        val unsigned = expression.removePrefix("-").removePrefix("+").replace(",", "")
        val components = unsigned.split('.')
        val integerDigits = components.first()

        val integerWords = integerDigitsToWords(integerDigits)
        val decimalWords = if (components.size > 1) {
            components.drop(1).joinToString(separator = " point ", prefix = " point ") {
                digitsToWords(it)
            }
        } else {
            ""
        }
        return sign + integerWords + decimalWords
    }

    private fun integerDigitsToWords(digits: String): String {
        if (digits.isEmpty()) return "zero"
        if (digits.length > 1 && digits.startsWith('0')) return digitsToWords(digits)

        val significantDigits = digits.trimStart('0').ifEmpty { "0" }
        val groupCount = (significantDigits.length + 2) / 3
        if (groupCount > THOUSAND_SCALES.size) return digitsToWords(digits)

        val words = mutableListOf<String>()
        var end = significantDigits.length
        var scaleIndex = 0
        while (end > 0) {
            val start = (end - 3).coerceAtLeast(0)
            val group = significantDigits.substring(start, end).toInt()
            if (group != 0) {
                val groupWords = underOneThousandToWords(group)
                val scale = THOUSAND_SCALES[scaleIndex]
                words.add(0, if (scale.isEmpty()) groupWords else "$groupWords $scale")
            }
            end = start
            scaleIndex++
        }
        return words.joinToString(" ").ifEmpty { SMALL_NUMBERS[0] }
    }

    private fun underOneThousandToWords(number: Int): String {
        require(number in 0..999)
        if (number < 20) return SMALL_NUMBERS[number]

        val words = mutableListOf<String>()
        var remainder = number
        if (remainder >= 100) {
            words += "${SMALL_NUMBERS[remainder / 100]} hundred"
            remainder %= 100
        }
        if (remainder >= 20) {
            words += TENS[remainder / 10]
            remainder %= 10
        }
        if (remainder > 0) words += SMALL_NUMBERS[remainder]
        return words.joinToString(" ")
    }

    private fun digitsToWords(digits: String): String =
        digits.map { SMALL_NUMBERS[it.digitToInt()] }.joinToString(" ")

    private fun cardinalToOrdinal(cardinal: String): String {
        val lastSpace = cardinal.lastIndexOf(' ')
        val prefix = if (lastSpace >= 0) cardinal.substring(0, lastSpace + 1) else ""
        val finalWord = cardinal.substring(lastSpace + 1)
        return prefix + (ORDINAL_WORDS[finalWord] ?: "${finalWord}th")
    }

    private fun padForAdjacentLetters(
        source: String,
        match: MatchResult,
        replacement: String
    ): String {
        val needsLeadingSpace = source.getOrNull(match.range.first - 1)?.isLetterOrDigit() == true
        val needsTrailingSpace = source.getOrNull(match.range.last + 1)?.isLetterOrDigit() == true
        return buildString {
            if (needsLeadingSpace) append(' ')
            append(replacement)
            if (needsTrailingSpace) append(' ')
        }
    }

    private fun applyCase(original: String, replacement: String): String {
        val letters = original.filter { it.isLetter() }
        if (letters.isEmpty()) return replacement
        return when {
            letters.length > 1 && letters.all { it.isUpperCase() } -> replacement.uppercase()
            original.first { it.isLetter() }.isUpperCase() ->
                replacement.replaceFirstChar { it.uppercase() }
            else -> replacement
        }
    }
}
