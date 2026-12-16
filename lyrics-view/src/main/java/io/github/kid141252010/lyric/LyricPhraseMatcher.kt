package io.github.kid141252010.lyric

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Immutable phrase trie. Spans are UTF-16 offsets into the untouched lyric. */
class LyricPhraseMatcher private constructor(private val root: Node) {
    private class Node {
        val children = HashMap<Char, Node>()
        var terminal = false
    }

    internal class Matches(private val byText: Map<String, IntArray>) {
        fun spans(source: String, start: Int = 0, end: Int = source.length): IntArray =
            LyricPhraseWrapPlanner.sliceSpans(byText[source] ?: EMPTY_SPANS, start, end)
    }

    internal suspend fun prepare(song: LyricSong): Matches {
        val byText = HashMap<String, IntArray>()
        val visited = HashSet<String>()
        fun add(text: String) {
            if (text.isEmpty() || !visited.add(text)) return
            val spans = findSpans(text)
            if (spans.isNotEmpty()) byText[text] = spans
        }
        fun addVoice(voice: LyricVoice) {
            add(voice.text)
            add(voice.translation)
            add(voice.pronunciation)
            add(voice.agentName)
            if (voice.tokens.isNotEmpty()) {
                add(buildString {
                    for (token in voice.tokens) {
                        append(token.text)
                        if (token.spaceAfter) append(' ')
                    }
                })
                add(buildString { for (token in voice.tokens) append(token.pronunciation) })
            }
        }
        for (line in song.lines) {
            currentCoroutineContext().ensureActive()
            addVoice(line.main)
            addVoice(line.background)
        }
        return Matches(byText)
    }

    private fun findSpans(text: String): IntArray {
        if (root.children.isEmpty() || text.isEmpty()) return EMPTY_SPANS
        val spans = ArrayList<Int>()
        var start = 0
        while (start < text.length) {
            val first = root.children[text[start].lowercaseChar()]
            if (first == null || !hasWordBoundaryBefore(text, start)) {
                start += Character.charCount(text.codePointAt(start))
                continue
            }
            var node: Node = first
            var cursor = start + 1
            var longestEnd = -1
            if (node.terminal && hasWordBoundaryAfter(text, cursor)) longestEnd = cursor
            while (cursor < text.length) {
                val next = node.children[text[cursor].lowercaseChar()] ?: break
                node = next
                cursor++
                if (node.terminal && hasWordBoundaryAfter(text, cursor)) longestEnd = cursor
            }
            if (longestEnd > start) {
                spans += start
                spans += longestEnd
                start = longestEnd
            } else {
                start += Character.charCount(text.codePointAt(start))
            }
        }
        return if (spans.isEmpty()) EMPTY_SPANS else spans.toIntArray()
    }

    private fun hasWordBoundaryBefore(text: String, offset: Int): Boolean =
        offset == 0 || !isLatinWordCharacter(Character.codePointAt(text, offset)) ||
            !isLatinWordCharacter(Character.codePointBefore(text, offset))

    private fun hasWordBoundaryAfter(text: String, offset: Int): Boolean =
        offset == text.length || !isLatinWordCharacter(Character.codePointBefore(text, offset)) ||
            !isLatinWordCharacter(Character.codePointAt(text, offset))

    private fun isLatinWordCharacter(codePoint: Int): Boolean = when (Character.getType(codePoint)) {
        Character.NON_SPACING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt() -> true
        else -> codePoint == '_'.code || Character.isDigit(codePoint) ||
            (Character.isLetter(codePoint) && Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.LATIN)
    }

    companion object {
        internal val EMPTY_SPANS = IntArray(0)
        internal val EMPTY = LyricPhraseMatcher(Node())

        fun build(phrases: List<String>): LyricPhraseMatcher {
            if (phrases.isEmpty()) return EMPTY
            val root = Node()
            for (phrase in phrases) {
                if (phrase.isEmpty()) continue
                var node = root
                for (char in phrase) node = node.children.getOrPut(char.lowercaseChar(), ::Node)
                node.terminal = true
            }
            return if (root.children.isEmpty()) EMPTY else LyricPhraseMatcher(root)
        }
    }
}

/** Pure boundary helpers shared by plain-text and timed-token layout. */
internal object LyricPhraseWrapPlanner {
    fun lineBreakOffsets(
        source: String,
        naturalBreaks: IntArray,
        characterBreaks: IntArray,
        spans: IntArray = LyricPhraseMatcher.EMPTY_SPANS,
        fits: (start: Int, end: Int) -> Boolean,
    ): IntArray {
        val candidates = java.util.TreeSet<Int>()
        candidates += 0
        candidates += source.length
        for (offset in naturalBreaks) {
            if (characterBreaks.binarySearch(offset) >= 0 && !isInsidePhrase(offset, spans)) candidates += offset
        }
        for (index in spans.indices step 2) {
            val start = spans[index]
            val end = spans[index + 1]
            if (characterBreaks.binarySearch(start) >= 0) candidates += start
            if (characterBreaks.binarySearch(end) >= 0) candidates += end
            if (!fits(start, end)) {
                var character = characterBreaks.binarySearch(start) + 1
                while (character >= 0 && character < characterBreaks.size && characterBreaks[character] < end) {
                    candidates += characterBreaks[character++]
                }
            }
        }
        val legal = candidates.toIntArray()
        for (index in 0 until legal.lastIndex) {
            val start = legal[index]
            val end = legal[index + 1]
            if (fits(start, end)) continue
            var character = characterBreaks.binarySearch(start) + 1
            while (character >= 0 && character < characterBreaks.size && characterBreaks[character] < end) {
                val offset = characterBreaks[character++]
                if (!isInsidePhrase(offset, spans)) candidates += offset
            }
        }
        return candidates.toIntArray()
    }

    fun sliceSpans(spans: IntArray, start: Int, end: Int): IntArray {
        if (spans.isEmpty() || start == end) return LyricPhraseMatcher.EMPTY_SPANS
        if (start == 0 && end >= spans.last()) return spans
        val clipped = ArrayList<Int>()
        for (index in spans.indices step 2) {
            if (spans[index] >= end) break
            if (spans[index + 1] <= start) continue
            clipped += maxOf(start, spans[index]) - start
            clipped += minOf(end, spans[index + 1]) - start
        }
        return if (clipped.isEmpty()) LyricPhraseMatcher.EMPTY_SPANS else clipped.toIntArray()
    }

    fun isInsidePhrase(offset: Int, spans: IntArray): Boolean = containingPhrase(offset, spans) >= 0

    fun containingPhrase(offset: Int, spans: IntArray): Int {
        var low = 0
        var high = spans.size / 2 - 1
        while (low <= high) {
            val middle = (low + high) ushr 1
            val start = spans[middle * 2]
            val end = spans[middle * 2 + 1]
            when {
                offset <= start -> high = middle - 1
                offset >= end -> low = middle + 1
                else -> return middle
            }
        }
        return -1
    }
}
