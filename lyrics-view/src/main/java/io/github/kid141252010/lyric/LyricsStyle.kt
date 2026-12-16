package io.github.kid141252010.lyric

import android.graphics.Color
import android.graphics.Typeface
import androidx.annotation.ColorInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Sizes are in sp; fontWeight = 0 retains the weight of each text role.
 * White text uses additive blending on a dark surface and optionally HDR (Android 14+).
 * Other opaque colors use ordinary SDR compositing so dark text works on light backgrounds.
 */
data class LyricsStyle(
    val showTranslation: Boolean = true,
    val showPronunciation: Boolean = false,
    val showAgentNames: Boolean = true,
    val enableBlur: Boolean = true,
    val blurOffsetPx: Int = 0,
    val enableGlow: Boolean = true,
    val enableHdr: Boolean = false,
    val accelerateTail: Boolean = true,
    val mainSizeSp: Float = LyricMotion.karaokeMainSp,
    val backingSizeSp: Float = LyricMotion.backgroundSp,
    val typeface: Typeface = Typeface.DEFAULT,
    val fontWeight: Int = 0,
    @ColorInt val textColor: Int = Color.WHITE,
    val minimumFillPercent: Int = 55,
    val phrases: LyricPhraseMatcher? = null,
) {
    init {
        require(mainSizeSp.isFinite() && mainSizeSp > 0f)
        require(backingSizeSp.isFinite() && backingSizeSp > 0f)
        require(fontWeight == 0 || fontWeight in 100..900)
        require(minimumFillPercent in 30..100)
        require(blurOffsetPx in -10..10)
        require(Color.alpha(textColor) == 255) { "Provide an opaque color; lyric masks control opacity" }
    }

    internal companion object {
        val Default = LyricsStyle()
    }
}

/** Optional pre-layout warmup for large songs; never depends on a player or a View. */
suspend fun LyricSong.prepareLayout() = withContext(Dispatchers.Default) {
    LyricTextWrapEngine.prepare(this@prepareLayout)
}
