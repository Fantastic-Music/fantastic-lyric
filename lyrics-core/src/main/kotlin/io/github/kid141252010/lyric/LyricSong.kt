package io.github.kid141252010.lyric

import kotlinx.serialization.Serializable

/** Milliseconds in the audio timeline. Candidate selection and TTML dialect parsing are separate from drawing. */
@Serializable
data class LyricSong(
    val timing: String = "None",
    val duration: Long = 0,
    val lines: List<LyricLine> = emptyList(),
    val credits: List<String> = emptyList(),
    val audioOffsets: Map<String, Long> = emptyMap(),
    val translationAutomatic: Boolean = false,
    val pronunciationAutomatic: Boolean = false,
    val declaredLanguage: String = "",
    val primaryLanguages: List<String> = emptyList(),
)

@Serializable
data class LyricLine(
    val begin: Long,
    val end: Long,
    val main: LyricVoice,
    val background: LyricVoice = LyricVoice(),
    val duetRightAligned: Boolean? = null,
    val narrow: Boolean = false,
    val paragraphBegin: Long? = null,
    val paragraphEnd: Long? = null,
    val backgroundBegin: Long? = null,
) {
    // A paragraph can start with either voice. Compare sung text, never the paragraph or its annotations.
    @kotlinx.serialization.Transient
    val upperBackingBegin: Long? = if (background.hasLyricText()) {
        val backing = background.firstSpanBegin() ?: backgroundBegin
        val lead = main.firstSpanBegin()
        if (backing != null && lead != null && backing < lead) backing else null
    } else null

    fun entryBegin(sourceBegin: Long = begin): Long = minOf(sourceBegin, upperBackingBegin ?: sourceBegin)
}

private fun LyricVoice.firstSpanBegin(): Long? {
    var first = Long.MAX_VALUE
    for (token in tokens) {
        if (token.isTimed && token.text.isNotBlank()) first = minOf(first, token.begin)
    }
    return first.takeUnless { it == Long.MAX_VALUE }
}

@Serializable
data class LyricVoice(
    val text: String = "",
    val tokens: List<LyricToken> = emptyList(),
    val translation: String = "",
    val pronunciation: String = "",
    val pronunciationLanguage: String = "",
    val agentName: String = "",
)

@Serializable
data class LyricToken(
    val begin: Long,
    val end: Long,
    val text: String,
    val spaceAfter: Boolean = false,
    val pronunciation: String = "",
    val ruby: List<LyricRubySegment> = emptyList(),
) {
    val isTimed: Boolean get() = begin != 0L || end != 0L
}

/** A reading above its token, timed in milliseconds on the same audio timeline. */
@Serializable
data class LyricRubySegment(
    val begin: Long,
    val end: Long,
    val text: String,
)

fun LyricVoice.hasLyricText(): Boolean = text.isNotBlank() || tokens.any { it.text.isNotBlank() }

private const val PINYIN_TRANSLITERATION_LANGUAGE = "zh-Latn-pinyin"

private fun String.isPinyinTransliterationLanguage(): Boolean =
    trimLyricSpace().equals(PINYIN_TRANSLITERATION_LANGUAGE, ignoreCase = true)

private fun LyricVoice.hasPronunciationContent(): Boolean =
    pronunciation.isNotEmpty() || tokens.any { it.pronunciation.isNotEmpty() || it.ruby.isNotEmpty() }

private fun LyricVoice.isPinyinTransliteration(): Boolean =
    pronunciationLanguage.isPinyinTransliterationLanguage() && hasPronunciationContent()

/** Drop pronunciation only when its own transliteration node is tagged as pinyin with an exact BCP-47 match. */
fun LyricSong.withoutPinyinTransliteration(): LyricSong {
    if (lines.none { it.main.isPinyinTransliteration() || it.background.isPinyinTransliteration() }) return this
    var remaining = false
    val filtered = lines.map { line ->
        val main = line.main.withoutPinyinTransliteration()
        val background = line.background.withoutPinyinTransliteration()
        remaining = remaining || main.hasPronunciationContent() || background.hasPronunciationContent()
        line.copy(main = main, background = background)
    }
    return copy(lines = filtered, pronunciationAutomatic = pronunciationAutomatic && remaining)
}

private fun LyricVoice.withoutPinyinTransliteration(): LyricVoice {
    if (!isPinyinTransliteration()) return this
    return copy(
        pronunciation = "",
        tokens = tokens.map { token ->
            if (token.pronunciation.isEmpty() && token.ruby.isEmpty()) token
            else token.copy(pronunciation = "", ruby = emptyList())
        },
    )
}
