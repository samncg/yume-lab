package com.yume.app.input

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** A growable list of pen points: x, y, pressure, tilt, orientation. */
class InkPoints {
    var size = 0
        private set
    var data = FloatArray(STRIDE * 64)
        private set

    fun clear() { size = 0 }

    /** Adds [n] points of [o] from [first] on. */
    fun addAll(o: InkPoints, first: Int = 0, n: Int = o.size - first) {
        if (n <= 0) return
        val need = (size + n) * STRIDE
        if (need > data.size) data = data.copyOf(max(need, data.size * 2))
        System.arraycopy(o.data, first * STRIDE, data, size * STRIDE, n * STRIDE)
        size += n
    }

    fun add(x: Float, y: Float, p: Float, tilt: Float, ori: Float) {
        val i = size * STRIDE
        if (i + STRIDE > data.size) data = data.copyOf(data.size * 2)
        data[i] = x
        data[i + 1] = y
        data[i + 2] = p
        data[i + 3] = tilt
        data[i + 4] = ori
        size++
    }

    fun x(i: Int) = data[i * STRIDE]
    fun y(i: Int) = data[i * STRIDE + 1]
    fun p(i: Int) = data[i * STRIDE + 2]
    fun tilt(i: Int) = data[i * STRIDE + 3]
    fun ori(i: Int) = data[i * STRIDE + 4]

    companion object { const val STRIDE = 5 }
}

/**
 * Turns raw pen samples into the line that is painted.
 *
 * Three smoothers in a row, all working in time rather than in samples (pens
 * report at 120, 240 or 480 Hz, and in batches): the tremor filter from
 * Settings, the stroke assist average, and the brush's own streamline. What
 * comes out is joined by a smooth curve, not by straight segments, with
 * pressure and tilt running along it.
 *
 * Smoothing always lags behind the pen. [tail] gives the rest of the line, up
 * to where the pen is now (or is about to be): exactly what [finish] would add
 * if the pen lifted at this moment. Drawn every frame and taken back before
 * the next, it keeps the ink under the pen however strong the smoothing is.
 *
 * Positions are screen pixels, so the feel does not depend on the zoom.
 */
class InkPath {

    /** Everything that changes from sample to sample, so [tail] can run ahead on a copy. */
    private class State {
        var tNs = 0L
        // The newest raw sample.
        var rx = 0.0; var ry = 0.0; var rp = 0.0; var rt = 0.0; var ro = 0.0
        // Tremor filter (one euro).
        var fx = 0.0; var fy = 0.0; var vx = 0.0; var vy = 0.0
        // Running integrals of the filtered path over time, for the assist average.
        val it = DoubleArray(RING); val ix = DoubleArray(RING); val iy = DoubleArray(RING); val ip = DoubleArray(RING)
        var head = 0
        var count = 0
        // Streamline.
        var sx = 0.0; var sy = 0.0; var sp = 0.0; var st = 0.0; var so = 0.0
        // The streamline once more, to know what it takes off the curves.
        var ux = 0.0; var uy = 0.0
        // The last two points handed to the curve.
        var ax = 0.0; var ay = 0.0; var ap = 0.0; var at = 0.0; var ao = 0.0
        var bx = 0.0; var by = 0.0; var bp = 0.0; var bt = 0.0; var bo = 0.0
        var points = 0

        fun set(o: State) {
            tNs = o.tNs
            rx = o.rx; ry = o.ry; rp = o.rp; rt = o.rt; ro = o.ro
            fx = o.fx; fy = o.fy; vx = o.vx; vy = o.vy
            o.it.copyInto(it); o.ix.copyInto(ix); o.iy.copyInto(iy); o.ip.copyInto(ip)
            head = o.head; count = o.count
            sx = o.sx; sy = o.sy; sp = o.sp; st = o.st; so = o.so
            ux = o.ux; uy = o.uy
            ax = o.ax; ay = o.ay; ap = o.ap; at = o.at; ao = o.ao
            bx = o.bx; by = o.by; bp = o.bp; bt = o.bt; bo = o.bo
            points = o.points
        }
    }

    private val s = State()
    private val ahead = State()

    private var tremor = 0f
    private var assistSec = 0.0
    private var streamTau = 0.0

    // Raw samples of the last few milliseconds, for speed and prediction.
    private val ht = LongArray(HIST)
    private val hx = FloatArray(HIST)
    private val hy = FloatArray(HIST)
    private var hn = 0

