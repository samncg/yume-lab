package com.yume.app.engine

import android.util.Log

/**
 * Debug and bench builds only: follows pen samples from the digitiser to the screen.
 *
 * Off unless `adb shell setprop log.tag.YumeInk DEBUG` is set when a stroke
 * starts. When the stroke ends it logs one line per frame (the newest sample
 * in it, when drawing started, when it was handed to the display); the times
 * share the clock SurfaceFlinger reports presentation in, so the two can be
 * matched to give pen-to-screen latency.
 */
object InkTrace {
    private const val TAG = "YumeInk"
    private const val MAX = 4096

    @Volatile var on = false
        private set

    private val rows = LongArray(MAX * 4)
    private var n = 0
    private val received = LongArray(MAX)
    private var r = 0
    @Volatile private var newest = 0L

    fun begin() {
        if (!com.yume.app.BuildConfig.INK_TRACE) return
        on = Log.isLoggable(TAG, Log.DEBUG)
        n = 0
        r = 0
        newest = 0L
    }

    /** A pen event reached the app: how old its newest sample already is. */
    fun received(sampleNs: Long) {
        if (!on || r >= MAX) return
        received[r++] = System.nanoTime() - sampleNs
    }

    /** The sample taken at [sampleNs] has been painted. */
    fun painted(sampleNs: Long) {
        if (on && sampleNs > newest) newest = sampleNs
    }

    /** The newest sample painted so far. */
    val newestSample: Long get() = newest

    private val waiter by lazy { java.util.concurrent.Executors.newSingleThreadExecutor() }

    /** A front-buffer draw showing [sample]: logged with the time the GPU was done with it. */
    @androidx.annotation.RequiresApi(33)
    fun front(startNs: Long, sample: Long, fence: android.hardware.SyncFence) {
        if (!on || sample == 0L) return
        waiter.execute {
            if (!fence.await(java.time.Duration.ofMillis(50))) return@execute
            val t = fence.signalTime
            synchronized(this) {
                if (!on || n >= MAX) return@execute
                val i = n * 4
                rows[i] = sample
                rows[i + 1] = startNs
                rows[i + 2] = t
                rows[i + 3] = 1
                n++
            }
        }
    }

    /** A frame showing everything painted so far went to the display's queue. */
    fun frame(startNs: Long) {
        if (!on || newest == 0L) return
        synchronized(this) {
            if (n >= MAX) return
            val i = n * 4
            rows[i] = newest
            rows[i + 1] = startNs
            rows[i + 2] = System.nanoTime()
            rows[i + 3] = 0
            n++
        }
    }

    fun end() {
        if (!on) return
        on = false
        val got = received.copyOf(r)
        got.sort()
        Log.d(TAG, "stroke frames=$n events=$r received p50=${if (r > 0) got[r / 2] / 1000 else 0}us p95=${if (r > 0) got[r * 95 / 100] / 1000 else 0}us")
        for (k in 0 until n) Log.d(TAG, "f ${rows[k * 4]} ${rows[k * 4 + 1]} ${rows[k * 4 + 2]} ${rows[k * 4 + 3]}")
    }
}
