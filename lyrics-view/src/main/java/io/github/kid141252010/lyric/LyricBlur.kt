package io.github.kid141252010.lyric

import android.graphics.RenderEffect
import android.graphics.Shader
import androidx.annotation.RequiresApi
import kotlin.math.roundToInt

/** Distances are document ordinals; radii deliberately stay in physical pixels. */
internal object LyricBlur {
    const val MAX_RADIUS = 32

    fun radius(distance: Int): Float = when {
        distance <= -3 -> 18f
        distance == -2 -> 13f
        distance == -1 -> 9f
        distance == 0 -> 0f
        distance == 1 -> 4f
        distance == 2 -> 9f
        distance == 3 -> 13f
        else -> 18f
    }

    fun offset(radius: Float, offsetPx: Int): Float =
        if (radius <= 0f) 0f else (radius + offsetPx).coerceIn(0f, MAX_RADIUS.toFloat())
}

/** Owned by a logical row, not its recycled View. Equal targets never restart the transition. */
internal class LyricBlurTransition {
    var initialized = false
        private set
    private var start = 0f
    private var target = 0f
    private var startedAt = 0L
    private var moving = false
    private var sampled = 0f

    fun retarget(value: Float, now: Long, snap: Boolean, followMove: Boolean = false) {
        if (!initialized || snap) {
            initialized = true
            moving = false
            start = value
            target = value
            startedAt = now
        } else if (target != value || followMove) {
            start = if (moving) sampled else valueAt(now)
            sampled = start
            moving = followMove && start != value
            target = value
            startedAt = now
        }
    }

    private fun valueAt(now: Long): Float = start + (target - start) *
        LyricMotion.fraction(now - startedAt, LyricMotion.blurTransitionMs)

    fun radius(now: Long, progress: Float): Int {
        if (moving && progress >= 1f) {
            // A missing trajectory also reports 1. Use the timed transition if no travel was drawn.
            if (sampled == start) startedAt = now else start = target
            moving = false
        }
        sampled = if (moving) start + (target - start) * progress else valueAt(now)
        return sampled.roundToInt().coerceIn(0, LyricBlur.MAX_RADIUS)
    }

    fun running(now: Long): Boolean = initialized && !moving && start != target &&
        now - startedAt < LyricMotion.blurTransitionMs

    fun reset() { initialized = false }
}

/** One bounded cache per lyric surface; no effect construction in settled animation frames. */
@RequiresApi(31)
internal class LyricBlurEffects {
    private val effects = arrayOfNulls<RenderEffect>(LyricBlur.MAX_RADIUS + 1)

    fun effect(radius: Int): RenderEffect? {
        if (radius == 0) return null
        return effects[radius] ?: RenderEffect.createBlurEffect(
            radius.toFloat(), radius.toFloat(), Shader.TileMode.DECAL,
        ).also { effects[radius] = it }
    }
}
