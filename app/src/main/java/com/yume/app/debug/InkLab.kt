package com.yume.app.debug

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.util.Log
import com.yume.app.YumeApp
import com.yume.app.engine.BrushCategory
import com.yume.app.engine.BrushLibrary
import com.yume.app.engine.BrushPreset
import com.yume.app.engine.DrawingEngine
import com.yume.app.engine.DrawingSession
import com.yume.app.engine.History
import com.yume.app.engine.InputEvent
import com.yume.app.engine.TileStoreConfig
import com.yume.app.engine.Tool
import java.io.File
import java.util.zip.CRC32
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Debug-only: strokes painted the live way (the pen's own samples, smoothed in
 * time and painted as coverage). Modes `inklab` (sheets to look at, the way
 * strokes were painted before against now), `inktest` (checks and hashes) and
 * `inkbench` (how much pen time a stroke costs to paint).
 */
object InkLab {
    private const val TAG = "InkLab"

    /**
     * Every brush, the built-in ones and those saved on this device, painted
     * as the render loop does it: a few milliseconds at a time ([DrawingSession.runInput]
     * with a budget). The other modes paint each stroke in one go and cannot
     * see one that never gets finished, with all that is drawn after it
     * waiting behind it. A flick, a line, a tap and a line in small canvas
     * pixels: all have to be on the layer and in the history, soon.
     */
    fun live(app: YumeApp): String {
        val oldS = TileStoreConfig.useSparseLayers
        TileStoreConfig.useSparseLayers = true
        val out = StringBuilder()
        val even = { u: Float -> min(0.85f, 0.35f + u * 9f) }
        val strokes = listOf(
            "flick" to firm(50, p = even) { t -> floatArrayOf(120f + 1100f * t, 200f + 120f * t) },
            "line" to firm(260, p = even) { t -> floatArrayOf(150f + 900f * t, 480f + 90f * sin(t * 7f)) },
            "tap" to firm(40, p = even) { floatArrayOf(1200f, 640f) },
            "slow" to firm(500, p = even) { t -> floatArrayOf(200f + 260f * t, 720f + 30f * t) }
        )
        var bad = 0
        var slowest = 0L
        var slowestName = ""
        try {
            val all = (com.yume.app.data.PresetStore(app).load() + BrushLibrary.defaults).distinctBy { it.copy(id = "") }
            for (p in all) {
                val size = min(p.size, 300f)
                val b = Bench(1400, 900)
                if (p.category != BrushCategory.Brush) b.engine.fillLayer(b.engine.layers.first().id, 0xFF3A6EA5.toInt())
                // A wet brush without paint of its own needs some to move.
                if (p.bleeds) {
                    b.use(preset("studio-pen", 70f), 0xFFB5452C.toInt())
                    for ((_, s) in strokes) b.play(s, 8)
                }
                b.use(p.copy(size = size), 0xFF24344D.toInt())
                val before = b.pixels()
                var stuck = ""
                var painted = 0L
                val waiting = FloatArray(4096)
                for ((what, s) in strokes) {
                    val count = b.engine.strokeCount
                    val t0 = System.nanoTime()
                    val d = s.first()
                    b.session.pushInput(InputEvent.Down(0, d.x, d.y, d.p, d.tilt, true, false, d.ori, d.t))
                    // Two samples a frame, as a 240 Hz pen gives.
                    for (i in 1 until s.size step 2) {
                        val part = s.subList(i, min(i + 2, s.size))
                        b.session.pushInput(
                            InputEvent.Move(
                                0, FloatArray(part.size) { part[it].x }, FloatArray(part.size) { part[it].y },
                                FloatArray(part.size) { part[it].p }, part.last().tilt, part.last().ori,
                                LongArray(part.size) { part[it].t },
                                FloatArray(part.size * 4) { k ->
                                    val q = part[k / 4]
                                    when (k % 4) { 0 -> q.x; 1 -> q.y; 2 -> q.tilt; else -> q.ori }
                                }
                            )
                        )
                        b.session.runInput(LIVE_BUDGET_NS)
                    }
                    b.session.pushInput(InputEvent.Up(0, s.last().t + 4_000_000L))
                    // Stuck: turn after turn the tip stays where it is.
                    var still = 0
                    var tipX = Float.NaN
                    var tipY = Float.NaN
                    while (b.engine.strokeCount == count && still < 40 && System.nanoTime() - t0 < LIVE_LIMIT_NS) {
                        b.session.runInput(LIVE_BUDGET_NS)
                        val tip = b.session.liveCursor()
                        if (tip != null && tip[0] == tipX && tip[1] == tipY) still++ else still = 0
                        tipX = tip?.get(0) ?: Float.NaN
                        tipY = tip?.get(1) ?: Float.NaN
                    }
                    val took = System.nanoTime() - t0
                    painted = max(painted, took)
                    if (b.engine.strokeCount == count || b.session.pendingInk(waiting) > 0) {
                        stuck = "$what never finished"
                        break
                    }
                }
                if (stuck.isEmpty() && b.pixels().contentEquals(before)) stuck = "nothing painted"
                if (painted > slowest && stuck.isEmpty()) { slowest = painted; slowestName = "${p.id} ${size.toInt()} px" }
                Log.i(TAG, "inklive ${p.id} ${size.toInt()} px ${painted / 1_000_000} ms $stuck")
                if (stuck.isNotEmpty()) {
                    bad++
                    out.append("inklive ${p.id} ${p.category} ${size.toInt()} px: FAIL $stuck\n")
                }
            }
            out.append("inklive ${all.size} brushes, $bad bad, slowest ${slowest / 1_000_000} ms ($slowestName): ${if (bad == 0) "PASS" else "FAIL"}\n")
        } catch (t: Throwable) {
            Log.e(TAG, "inklive failed", t)
            out.append("inklive: FAIL ${t.javaClass.simpleName}: ${t.message}\n")
        } finally {
            TileStoreConfig.useSparseLayers = oldS
        }
        return out.toString()
    }