    // The pen's own beat, recovered from time stamps that waver.
    private var stamp = 0L
    private var beat = 0.0

    var active = false
        private set

    /** Pen speed in screen px per second, smoothed over about 12 ms. */
    var speed = 0f
        private set

    /** Where the tremor filter alone puts the pen (shapes and holds follow this). */
    val filteredX: Float get() = s.fx.toFloat()
    val filteredY: Float get() = s.fy.toFloat()

    /**
     * @param tremor motion filtering, 0..1
     * @param assist stroke assist, 0..1
     * @param smoothing the brush's streamline, 0..1
     */
    fun begin(x: Float, y: Float, p: Float, tilt: Float, ori: Float, tNs: Long, tremor: Float, assist: Float, smoothing: Float) {
        this.tremor = tremor.coerceIn(0f, 1f)
        assistSec = assist.coerceIn(0f, 1f) * ASSIST_SEC
        // The share of the gap closed per 240 Hz sample, as a time constant.
        val k = max(0.08, 1.0 - smoothing.coerceIn(0f, 1f) * 0.88)
        streamTau = if (k >= 0.999) 0.0 else -SAMPLE_SEC / kotlin.math.ln(1.0 - k)
        s.tNs = tNs
        s.rx = x.toDouble(); s.ry = y.toDouble(); s.rp = p.toDouble(); s.rt = tilt.toDouble(); s.ro = ori.toDouble()
        s.fx = s.rx; s.fy = s.ry; s.vx = 0.0; s.vy = 0.0
        s.head = 0
        s.count = 1
        s.it[0] = 0.0; s.ix[0] = 0.0; s.iy[0] = 0.0; s.ip[0] = 0.0
        s.sx = s.rx; s.sy = s.ry; s.sp = s.rp; s.st = s.rt; s.so = s.ro
        s.ux = s.rx; s.uy = s.ry
        s.bx = s.rx; s.by = s.ry; s.bp = s.rp; s.bt = s.rt; s.bo = s.ro
        s.ax = s.bx; s.ay = s.by; s.ap = s.bp; s.at = s.bt; s.ao = s.bo
        s.points = 1
        hn = 0
        remember(x, y, tNs)
        stamp = tNs
        beat = 0.0
        speed = 0f
        active = true
    }

    fun stop() { active = false }

    private fun remember(x: Float, y: Float, t: Long) {
        if (hn == HIST) {
            System.arraycopy(ht, 1, ht, 0, HIST - 1)
            System.arraycopy(hx, 1, hx, 0, HIST - 1)
            System.arraycopy(hy, 1, hy, 0, HIST - 1)
            hn--
        }
        ht[hn] = t; hx[hn] = x; hy[hn] = y
        hn++
    }

    /** One raw sample; the line it completes is added to [out]. [tNs] 0 = a sample period after the last. */
    fun add(x: Float, y: Float, p: Float, tilt: Float, ori: Float, tNs: Long, out: InkPoints) {
        val t = steady(tNs)
        val dt = (t - s.tNs) / 1e9
        val v = (hypot(x - s.rx, y - s.ry) / dt).toFloat()
        speed += (v - speed) * (1.0 - exp(-dt / 0.012)).toFloat()
        remember(x, y, t)
        step(s, x.toDouble(), y.toDouble(), p.toDouble(), tilt.toDouble(), ori.toDouble(), t, out)
    }

    /**
     * When the sample was really taken. A digitiser samples to a steady beat,
     * but the stamps come from when the system got round to reading it, and a
     * millisecond more or less looks like the pen jerking back and forth.
     */
    private fun steady(tNs: Long): Long {
        if (tNs == 0L) return s.tNs + SAMPLE_NS
        val gap = (tNs - stamp).toDouble()
        stamp = tNs
        if (beat <= 0.0 || gap > beat * 2.6 || gap > 40e6) {
            // The first interval, or the pen rested: start counting anew.
            beat = gap.coerceIn(1e6, 17e6)
            return max(tNs, s.tNs + MIN_STEP_NS)
        }
        beat += (gap - beat) * 0.06
        val due = s.tNs + beat
        return max((due + (tNs - due) * 0.22).toLong(), s.tNs + MIN_STEP_NS)
    }

