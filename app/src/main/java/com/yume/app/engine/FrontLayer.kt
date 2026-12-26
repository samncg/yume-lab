package com.yume.app.engine

import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.HardwareBufferRenderer
import android.graphics.Rect
import android.graphics.RenderNode
import android.hardware.DataSpace
import android.hardware.HardwareBuffer
import android.view.SurfaceControl
import android.view.SurfaceView
import androidx.annotation.RequiresApi
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

/**
 * The end of a live stroke, drawn straight into the buffer the display is
 * reading from.
 *
 * A frame drawn the usual way waits its turn: it is queued, picked up at the
 * next refresh and shown at the one after, 20-30 ms after the pen was there.
 * This layer lies over the canvas and has a single buffer that stays on
 * screen; what is drawn into it shows as soon as the scan reaches it. Only the
 * area painted in the last moments is drawn here, exactly as the canvas below
 * draws it a few frames later; the rest is clear, so if the layer is caught
 * half drawn the canvas shows through and nothing flashes.
 *
 * Android 14 and up. Render thread, except [release].
 */
@RequiresApi(34)
internal class FrontLayer private constructor(
    private val control: SurfaceControl,
    private val buffer: HardwareBuffer,
    val width: Int,
    val height: Int
) {
    private val renderer = HardwareBufferRenderer(buffer)
    private val node = RenderNode("Yume front ink").apply { setPosition(0, 0, width, height) }
    private val now = Executor { it.run() }
    private val drawing = AtomicInteger(0)
    /** What the layer was last asked to be; late results of a hidden layer are dropped. */
    @Volatile private var wanted = 0
    @Volatile private var closed = false

    var shown = false
        private set

    init {
        renderer.setContentRoot(node)
    }

    /**
     * Draws [area] (screen px) with [paint] and shows it. Returns false, and
     * draws nothing, while two draws are still under way.
     */
    fun draw(area: Rect, paint: (Canvas) -> Unit): Boolean {
        if (closed || drawing.get() >= 2) return false
        val start = System.nanoTime()
        val c = node.beginRecording(width, height)
        try {
            c.clipRect(area)
            paint(c)
        } finally {
            node.endRecording()
        }
        shown = true
        val turn = wanted
        val sample = InkTrace.newestSample
        drawing.incrementAndGet()
        renderer.obtainRenderRequest().setColorSpace(SRGB).draw(now) { result ->
            // On the system's render thread, where an exception ends the app.
            runCatching {
                drawing.decrementAndGet()
                if (result.status != HardwareBufferRenderer.RenderResult.SUCCESS) return@runCatching
                val fence = result.fence
                // Not between a [hide] and its end: the layer would come back.
                synchronized(this) {
                    // The same buffer again: a display that composes in memory
                    // instead of scanning it out picks the change up with this.
                    if (!closed && turn == wanted) SurfaceControl.Transaction().use {
                        it.setBuffer(control, buffer, fence).setVisibility(control, true).apply()
                    }
                }
                if (InkTrace.on) InkTrace.front(start, sample, fence)
            }
        }
        return true
    }

    @Synchronized
    fun hide() {
        if (!shown) return
        shown = false
        wanted++
        if (closed) return
        SurfaceControl.Transaction().use { it.setVisibility(control, false).apply() }
    }

    @Synchronized
    fun release() {
        if (closed) return
        closed = true
        wanted++
        runCatching {
            SurfaceControl.Transaction().use { it.setVisibility(control, false).reparent(control, null).apply() }
            control.release()
            renderer.close()
            node.discardDisplayList()
            buffer.close()
        }
    }

    companion object {
        private val SRGB = ColorSpace.get(ColorSpace.Named.SRGB)
        private const val USAGE = HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or
            HardwareBuffer.USAGE_COMPOSER_OVERLAY or HardwareBuffer.USAGE_FRONT_BUFFER

        /** A layer over [view], or null when this device or screen position cannot do it. */
        fun over(view: SurfaceView, width: Int, height: Int): FrontLayer? {
            if (width <= 0 || height <= 0) return null
            // Turned against its panel the display has to compose the buffer
            // in memory first, which is what this is meant to avoid.
            if ((view.rootSurfaceControl?.bufferTransformHint ?: return null) != SurfaceControl.BUFFER_TRANSFORM_IDENTITY) return null
            if (!HardwareBuffer.isSupported(width, height, HardwareBuffer.RGBA_8888, 1, USAGE)) return null
            return runCatching {
                val parent = view.surfaceControl
                if (!parent.isValid) return null
                val buffer = HardwareBuffer.create(width, height, HardwareBuffer.RGBA_8888, 1, USAGE)
                val control = SurfaceControl.Builder()
                    .setParent(parent)
                    .setName("Yume front ink")
                    .setHidden(true)
                    .build()
                SurfaceControl.Transaction().use {
                    it.setLayer(control, 1).setDataSpace(control, DataSpace.DATASPACE_SRGB).apply()
                }
                FrontLayer(control, buffer, width, height)
            }.onFailure { android.util.Log.w("Yume", "no front layer: ${it.message}") }.getOrNull()
        }
    }
}
