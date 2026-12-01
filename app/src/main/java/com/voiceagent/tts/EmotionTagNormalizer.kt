package com.voiceagent.tts

/**
 * Normalizes LLM text into clean spoken prose while preserving open-domain Fish Audio S2 / S2.1 Pro
 * square-bracket vocal directions (e.g. [laughing], [whisper in a small voice], [tired but relieved]).
 */
object EmotionTagNormalizer {
    private val EMOJI_REGEX = Regex("[\\x{1F300}-\\x{1FAFF}\\x{2600}-\\x{27BF}]")
    private val MARKDOWN_REGEX = Regex("[*_`#]+")
    private val SQUARE_TAG_REGEX = Regex("\\[(.*?)\\]")
    private val PAREN_EMOTION_REGEX = Regex(
        "\\(([a-zA-Z][a-zA-Z\\s-]{1,28})\\)"
    )

    private val LEGACY_PAREN_CUES = setOf(
        "happy", "sad", "excited", "laughing", "laughs", "chuckle", "chuckles",
        "sigh", "sighs", "whispering", "whispers", "whisper", "gasp", "gasps",
        "soft", "warmly", "curious", "surprised", "angry", "calm"
    )

    private val BLOCKED_TAG_FRAGMENTS = setOf(
        "escalate_gemini", "ignore_noise", "untrusted_", "http", "www.",
        "tool_", "live device", "known user", "recent past", "follow-up mode",
        "top_bar", "bottom_tab", "main"
    )

    fun sanitizeForSpeech(
        text: String,
        allowLeadingEmotionTag: Boolean = true,
        allowInlineEmotionTags: Boolean = true
    ): String {
        if (text.isBlank()) return ""
        var cleaned = EMOJI_REGEX.replace(text, "")
        cleaned = MARKDOWN_REGEX.replace(cleaned, "")

        // Upgrade legacy Fish S1 parenthetical emotion cues to S2.1 Pro [square brackets]
        cleaned = PAREN_EMOTION_REGEX.replace(cleaned) { mr ->
            val inner = mr.groupValues[1].trim().lowercase()
            if (isLikelyVocalTag(inner)) "[$inner]" else mr.value
        }

        val result = StringBuilder()
        var lastIndex = 0
        var isFirstToken = true

        for (match in SQUARE_TAG_REGEX.findAll(cleaned)) {
            val before = cleaned.substring(lastIndex, match.range.first)
            if (before.isNotBlank()) {
                isFirstToken = false
            }
            result.append(before)
            lastIndex = match.range.last + 1

            val normalizedTag = normalizeBracketTag(match.groupValues[1])
            val isLeading = result.toString().trim().isEmpty() && isFirstToken
            val permitted = normalizedTag != null && (
                (isLeading && allowLeadingEmotionTag) ||
                    (!isLeading && allowInlineEmotionTags)
                )
            if (permitted) {
                if (result.isNotEmpty() && !result.last().isWhitespace()) {
                    result.append(' ')
                }
                result.append(normalizedTag)
                result.append(' ')
            }
        }
        if (lastIndex < cleaned.length) {
            result.append(cleaned.substring(lastIndex))
        }

        return result.toString()
            .replace(Regex("\\s+([,.!?;:])"), "$1")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    fun hasSpokenWordsOutsideTags(text: String): Boolean {
        val stripped = SQUARE_TAG_REGEX.replace(text, "").trim()
        return stripped.any { it.isLetterOrDigit() }
    }

    /**
     * Removes Fish Audio delivery tags (e.g. [warmly], [happy], [laughing]) and any leaked
     * <untrusted_*> XML wrapper tags for clean on-screen chat display.
     */
    fun stripTagsForDisplay(text: String): String {
        if (text.isBlank()) return ""
        val withoutXml = text.replace(Regex("</?untrusted_[^>]*>", RegexOption.IGNORE_CASE), "")
        val withoutBrackets = SQUARE_TAG_REGEX.replace(withoutXml) { mr ->
            if (normalizeBracketTag(mr.groupValues[1]) != null) " " else mr.value
        }
        return withoutBrackets
            .replace(Regex("\\s+([,.!?;:])"), "$1")
            .replace(Regex(" {2,}"), " ")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
    }

    private fun isLikelyVocalTag(rawLower: String): Boolean {
        if (rawLower.isBlank() || rawLower.length > 28) return false
        return rawLower in LEGACY_PAREN_CUES
    }

    private fun normalizeBracketTag(rawContent: String): String? {
        val raw = rawContent.trim().lowercase().replace(Regex("\\s+"), " ")
        if (raw.isBlank() || raw.length > 64) return null
        if (raw.all { it.isDigit() }) return null // never speak UI ref markers [1]
        if (BLOCKED_TAG_FRAGMENTS.any { raw == it || raw.contains(it) }) return null
        if (raw.startsWith("call ") || raw.startsWith("result ")) return null

        val words = raw.split(' ').filter { it.isNotBlank() }
        if (words.size > 8) return null
        val hasLetter = raw.any { it.isLetter() }
        val validChars = raw.all { it.isLetter() || it == ' ' || it == '-' || it == ',' || it == '\'' }
        if (!hasLetter || !validChars) return null

        return "[$raw]"
    }
}