    /** Runs one sample through the smoothers of [q] and draws the curve on. */
    private fun step(q: State, x: Double, y: Double, p: Double, tilt: Double, ori: Double, t: Long, out: InkPoints) {
        val dt = min(0.05, (t - q.tNs) / 1e9)
        q.tNs = t
        // 1. Tremor: hardly any smoothing at speed, a lot while creeping.
        val ofx = q.fx
        val ofy = q.fy
        if (tremor > 0.001f) {
            val cut0 = 9.0 * (1 - tremor) + 0.7 * tremor
            // The speed over the last few samples only: averaged for longer,
            // a pen going round in a small loop seems to stand still, and the
            // loop is smoothed away.
            val ad = lowPass(dt, 25.0)
            q.vx += ad * ((x - q.rx) / dt - q.vx)
            q.vy += ad * ((y - q.ry) / dt - q.vy)
            val a = lowPass(dt, cut0 + 0.03 * hypot(q.vx, q.vy))
            q.fx += a * (x - q.fx)
            q.fy += a * (y - q.fy)
        } else {
            q.fx = x
            q.fy = y
        }
        // 2. Assist: the average over the last moments, from running integrals
        //    of the path, so it does not depend on how often the pen reports.
        var tx = q.fx
        var ty = q.fy
        var tp = p
        val op = q.rp
        q.rx = x; q.ry = y; q.rp = p; q.rt = tilt; q.ro = ori
        if (assistSec > 0.0005) {
            val i0 = q.head
            val i1 = (q.head + 1) and (RING - 1)
            q.it[i1] = q.it[i0] + dt
            q.ix[i1] = q.ix[i0] + (ofx + q.fx) * 0.5 * dt
            q.iy[i1] = q.iy[i0] + (ofy + q.fy) * 0.5 * dt
            q.ip[i1] = q.ip[i0] + (op + p) * 0.5 * dt
            q.head = i1
            if (q.count < RING) q.count++
            val from = q.it[i1] - assistSec
            // The newest entry at or before the start of the window.
            var k = i1
            var left = q.count - 1
            while (left > 0 && q.it[k] > from) { k = (k - 1) and (RING - 1); left-- }
            val n = (k + 1) and (RING - 1)
            val gap = q.it[n] - q.it[k]
            val f = if (k != i1 && gap > 1e-9) ((from - q.it[k]) / gap).coerceIn(0.0, 1.0) else 0.0
            val t0 = q.it[k] + gap * f
            val w = q.it[i1] - t0
            if (w > 1e-6) {
                tx = (q.ix[i1] - (q.ix[k] + (q.ix[n] - q.ix[k]) * f)) / w
                ty = (q.iy[i1] - (q.iy[k] + (q.iy[n] - q.iy[k]) * f)) / w
                tp = (q.ip[i1] - (q.ip[k] + (q.ip[n] - q.ip[k]) * f)) / w
            }
        }
        // 3. Streamline. Pressure keeps the same pace as the position (or its
        //    own, when that is slower), so the line thins where the pen eased.
        val a = if (streamTau <= 0.0) 1.0 else 1.0 - exp(-dt / streamTau)
        q.sx += (tx - q.sx) * a
        q.sy += (ty - q.sy) * a
        // Smoothing alone would cut every corner and draw a loop too small.
        q.ux += (q.sx - q.ux) * a
        q.uy += (q.sy - q.uy) * a
        q.sp += (tp - q.sp) * min(a, 1.0 - exp(-dt / PRESSURE_TAU))
        val slow = 1.0 - exp(-dt / TILT_TAU)
        q.st += (tilt - q.st) * slow
        var turn = ori - q.so
        while (turn > PI) turn -= 2 * PI
        while (turn < -PI) turn += 2 * PI
        q.so += turn * slow
        curveTo(q, q.sx + (q.sx - q.ux) * KEEP, q.sy + (q.sy - q.uy) * KEEP, q.sp, q.st, q.so, out)
    }