    /**
     * No brush runs out of paint unless its "Runs dry" is turned up: one
     * unbroken stroke of some 280 brush widths with every brush, whose last
     * rows have to be as strong as its first. The brushes that used to run dry
     * are painted once more at their old setting and have to fade, so the
     * setting itself still works. Also: brushes saved by 1.6.0 are moved
     * along, except where someone chose another value.
     */
    fun dry(app: YumeApp): String {
        val oldS = TileStoreConfig.useSparseLayers
        TileStoreConfig.useSparseLayers = true
        val out = StringBuilder()
        val rows = 8
        val gap = 75f
        val samples = ArrayList<Sample>()
        fun add(x: Float, y: Float) = samples.add(Sample(x, y, 0.6f, 0.3f, 0.6f, 1_000_000_000L + samples.size * 1_000_000_000L / 240))
        for (r in 0 until rows) {
            val y = 50f + r * gap
            for (k in 0..196) add(if (r % 2 == 0) 60f + k * 5f else 1040f - k * 5f, y)
            if (r < rows - 1) for (k in 1 until 15) add(if (r % 2 == 0) 1040f else 60f, y + k * 5f)
        }
        /** How strong the last two rows are against the first two, or NaN for a brush that lays nothing here. */
        fun lasts(p: BrushPreset): Float {
            val b = Bench(1100, 630)
            if (p.category == BrushCategory.Eraser) b.engine.fillLayer(b.engine.layers.first().id, 0xFF3A6EA5.toInt())
            b.use(p.copy(size = 30f), 0xFF24344D.toInt())
            val before = b.pixels()
            b.play(samples, 8)
            val after = b.pixels()
            fun row(r: Int): Long {
                var sum = 0L
                val y0 = (50 + r * gap).toInt()
                for (y in y0 - 34..y0 + 34) for (x in 160 until 940) {
                    sum += abs(((after[y * 1100 + x] shr 16) and 0xFF) - ((before[y * 1100 + x] shr 16) and 0xFF))
                }
                return sum
            }
            val first = row(0) + row(1)
            return if (first < 20_000L) Float.NaN else (row(rows - 2) + row(rows - 1)) / first.toFloat()
        }
        try {
            val was = BrushLibrary.defaults.map { p -> BrushLibrary.formerDryout[p.id]?.let { p.copy(dryout = it) } ?: p }
            fun saved(l: List<BrushPreset>) = org.json.JSONArray().apply { l.forEach { put(it.toJson()) } }.toString()
            val moved = com.yume.app.data.PresetStore.parse(saved(was), false)
            val chosen = was.map { if (it.id == "flat-brush") it.copy(dryout = 0.5f) else it }
            val bad = ArrayList<String>()
            if (BrushLibrary.defaults.any { it.dryout > 0f }) bad.add("a built-in brush runs dry")
            if (moved.any { it.dryout > 0f }) bad.add("saved brushes still run dry")
            if (moved.zip(was).any { (a, w) -> a != w.copy(dryout = a.dryout) }) bad.add("something else changed")
            if (com.yume.app.data.PresetStore.parse(saved(chosen), false).first { it.id == "flat-brush" }.dryout != 0.5f) bad.add("a chosen value was lost")
            if (com.yume.app.data.PresetStore.parse(saved(was), true) != was) bad.add("turned up again, it did not stay")
            out.append("inkdry saved brushes: ${if (bad.isEmpty()) "PASS" else "FAIL " + bad.joinToString("; ")}\n")
            val all = (com.yume.app.data.PresetStore(app).load() + BrushLibrary.defaults)
                .filter { it.category != BrushCategory.Smudge }.distinctBy { it.copy(id = "", size = 0f) }
            var fades = 0
            var nothing = 0
            var least = Float.MAX_VALUE
            var leastName = ""
            for (p in all) {
                val left = lasts(p)
                Log.i(TAG, "inkdry ${p.id} dryout ${p.dryout} left $left")
                if (left.isNaN()) { nothing++; continue }
                if (left < least) { least = left; leastName = p.id }
                if (left < 0.8f) { fades++; out.append("inkdry ${p.id}: FAIL ${"%.2f".format(left)} left at the end\n") }
            }
            out.append("inkdry ${all.size} brushes, $fades fade, $nothing lay nothing on white, least ${"%.2f".format(least)} ($leastName): ${if (fades == 0) "PASS" else "FAIL"}\n")
            val stay = was.filter { it.dryout > 0f }.map { it.id to lasts(it) }.filter { !(it.second < 0.5f) }
            out.append("inkdry turned up again, ${BrushLibrary.formerDryout.size} brushes run dry: ${if (stay.isEmpty()) "PASS" else "FAIL $stay"}\n")
        } catch (t: Throwable) {
            Log.e(TAG, "inkdry failed", t)
            out.append("inkdry: FAIL ${t.javaClass.simpleName}: ${t.message}\n")
        } finally {
            TileStoreConfig.useSparseLayers = oldS
        }
        return out.toString()
    }

