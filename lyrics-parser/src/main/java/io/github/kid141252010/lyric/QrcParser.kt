package io.github.kid141252010.lyric

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Plaintext QRC rows, optionally wrapped in the original XML envelope. */
internal object QrcParser {
    private const val MAX_ROWS = 768
    private const val MAX_SEGMENTS = 256
    private val qrcRow = Regex("\\[([0-9]+),([0-9]+)]")
    private val marker = Regex("\\(([^()]*)\\)")
    private val tuple = Regex("([0-9]+),([0-9]+)")
    private val cdata = Regex("<!\\[CDATA\\[([\\s\\S]*?)]]>")
    private val tag = Regex("<[^>]*>")

    /**
     * Pass plain text through. For XML-like input, prefer the first CDATA section, then
     * `LyricContent`. Otherwise strip tag-shaped spans and decode entities as a best effort.
     */
    fun unwrapEnvelope(text: String): String {
        if (!text.trimStart().startsWith("<")) return text
        cdata.find(text)?.let { return it.groupValues[1] }
        val raw = lyricContentRaw(text) ?: return decodeEntities(tag.replace(text, " "))
        // Cut before decoding so an escaped less-than sign remains part of the lyric.
        val cut = raw.indexOf('<')
        return decodeEntities(if (cut >= 0) raw.substring(0, cut) else raw)
    }

    /** Use line timing if no row retains timed tokens. */
    suspend fun parseMainLyrics(text: String): ParsedSong {
        val source = unwrapEnvelope(text)
        val context = currentCoroutineContext()
        val rows = ArrayList<ParsedLine>()
        val matches = qrcRow.findAll(source).iterator()
        var next = if (matches.hasNext()) matches.next() else null
        var lastEnd = 0L
        while (next != null && rows.size < MAX_ROWS) {
            context.ensureActive()
            val row = next
            next = if (matches.hasNext()) matches.next() else null
            val begin = row.groupValues[1].toLongOrNull()?.takeIf { it.valid() } ?: continue
            val length = row.groupValues[2].toLongOrNull()?.takeIf { it.valid() } ?: continue
            val end = begin + length
            if (!end.valid()) continue
            val body = source.substring(row.range.last + 1, next?.range?.first ?: source.length)
            val tokens = ArrayList<ParsedToken>()
            val parts = StringBuilder(body.length)
            var cursor = 0
            for (match in marker.findAll(body)) {
                val segment = body.substring(cursor, match.range.first)
                parts.append(segment)
                val value = match.groupValues[1]
                val timing = tuple.matchEntire(value)
                if (timing != null) {
                    val start = timing.groupValues[1].toLongOrNull()?.takeIf { it.valid() }
                    val duration = timing.groupValues[2].toLongOrNull()?.takeIf { it.valid() }
                    if (start != null && duration != null && (start + duration).valid() && tokens.size <= MAX_SEGMENTS) {
                        tokens.appendQrcSegment(start, start + duration, segment)
                    }
                } else if (',' !in value) {
                    parts.append(match.value)
                }
                cursor = match.range.last + 1
            }
            val tail = body.substring(cursor)
            parts.append(tail)
            if (tokens.isNotEmpty() && tail.isNotEmpty()) {
                val last = tokens.last()
                tokens[tokens.lastIndex] = last.copy(text = last.text + tail)
            }
            val value = parts.toString().collapseLyricSpace().trimLyricSpace()
            if (value.isEmpty()) continue
            val kept = if (tokens.size > MAX_SEGMENTS) emptyList() else tokens
            rows.add(ParsedLine(begin, end, ParsedVoice(value, kept)))
            lastEnd = maxOf(lastEnd, end)
        }
        rows.sortBy { it.begin }
        val timing = if (rows.any { it.main.tokens.isNotEmpty() }) "Word" else "Line"
        return ParsedSong(timing, lastEnd, rows)
    }

    private fun Long.valid(): Boolean = this in 0..MAX_SAFE_LYRIC_INTEGER
}

internal fun MutableList<ParsedToken>.appendQrcSegment(begin: Long, end: Long, segment: String) {
    if (segment.isEmpty()) return
    if (segment.isLyricBlank()) {
        // Fold a timed space into the previous token so it does not count as a sung segment.
        val previous = lastOrNull() ?: return
        if (!previous.spaceAfter) this[lastIndex] = previous.copy(text = previous.text + " ", spaceAfter = true)
        return
    }
    add(ParsedToken(begin, end, segment, spaceAfter = segment.last().isLyricSpace()))
}
