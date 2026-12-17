package io.github.kid141252010.lyric

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderNode
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableWrapper
import android.icu.text.BreakIterator
import android.os.Build
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import java.text.Bidi
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Paints a wrapped row, masking glyphs and their glow together. */
internal class LyricInkView(context: Context) : View(context) {
    /** Playback and mask-clock progress belong to the logical row, not a recycled View. */
    internal class SweepState {
        var active = false
            private set
        private var startedThrough = Long.MIN_VALUE
        var settledThrough = Long.MIN_VALUE
            private set
        var playbackGeneration = 0
            private set
        private var naturalBegin = Long.MAX_VALUE
        var naturalEnd = Long.MIN_VALUE
            private set
        private var completionDeadline = Long.MAX_VALUE
        private var acceleratedThrough = Long.MIN_VALUE
        private var segmentInputStart = Long.MIN_VALUE
        private var segmentMaskStart = Long.MIN_VALUE
        private var lastSweepInput = Long.MIN_VALUE
        var liftRate = 1.0
            private set

        fun activate(time: Long): Boolean {
            // A backwards output correction may revisit an old presentation group, not restart it.
            if (active || (settledThrough != Long.MIN_VALUE && time <= settledThrough)) return false
            active = true
            startedThrough = time
            settledThrough = Long.MIN_VALUE
            completionDeadline = Long.MAX_VALUE
            acceleratedThrough = Long.MIN_VALUE
            segmentInputStart = time
            segmentMaskStart = time
            lastSweepInput = time
            liftRate = 1.0
            return true
        }

        /** Deadline on the lead-adjusted input clock. MAX_VALUE disables tail compression. */
        fun completeBy(time: Long) {
            if (!active || completionDeadline == time) return
            // Disabling mid-tail keeps the last visible frontier, but stops compression immediately.
            if (time == Long.MAX_VALUE) liftRate = 1.0 else reanchor(lastSweepInput)
            completionDeadline = time
        }

        // Match addTimedVoice/sealSweepRows before any holder exists. Paired readings
        // share their base time, while each visible ruby segment has its own clock.
        private fun collectVoiceTiming(voice: LyricVoice, pronunciation: Boolean): Long {
            var begin = Long.MAX_VALUE
            var bodyEnd = Long.MIN_VALUE
            var rubyEnd = Long.MIN_VALUE
            for (token in voice.tokens) {
                if (token.text.isBlank()) continue
                if (token.isTimed) {
                    begin = minOf(begin, token.begin)
                    bodyEnd = maxOf(bodyEnd, token.begin, token.end)
                }
                if (pronunciation) for (ruby in token.ruby) {
                    if ((ruby.begin != 0L || ruby.end != 0L) && ruby.text.isNotBlank()) {
                        begin = minOf(begin, ruby.begin)
                        rubyEnd = maxOf(rubyEnd, ruby.begin, ruby.end)
                    }
                }
            }
            // A voice without a timed body never creates animated cells, even with ruby.
            if (bodyEnd == Long.MIN_VALUE) return bodyEnd
            naturalBegin = minOf(naturalBegin, begin)
            return maxOf(bodyEnd, rubyEnd)
        }

        fun updateTiming(line: LyricLine, pronunciation: Boolean) {
            naturalBegin = Long.MAX_VALUE
            val time = maxOf(collectVoiceTiming(line.main, pronunciation), collectVoiceTiming(line.background, pronunciation))
            if (naturalEnd == time) return
            if (active) reanchor(lastSweepInput)
            naturalEnd = time
        }

        fun canLead(position: Long): Boolean = settledThrough == Long.MIN_VALUE &&
            position + LyricMotion.wordLeadMs >= naturalBegin

        private fun reanchor(time: Long) {
            val currentMask = maskTime(time)
            segmentInputStart = time
            segmentMaskStart = currentMask
        }

        fun maskTime(time: Long): Long {
            lastSweepInput = time
            var mapped = time
            if (active && naturalEnd != Long.MIN_VALUE && completionDeadline != Long.MAX_VALUE &&
                naturalEnd > completionDeadline) {
                // The rushed tail is as long as the overshoot it has to absorb, so its start follows the
                // remaining time against the natural timing instead of a fixed number of trailing spans.
                val start = maxOf(segmentInputStart, completionDeadline - (naturalEnd - completionDeadline))
                val maskStart = maxOf(segmentMaskStart, start)
                if (time >= completionDeadline) mapped = naturalEnd
                if (time > start && completionDeadline > start) {
                    val slope = (naturalEnd - maskStart).toDouble() / (completionDeadline - start)
                    if (time < completionDeadline) mapped = (maskStart + (time - start) * slope).toLong()
                    // Retain the slope of the last accelerated segment, including its final frame.
                    if (mapped > acceleratedThrough && slope > 1.0) liftRate = slope
                }
                if (mapped > time) acceleratedThrough = maxOf(acceleratedThrough, mapped)
            }
            // Ordinary output corrections remain reversible. Only actually accelerated progress
            // survives a backwards correction, deadline revision, re-layout or holder rebind.
            return maxOf(time, mapped, acceleratedThrough)
        }

        fun observe(time: Long) {
            if (active) {
                startedThrough = maxOf(startedThrough, time)
                lastSweepInput = time
            }
        }

        fun retire(time: Long): Boolean {
            if (!active) return false
            observe(time)
            active = false
            // Freeze the glyph cutoff at the furthest input sample, including the word lead
            // but excluding tail acceleration. The fade uses the last painted mask separately.
            settledThrough = startedThrough
            return true
        }

        fun reset() {
            active = false
            startedThrough = Long.MIN_VALUE
            settledThrough = Long.MIN_VALUE
            completionDeadline = Long.MAX_VALUE
            acceleratedThrough = Long.MIN_VALUE
            segmentInputStart = Long.MIN_VALUE
            segmentMaskStart = Long.MIN_VALUE
            lastSweepInput = Long.MIN_VALUE
            liftRate = 1.0
            playbackGeneration++
        }
    }

    private class Group(val begin: Long, val duration: Long, val count: Int) {
        val peak = .14f * (duration / 1000f - 1f).coerceIn(0f, 1f)
        val glyphs = ArrayList<Glyph>()
        var rtl = false
    }

    private class Glyph(
        val start: Int, val end: Int, val x: Float, val width: Float, val inkWidth: Int,
        val rtl: Boolean, val token: LyricToken, val delay: Long, val group: Group?, val index: Int,
    ) {
        var envelope = 0f
        var halfGrowth = 0f
        var shift = 0f
        var liftSamplePx = 0f
    }
    private class Sweep(
        val token: LyricToken, val start: Float, val end: Float, val extension: Float,
        val order: Int, val nextBegin: Long, val clearsPreviousRows: Boolean,
        val geometryOffset: Float,
    ) {
        var from = start
        var target = end

        fun frontierAt(time: Long): Float {
            if (time >= nextBegin || time >= token.end) return target + geometryOffset
            val fraction = LyricMotion.fraction(time - token.begin, token.end - token.begin)
            return geometryOffset + from + (target - from) * fraction
        }
    }
    private class SweepRow(
        val x: Float, val width: Float, val rtl: Boolean, val readingLine: Int = -1,
        val ruby: Boolean = false,
        val backing: Boolean = false,
    ) {
        val pronunciation get() = readingLine >= 0
        val sweeps = ArrayList<Sweep>()
        var frontier = if (rtl) width else 0f
        var completedAt = Long.MAX_VALUE
    }
    private class Band(val top: Float, val bottom: Float, val baseline: Float, val sweepRow: SweepRow) {
        val glyphs = ArrayList<Glyph>()
    }

    private class RubyMotion(val glyph: Glyph, val pivotX: Float, val pivotY: Float)

    private class Block(
        val text: String, val paint: TextPaint, val layout: StaticLayout, val x: Float, val y: Float,
        val scaleX: Float = 1f, rightAligned: Boolean? = null,
    ) {
        val bands = ArrayList<Band>()
        var backing = false
        var translation = false
        var pronunciation = false
        var ruby = false
        var rubyMotion: RubyMotion? = null
        var writerCredit = false
        var attribution = false
        var agentName = false
        // Non-lyric blocks keep their center; lyrics pin the aligned bottom corner.
        val pivotX = x + when (rightAligned) {
            true -> layout.width * scaleX
            false -> 0f
            null -> layout.width * scaleX / 2f
        }
        val pivotY = y + if (rightAligned == null) layout.height / 2f else layout.height.toFloat()
    }

    private class SpanColumn(
        val token: LyricToken, val main: StaticLayout, val reading: StaticLayout?,
        val readingGap: Float,
        val ruby: List<RubyCell>, val baseCenter: Float, val mainOffset: Float,
        var width: Float, var gap: Float, var scale: Float, val offset: Int, val tokenIndex: Int,
        val grouped: Boolean, val total: Int, val sourceEnd: Int,
    )

    private class RubyCell(val token: LyricToken, val layout: StaticLayout, val gapAfter: Float) {
        val width = layout.width + gapAfter
    }

    private val density get() = resources.displayMetrics.density
    private fun dp(value: Float) = value * density
    private fun sp(value: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    internal var hdr: LyricHdr? = null
        set(value) {
            if (field === value) return
            field = value
            discardHighlight()
            invalidate()
        }
    private var highlightNode: RenderNode? = null
    internal val hasHighlight get() = highlightNode?.hasDisplayList() == true

    private fun discardHighlight() {
        highlightNode?.discardDisplayList()
        highlightNode = null
    }

    internal fun drawHighlight(canvas: Canvas, effects: LyricBlurEffects) {
        val node = highlightNode ?: return
        if (!node.hasDisplayList()) return
        node.setRenderEffect(effects.effect(appliedBlurRadius.coerceAtLeast(0)))
        node.alpha = alpha
        val saved = canvas.save()
        canvas.translate(left.toFloat(), top.toFloat())
        canvas.concat(matrix)
        canvas.drawRenderNode(node)
        canvas.restoreToCount(saved)
    }

    private val mask = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }
    private val solid = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bounds = Rect()
    private val glyphPath = Path()
    private val glyphRowClip = Path()
    private val glyphBounds = RectF()
    private val groups = ArrayList<Group>()
    private val sweepRows = ArrayList<SweepRow>()
    private var sweepState: SweepState? = null
    private var sweepPlaybackGeneration = -1
    private val blocks = ArrayList<Block>(6)
    private val attributionBadge = context.getDrawable(R.drawable.fantastic_lyrics_sparkles)!!.mutate().apply {
        setTint(Color.argb(LyricMotion.secondaryTextAlpha, 255, 255, 255))
    }
    private var builtWidth = -1
    private var hasBackingVoice = false
    private var backingAbove = false
    private var upperExtent = 0f
    private var previousRowBottom = Float.NEGATIVE_INFINITY
    private var backingVoiceInLayout = false
    private var backingTargetVisible = false
    private var backingAt = 0L
    private var backingPlaybackElapsed = -1L
    private var backingHeightDuration = 0L
    private var backingHeightFrom = 0f
    private var backingAlphaFrom = 0f
    private var backingOpennessFrom = 0f
    private var paintedBackingAlpha = 0f
    private var backingScaleFrom = LyricMotion.backingScale
    private var backingEnterTravel = -1f
    private var backingExitTravel = 0f
    private var backingExitFadeTravel = 0f
    private var backingExitFollowsMove = false
    private var fixedBackingSlot = false
    private var foregroundPivotX = 0f
    private var foregroundPivotY = 0f
    private var backingPivotX = 0f
    private var backingPivotY = 0f
    private val backingGapPx = dp(22f)
    private val rowBottomPaddingPx = dp(10f)
    private var nextRowDistance = Float.POSITIVE_INFINITY
    private val rowPressInsetPx = dp(KARAOKE_ROW_MARGIN_DP).roundToInt()
    private var rowPressBackground: Drawable? = null
    private var touchActivationAllowed = true
    internal val rowActivationAllowed: Boolean get() = touchActivationAllowed