    /** As the render loop gives input (SurfaceRenderer), shortened to split strokes more often. */
    private const val LIVE_BUDGET_NS = 3_000_000L
    /** Far longer than any of these strokes may take. */
    private const val LIVE_LIMIT_NS = 5_000_000_000L

    /** One pen sample: screen position, pressure, tilt, orientation, time. */
    private class Sample(val x: Float, val y: Float, val p: Float, val tilt: Float, val ori: Float, val t: Long)

    private class Bench(w: Int, h: Int, val scale: Float = 1f, background: Int = 0xFFFFFFFF.toInt()) {
        val engine = DrawingEngine(w, h).also { it.backgroundColor = background }
        val session = DrawingSession("ink", "Ink lab", engine, History())

        init {
            session.view.setViewport(w, h)
            session.view.pan(w / 2f, h / 2f)
            session.presets = BrushLibrary.defaults
            session.assist = 0f
            session.quickShapeEnabled = false
            engine.selectLayer(engine.layers.first().id)
        }

        fun use(p: BrushPreset, colour: Int) {
            session.presets = session.presets.filter { it.id != p.id } + p
            session.category = p.category
            session.activePresetId = p.id
            session.tool = when (p.category) {
                BrushCategory.Brush -> Tool.Brush
                BrushCategory.Eraser -> Tool.Eraser
                BrushCategory.Smudge -> Tool.Smudge
            }
            session.color = colour
            session.runCommands()
        }

        /** Plays [s] as frames of [perFrame] samples; [lift] false leaves the pen down. */
        fun play(s: List<Sample>, perFrame: Int, lift: Boolean = true) {
            val d = s.first()
            session.pushInput(InputEvent.Down(0, d.x, d.y, d.p, d.tilt, true, false, d.ori, d.t))
            session.runInput()
            var i = 1
            while (i < s.size) {
                val n = min(perFrame, s.size - i)
                val part = s.subList(i, i + n)
                session.pushInput(
                    InputEvent.Move(
                        0, FloatArray(n) { part[it].x }, FloatArray(n) { part[it].y }, FloatArray(n) { part[it].p },
                        part.last().tilt, part.last().ori, LongArray(n) { part[it].t },
                        FloatArray(n * 4) { k ->
                            val q = part[k / 4]
                            when (k % 4) { 0 -> q.x; 1 -> q.y; 2 -> q.tilt; else -> q.ori }
                        }
                    )
                )
                session.runInput()
                i += n
            }
            if (lift) {
                session.pushInput(InputEvent.Up(0))
                session.runInput()
            }
        }

        fun pixels(): IntArray {
            engine.compositeAll()
            val b = engine.flatten()
            val out = IntArray(b.width * b.height)
            b.getPixels(out, 0, b.width, 0, 0, b.width, b.height)
            b.recycle()
            return out
        }
    }

    /**
     * A hand's stroke through ([at] of 0..1), [ms] long, sampled at [hz]:
     * whole-pixel-ish noise as a digitiser gives, pressure that lands, presses
     * and lifts, and the speed of a hand (slow at both ends).
     */
    private fun hand(
        ms: Int, hz: Int = 240, seed: Long = 5, noise: Float = 0.35f, peak: Float = 0.85f, flick: Boolean = false,
        at: (Float) -> FloatArray
    ): List<Sample> {
        val rnd = java.util.Random(seed)
        val n = max(4, ms * hz / 1000)
        return List(n + 1) { i ->
            val u = i / n.toFloat()
            // Quick strokes leave the paper at speed; careful ones stop first.
            val t = if (flick) u * u * (1.6f - 0.6f * u) else u * u * (3 - 2 * u)
            val q = at(t)
            val press = when {
                u < 0.12f -> 0.12f + (peak - 0.12f) * (u / 0.12f)
                u > 0.8f -> peak * (1f - ((u - 0.8f) / 0.2f) * 0.85f)
                else -> peak + sin(u * 9f) * 0.06f
            }
            Sample(
                q[0] + (rnd.nextGaussian() * noise).toFloat(), q[1] + (rnd.nextGaussian() * noise).toFloat(),
                press.coerceIn(0.02f, 1f), 0.35f, 0.6f, 1_000_000_000L + i * 1_000_000_000L / hz
            )
        }
    }

    private fun wave(x0: Float, y0: Float, x1: Float, amp: Float, turns: Float) = { t: Float ->
        floatArrayOf(x0 + (x1 - x0) * t, y0 + sin(t * turns * 2 * PI).toFloat() * amp)
    }

    private fun loops(x0: Float, y0: Float, x1: Float, r: Float, turns: Int) = { t: Float ->
        val a = t * turns * 2 * PI
        floatArrayOf(x0 + (x1 - x0) * t + (cos(a) * r).toFloat(), y0 + (sin(a) * r).toFloat())
    }

    private fun preset(id: String, size: Float) = BrushLibrary.defaults.first { it.id == id }.copy(size = size)

