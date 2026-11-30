package com.utter.voice

/**
 * Turns raw speech-recognition output into clean, ready-to-insert text.
 *
 * Pure Kotlin (no Android imports) so it can be unit-tested on the JVM.
 */
object TextCleaner {

    data class Options(
        val removeFillers: Boolean = true,
        val spokenPunctuation: Boolean = true,
        val autoCapitalize: Boolean = true,
        val removeRepeats: Boolean = true,
        /** Lower-cased spoken phrase -> replacement text. */
        val replacements: Map<String, String> = emptyMap(),
    )

    private val CI = setOf(RegexOption.IGNORE_CASE)

    private val SCRATCH = Regex(
        """^\s*(scratch that|delete that|undo that|""" +
            """[șşs]terge asta|[șşs]terge ultima|anuleaz[ăa]|anuleaz[ăa] asta)\s*[.!]?\s*$""",
        CI
    )

    /**
     * Spoken commands -> symbols. Each key is a regex fragment (matched as whole words,
     * case-insensitively). Ordered so longer phrases win ("punct și virgulă" before "punct").
     */
    private val SPOKEN: List<Pair<Regex, String>> = listOf(
        // ---- English
        "new paragraph" to "\n\n",
        "next paragraph" to "\n\n",
        "new line" to "\n",
        "next line" to "\n",
        "question mark" to "?",
        "exclamation mark" to "!",
        "exclamation point" to "!",
        "full stop" to ".",
        "period" to ".",
        "comma" to ",",
        "semicolon" to ";",
        "colon" to ":",
        "open bracket" to "(",
        "close bracket" to ")",
        "open paren" to "(",
        "close paren" to ")",
        "smiley face" to ":)",
        // ---- Romanian (with or without diacritics)
        "paragraf nou" to "\n\n",
        "r[âa]nd nou" to "\n",
        "linie nou[ăa]" to "\n",
        "semnul [îi]ntreb[ăa]rii" to "?",
        "semn de [îi]ntrebare" to "?",
        "semnul exclam[ăa]rii" to "!",
        "semn de exclamare" to "!",
        "punct [șşs]i virgul[ăa]" to ";",
        "dou[ăa] puncte" to ":",
        "deschide paranteza" to "(",
        "[îi]nchide paranteza" to ")",
        "virgul[ăa]" to ",",
        // "punct" but not "punct de vedere" (point of view)
        "punct(?!\\s+de\\s+vedere)" to ".",
    ).map { (pattern, sym) -> Regex("(?<![\\p{L}])(?:$pattern)(?![\\p{L}])", CI) to sym }

    private val FILLERS = Regex(
        // English: um, uh, er, ah, hmm, mm   ·   Romanian: ă, ăă, îî, ăm, îm, â
        """(?:,\s*)?(?<![\p{L}'])(?:u+m+|u+h+m*|e+r+m+|e+r+|a+h+|h+m+|m+h*m+|ă+m*|î+m*|â+m*)(?![\p{L}'])(?:\s*,)?""",
        CI
    )
    private val REPEATS = Regex("""(?i)\b([\p{L}']+)(?:\s+\1\b)+""")
    private val LONE_I = Regex("""(?<![\p{L}'])i(?=$|[\s,.!?;:'])""")

    fun isScratchCommand(raw: String): Boolean = SCRATCH.matches(raw)

    // Words that usually start a question (English + Romanian).
    private val QUESTION_START = Regex(
        """^(what|why|how|when|where|who|whom|whose|which|is|are|am|was|were|do|does|did|can|could|""" +
            """would|will|shall|should|may|might|have|has|had|isn't|aren't|wasn't|don't|doesn't|didn't|""" +
            """can't|couldn't|won't|wouldn't|shouldn't|ce|de ce|cum|unde|când|cand|cine|care|cât|cat|""" +
            """câte|cate|câți|cati|oare|poți|poti|puteți|puteti|vrei|vreți|vreti)(?![\p{L}'])""",
        CI
    )

    /**
     * If [before] ends mid-sentence (with a letter or digit), returns the punctuation that
     * should close it: "?" if the sentence starts like a question, otherwise ".". Else null.
     */
    fun sentenceEnd(before: CharSequence?): String? {
        val t = before?.trimEnd(' ', '\t') ?: return null
        if (t.isEmpty() || !t.last().isLetterOrDigit()) return null
        val lastSentence = t.split('.', '!', '?', '\n').last().trim()
        if (lastSentence.isEmpty()) return null
        return if (QUESTION_START.containsMatchIn(lastSentence)) "?" else "."
    }