    private var collapsedContentHeight = 0
    private var expandedContentHeight = 0
    private var line: LyricLine? = null
    private var credits = ""
    private var creditsAttribution = ""
    private var interlude = false
    private var isWord = false
    private var isStatic = false
    private var style = LyricsStyle.Default
    private val minimumFill get() = style.minimumFillPercent / 100f
    private var phraseMatches: LyricPhraseMatcher.Matches? = null
    private var scaleInitialized = false
    private var followingEnter = false
    private var scaleFrom = LyricMotion.normalScale
    private var scaleTarget = LyricMotion.normalScale
    private var scaleAt = 0L
    private var scaleDuration = 0L
    private var alphaFrom = 0f
    private var alphaTarget = 0f
    private var alphaAt = 0L
    private var alphaDuration = 0L
    private var exitPosition = Long.MIN_VALUE
    private var lastPaintedMaskTime = Long.MIN_VALUE
    private var wordLiftTime = Long.MIN_VALUE
    private var wordLiftReturnAt = Long.MIN_VALUE
    private var wordLiftReturnRate = 1.0

    private var appliedBlurRadius = -1

    internal fun setBlurRadius(radius: Int, effects: LyricBlurEffects) {
        if (Build.VERSION.SDK_INT < 31 || appliedBlurRadius == radius) return
        setRenderEffect(effects.effect(radius))
        appliedBlurRadius = radius
    }

    internal fun clearBlur() {
        if (Build.VERSION.SDK_INT >= 31 && appliedBlurRadius > 0) setRenderEffect(null)
        appliedBlurRadius = -1
    }

    override fun onDetachedFromWindow() {
        clearBlur()
        super.onDetachedFromWindow()
    }

    var position = 0L
    private var emphasized = false
    private var sweepActive = false
    private var leadingSweep = false

    var reduceMotion = false
    internal val canAnimateBacking: Boolean get() = hasBackingVoice && !isStatic && !reduceMotion
    var interludeStart = 0L
    var interludeEnd = 0L

    private fun resetWordLift() {
        wordLiftTime = Long.MIN_VALUE
        wordLiftReturnAt = Long.MIN_VALUE
    }

    private fun wordLiftAt(glyph: Glyph, time: Long): Float {
        if (time == Long.MIN_VALUE || glyph.delay == Long.MAX_VALUE) return 0f
        return dp(LyricMotion.lift(time - ((glyph.group?.begin ?: glyph.token.begin) + glyph.delay)))
    }

    fun bind(
        line: LyricLine?,
        timing: String,
        credits: String,
        attribution: String,
        interlude: Boolean,
        style: LyricsStyle,
        phraseMatches: LyricPhraseMatcher.Matches?,
        sweepState: SweepState,
    ) {
        val sameLine = this.line === line && this.credits == credits &&
            this.creditsAttribution == attribution && this.interlude == interlude && this.sweepState === sweepState
        val wordModeChanged = isWord != (timing == "Word")
        val layoutChanged = !sameLine || wordModeChanged || isStatic != (timing == "None") ||
            this.style != style || this.phraseMatches !== phraseMatches
        if (!sameLine || wordModeChanged) {
            discardHighlight()
            clearBlur()
            resetWordLift()
        }
        if (layoutChanged) builtWidth = -1
        this.line = line
        this.credits = credits
        this.creditsAttribution = attribution
        this.interlude = interlude
        isWord = timing == "Word"
        isStatic = timing == "None"
        this.style = style
        this.phraseMatches = phraseMatches
        this.sweepState = sweepState
        hasBackingVoice = line?.background?.hasLyricText() == true
        backingAbove = !isStatic && line?.upperBackingBegin != null
        if (!sameLine) {
            emphasized = false
            sweepActive = false
            leadingSweep = false

            exitPosition = Long.MIN_VALUE
            scaleInitialized = false
            followingEnter = false
            lastPaintedMaskTime = Long.MIN_VALUE
            backingVoiceInLayout = hasBackingVoice && isStatic
            backingTargetVisible = backingVoiceInLayout
            backingHeightDuration = 0L
            backingPlaybackElapsed = -1L
            paintedBackingAlpha = 0f
            backingEnterTravel = -1f
            backingExitTravel = 0f
            backingExitFadeTravel = 0f
            previousRowBottom = Float.NEGATIVE_INFINITY
            upperExtent = 0f
            fixedBackingSlot = false
            nextRowDistance = Float.POSITIVE_INFINITY
            alphaDuration = 0L
        }
        if (layoutChanged) {
            val nextBackground = if (line != null && !isStatic && !interlude) pressBackground() else null
            if (background !== nextBackground) background = nextBackground
            requestLayout()
        }
        invalidate()
    }


    private fun updateContentDescription() {
        val value = line
        val sharedAgentName = value?.let {
            it.main.hasLyricText() && it.background.hasLyricText() &&
                it.main.agentName.isNotBlank() && it.main.agentName == it.background.agentName
        } == true
        val mainAgentName = value?.takeIf {
            style.showAgentNames && it.main.hasLyricText() && (backingAbove || !sharedAgentName || !backingVoiceInLayout)
        }?.main?.agentName
        val backingAgentName = value?.takeIf {
            style.showAgentNames && backingVoiceInLayout && it.background.hasLyricText() && !(backingAbove && sharedAgentName)
        }?.background?.agentName
        contentDescription = when {
            interlude -> context.getString(R.string.fantastic_lyrics_interlude)
            value != null -> buildList<String?> {
                fun voice(voice: LyricVoice, name: String?) {
                    add(voice.text)
                    add(visiblePronunciation(voice))
                    if (style.showTranslation) add(voice.translation)
                    add(name)
                }
                if (backingVoiceInLayout && backingAbove) voice(value.background, backingAgentName)
                voice(value.main, mainAgentName)
                if (backingVoiceInLayout && !backingAbove) voice(value.background, backingAgentName)
            }.filterNot { it.isNullOrBlank() }.joinToString(context.getString(R.string.fantastic_lyrics_a11y_separator))
            else -> listOf(credits, creditsAttribution).filter(String::isNotBlank).joinToString(context.getString(R.string.fantastic_lyrics_a11y_separator))
        }
    }

    private fun visiblePronunciation(voice: LyricVoice): String? = if (style.showPronunciation) {
        voice.pronunciation.ifBlank {
            voice.tokens.map { token ->
                token.pronunciation.trim().ifEmpty { token.ruby.joinToString("") { it.text } }
            }.filter(String::isNotEmpty).joinToString(" ")
        }
    } else null

    private fun pressInsetFor(width: Int): Int = if (width > 2 * rowPressInsetPx) rowPressInsetPx else 0