    /** Sheets: every line painted as before (left) and as now (right), and a close-up of both. */
    fun lab(app: YumeApp): String {
        val oldS = TileStoreConfig.useSparseLayers
        TileStoreConfig.useSparseLayers = true
        try {
            sheet(app, "inklab1", listOf(
                "studio-pen" to 6f, "studio-pen" to 24f, "studio-pen" to 60f, "fine-liner" to 4f, "brush-pen" to 26f,
                "crow-quill" to 10f, "ballpoint" to 5f, "marker" to 30f, "monoline" to 12f, "script-brush" to 26f
            ))
            sheet(app, "inklab2", listOf(
                "pencil-hb" to 8f, "pencil-2h" to 6f, "pencil-mech" to 4f, "graphite-shade" to 70f, "charcoal-stick" to 40f,
                "dry-ink" to 18f, "flat-nib" to 30f, "soft-brush" to 60f, "hard-airbrush" to 60f, "sumi-ink" to 30f
            ))
            return "inklab: files/inklab1.png files/inklab2.png\n"
        } catch (t: Throwable) {
            Log.e(TAG, "inklab failed", t)
            return "inklab: FAIL ${t.javaClass.simpleName}: ${t.message}\n"
        } finally {
            TileStoreConfig.useSparseLayers = oldS
        }
    }

