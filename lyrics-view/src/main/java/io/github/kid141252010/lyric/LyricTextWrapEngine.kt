package io.github.kid141252010.lyric

import android.icu.text.BreakIterator
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.util.LruCache
import io.github.kid141252010.lyric.LyricLineBreakPlanner.Boundaries
import io.github.kid141252010.lyric.LyricLineBreakPlanner.Column
import io.github.kid141252010.lyric.LyricLineBreakPlanner.RowRange
import java.util.Locale
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Prefer source spaces and phrases within the greedy line budget, without balancing row lengths. */
internal object LyricTextWrapEngine {

    // UTF-16-sized units: bounded text/offset storage, independent of width, font and playback frames.
    private val boundaryCache = object : LruCache<String, Boundaries>(256 * 1024) {
        override fun sizeOf(key: String, value: Boundaries): Int = key.length + value.cacheUnits
    }

    /** Warm actual lyric text on the parser/cache worker, including annotation-only languages. */
    suspend fun prepare(song: LyricSong) {
        for (line in song.lines) {
            currentCoroutineContext().ensureActive()
            prepareVoice(line.main)
            prepareVoice(line.background)
        }
    }

    private fun prepareVoice(voice: LyricVoice) {
        prepareText(voice.text)
        if (voice.tokens.isNotEmpty()) {
            val text = buildString {
                for (token in voice.tokens) {
                    append(token.text)
                    if (token.spaceAfter) append(' ')
                }
            }
            if (text != voice.text) prepareText(text)
        }
        prepareText(voice.translation)
        prepareText(voice.pronunciation)
        prepareText(voice.agentName)
    }

    private fun prepareText(text: String) {
        if (text.isBlank()) return
        paragraphs(text) { start, end, _ ->
            if (start < end) boundaries(slice(text, start, end))
        }
    }

    /** Soft breaks affect only the styled layout copy, never lyric text or token timings. */
    fun wrap(
        text: CharSequence,
        paint: TextPaint,
        width: Int,
        minimumFill: Float,
        spacing: LyricTextAutospace.Result? = null,
        phraseSpans: IntArray = LyricPhraseMatcher.EMPTY_SPANS,
    ): CharSequence {
        if (text.isEmpty() || width <= 0) return text
        val source = spacing?.source ?: text.toString()
        fun display(offset: Int): Int = spacing?.displayOffset(offset) ?: offset
        val available = width.toFloat()
        var needsWrap = false
        paragraphs(source) { start, end, _ ->
            if (!needsWrap && desiredWidth(text, paint, display(start), display(end)) > available) needsWrap = true
        }
        if (!needsWrap) return text

        val output = SpannableStringBuilder()
        var insertedWrap = false
        paragraphs(source) { start, end, separatorEnd ->
            insertedWrap = appendParagraph(output, text, slice(source, start, end), paint, available, minimumFill,
                LyricPhraseWrapPlanner.sliceSpans(phraseSpans, start, end)) {
                display(start + it)
            } || insertedWrap
            output.append(text, display(end), display(separatorEnd))
        }
        if (!insertedWrap) return text
        // Explicit user phrases may require more rows than the unconstrained SIMPLE layout.
        // Retain the old line-budget safeguard when no custom phrase applies.
        return if (phraseSpans.isNotEmpty() || lineCount(output, paint, width) <= lineCount(text, paint, width)) output else text
    }

    /** Timed/ruby columns use the same production planner exercised by JVM unit tests. */
    fun planRows(
        columns: List<Column>,
        available: Float,
        source: String,
        minimumFill: Float,
        phraseSpans: IntArray = LyricPhraseMatcher.EMPTY_SPANS,
    ): List<RowRange> = LyricLineBreakPlanner.planRows(
        columns, available, source, minimumFill, boundaries(source), phraseSpans,
    )

