package io.github.kid141252010.lyric

import android.view.animation.PathInterpolator
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Shared lyric timing, typography, and animation curves. */
internal object LyricMotion {
    val line = PathInterpolator(.4f, .1f, 0f, 1f)
    val emphasis = PathInterpolator(.25f, .1f, .25f, 1f)
    val retirement = PathInterpolator(.39f, .575f, .565f, 1f)
    val dotProgress = PathInterpolator(0f, .25f, 1f, .58f)
    val dotExit = PathInterpolator(.25f, 0f, 1f, .2f)
    const val wordLeadMs = 100L
    const val featherDp = 30f
    const val glowDp = 5f
    const val liftDp = -.75f
    const val foreground = 240
    const val background = 89
    const val waiting = 46
    const val staticMainSp = 20f
    const val staticLineHeightSp = 26f
    const val karaokeMainSp = 34f
    const val backgroundSp = 22f
    const val karaokePronunciationSp = 20f
    const val backgroundPronunciationSp = 14f
    const val pronunciationRowPaddingDp = 8f
    const val secondaryTextAlpha = 115 // Credits and attribution use a separate opacity from translations.
    const val staticTranslationColor = 0x99ebebf5.toInt()
    const val staticTranslationAlpha = staticTranslationColor ushr 24
    const val mainAnnotationTrackingEm = -46f / 2048f
    const val backgroundAnnotationTrackingEm = -22f / 2048f // 14sp
    const val staticTranslationTrackingEm = -32f / 2048f // 15sp
    const val karaokeTranslationSp = 20f
    const val backgroundTranslationSp = 14f
    const val staticTranslationSp = 15f
    const val karaokeTranslationMarginDp = 10f
    const val backgroundTranslationMarginDp = 2f
    const val staticTranslationMarginDp = 4f
    const val scaleEnterDelayMs = 150L
    const val scaleEnterMs = 500L
    const val scaleExitDelayMs = 50L
    const val scaleExitMs = 350L
    const val lineAlphaEnterDelayMs = 250L
    const val lineAlphaEnterMs = 250L
    const val lineAlphaExitMs = 150L
    const val backingEnterMs = 500L // Independent backing height, scale and alpha.
    const val backingExitScaleMs = 500L
    const val backingExitAlphaMs = 250L
    const val backingScale = .9f
    const val interludeMinimum = 7000L
    private const val dotPulseMs = 4000L
    const val dotGrowMs = 550L
    const val dotFadeMs = 250L
    const val dotExitMs = dotGrowMs + dotFadeMs
    val dotRowExitMs = maxOf(scaleExitDelayMs + scaleExitMs, lineAlphaEnterMs)
    const val normalScale = .98f
    const val blurTransitionMs = 300L
    const val followRestoreMs = 2_000L
    /** Rows returning after the reader let go travel slower than a playback-driven line change. */
    const val followReturnMs = 650L
    // The word lift envelope decays to 1% at liftSettleMs; baseline snapping leaves only a few whole-pixel steps.
    private const val damping = .93
    private const val liftSettleMs = 700L
    private val omega = ln(100.0) / (damping * liftSettleMs / 1000.0) // unit mass
    private val frequency = omega * sqrt(1.0 - damping * damping)

    fun fraction(elapsed: Long, duration: Long): Float =
        if (duration <= 0) { if (elapsed >= 0) 1f else 0f } else (elapsed.toFloat() / duration).coerceIn(0f, 1f)

    fun lineDuration(gap: Long): Long = (520 + (gap.coerceIn(200, 750) - 200) * (80f / 550)).roundToInt().toLong()

    /** Signed row offset from the move's timing anchor. */
    fun stagger(distance: Int): Long = 50L * distance

    fun playbackStagger(position: Int, pivot: Int, first: Int, start: Long, earliest: Long): Long =
        maxOf(stagger(maxOf(position, first) - pivot), earliest - start)

    private const val lineSettle = 9.23 // (1 + u) * e^-u leaves 1e-3 of the distance

    enum class FocusMotion { NONE, ENTER, EXIT }

    /** One trajectory per row, including the velocity carried into its next target. */
    class LineMove {
        var position = 0f
            private set
        private var velocity = 0.0
        private var target = 0f
        private var offset = 0.0
        private var backingShare = 0.0
        private var progressFrom = 0f
        private var initialVelocity = 0.0
        private var stiffness = 0.0
        private var startAt = Long.MIN_VALUE
        private var endAt = Long.MIN_VALUE
        private var nextTarget = 0f
        private var nextStart = Long.MAX_VALUE
        private var nextEnd = 0L
        private var nextBackingShare = 0.0

