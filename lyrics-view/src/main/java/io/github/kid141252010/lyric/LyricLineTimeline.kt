package io.github.kid141252010.lyric

/** Source-time emphasis and the list's playback-driven movement schedule. */
internal class LyricLineTimeline(
    private val lines: List<LyricLine>,
    /**
     * After an interlude, wait for the natural onset rather than prewarming the next line.
     * Before an interlude or credits, keep the natural end instead of leaving early.
     * The caller marks these neighbors because interludes and credits are absent from [lines].
     */
    private val naturalBegin: BooleanArray,
    private val naturalEnd: BooleanArray,
) {
    private val begins = LongArray(lines.size) { index ->
        val line = lines[index]
        val begin = line.paragraphBegin
        val end = line.paragraphEnd
        line.entryBegin(if (begin != null && end != null && end > begin) begin else line.begin)
    }
    private val ends = LongArray(lines.size) { index ->
        val line = lines[index]
        val begin = line.paragraphBegin
        val end = line.paragraphEnd
        if (begin != null && end != null && end > begin) minOf(end, line.end) else line.end
    }
    private val durations = LongArray(lines.size) { index ->
        val gap = if (!naturalEnd[index] && index + 1 < lines.size) begins[index + 1] - ends[index] else -1L
        LyricMotion.lineDuration(gap)
    }
    private class MoveGroup(
        val anchor: Int,
        val begin: Long,
        val boundary: Long,
        val duration: Long,
        val natural: Boolean,
        val joinsOverlap: Boolean,
    ) {
        // An upper row's negative stagger must not start its exit before its last word.
        var sweepFloor = 0L

        // A fast successor leaves the previous group its singing frame before taking the slot.
        private fun firstFrame(frameMs: Long): Long = when {
            natural || frameMs == 0L -> begin
            boundary == Long.MIN_VALUE -> 0L
            else -> minOf(begin, boundary + frameMs)
        }

        fun earliest(frameMs: Long): Long = maxOf(firstFrame(frameMs), sweepFloor)

        fun arrival(frameMs: Long): Long {
            if (natural) return begin + duration
            val beforeOnset = begin - frameMs
            val first = firstFrame(frameMs)
            val planned = if (beforeOnset >= first) beforeOnset else begin
            if (sweepFloor == 0L) return planned
            // Shift the spring rather than squeezing it into the last few frames before onset.
            val start = maxOf(first, planned - duration)
            return planned + (sweepFloor - start).coerceAtLeast(0L)
        }
    }

    private val groups = ArrayList<MoveGroup>()
    private val groupOf = IntArray(lines.size) { -1 }
    private val overlaps = BooleanArray(lines.size)
    private var tailAccelerationEnabled = true

    init {
        val ordered = lines.indices.filter { ends[it] > begins[it] }.sortedBy { begins[it] }
        var previousEnd = Long.MIN_VALUE
        var groupStartsNaturally = false
        var firstInGroup = -1
        var joinsOverlap = false
        for (i in ordered.indices) {
            val index = ordered[i]
            val begin = begins[index]
            groupStartsNaturally = groupStartsNaturally || naturalBegin[index]
            val next = ordered.getOrNull(i + 1)
            if (firstInGroup < 0) {
                firstInGroup = index
                joinsOverlap = previousEnd > begin
            }
            overlaps[index] = previousEnd > begin || (next != null && begins[next] < ends[index])
            previousEnd = maxOf(previousEnd, ends[index])
            groupOf[index] = groups.size
            if (next != null && begins[next] == begin) continue
            val previous = groups.lastOrNull()?.begin ?: Long.MIN_VALUE
            groups.add(MoveGroup(firstInGroup, begin, previous, durations[firstInGroup], groupStartsNaturally, joinsOverlap))
            groupStartsNaturally = false
            firstInGroup = -1
        }
    }

    private val accepted = BooleanArray(lines.size)
    private var anchorGroup = -1
    // The visual anchor can already be prewarmed. Track the next actual onset separately.
    private var nextOnset = 0
    private var soloSince = Long.MIN_VALUE
    private var nextMembershipAt = Long.MIN_VALUE
    private var firstSinging = -1
    var overlapMove = false
        private set
    var lastSinging = -1
        private set
    var anchor = -1
        private set
    var moveStartsAt = 0L
        private set
    var moveArrivesAt = 0L
        private set
    var moveEarliestAt = 0L
        private set
    var moveStartsNaturally = false
        private set
    private var moveFrameMs = -1L
    var duration = 560L
        private set
    var groupChanged = false
        private set

    fun contains(index: Int): Boolean = accepted[index]

    // An earlier duet does not protect a solo tail from its ordinary departure.
    fun yieldsTo(index: Int, incoming: Int): Boolean =
        ends[index] <= begins[incoming] && (!accepted[index] || firstSinging == lastSinging)

    fun beforeOnset(index: Int, position: Long): Boolean = groupOf[index] >= 0 && position < begins[index]

    // Only voices without an incoming spring need a separate clock. Do not change focus or membership.
    fun backingPreview(index: Int, position: Long, frameMs: Long): Float {
        if (frameMs <= 0L || position >= begins[index]) return 0f
        val ordinal = groupOf[index]
        val group = groups.getOrNull(ordinal) ?: return 0f
        if (ordinal != 0 && !group.natural && !group.joinsOverlap && index == group.anchor) return 0f
        val arrival = (group.begin - frameMs).coerceAtLeast(0L)
        val start = (arrival - LyricMotion.backingEnterMs).coerceAtLeast(0L)
        if (position < start) return 0f
        return LyricMotion.line.getInterpolation(LyricMotion.fraction(position - start, arrival - start))
    }

    private fun start(group: MoveGroup, frameMs: Long): Long =
        maxOf(group.earliest(frameMs), group.arrival(frameMs) - group.duration)

    /** Only an ordinary gap with time to spare before the outgoing row's stagger can hold focus. */
    fun holdsPresentationFocus(index: Int, position: Long, frameMs: Long, firstVisible: Int): Boolean {
        if (lastSinging >= 0 || position < ends[index] || naturalEnd[index] || overlaps[index]) return false
        val currentGroup = groupOf[index]
        if (currentGroup < 0) return false
        val next = groups.getOrNull(currentGroup + 1) ?: return false
        if (next.natural || next.anchor <= index || position >= next.begin) return false
        return departureAt(index, next, frameMs, minOf(firstVisible, next.anchor)) > ends[index]
    }

    private fun departureAt(index: Int, next: MoveGroup, frameMs: Long, firstVisible: Int): Long {
        val moveStart = start(next, frameMs)
        return moveStart + LyricMotion.playbackStagger(index, next.anchor, firstVisible, moveStart, next.earliest(frameMs))
    }

    /** Replan ordinary departures only. Source membership and already committed handoffs stay intact. */
    fun planSweeps(accelerate: Boolean, maskEndAt: (Int) -> Long) {
        tailAccelerationEnabled = accelerate
        for (group in groups) group.sweepFloor = 0L
        if (accelerate) return

        for (index in lines.indices) {
            val group = groupOf[index]
            if (group < 0 || naturalEnd[index]) continue
            val next = groups.getOrNull(group + 1) ?: continue
            val maskEnd = maskEndAt(index)
            if (maskEnd == Long.MIN_VALUE) continue
            val finish = minOf(ends[index], maskEnd - LyricMotion.wordLeadMs)
            next.sweepFloor = maxOf(next.sweepFloor, finish)
        }
        // An earlier voice may outlast later voices. Only the next non-overlapping
        // onset waits for the whole cluster; transfers within it still follow the singers.
        var latest = 0L
        for (group in groups) {
            latest = if (group.natural) 0L else maxOf(latest, group.sweepFloor)
            group.sweepFloor = if (group.joinsOverlap) 0L else latest
        }
    }

    /** Work in source time; the caller applies the word lead when entering the mask clock. */
    fun sweepCompletionAt(index: Int, frameMs: Long): Long {
        if (!tailAccelerationEnabled || naturalEnd[index]) return Long.MAX_VALUE
        // Reconsider the survivor when another voice ends, even if it started after the survivor.
        if (firstSinging != index || lastSinging != index) return ends[index]
        val next = groups.getOrNull(nextOnset) ?: return ends[index]
        if (next.joinsOverlap || next.natural) return ends[index]
        // Plan for this row's own negative stagger, not the later start of the incoming row.
        val handoff = departureAt(index, next, frameMs, index)
        if (handoff <= soloSince + frameMs || handoff >= next.arrival(frameMs)) return ends[index]
        return minOf(ends[index], handoff)
    }

    fun resetForSeek() {
        anchorGroup = -1
        nextOnset = 0
        nextMembershipAt = Long.MIN_VALUE
        firstSinging = -1
        overlapMove = false
        lastSinging = -1
        accepted.fill(false)
        anchor = -1
    }

    fun update(position: Long, frameMs: Long, firstVisible: Int, sourceOnly: Boolean) {
        groupChanged = false
        if (position >= nextMembershipAt) updateMembership(position)

        // A prewarmed cursor can already be ahead of the source when browsing begins.
        // Rebuild just the movement reference, leaving the singers and their sweeps intact.
        if (sourceOnly && anchorGroup >= 0 && position < groups[anchorGroup].begin) {
            anchorGroup = -1
            anchor = -1
        }
        val handoff = !sourceOnly && anchor >= 0 && firstSinging >= 0 && firstSinging != anchor &&
            begins[firstSinging] < ends[anchor] && begins[anchor] < ends[firstSinging]

        // An incoming ordinary row may take over a running spring without waiting for it to settle.
        // An onset inside another voice is a membership event, not a prewarm target.
        var next = anchorGroup
        while (next + 1 < groups.size) {
            val group = groups[next + 1]
            if (position < group.begin) {
                if (sourceOnly || group.natural || group.joinsOverlap || frameMs == 0L ||
                    firstSinging != lastSinging || handoff) break
                val stagger = LyricMotion.stagger(minOf(0, firstVisible - group.anchor))
                if (position < maxOf(group.earliest(frameMs), start(group, frameMs) + stagger)) break
            }
            next++
        }
        anchorGroup = next
        // A short intro uses the first lyric as a spatial reference only. A long
        // intro has its own dots, and membership remains empty until the onset.
        val latest = groups.getOrNull(next) ?: groups.firstOrNull()?.takeUnless { it.natural } ?: return
        val target = when {
            position < latest.begin -> latest.anchor
            firstSinging >= 0 -> firstSinging
            anchor >= 0 && (latest.joinsOverlap || groupOf[anchor] == next) -> anchor
            else -> latest.anchor
        }
        if (target == anchor && (if (overlapMove) !sourceOnly else moveFrameMs == frameMs)) return
        moveFrameMs = frameMs
        val previousAnchor = anchor
        val group = groups[groupOf[target]]
        overlapMove = handoff && target == firstSinging
        anchor = target
        duration = durations[target]
        if (overlapMove) {
            // A handoff is local to the departing row, regardless of how long the ensemble continues.
            moveStartsAt = minOf(ends[previousAnchor], position)
            moveEarliestAt = moveStartsAt
            moveArrivesAt = moveStartsAt + duration
            moveStartsNaturally = false
        } else {
            moveStartsAt = start(group, frameMs)
            moveEarliestAt = group.earliest(frameMs)
            moveArrivesAt = group.arrival(frameMs)
            moveStartsNaturally = group.natural
        }
    }

    private fun updateMembership(position: Long) {
        // A clock correction can skip an entire overlapping voice without changing the surviving IDs.
        while (nextOnset < groups.size && groups[nextOnset].begin <= position) {
            nextOnset++
            groupChanged = true
        }
        nextMembershipAt = groups.getOrNull(nextOnset)?.begin ?: Long.MAX_VALUE
        soloSince = Long.MIN_VALUE
        firstSinging = -1
        lastSinging = -1
        // Collect every interval containing this position in [begin, end), including overlapping voices.
        for (index in lines.indices) {
            val begin = begins[index]
            val end = ends[index]
            val inside = position >= begin && position < end
            if (accepted[index] != inside) {
                accepted[index] = inside
                groupChanged = true
            }
            if (end > position) nextMembershipAt = minOf(nextMembershipAt, end)
            else if (end > begin) soloSince = maxOf(soloSince, end)
            if (inside) {
                soloSince = maxOf(soloSince, begin)
                if (firstSinging < 0) firstSinging = index
                lastSinging = index
            }
        }
    }
}