    private fun appendParagraph(
        output: SpannableStringBuilder,
        text: CharSequence,
        source: String,
        paint: TextPaint,
        available: Float,
        minimumFill: Float,
        phraseSpans: IntArray,
        display: (Int) -> Int,
    ): Boolean {
        if (source.isEmpty() || desiredWidth(text, paint, display(0), display(source.length)) <= available) {
            output.append(text, display(0), display(source.length))
            return false
        }
        val analysis = boundaries(source)
        val offsets = LyricPhraseWrapPlanner.lineBreakOffsets(
            source = source,
            naturalBreaks = analysis.lines,
            characterBreaks = analysis.characters,
            spans = phraseSpans,
        ) { start, end -> desiredWidth(text, paint, display(start), display(end)) <= available }
        val rowEnds = LyricLineBreakPlanner.chooseEnds(
            offsets = offsets,
            available = available,
            minimumFill = minimumFill,
            analysis = analysis,
            measure = { start, end -> desiredWidth(text, paint, display(offsets[start]), display(offsets[end])) },
        )
        var start = 0
        for ((row, end) in rowEnds.withIndex()) {
            output.append(text, display(offsets[start]), display(offsets[end]))
            if (row < rowEnds.lastIndex) output.append('\n')
            start = end
        }
        return rowEnds.size > 1
    }


    private fun boundaries(source: String): Boundaries {
        boundaryCache.get(source)?.let { return it }
        val characters = offsets(BreakIterator.getCharacterInstance(Locale.ROOT), source)
        val lines = offsets(BreakIterator.getLineInstance(Locale.ROOT), source)
        val wordBreaks = BooleanArray(source.length + 1) { true }
        val words = BreakIterator.getWordInstance(Locale.ROOT).apply { setText(source) }
        var start = words.first()
        var end = words.next()
        while (end != BreakIterator.DONE) {
            if (words.ruleStatus != BreakIterator.WORD_NONE) wordBreaks.fill(false, start + 1, end)
            start = end
            end = words.next()
        }
        val preferred = wordBreaks.copyOf()
        val phrases = LyricPhraseSegmenter.spans(source)
        for (index in phrases.indices step 2) {
            preferred.fill(false, phrases[index] + 1, phrases[index + 1])
        }
        val result = Boundaries(
            lines, characters, wordBreaks, preferred, spaceBreaks(source, lines),
        )
        boundaryCache.put(source, result)
        return result
    }

    /** Both sides of one breakable source-space run map to the same logical break. This also
     * admits right-aligned column seams before leading spaces without moving token content. */
    private fun spaceBreaks(source: String, lines: IntArray): BooleanArray? {
        var result: BooleanArray? = null
        var offset = 0
        while (offset < source.length) {
            if (!isBreakableSpace(source[offset])) {
                offset++
                continue
            }
            val start = offset
            while (offset < source.length && isBreakableSpace(source[offset])) offset++
            if (start > 0 && offset < source.length && !isHardBreak(source[start - 1]) &&
                !isHardBreak(source[offset]) && lines.binarySearch(offset) >= 0) {
                val spaces = result ?: BooleanArray(source.length + 1).also { result = it }
                spaces.fill(true, start, offset + 1)
            }
        }
        return result
    }

    private fun isBreakableSpace(char: Char): Boolean = Character.isWhitespace(char) && !isHardBreak(char)

    private fun offsets(iterator: BreakIterator, source: String): IntArray {
        iterator.setText(source)
        val result = ArrayList<Int>()
        var offset = iterator.first()
        while (offset != BreakIterator.DONE) {
            result += offset
            offset = iterator.next()
        }
        return result.toIntArray()
    }

    private inline fun paragraphs(source: String, visit: (Int, Int, Int) -> Unit) {
        var start = 0
        var offset = 0
        while (offset < source.length) {
            if (!isHardBreak(source[offset])) {
                offset++
                continue
            }
            val end = offset++
            if (source[end] == '\r' && offset < source.length && source[offset] == '\n') offset++
            visit(start, end, offset)
            start = offset
        }
        visit(start, source.length, source.length)
    }

    private fun isHardBreak(char: Char): Boolean =
        char == '\n' || char == '\r' || char == '\u0085' || char == '\u2028' || char == '\u2029'

    private fun slice(source: String, start: Int, end: Int): String =
        if (start == 0 && end == source.length) source else source.substring(start, end)

    private fun desiredWidth(text: CharSequence, paint: TextPaint, start: Int, end: Int): Float =
        Layout.getDesiredWidth(text, start, end, paint).coerceAtLeast(0f)

    private fun lineCount(text: CharSequence, paint: TextPaint, width: Int): Int =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setTextDirection(TextDirectionHeuristics.ANYRTL_LTR)
            .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .setIncludePad(false)
            .build().lineCount
}