        fun reset(visualTop: Float) {
            target = visualTop
            position = visualTop
            velocity = 0.0
            offset = 0.0
            backingShare = 0.0
            progressFrom = 0f
            startAt = Long.MIN_VALUE
            endAt = Long.MIN_VALUE
            nextStart = Long.MAX_VALUE
        }

        fun rebase(top: Float, now: Long) {
            if (nextStart != Long.MAX_VALUE) {
                nextTarget = top
                return
            }
            if (target == top) return
            if (now < endAt) refit(top, now, endAt) else target = top
        }

        // A height change must not apply the new destination retroactively to elapsed frames.
        private fun refit(top: Float, now: Long, end: Long) {
            sampleSpring(now)
            progressFrom = progress(position)
            startSpring(top, now, end)
        }

        fun shiftTime(delta: Long) {
            if (startAt != Long.MIN_VALUE) {
                startAt += delta
                endAt += delta
            }
            if (nextStart != Long.MAX_VALUE) {
                nextStart += delta
                nextEnd += delta
            }
        }

        /** Revise the deadline for the existing target without replaying its start. */
        fun reschedule(start: Long, end: Long, now: Long) {
            if (nextStart != Long.MAX_VALUE) {
                nextStart = maxOf(start, now)
                nextEnd = end
            } else if (now < endAt && end != endAt && offset != 0.0) {
                refit(target, now, end)
            }
        }

        fun retarget(
            top: Float, visualTop: Float, start: Long, end: Long, now: Long, backingShare: Double,
            keepEarlierStart: Boolean, replacePendingTiming: Boolean,
        ) {
            if (nextStart != Long.MAX_VALUE && nextTarget == top) {
                if (replacePendingTiming) reschedule(start, end, now)
                return
            }
            if (nextStart <= now) beginNext()
            // A newer playback target can supersede an unstarted trailing row, but cannot keep delaying it.
            val handoff = if (keepEarlierStart) minOf(nextStart, start) else start
            nextStart = Long.MAX_VALUE
            if (target == top && (now < endAt || visualTop == top)) return
            if (handoff <= now) {
                // Preserve the actual screen position captured before RecyclerView reflowed the row.
                position = visualTop
                this.backingShare = backingShare
                startSpring(top, now, end)
                progressFrom = 0f
            } else {
                nextTarget = top
                nextStart = handoff
                nextEnd = end
                nextBackingShare = backingShare
            }
        }

        fun sample(now: Long): Boolean {
            if (now >= nextStart) beginNext()
            sampleSpring(now)
            return nextStart != Long.MAX_VALUE || (now < endAt && offset != 0.0)
        }

        // A collapsing backing can still occupy layout space above the playback slot.
        fun progress(visualTop: Float): Float = when {
            nextStart != Long.MAX_VALUE -> 0f
            offset == 0.0 -> 1f
            else -> progressFrom + (1f - progressFrom) * (1f - (visualTop - target) / offset.toFloat()).coerceIn(0f, 1f)
        }

        private fun beginNext() {
            val start = maxOf(nextStart, startAt)
            sampleSpring(start)
            backingShare = nextBackingShare
            startSpring(nextTarget, start, nextEnd)
            progressFrom = 0f
            nextStart = Long.MAX_VALUE
        }

        private fun startSpring(top: Float, start: Long, end: Long) {
            offset = (position - top).toDouble()
            initialVelocity = velocity
            startAt = start
            endAt = maxOf(start, end)
            stiffness = springStiffness()
            target = top
        }

        // Only the spring carries the inherited velocity. Bound it against its own distance.
        private val springOffset: Double get() = offset * (1.0 - backingShare)

        private fun springStiffness(): Double = if (offset == 0.0 || endAt == startAt) 0.0 else
            maxOf(lineSettle / (endAt - startAt), -initialVelocity / springOffset)

