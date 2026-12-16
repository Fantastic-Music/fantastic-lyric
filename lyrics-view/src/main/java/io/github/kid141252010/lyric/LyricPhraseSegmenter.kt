package io.github.kid141252010.lyric

import com.google.budoux.Parser

/** BudouX hints describe spans in the original UTF-16 text; they never grant legal breaks. */
internal object LyricPhraseSegmenter {
    private val simplifiedChinese by lazy { Parser.loadDefaultSimplifiedChineseParser() }
    private val traditionalChinese by lazy { Parser.loadDefaultTraditionalChineseParser() }
    private val japanese by lazy { Parser.loadDefaultJapaneseParser() }
    private val thai by lazy { Parser.loadDefaultThaiParser() }
    private val empty = IntArray(0)

    fun spans(text: String): IntArray {
        if (text.length < 2) return empty
        val japaneseText = hasKana(text)
        val spans = ArrayList<Int>()
        var runStart = 0
        var family = 0
        var offset = 0
        while (offset < text.length) {
            val codePoint = text.codePointAt(offset)
            val next = when (Character.UnicodeScript.of(codePoint)) {
                Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> 1
                Character.UnicodeScript.THAI -> 2
                else -> 0
            }
            // Do not protect unsupported-language words or cross explicit whitespace with a CJK model.
            val separator = next == 0 && (Character.isLetterOrDigit(codePoint) ||
                Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint))
            if ((next != 0 && next != family) || separator) {
                if (family != 0) appendSpans(text, runStart, offset, family, japaneseText, spans)
                runStart = offset
                family = next
            }
            offset += Character.charCount(codePoint)
        }
        if (family != 0) appendSpans(text, runStart, text.length, family, japaneseText, spans)
        return if (spans.isEmpty()) empty else spans.toIntArray()
    }

    private fun appendSpans(
        text: String, start: Int, end: Int, family: Int, japaneseText: Boolean, spans: ArrayList<Int>,
    ) {
        if (start >= end) return
        val run = if (start == 0 && end == text.length) text else text.substring(start, end)
        val boundaries = when {
            family == 2 -> thai.parseBoundaries(run)
            japaneseText -> japanese.parseBoundaries(run)
            // Without source-language metadata, preserve a Chinese phrase when either model protects it.
            // A preferred cut requires both models to agree; overlong phrases can still fall back to ICU.
            else -> intersection(simplifiedChinese.parseBoundaries(run), traditionalChinese.parseBoundaries(run))
        }
        var previous = 0
        for (boundary in boundaries) {
            if (run.offsetByCodePoints(previous, 1) < boundary) {
                spans += start + previous
                spans += start + boundary
            }
            previous = boundary
        }
        if (previous < run.length && run.offsetByCodePoints(previous, 1) < run.length) {
            spans += start + previous
            spans += end
        }
    }

    private fun intersection(first: IntArray, second: IntArray): IntArray {
        if (first.isEmpty() || second.isEmpty()) return empty
        val result = IntArray(minOf(first.size, second.size))
        var left = 0
        var right = 0
        var size = 0
        while (left < first.size && right < second.size) {
            when {
                first[left] < second[right] -> left++
                second[right] < first[left] -> right++
                else -> {
                    result[size++] = first[left++]
                    right++
                }
            }
        }
        return when (size) {
            0 -> empty
            result.size -> result
            else -> result.copyOf(size)
        }
    }

    private fun hasKana(text: String): Boolean {
        var offset = 0
        while (offset < text.length) {
            val codePoint = text.codePointAt(offset)
            when (Character.UnicodeScript.of(codePoint)) {
                Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> return true
                else -> Unit
            }
            offset += Character.charCount(codePoint)
        }
        return false
    }
}
