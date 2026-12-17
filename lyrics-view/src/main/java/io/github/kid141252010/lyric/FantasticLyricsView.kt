package io.github.kid141252010.lyric

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.util.SparseBooleanArray
import android.view.Choreographer
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.VelocityTracker
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Main-thread lyrics surface. Attach callbacks, set the song, then send a playback anchor with [sync]. */
class FantasticLyricsView @JvmOverloads constructor(
    context: Context,
    attrs: android.util.AttributeSet? = null,
) : RecyclerView(context, attrs) {
    private data class Row(
        val id: Int,
        val begin: Long,
        val end: Long,
        val presentationAt: Long = begin,
        val duration: Long = 560L,
        val lyric: LyricLine? = null,
        val dots: Boolean = false,
        val credits: String = "",
        val attribution: String = "",
        val lyricIndex: Int = -1,
        val gapBeforeOrdinal: Int = -1,
    ) {
        var retiring = false
        val blur = LyricBlurTransition()
        val sweepState = LyricInkView.SweepState()
        val move = LyricMotion.LineMove()
        var moveLayout = -1L
        var moveSnapshot = -1L
        var moveVisualTop = 0f
    }
    private val layout = object : LinearLayoutManager(context) {
        override fun calculateExtraLayoutSpace(state: State, extraLayoutSpace: IntArray) {
            super.calculateExtraLayoutSpace(state, extraLayoutSpace)
            if (moveExtraPx > 0) {
                extraLayoutSpace[0] = maxOf(extraLayoutSpace[0], moveExtraPx)
                extraLayoutSpace[1] = maxOf(extraLayoutSpace[1], moveExtraPx)
            }
        }
    }
    private val ink = InkAdapter()
    private var hdr: LyricHdrOverlay? = null
    private var hdrUnavailable = false
    /** Window-coordinate regions where overlays occlude HDR highlights. */
    var hdrExclusions: List<android.graphics.RectF> = emptyList()
        set(value) {
            field = value
            invalidate()
        }

    private var hdrStableFrames = 0
    private var hdrLastStableFrame = 0L
    private var hdrNeedsStabilization = true

    private fun hdrRequested(visible: Boolean): Boolean = Build.VERSION.SDK_INT >= 34 &&
        lyricsStyle.enableHdr && lyricsStyle.textColor == Color.WHITE && visible && hasWindowFocus() && isHardwareAccelerated &&
        width > 0 && height > 0 &&
        song?.let { it.timing != "None" && it.lines.isNotEmpty() } == true && display?.isHdr == true

    private fun hdrFrameStable(): Boolean = presentationLayoutReady() && !positionCorrectionRequested &&
        !movesRunning && !touch && !browsing && scrollState == SCROLL_STATE_IDLE && !explicitJump &&
        !returnMovePending

    private fun resetHdrStability() {
        hdrStableFrames = 0
        hdrLastStableFrame = 0L
    }

    private fun updateHdr(visible: Boolean = canRunPlaybackFrames()) {
        if (!hdrRequested(visible)) {
            resetHdrStability()
            hdrNeedsStabilization = true
            hdrUnavailable = false
            releaseHdr()
            return
        }
        if (!hdrFrameStable()) {
            resetHdrStability()
            hdrNeedsStabilization = true
            releaseHdr()
            return
        }
        if (hdrUnavailable || hdr != null) return
        invalidate()
    }

    private fun updateHdrAfterSdrDraw() {
        if (!hdrRequested(canRunPlaybackFrames())) {
            resetHdrStability()
            hdrNeedsStabilization = true
            releaseHdr()
            return
        }
        if (hdr != null && !hdrNeedsStabilization) return
        if (!hdrFrameStable()) {
            resetHdrStability()
            hdrNeedsStabilization = true
            releaseHdr()
            return
        }
        if (hdrUnavailable) return
        val now = SystemClock.uptimeMillis()
        if (now > hdrLastStableFrame) {
            hdrLastStableFrame = now
            hdrStableFrames++
        }
        if (hdrStableFrames >= HDR_STABLE_FRAME_COUNT) {
            hdr = try {
                LyricHdrOverlay(this)
            } catch (error: Surface.OutOfResourcesException) {
                Log.w("FantasticLyrics", "HDR layer allocation failed, using SDR", error)
                hdrUnavailable = true
                return
            }
            hdrNeedsStabilization = false
            resetHdrStability()
            invalidate()
            for (i in 0 until childCount) (getChildAt(i) as LyricInkView).hdr = hdr?.paint
        } else {
            postInvalidateOnAnimation()
        }
    }

    internal fun disableHdrLayer() {
        hdrUnavailable = true
        releaseHdr()
    }

    private fun releaseHdr() {
        resetHdrStability()
        hdrNeedsStabilization = true
        if (hdr == null) return
        hdr?.close()
        hdr = null
        for (i in 0 until childCount) (getChildAt(i) as LyricInkView).hdr = null
    }

    private companion object {
        const val HDR_STABLE_FRAME_COUNT = 2
    }


    private val viewportCompositePaint = Paint().apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD)
    }
    private val fading = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }
    private val bottomFading = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }
    private val bottomFadeColors = intArrayOf(Color.BLACK, 0x0d000000, Color.TRANSPARENT, Color.TRANSPARENT)
    private val bottomFadeStops = floatArrayOf(0f, 0f, 0f, 1f)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var song: LyricSong? = null
    private var rows = emptyList<Row>()
    private var lyricRows = emptyList<Row>()
    private var gapRows = emptyList<Row>()
    private var creditRow: Row? = null
    private var displayed = emptyList<Row>()
    private var selected = NO_POSITION
    private var selectedTailId = NO_POSITION
    private var selectedDuration = 560L
    private val emphasizedLyricIds = SparseBooleanArray()
    private val activeSweepRows = ArrayList<Row>()
    private var lineTimeline: LyricLineTimeline? = null
    private var nextGapId = 0
    private var gapSlotHeight = LayoutParams.WRAP_CONTENT
    private var openingGap = false
    private var instant = true
    private var snapScaleChanges = true
    private var hasPlaybackAnchor = false
    private var positionCorrectionRequested = false
    private var browsing = false
    private var touch = false
    private var explicitJump = false
    private var followRestorePending = false
    private var returnMovePending = false
    private val restoreFollow = Runnable {
        // The callback is consumed even when it bails out, so a later call may queue it again.
        followRestorePending = false
        // Paused playback has nothing to follow, so the list stays where the user left it.
        if (!playing || touch || scrollState != SCROLL_STATE_IDLE || !isAttachedToWindow) return@Runnable
        browsing = false
        // Focus blur returns together with the return move instead of on its own timer.
        if (blurBrowsing) {
            cancelBlurRestore()
            blurBrowsing = false
            blurTargetsDirty = true
        }
        positionCorrectionRequested = true
        returnMovePending = true
        updatePosition(force = true)
        returnMovePending = false
    }
    private var generation = 0
    private val blurEffects = if (Build.VERSION.SDK_INT >= 31) LyricBlurEffects() else null
    private var blurEnabled = true
    private var blurOffsetPx = 0
    private var blurBrowsing = false
    private var blurPlaybackGeneration = 0
    private var blurRestore: Runnable? = null
    private var blurGap: Row? = null
    private var blurGapBeforeOrdinal = NO_POSITION
    private var blurTargetsDirty = true
    private var motionFocus = NO_POSITION
    private var overlapHandoff = false
    private var blurHandoff = false
    private var lyricEndMs = 0L
    private val blurFocus = SparseBooleanArray()
    private val nextBlurFocus = SparseBooleanArray()
    private val blurTextIds = SparseBooleanArray()
    private val nextBlurTextIds = SparseBooleanArray()
    private var moveExtraPx = 0
    private var movesRunning = false
    private var moveLayout = 0L
    private var moveInPlaybackTime = false
    private var moveSourceSample = 0L
    private var moveStaggerFrom = NO_POSITION
    private var firstVisibleLyric = Int.MAX_VALUE
    private var pendingMovePosition = NO_POSITION
    private var pendingMoveDuration = 0L
    private var pendingMoveAt = 0L
    private var pendingArrivalAt = 0L
    private var pendingEarliestAt = 0L
    private var pendingPlaybackMove = false
    private var pendingStaggerFrom = NO_POSITION
    private var pendingBackingShare = 0.0
    private var snapToSelection = false
    private var pendingResize = false
    private object AnnotationChange
    private var lyricsStyle = LyricsStyle.Default
    private var pendingStyle: LyricsStyle? = null
    private val applyPendingStyle = Runnable { applyStyleIfSafe() }
    private val phraseMatcher get() = lyricsStyle.phrases
    private val tailAccelerationEnabled get() = lyricsStyle.accelerateTail
    private var phraseMatches: LyricPhraseMatcher.Matches? = null
    private val phraseScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var phraseJob: Job? = null
    private var playing = false
    private val playbackClock = LyricPlaybackClock()
    private var currentTime = 0L
    private var lastDispatched = Long.MIN_VALUE
    private var fadeTopSize = 0
    private var fadeBottomSize = 0
    private var bottomOverlayInsetPx = 0
    private var overlayVisibility = 1f
    private var bottomFadeFirstClear = 0f
    private var bottomFadeSecondClear = 0f
    private var tapTargetStartY = NO_POSITION
    private var overlayTapExclusive: () -> Boolean = { false }
    private var onOverlayTap: (() -> Unit)? = null
    private val revealUnclaimedTap = Runnable { onOverlayTap?.invoke() }
    private var tapTargetDown = false
    private var tapTargetExclusive = false
    private var tapTargetMoved = false
    private var tapTargetDownX = 0f
    private var tapTargetDownY = 0f
    private var tapTargetDownAt = 0L
    private var parentVelocityTracker: VelocityTracker? = null
    private var lastRawTouchY = 0f
    private var animate = true
    private var frameMs = 0L
    private var lastClockSampleAt = 0L
    private var plannedFrameMs = 0L
    private var framePosted = false
    private val playbackFrame = Choreographer.FrameCallback { nanos ->
        framePosted = false
        if (canRunPlaybackFrames()) {
            updateFramePeriod()
            updatePosition(now = nanos / 1_000_000L)
            // A frame-clock handoff continues during a pause or a wait for audio synchronization.
            if (movesRunning && !moveInPlaybackTime && (motionFocus != NO_POSITION || openingGap)) invalidate()
            sampleLineMoves()
            schedulePlaybackFrame()
        }
    }

    /** Optional live position in milliseconds, sampled on the UI thread at word boundaries. */
    var playbackPosition: (() -> Long)? = null
    /** Line start in milliseconds requested by a tap. Leave null to disable tap-to-seek. */
    var onSeek: ((Long) -> Unit)? = null
        set(value) {
            val changed = (field == null) != (value == null)
            field = value
            if (changed) ink.notifyItemRangeChanged(0, displayed.size, AnnotationChange)
        }
    var onUserScroll: (() -> Unit)? = null

    /** Return true to consume a vertical drag delta in pixels. A zero delta also probes ownership at release. */
    var onParentDrag: ((Float) -> Boolean)? = null
    /** Receive X/Y velocity in pixels per second, or zeros on cancellation. Return true to consume release. */
    var onParentDragEnd: ((Float, Float) -> Boolean)? = null
    /** True while tracking a single pointer for possible parent handoff, even before the parent consumes it. */
    val hasParentGesture get() = parentVelocityTracker != null && touch

    /** Attached rows with nonblank accessibility descriptions, not necessarily visible or sung. */
    val attachedDescribedRowCount: Int get() = (0 until childCount).count { getChildAt(it).contentDescription?.isNotBlank() == true }

    /** Bottom overlay inset in pixels and visibility fraction (0 hidden, 1 fully visible). */
    fun setViewportInsets(bottomPx: Int, visibility: Float) {
        val inset = bottomPx.coerceAtLeast(0)
        val fraction = visibility.coerceIn(0f, 1f)
        val insetChanged = bottomOverlayInsetPx != inset
        if (!insetChanged && overlayVisibility == fraction) return
        bottomOverlayInsetPx = inset
        overlayVisibility = fraction
        if (insetChanged) {
            updateViewport()
            if (selected != NO_POSITION && mayMoveList()) layout.scrollToPositionWithOffset(selected, 0)
        } else updateBottomFade()
        invalidate()
    }

    /**
     * Handle taps at or below [startY] in local pixels. A negative start or null callback disables the target.
     * If [exclusive] is false at touch-down, a row seek takes precedence over the overlay tap.
     */
    fun setOverlayTapTarget(startY: Int, exclusive: () -> Boolean, onTap: (() -> Unit)?) {
        tapTargetStartY = startY
        overlayTapExclusive = exclusive
        onOverlayTap = onTap
    }

    private fun updateViewport() {
        val h = height
        if (h <= 0) return
        fadeTopSize = (.07f * h).roundToInt()
        fadeBottomSize = ((.2775f * h).roundToInt() + bottomOverlayInsetPx).coerceAtMost(h)
        fading.shader = LinearGradient(0f, 0f, 0f, fadeTopSize.coerceAtLeast(1).toFloat(),
            Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP)
        val fadeHeight = fadeBottomSize.coerceAtLeast(1).toFloat()
        bottomFadeFirstClear = (.24f * h / fadeHeight).coerceIn(0f, 1f)
        bottomFadeSecondClear = (.2775f * h / fadeHeight).coerceIn(bottomFadeFirstClear, 1f)
        updateBottomFade()
        val topAnchor = if (song?.timing == "None") 0 else focusOffset()
        setPadding(0, topAnchor, 0, fadeBottomSize)
    }

    private fun updateBottomFade() {
        if (height <= 0) return
        // Fixed fade bounds; interpolate between the shown and hidden palettes.
        val hidden = 1f - overlayVisibility
        bottomFadeColors[1] = ((13f + 140f * hidden).toInt() shl 24)
        bottomFadeColors[2] = ((77f * hidden).toInt() shl 24)
        bottomFadeStops[1] = bottomFadeFirstClear + (.3f - bottomFadeFirstClear) * hidden
        bottomFadeStops[2] = bottomFadeSecondClear + (.6f - bottomFadeSecondClear) * hidden
        bottomFading.shader = LinearGradient(0f, (height - fadeBottomSize).toFloat(), 0f, height.toFloat(),
            bottomFadeColors, bottomFadeStops, Shader.TileMode.CLAMP)
    }


    init {
        layoutManager = layout
        adapter = ink
        itemAnimator = null // Row motion supplies its own position-dependent delays.
        setHasFixedSize(true)
        overScrollMode = OVER_SCROLL_NEVER
        clipChildren = false
        clipToPadding = false
        isVerticalScrollBarEnabled = false
        addOnScrollListener(object : OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                cancelBlurRestore()
                if (newState == SCROLL_STATE_DRAGGING) beginBlurBrowsing()
                if (newState == SCROLL_STATE_DRAGGING) {
                    pauseFollowing()
                    isVerticalScrollBarEnabled = true
                    onUserScroll?.invoke()
                }
                scheduleFollowRestore()
                scheduleBlurRestore()
                invalidate()
                updateHdr()
                updateScrollBarVisibility()
                if (newState == SCROLL_STATE_IDLE && pendingStyle != null) post(applyPendingStyle)
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                updateScrollBarVisibility()
                invalidate()
            }
        })
    }

    /** Replaces the document and resets its timeline, even for a repeat of the same song. */
    fun setSong(value: LyricSong?) {
        generation++
        removeCallbacks(revealUnclaimedTap)
        releaseHdr()
        cancelBlurRestore()
        cancelFollowRestore()
        for (i in 0 until childCount) (getChildAt(i) as LyricInkView).clearBlur()
        blurFocus.clear()
        blurTextIds.clear()
        blurGap = null
        blurGapBeforeOrdinal = NO_POSITION
        blurTargetsDirty = true
        lyricEndMs = value?.lines?.maxOfOrNull { it.end } ?: 0L
        song = value
        updateHdr()
        phraseMatches = null
        updateViewport()
        activeSweepRows.clear()
        rows = makeRows(value)
        lyricRows = rows.filter { it.lyric != null }
        gapRows = rows.filter { it.dots }
        creditRow = rows.lastOrNull()?.takeIf { it.lyric == null && !it.dots }
        firstVisibleLyric = Int.MAX_VALUE
        plannedFrameMs = 0L
        lineTimeline = value?.let { song ->
            // Map interlude and credit boundaries from display rows back to source line indices.
            val naturalBegin = BooleanArray(song.lines.size)
            val naturalEnd = BooleanArray(song.lines.size)
            for ((index, row) in rows.withIndex()) {
                if (row.lyric == null) continue
                if (song.timing == "Word") row.sweepState.updateTiming(row.lyric, lyricsStyle.showPronunciation)
                val lyricIndex = row.lyricIndex
                if (rows.getOrNull(index - 1)?.dots == true) naturalBegin[lyricIndex] = true
                val next = rows.getOrNull(index + 1)
                if (next != null && next.lyric == null) naturalEnd[lyricIndex] = true
            }
            LyricLineTimeline(song.lines, naturalBegin, naturalEnd)
        }
        if (!tailAccelerationEnabled) updateSweepSchedule()
        displayed = rows.filterNot { it.dots }
        selected = NO_POSITION
        selectedTailId = NO_POSITION
        selectedDuration = 560L
        emphasizedLyricIds.clear()
        lastDispatched = Long.MIN_VALUE
        playbackClock.reset(spanStarts(value))
        instant = true
        snapScaleChanges = true
        hasPlaybackAnchor = false
        positionCorrectionRequested = false
        explicitJump = false
        browsing = false
        touch = false
        nextGapId = 0
        gapSlotHeight = LayoutParams.WRAP_CONTENT
        stopScroll()
        finishMoves()
        ink.notifyDataSetChanged()
        layout.scrollToPositionWithOffset(0, 0)
        updatePosition(force = true)
        updateScrollBarVisibility()
        scheduleBlurRestore()
        preparePhraseMatches()
    }

    /** Reflow without resetting the song or its playback anchor. */
    fun setStyle(style: LyricsStyle) {
        if (pendingStyle == null && lyricsStyle == style) return
        pendingStyle = style.takeUnless { it == lyricsStyle }
        applyStyleIfSafe()
    }

    private fun applyStyleIfSafe() {
        val next = pendingStyle ?: return
        if (touch || scrollState != SCROLL_STATE_IDLE) return
        if (isComputingLayout || pendingMovePosition != NO_POSITION || pendingResize) {
            removeCallbacks(applyPendingStyle)
            postOnAnimation(applyPendingStyle)
            return
        }
        val anchor = layout.findFirstVisibleItemPosition()
        val offset = layout.findViewByPosition(anchor)?.let {
            layout.getDecoratedTop(it) - (it.layoutParams as LayoutParams).topMargin - paddingTop
        }
        prepareResize()
        val previous = lyricsStyle
        lyricsStyle = next
        pendingStyle = null
        if (previous.showPronunciation != next.showPronunciation && song?.timing == "Word") {
            for (row in lyricRows) row.sweepState.updateTiming(row.lyric ?: continue, next.showPronunciation)
        }
        if (previous.accelerateTail != next.accelerateTail || previous.showPronunciation != next.showPronunciation) {
            updateSweepSchedule()
        }
        setBlur(next.enableBlur, next.blurOffsetPx)
        if (previous.phrases !== next.phrases) {
            phraseMatches = null
            preparePhraseMatches()
        }
        updateHdr()
        ink.notifyItemRangeChanged(0, displayed.size, AnnotationChange)
        if (anchor != NO_POSITION && offset != null) layout.scrollToPositionWithOffset(anchor, offset)
    }

    private fun preparePhraseMatches() {
        phraseJob?.cancel()
        val matcher = phraseMatcher
        val currentSong = song
        if (matcher == null || matcher === LyricPhraseMatcher.EMPTY || currentSong == null) {
            applyPhraseMatches(null)
        } else if (isAttachedToWindow) {
            phraseJob = phraseScope.launch {
                val matches = withContext(Dispatchers.Default) { matcher.prepare(currentSong) }
                if (song === currentSong && phraseMatcher === matcher) applyPhraseMatches(matches)
            }
        }
    }

    private fun applyPhraseMatches(value: LyricPhraseMatcher.Matches?) {
        if (phraseMatches === value) return
        phraseMatches = value
        prepareResize()
        ink.notifyItemRangeChanged(0, displayed.size, AnnotationChange)
    }

    private fun updateSweepSchedule() {
        val timeline = lineTimeline ?: return
        if (song?.timing != "Word") return
        timeline.planSweeps(tailAccelerationEnabled) { lyricRows[it].sweepState.naturalEnd }
        updateSweepDeadlines(timeline)
    }

    private fun setBlur(enabled: Boolean, radiusOffsetPx: Int) {
        val offset = radiusOffsetPx.coerceIn(-10, 10)
        if (blurEnabled == enabled && blurOffsetPx == offset) return
        blurEnabled = enabled
        blurOffsetPx = offset
        blurTargetsDirty = true
        if (!enabled) {
            cancelBlurRestore()
            for (row in rows) row.blur.reset()
            for (i in 0 until childCount) (getChildAt(i) as LyricInkView).clearBlur()
        } else scheduleBlurRestore()
        invalidate()
    }

    private fun pauseFollowing() {
        cancelFollowRestore()
        browsing = true
        firstVisibleLyric = Int.MAX_VALUE
        finishMoves()
    }

    private fun cancelFollowRestore() {
        removeCallbacks(restoreFollow)
        followRestorePending = false
    }

    /** A finger, a fling or the post-interaction hold owns the list; only an explicit jump may move it. */
    private fun userOwnsList(): Boolean = touch || browsing || scrollState != SCROLL_STATE_IDLE

    /** Automatic follow only runs while playing; an explicit jump still positions the list while paused. */
    private fun mayMoveList(): Boolean = !userOwnsList() && (playing || explicitJump)

    private fun scheduleFollowRestore() {
        // A queued restore keeps its own deadline; a later call must not extend the hold.
        if (followRestorePending) return
        if (playing && browsing && !touch && scrollState == SCROLL_STATE_IDLE && isAttachedToWindow) {
            followRestorePending = postDelayed(restoreFollow, LyricMotion.followRestoreMs)
        }
    }

    private fun beginBlurBrowsing() {
        cancelBlurRestore()
        if (blurBrowsing) return
        blurBrowsing = true
        blurTargetsDirty = true
        invalidate()
    }

    private fun cancelBlurRestore() {
        blurRestore?.let { removeCallbacks(it) }
        blurRestore = null
    }

    private fun scheduleBlurRestore() {
        if (blurEffects == null || !blurEnabled || !blurBrowsing || blurRestore != null || touch ||
            scrollState != SCROLL_STATE_IDLE || !isAttachedToWindow) return
        val document = generation
        val playback = blurPlaybackGeneration
        val restore = Runnable {
            blurRestore = null
            if (document != generation || playback != blurPlaybackGeneration || !isAttachedToWindow ||
                touch || scrollState != SCROLL_STATE_IDLE) return@Runnable
            blurBrowsing = false
            blurTargetsDirty = true
            invalidate()
        }
        blurRestore = restore
        postDelayed(restore, LyricMotion.followRestoreMs)
    }

    /**
     * Anchor the clock at [position] in milliseconds on load, play/pause or a position update.
     * Ordinary corrections keep displayed time monotonic. Set [discontinuity] for seeks and repeats
     * to reset the timeline and request realignment even while paused.
     */
    @JvmOverloads
    fun sync(position: Long, playing: Boolean, discontinuity: Boolean = false) {
        updateFramePeriod()
        refreshAnimationScale()
        val now = SystemClock.uptimeMillis()
        if (discontinuity) {
            resetHdrStability()
            releaseHdr()
        }
        if (discontinuity && moveInPlaybackTime) {
            // A seek resets source time. Carry the displayed trajectory into frame time first.
            for (i in 0 until childCount) {
                val row = rowFor(getChildAt(i)) ?: continue
                if (row.moveLayout == moveLayout) row.move.shiftTime(now - moveSourceSample)
            }
            moveInPlaybackTime = false
        }
        playbackClock.sync(position, playing, now, discontinuity)
        positionCorrectionRequested = true
        this.playing = playing
        if (discontinuity || !hasPlaybackAnchor) {
            cancelBlurRestore()
            blurPlaybackGeneration++
            setMotionFocus(NO_POSITION)
            blurTextIds.clear()
            blurTargetsDirty = true
            // First load snaps; an in-song seek retargets from the rows' current visible positions.
            instant = !hasPlaybackAnchor || !isLaidOut || !isAttachedToWindow
            snapScaleChanges = snapScaleChanges || instant || !animate
            activeSweepRows.clear()
            for (row in lyricRows) row.sweepState.reset()
            emphasizedLyricIds.clear()
            lineTimeline?.resetForSeek()
            firstVisibleLyric = Int.MAX_VALUE
            lastDispatched = Long.MIN_VALUE
            positionCorrectionRequested = true
            // Initial anchors and explicit jumps request alignment even while paused.
            explicitJump = true
            cancelFollowRestore()
            browsing = false
            stopScroll()
            if (instant) finishMoves()
        }
        hasPlaybackAnchor = true
        updatePosition(force = true, now = now)
        sampleLineMoves()
        scheduleBlurRestore()
        if (playing) scheduleFollowRestore() else cancelFollowRestore()
        schedulePlaybackFrame()
    }

    /** Refresh the surface when shown again. Resume following unless touch or scrolling owns the list. */
    fun onSurfaceVisible() {
        refreshAnimationScale()
        updateFramePeriod()
        if (touch || scrollState != SCROLL_STATE_IDLE) {
            schedulePlaybackFrame()
            return
        }
        cancelFollowRestore()
        browsing = false
        positionCorrectionRequested = true
        resetHdrStability()
        releaseHdr()
        updatePosition(force = true)
        sampleLineMoves()
        schedulePlaybackFrame()
    }

    private fun canRunPlaybackFrames(): Boolean = isAttachedToWindow && windowVisibility == View.VISIBLE && isShown

    private fun hasTimedLyrics(): Boolean = hasPlaybackAnchor && lyricRows.isNotEmpty() && song?.timing != "None"

    private fun needsPlaybackFrame(): Boolean {
        if (movesRunning && !moveInPlaybackTime) return true
        if ((pendingMovePosition != NO_POSITION || pendingResize) && !isLayoutRequested) return true
        if (!hasTimedLyrics()) return false
        return playing && (lastDispatched < (creditRow?.presentationAt ?: lyricEndMs) || movesRunning)
    }

    private fun schedulePlaybackFrame() {
        if (framePosted || !canRunPlaybackFrames() || !needsPlaybackFrame()) return
        framePosted = true
        Choreographer.getInstance().postFrameCallback(playbackFrame)
    }

    private fun cancelPlaybackFrame() {
        if (!framePosted) return
        Choreographer.getInstance().removeFrameCallback(playbackFrame)
        framePosted = false
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        updateHdr(isVisible && canRunPlaybackFrames())
        if (isVisible && canRunPlaybackFrames()) {
            updateFramePeriod()
            updatePosition(force = true)
            sampleLineMoves()
            schedulePlaybackFrame()
        } else cancelPlaybackFrame()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        updateHdr(hasWindowFocus && canRunPlaybackFrames())
        if (hasWindowFocus) postInvalidateOnAnimation()
    }

    private fun updateFramePeriod() {
        val rate = display?.refreshRate ?: 0f
        frameMs = if (rate.isFinite() && rate > 0f) ceil(1_000.0 / rate).toLong().coerceAtLeast(1L) else 0L
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateFramePeriod()
        refreshAnimationScale()
        snapScaleChanges = true
        updatePosition(force = true)
        blurTargetsDirty = true
        scheduleBlurRestore()
        schedulePlaybackFrame()
        scheduleFollowRestore()
        preparePhraseMatches()
        applyStyleIfSafe()
    }

    private fun refreshAnimationScale() {
        val resolver = context.contentResolver
        val enabled = Settings.Global.getFloat(resolver, "transition_animation_scale", 1f) != 0f ||
            Settings.Global.getFloat(resolver, "window_animation_scale", 1f) != 0f
        if (enabled == animate) return
        animate = enabled
        snapScaleChanges = true
        blurTargetsDirty = true
        if (!enabled) finishMoves()
        invalidate()
    }

    override fun stopNestedScroll(type: Int) {
        super.stopNestedScroll(type)
        if (type == ViewCompat.TYPE_TOUCH) onParentDragEnd?.invoke(0f, 0f)
    }

    override fun onDetachedFromWindow() {
        releaseHdr()
        removeCallbacks(revealUnclaimedTap)
        cancelPlaybackFrame()
        frameMs = 0L
        finishMoves()
        phraseJob?.cancel()
        cancelBlurRestore()
        cancelFollowRestore()
        browsing = false
        explicitJump = false
        blurBrowsing = blurBrowsing || touch || scrollState != SCROLL_STATE_IDLE
        touch = false
        removeCallbacks(applyPendingStyle)
        for (i in 0 until childCount) (getChildAt(i) as LyricInkView).clearBlur()
        onParentDragEnd?.invoke(0f, 0f)
        parentVelocityTracker?.recycle()
        parentVelocityTracker = null
        super.onDetachedFromWindow()
    }

    private fun trackParentGesture(event: MotionEvent) {
        val tracker = parentVelocityTracker ?: return
        // Track raw screen coordinates because the parent may move under the pointer.
        val dx = event.rawX - event.x
        val dy = event.rawY - event.y
        event.offsetLocation(dx, dy)
        try {
            tracker.addMovement(event)
        } finally {
            event.offsetLocation(-dx, -dy)
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        var parentHandledEnd = false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touch = true
                updateHdr()
                removeCallbacks(revealUnclaimedTap)
                tapTargetDown = onOverlayTap != null && tapTargetStartY >= 0 && event.y >= tapTargetStartY
                // Read at DOWN: the previous row click may have rearmed the target before recomposition.
                tapTargetExclusive = tapTargetDown && overlayTapExclusive()
                // Defer pausing automatic follow for touches in the overlay tap region.
                if (!tapTargetDown) pauseFollowing()
                beginBlurBrowsing()
                parentVelocityTracker?.recycle()
                parentVelocityTracker = if (isNestedScrollingEnabled && onParentDrag != null) VelocityTracker.obtain() else null
                lastRawTouchY = event.rawY
                trackParentGesture(event)
                tapTargetMoved = false
                tapTargetDownX = event.x
                tapTargetDownY = event.y
                tapTargetDownAt = event.eventTime
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (abs(event.x - tapTargetDownX) > touchSlop || abs(event.y - tapTargetDownY) > touchSlop) tapTargetMoved = true
                val rawY = event.rawY
                val delta = rawY - lastRawTouchY
                lastRawTouchY = rawY
                trackParentGesture(event)
                if (hasParentGesture && onParentDrag?.invoke(delta) == true) return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                tapTargetMoved = true
                onParentDragEnd?.invoke(0f, 0f)
                parentVelocityTracker?.recycle()
                parentVelocityTracker = null
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                touch = false
                parent?.requestDisallowInterceptTouchEvent(false)
                updateScrollBarVisibility()
                val tracker = parentVelocityTracker
                if (onParentDrag?.invoke(0f) == true) {
                    if (event.actionMasked == MotionEvent.ACTION_UP && tracker != null) {
                        trackParentGesture(event)
                        tracker.computeCurrentVelocity(1000)
                        parentHandledEnd = onParentDragEnd?.invoke(tracker.xVelocity, tracker.yVelocity) == true
                    } else {
                        parentHandledEnd = onParentDragEnd?.invoke(0f, 0f) == true
                    }
                }
                tracker?.recycle()
                parentVelocityTracker = null
            }
        }
        val overlayTap = event.actionMasked == MotionEvent.ACTION_UP && tapTargetDown && !tapTargetMoved &&
            event.eventTime - tapTargetDownAt < ViewConfiguration.getLongPressTimeout()
        val handled = if (parentHandledEnd && event.actionMasked == MotionEvent.ACTION_UP) {
            // RecyclerView must end its touch scroll without starting a competing fling.
            event.action = MotionEvent.ACTION_CANCEL
            try {
                super.dispatchTouchEvent(event)
            } finally {
                event.action = MotionEvent.ACTION_UP
            }
        } else super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) tapTargetDown = false
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) scheduleBlurRestore()
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) scheduleFollowRestore()
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            // A line change during the press updated the selection without moving; re-check the alignment now.
            positionCorrectionRequested = true
            updateHdr()
            schedulePlaybackFrame()
            invalidate()
        }
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            if (pendingStyle != null) post(applyPendingStyle)
        }
        if (overlayTap && !parentHandledEnd) {
            // Defer a non-exclusive tap so a posted row click can claim it first.
            if (tapTargetExclusive) onOverlayTap?.invoke() else post(revealUnclaimedTap)
            return true
        }
        return handled
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        val intercepted = super.onInterceptTouchEvent(event)
        // Own the gesture from DOWN; a row may otherwise post its click after UP dispatch returns.
        return intercepted || (tapTargetDown && tapTargetExclusive)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        resetHdrStability()
        releaseHdr()
        hdrUnavailable = false
        updateHdr()
        updateViewport()
        if (selected != NO_POSITION && mayMoveList()) layout.scrollToPositionWithOffset(selected, 0)
    }

    override fun dispatchDraw(canvas: Canvas) {
        updateVisiblePresentation(snapScaleChanges)
        val blurAnimating = updateBlur(SystemClock.uptimeMillis())
        // Add white highlights over a dark surface. Other colors use source-over blending.
        val composite = if (lyricsStyle.textColor == Color.WHITE) viewportCompositePaint else null
        val layer = if (fading.shader != null) canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), composite) else -1
        super.dispatchDraw(canvas)
        if (layer >= 0) {
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fading)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bottomFading)
            canvas.restoreToCount(layer)
        }
        updateHdrAfterSdrDraw()
        if (Build.VERSION.SDK_INT >= 34 && canvas.isHardwareAccelerated && blurEffects != null) {
            hdr?.draw(fading, bottomFading, blurEffects, bottomOverlayInsetPx, overlayVisibility)
        }
        if (hdr?.isFading == true) postInvalidateOnAnimation()
        if (blurAnimating && isAttachedToWindow) postInvalidateOnAnimation()
    }

    private fun samplePlayback(now: Long): Long {
        lastClockSampleAt = maxOf(now, lastClockSampleAt)
        val position = playbackClock.position(lastClockSampleAt, playbackPosition)
        if (playbackClock.didSynchronize) positionCorrectionRequested = true
        return position
    }

    private fun updatePosition(force: Boolean = false, now: Long = SystemClock.uptimeMillis()) {
        currentTime = samplePlayback(now)
        val timeline = lineTimeline
        val refreshChanged = plannedFrameMs != frameMs
        val moveNeedsRecovery = (pendingMovePosition != NO_POSITION || pendingResize) && !isLayoutRequested
        if (!force && !positionCorrectionRequested && currentTime == lastDispatched &&
            !refreshChanged && !moveNeedsRecovery) return
        val value = song ?: return
        if (isComputingLayout) return
        plannedFrameMs = frameMs
        lastDispatched = currentTime
        val selectedId = displayed.getOrNull(selected)?.id ?: NO_POSITION
        if (moveNeedsRecovery) {
            Log.d("FantasticLyrics", "歌词位移重新请求布局 pendingMove=$pendingMovePosition pendingResize=$pendingResize")
            requestLayout()
        }
        val timed = hasTimedLyrics()
        if (timed) timeline?.update(currentTime, frameMs, if (animate) firstVisibleLyric else Int.MAX_VALUE,
            sourceOnly = explicitJump || browsing || returnMovePending)
        var target = if (timed) lyricRows.getOrNull(timeline?.anchor ?: -1) else null
        var tailId = lyricRows.getOrNull(timeline?.lastSinging ?: -1)?.id ?: target?.id ?: NO_POSITION
        var duration = timeline?.duration ?: 560L
        val gap = if (timed) gapRows.firstOrNull { currentTime >= it.begin && currentTime < it.end } else null
        // Vacate the playback slot once, at the end of the verse. The dots still light at presentationAt.
        val gapAnchors = gap != null && (timeline?.lastSinging ?: -1) < gap.gapBeforeOrdinal
        val activeBlurGap = gap?.takeIf { currentTime >= it.presentationAt }
        if (blurGap !== activeBlurGap) {
            blurGap = activeBlurGap
            blurTargetsDirty = true
        }
        if (timed && timeline?.groupChanged == true) {
            for (row in lyricRows) {
                if (!timeline.contains(row.lyricIndex)) continue
                if (!emphasizedLyricIds[row.id] && value.timing == "Word" &&
                    row.sweepState.activate(currentTime + LyricMotion.wordLeadMs) && !activeSweepRows.contains(row)) {
                    activeSweepRows.add(row)
                }
                emphasizedLyricIds.put(row.id, true)
            }
            blurTargetsDirty = true
        }
        if (timed && timeline != null) {
            // Source membership can stay empty for many frames before the outgoing row moves.
            for (slot in emphasizedLyricIds.size() - 1 downTo 0) {
                val row = rows[emphasizedLyricIds.keyAt(slot) - 1]
                if (!timeline.contains(row.lyricIndex) && !holdsPresentationFocus(row)) {
                    emphasizedLyricIds.delete(row.id)
                    blurTargetsDirty = true
                }
            }
        }

        // The last movement sample can precede drawing. Let the destination draw at full size
        // even when the onset and the end of motion fall in the same frame.
        if (motionFocus != NO_POSITION && timeline != null && !timeline.contains(motionFocus) &&
            !timeline.beforeOnset(motionFocus, currentTime) && !emphasizedLyricIds[lyricRows[motionFocus].id]) {
            setMotionFocus(NO_POSITION)
        }
        if (gapAnchors) {
            target = gap
            tailId = gap.id
            duration = gap.duration
        }
        val credits = creditRow
        if (timed && credits != null && currentTime >= credits.presentationAt) {
            target = credits
            tailId = credits.id
            duration = credits.duration
        }
        val gapId = gap?.id ?: 0
        val topologyReflow = gapId != nextGapId
        if (explicitJump || returnMovePending || userOwnsList()) openingGap = false
        if (topologyReflow) {
            gapSlotHeight = if (gapAnchors) measureGapSlot(gap) else LayoutParams.WRAP_CONTENT
            openingGap = gapSlotHeight > 0
            val old = displayed.indexOfFirst { it.id == nextGapId }
            if (old >= 0) {
                displayed = displayed.toMutableList().apply { removeAt(old) }
                ink.notifyItemRemoved(old)
            }
            if (gap != null) {
                val at = gap.gapBeforeOrdinal
                displayed = displayed.toMutableList().apply { add(at, gap) }
                ink.notifyItemInserted(at)
            }
            nextGapId = gapId
            selected = displayed.indexOfFirst { it.id == selectedId }
        }
        val targetIndex = when {
            target == null -> NO_POSITION
            target.dots -> target.gapBeforeOrdinal
            target.lyric == null -> displayed.lastIndex
            gap != null && target.lyricIndex >= gap.gapBeforeOrdinal -> target.lyricIndex + 1
            else -> target.lyricIndex
        }
        if (timed) {
            val selectionChanged = targetIndex != selected
            val snap = instant || (topologyReflow && userOwnsList())
            selected = targetIndex
            selectedTailId = tailId
            selectedDuration = duration
            if (explicitJump && (selected == NO_POSITION || !mayMoveList())) finishMoves()
            if (selected != NO_POSITION && mayMoveList() &&
                (selectionChanged || topologyReflow || snap || positionCorrectionRequested || moveNeedsRecovery)) {
                val anchor = layout.findViewByPosition(selected)
                val aligned = anchor != null && layout.getDecoratedTop(anchor) -
                    (anchor.layoutParams as LayoutParams).topMargin == paddingTop
                val seekReplacesMove = explicitJump && (movesRunning || pendingMovePosition != NO_POSITION || pendingResize)
                if (topologyReflow || snap || seekReplacesMove ||
                    (pendingMovePosition != selected && (selectionChanged || !aligned))) {
                    val playbackMove = if (
                        playing && !explicitJump && !returnMovePending && target?.lyric != null &&
                            (selectionChanged || topologyReflow || moveNeedsRecovery ||
                                (timeline != null && currentTime < timeline.moveStartsAt))
                    ) timeline else null
                    val addedGap = if (gap != null && firstVisibleLyric >= gap.gapBeforeOrdinal) 1 else 0
                    val staggerFrom = if (playbackMove == null || firstVisibleLyric == Int.MAX_VALUE) selected else
                        minOf(selected, firstVisibleLyric + addedGap)
                    val departingId = if (playbackMove != null && selectionChanged && !topologyReflow &&
                        selectedId < displayed[selected].id) selectedId else NO_POSITION
                    moveTo(selected, snap, playbackMove, staggerFrom, departingId)
                }
                snapScaleChanges = snapScaleChanges || snap || !animate
            }
            if (refreshChanged && !selectionChanged && !topologyReflow && !explicitJump && timeline != null &&
                target?.lyric != null) {
                if (pendingMovePosition == selected && pendingPlaybackMove) setPlaybackMoveTimes(timeline)
                else if (pendingMovePosition == NO_POSITION && !pendingResize && movesRunning && moveInPlaybackTime) {
                    refreshPlaybackMove(timeline)
                }
            }
        }
        if (timed && value.timing == "Word" && timeline != null && (timeline.groupChanged || refreshChanged)) {
            updateSweepDeadlines(timeline)
        }
        positionCorrectionRequested = false
        explicitJump = false
        instant = false
        updateScrollBarVisibility()
        invalidate()
    }

    /** Reuse the space above the waiting verse, including wrapped lines and any still-visible backing. */
    private fun measureGapSlot(gap: Row): Int {
        val next = gap.gapBeforeOrdinal
        if (next == 0 || nextGapId != 0 || selected == NO_POSITION || instant || explicitJump ||
            returnMovePending || userOwnsList() || !isLaidOut) return LayoutParams.WRAP_CONTENT
        val waiting = findViewHolderForItemId(lyricRows[next].id.toLong())?.itemView
        if (waiting != null) return (waiting.y.roundToInt() - paddingTop).coerceAtLeast(1)
        val last = findViewHolderForItemId(lyricRows[next - 1].id.toLong())?.itemView
        val bottom = if (last == null) height else
            last.y.roundToInt() + last.height + (last.layoutParams as LayoutParams).bottomMargin
        return (bottom - paddingTop).coerceAtLeast(1)
    }

    private fun updateSweepDeadlines(timeline: LyricLineTimeline) {
        for (row in activeSweepRows) {
            if (!timeline.contains(row.lyricIndex)) continue
            val deadline = timeline.sweepCompletionAt(row.lyricIndex, frameMs)
            row.sweepState.completeBy(if (deadline == Long.MAX_VALUE) deadline else deadline + LyricMotion.wordLeadMs)
        }
    }

    private fun presentationLayoutReady() = isLaidOut && !isComputingLayout && !isLayoutRequested &&
        pendingMovePosition == NO_POSITION && !pendingResize

    private fun updateSweepRows() {
        val time = currentTime + LyricMotion.wordLeadMs
        for (i in activeSweepRows.lastIndex downTo 0) {
            val row = activeSweepRows[i]
            val state = row.sweepState
            if (!state.active) {
                activeSweepRows.removeAt(i)
                continue
            }
            state.observe(time)
            if (lineTimeline?.contains(row.lyricIndex) == true) continue

            val view = findViewHolderForItemId(row.id.toLong())?.itemView
            if (view?.parent !== this) {
                state.retire(time)
                row.retiring = true
                blurTargetsDirty = true
                activeSweepRows.removeAt(i)
            }
        }
    }

    private fun updateVisiblePresentation(snap: Boolean) {
        val now = SystemClock.uptimeMillis()
        // Browsing and seeks invalidate the playback viewport. Wait for realignment
        // before using it for stagger again, even if a new move interrupts the return.
        val trackViewport = !browsing && (firstVisibleLyric != Int.MAX_VALUE ||
            (pendingMovePosition == NO_POSITION && !movesRunning))
        firstVisibleLyric = Int.MAX_VALUE
        for (i in 0 until childCount) {
            val view = getChildAt(i) as LyricInkView
            val position = getChildAdapterPosition(view)
            if (position == NO_POSITION) continue
            val row = displayed.getOrNull(position) ?: continue
            // After removal and before layout, the same index may refer to a neighbor. Check the stable ID.
            if (getChildViewHolder(view).itemId != row.id.toLong()) continue
            updateInk(view, row, snap, now)
            // Dots are still unlit when the outgoing backing needs the room below the lead.
            val next = getChildAt(if (openingGap && position + 1 == selected) i + 2 else i + 1)
            view.updateBackingRoom(getChildAt(i - 1) as? LyricInkView, next, now)
            val visualTop = view.top + view.translationY
            if (trackViewport && visualTop < height && visualTop + view.visibleContentHeight(now) > 0f) {
                val ordinal = if (row.dots) row.gapBeforeOrdinal else row.lyricIndex
                if (ordinal >= 0) firstVisibleLyric = minOf(firstVisibleLyric, ordinal)
            }
        }
        updateSweepRows()
        // A bind or a backing height change may have requested layout while applying the presentation.
        if (presentationLayoutReady()) snapScaleChanges = false
    }

    /** Reserve the longer of the two row exits. Reduced motion keeps the original fade cutoff. */
    private fun dotsPresented(row: Row): Boolean {
        val lead = if (animate) LyricMotion.dotRowExitMs else LyricMotion.lineAlphaEnterMs
        return currentTime >= row.presentationAt && currentTime < row.end - lead
    }

    /** Publish a playback destination only when layout commits it, not while the move is queued. */
    private fun setMotionFocus(index: Int) {
        val overlap = index != NO_POSITION && lineTimeline?.overlapMove == true
        if (motionFocus == index && overlapHandoff == overlap) return
        overlapHandoff = overlap
        motionFocus = index
        blurHandoff = index != NO_POSITION
        blurTargetsDirty = true
    }

    private fun yieldsFocus(row: Row): Boolean = motionFocus != NO_POSITION && row.lyric != null &&
        lineTimeline?.yieldsTo(row.lyricIndex, motionFocus) == true

    private fun holdsPresentationFocus(row: Row): Boolean {
        if (userOwnsList() || explicitJump) return false
        val timeline = lineTimeline ?: return false
        if (!timeline.holdsPresentationFocus(row.lyricIndex, currentTime, frameMs, firstVisibleLyric)) return false
        // Layout can trail the scheduled departure. Use the outgoing row's own translation.
        if (!animate) return timeline.anchor == row.lyricIndex
        if (!yieldsFocus(row)) return true
        val view = findViewHolderForItemId(row.id.toLong())?.itemView as? LyricInkView ?: return false
        return moveProgress(view, row) <= 0f
    }

    private fun moveProgress(view: LyricInkView, row: Row): Float =
        if (movesRunning && row.moveLayout == moveLayout &&
            (openingGap || (motionFocus != NO_POSITION && moveStaggerFrom != NO_POSITION)))
            row.move.progress(view.top + view.translationY) else 1f

    private fun leavingFocus(row: Row): Boolean = when {
        row.lyric == null -> false
        openingGap -> row.lyricIndex < selected
        motionFocus == NO_POSITION -> false
        overlapHandoff -> row.lyricIndex < motionFocus && !emphasizedLyricIds[row.id]
        else -> yieldsFocus(row)
    }

    private fun updateInk(view: LyricInkView, row: Row, snap: Boolean, now: Long) {
        val sourceEmphasized = row.lyric != null && lineTimeline?.contains(row.lyricIndex) == true
        val emphasized = if (row.dots) dotsPresented(row) else row.lyric != null && emphasizedLyricIds[row.id]
        // Preview only the timed mask. Membership, tail acceleration and the playback slot stay on source time.
        val leadingSweep = !emphasized && hasPlaybackAnchor && row.lyric != null && row.sweepState.canLead(currentTime) &&
            lineTimeline?.beforeOnset(row.lyricIndex, currentTime) == true
        val paintChanged = view.position != currentTime || view.reduceMotion != !animate
        view.position = currentTime
        view.reduceMotion = !animate
        val focus = when {
            leavingFocus(row) -> LyricMotion.FocusMotion.EXIT
            !overlapHandoff && motionFocus != NO_POSITION && row.lyricIndex == motionFocus -> LyricMotion.FocusMotion.ENTER
            else -> LyricMotion.FocusMotion.NONE
        }
        if (row.dots) {
            view.interludeStart = row.begin
            view.interludeEnd = row.end
        }
        val manual = userOwnsList()
        val retirementStarted = view.setLinePresentation(
            emphasized, sourceEmphasized, leadingSweep, snap || !animate, now, focus, moveProgress(view, row),
            focusTop = if (manual) NO_POSITION else paddingTop,
            drawing = !isComputingLayout,
            backingPreview = if (view.canAnimateBacking && hasPlaybackAnchor && !snap && !emphasized && !manual &&
                !returnMovePending && !explicitJump && focus == LyricMotion.FocusMotion.NONE) {
                lineTimeline?.backingPreview(row.lyricIndex, currentTime, frameMs) ?: 0f
            } else 0f,
        )
        if (emphasized || leadingSweep) {
            if (row.retiring) {
                row.retiring = false
                blurTargetsDirty = true
            }
        } else if (retirementStarted && !row.retiring) {
            row.retiring = true
            blurTargetsDirty = true
        }
        if (paintChanged) view.invalidate()
    }

    private fun sameIds(first: SparseBooleanArray, second: SparseBooleanArray): Boolean {
        if (first.size() != second.size()) return false
        for (i in 0 until first.size()) if (first.keyAt(i) != second.keyAt(i)) return false
        return true
    }

    private fun copyIds(from: SparseBooleanArray, to: SparseBooleanArray) {
        to.clear()
        for (i in 0 until from.size()) to.put(from.keyAt(i), true)
    }

    private fun updateBlur(now: Long): Boolean {
        if (Build.VERSION.SDK_INT < 31) return false
        val effects = blurEffects ?: return false
        val value = song
        if (!blurEnabled || !hasPlaybackAnchor || value == null || value.timing == "None" || value.lines.isEmpty()) {
            for (i in 0 until childCount) (getChildAt(i) as LyricInkView).clearBlur()
            return false
        }
        nextBlurTextIds.clear()
        for (i in 0 until childCount) {
            val view = getChildAt(i) as LyricInkView
            val row = rowFor(view) ?: continue
            if (row.lyric != null && !row.retiring && !yieldsFocus(row) && view.hasActiveTextSweep(now)) {
                nextBlurTextIds.put(row.id, true)
            }
        }
        if (!sameIds(blurTextIds, nextBlurTextIds)) {
            copyIds(nextBlurTextIds, blurTextIds)
            blurTargetsDirty = true
        }
        nextBlurFocus.clear()
        if (motionFocus != NO_POSITION) nextBlurFocus.put(motionFocus, true)
        for (i in 0 until emphasizedLyricIds.size()) {
            val row = rows.getOrNull(emphasizedLyricIds.keyAt(i) - 1) ?: continue
            if (row.lyric != null && !yieldsFocus(row)) nextBlurFocus.put(row.lyricIndex, true)
        }
        var gapBefore = NO_POSITION
        val gap = blurGap
        if (nextBlurFocus.size() == 0 && gap != null) {
            val view = findViewHolderForItemId(gap.id.toLong())?.itemView
            if (gap.gapBeforeOrdinal > 0 || (view != null && view.isShown && view.width > 0 && view.height > 0)) {
                gapBefore = gap.gapBeforeOrdinal
            }
        }
        if (nextBlurFocus.size() == 0 && gapBefore == NO_POSITION) {
            for (i in 0 until blurTextIds.size()) {
                val row = rows.getOrNull(blurTextIds.keyAt(i) - 1) ?: continue
                nextBlurFocus.put(row.lyricIndex, true)
            }
            if (nextBlurFocus.size() == 0) {
                // A short vocal gap is not a browsing gesture. Keep a single spatial reference.
                val anchor = lineTimeline?.anchor ?: NO_POSITION
                val fallback = when {
                    currentTime >= lyricEndMs -> value.lines.lastIndex
                    anchor != NO_POSITION -> anchor
                    else -> 0
                }
                nextBlurFocus.put(fallback, true)
            }
        }
        if (gapBefore != blurGapBeforeOrdinal || !sameIds(blurFocus, nextBlurFocus)) {
            blurGapBeforeOrdinal = gapBefore
            copyIds(nextBlurFocus, blurFocus)
            blurTargetsDirty = true
        }
        if (blurTargetsDirty) {
            for (row in rows) if (row.blur.initialized) {
                val follow = blurHandoff && !blurBrowsing && row.moveLayout == moveLayout
                row.blur.retarget(targetBlur(row), now, !animate, follow)
            }
            blurHandoff = false
            blurTargetsDirty = false
        }
        var running = false
        for (i in 0 until childCount) {
            val view = getChildAt(i) as LyricInkView
            val row = rowFor(view)
            if (row == null) {
                view.clearBlur()
                continue
            }
            if (!row.blur.initialized) row.blur.retarget(targetBlur(row), now, !animate)
            view.setBlurRadius(row.blur.radius(now, moveProgress(view, row)), effects)
            running = running || row.blur.running(now)
        }
        return running
    }

    private fun targetBlur(row: Row): Float {
        if (row.dots || blurBrowsing || (!row.retiring && blurTextIds[row.id])) return 0f
        val ordinal = if (row.lyric != null) row.lyricIndex else song?.lines?.lastIndex ?: return 0f
        val gap = blurGapBeforeOrdinal
        val radius = if (gap != NO_POSITION) {
            val relative = ordinal - gap
            LyricBlur.radius(if (relative < 0) relative else relative + 1)
        } else {
            var nearest = 18f
            for (i in 0 until blurFocus.size()) nearest = minOf(nearest, LyricBlur.radius(ordinal - blurFocus.keyAt(i)))
            nearest
        }
        return LyricBlur.offset(radius, blurOffsetPx)
    }

    private fun rowFor(child: View): Row? = rows.getOrNull(getChildViewHolder(child).itemId.toInt() - 1)

    /** Save screen coordinates before RecyclerView can consume the scroll during measure. */
    private fun captureMoveLayout(departingId: Int = NO_POSITION) {
        if (pendingMovePosition != NO_POSITION || pendingResize) return
        pendingBackingShare = 0.0
        var top = 0f
        var bottom = height.toFloat()
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val row = rowFor(child) ?: continue
            val visualTop = child.top + child.translationY
            row.moveSnapshot = moveLayout + 1L
            row.moveVisualTop = visualTop
            if (row.id == departingId && child is LyricInkView && child.backingSpaceToRelease > 0) {
                // Only the expanded share of the reserved slot contributes to travel.
                val visible = child.visibleContentHeight(lastClockSampleAt)
                val extra = child.backingSpaceToRelease - (child.height - visible)
                if (extra > 0) {
                    val pitch = visible + (child.layoutParams as LayoutParams).bottomMargin
                    pendingBackingShare = extra.toDouble() / pitch
                }
            }
            if (!movesRunning || row.moveLayout != moveLayout) row.move.reset(visualTop)
            val visualBottom = visualTop + child.height
            // Ignore prior extra-layout children when sizing the retained layout envelope.
            if (visualBottom > 0f && visualTop < height) {
                top = minOf(top, visualTop)
                bottom = maxOf(bottom, visualBottom)
            }
        }
        moveExtraPx = maxOf(height, ceil(bottom - top).toInt())
    }

    private fun clearMoveSpace() {
        if (moveExtraPx == 0) return
        moveExtraPx = 0
        requestLayout()
    }

    private fun prepareResize() {
        if (!animate || !isLaidOut || !isAttachedToWindow || !hasPlaybackAnchor || displayed.isEmpty() ||
            pendingResize || pendingMovePosition != NO_POSITION) return
        // Keep both playback and frame-clock handoffs on the geometry-only rebase path.
        if (movesRunning && (motionFocus != NO_POSITION || openingGap)) return
        captureMoveLayout()
        pendingResize = true
        pendingMoveDuration = selectedDuration
        schedulePlaybackFrame()
    }

    private fun setPlaybackMoveTimes(timeline: LyricLineTimeline) {
        pendingMoveAt = timeline.moveStartsAt
        pendingArrivalAt = timeline.moveArrivesAt
        pendingEarliestAt = timeline.moveEarliestAt
    }

    private fun refreshPlaybackMove(timeline: LyricLineTimeline) {
        setPlaybackMoveTimes(timeline)
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val row = rowFor(child) ?: continue
            val position = getChildAdapterPosition(child)
            if (position == NO_POSITION || row.moveLayout != moveLayout) continue
            val stagger = LyricMotion.playbackStagger(position, selected, moveStaggerFrom, pendingMoveAt, pendingEarliestAt)
            row.move.reschedule(pendingMoveAt + stagger, pendingArrivalAt + stagger, currentTime)
        }
        applyLineMoves(lastClockSampleAt, currentTime)
    }

    private fun moveTo(position: Int, snap: Boolean, playbackMove: LyricLineTimeline?, staggerFrom: Int, departingId: Int) {
        val useMotion = animate && !snap && isLaidOut && isAttachedToWindow
        if (useMotion) {
            captureMoveLayout(departingId)
            pendingResize = false
            pendingMovePosition = position
            pendingMoveDuration = if (returnMovePending) LyricMotion.followReturnMs else selectedDuration
            val playbackSchedule = playbackMove?.takeUnless { it.moveStartsNaturally || it.overlapMove }
            pendingPlaybackMove = playbackSchedule != null
            pendingStaggerFrom = if (playbackMove == null) NO_POSITION else staggerFrom
            if (playbackSchedule != null) setPlaybackMoveTimes(playbackSchedule)
            if (playbackMove != null && !snapScaleChanges) {
                val incoming = findViewHolderForItemId(displayed[position].id.toLong())?.itemView as? LyricInkView
                incoming?.prepareBackingEnter(lastClockSampleAt, playbackMove.overlapMove)
            }
            schedulePlaybackFrame()
        } else {
            finishMoves()
            if (playbackMove != null && !playbackMove.overlapMove) setMotionFocus(playbackMove.anchor)
            snapToSelection = true
        }
        layout.scrollToPositionWithOffset(position, 0)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val position = pendingMovePosition
        val managed = position != NO_POSITION || pendingResize
        val tracking = managed || movesRunning
        super.onLayout(changed, l, t, r, b)
        moveLayout++
        if (!userOwnsList() && (playing || position != NO_POSITION || snapToSelection)) {
            // Keep the requested playback offset when LinearLayoutManager closes its end gap.
            val anchor = layout.findViewByPosition(selected)
            if (anchor != null) {
                val offset = paddingTop - layout.getDecoratedTop(anchor) + (anchor.layoutParams as LayoutParams).topMargin
                if (offset != 0) layout.offsetChildrenVertical(offset)
            }
        }
        snapToSelection = false
        if (!tracking) {
            // A clock correction can finish the entire batch before the final collapse layout.
            if (compensatingBacking) {
                resetLineTranslations()
                compensatingBacking = false
            }
            return
        }
        pendingMovePosition = NO_POSITION
        pendingResize = false
        if (userOwnsList()) {
            finishMoves()
            return
        }

        val scheduledMove = position != NO_POSITION && pendingStaggerFrom != NO_POSITION
        if (position != NO_POSITION) {
            val destination = if (scheduledMove) displayed.getOrNull(position)?.lyricIndex else null
            setMotionFocus(destination ?: NO_POSITION)
        }
        val playbackScheduled = scheduledMove && pendingPlaybackMove
        // A geometry-only pass must place rows at the frame already sampled by playbackFrame.
        val frameAt = if (managed) SystemClock.uptimeMillis() else lastClockSampleAt
        val sourceTime = when {
            !managed && moveInPlaybackTime -> moveSourceSample
            moveInPlaybackTime || playbackScheduled -> samplePlayback(frameAt)
            else -> currentTime
        }
        val frameTime = maxOf(frameAt, lastClockSampleAt)
        // Overlap handoffs and missed prewarms start at layout with the row's own spring duration.
        val playbackMove = if (managed) playbackScheduled &&
            pendingArrivalAt - maxOf(sourceTime, pendingMoveAt) > frameMs
            else moveInPlaybackTime
        if (managed && !playbackMove) {
            pendingMoveAt = frameTime
            pendingEarliestAt = frameTime
            pendingArrivalAt = frameTime + pendingMoveDuration
        } else if (playbackScheduled) {
            // A late layout must not put an upper row's entire stagger in the past.
            pendingEarliestAt = maxOf(pendingEarliestAt, minOf(sourceTime, pendingMoveAt))
        }
        lastClockSampleAt = frameTime
        val previousTime = if (moveInPlaybackTime) sourceTime else frameTime
        val now = if (playbackMove) sourceTime else frameTime
        val shift = if (playbackMove == moveInPlaybackTime) 0L else now - previousTime
        moveInPlaybackTime = playbackMove
        if (managed) moveStaggerFrom = if (scheduledMove) pendingStaggerFrom else NO_POSITION
        var fallback = 0f
        var first = NO_POSITION
        var foundSnapshot = false
        if (managed) for (i in 0 until childCount) {
            val child = getChildAt(i)
            val row = rowFor(child) ?: continue
            if (row.moveSnapshot != moveLayout) continue
            val p = getChildAdapterPosition(child)
            if (p == NO_POSITION) continue
            if (!foundSnapshot || row.moveVisualTop + child.height > 0f) {
                fallback = row.moveVisualTop - child.top
                first = p
                foundSnapshot = true
            }
            if (row.moveVisualTop + child.height > 0f) break
        }
        val pivot = if (position != NO_POSITION) position else selected
        val staggerFrom = if (scheduledMove) pendingStaggerFrom else if (first == NO_POSITION) pivot else first
        val backingShare = if (scheduledMove) pendingBackingShare else 0.0
        // The old row keeps its drawing bounds until its backing disappears. Remove that
        // space from each destination above the pivot, including the retiring row itself.
        var releasedSpace = 0
        for (i in childCount - 1 downTo 0) {
            val child = getChildAt(i) as LyricInkView
            val row = rowFor(child) ?: continue
            val p = getChildAdapterPosition(child)
            if (p == NO_POSITION) continue
            if (openingGap && p >= pivot) {
                // Preserve even an unfinished stagger. The next onset captures these same screen coordinates.
                if (managed || row.moveLayout != moveLayout - 1L) {
                    val held = p > pivot && row.moveSnapshot == moveLayout
                    row.move.reset(if (held) row.moveVisualTop else child.top.toFloat())
                }
                row.moveLayout = moveLayout
                continue
            }
            if (p < pivot && leavingFocus(row)) releasedSpace += child.backingSpaceToRelease
            val top = (child.top + releasedSpace).toFloat()
            if (managed) {
                val visualTop = if (row.moveSnapshot == moveLayout) row.moveVisualTop else child.top + fallback
                if (row.moveSnapshot != moveLayout) row.move.reset(visualTop)
                else if (shift != 0L) row.move.shiftTime(shift)
                val stagger = if (scheduledMove) {
                    LyricMotion.playbackStagger(p, pivot, staggerFrom, pendingMoveAt, pendingEarliestAt)
                } else LyricMotion.stagger(maxOf(p, staggerFrom) - staggerFrom)
                val start = pendingMoveAt + stagger
                val end = if (scheduledMove) pendingArrivalAt + stagger else start + pendingMoveDuration
                // Only the incoming row and its followers travel the extra backing height.
                row.move.retarget(top, visualTop, start, end, now, if (p >= pivot) backingShare else 0.0,
                    keepEarlierStart = scheduledMove && p > pivot, replacePendingTiming = !scheduledMove)
            } else if (row.moveLayout == moveLayout - 1L) {
                row.move.rebase(top, now)
            } else {
                row.move.reset(top)
            }
            row.moveLayout = moveLayout
        }
        compensatingBacking = releasedSpace != 0
        applyLineMoves(frameTime, sourceTime)
        schedulePlaybackFrame()
    }

    private fun sampleLineMoves() {
        if (pendingMovePosition != NO_POSITION || pendingResize) return
        if (movesRunning && (!moveInPlaybackTime || currentTime != moveSourceSample)) {
            applyLineMoves(lastClockSampleAt, currentTime)
        }
    }

    private fun applyLineMoves(frameTime: Long, sourceTime: Long) {
        val now = if (moveInPlaybackTime) sourceTime else frameTime
        if (moveInPlaybackTime) moveSourceSample = sourceTime
        val anchor = layout.findViewByPosition(selected)
        val pivot = (if (anchor == null) 0 else indexOfChild(anchor)).coerceAtLeast(0)
        lineMovesInFrame = false
        hdrRowsMoved = false
        if (pivot < childCount) {
            // Keep the playback slot fixed and resolve any crossing outward from it.
            val top = placeMovingRow(pivot, now, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY)
            var upperLimit = if (openingGap) Float.POSITIVE_INFINITY else top
            for (i in pivot - 1 downTo 0) upperLimit = placeMovingRow(i, now, Float.NEGATIVE_INFINITY, upperLimit - 1f)
            var lowerLimit = top
            for (i in pivot + 1 until childCount) lowerLimit = placeMovingRow(i, now, lowerLimit + 1f, Float.POSITIVE_INFINITY)
        }
        // Translation changes can bypass dispatchDraw even on the last, already settled sample.
        if (hdrRowsMoved) invalidate()
        movesRunning = lineMovesInFrame
        if (!movesRunning) {
            openingGap = false
            moveInPlaybackTime = false
            if (pendingMovePosition == NO_POSITION && !pendingResize) clearMoveSpace()
        }
    }

    private var lineMovesInFrame = false
    private var hdrRowsMoved = false
    private var compensatingBacking = false

    private fun placeMovingRow(index: Int, now: Long, minimum: Float, maximum: Float): Float {
        val child = getChildAt(index)
        val row = rowFor(child)
        var top = child.top.toFloat()
        if (row != null && row.moveLayout == moveLayout) {
            if (row.move.sample(now)) lineMovesInFrame = true
            top = row.move.position
        }
        val visualTop = top.coerceIn(minimum, maximum)
        setLineTranslation(child, visualTop - child.top)
        return visualTop
    }

    private fun setLineTranslation(child: View, offset: Float) {
        if (child.translationY == offset) return
        child.translationY = offset
        if (hdr != null) hdrRowsMoved = true
    }

    private fun resetLineTranslations() {
        hdrRowsMoved = false
        for (i in 0 until childCount) setLineTranslation(getChildAt(i), 0f)
        if (hdrRowsMoved) invalidate()
    }

    private fun finishMoves() {
        setMotionFocus(NO_POSITION)
        openingGap = false
        pendingMovePosition = NO_POSITION
        pendingResize = false
        snapToSelection = false
        movesRunning = false
        moveInPlaybackTime = false
        compensatingBacking = false
        clearMoveSpace()
        resetLineTranslations()
    }

    private fun isActiveVisible(): Boolean {
        if (song?.timing == "None") return false
        if (isAdapterPositionVisible(selected) || isAdapterPositionVisible(displayed.indexOfFirst { it.id == selectedTailId })) return true
        val first = layout.findFirstVisibleItemPosition()
        val last = layout.findLastVisibleItemPosition()
        return first != NO_POSITION && last != NO_POSITION && (first..last).any { displayed.getOrNull(it)?.dots == true }
    }

    private fun isAdapterPositionVisible(position: Int): Boolean {
        if (position !in displayed.indices) return false
        val first = layout.findFirstVisibleItemPosition()
        val last = layout.findLastVisibleItemPosition()
        return first != NO_POSITION && last != NO_POSITION && position in first..last
    }

    private fun updateScrollBarVisibility() {
        val keepVisible = browsing && !touch && scrollState == SCROLL_STATE_IDLE && song?.timing != "None" && !isActiveVisible()
        if (scrollState == SCROLL_STATE_IDLE && !keepVisible) isVerticalScrollBarEnabled = false
    }

    private fun focusOffset() = (.08f * height).roundToInt().minus(dp(2f)).coerceAtLeast(0)
    private fun dp(value: Float) = (value * resources.displayMetrics.density).roundToInt()

    private fun spanStarts(song: LyricSong?): LongArray {
        if (song == null || song.timing == "None") return longArrayOf()
        val starts = HashSet<Long>()
        fun addVoice(voice: LyricVoice) {
            for (token in voice.tokens) {
                starts.add(token.begin)
                for (ruby in token.ruby) starts.add(ruby.begin)
            }
        }
        for (line in song.lines) {
            starts.add(line.begin)
            line.upperBackingBegin?.let { starts.add(it) }
            val paragraphBegin = line.paragraphBegin
            val paragraphEnd = line.paragraphEnd
            if (paragraphBegin != null && paragraphEnd != null && paragraphEnd > paragraphBegin) {
                starts.add(paragraphBegin)
            }
            addVoice(line.main)
            addVoice(line.background)
        }
        return starts.toLongArray().apply { sort() }
    }

    private fun makeRows(song: LyricSong?): List<Row> = buildList {
        if (song == null) return@buildList
        var end = 0L
        var id = 1
        for ((index, lyric) in song.lines.withIndex()) {
            val entry = lyric.entryBegin()
            val gap = entry - end
            if (song.timing != "None" && gap >= LyricMotion.interludeMinimum) {
                val gapPresentationAt = if (index == 0) end else end + 300L
                add(Row(id++, end, entry, gapPresentationAt, 750, dots = true, gapBeforeOrdinal = index))
            }
            add(Row(id++, entry, lyric.end, lyric = lyric, lyricIndex = index))
            end = maxOf(end, lyric.end)
        }
        val creditNames = song.credits.filter { it.isNotBlank() }
        val credits = creditNames.takeIf { it.isNotEmpty() }?.joinToString(", ")
            ?.let { context.getString(R.string.fantastic_lyrics_creators, it) }.orEmpty()
        val attribution = if (song.timing == "None") "" else when {
            song.translationAutomatic && song.pronunciationAutomatic -> context.getString(R.string.fantastic_lyrics_automatic_translation_pronunciation)
            song.translationAutomatic -> context.getString(R.string.fantastic_lyrics_automatic_translation)
            song.pronunciationAutomatic -> context.getString(R.string.fantastic_lyrics_automatic_pronunciation)
            else -> ""
        }
        if (credits.isNotEmpty() || attribution.isNotEmpty()) {
            add(Row(id, end + 1000, Long.MAX_VALUE, end + 1000, 850, credits = credits, attribution = attribution))
        }
    }

    private inner class InkAdapter : Adapter<ViewHolder>() {
        init { setHasStableIds(true) }
        override fun getItemCount() = displayed.size
        override fun getItemId(position: Int) = displayed[position].id.toLong()
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LyricInkView(parent.context)
            view.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            return object : ViewHolder(view) {}
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int, payloads: MutableList<Any>) {
            if (payloads.isNotEmpty() && payloads.all { it === AnnotationChange }) {
                val row = displayed[position]
                val view = holder.itemView as LyricInkView
                view.bind(row.lyric, song?.timing ?: "None", row.credits, row.attribution, row.dots,
                    lyricsStyle, phraseMatches, row.sweepState)
                view.isClickable = row.lyric != null && song?.timing != "None" && onSeek != null
                updateInk(view, row, snapScaleChanges, SystemClock.uptimeMillis())
                return
            }
            onBindViewHolder(holder, position)
        }

        override fun onViewAttachedToWindow(holder: ViewHolder) {
            (holder.itemView as LyricInkView).hdr = hdr?.paint
        }

        override fun onViewDetachedFromWindow(holder: ViewHolder) {
            (holder.itemView as LyricInkView).hdr = null
        }

        override fun onViewRecycled(holder: ViewHolder) {
            (holder.itemView as LyricInkView).clearBlur()
            super.onViewRecycled(holder)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val view = holder.itemView as LyricInkView
            view.clearBlur()
            val row = displayed[position]
            val serial = generation
            val timing = song?.timing ?: "None"
            view.translationY = 0f
            view.layoutParams = (view.layoutParams as LayoutParams).apply {
                height = if (row.dots) gapSlotHeight else LayoutParams.WRAP_CONTENT
                topMargin = if (timing == "None" && position == 0) dp(30f) else 0
                bottomMargin = when {
                    position == itemCount - 1 || (row.dots && gapSlotHeight > 0) -> 0
                    timing == "None" -> dp(40f)
                    else -> dp(20f)
                }
            }
            view.bind(row.lyric, timing, row.credits, row.attribution, row.dots,
                lyricsStyle, phraseMatches, row.sweepState)
            if (row.lyric != null) {
                view.setOnClickListener {
                    if (view.rowActivationAllowed && serial == generation && timing != "None") {
                        val seek = onSeek ?: return@setOnClickListener
                        removeCallbacks(revealUnclaimedTap)
                        sync(row.begin, playing, true)
                        seek(row.begin)
                    }
                }
                view.isClickable = timing != "None" && onSeek != null
            } else {
                view.setOnClickListener(null)
                view.isClickable = false
            }
            updateInk(view, row, snapScaleChanges, SystemClock.uptimeMillis())
            if (position == pendingMovePosition && pendingStaggerFrom != NO_POSITION && !snapScaleChanges) {
                view.prepareBackingEnter(lastClockSampleAt, lineTimeline?.overlapMove == true)
            }
        }
    }
}