    /** Adds a point to the curve: a quadratic from the last midpoint to the next. */
    private fun curveTo(q: State, x: Double, y: Double, p: Double, tilt: Double, ori: Double, out: InkPoints) {
        val bx = q.bx; val by = q.by; val bp = q.bp; val bt = q.bt; val bo = q.bo
        // Midpoints either side of the last point; it is the control point.
        val first = q.points < 2
        val x0 = if (first) bx else (q.ax + bx) * 0.5
        val y0 = if (first) by else (q.ay + by) * 0.5
        val p0 = if (first) bp else (q.ap + bp) * 0.5
        val t0 = if (first) bt else (q.at + bt) * 0.5
        val o0 = if (first) bo else (q.ao + bo) * 0.5
        val x1 = (bx + x) * 0.5
        val y1 = (by + y) * 0.5
        val p1 = (bp + p) * 0.5
        val t1 = (bt + tilt) * 0.5
        val o1 = (bo + ori) * 0.5
        // Enough pieces that no one sees them: at most 0.04 px off the curve.
        val bend = hypot(x0 - 2 * bx + x1, y0 - 2 * by + y1)
        val n = max(1, min(24, ceil(sqrt(bend / 0.16)).toInt()))
        for (i in 1..n) {
            val f = i / n.toDouble()
            val g = 1 - f
            val c0 = g * g
            val c1 = 2 * g * f
            val c2 = f * f
            out.add(
                (x0 * c0 + bx * c1 + x1 * c2).toFloat(), (y0 * c0 + by * c1 + y1 * c2).toFloat(),
                (p0 * c0 + bp * c1 + p1 * c2).toFloat(), (t0 * c0 + bt * c1 + t1 * c2).toFloat(),
                (o0 * c0 + bo * c1 + o1 * c2).toFloat()
            )
        }
        q.ax = bx; q.ay = by; q.ap = bp; q.at = bt; q.ao = bo
        q.bx = x; q.by = y; q.bp = p; q.bt = tilt; q.bo = ori
        q.points++
    }

    /**
     * The rest of the line, now that the pen has lifted. With [flick], a pen
     * that leaves while still moving fast draws on for a moment as its
     * pressure falls away: contact ends at a pressure the pen can still feel,
     * and without this a quick stroke stops dead instead of tapering out.
     * Without [fade] the pressure stays, for a brush that closes by itself.
     */
    fun finish(out: InkPoints, flick: Boolean, fade: Boolean = true) {
        if (flick && speed > FLICK_SPEED && hn >= 3) {
            velocity(FLICK_NS)
            val lift = s.rp
            val x0 = s.rx
            val y0 = s.ry
            val steps = 5
            for (i in 1..steps) {
                val u = i / steps.toDouble()
                // Slowing to a stop over the flick: half the distance of full speed.
                val d = FLICK_SEC * (u - u * u * 0.5)
                step(s, x0 + velX * d, y0 + velY * d, if (fade) lift * (1 - u) * (1 - u) else lift, s.rt, s.ro,
                    s.tNs + (FLICK_SEC / steps * 1e9).toLong(), out)
            }
        }
        settle(s, out)
        active = false
    }

    /** How fast (px/s) the pen was going when it lifted at [tNs] (0 = right after its last sample). */
    fun liftSpeed(tNs: Long): Float =
        if (tNs != 0L && stamp != 0L && tNs - stamp > REST_NS) 0f else speed

    /** The pen's pressure at its last sample. */
    val pressure: Float get() = s.rp.toFloat()

    /** Which way the pen was heading at its last samples, in degrees, or NaN when it was not. */
    fun heading(): Float {
        if (!velocity(FLICK_NS) || hypot(velX, velY) < 40.0) return Float.NaN
        return Math.toDegrees(kotlin.math.atan2(velY, velX)).toFloat()
    }

    /** The line from what has been painted to the pen, [aheadMs] into the future; changes nothing. */
    fun tail(out: InkPoints, aheadMs: Float) {
        out.clear()
        if (!active) return
        ahead.set(s)
        if (aheadMs > 0f && predict(aheadMs)) {
            step(ahead, (s.rx + predX) , (s.ry + predY), s.rp, s.rt, s.ro, s.tNs + (aheadMs * 1e6).toLong(), out)
        }
        settle(ahead, out)
    }

    /** Lets the smoothers catch up with a pen held still, and ends the curve on it. */
    private fun settle(q: State, out: InkPoints) {
        val x = q.rx
        val y = q.ry
        // The assist average runs out in its own time; the filters close in on the pen.
        val steps = min(40, ceil((assistSec + 3 * streamTau) / SETTLE_SEC).toInt())
        val stepNs = (SETTLE_SEC * 1e9).toLong()
        for (i in 0 until steps) {
            // The tremor filter would take a second to get there: it joins the
            // pen over the same short stretch instead.
            val f = (i + 1.0) / steps
            q.fx += (x - q.fx) * f
            q.fy += (y - q.fy) * f
            stepSettled(q, q.tNs + stepNs, out)
            if (hypot(q.bx - x, q.by - y) < 0.3) break
        }
        // From the last midpoint, through the last point, to the pen.
        if (hypot(q.bx - x, q.by - y) > 0.05 || q.points > 1) curveTo(q, x, y, q.sp, q.st, q.so, out)
        val e = InkPoints.STRIDE * (out.size - 1)
        if (out.size == 0 || abs(out.data[e] - x) > 0.05 || abs(out.data[e + 1] - y) > 0.05) {
            out.add(x.toFloat(), y.toFloat(), q.sp.toFloat(), q.st.toFloat(), q.so.toFloat())
        }
    }