        private fun sampleSpring(now: Long) {
            if (now >= endAt || offset == 0.0) {
                position = target
                velocity = 0.0
                return
            }
            val elapsed = (now - startAt).coerceAtLeast(0L).toDouble()
            val remaining = (endAt - now).toDouble()
            // Run the same spring up to its last time constant, then finish at rest at the deadline.
            val tail = ((1.0 / stiffness) - remaining).coerceAtLeast(0.0) / remaining
            val time = elapsed + tail * tail * remaining
            val decay = exp(-stiffness * time)
            val spring = springOffset
            val slope = initialVelocity + stiffness * spring
            val displacement = spring + slope * time
            var distance = displacement * decay
            velocity = (slope - stiffness * displacement) * decay * (1.0 + tail * (2.0 + tail))
            if (backingShare > 0.0) {
                // Spread the extra travel over the whole interval with zero speed at both ends.
                // The incoming row and its followers share this profile to preserve their spacing.
                val duration = (endAt - startAt).toDouble()
                val u = elapsed / duration
                val rest = remaining / duration
                val backing = offset - spring
                distance += backing * rest * rest * (1.0 + 2.0 * u)
                velocity -= backing * 6.0 * u * rest / duration
            }
            position = (target + distance).toFloat()
        }
    }

    internal inline fun sampleLiftSpring(
        elapsed: Long,
        withVelocity: Boolean,
        consume: (remaining: Double, velocityPerSecond: Double) -> Unit,
    ) {
        if (elapsed <= 0L) {
            consume(1.0, 0.0)
            return
        }
        val time = elapsed / 1000.0
        val a = exp(-damping * omega * time)
        val b = frequency * time
        val s = sin(b)
        val remaining = a * (cos(b) + damping * omega / frequency * s)
        val velocity = if (withVelocity) -a * omega * omega / frequency * s else 0.0
        consume(remaining, velocity)
    }

    fun lift(elapsed: Long): Float {
        if (elapsed <= 0) return 0f
        var result = 0f
        sampleLiftSpring(elapsed, withVelocity = false) { remaining, _ ->
            result = liftDp * (1.0 - remaining).toFloat()
        }
        return result
    }

    fun attackDelay(duration: Long, index: Int, count: Int): Long =
        (minOf(.4f * duration / count, 400f) * index).roundToInt().toLong()

    /** Release starts before a long attack necessarily completes. Its source is the value at release, not the peak. */
    fun envelope(elapsed: Long, duration: Long, index: Int, count: Int): Float {
        val attack = minOf(duration, 3000)
        val offset = attackDelay(duration, index, count)
        val t = elapsed - offset
        if (t <= 0 || attack <= 0) return 0f
        val release = (index * minOf(.4f * duration / count, 400f) + 2f * duration / count).roundToInt() - offset
        val start = emphasis.getInterpolation(fraction(minOf(t, release), attack))
        return start * (1f - emphasis.getInterpolation(fraction(t - release, attack)))
    }

    /** Fraction of the feather carried into the next word on the same row. */
    fun featherExtension(hasWrapScript: Boolean, grouped: Boolean, length: Int, total: Int,
        pairedExpansion: Boolean): Float = when {
        hasWrapScript && !pairedExpansion -> 0f
        grouped -> if (length <= 2) .25f else .12f
        total <= 2 -> .5f
        else -> .25f
    }

    // Full sample table for the interlude pulse curve.
    private val pulse = floatArrayOf(
        0f, .0005f, .002f, .004f, .007f, .01f, .0138f, .02f, .026f, .032f, .039f,
        .048f, .058f, .071f, .086f, .102f, .119f, .135f, .153f, .172f, .194f,
        .215f, .234f, .257f, .279f, .299f, .32f, .34f, .358f, .373f, .389f,
        .404f, .418f, .43f, .44f, .45f, .458f, .466f, .473f, .479f, .483f,
        .4875f, .491f, .494f, .496f, .498f, .499f, .4995f, .5f, .5005f, .502f,
        .504f, .507f, .51f, .5138f, .52f, .526f, .532f, .539f, .548f, .558f,
        .571f, .586f, .602f, .619f, .635f, .653f, .672f, .694f, .715f, .734f,
        .757f, .779f, .799f, .82f, .84f, .858f, .873f, .889f, .904f, .918f,
        .93f, .94f, .95f, .958f, .966f, .973f, .979f, .983f, .9875f, .991f,
        .994f, .996f, .998f, .999f, .9995f, 1f,
    )

    fun dotScale(elapsed: Long): Float {
        val index = (elapsed.coerceAtLeast(0L) % dotPulseMs).toFloat() / dotPulseMs * pulse.lastIndex
        val lower = index.toInt().coerceAtMost(pulse.lastIndex - 1)
        val sample = pulse[lower] + (pulse[lower + 1] - pulse[lower]) * (index - lower)
        return 1f + .4f * minOf(sample, 1f - sample)
    }
}
