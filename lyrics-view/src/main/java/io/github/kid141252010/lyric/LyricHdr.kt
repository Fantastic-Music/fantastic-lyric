package io.github.kid141252010.lyric

import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import kotlin.math.roundToInt

/** Linear SDR white is 1 in the floating-point lyric layer. */
internal class LyricHdr {
    private val gradient = LinearGradient(0f, 0f, 1f, 0f, Color.WHITE, Color.TRANSPARENT, Shader.TileMode.CLAMP)
    private val transform = Matrix()
    private val mask = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }

    fun sweepMask(coverage: Float, lit: Boolean, bright: Float, frontier: Float): Paint {
        if (lit) {
            mask.shader = null
        } else {
            transform.setScale(frontier - bright, 1f)
            transform.postTranslate(bright, 0f)
            gradient.setLocalMatrix(transform)
            mask.shader = gradient
        }
        mask.alpha = (255 * coverage).roundToInt()
        return mask
    }

    companion object {
        const val HIGHLIGHT = 1.8f
        const val GLOW = 1.95f
        val linear = ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB)
        val white = Color.pack(HIGHLIGHT, HIGHLIGHT, HIGHLIGHT, 1f, linear)
        fun shadow(alpha: Float) = Color.pack(GLOW, GLOW, GLOW, alpha, linear)
    }
}
