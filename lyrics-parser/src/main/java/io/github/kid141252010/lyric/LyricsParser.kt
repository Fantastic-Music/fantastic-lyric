package io.github.kid141252010.lyric

import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class LyricsFormat { TTML, LRC, YRC, QRC }

/**
 * For LRC/YRC, supply LRC translations and readings, optionally with YRC word readings.
 * For QRC/TTML, supply LRC or QRC translations and readings. A parsed annotation track replaces
 * the corresponding inline values on eligible voices, even if some lines cannot be paired.
 */
data class LyricsAnnotations(
    val translation: String = "",
    val pronunciation: String = "",
    val wordPronunciation: String = "",
)

object LyricsParser {
    /**
     * Parse plaintext on [Dispatchers.Default]. For TTML, supplying [annotations] also collects
     * backing voice boundaries for annotation alignment.
     * @throws IllegalArgumentException for invalid TTML, missing lines or incompatible word readings.
     */
    @JvmStatic
    suspend fun parse(
        content: String,
        format: LyricsFormat,
        language: String = Locale.getDefault().toLanguageTag(),
        annotations: LyricsAnnotations? = null,
    ): LyricSong = withContext(Dispatchers.Default) {
        val text = content.removePrefix("\uFEFF")
        val song = when (format) {
            LyricsFormat.TTML -> parseTtml(text, language, qrcBackgroundTiming = annotations != null)
            LyricsFormat.QRC -> QrcParser.parseMainLyrics(text)
            LyricsFormat.LRC, LyricsFormat.YRC -> parseTimedText(text, word = format == LyricsFormat.YRC)
        }
        require(song.lines.isNotEmpty()) { "No lyric lines in $format document" }
        if (annotations != null) {
            when (format) {
                LyricsFormat.TTML, LyricsFormat.QRC -> {
                    require(annotations.wordPronunciation.isBlank()) { "YRC readings require LRC or YRC lyrics" }
                    applyQrcAnnotations(song, annotations.pronunciation, annotations.translation)
                }
                LyricsFormat.LRC, LyricsFormat.YRC -> applyTimedTextAnnotations(song, annotations)
            }
        }
        song.toLyricSong()
    }
}
