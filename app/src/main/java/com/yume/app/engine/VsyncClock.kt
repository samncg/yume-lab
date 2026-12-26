package com.yume.app.engine

import android.os.Handler
import android.os.HandlerThread
import android.view.Choreographer

/**
 * Counts display refreshes for the render thread while a stroke is drawn.
 *
 * Frames handed over faster than the display shows them pile up in its queue,
 * and then every frame waits behind the ones before it. One frame a refresh
 * keeps the queue short.
 */
internal class VsyncClock(private val onTick: () -> Unit) {
    private val thread = HandlerThread("Yume-Vsync", android.os.Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)

    /** Refreshes counted so far. */
    @Volatile var ticks = 0L
        private set
    @Volatile private var wanted = false
    private var running = false

    private val callback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            ticks++
            onTick()
            if (wanted) Choreographer.getInstance().postFrameCallback(this) else running = false
        }
    }

    fun run(on: Boolean) {
        if (on == wanted) return
        wanted = on
        if (on) handler.post {
            if (!running && wanted) {
                running = true
                Choreographer.getInstance().postFrameCallback(callback)
            }
        }
    }

    fun close() {
        wanted = false
        thread.quitSafely()
    }
}