    /**
     * @param raw    text from the recognizer
     * @param before text immediately before the cursor (for spacing and capitalisation)
     * @return text to insert, including any leading space; empty if nothing to insert
     */
    fun clean(raw: String, before: CharSequence?, opts: Options = Options()): String {
        var t = " " + raw.trim() + " "
        if (t.isBlank()) return ""

        // Dictionary replacements become placeholders so later steps don't alter them.
        val protectedValues = mutableListOf<String>()
        if (opts.replacements.isNotEmpty()) {
            for ((from, to) in opts.replacements.entries.sortedByDescending { it.key.length }) {
                if (from.isBlank()) continue
                val re = Regex("(?i)(?<![\\p{L}\\p{N}])" + Regex.escape(from.trim()) + "(?![\\p{L}\\p{N}])")
                t = re.replace(t) {
                    protectedValues += to
                    "\u0001${protectedValues.size - 1}\u0001"
                }
            }
        }

        if (opts.spokenPunctuation) {
            for ((re, sym) in SPOKEN) {
                t = re.replace(t) { "\u0000" + sym + "\u0000" }
            }
        }

        if (opts.removeFillers) {
            // Run twice to catch back-to-back fillers like "um uh".
            repeat(2) { t = FILLERS.replace(t, " ") }
        }

        if (opts.removeRepeats) {
            t = REPEATS.replace(t) { it.groupValues[1] }
        }

        t = normalizeSpacing(t)
        if (t.isEmpty()) return ""

        if (opts.autoCapitalize) t = capitalize(t, before)

        if (protectedValues.isNotEmpty()) {
            t = Regex("\u0001(\\d+)\u0001").replace(t) { protectedValues[it.groupValues[1].toInt()] }
        }

        return withLeadingSpace(t, before)
    }

    private fun normalizeSpacing(input: String): String {
        var t = input.replace("\u0000", " ")
        t = t.replace(Regex("[ \\t]+"), " ")
        // No spaces around newlines.
        t = t.replace(Regex(" *\n *"), "\n")
        // No space before closing punctuation.
        t = t.replace(Regex(" +([.,!?;:)])"), "$1")
        // No space after opening bracket.
        t = t.replace(Regex("\\( +"), "(")
        // Collapse duplicate punctuation the recognizer may already have added ("hello.." / ",.").
        t = t.replace(Regex("[,;:]+([.!?])"), "$1")
        t = t.replace(Regex("([.!?,;:])\\1+"), "$1")
        // Space after punctuation when followed by a letter/number.
        t = t.replace(Regex("([.,!?;:])(?=[\\p{L}\\p{N}(])"), "$1 ")
        return t.trim(' ')
    }

    private fun capitalize(input: String, before: CharSequence?): String {
        val sb = StringBuilder(LONE_I.replace(input, "I"))
        var startOfSentence = isSentenceStart(before)
        for (i in sb.indices) {
            val c = sb[i]
            when {
                c.isLetter() -> {
                    if (startOfSentence) sb.setCharAt(i, c.uppercaseChar())
                    startOfSentence = false
                }
                c == '.' || c == '!' || c == '?' || c == '\n' -> startOfSentence = true
                c.isDigit() -> startOfSentence = false
            }
        }
        return sb.toString()
    }

    private fun isSentenceStart(before: CharSequence?): Boolean {
        if (before == null) return true
        val trimmed = before.trimEnd(' ', '\t')
        if (trimmed.isEmpty()) return true
        val last = trimmed.last()
        return last == '.' || last == '!' || last == '?' || last == '\n'
    }

    private fun withLeadingSpace(t: String, before: CharSequence?): String {
        if (before.isNullOrEmpty()) return t
        val last = before.last()
        if (last.isWhitespace() || last == '(') return t
        val first = t.first()
        if (first in ".,!?;:)\n") return t
        return " $t"
    }

    /** Fits already-finished text (e.g. from AI polish) to the text before the cursor. */
    fun fitToContext(text: String, before: CharSequence?): String {
        val t = text.trim()
        if (t.isEmpty()) return ""
        val fixed = if (isSentenceStart(before)) t.replaceFirstChar { it.uppercaseChar() } else t
        return withLeadingSpace(fixed, before)
    }

    /** Parses "spoken phrase = replacement" lines from the dictionary editor. */
    fun parseDictionary(text: String): Map<String, String> =
        text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && it.contains("=") }
            .associate { line ->
                val idx = line.indexOf('=')
                line.substring(0, idx).trim().lowercase() to
                    line.substring(idx + 1).trim().replace("\\n", "\n")
            }
            .filterKeys { it.isNotEmpty() }
}