    private fun pressBackground(): Drawable {
        rowPressBackground?.let { return it }
        return object : DrawableWrapper(checkNotNull(context.getDrawable(R.drawable.fantastic_lyrics_row_press))) {
            override fun onBoundsChange(bounds: Rect) {
                val inset = pressInsetFor(bounds.width())
                drawable?.setBounds(bounds.left + inset, bounds.top, bounds.right - inset, bounds.bottom)
            }
        }.also { rowPressBackground = it }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val inset = pressInsetFor(width)
            touchActivationAllowed = event.x >= inset && event.x < width - inset &&
                (!fixedBackingSlot || withinBackingBounds(event.y, SystemClock.uptimeMillis()))
        }
        if (event.actionMasked == MotionEvent.ACTION_UP &&
            event.eventTime - event.downTime >= ViewConfiguration.getLongPressTimeout()
        ) {
            // Cancel the deferred click when the user held the row.
            event.action = MotionEvent.ACTION_CANCEL
            return try {
                super.dispatchTouchEvent(event)
            } finally {
                event.action = MotionEvent.ACTION_UP
                touchActivationAllowed = true
            }
        }
        val handled = super.dispatchTouchEvent(event)
        if (!touchActivationAllowed) {
            // Cancel the scrolling container's deferred tap before restoring non-touch activation.
            cancelLongPress()
            isPressed = false
        }
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            touchActivationAllowed = true
        }
        return handled
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        if (width > 0 && builtWidth != width) build(width)
        val contentHeight = if (fixedBackingSlot) expandedContentHeight else currentBackingHeight(SystemClock.uptimeMillis())
        setMeasuredDimension(width, resolveSize(contentHeight, heightMeasureSpec))
    }

    private fun sweepBrightEdge(row: SweepRow, feather: Float): Float =
        if (row.rtl) minOf(row.width, row.frontier + feather) else maxOf(0f, row.frontier - feather)

    private fun sweepGradient(block: Block, row: SweepRow, feather: Float, fading: Boolean): LinearGradient {
        val active = if (block.backing) LyricMotion.background else LyricMotion.foreground
        val waiting = LyricMotion.waiting
        val high = if (fading) ((active - waiting) * 255f / (255 - waiting)).roundToInt() else active
        // Preserve the entry edge, but let the entire gradient travel beyond the line on exit.
        val bright = sweepBrightEdge(row, feather)
        val offset = block.x - row.x
        return LinearGradient((bright - offset) / block.scaleX, 0f, (row.frontier - offset) / block.scaleX, 0f,
            Color.argb(high, 255, 255, 255), if (fading) Color.TRANSPARENT else Color.argb(waiting, 255, 255, 255),
            Shader.TileMode.CLAMP)
    }

    fun setLinePresentation(
        emphasized: Boolean,
        sourceEmphasized: Boolean,
        leadingSweep: Boolean,
        snap: Boolean,
        now: Long,
        focus: LyricMotion.FocusMotion,
        progress: Float,
        focusTop: Int,
        drawing: Boolean,
        backingPreview: Float,
    ): Boolean {
        val state = sweepState
        if (state != null && sweepPlaybackGeneration != state.playbackGeneration) {
            resetWordLift()
            if (emphasized || leadingSweep || snap) lastPaintedMaskTime = Long.MIN_VALUE
            sweepPlaybackGeneration = state.playbackGeneration
        }
        if (isWord) state?.observe(position + LyricMotion.wordLeadMs)
        val retirementStarted = this.emphasized && !emphasized
        val sourceRetired = this.sweepActive && !sourceEmphasized

        // Sweep retirement follows source membership independently of row translation.
        val sweepRetired = isWord && !sourceEmphasized && state?.retire(position + LyricMotion.wordLeadMs) == true
        val entering = focus == LyricMotion.FocusMotion.ENTER
        val fadingOut = alphaTarget == 0f && alphaDuration > 0L && now < alphaAt + alphaDuration
        val exiting = focus == LyricMotion.FocusMotion.EXIT &&
            (exitPosition != Long.MIN_VALUE || (progress > 0f && (this.emphasized || emphasized || fadingOut)))
        val oldScale = scaleTarget
        val oldAlpha = alphaTarget
        val presentationChanged = !scaleInitialized || emphasized != this.emphasized || leadingSweep != this.leadingSweep ||
            ((snap || reduceMotion) && (scaleDuration != 0L || alphaDuration != 0L))
        if (!scaleInitialized) {
            scaleFrom = LyricMotion.normalScale
            scaleTarget = scaleFrom
            scaleDuration = 0L
            alphaFrom = 0f
            alphaTarget = 0f
            alphaDuration = 0L
        }
        val lit = emphasized && !exiting
        // Both placements share the lead's preview clock. Ink still follows the source.
        val preview = when {
            !canAnimateBacking || entering || snap -> 0f
            // Onset can skip the last preview frame. Finish both scales together.
            lit && backingEnterTravel > 0f -> 1f
            else -> backingPreview
        }
        val target = if (lit || entering) 1f else LyricMotion.normalScale
        val ink = if (lit) 1f else 0f
        if (!exiting || snap || reduceMotion) exitPosition = Long.MIN_VALUE
        if ((!entering && preview == 0f) || snap || reduceMotion) followingEnter = false
        if (interlude && !reduceMotion && interludeEnd - position <= LyricMotion.dotRowExitMs) {
            exitDots(now, snap || !scaleInitialized)
        } else if (snap || reduceMotion) {
            resetWordLift()
            scaleFrom = target
            scaleTarget = target
            scaleDuration = 0L
            alphaFrom = ink
            alphaTarget = alphaFrom
            alphaDuration = 0L
        } else {
            val startsExit = exiting && exitPosition == Long.MIN_VALUE
            if ((leadingSweep || emphasized) && !this.leadingSweep && !this.emphasized) resetWordLift()
            else if ((startsExit || retirementStarted || sourceRetired) && wordLiftTime != Long.MIN_VALUE &&
                wordLiftReturnAt == Long.MIN_VALUE) {
                wordLiftReturnAt = now
                wordLiftReturnRate = state?.liftRate ?: 1.0
            }
            // A completed or absent move has no intermediate frames. Fade in place instead of snapping.
            if (exiting && (progress < 1f || exitPosition != Long.MIN_VALUE)) followExit(progress, now)
            else updateEmphasis(entering, progress, preview, lit, now)
        }
        scaleInitialized = true
        this.emphasized = emphasized
        this.sweepActive = sourceEmphasized
        this.leadingSweep = leadingSweep

        if (hasBackingVoice) {
            val visualTop = top + translationY
            val follow = entering && !isStatic && !snap && !reduceMotion && focusTop >= 0
            if (follow) {
                // The row spring is sampled once before drawing, including its stagger.
                if (drawing && visualTop >= focusTop && (progress < 1f || visualTop == focusTop.toFloat())) {
                    followBackingEnter(progress, now)
                }
            } else if (preview > 0f) {
                followBackingEnter(preview, now, reserveSlot = false)
            } else {
                val show = isStatic || lit
                setBackingVisibility(show, isStatic || snap || reduceMotion || (show && backingEnterTravel >= 0f), now)
                if (!show && backingHeightDuration > 0L) {
                    if (exitPosition != Long.MIN_VALUE) {
                        if (backingPlaybackElapsed < 0L) backingAt += position - now
                        backingPlaybackElapsed = maxOf(backingPlaybackElapsed, position - backingAt)
                    } else if (backingPlaybackElapsed >= 0L) {
                        // A seek can change position discontinuously. Resume from the last displayed sample.
                        backingAt = now - backingPlaybackElapsed
                        backingPlaybackElapsed = -1L
                    }
                }
                if (exiting && backingHeightDuration > 0L) fixedBackingSlot = true
                if (exiting) backingExitFollowsMove = true
            }
            if (drawing && !backingTargetVisible && backingHeightDuration > 0L && focusTop >= 0) {
                // Only an upper voice leaves the viewport with the group's top edge.
                // A lower voice can still be fully visible there. Neither fade changes the lead's path.
                val collapse = if (exitPosition != Long.MIN_VALUE) progress else 0f
                val fade = when {
                    !backingAbove || visualTop >= focusTop -> collapse
                    visualTop <= 0f -> 1f
                    else -> maxOf(collapse, 1f - visualTop / focusTop)
                }
                if (fade > backingExitFadeTravel || collapse > backingExitTravel) {
                    backingExitFadeTravel = maxOf(backingExitFadeTravel, fade)
                    backingExitTravel = maxOf(backingExitTravel, collapse)
                    invalidate()
                }
            }
        }
        if (presentationChanged || oldScale != scaleTarget || oldAlpha != alphaTarget) invalidate()
        return retirementStarted || (sweepRetired && !emphasized)
    }

    private fun exitDots(now: Long, snap: Boolean) {
        // Backdate a late frame to the natural boundary. Let a running fade finish during pause.
        val end = now + (interludeEnd - position)
        if (snap || emphasized) {
            scaleFrom = if (snap) 1f else currentScale(now)
            alphaFrom = if (snap) 1f else currentAlpha(now)
            scaleTarget = LyricMotion.normalScale
            alphaTarget = 0f
            scaleDuration = LyricMotion.scaleExitMs
            alphaDuration = LyricMotion.lineAlphaEnterMs
            scaleAt = end - scaleDuration
            alphaAt = end - alphaDuration
        } else {
            scaleAt = minOf(scaleAt, end - scaleDuration)
            alphaAt = minOf(alphaAt, end - alphaDuration)
        }
    }

    private fun updateEmphasis(entering: Boolean, progress: Float, preview: Float, singing: Boolean, now: Long) {
        val scale = if (singing || entering) 1f else LyricMotion.normalScale
        if (preview > 0f || (entering && (followingEnter || (progress > 0f && progress < 1f)))) {
            if (!followingEnter) {
                scaleFrom = currentScale(now)
                scaleTarget = scaleFrom
                scaleDuration = 0L
                followingEnter = true
            }
            val travel = if (preview > 0f) preview else progress
            scaleTarget = maxOf(scaleTarget, scaleFrom + (1f - scaleFrom) * travel)
        } else if ((!entering || progress > 0f) && scaleTarget != scale) {
            scaleFrom = currentScale(now)
            scaleTarget = scale
            scaleAt = now + when {
                !interlude -> 0L
                singing -> LyricMotion.scaleEnterDelayMs
                else -> LyricMotion.scaleExitDelayMs
            }
            scaleDuration = if (singing || entering) LyricMotion.scaleEnterMs else LyricMotion.scaleExitMs
        }
        val ink = if (singing) 1f else 0f
        if (alphaTarget == ink) return
        // The word mask already controls how much of the line is lit on the first frame.
        if (singing && isWord && !interlude) {
            alphaTarget = ink
            alphaDuration = 0L
            return
        }
        alphaFrom = currentAlpha(now)
        alphaTarget = ink
        alphaAt = if (interlude && singing) now + LyricMotion.lineAlphaEnterDelayMs else now
        alphaDuration = if (singing || interlude) LyricMotion.lineAlphaEnterMs else LyricMotion.lineAlphaExitMs
    }

    /** Sample the actual ink once, even if a quick phrase has not finished fading in. */
    private fun followExit(progress: Float, now: Long) {
        if (exitPosition == Long.MIN_VALUE) {
            scaleFrom = currentScale(now)
            alphaFrom = currentAlpha(now)
            // A timed fade may already be running when the first movement frame arrives.
            scaleTarget = scaleFrom
            alphaTarget = alphaFrom
            exitPosition = position
            scaleDuration = 0L
            alphaDuration = 0L
        }
        // Only playback time advances this fade. A shortened move must finish it by arrival.
        if (alphaTarget > 0f) {
            val fade = maxOf(progress, LyricMotion.fraction(position - exitPosition, LyricMotion.lineAlphaExitMs))
            alphaTarget = minOf(alphaTarget, alphaFrom * (1f - LyricMotion.retirement.getInterpolation(fade)))
        }
        scaleTarget = minOf(scaleTarget, scaleFrom + (LyricMotion.normalScale - scaleFrom) * progress)
    }

    // Layout travel is independent of the backing's painted bounds.
    // Upper rows aim at the collapsed position from the first frame of a handoff.
    val backingSpaceToRelease: Int
        get() = if (hasBackingVoice && backingVoiceInLayout) (height - collapsedContentHeight).coerceAtLeast(0) else 0

    fun visibleContentHeight(now: Long): Int =
        if (fixedBackingSlot) currentBackingHeight(now).coerceAtMost(height) else height

    fun updateBackingRoom(previous: LyricInkView?, next: View?, now: Long) {
        if (!backingVoiceInLayout || isStatic) return
        val distance = if (next == null) Float.POSITIVE_INFINITY else next.y - y
        val above = if (backingAbove) {
            val bottom = if (previous == null) Float.NEGATIVE_INFINITY else previous.y + previous.occupiedBottom(now)
            // A tall first voice also needs room above it while unfolding at the playback slot.
            (if (backingTargetVisible && backingHeightDuration > 0L) maxOf(0f, bottom) else bottom) - y
        } else Float.NEGATIVE_INFINITY
        if (distance == nextRowDistance && above == previousRowBottom) return
        val needsRedraw = backingAbove || minOf(distance, nextRowDistance) < backingPivotY + rowBottomPaddingPx
        previousRowBottom = above
        nextRowDistance = distance
        if (needsRedraw) invalidate()
    }

    private fun occupiedBottom(now: Long): Float = when {
        backingAbove -> collapsedContentHeight + upperInset(now)
        !backingVoiceInLayout || paintedBackingAlpha <= 0f -> collapsedContentHeight.toFloat()
        else -> expandedContentHeight + backingOffsetY(currentBackingOpenness(now), 0f)
    }

    private fun withinBackingBounds(localY: Float, now: Long): Boolean {
        if (backingAbove && paintedBackingAlpha <= 0f && localY < upperInset(now)) return false
        return localY < occupiedBottom(now)
    }

    // A staggered follower may still occupy part of the reserved space below the lead.
    private fun upperInset(now: Long): Float = if (!backingVoiceInLayout || !backingAbove) 0f else
        minOf(upperExtent * currentBackingExpansion(now), (nextRowDistance - collapsedContentHeight).coerceAtLeast(0f))

    fun prepareBackingEnter(now: Long, overlap: Boolean) {
        if (!hasBackingVoice || isStatic || fixedBackingSlot) return
        if (!backingTargetVisible) {
            if (overlap) return
            setBackingVisibility(true, false, now)
            backingEnterTravel = 0f
        } else if (backingHeightDuration == 0L) return
        fixedBackingSlot = true
        if (!isLayoutRequested) requestLayout()
    }

    private fun followBackingEnter(progress: Float, now: Long, reserveSlot: Boolean = true) {
        if (!canAnimateBacking || progress <= 0f || progress <= backingEnterTravel) return
        if (backingTargetVisible && backingHeightDuration == 0L) return
        if (progress == 1f) {
            setBackingVisibility(true, true, now)
            return
        }
        if (backingEnterTravel < 0f) {
            // Keep the visible fraction if an already singing voice starts moving.
            if (backingTargetVisible) {
                backingHeightFrom = currentBackingExpansion(now)
                backingOpennessFrom = currentBackingOpenness(now)
                backingAlphaFrom = paintedBackingAlpha
                backingScaleFrom = currentBackingScale(now)
            } else setBackingVisibility(true, false, now)
        }
        backingEnterTravel = progress
        fixedBackingSlot = reserveSlot
        if (!reserveSlot && currentBackingHeight(now) != height) requestLayout()
        invalidate()
    }

    private fun setBackingVisibility(show: Boolean, snap: Boolean, now: Long) {
        if (show == backingTargetVisible && (!snap || backingHeightDuration == 0L)) return
        // A reversal starts at the displayed height, opacity and scale of the previous transition.
        if (!snap) {
            backingHeightFrom = currentBackingExpansion(now)
            backingOpennessFrom = currentBackingOpenness(now)
            backingAlphaFrom = paintedBackingAlpha
            backingScaleFrom = currentBackingScale(now)
        }
        backingTargetVisible = show
        backingAt = now
        backingPlaybackElapsed = -1L
        backingEnterTravel = -1f
        backingExitTravel = 0f
        backingExitFollowsMove = false
        backingExitFadeTravel = 0f
        fixedBackingSlot = false
        backingHeightDuration = when {
            snap -> 0L
            show -> LyricMotion.backingEnterMs
            else -> LyricMotion.backingExitScaleMs
        }
        if (show || snap) {
            val rebuild = show != backingVoiceInLayout
            setBackingVoiceVisible(show)
            if (rebuild || currentBackingHeight(now) != height) requestLayout()
        }
        invalidate()
    }

    private fun setBackingVoiceVisible(visible: Boolean) {
        if (backingVoiceInLayout == visible) return
        backingVoiceInLayout = visible
        builtWidth = -1
        updateContentDescription()
    }

    private fun backingElapsed(now: Long) = if (backingPlaybackElapsed >= 0L) backingPlaybackElapsed else now - backingAt

    private fun backingProgress(now: Long, duration: Long): Float {
        if (backingEnterTravel >= 0f) return backingEnterTravel
        if (backingExitFollowsMove) return backingExitTravel
        return maxOf(backingExitTravel, LyricMotion.line.getInterpolation(LyricMotion.fraction(backingElapsed(now), duration)))
    }

    private fun backingFadeProgress(now: Long): Float {
        if (backingHeightDuration == 0L) return 1f
        if (backingTargetVisible) return backingProgress(now, LyricMotion.backingEnterMs)
        if (backingExitFollowsMove) return backingExitFadeTravel
        val fade = LyricMotion.retirement.getInterpolation(
            LyricMotion.fraction(backingElapsed(now), LyricMotion.backingExitAlphaMs))
        return maxOf(fade, backingExitFadeTravel)
    }

    private fun backingValue(from: Float, progress: Float): Float =
        if (backingTargetVisible) from + (1f - from) * progress else from * (1f - progress)

    private fun currentBackingOpenness(now: Long) = backingValue(backingOpennessFrom, backingFadeProgress(now))

    // The backing's near edge moves away from the lead; neither voice is revealed by clipping.
    private fun backingOffsetY(openness: Float, inset: Float): Float {
        val remaining = 1f - openness
        val closedGap = backingGapPx * remaining * remaining * (1f + 2f * openness)
        return if (backingAbove) inset - upperExtent + closedGap else -closedGap
    }

    private fun backingPaintAlpha(alpha: Float, offset: Float, scale: Float): Float {
        if (isStatic || alpha <= 0f) return alpha
        val clearance = if (backingAbove) {
            backingPivotY + offset - (upperExtent - backingGapPx) * scale - previousRowBottom
        } else nextRowDistance - (backingPivotY + offset)
        val limit = if (backingTargetVisible) alpha else minOf(alpha, paintedBackingAlpha)
        return minOf(limit, (clearance / rowBottomPaddingPx).coerceAtLeast(0f))
    }

    private fun currentBackingScale(now: Long): Float {
        val target = if (backingTargetVisible) 1f else LyricMotion.backingScale
        if (backingHeightDuration == 0L) return target
        return backingScaleFrom + (target - backingScaleFrom) * backingProgress(now, backingHeightDuration)
    }

    private fun currentBackingExpansion(now: Long): Float = backingValue(backingHeightFrom,
        if (backingHeightDuration == 0L) 1f else backingProgress(now, backingHeightDuration))

    private fun currentBackingHeight(now: Long): Int = collapsedContentHeight +
        ((expandedContentHeight - collapsedContentHeight) * currentBackingExpansion(now)).roundToInt()

    private fun updateBackingMotion(now: Long) {
        if (backingHeightDuration == 0L || backingEnterTravel >= 0f) return
        val finished = if (backingExitFollowsMove) backingExitTravel >= 1f
            else backingElapsed(now) >= maxOf(backingHeightDuration, LyricMotion.backingExitAlphaMs)
        if (finished) {
            backingHeightDuration = 0L
            backingExitFollowsMove = false
            fixedBackingSlot = false
            setBackingVoiceVisible(backingTargetVisible)
            requestLayout()
        } else if (!fixedBackingSlot && currentBackingHeight(now) != height) requestLayout()
    }

    private fun currentScale(now: Long): Float {
        if (scaleDuration == 0L) return scaleTarget
        return scaleFrom + (scaleTarget - scaleFrom) * LyricMotion.line.getInterpolation(
            LyricMotion.fraction(now - scaleAt, scaleDuration))
    }
    internal val currentLineScale: Float get() = currentScale(SystemClock.uptimeMillis())

    private fun currentAlpha(now: Long): Float = if (alphaDuration == 0L) alphaTarget else
        alphaFrom + (alphaTarget - alphaFrom) * LyricMotion.retirement.getInterpolation(
            LyricMotion.fraction(now - alphaAt, alphaDuration))

    // The word clock can reach a short first token before the paragraph owns any line ink.
    private fun currentSweepAlpha(now: Long): Float = if (leadingSweep) 1f else currentAlpha(now)

    internal fun hasActiveTextSweep(now: Long): Boolean {
        val model = line ?: return false
        if ((sweepState?.settledThrough ?: Long.MIN_VALUE) != Long.MIN_VALUE) return false
        if (!isWord || interlude || visibility != VISIBLE || alpha <= 0f || currentSweepAlpha(now) <= 0f) return false
        val time = sweepState?.maskTime(position + LyricMotion.wordLeadMs) ?: (position + LyricMotion.wordLeadMs)
        val backingVisible = backingVoiceInLayout && backingValue(backingAlphaFrom, backingFadeProgress(now)) > 0f
        if (builtWidth <= 0) {
            // A rebind/layout invalidation must not inspect the previous line's geometry.
            return hasUnbuiltTextSweep(model.main, time) ||
                (backingVisible && hasUnbuiltTextSweep(model.background, time))
        }
        for (index in sweepRows.indices) {
            val row = sweepRows[index]
            if (row.backing && !backingVisible) continue
            if (row.pronunciation && !style.showPronunciation) continue
            if (hasActiveTextSweep(row, time)) return true
        }
        return false
    }

    private fun hasActiveTextSweep(row: SweepRow, time: Long): Boolean {
        if (time >= row.completedAt || row.width <= 0f) return false
        val feather = dp(LyricMotion.featherDp)
        var frontier = if (row.rtl) row.width else 0f
        var active = false
        for (index in row.sweeps.indices) {
            val sweep = row.sweeps[index]
            if (time < sweep.token.begin) continue
            val next = sweep.frontierAt(time)
            val moving = time < sweep.token.end && time < sweep.nextBegin && sweep.target != sweep.from
            val ahead = if (row.rtl) next < frontier else next > frontier
            if (ahead) {
                frontier = next
                active = moving
            } else if (next == frontier && moving) active = true
        }
        return active && if (row.rtl) frontier < row.width && frontier > -feather else
            frontier > 0f && frontier < row.width + feather
    }


    private fun hasUnbuiltTextSweep(voice: LyricVoice, time: Long): Boolean {
        val tokens = voice.tokens
        if (tokens.none { it.isTimed && it.text.isNotBlank() }) return false
        var nextBegin = Long.MAX_VALUE
        for (index in tokens.lastIndex downTo 0) {
            val token = tokens[index]
            if (token.text.isBlank()) continue
            if (style.showPronunciation) for (rubyIndex in token.ruby.indices) {
                val ruby = token.ruby[rubyIndex]
                if (ruby.text.isNotBlank() && time >= ruby.begin && time < ruby.end) return true
            }
            if (!token.isTimed) continue
            if (time >= token.begin && time < token.end && time < nextBegin) return true
            nextBegin = token.begin
        }
        return false
    }

    private fun lyricPaint(size: Float, weight: Int, customize: Boolean = true): TextPaint {
        val custom = if (customize) style.fontWeight else 0
        val actualWeight = if (custom == 0) weight else custom
        val typography = style
        return TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = typography.textColor
            textSize = sp(size)
            typeface = Typeface.create(typography.typeface, actualWeight, typography.typeface.isItalic)
        }
    }

    private fun textLayout(
        text: CharSequence,
        paint: TextPaint,
        width: Int,
        rightAligned: Boolean? = null,
        staticLineHeight: Boolean = false,
    ): StaticLayout {
        val direction = TextDirectionHeuristics.ANYRTL_LTR
        val opposite = rightAligned != null && direction.isRtl(text, 0, text.length) != rightAligned
        val builder = StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(if (opposite) Layout.Alignment.ALIGN_OPPOSITE else Layout.Alignment.ALIGN_NORMAL)
            .setTextDirection(direction)
            .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .setIncludePad(false)
        if (staticLineHeight) {
            val metrics = paint.fontMetricsInt
            val naturalHeight = metrics.descent - metrics.ascent
            builder.setLineSpacing((sp(LyricMotion.staticLineHeightSp) - naturalHeight).coerceAtLeast(0f), 1f)
        }
        return builder.build()
    }

    private fun isSpace(char: Char) = Character.isWhitespace(char) || Character.isSpaceChar(char)

    private fun annotationGapAfter(text: String, next: String?, textSize: Float): Float =
        if (text.lastOrNull()?.let(::isSpace) == false && next?.firstOrNull()?.let(::isSpace) == false)
            textSize * LyricTextAutospace.GAP_EM else 0f

    private fun nextWordBegins(tokens: List<LyricToken>): LongArray {
        val result = LongArray(tokens.size)
        var next = Long.MAX_VALUE
        for (i in tokens.indices.reversed()) {
            result[i] = next
            if (tokens[i].isTimed && tokens[i].text.isNotBlank()) next = tokens[i].begin
        }
        return result
    }

    private fun wordEnd(tokens: List<LyricToken>, first: Int): Int {
        var last = first
        while (last + 1 < tokens.size && !tokens[last].spaceAfter &&
            tokens[last].ruby.isEmpty() && tokens[last + 1].ruby.isEmpty() &&
            tokens[last].text.lastOrNull()?.let(::isSpace) == false &&
            tokens[last + 1].text.firstOrNull()?.let(::isSpace) == false &&
            !containsWrapScript(tokens[last].text, includeThai = true)) last++
        return last
    }

    // Word grouping also treats Thai as a boundary; the other callers check only selected Han and kana blocks.
    private fun containsWrapScript(text: String, includeThai: Boolean = false): Boolean = text.any {
        when (Character.UnicodeBlock.of(it) ?: return@any false) {
            Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS,
            Character.UnicodeBlock.HIRAGANA,
            Character.UnicodeBlock.KATAKANA -> true
            Character.UnicodeBlock.THAI -> includeThai
            else -> false
        }
    }

    private fun wordGroups(tokens: List<LyricToken>, backing: Boolean): Array<Group?> {
        val result = arrayOfNulls<Group>(tokens.size)
        var index = 0
        while (index < tokens.size) {
            val first = index
            val last = wordEnd(tokens, first)
            index = last + 1
            val text = buildString { for (i in first..last) append(tokens[i].text.trim()) }
            val duration = (first..last).sumOf { (tokens[it].end - tokens[it].begin).coerceAtLeast(0) }
            val count = text.codePointCount(0, text.length)
            if (!backing && duration >= 1000 && count in 1..7 &&
                !SplitCharacters.containsMatchIn(text) && !JoinedScripts.containsMatchIn(text)) {
                val group = Group(tokens[first].begin, duration, count).apply {
                    rtl = Bidi(text, Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT).baseLevel == 1
                }
                groups += group
                for (i in first..last) result[i] = group
            }
        }
        return result
    }

    /** Columns are in physical order. A single mask works only if every reading advances in that order. */
    private fun sharedReadingSweep(
        row: Array<SpanColumn>, x: Float, width: Float, backing: Boolean, line: Int,
    ): SweepRow? {
        var previous = -1
        var rtl = false
        for (column in row) {
            val layout = column.reading ?: continue
            val direction = layout.getParagraphDirection(0) == Layout.DIR_RIGHT_TO_LEFT
            if (previous >= 0 && (direction != rtl || (column.tokenIndex < previous) != rtl)) return null
            previous = column.tokenIndex
            rtl = direction
        }
        if (previous < 0) return null
        return SweepRow(x, width, rtl, readingLine = line, backing = backing).also { sweepRows += it }
    }

    private fun addTimedVoice(
        tokens: List<LyricToken>, size: Float, backing: Boolean, duetRightAligned: Boolean?,
        x: Float, top: Float, available: Int, paired: Boolean, animated: Boolean,
    ): Float {
        val mainPaint = lyricPaint(size, 700)
        val readingPaint = lyricPaint(if (backing) LyricMotion.backgroundPronunciationSp else LyricMotion.karaokePronunciationSp, 700).apply {
            letterSpacing = if (backing) LyricMotion.backgroundAnnotationTrackingEm else LyricMotion.mainAnnotationTrackingEm
        }
        val rubyPaint = if (style.showPronunciation && tokens.any { token -> token.ruby.any { it.text.isNotBlank() } }) {
            TextPaint(mainPaint).apply {
                textSize = mainPaint.textSize * .5f
            }
        } else null
        // One ruby em for every word in this voice, including words with an empty reading band.
        val rubyHeight = rubyPaint?.textSize ?: 0f
        val rubyBaseline = rubyPaint?.fontMetrics?.let { metrics ->
            (rubyHeight - (metrics.descent - metrics.ascent)) / 2f - metrics.ascent
        } ?: 0f
        val rawSource = tokens.asText()
        val spacedSource = LyricTextAutospace.apply(rawSource)
        val source = spacedSource.text
        val rawReading = if (paired) buildString { for (token in tokens) append(token.pronunciation) } else ""
        val columns = ArrayList<SpanColumn>(tokens.size)
        val emphasis = if (animated) wordGroups(tokens, backing) else arrayOfNulls<Group>(tokens.size)
        val nextBegins = nextWordBegins(tokens)
        val groupIndices = IntArray(tokens.size)
        for (i in 1 until tokens.size) if (emphasis[i] != null && emphasis[i] === emphasis[i - 1]) {
            groupIndices[i] = groupIndices[i - 1] + tokens[i - 1].text.codePointCount(0, tokens[i - 1].text.length)
        }
        var sourceOffset = 0
        var readingOffset = 0
        var wordFirst = 0
        var wordLast = -1
        var wordTotal = 0
        for ((tokenIndex, token) in tokens.withIndex()) {
            if (tokenIndex > wordLast) {
                wordFirst = tokenIndex
                wordLast = wordEnd(tokens, wordFirst)
                wordTotal = (wordFirst..wordLast).sumOf { tokens[it].text.trim().length }
            }
            if (token.text.isBlank()) {
                sourceOffset += token.text.length + if (token.spaceAfter) 1 else 0
                readingOffset += token.pronunciation.length
                continue
            }
            val leading = token.text.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
            val offset = spacedSource.displayOffset(sourceOffset + leading)
            var nextIndex = tokenIndex + 1
            var nextSourceOffset = sourceOffset + token.text.length + if (token.spaceAfter) 1 else 0
            var nextReadingOffset = readingOffset + token.pronunciation.length
            while (nextIndex < tokens.size && tokens[nextIndex].text.isBlank()) {
                nextSourceOffset += tokens[nextIndex].text.length + if (tokens[nextIndex].spaceAfter) 1 else 0
                nextReadingOffset += tokens[nextIndex].pronunciation.length
                nextIndex++
            }
            val next = tokens.getOrNull(nextIndex)
            val nextLeading = next?.text?.indexOfFirst { !it.isWhitespace() }?.coerceAtLeast(0) ?: 0
            val nextReadingLeading = next?.pronunciation?.indexOfFirst { !it.isWhitespace() }?.coerceAtLeast(0) ?: 0
            val mainAutoGap = if (next != null && !token.spaceAfter) {
                if (spacedSource.hasGapBefore(nextSourceOffset + nextLeading)) mainPaint.textSize * LyricTextAutospace.GAP_EM else 0f
            } else 0f
            val gapEnd = nextSourceOffset + if (duetRightAligned == true) 0 else nextLeading
            val readingGapEnd = nextReadingOffset + if (duetRightAligned == true) 0 else nextReadingLeading
            // Include source whitespace in the measured column width, even at a line break.
            val mainStart = when {
                columns.isEmpty() -> 0
                duetRightAligned == true -> sourceOffset
                else -> sourceOffset + leading
            }
            val mainText = rawSource.substring(mainStart, gapEnd)
            val mainSpaced = LyricTextAutospace.apply(mainText)
            val mainLayoutText = mainSpaced.layoutText()
            val naturalMainWidth = ceil(Layout.getDesiredWidth(mainLayoutText, mainPaint)).toInt().coerceAtLeast(1)
            val hasRuby = rubyPaint != null && token.ruby.any { it.text.isNotBlank() }
            // Keep ruby word bodies together while allowing other columns to wrap within the row.
            val wrapMain = !hasRuby && containsWrapScript(token.text) && naturalMainWidth > available
            val mainLayout = textLayout(
                if (wrapMain) LyricTextWrapEngine.wrap(mainLayoutText, mainPaint, available, minimumFill, mainSpaced,
                    phraseMatches?.spans(rawSource, mainStart, gapEnd) ?: LyricPhraseMatcher.EMPTY_SPANS) else mainLayoutText,
                mainPaint, if (wrapMain) available else naturalMainWidth,
            )
            val readingLeading = token.pronunciation.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
            val readingStart = when {
                columns.isEmpty() -> 0
                duetRightAligned == true -> readingOffset
                else -> readingOffset + readingLeading
            }
            val readingText = if (paired) rawReading.substring(readingStart, readingGapEnd) else ""
            val readingSpaced = LyricTextAutospace.apply(readingText)
            val readingLayoutText = readingSpaced.layoutText()
            val naturalReadingWidth = if (readingText.isBlank()) 1 else
                ceil(Layout.getDesiredWidth(readingLayoutText, readingPaint)).toInt().coerceAtLeast(1)
            val wrapReading = !hasRuby && containsWrapScript(readingText) && naturalReadingWidth > available
            val readingLayout = if (readingText.isBlank()) null else textLayout(
                if (wrapReading) LyricTextWrapEngine.wrap(readingLayoutText, readingPaint, available, minimumFill, readingSpaced,
                    phraseMatches?.spans(rawReading, readingStart, readingGapEnd) ?: LyricPhraseMatcher.EMPTY_SPANS) else readingLayoutText,
                readingPaint, if (wrapReading) available else naturalReadingWidth,
            )
            // Reserve annotation-only padding inside its column, not a new gap between main-text spans.
            val readingGap = if (readingLayout != null) {
                (annotationGapAfter(readingText, next?.pronunciation, readingPaint.textSize) - mainAutoGap).coerceAtLeast(0f)
            } else 0f
            val readingWidth = if (readingLayout != null) readingLayout.width + readingGap else 0f
            val ruby = if (hasRuby) {
                val segments = token.ruby.filter { it.text.isNotBlank() }
                val nextReading = next?.ruby?.firstOrNull { it.text.isNotBlank() }?.text
                segments.mapIndexed { index, segment ->
                    val paint = checkNotNull(rubyPaint)
                    val text = LyricTextAutospace.apply(segment.text).layoutText()
                    val width = ceil(Layout.getDesiredWidth(text, paint)).toInt().coerceAtLeast(1)
                    val nextText = segments.getOrNull(index + 1)?.text ?: nextReading
                    val gap = (annotationGapAfter(segment.text, nextText, paint.textSize) -
                        if (index == segments.lastIndex) mainAutoGap else 0f).coerceAtLeast(0f)
                    RubyCell(LyricToken(segment.begin, segment.end, segment.text), textLayout(text, paint, width), gap)
                }
            } else emptyList()
            var baseCenter = 0f
            var mainOffset = 0f
            val width = if (!hasRuby) maxOf(mainLayout.width.toFloat(), readingWidth) else {
                // Whitespace belongs to a column for wrapping, but ruby covers only its base text.
                val first = mainText.indexOfFirst { !isSpace(it) }.coerceAtLeast(0)
                val last = mainText.indexOfLast { !isSpace(it) } + 1
                mainLayout.getSelectionPath(mainSpaced.displayOffset(first), mainSpaced.displayEndOffset(last), glyphPath)
                glyphPath.computeBounds(glyphBounds, true)
                baseCenter = glyphBounds.centerX()
                val annotationWidth = maxOf(ruby.fold(0f) { total, cell -> total + cell.width }, readingWidth)
                mainOffset = (annotationWidth / 2f - baseCenter).coerceAtLeast(0f)
                maxOf(mainLayout.width + mainOffset, mainOffset + baseCenter + annotationWidth / 2f)
            }
            columns += SpanColumn(token, mainLayout, readingLayout, readingGap, ruby, baseCenter, mainOffset,
                minOf(width, available.toFloat()), mainAutoGap,
                (available / width).coerceAtMost(1f), offset, tokenIndex, tokenIndex != wordLast, wordTotal, gapEnd)
            sourceOffset += token.text.length + if (token.spaceAfter) 1 else 0
            readingOffset += token.pronunciation.length
        }
        if (columns.isEmpty()) return top
        val bidi = Bidi(source, Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT)
        val groupEnds = ArrayList<Int>(columns.size)
        val wrapColumns = ArrayList<LyricLineBreakPlanner.Column>(columns.size)
        var groupStart = 0
        while (groupStart < columns.size) {
            var groupEnd = groupStart + 1
            while (groupEnd < columns.size && columns[groupEnd - 1].grouped) groupEnd++
            var groupWidth = 0f
            var mainLines = 1
            for (index in groupStart until groupEnd) {
                val column = columns[index]
                groupWidth += column.width
                mainLines = maxOf(mainLines, column.main.lineCount)
                if (index + 1 < groupEnd) groupWidth += column.gap
            }
            if (groupWidth > available) {
                val groupScale = available / groupWidth
                for (index in groupStart until groupEnd) {
                    val column = columns[index]
                    column.width *= groupScale
                    column.scale *= groupScale
                    if (index + 1 < groupEnd) column.gap *= groupScale
                }
                groupWidth = available.toFloat()
            }
            groupEnds += groupEnd
            wrapColumns += LyricLineBreakPlanner.Column(
                width = groupWidth,
                gapAfter = columns[groupEnd - 1].gap,
                endOffset = columns[groupEnd - 1].sourceEnd,
                mainLines = mainLines,
            )
            groupStart = groupEnd
        }
        val rowPlan = LyricTextWrapEngine.planRows(
            wrapColumns, available.toFloat(), rawSource, minimumFill,
            phraseMatches?.spans(rawSource) ?: LyricPhraseMatcher.EMPTY_SPANS,
        )
        val rowEnds = IntArray(rowPlan.size) { row -> groupEnds[rowPlan[row].endExclusive - 1] }
        var y = top
        var start = 0
        var rowIndex = 0
        while (start < columns.size) {
            val end = rowEnds[rowIndex++]
            var rowWidth = 0f
            for (index in start until end) {
                if (index > start) rowWidth += columns[index - 1].gap
                rowWidth += columns[index].width
            }
            // A grapheme crossing source-token boundaries is still indivisible when it is over-wide.
            if (rowWidth > available) {
                val scale = available / rowWidth
                for (index in start until end) {
                    columns[index].width *= scale
                    columns[index].scale *= scale
                    if (index + 1 < end) columns[index].gap *= scale
                }
                rowWidth = available.toFloat()
            }
            val row = Array(end - start) { columns[start + it] }
            val levels = ByteArray(row.size) { bidi.getLevelAt(row[it].offset).toByte() }
            Bidi.reorderVisually(levels, 0, row, 0, row.size)
            val rightAligned = duetRightAligned ?: (bidi.baseLevel == 1)
            var left = x + if (rightAligned) available - rowWidth else 0f
            val mainBaseline = row.maxOf { it.main.getLineBaseline(0) }
            val mainDescent = row.maxOf { it.main.height - it.main.getLineBaseline(0) }
            val readingBaseline = row.maxOf { it.reading?.getLineBaseline(0) ?: 0 }
            val mainSweep = SweepRow(x, available.toFloat(), bidi.baseLevel == 1, backing = backing)
            if (animated) sweepRows += mainSweep
            val readingSweep = if (paired) sharedReadingSweep(row, x, available.toFloat(), backing, rowIndex) else null
            val readingDescent = row.maxOf { it.reading?.let { layout -> layout.height - layout.getLineBaseline(0) } ?: 0 }
            val lastOffset = columns[end - 1].offset
            for (column in row) {
                val rightToLeft = bidi.getLevelAt(column.offset) % 2 != 0
                val gap = if (column.offset == lastOffset) 0f else column.gap
                if (rightToLeft) left += gap
                fun addCell(layout: StaticLayout, baseline: Float, shared: SweepRow?): Block {
                    val reading = layout === column.reading
                    val readingInset = if (reading) (if (rightToLeft) column.readingGap else -column.readingGap) / 2f else 0f
                    val cellLeft = left + if (column.ruby.isNotEmpty()) {
                        (column.mainOffset + if (reading) column.baseCenter - layout.width / 2f + readingInset else 0f) * column.scale
                    } else if (rightToLeft) column.width - layout.width * column.scale else 0f
                    // Conflicting reading directions keep their paired column and an independent feather.
                    val sweep = shared ?: SweepRow(cellLeft, layout.width * column.scale,
                        layout.getParagraphDirection(0) == Layout.DIR_RIGHT_TO_LEFT,
                        readingLine = rowIndex, backing = backing).also { sweepRows += it }
                    val block = Block(layout.text.toString(), layout.paint, layout, cellLeft,
                        baseline - layout.getLineBaseline(0), scaleX = column.scale, rightAligned = rightAligned).apply {
                        this.backing = backing
                        pronunciation = reading
                    }
                    val token = column.token
                    if (animated) buildTimedCell(block, token, sweep, if (reading) null else emphasis[column.tokenIndex],
                        groupIndices[column.tokenIndex])
                    if (animated && token.isTimed) {
                        val word = (if (reading) token.pronunciation else token.text).trim()
                        val hasWrapScript = containsWrapScript(word)
                        val extension = LyricMotion.featherExtension(hasWrapScript, !reading && column.grouped,
                            word.length, if (reading) word.length else column.total,
                            pairedExpansion = column.reading != null && column.width > layout.width) * dp(LyricMotion.featherDp)
                        val advances = FloatArray(layout.lineCount) {
                            (if (layout.lineCount == 1) layout.width.toFloat() else layout.getLineWidth(it)) * column.scale
                        }
                        var totalAdvance = 0f
                        for (advance in advances) totalAdvance += advance
                        val sign = if (sweep.rtl) -1f else 1f
                        val origin = cellLeft - sweep.x + if (sweep.rtl) layout.width * column.scale else 0f
                        var consumed = 0f
                        for (i in block.bands.indices) {
                            val bandRow = block.bands[i].sweepRow
                            // One source word/fraction; wrapping changes only the measured coordinate offset.
                            bandRow.sweeps += Sweep(token, origin, origin + sign * totalAdvance, extension,
                                column.tokenIndex, nextBegins[column.tokenIndex], i == 0 && (!hasWrapScript || reading),
                                geometryOffset = -sign * consumed)
                            consumed += advances[i]
                        }
                    }
                    return block
                }
                val mainBlock = addCell(column.main, y + rubyHeight + mainBaseline, mainSweep)
                if (column.ruby.isNotEmpty()) {
                    addRubyCells(column, mainBlock, left, y + rubyBaseline, backing, rightAligned, animated)
                }
                blocks += mainBlock
                column.reading?.let {
                    blocks += addCell(it, y + rubyHeight + mainBaseline + mainDescent + readingBaseline, readingSweep)
                }
                left += column.width + if (rightToLeft) 0f else gap
            }
            y += rubyHeight + mainBaseline + mainDescent + readingBaseline + readingDescent +
                (if (paired) dp(LyricMotion.pronunciationRowPaddingDp) else 0f)
            start = end
        }
        return y
    }

    private fun addRubyCells(
        column: SpanColumn, main: Block, left: Float, baseline: Float,
        backing: Boolean, rightAligned: Boolean, animated: Boolean,
    ) {
        val ruby = column.ruby
        val text = ruby.joinToString("") { it.token.text }
        val bidi = Bidi(text, Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT)
        val cells = ruby.toTypedArray()
        var offset = 0
        val levels = ByteArray(cells.size) { index ->
            bidi.getLevelAt(offset).toByte().also { offset += cells[index].token.text.length }
        }
        Bidi.reorderVisually(levels, 0, cells, 0, cells.size)
        val width = ruby.fold(0f) { total, cell -> total + cell.width }
        var cellLeft = left + (column.mainOffset + column.baseCenter - width / 2f) * column.scale
        for (cell in cells) {
            val layout = cell.layout
            val token = cell.token
            val rtl = layout.getParagraphDirection(0) == Layout.DIR_RIGHT_TO_LEFT
            val cellWidth = layout.width * column.scale
            val gap = cell.gapAfter * column.scale
            val sign = if (rtl) -1f else 1f
            if (rtl) cellLeft += gap
            val sweep = SweepRow(cellLeft, cellWidth, rtl, ruby = true, backing = backing)
            if (animated) sweepRows += sweep
            val block = Block(layout.text.toString(), layout.paint, layout, cellLeft,
                baseline - layout.getLineBaseline(0), scaleX = column.scale, rightAligned = rightAligned).apply {
                this.backing = backing
                this.ruby = true
            }
            if (animated) {
                buildTimedCell(block, token, sweep, null, 0)
                // Follow the base glyph under this segment's center without adding ruby to its motion group.
                main.bands.firstOrNull()?.let { band ->
                    band.glyphs.minByOrNull { glyph ->
                        abs(main.x + (glyph.x + glyph.width / 2f) * main.scaleX - (cellLeft + cellWidth / 2f))
                    }?.let { glyph ->
                        block.rubyMotion = RubyMotion(glyph,
                            (main.x - cellLeft) / block.scaleX + glyph.x + glyph.width / 2f,
                            main.y + band.baseline - block.y)
                    }
                }
            }
            if (animated && token.isTimed) {
                val origin = if (rtl) cellWidth else 0f
                // Each segment retains its own time interval, including pauses between readings.
                // It uses the same feather, lead time and playback position as the main word mask.
                sweep.sweeps += Sweep(token, origin, origin + sign * cellWidth,
                    dp(LyricMotion.featherDp), order = 0, nextBegin = Long.MAX_VALUE,
                    clearsPreviousRows = false, geometryOffset = 0f)
            }
            blocks += block
            cellLeft += cellWidth + if (rtl) 0f else gap
        }
    }

    private fun build(width: Int) {
        builtWidth = width
        blocks.clear()
        groups.clear()
        sweepRows.clear()
        foregroundPivotX = 0f
        foregroundPivotY = 0f
        val model = line
        val edge = dp(32f)
        val usable = (width - 2 * edge).toInt().coerceAtLeast(1)
        val duetRightAligned = model?.duetRightAligned
        val wordRightAligned = if (isWord && model != null) duetRightAligned ?: startsWithHebrewOrArabicLetter(model.main.text) else false
        val available = if (model?.narrow == true && duetRightAligned != null) {
            // The width fraction applies inside the row margins, before text padding.
            val margin = dp(KARAOKE_ROW_MARGIN_DP)
            ((width - 2 * margin) * .85f - 2 * (edge - margin)).roundToInt().coerceAtLeast(1)
        } else usable
        val x = if (duetRightAligned == true) width - edge - available else edge
        val padding = edge - dp(KARAOKE_ROW_MARGIN_DP)
        val frameLeft = x - padding
        val frameRight = x + available + padding
        val topPadding = if (isStatic && model != null) 0f else dp(2f)
        var y = topPadding
        var collapsedNameHeight = 0f

        fun addText(
            text: String, size: Float, backing: Boolean,
            weight: Int = 700, translation: Boolean = false, pronunciation: Boolean = false,
            writerCredit: Boolean = false, attribution: Boolean = false, agentName: Boolean = false,
            rightAligned: Boolean? = null, measureOnly: Boolean = false,
        ) {
            if (text.isBlank()) return
            val spaced = LyricTextAutospace.apply(text)
            val paint = lyricPaint(size, weight, customize = !writerCredit && !attribution).apply {
                if (translation || pronunciation || agentName) letterSpacing = when {
                    (translation || agentName) && isStatic -> LyricMotion.staticTranslationTrackingEm
                    backing -> LyricMotion.backgroundAnnotationTrackingEm
                    else -> LyricMotion.mainAnnotationTrackingEm
                }
                if ((translation || agentName) && isStatic) color = LyricMotion.staticTranslationColor
            }
            val isStaticMain = isStatic && line != null && !translation && !pronunciation && !backing && !agentName
            val badgeWidth = if (attribution) dp(18f).roundToInt() else 0
            val layoutWidth = (available - badgeWidth).coerceAtLeast(1)
            val wrappedText = LyricTextWrapEngine.wrap(spaced.layoutText(), paint, layoutWidth, minimumFill, spaced,
                phraseMatches?.spans(text) ?: LyricPhraseMatcher.EMPTY_SPANS)
            val layout = textLayout(wrappedText, paint, layoutWidth,
                rightAligned = duetRightAligned, staticLineHeight = isStaticMain)
            if (measureOnly) {
                y += layout.height
                return
            }
            val textX = x + if (attribution && layoutDirection != LAYOUT_DIRECTION_RTL) badgeWidth else 0
            val block = Block(layout.text.toString(), paint, layout, textX, y, rightAligned = rightAligned).apply {
                this.backing = backing
                this.translation = translation
                this.pronunciation = pronunciation
                this.writerCredit = writerCredit
                this.attribution = attribution
                this.agentName = agentName
            }
            blocks += block
            y += layout.height
        }

        val backgroundHasText = model?.background?.hasLyricText() == true
        val sharedAgentName = model != null && backgroundHasText && model.main.agentName.isNotBlank() &&
            model.main.agentName == model.background.agentName

        fun addVoice(voice: LyricVoice, backing: Boolean, displayAgentName: Boolean) {
            val firstSweepRow = sweepRows.size
            val tokens = voice.tokens
            val hasTimed = tokens.any { it.isTimed && it.text.isNotBlank() }
            val plain = voice.text
            val rightAligned = when {
                isWord -> wordRightAligned
                duetRightAligned != null -> duetRightAligned
                !isStatic -> startsWithHebrewOrArabicLetter(plain)
                else -> Bidi(plain, Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT).baseLevel == 1
            }
            val mainSize = if (isStatic) LyricMotion.staticMainSp else if (backing) style.backingSizeSp else style.mainSizeSp
            val timed = isWord && hasTimed
            val paired = timed && style.showPronunciation && tokens.any { it.pronunciation.isNotBlank() }
            val ruby = style.showPronunciation && tokens.any { token -> token.ruby.any { it.text.isNotBlank() } }
            if (timed || ruby) {
                y = addTimedVoice(tokens, mainSize, backing, duetRightAligned, x, y, available, paired, animated = timed)
            } else {
                addText(tokens.asText().ifBlank { plain }, mainSize, backing, rightAligned = rightAligned)
            }
            if (!paired && style.showPronunciation && voice.pronunciation.isNotBlank()) {
                val size = if (backing) LyricMotion.backgroundPronunciationSp else LyricMotion.karaokePronunciationSp
                addText(voice.pronunciation, size, backing, pronunciation = true, rightAligned = rightAligned)
                if (isWord) y += dp(LyricMotion.pronunciationRowPaddingDp)
            }
            if (style.showTranslation && voice.translation.isNotBlank() && !voice.translation.equals(plain, true)) {
                val size = when {
                    isStatic -> LyricMotion.staticTranslationSp
                    backing -> LyricMotion.backgroundTranslationSp
                    else -> LyricMotion.karaokeTranslationSp
                }
                val margin = when {
                    isStatic -> LyricMotion.staticTranslationMarginDp
                    backing -> LyricMotion.backgroundTranslationMarginDp
                    else -> LyricMotion.karaokeTranslationMarginDp
                }
                y += dp(margin)
                addText(voice.translation, size, backing,
                    if (isStatic) 500 else 700, translation = true, rightAligned = rightAligned)
            }
            if (style.showAgentNames && (displayAgentName || (!backing && !isStatic)) &&
                voice.hasLyricText() && voice.agentName.isNotBlank()) {
                val size = when {
                    isStatic -> LyricMotion.staticTranslationSp
                    backing -> LyricMotion.backgroundTranslationSp
                    else -> LyricMotion.karaokeTranslationSp
                }
                val margin = when {
                    isStatic -> LyricMotion.staticTranslationMarginDp
                    backing -> LyricMotion.backgroundTranslationMarginDp
                    else -> LyricMotion.karaokeTranslationMarginDp
                }
                val nameTop = y
                y += dp(margin)
                addText(voice.agentName, size, backing, agentName = true, rightAligned = rightAligned,
                    measureOnly = !displayAgentName)
                if (!displayAgentName) {
                    // A shared name moves back under the lead when the backing disappears.
                    collapsedNameHeight = y - nameTop
                    y = nameTop
                }
            }
            sealSweepRows(firstSweepRow)
            if (backing) {
                backingPivotY = y
                backingPivotX = if (isWord) {
                    if (wordRightAligned) frameRight else frameLeft
                } else x + if (rightAligned) available else 0
            }
        }

        when {
            interlude -> y += dp(36f)
            model != null -> addVoice(model.main, backing = false,
                displayAgentName = backingAbove || !sharedAgentName || !backingVoiceInLayout)
            else -> {
                y += addWriterCredits(credits, 22f, available, x, y)
                if (!isStatic && creditsAttribution.isNotBlank()) {
                    if (credits.isNotBlank()) y += sp(22f)
                    addText(creditsAttribution, 15f, backing = false,
                        weight = 400, attribution = true)
                }
            }
        }
        if (isWord && model != null) {
            foregroundPivotX = if (wordRightAligned) frameRight else frameLeft
            foregroundPivotY = y
        }
        val bottomPadding = if (isStatic && model != null) dp(11f) else rowBottomPaddingPx
        collapsedContentHeight = (y + collapsedNameHeight + bottomPadding).roundToInt()
        upperExtent = 0f
        expandedContentHeight = if (!interlude && model != null && hasBackingVoice && backingVoiceInLayout) {
            // Keep block and sweep order stable. Each upper voice has its own local origin.
            val mainBottom = y
            y = if (backingAbove) topPadding else mainBottom + backingGapPx
            addVoice(model.background, backing = true, displayAgentName = !backingAbove || !sharedAgentName)
            if (backingAbove) {
                upperExtent = y - topPadding + backingGapPx
                y = mainBottom + upperExtent
            }
            (y + bottomPadding).roundToInt()
        } else collapsedContentHeight
        for (group in groups) group.glyphs.sortBy { it.index }
        updateContentDescription()

    }

    private fun addWriterCredits(text: String, size: Float, available: Int, x: Float, y: Float): Int {
        if (text.isBlank()) return 0
        val styled = android.text.SpannableString(text)
        val prefixEnd = text.indexOf('：').takeIf { it >= 0 }?.plus(1) ?: 0
        if (prefixEnd > 0) styled.setSpan(android.text.style.StyleSpan(Typeface.BOLD), 0, prefixEnd,
            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val paint = lyricPaint(size, 400, customize = false)
        val wrapped = LyricTextWrapEngine.wrap(styled, paint, available, minimumFill)
        val layout = textLayout(wrapped, paint, available)
        blocks += Block(layout.text.toString(), paint, layout, x, y).apply { writerCredit = true }
        return layout.height
    }

    private fun List<LyricToken>.asText() = buildString {
        for (token in this@asText) {
            append(token.text)
            if (token.spaceAfter) append(' ')
        }
    }

    @Suppress("DEPRECATION")
    private fun buildTimedCell(block: Block, token: LyricToken, sweep: SweepRow, emphasis: Group?, groupIndex: Int) {
        val layout = block.layout
        val text = block.text
        val word = if (block.pronunciation) token.pronunciation else token.text
        val split = SplitCharacters.containsMatchIn(word)
        val lift = token.isTimed && !block.pronunciation && !block.ruby && !JoinedScripts.containsMatchIn(word)
        val individual = emphasis != null || split || LyricTextAutospace.GAP_CHAR in text
        val iterator = if (individual) BreakIterator.getCharacterInstance().apply { setText(text) } else null
        val tokenSize = word.codePointCount(0, word.length).coerceAtLeast(1)
        var index = 0
        for (row in 0 until layout.lineCount) {
            val bandRow = if (row == 0) sweep else SweepRow(
                sweep.x, sweep.width, sweep.rtl, sweep.readingLine, ruby = sweep.ruby, backing = sweep.backing,
            )
                .also { sweepRows += it }
            val band = Band(layout.getLineTop(row).toFloat(), layout.getLineBottom(row).toFloat(),
                layout.getLineBaseline(row).toFloat(), bandRow)
            block.bands += band
            var at = layout.getLineStart(row)
            val limit = layout.getLineVisibleEnd(row)
            var runEnd = at
            while (at < limit) {
                val codePoint = text.codePointAt(at)
                if (codePoint == LyricTextAutospace.GAP_CHAR.code || Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)) {
                    at += Character.charCount(codePoint)
                    continue
                }
                val rtl = layout.isRtlCharAt(at)
                if (at >= runEnd) runEnd = textRunEnd(layout, text, at, limit, rtl)
                val end = if (iterator == null) runEnd else {
                    val boundary = iterator.following(at)
                    if (boundary > at) minOf(boundary, runEnd) else runEnd
                }
                layout.getSelectionPath(at, end, glyphPath)
                if (row < layout.lineCount - 1 && end == layout.getLineEnd(row)) {
                    // An exclusive end at the next row also selects that row's edge contour.
                    glyphRowClip.rewind()
                    glyphRowClip.addRect(layout.getLineLeft(row), band.top,
                        layout.getLineRight(row), band.bottom, Path.Direction.CW)
                    glyphPath.op(glyphRowClip, Path.Op.INTERSECT)
                }
                glyphPath.computeBounds(glyphBounds, true)
                if (emphasis != null) block.paint.getTextBounds(text, at, end, bounds)
                val delay = when {
                    !lift -> Long.MAX_VALUE
                    emphasis != null -> LyricMotion.attackDelay(emphasis.duration, groupIndex + index, emphasis.count)
                    split -> index * ((token.end - token.begin).toFloat() / tokenSize).roundToInt().toLong()
                    else -> 0L
                }
                val glyph = Glyph(at, end, glyphBounds.left, glyphBounds.width(),
                    if (emphasis != null) bounds.width() else 0, rtl, token, delay, emphasis, groupIndex + index)
                if (wordLiftTime != Long.MIN_VALUE) glyph.liftSamplePx = wordLiftAt(glyph, wordLiftTime)
                band.glyphs += glyph
                emphasis?.glyphs?.add(glyph)
                index++
                at = end
            }
        }
    }

    private fun textRunEnd(layout: StaticLayout, text: String, start: Int, limit: Int, rtl: Boolean): Int {
        var end = start + Character.charCount(text.codePointAt(start))
        while (end < limit && text[end] != LyricTextAutospace.GAP_CHAR && layout.isRtlCharAt(end) == rtl) {
            end += Character.charCount(text.codePointAt(end))
        }
        return end
    }

    private fun sealSweepRows(firstRow: Int) {
        var voiceEnd = Long.MIN_VALUE
        if (firstRow == sweepRows.size) return
        val feather = dp(LyricMotion.featherDp)
        for (index in firstRow until sweepRows.size) {
            val row = sweepRows[index]
            row.sweeps.sortBy { it.order }
            var frontier = if (row.rtl) row.width else 0f
            val sign = if (row.rtl) -1f else 1f
            val last = row.sweeps.lastOrNull() ?: continue
            var edge = frontier
            for (sweep in row.sweeps) {
                // The final timed word carries the feather past all text, even in a mixed-direction row.
                edge = if (row.rtl) minOf(edge, sweep.end) else maxOf(edge, sweep.end)
                sweep.from = if (row.rtl) minOf(frontier, sweep.start) else maxOf(frontier, sweep.start)
                val target = if (sweep === last) edge + sign * feather else sweep.end + sign * sweep.extension
                sweep.target = if (row.rtl) minOf(sweep.from, target) else maxOf(sweep.from, target)
                frontier = sweep.target
                voiceEnd = maxOf(voiceEnd, sweep.token.begin, sweep.token.end)
            }
        }
        if (voiceEnd == Long.MIN_VALUE) return
        var mainHandoff = Long.MAX_VALUE
        var readingHandoff = Long.MAX_VALUE
        var readingLine = -1
        var nextReadingHandoff = Long.MAX_VALUE
        for (index in sweepRows.lastIndex downTo firstRow) {
            val row = sweepRows[index]
            if (row.ruby) {
                row.completedAt = row.sweeps.maxOfOrNull { maxOf(it.token.begin, it.token.end) } ?: Long.MAX_VALUE
                continue
            }
            // Independent columns on one physical line cannot clear each other in visual order.
            if (row.pronunciation && row.readingLine != readingLine) {
                readingLine = row.readingLine
                readingHandoff = nextReadingHandoff
            }
            val handoff = if (row.pronunciation) readingHandoff else mainHandoff
            var nextHandoff = if (row.pronunciation) nextReadingHandoff else mainHandoff
            for (sweep in row.sweeps) {
                if (sweep.clearsPreviousRows) nextHandoff = minOf(nextHandoff, sweep.token.begin)
            }
            row.completedAt = minOf(handoff, voiceEnd)
            if (row.pronunciation) nextReadingHandoff = nextHandoff else mainHandoff = nextHandoff
        }
    }


    private fun sweepFrontier(row: SweepRow, time: Long): Float {
        if (time >= row.completedAt) {
            val feather = dp(LyricMotion.featherDp)
            return if (row.rtl) -feather else row.width + feather
        }
        var frontier = if (row.rtl) row.width else 0f
        for (i in row.sweeps.indices) {
            val sweep = row.sweeps[i]
            if (time < sweep.token.begin) continue
            val next = sweep.frontierAt(time)
            frontier = if (row.rtl) minOf(frontier, next) else maxOf(frontier, next)
        }
        return frontier
    }

    private fun prepareWordMotion(ink: Float): Long {
        val time = position + LyricMotion.wordLeadMs
        val state = sweepState
        val settledThrough = state?.settledThrough ?: Long.MIN_VALUE
        val settled = settledThrough != Long.MIN_VALUE
        // During release, reuse the last painted mask time when available, even after reflow.
        // A settled row uses the full sweep only when it is not replaying that mask.
        val releasing = !emphasized && !leadingSweep && ink > 0f && lastPaintedMaskTime != Long.MIN_VALUE
        val maskTime = if (releasing) lastPaintedMaskTime else state?.maskTime(time) ?: time
        if (emphasized) lastPaintedMaskTime = maskTime
        for (groupIndex in groups.indices) {
            val group = groups[groupIndex]
            val glyphs = group.glyphs
            val moving = !reduceMotion && ink > 0f && (sweepActive || leadingSweep)
            for (glyphIndex in glyphs.indices) {
                val glyph = glyphs[glyphIndex]
                val started = !settled || glyph.token.begin <= settledThrough
                glyph.envelope = if (moving && started) LyricMotion.envelope(time - group.begin, group.duration, glyph.index, group.count) else 0f
                glyph.halfGrowth = glyph.inkWidth * group.peak * glyph.envelope * .5f
                glyph.shift = 0f
            }
            val sign = if (group.rtl) -1f else 1f
            val middle = (glyphs.size - 1) / 2f
            for (i in (ceil(middle).toInt() - 1) downTo 0) {
                val glyph = glyphs[i]
                val next = glyphs[i + 1]
                glyph.shift = -sign * (glyph.halfGrowth + (if (i + 1 <= middle) next.halfGrowth else 0f) +
                    (if (i + 1 < middle) abs(next.shift) else 0f)) * .5f
            }
            for (i in (kotlin.math.floor(middle).toInt() + 1) until glyphs.size) {
                val glyph = glyphs[i]
                val previous = glyphs[i - 1]
                glyph.shift = sign * (glyph.halfGrowth + (if (i - 1 >= middle) previous.halfGrowth else 0f) +
                    (if (i - 1 > middle) abs(previous.shift) else 0f)) * .5f
            }
        }
        for (rowIndex in sweepRows.indices) {
            val row = sweepRows[rowIndex]
            row.frontier = if (settled && !releasing) {
                val feather = dp(LyricMotion.featherDp)
                if (row.rtl) -feather else row.width + feather
            } else sweepFrontier(row, maskTime)
        }
        return maskTime
    }

    override fun onDraw(canvas: Canvas) {
        if (interlude) { drawDots(canvas, SystemClock.uptimeMillis()); return }
        val now = SystemClock.uptimeMillis()
        updateBackingMotion(now)
        val animatingBackingHeight = backingHeightDuration > 0L
        val fade = backingFadeProgress(now)
        val inset = upperInset(now)
        val backingOffset = backingOffsetY(backingValue(backingOpennessFrom, fade), inset)
        val backingScale = currentBackingScale(now)
        val backingAlpha = backingPaintAlpha(backingValue(backingAlphaFrom, fade), backingOffset, backingScale)
        paintedBackingAlpha = backingAlpha
        val ink = currentSweepAlpha(now)
        val maskTime = prepareWordMotion(ink)
        val returningLift = !reduceMotion && wordLiftReturnAt != Long.MIN_VALUE
        var remaining = 1f
        var settledBelowPx = 0f
        if (returningLift) {
            // The fall-back keeps wall-clock pacing so it still finishes while paused, but it inherits
            // the compression of the sweep it retires from instead of drifting back to natural speed.
            val elapsed = ((now - wordLiftReturnAt).coerceAtLeast(0L) * wordLiftReturnRate).toLong()
            LyricMotion.sampleLiftSpring(elapsed, withVelocity = true) { remainingSample, velocityPerSecond ->
                remaining = remainingSample.toFloat()
                if (elapsed > 0L) {
                    settledBelowPx = minOf(
                        0.75 / abs(remainingSample),
                        46.875 / (abs(velocityPerSecond) * wordLiftReturnRate),
                    ).toFloat()
                }
            }
        } else {
            wordLiftTime = if (isWord && (sweepActive || leadingSweep) && !reduceMotion && ink > 0f) maskTime else Long.MIN_VALUE
        }
        val scale = if (isStatic) 1f else currentScale(now)
        val hasReturningLift = drawBlocks(canvas, scale, ink, inset, backingAlpha, backingScale, backingOffset,
            returningLift, remaining, settledBelowPx, null)
        val highlight = hdr
        if (highlight != null && canvas.isHardwareAccelerated && ink > 0f && !isStatic && line != null &&
            width > 0 && height > 0) {
            val node = highlightNode ?: RenderNode("Lyric row").also {
                it.setClipToBounds(false)
                highlightNode = it
            }
            // Keep the blur layer large enough for the whole voice during a height transition.
            val layerTop = if (backingAbove && backingAlpha > 0f) minOf(0, kotlin.math.floor(backingOffset).toInt()) else 0
            node.setPosition(0, layerTop, width, maxOf(height, expandedContentHeight))
            val recording = node.beginRecording()
            try {
                if (layerTop < 0) recording.translate(0f, -layerTop.toFloat())
                drawBlocks(recording, scale, ink, inset, backingAlpha, backingScale, backingOffset,
                    returningLift, remaining, settledBelowPx, highlight)
            } finally {
                node.endRecording()
            }
        } else if (highlightNode != null) discardHighlight()
        if (returningLift && !hasReturningLift) resetWordLift()
        if (!reduceMotion && (hasReturningLift || (animatingBackingHeight && backingEnterTravel < 0f && backingPlaybackElapsed < 0L) ||
                (scaleDuration > 0L && now < scaleAt + scaleDuration) ||
                (alphaDuration > 0L && now < alphaAt + alphaDuration))) {
            postInvalidateOnAnimation()
            // During pause HWUI can refresh just this child's display list, skipping dispatchDraw.
            if (highlight != null) (parent as? FantasticLyricsView)?.postInvalidateOnAnimation()
        }
    }

    private fun drawBlocks(
        canvas: Canvas, scale: Float, ink: Float, inset: Float, backingAlpha: Float, backingScale: Float,
        backingOffset: Float, returningLift: Boolean, remaining: Float, settledBelowPx: Float,
        highlight: LyricHdr?,
    ): Boolean {
        val saved = canvas.save()
        val wordContainerMode = isWord && line != null
        // Untimed voices have no mask to keep future text gray during the lead-in.
        val lineInk = if (leadingSweep) 0f else ink
        val transformLead = wordContainerMode || inset != 0f
        val foregroundSaved = if (transformLead) canvas.save() else saved
        if (inset != 0f) canvas.translate(0f, inset)
        if (wordContainerMode) canvas.scale(scale, scale, foregroundPivotX, foregroundPivotY)
        var drawingBacking = false
        var hasReturningLift = false
        for (blockIndex in blocks.indices) {
            val block = blocks[blockIndex]
            if (highlight != null && (block.translation || (block.pronunciation && block.bands.isEmpty()) ||
                    block.ruby || block.writerCredit || block.attribution || block.agentName)) continue
            if (block.backing) {
                if (!backingVoiceInLayout || backingAlpha <= 0f) continue
                if (!drawingBacking) {
                    // Return to row coordinates before moving the whole backing voice, including annotations.
                    if (transformLead) canvas.restoreToCount(foregroundSaved)
                    drawingBacking = true
                    if (backingAlpha < 1f) {
                        val layerTop = if (backingAbove) minOf(0f, backingOffset) else 0f
                        canvas.saveLayerAlpha(0f, layerTop, width.toFloat(), expandedContentHeight.toFloat(),
                            (255 * backingAlpha).roundToInt())
                    }
                    if (backingOffset != 0f) canvas.translate(0f, backingOffset)
                    if (wordContainerMode) canvas.scale(backingScale, backingScale, backingPivotX, backingPivotY)
                }
            }
            val shifted = canvas.save()
            if (!wordContainerMode) {
                canvas.scale(scale, scale, block.pivotX, block.pivotY)
                if (block.backing) canvas.scale(backingScale, backingScale, backingPivotX, backingPivotY)
            }
            canvas.translate(block.x, block.y)
            if (block.scaleX != 1f) canvas.scale(block.scaleX, 1f)
            if (block.bands.isEmpty()) {
                if (highlight != null) {
                    val high = if (block.backing) LyricMotion.background else LyricMotion.foreground
                    block.paint.setColor(LyricHdr.white)
                    block.paint.alpha = (high * lineInk).roundToInt()
                    block.layout.draw(canvas)
                    block.paint.color = style.textColor
                    canvas.restoreToCount(shifted)
                    continue
                }
                val alpha = when {
                    block.writerCredit -> LyricMotion.secondaryTextAlpha
                    block.attribution -> LyricMotion.secondaryTextAlpha
                    block.pronunciation -> when {
                        isStatic -> 204
                        isWord -> LyricMotion.waiting
                        else -> if (emphasized) 255 else LyricMotion.waiting
                    }
                    block.translation -> if (isStatic) LyricMotion.staticTranslationAlpha else LyricMotion.waiting
                    block.agentName -> when {
                        isStatic -> LyricMotion.staticTranslationAlpha
                        isWord -> LyricMotion.waiting
                        else -> 255
                    }
                    isStatic -> 204
                    block.backing -> (LyricMotion.waiting + (LyricMotion.background - LyricMotion.waiting) * lineInk).roundToInt()
                    else -> (LyricMotion.waiting + (LyricMotion.foreground - LyricMotion.waiting) * lineInk).roundToInt()
                }
                block.paint.alpha = alpha
                if (block.attribution) {
                    val badgeWidth = dp(18f).roundToInt()
                    val badgeLeft = if (layoutDirection == LAYOUT_DIRECTION_RTL) block.layout.width else -badgeWidth
                    attributionBadge.setBounds(badgeLeft, 0, badgeLeft + badgeWidth, dp(20f).roundToInt())
                    attributionBadge.draw(canvas)
                }
                block.layout.draw(canvas)
                block.paint.alpha = 255
            } else {
                for (bandIndex in block.bands.indices) {
                    hasReturningLift = paintBand(canvas, block, block.bands[bandIndex], ink,
                        returningLift, remaining, settledBelowPx, highlight) || hasReturningLift
                }
            }
            canvas.restoreToCount(shifted)
        }
        canvas.restoreToCount(saved)
        return hasReturningLift
    }

    private fun paintBand(
        canvas: Canvas,
        block: Block,
        band: Band,
        ink: Float,
        returningLift: Boolean,
        remaining: Float,
        settledBelowPx: Float,
        highlight: LyricHdr?,
    ): Boolean {
        val extent = block.layout.width.toFloat()
        val row = band.sweepRow
        val rtl = row.rtl
        val feather = dp(LyricMotion.featherDp)
        val frontier = row.frontier
        val unlit = row.width <= 0f || ink <= 0f || if (rtl) frontier >= row.width else frontier <= 0f
        if (highlight != null && unlit) return false
        val lit = if (rtl) frontier <= -feather else frontier >= row.width + feather
        val glow = dp(LyricMotion.glowDp)
        val pad = dp(12f)
        val left = -pad
        val top = band.top - pad
        val right = extent + pad
        val bottom = band.bottom + pad
        val layer = canvas.saveLayer(left, top, right, bottom, null)
        textPaint.set(block.paint)
        if (highlight != null) textPaint.setColor(LyricHdr.white)
        var hasReturningLift = false
        for (glyphIndex in band.glyphs.indices) {
            val glyph = band.glyphs[glyphIndex]
            val rubyMotion = block.rubyMotion
            val motion = rubyMotion?.glyph ?: glyph
            val group = motion.group
            val lift = if (returningLift) {
                val from = motion.liftSamplePx
                if (from == 0f || abs(from) < settledBelowPx) 0f else {
                    hasReturningLift = true
                    from * remaining
                }
            } else if (highlight != null) {
                if (wordLiftTime != Long.MIN_VALUE) motion.liftSamplePx else 0f
            } else if (wordLiftTime != Long.MIN_VALUE) {
                wordLiftAt(motion, wordLiftTime).also { motion.liftSamplePx = it }
            } else 0f
            val scale = 1f + (group?.peak ?: 0f) * motion.envelope
            val saved = canvas.save()
            canvas.translate(motion.shift, lift)
            canvas.scale(scale, scale, rubyMotion?.pivotX ?: (glyph.x + glyph.width / 2),
                rubyMotion?.pivotY ?: band.baseline)
            if (style.enableGlow && motion.envelope > 0f) {
                val opacity = (128 * motion.envelope).roundToInt()
                if (highlight == null) textPaint.setShadowLayer(glow, 0f, 0f, (opacity shl 24) or (style.textColor and 0xffffff))
                else textPaint.setShadowLayer(glow, 0f, 0f, LyricHdr.shadow(opacity / 255f))
            }
            canvas.drawTextRun(block.text, glyph.start, glyph.end, glyph.start, glyph.end,
                glyph.x, band.baseline, glyph.rtl, textPaint)
            textPaint.clearShadowLayer()
            canvas.restoreToCount(saved)
        }
        if (highlight != null) {
            val offset = block.x - row.x
            val high = if (block.backing) LyricMotion.background else LyricMotion.foreground
            val coverage = highlight.sweepMask(ink * high / 255f, lit,
                (sweepBrightEdge(row, feather) - offset) / block.scaleX, (frontier - offset) / block.scaleX)
            canvas.drawRect(left, top, right, bottom, coverage)
            canvas.restoreToCount(layer)
            return hasReturningLift
        }
        mask.shader = null
        mask.color = Color.WHITE
        mask.alpha = 255
        when {
            unlit -> {
                mask.alpha = LyricMotion.waiting
                canvas.drawRect(left, top, right, bottom, mask)
            }
            lit -> {
                val high = if (block.backing) LyricMotion.background else LyricMotion.foreground
                mask.alpha = (LyricMotion.waiting + (high - LyricMotion.waiting) * ink).roundToInt()
                canvas.drawRect(left, top, right, bottom, mask)
            }
            ink < 1f -> {
                // Keep the unsung mask at waiting alpha while fading only the sung portion.
                val retiring = canvas.saveLayer(left, top, right, bottom, mask)
                solid.shader = null
                solid.color = Color.WHITE
                solid.alpha = LyricMotion.waiting
                canvas.drawRect(left, top, right, bottom, solid)
                solid.shader = sweepGradient(block, row, feather, fading = true)
                solid.alpha = (255 * ink).roundToInt()
                canvas.drawRect(left, top, right, bottom, solid)
                solid.shader = null
                canvas.restoreToCount(retiring)
            }
            else -> {
                mask.shader = sweepGradient(block, row, feather, fading = false)
                canvas.drawRect(left, top, right, bottom, mask)
                mask.shader = null
            }
        }
        mask.shader = null
        canvas.restoreToCount(layer)
        return hasReturningLift
    }

    private fun drawDots(canvas: Canvas, now: Long) {
        val duration = interludeEnd - interludeStart - LyricMotion.dotExitMs
        val time = position - interludeStart
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val pivot = if (rtl) width - dp(32f) else dp(32f)
        val sign = if (rtl) -1f else 1f
        // Freeze the last pulse sample at the exit boundary, even mid-cycle.
        var scale = if (reduceMotion) 1f else LyricMotion.dotScale(minOf(time, duration))
        var opacity = 1f
        if (!reduceMotion && time >= duration) {
            val elapsed = time - duration
            val p = LyricMotion.emphasis.getInterpolation(LyricMotion.fraction(elapsed, LyricMotion.dotGrowMs))
            scale += (1.2f - scale) * p
            if (elapsed >= LyricMotion.dotGrowMs) {
                val exit = LyricMotion.dotExit.getInterpolation(
                    LyricMotion.fraction(elapsed - LyricMotion.dotGrowMs, LyricMotion.dotFadeMs))
                scale = 1.2f - .7f * exit
                opacity = 1f - exit
            }
        }
        // Extra space below the dots holds the next verse in place, not a taller dot glyph box.
        val y = minOf(height, collapsedContentHeight) / 2f
        val save = canvas.save()
        val rowScale = currentScale(now)
        canvas.scale(scale * rowScale, scale * rowScale, pivot, y)
        val interval = ((duration + 750) / 3f).roundToInt().toLong()
        val rowAlpha = currentAlpha(now)
        for (i in 0..2) {
            val t = time - i * interval
            val p = LyricMotion.dotProgress.getInterpolation(LyricMotion.fraction(t, if (i < 2) interval else duration - 2 * interval))
            val enter = if (reduceMotion) 1f else LyricMotion.fraction(time - i * 50L, 750)
            solid.color = style.textColor
            solid.alpha = ((LyricMotion.waiting + (LyricMotion.foreground - LyricMotion.waiting) * p) *
                opacity * enter * enter * rowAlpha).roundToInt()
            canvas.drawCircle(pivot + sign * dp(5f + 22f * i), y, dp(5f), solid)
        }
        canvas.restoreToCount(save)
        // Finish row entry and exit animations even when playback is paused.
        if (!reduceMotion && ((scaleDuration > 0L && now < scaleAt + scaleDuration) ||
                (alphaDuration > 0L && now < alphaAt + alphaDuration))) postInvalidateOnAnimation()
    }

    private companion object {
        const val KARAOKE_ROW_MARGIN_DP = 20f
        val SplitCharacters = Regex("[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsHangul}\\p{IsThai}]")
        val JoinedScripts = Regex("[\\p{IsArabic}\\p{IsDevanagari}]")
    }
}
