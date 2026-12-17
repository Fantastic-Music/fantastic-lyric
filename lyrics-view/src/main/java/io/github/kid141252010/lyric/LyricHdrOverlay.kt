package io.github.kid141252010.lyric

import android.graphics.BlendMode
import android.graphics.Color
import android.graphics.HardwareBufferRenderer
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RenderNode
import android.hardware.DataSpace
import android.hardware.HardwareBuffer
import android.hardware.SyncFence
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceControl
import android.view.View
import android.view.ViewTreeObserver
import android.window.SurfaceSyncGroup
import androidx.annotation.RequiresApi
import java.util.function.Consumer
import kotlin.math.roundToInt

/** A non-input child of the window. Only the transparent lyric layer uses extended range. */
@RequiresApi(34)
internal class LyricHdrOverlay(private val list: FantasticLyricsView) : ViewTreeObserver.OnPreDrawListener {
    private val layer = SurfaceControl.Builder().setName("Fantastic lyric highlights")
        .setFormat(PixelFormat.RGBA_F16).setOpaque(false).setHidden(true).build()
    private val executor = list.context.mainExecutor
    private val location = IntArray(2)
    private val crop = Rect()
    private val slots = ArrayList<Slot>(3)
    private val frames = ArrayDeque<Frame>(3)
    private val occlusion = Paint().apply { blendMode = BlendMode.DST_OUT }
    private var pending: SurfaceSyncGroup? = null
    private var closed = false
    private var showing = false
    private var attached = false
    val paint = LyricHdr()
    private var fadeStartedAt = 0L
    val isFading: Boolean
        get() = fadeStartedAt != 0L && SystemClock.uptimeMillis() - fadeStartedAt < FADE_IN_DURATION_MS

    private fun fadeAlpha(): Float {
        val now = SystemClock.uptimeMillis()
        if (fadeStartedAt == 0L) fadeStartedAt = now
        return ((now - fadeStartedAt).toFloat() / FADE_IN_DURATION_MS).coerceIn(0f, 1f)
    }

    private companion object {
        const val FADE_IN_DURATION_MS = 80L
    }

    init {
        list.viewTreeObserver.addOnPreDrawListener(this)
    }

    // Join before ViewRoot begins drawing. A cancelled traversal must never hold the window open.
    override fun onPreDraw(): Boolean {
        if (closed || !list.isDirty || pending != null) return true
        val root = list.rootSurfaceControl ?: return true
        if (!attached) {
            val parent = root.buildReparentTransaction(layer) ?: return true
            parent.use {
                it.setLayer(layer, 1).setDataSpace(layer, DataSpace.DATASPACE_SCRGB_LINEAR)
                    .setExtendedRangeBrightness(layer, LyricHdr.GLOW, LyricHdr.GLOW).apply()
            }
            attached = true
        }
        val sync = SurfaceSyncGroup("Fantastic lyrics")
        if (sync.add(root, null)) {
            pending = sync
            executor.execute { if (pending === sync) finishPending() }
        } else {
            sync.markSyncReady()
            fail("window sync unavailable")
        }
        return true
    }

    private fun finishPending() {
        pending?.markSyncReady()
        pending = null
    }

    fun draw(topFade: Paint, bottomFade: Paint, effects: LyricBlurEffects, bottomOverlayInsetPx: Int, overlayVisibility: Float) {
        val sync = pending ?: return
        pending = null
        var submitted = false
        try {
            if (!list.getLocalVisibleRect(crop) || !hasHighlights()) return
            val slot = acquire() ?: run {
                if (!closed) list.postInvalidateOnAnimation()
                return
            }
            val canvas = slot.node.beginRecording()
            try {
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                for (i in 0 until list.childCount) {
                    val row = list.getChildAt(i) as LyricInkView
                    if (row.visibility != View.VISIBLE || row.alpha <= 0f) continue
                    row.drawHighlight(canvas, effects)
                }
                canvas.drawRect(0f, 0f, list.width.toFloat(), list.height.toFloat(), topFade)
                canvas.drawRect(0f, 0f, list.width.toFloat(), list.height.toFloat(), bottomFade)
                val exclusions = list.hdrExclusions
                if (overlayVisibility > 0f && (bottomOverlayInsetPx > 0 || exclusions.isNotEmpty())) {
                    occlusion.alpha = (255f * overlayVisibility).roundToInt()
                    canvas.drawRect(0f, (list.height - bottomOverlayInsetPx).toFloat(),
                        list.width.toFloat(), list.height.toFloat(), occlusion)
                    list.getLocationInWindow(location)
                    canvas.translate(-location[0].toFloat(), -location[1].toFloat())
                    for (index in exclusions.indices) canvas.drawRect(exclusions[index], occlusion)
                }
            } finally {
                slot.node.endRecording()
            }
            list.getLocationInSurface(slot.position)
            slot.crop.set(crop)
            val frame = Frame(sync, slot)
            slot.renderer.obtainRenderRequest().setColorSpace(LyricHdr.linear).draw(executor, frame)
            slot.busy = true
            frames.addLast(frame)
            showing = true
            submitted = true
        } finally {
            if (!submitted) {
                // A blank or starved frame must remove its predecessor in the same window sync.
                if (!closed && showing) {
                    showing = false
                    frames.addLast(Frame(sync, null))
                    submitReadyFrames()
                } else sync.markSyncReady()
            }
        }
    }