    private fun sheet(app: YumeApp, file: String, wanted: List<Pair<String, Float>>) {
        val brushes = wanted.filter { (id, _) -> BrushLibrary.defaults.any { it.id == id } }
        val w = 1100
        val row = 170
        val h = row * brushes.size
        val shots = listOf(false, true).map { live ->
            val b = Bench(w, h)
            b.session.inkForTest = live
            for ((i, e) in brushes.withIndex()) {
                val y = row * i + row / 2f
                b.use(preset(e.first, e.second), 0xFF1B1B1F.toInt())
                b.play(hand(420, seed = 5L + i, at = wave(40f, y, 420f, 46f, 1.5f)), 2)
                b.play(hand(620, seed = 90L + i, at = loops(500f, y, 760f, 44f, 4)), 2)
                b.play(hand(70, seed = 40L + i, flick = true) { t -> floatArrayOf(830f + 200f * t, y + 50f - 100f * t) }, 2)
                b.play(hand(60, seed = 70L + i, flick = true) { t -> floatArrayOf(860f + 200f * t, y + 60f - 80f * t * t) }, 2)
            }
            b.engine.compositeAll()
            b.engine.flatten()
        }
        val zoom = 4
        val cw = 260
        val out = Bitmap.createBitmap(w * 2, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        shots.forEachIndexed { i, s -> c.drawBitmap(s, (i * w).toFloat(), 0f, null) }
        save(app, "$file.png", out)
        // Close-ups at 4x: the loops of each brush, before and now.
        val near = Bitmap.createBitmap(cw * zoom * 2, 110 * zoom * brushes.size, Bitmap.Config.ARGB_8888)
        val nc = Canvas(near)
        val sharp = Paint()
        for (i in brushes.indices) for (k in 0..1) {
            val src = android.graphics.Rect(470, row * i + 30, 470 + cw, row * i + 140)
            val dst = android.graphics.Rect(k * cw * zoom, 110 * zoom * i, (k + 1) * cw * zoom, 110 * zoom * (i + 1))
            nc.drawBitmap(shots[k], src, dst, sharp)
        }
        save(app, "$file-near.png", near)
        shots.forEach { it.recycle() }
    }

    /** A stroke held until it snaps, then changed before the pen lifts. */
    fun held(app: YumeApp): String {
        val oldS = TileStoreConfig.useSparseLayers
        val out = StringBuilder()
        val even = { u: Float -> min(0.8f, 0.3f + u * 16f) }
        val line = firm(400, p = even) { t -> floatArrayOf(100f + 380f * t, 300f + 5f * sin(t * 9f) + 34f * t) }
        val ring = firm(700, p = even) { t ->
            val a = t * 2f * PI.toFloat() * 0.99f
            floatArrayOf(350f + 190f * cos(a), 260f + 120f * sin(a))
        }
        try {
            for (sparse in listOf(true, false)) for (brush in listOf("studio-pen", "brush-pen", "flat-brush")) {
                TileStoreConfig.useSparseLayers = sparse
                /** Bounds of the ink left..bottom, after [then] has changed the held shape. */
                fun shape(from: List<Sample>, then: DrawingSession.() -> Unit): Pair<IntArray, Bench> {
                    val b = Bench(700, 520)
                    b.session.inkForTest = true
                    b.session.quickShapeEnabled = true
                    b.use(preset(brush, 24f), 0xFF24344D.toInt())
                    b.play(from, 2, lift = false)
                    b.session.pushInput(InputEvent.QuickShape)
                    b.session.runInput()
                    if (!b.session.shapeHeld) out.append("inkheld $brush: FAIL it did not snap\n")
                    b.session.then()
                    b.session.runInput()
                    b.session.pushInput(InputEvent.Up(0))
                    b.session.runInput()
                    val px = b.pixels()
                    val box = intArrayOf(700, 520, -1, -1)
                    for (y in 0 until 520) for (x in 0 until 700) if ((px[y * 700 + x] and 0xFF) < 200) {
                        box[0] = min(box[0], x); box[1] = min(box[1], y); box[2] = max(box[2], x); box[3] = max(box[3], y)
                    }
                    return box to b
                }
                fun DrawingSession.to(x: Float, y: Float) =
                    pushInput(InputEvent.Move(0, floatArrayOf(x), floatArrayOf(y), floatArrayOf(0.7f), 0.3f))
                val bad = ArrayList<String>()
                fun near(what: String, got: Int, want: Int, by: Int) { if (abs(got - want) > by) bad.add("$what $got, not $want") }
                // The end of the line goes where the pen goes.
                val (moved, b) = shape(line) { to(560f, 420f); to(600f, 120f) }
                near("moved right", moved[2], 600, 26)
                near("moved top", moved[1], 120, 26)
                b.engine.compositeAll()
                if (sparse) save(app, "inkheld-$brush.png", b.engine.flatten())
                b.session.undo(); b.session.runCommands(); b.session.runInput()
                if (b.pixels().any { it != -1 }) bad.add("undo leaves something")
                b.session.redo(); b.session.runCommands(); b.session.runInput()
                if (b.pixels().all { it == -1 }) bad.add("redo brings nothing back")
                // A finger beside it: level, and only for as long as it is there.
                val (level, _) = shape(line) { pushInput(InputEvent.PerfectShape(true)) }
                if (level[3] - level[1] > 30) bad.add("not level: ${level[3] - level[1]} px high")
                val (loose, _) = shape(line) { pushInput(InputEvent.PerfectShape(true)); runInput(); pushInput(InputEvent.PerfectShape(false)) }
                if (loose[3] - loose[1] < 36) bad.add("still level: ${loose[3] - loose[1]} px high")
                val (circle, _) = shape(ring) { pushInput(InputEvent.PerfectShape(true)) }
                near("circle", circle[2] - circle[0], circle[3] - circle[1], 5)
                val (oval, _) = shape(ring) { }
                if (oval[2] - oval[0] < (oval[3] - oval[1]) * 1.3f) bad.add("the ellipse is not one")
                // Shading that ends where it began is no shape at all.
                val b2 = Bench(700, 520)
                b2.session.inkForTest = true
                b2.session.quickShapeEnabled = true
                b2.use(preset(brush, 24f), 0xFF24344D.toInt())
                b2.play(firm(900, p = even) { t -> val u = t * 12f; val k = u.toInt(); val f = u - k
                    floatArrayOf(200f + 160f * (if (k % 2 == 0) f else 1f - f), 200f + 60f * sin(t * PI.toFloat()) + 25f * (k % 3)) }, 2, lift = false)
                val was = b2.pixels()
                b2.session.pushInput(InputEvent.QuickShape)
                b2.session.runInput()
                if (!b2.session.shapeHeld && diff(was, b2.pixels()).first > 0) bad.add("shading changed")
                if (b2.session.shapeHeld) bad.add("shading snapped")
                out.append("inkheld %-11s %-6s %s%s\n".format(brush, if (sparse) "sparse" else "dense", if (bad.isEmpty()) "PASS" else "FAIL ", bad.joinToString("; ")))
            }
        } catch (t: Throwable) {
            Log.e(TAG, "inkheld failed", t)
            out.append("inkheld: FAIL ${t.javaClass.simpleName}: ${t.message}\n")
        } finally {
            TileStoreConfig.useSparseLayers = oldS
        }
        return out.toString()
    }

    /** A pen with an even hand: [ms] long at pressure [p] of 0..1, as abrupt at its ends as glass is. */
    private fun firm(ms: Int, seed: Long = 3, p: (Float) -> Float, at: (Float) -> FloatArray): List<Sample> {
        val rnd = java.util.Random(seed)
        val n = max(4, ms * 240 / 1000)
        return List(n + 1) { i ->
            val u = i / n.toFloat()
            val q = at(u)
            Sample(
                q[0] + (rnd.nextGaussian() * 0.2).toFloat(), q[1] + (rnd.nextGaussian() * 0.2).toFloat(),
                p(u).coerceIn(0.02f, 1f), 0.35f, -0.7f, 1_000_000_000L + i * 1_000_000_000L / 240
            )
        }
    }

    /**
     * How brushes land, bend and lift, as before (left) and now (right). Per
     * brush: an even stroke, a flick, a slow one, a swell, a corner, a
     * reversal, a press and a short dab.
     */
    fun ends(app: YumeApp): String {
        val oldS = TileStoreConfig.useSparseLayers
        TileStoreConfig.useSparseLayers = true
        try {
            endSheet(app, "inkends1", listOf(
                "brush-pen" to 40f, "sumi-ink" to 44f, "script-brush" to 34f, "studio-pen" to 30f, "taper-brush-pen" to 34f, "pencil-6b" to 18f, "marker" to 34f
            ))
            endSheet(app, "inkends2", listOf(
                "flat-brush" to 60f, "oil-paint" to 50f, "acr-flat" to 56f, "rp-oil-round" to 50f, "round-brush" to 44f, "gouache" to 44f, "watercolor-round" to 44f
            ))
            return "inkends: files/inkends1.png files/inkends2.png\n"
        } catch (t: Throwable) {
            Log.e(TAG, "inkends failed", t)
            return "inkends: FAIL ${t.javaClass.simpleName}: ${t.message}\n"
        } finally {
            TileStoreConfig.useSparseLayers = oldS
        }
    }

    private fun endSheet(app: YumeApp, file: String, brushes: List<Pair<String, Float>>) {
        val w = 1300
        val row = 190
        val h = row * brushes.size
        val out = Bitmap.createBitmap(w, h * 2, Bitmap.Config.ARGB_8888)
        for ((k, live) in listOf(false, true).withIndex()) {
            val b = Bench(w, h)
            b.session.inkForTest = live
            for ((i, e) in brushes.withIndex()) {
                val y = row * i + 40f
                val even = { u: Float -> min(0.8f, 0.3f + u * 16f) }
                b.use(preset(e.first, e.second), 0xFF24344D.toInt())
                b.play(firm(330, p = even) { t -> floatArrayOf(45f + 260f * t, y + 6f * sin(t * 5f)) }, 2)
                b.play(firm(110, p = even) { t -> floatArrayOf(45f + 250f * t, y + 100f - 34f * t * t) }, 2)
                b.play(firm(900, p = even) { t -> floatArrayOf(360f + 120f * (1 - (1 - t) * (1 - t)), y) }, 2)
                b.play(firm(520, p = { u -> 0.08f + 0.85f * sin(u * PI.toFloat()).let { it * it } }) { t -> floatArrayOf(360f + 190f * t, y + 110f - 40f * sin(t * PI.toFloat())) }, 2)
                b.play(firm(420, p = even) { t ->
                    val u = t * 3f
                    if (u < 1f) floatArrayOf(610f + 80f * u, y + 105f - 100f * u)
                    else if (u < 2f) floatArrayOf(690f + 60f * (u - 1f), y + 5f + 100f * (u - 1f))
                    else floatArrayOf(750f + 90f * (u - 2f), y + 105f - 100f * (u - 2f))
                }, 2)
                b.play(firm(420, p = even) { t -> val u = if (t < 0.5f) t * 2f else 2f - 2f * t; floatArrayOf(890f + 170f * u, y + 70f * t) }, 2)
                b.play(firm(260, p = { u -> 0.2f + 0.7f * min(1f, u * 2f) }) { floatArrayOf(1130f, y + 10f) }, 2)
                b.play(firm(90, p = even) { t -> floatArrayOf(1110f + 60f * t, y + 100f - 30f * t) }, 2)
                b.play(firm(60, p = { 0.5f }) { floatArrayOf(1230f, y + 10f) }, 2)
                b.play(firm(50, p = even) { t -> floatArrayOf(1220f + 26f * t, y + 95f - 10f * t) }, 2)
            }
            b.engine.compositeAll()
            val shot = b.engine.flatten()
            Canvas(out).drawBitmap(shot, 0f, (k * h).toFloat(), null)
            shot.recycle()
        }
        save(app, "$file.png", out)
    }

    private fun save(app: YumeApp, name: String, b: Bitmap) {
        File(app.filesDir, name).outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        b.recycle()
    }

    private fun crc(px: IntArray): String {
        val c = CRC32()
        val b = java.nio.ByteBuffer.allocate(px.size * 4)
        b.asIntBuffer().put(px)
        c.update(b.array())
        return "%08x".format(c.value)
    }

    /** Pixels that differ, and by how much at most. */
    private fun diff(a: IntArray, b: IntArray): Pair<Int, Int> {
        var n = 0
        var worst = 0
        for (i in a.indices) {
            if (a[i] == b[i]) continue
            n++
            for (s in intArrayOf(0, 8, 16, 24)) worst = max(worst, abs((a[i] ushr s and 255) - (b[i] ushr s and 255)))
        }
        return n to worst
    }

    private val cases = listOf(
        "pen", "pencil", "airbrush", "charcoal", "eraser", "half-opacity", "alpha-lock", "mask", "selection",
        "symmetry", "radial", "pattern", "assist", "real-paint", "watercolour", "smudge", "tilt-shade", "tap", "zoomed-out"
    )

    /** Paints [case]; [perFrame] samples a frame, [ahead] ms of prediction. Returns the bench, pen lifted. */
    private fun paint(case: String, sparse: Boolean, perFrame: Int, ahead: Float, lift: Boolean = true): Bench {
        TileStoreConfig.useSparseLayers = sparse
        val b = Bench(700, 520, background = 0xFFF4F1EA.toInt())
        val e = b.engine
        val layer = e.layers.first()
        b.session.inkForTest = true
        b.session.predictAheadMs = ahead
        // Something to paint on, over and into.
        b.use(preset("marker", 90f).copy(pressureSize = 0f, flow = 1f), 0xFF3F7CAC.toInt())
        b.play(hand(200, at = wave(120f, 180f, 560f, 10f, 1f)), 4)
        val ink = 0xFFB4322A.toInt()
        when (case) {
            "pen" -> b.use(preset("studio-pen", 22f), ink)
            "pencil" -> b.use(preset("pencil-hb", 12f), ink)
            "airbrush" -> b.use(preset("hard-airbrush", 80f), ink)
            "charcoal" -> b.use(preset("charcoal-stick", 40f), ink)
            "eraser" -> b.use(preset("eraser-hard", 34f), ink)
            "half-opacity" -> b.use(preset("studio-pen", 40f).copy(opacity = 0.5f), ink)
            "alpha-lock" -> { b.use(preset("studio-pen", 50f), ink); layer.alphaLock = true }
            "mask" -> { b.use(preset("studio-pen", 40f), 0xFF000000.toInt()); e.addMask(layer); layer.editMask = true }
            "selection" -> {
                b.use(preset("studio-pen", 40f), ink)
                val p = android.graphics.Path().apply { addOval(160f, 90f, 520f, 330f, android.graphics.Path.Direction.CW) }
                e.setSelection(android.graphics.Region().apply { setPath(p, android.graphics.Region(0, 0, 700, 520)) })
            }
            "symmetry" -> { b.use(preset("brush-pen", 22f), ink); e.symmetryX = true; e.symmetryY = true; e.symmetryXPos = 350f; e.symmetryYPos = 260f; e.symmetryLocked = true }
            "radial" -> { b.use(preset("flat-nib", 22f), ink); e.symmetryRadial = 6; e.symmetryMirror = true; e.symmetryXPos = 350f; e.symmetryYPos = 260f; e.symmetryLocked = true }
            "pattern" -> { b.use(preset("studio-pen", 40f), ink); e.patternMode = 2 }
            "assist" -> { b.use(preset("studio-pen", 22f), ink); b.session.assist = 0.6f }
            // (Recorded with a brush that runs dry.)
            "real-paint" -> b.use(preset("rp-oil-round", 44f).copy(dryout = 0.3f), ink)
            "watercolour" -> b.use(preset("watercolor-round", 44f), ink)
            "smudge" -> b.use(preset("smudge", 44f), ink)
            "tilt-shade" -> b.use(preset("graphite-shade", 60f), ink)
            "tap" -> b.use(preset("studio-pen", 30f), ink)
            "zoomed-out" -> { b.use(preset("studio-pen", 120f), ink) }
        }
        if (case == "tap") {
            b.play(listOf(Sample(300f, 200f, 0.6f, 0.2f, 0f, 1_000_000_000L)), perFrame, lift)
        } else {
            b.play(hand(420, at = wave(60f, 210f, 620f, 120f, 1.5f)), perFrame)
            b.play(hand(80, seed = 9, flick = true) { t -> floatArrayOf(200f + 330f * t, 420f - 330f * t) }, perFrame, lift)
        }
        return b
    }

    fun test(app: YumeApp): String {
        val oldS = TileStoreConfig.useSparseLayers
        val out = StringBuilder()
        try {
            for (case in cases) {
                val res = ArrayList<String>()
                fun check(ok: Boolean, what: String) { if (!ok) res.add(what) }
                val one = paint(case, sparse = true, perFrame = 1, ahead = 0f)
                val a = one.pixels()
                // However the samples fell into frames, and whatever was
                // drawn ahead of the pen, the finished stroke is the same.
                val whole = paint(case, sparse = true, perFrame = 1000, ahead = 0f).pixels()
                val guessed = paint(case, sparse = true, perFrame = 3, ahead = 14f).pixels()
                diff(a, whole).let { (n, w) -> check(n == 0, "frames change it: $n px by up to $w") }
                diff(a, guessed).let { (n, w) -> check(n == 0, "prediction leaves a trace: $n px by up to $w") }
                val dense = paint(case, sparse = false, perFrame = 2, ahead = 14f).pixels()
                val (dn, dw) = diff(a, dense)
                // Undo and redo, and a stroke that turns into a gesture.
                val before = paintedBefore(case)
                one.session.undo(); one.session.runCommands(); one.session.runInput()
                if (case != "tap") { one.session.undo(); one.session.runCommands(); one.session.runInput() }
                diff(before, one.pixels()).let { (n, w) -> check(n == 0, "undo leaves $n px by up to $w") }
                one.session.redo(); one.session.runCommands(); one.session.runInput()
                if (case != "tap") { one.session.redo(); one.session.runCommands(); one.session.runInput() }
                diff(a, one.pixels()).let { (n, w) -> check(n == 0, "redo differs in $n px by up to $w") }
                val gone = paint(case, sparse = true, perFrame = 3, ahead = 14f, lift = false)
                gone.session.pushInput(InputEvent.CancelStroke)
                gone.session.runInput()
                if (case != "tap") { gone.session.undo(); gone.session.runCommands(); gone.session.runInput() }
                diff(before, gone.pixels()).let { (n, w) -> check(n == 0, "a cancelled stroke leaves $n px by up to $w") }
                val drew = diff(a, before).first
                check(drew > 50 || case == "mask", "nothing drawn ($drew px)")
                val soft = case == "real-paint" || case == "watercolour" || case == "smudge" || case == "selection"
                check(dw <= if (soft) 40 else 1, "tiled and dense differ: $dn px by up to $dw")
                out.append("inktest %-12s %s %s dense:%d/%d%s\n".format(case, if (res.isEmpty()) "PASS" else "FAIL", crc(a), dn, dw, if (res.isEmpty()) "" else " " + res.joinToString("; ")))
                if (res.isNotEmpty()) {
                    for ((k, px) in listOf(a, whole, dense).withIndex()) {
                        save(app, "inktest-$case-$k.png", Bitmap.createBitmap(px, 700, 520, Bitmap.Config.ARGB_8888))
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "inktest failed", t)
            out.append("inktest: FAIL ${t.javaClass.simpleName}: ${t.message}\n")
        } finally {
            TileStoreConfig.useSparseLayers = oldS
        }
        return out.toString()
    }

    /** The canvas of [case] before its own strokes. */
    private fun paintedBefore(case: String): IntArray {
        val b = paint(case, sparse = true, perFrame = 1000, ahead = 0f)
        repeat(if (case == "tap") 1 else 2) { b.session.undo(); b.session.runCommands(); b.session.runInput() }
        val alt = b.pixels()
        // Undo itself is checked against a canvas that never had the strokes.
        TileStoreConfig.useSparseLayers = true
        val clean = Bench(700, 520, background = 0xFFF4F1EA.toInt())
        clean.session.inkForTest = true
        clean.use(preset("marker", 90f).copy(pressureSize = 0f, flow = 1f), 0xFF3F7CAC.toInt())
        clean.play(hand(200, at = wave(120f, 180f, 560f, 10f, 1f)), 4)
        val px = clean.pixels()
        return if (diff(px, alt).first == 0) px else px.also { Log.w(TAG, "$case: undo is not clean") }
    }

    /** Every built-in brush at its own size: painted as coverage or dab by dab, and what a fast pen costs. */
    fun which(): String {
        val oldS = TileStoreConfig.useSparseLayers
        TileStoreConfig.useSparseLayers = true
        val out = StringBuilder()
        var ink = 0
        try {
            for (p in BrushLibrary.defaults) {
                val b = Bench(1600, 1200)
                b.session.inkForTest = true
                b.session.predictAheadMs = 0f
                b.use(p, 0xFF7A3B2E.toInt())
                b.play(hand(100, at = wave(300f, 600f, 1300f, 60f, 1f)), 2)
                val s = hand(300, at = loops(700f, 600f, 900f, 400f, 1))
                val d = s.first()
                b.session.pushInput(InputEvent.Down(0, d.x, d.y, d.p, d.tilt, true, false, d.ori, d.t))
                b.session.runInput()
                val how = b.session.strokeIsInk
                if (how) ink++
                val t0 = System.nanoTime()
                var i = 1
                while (i + 1 < s.size) {
                    val q = s.subList(i, i + 2)
                    b.session.pushInput(InputEvent.Move(0, FloatArray(2) { q[it].x }, FloatArray(2) { q[it].y }, FloatArray(2) { q[it].p },
                        0.3f, 0.6f, LongArray(2) { q[it].t }, FloatArray(8) { k -> val v = q[k / 4]; when (k % 4) { 0 -> v.x; 1 -> v.y; 2 -> v.tilt; else -> v.ori } }))
                    b.session.runInput()
                    b.engine.flush()
                    i += 2
                }
                val ms = (System.nanoTime() - t0) / 1e6 / 0.3
                b.session.pushInput(InputEvent.Up(0))
                b.session.runInput()
                out.append("inkwhich %-22s %4d px %-6s 1 s of pen paints in %5.0f ms%s\n".format(p.id, p.size.toInt(), if (how) "ink" else "dabs", ms, if (ms > 800) " SLOW" else ""))
            }
            out.append("inkwhich: $ink of ${BrushLibrary.defaults.size} brushes paint as ink\n")
        } catch (t: Throwable) {
            Log.e(TAG, "inkwhich failed", t)
            out.append("inkwhich: FAIL ${t.javaClass.simpleName}: ${t.message}\n")
        } finally {
            TileStoreConfig.useSparseLayers = oldS
        }
        return out.toString()
    }

    /** Time to paint one second of a fast pen, per brush: before and now. */
    fun bench(): String {
        val oldS = TileStoreConfig.useSparseLayers
        TileStoreConfig.useSparseLayers = true
        val out = StringBuilder()
        try {
            for ((id, size) in listOf("fine-liner" to 4f, "pencil-hb" to 8f, "studio-pen" to 24f, "studio-pen" to 67f, "charcoal-stick" to 40f, "graphite-shade" to 70f, "hard-airbrush" to 200f, "studio-pen" to 500f)) {
                val t = FloatArray(2)
                val worst = FloatArray(2)
                for (live in listOf(false, true)) {
                    val b = Bench(2400, 1800)
                    b.session.inkForTest = live
                    b.use(preset(id, size), 0xFF202020.toInt())
                    // One second round and round, about 5000 px.
                    val s = hand(1000, at = loops(900f, 900f, 1500f, 500f, 3))
                    for (pass in 0..1) {
                        val d = s.first()
                        b.session.pushInput(InputEvent.Down(0, d.x, d.y, d.p, d.tilt, true, false, d.ori, d.t))
                        b.session.runInput()
                        var i = 1
                        var total = 0L
                        var most = 0L
                        while (i + 1 < s.size) {
                            val part = s.subList(i, i + 2)
                            val t0 = System.nanoTime()
                            b.session.pushInput(InputEvent.Move(0, FloatArray(2) { part[it].x }, FloatArray(2) { part[it].y }, FloatArray(2) { part[it].p },
                                0.3f, 0.6f, LongArray(2) { part[it].t }, FloatArray(8) { k -> val q = part[k / 4]; when (k % 4) { 0 -> q.x; 1 -> q.y; 2 -> q.tilt; else -> q.ori } }))
                            b.session.runInput()
                            b.engine.flush()
                            val dt = System.nanoTime() - t0
                            total += dt
                            if (i > 20) most = max(most, dt)
                            i += 2
                        }
                        b.session.pushInput(InputEvent.Up(0))
                        b.session.runInput()
                        t[if (live) 1 else 0] = total / 1e6f
                        worst[if (live) 1 else 0] = most / 1e6f
                    }
                }
                out.append("inkbench %-15s %4d px: 1 s of pen paints in %6.0f ms before, %5.0f ms now; worst frame %5.1f -> %4.1f ms\n".format(id, size.toInt(), t[0], t[1], worst[0], worst[1]))
            }
        } catch (t: Throwable) {
            Log.e(TAG, "inkbench failed", t)
            out.append("inkbench: FAIL ${t.javaClass.simpleName}: ${t.message}\n")
        } finally {
            TileStoreConfig.useSparseLayers = oldS
        }
        return out.toString()
    }
}
