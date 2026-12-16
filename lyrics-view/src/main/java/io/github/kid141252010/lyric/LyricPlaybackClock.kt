package io.github.kid141252010.lyric

/** Samples playback at span starts; ordinary correction never moves the lyric clock backwards. */
internal class LyricPlaybackClock {
    private var hasAnchor = false
    private var playing = false
    private var timeAtMs = 0L
    private var timeValueMs = 0L
    private var displayedMs = 0L
    private var spanStarts = longArrayOf()
    private var nextSpan = 0
    private var waitingForPlayback = false
    private var waitingUntilMs = 0L
    var didSynchronize = false
        private set

    fun reset(starts: LongArray = longArrayOf()) {
        hasAnchor = false
        playing = false
        timeAtMs = 0L
        timeValueMs = 0L
        displayedMs = 0L
        spanStarts = starts
        nextSpan = 0
        waitingForPlayback = false
        waitingUntilMs = 0L
        didSynchronize = false
    }

    fun sync(positionMs: Long, playing: Boolean, nowMs: Long, discontinuity: Boolean) {
        val sample = positionMs.coerceAtLeast(0L)
        if (!hasAnchor || discontinuity) {
            displayedMs = sample
            nextSpan = 0
            timeValueMs = sample
            timeAtMs = nowMs
            this.playing = playing
            hasAnchor = true
            waitingForPlayback = false
            waitingUntilMs = 0L
            advanceSpans()
            return
        }

        val wasWaiting = waitingForPlayback
        if (this.playing && !wasWaiting) {
            val boundary = spanStarts.getOrElse(nextSpan) { Long.MAX_VALUE }
            displayedMs = maxOf(displayedMs, projected(nowMs).coerceAtMost(boundary))
        }
        if (sample > displayedMs) displayedMs = sample

        timeAtMs = nowMs
        this.playing = playing
        if (wasWaiting && sample < displayedMs) {
            timeValueMs = sample
            waitingForPlayback = true
            waitingUntilMs = if (playing) nowMs + (displayedMs - sample).coerceAtLeast(1L) else 0L
        } else {
            timeValueMs = displayedMs
            waitingForPlayback = false
            waitingUntilMs = 0L
        }
        advanceSpans()
    }

    fun position(nowMs: Long, playbackPosition: (() -> Long)?): Long {
        didSynchronize = false
        if (!hasAnchor || !playing) return displayedMs
        if (waitingForPlayback) {
            if (nowMs < waitingUntilMs) return displayedMs
            correct(playbackPosition?.invoke() ?: projected(nowMs), displayedMs, nowMs)
        } else {
            val projected = projected(nowMs)
            val boundary = spanStarts.getOrNull(nextSpan)
            if (boundary != null && projected >= boundary) {
                correct(playbackPosition?.invoke() ?: projected, boundary, nowMs)
            } else displayedMs = maxOf(displayedMs, projected)
        }
        return displayedMs
    }

    private fun projected(nowMs: Long): Long =
        timeValueMs + if (playing) (nowMs - timeAtMs).coerceAtLeast(0L) else 0L

    private fun correct(positionMs: Long, boundary: Long, nowMs: Long) {
        val sample = positionMs.coerceAtLeast(0L)
        displayedMs = maxOf(displayedMs, boundary, sample)
        timeValueMs = sample
        timeAtMs = nowMs
        // Recheck this span after the measured deficit, not on a source-specific polling interval.
        waitingForPlayback = sample < displayedMs
        waitingUntilMs = nowMs + (displayedMs - sample).coerceAtLeast(0L)
        didSynchronize = true
        advanceSpans()
    }

    private fun advanceSpans() {
        while (nextSpan < spanStarts.size && spanStarts[nextSpan] <= displayedMs) nextSpan++
    }
}