    /** [step] with the tremor filter's output already placed. */
    private fun stepSettled(q: State, t: Long, out: InkPoints) {
        val keepTremor = tremor
        tremor = 0f
        val fx = q.fx
        val fy = q.fy
        val rx = q.rx
        val ry = q.ry
        step(q, fx, fy, q.rp, q.rt, q.ro, t, out)
        q.rx = rx
        q.ry = ry
        tremor = keepTremor
    }

    private var velX = 0.0
    private var velY = 0.0
    private var predX = 0.0
    private var predY = 0.0

    /** Least-squares velocity (px/s) of the raw samples no older than [windowNs]. */
    private fun velocity(windowNs: Long, skipNewest: Int = 0): Boolean {
        velX = 0.0
        velY = 0.0
        val end = hn - skipNewest
        if (end < 2) return false
        val t1 = ht[end - 1]
        var i = end - 1
        while (i > 0 && t1 - ht[i - 1] <= windowNs) i--
        val n = end - i
        if (n < 2) return false
        var mt = 0.0; var mx = 0.0; var my = 0.0
        for (k in i until end) { mt += (ht[k] - t1) / 1e9; mx += hx[k]; my += hy[k] }
        mt /= n; mx /= n; my /= n
        var stt = 0.0; var sx = 0.0; var sy = 0.0
        for (k in i until end) {
            val d = (ht[k] - t1) / 1e9 - mt
            stt += d * d; sx += d * (hx[k] - mx); sy += d * (hy[k] - my)
        }
        if (stt < 1e-9) return false
        velX = sx / stt
        velY = sy / stt
        return true
    }

    /**
     * How far the pen will move in [ms], into [predX], [predY]. The guess backs
     * off where the pen is turning or braking, which is where a wrong one shows.
     */
    private fun predict(ms: Float): Boolean {
        if (hn < 5) return false
        if (!velocity(26_000_000L, skipNewest = 2)) return false
        val ox = velX
        val oy = velY
        if (!velocity(14_000_000L)) return false
        val v = hypot(velX, velY)
        val o = hypot(ox, oy)
        if (v < 60.0 || o < 1.0) return false
        val cos = ((velX * ox + velY * oy) / (v * o)).coerceIn(0.0, 1.0)
        val braking = (v / o).coerceIn(0.0, 1.0)
        val trust = cos * cos * cos * braking * ((v - 60.0) / 200.0).coerceIn(0.0, 1.0)
        predX = velX * ms / 1000.0 * trust
        predY = velY * ms / 1000.0 * trust
        return trust > 0.05
    }

    private fun lowPass(dt: Double, cutoff: Double): Double {
        val tau = 1.0 / (2 * PI * cutoff)
        return 1.0 / (1.0 + tau / dt)
    }

    private companion object {
        /** Integral ring: a power of two, longer than the widest average at 1000 Hz. */
        const val RING = 256
        const val HIST = 24
        /** Smoothing settings are defined at the 240 Hz pens they were tuned with. */
        const val SAMPLE_SEC = 1.0 / 240
        const val SAMPLE_NS = 4_166_667L
        const val MIN_STEP_NS = 400_000L
        /** The assist average at 100 %. */
        const val ASSIST_SEC = 0.096
        const val PRESSURE_TAU = 0.007
        /** Gives curves back the size the streamline takes: exact for gentle ones (sqrt(2) - 1). */
        const val KEEP = 0.41421356
        const val TILT_TAU = 0.012
        const val SETTLE_SEC = 0.004
        /** A pen lifting faster than this (px/s) tapers out. */
        const val FLICK_SPEED = 350f
        const val FLICK_SEC = 0.012
        const val FLICK_NS = 18_000_000L
        /** A pen silent this long before it lifted had stopped. */
        const val REST_NS = 34_000_000L
    }
}
