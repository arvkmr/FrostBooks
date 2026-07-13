package com.example.pocket_tts_engine

/**
 * Stateless, Android-free text processing for TTS input.
 *
 * Handles URL stripping, Markdown cleanup, contraction expansion,
 * and sentence chunking — all pure functions operating on strings.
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
