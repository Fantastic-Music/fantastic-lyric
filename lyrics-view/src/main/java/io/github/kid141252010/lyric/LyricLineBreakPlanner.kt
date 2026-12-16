package io.github.kid141252010.lyric

/** Width-only line planning shared by plain text and timed/ruby columns. Never edits lyric models. */
internal object LyricLineBreakPlanner {
    data class RowRange(val start: Int, val endExclusive: Int)

    /** Source offsets are UTF-16 positions in the complete, unmodified voice text. */
    data class Column(val width: Float, val gapAfter: Float, val endOffset: Int, val mainLines: Int = 1)

    class Boundaries(
        val lines: IntArray,
        val characters: IntArray,
        val words: BooleanArray,
        val preferred: BooleanArray,
        val spaces: BooleanArray?,
    ) {
        val cacheUnits: Int get() = 2 * (lines.size + characters.size) + words.size + preferred.size + (spaces?.size ?: 0)
    }

    fun planRows(
        columns: List<Column>,
        available: Float,
        source: String,
        minimumFill: Float,
        analysis: Boundaries,
        phraseSpans: IntArray = LyricPhraseMatcher.EMPTY_SPANS,
    ): List<RowRange> {
        if (columns.isEmpty()) return emptyList()
        val offsets = IntArray(columns.size + 1)
        val widthPrefix = FloatArray(columns.size + 1)
        val gapPrefix = FloatArray(columns.size + 1)
        for (index in columns.indices) {
            offsets[index + 1] = columns[index].endOffset
            widthPrefix[index + 1] = widthPrefix[index] + columns[index].width
            gapPrefix[index + 1] = gapPrefix[index] + columns[index].gapAfter
        }
        fun measure(start: Int, end: Int): Float = widthPrefix[end] - widthPrefix[start] +
            if (end - start > 1) gapPrefix[end - 1] - gapPrefix[start] else 0f

        val oversizedPhrases = BooleanArray(phraseSpans.size / 2) { phrase ->
            val start = offsets.binarySearch(phraseSpans[phrase * 2])
            val end = offsets.binarySearch(phraseSpans[phrase * 2 + 1])
            val first = if (start >= 0) start else (-start - 2).coerceIn(0, columns.size)
            val last = if (end >= 0) end else (-end - 1).coerceIn(0, columns.size)
            measure(first, last) > available
        }
        fun phraseAllowsBreak(offset: Int): Boolean {
            val phrase = LyricPhraseWrapPlanner.containingPhrase(offset, phraseSpans)
            return phrase < 0 || oversizedPhrases[phrase]
        }
        val allowed = BooleanArray(offsets.size) { index ->
            val offset = offsets[index]
            index == 0 || index == columns.size ||
                (analysis.characters.binarySearch(offset) >= 0 &&
                    (analysis.lines.binarySearch(offset) >= 0 || analysis.spaces?.get(offset) == true ||
                        phraseSpans.binarySearch(offset) >= 0) && phraseAllowsBreak(offset))
        }
        val forced = BooleanArray(offsets.size)
        for (index in columns.indices) {
            for (offset in offsets[index] until offsets[index + 1]) {
                if (isHardBreak(source[offset])) {
                    forced[index + 1] = true
                    allowed[index + 1] = true
                    break
                }
            }
        }
        // Over-wide unbreakable runs admit extra grapheme-safe column seams, not smaller text.
        var previous = 0
        for (end in 1..columns.size) {
            if (!allowed[end]) continue
            if (measure(previous, end) > available) {
                for (index in previous + 1 until end) {
                    val offset = offsets[index]
                    if (analysis.characters.binarySearch(offset) >= 0 && phraseAllowsBreak(offset)) allowed[index] = true
                }
            }
            previous = end
        }
        val ends = chooseEnds(
            offsets = offsets,
            available = available,
            minimumFill = minimumFill,
            analysis = analysis,
            allowed = allowed,
            forced = forced,
            rowLines = if (columns.any { it.mainLines > 1 }) { start, end ->
                var count = 1
                for (index in start until end) count = maxOf(count, columns[index].mainLines)
                count
            } else null,
            measure = ::measure,
        )
        val rows = ArrayList<RowRange>(ends.size)
        var start = 0
        for (end in ends) {
            rows += RowRange(start, end)
            start = end
        }
        return rows
    }

    /** Preferred cuts must fit the remaining greedy budget after mandatory atomic boundaries. */
    fun chooseEnds(
        offsets: IntArray,
        available: Float,
        minimumFill: Float,
        analysis: Boundaries,
        allowed: BooleanArray? = null,
        forced: BooleanArray? = null,
        rowLines: ((Int, Int) -> Int)? = null,
        measure: (Int, Int) -> Float,
    ): IntArray {
        if (offsets.lastIndex == 0) return IntArray(0)
        val candidates = allowed?.let { flags ->
            IntArray(flags.count { it }).also { indices ->
                var size = 0
                for (index in flags.indices) if (flags[index]) indices[size++] = index
            }
        }
        fun item(index: Int): Int = candidates?.get(index) ?: index
        fun lines(start: Int, end: Int): Int = rowLines?.invoke(item(start), item(end)) ?: 1
        val last = candidates?.lastIndex ?: offsets.lastIndex
        val minimumWidth = available * minimumFill
        val farthest = IntArray(last + 1)
        val suffixLines = IntArray(last + 1)
        var hardEnd = last
        for (start in last - 1 downTo 0) {
            if (forced?.get(item(start + 1)) == true) hardEnd = start + 1
            var low = start + 1
            var high = hardEnd
            var fit = low // Even an over-wide grapheme/atomic group must advance.
            while (low <= high) {
                val end = (low + high) ushr 1
                if (measure(item(start), item(end)) <= available) {
                    fit = end
                    low = end + 1
                } else high = end - 1
            }
            farthest[start] = fit
            suffixLines[start] = lines(start, fit) + suffixLines[fit]
        }

        val ends = ArrayList<Int>()
        var remaining = suffixLines[0]
        var start = 0
        while (start < last) {
            val fit = farthest[start]
            var chosen = fit
            if (fit != last && forced?.get(item(fit)) != true) {
                var low = start + 1
                var high = fit
                while (low <= high) {
                    val end = (low + high) ushr 1
                    if (measure(item(start), item(end)) < minimumWidth) low = end + 1 else high = end - 1
                }
                var priority = 3
                for (end in fit downTo low) {
                    if (lines(start, end) + suffixLines[end] > remaining) continue
                    val offset = offsets[item(end)]
                    val candidatePriority = when {
                        analysis.spaces?.get(offset) == true -> 0
                        analysis.preferred[offset] -> 1
                        analysis.words[offset] -> 2
                        else -> 3
                    }
                    if (candidatePriority < priority) {
                        chosen = end
                        priority = candidatePriority
                        if (priority == 0) break
                    }
                }
            }
            ends += item(chosen)
            remaining -= lines(start, chosen)
            start = chosen
        }
        return ends.toIntArray()
    }

    private fun isHardBreak(char: Char): Boolean = char == '\n' || char == '\r' || char == '\u0085' ||
        char == '\u2028' || char == '\u2029'
}