    private fun hasHighlights(): Boolean {
        for (i in 0 until list.childCount) {
            val row = list.getChildAt(i) as LyricInkView
            // Animated backing vocals and glow can extend beyond the measured row. The
            // recording canvas and the frame's viewport crop already clip the actual pixels.
            if (row.hasHighlight && row.visibility == View.VISIBLE && row.alpha > 0f) return true
        }
        return false
    }

    private fun acquire(): Slot? {
        for (slot in slots) if (slot.available()) return slot
        if (slots.size >= 3) return null
        val buffer = try {
            HardwareBuffer.create(list.width, list.height, HardwareBuffer.RGBA_FP16, 1,
                HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or
                    HardwareBuffer.USAGE_COMPOSER_OVERLAY)
        } catch (error: IllegalArgumentException) {
            fail(error.message.orEmpty())
            return null
        }
        return Slot(buffer).also { slots.add(it) }
    }

    // A later recording doesn't invalidate the preceding one. The main executor owns the queue,
    // including hides, so even out-of-order producer callbacks finish their window syncs in order.
    private inner class Frame(val sync: SurfaceSyncGroup, val slot: Slot?) : Consumer<HardwareBufferRenderer.RenderResult> {
        var producer: SyncFence? = null

        override fun accept(result: HardwareBufferRenderer.RenderResult) {
            if (closed) {
                checkNotNull(slot).returnBuffer(result.fence)
                return
            }
            producer = result.fence
            if (result.status != HardwareBufferRenderer.RenderResult.SUCCESS) {
                fail("render status ${result.status}")
                return
            }
            submitReadyFrames()
        }
    }

    private fun submitReadyFrames() {
        while (frames.isNotEmpty()) {
            val frame = frames.first()
            val slot = frame.slot
            val fence = frame.producer
            if (slot != null && fence == null) return
            frames.removeFirst()
            try {
                SurfaceControl.Transaction().use { tx ->
                    if (slot == null) {
                        tx.setAlpha(layer, 0f).setVisibility(layer, false).setBuffer(layer, null)
                    } else {
                        tx.setAlpha(layer, fadeAlpha())
                            .setPosition(layer, slot.position[0].toFloat(), slot.position[1].toFloat())
                            .setCrop(layer, slot.crop).setBuffer(layer, slot.buffer, fence, slot::release)
                            .setVisibility(layer, true)
                    }
                    frame.sync.addTransaction(tx)
                }
            } finally {
                fence?.close()
                frame.sync.markSyncReady()
            }
        }
    }

    private fun fail(reason: String) {
        Log.w("FantasticLyrics", "HDR layer unavailable, using SDR: $reason")
        list.disableHdrLayer()
    }

    fun close() {
        closed = true
        list.viewTreeObserver.removeOnPreDrawListener(this)
        // Detaching also isolates transactions already handed off to the previous song's root
        // sync. None of the per-frame transactions can reparent this layer.
        SurfaceControl.Transaction().use {
            it.setVisibility(layer, false).setBuffer(layer, null).reparent(layer, null).apply()
        }
        finishPending()
        while (frames.isNotEmpty()) {
            val frame = frames.removeFirst()
            frame.producer?.let { fence ->
                fence.close()
                checkNotNull(frame.slot).busy = false
            }
            frame.sync.markSyncReady()
        }
        layer.release()
        // Busy slots are still owned by the producer or compositor. Their callback closes them.
        for (slot in slots) if (!slot.busy) slot.close()
        slots.clear()
    }

    private inner class Slot(val buffer: HardwareBuffer) {
        val crop = Rect()
        val position = IntArray(2)
        val node = RenderNode("Lyric highlights").apply { setPosition(0, 0, buffer.width, buffer.height) }
        val renderer = HardwareBufferRenderer(buffer).apply { setContentRoot(node) }
        var busy = false
        private var releaseFence: SyncFence? = null

        fun release(fence: SyncFence) {
            executor.execute { returnBuffer(fence) }
        }

        fun returnBuffer(fence: SyncFence) {
            if (closed) {
                fence.close()
                close()
                return
            }
            releaseFence = fence
            busy = false
        }

        fun available(): Boolean {
            if (busy) return false
            val fence = releaseFence ?: return true
            if (fence.isValid && fence.signalTime == SyncFence.SIGNAL_TIME_PENDING) return false
            fence.close()
            releaseFence = null
            return true
        }

        fun close() {
            releaseFence?.close()
            renderer.close()
            buffer.close()
        }
    }
}
