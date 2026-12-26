package com.yume.app.debug

import android.graphics.Bitmap
import android.util.Log
import com.yume.app.YumeApp
import com.yume.app.engine.BrushCategory
import com.yume.app.engine.BrushLibrary
import com.yume.app.engine.BrushPreset
import com.yume.app.engine.DrawingEngine
import com.yume.app.engine.DrawingSession
import com.yume.app.engine.History
import com.yume.app.engine.InputEvent
import com.yume.app.engine.StrokePainter
import com.yume.app.engine.TileStoreConfig
import com.yume.app.engine.Tool
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

/**
 * Debug-only: paints a sheet of test strokes with the real-paint brushes and
 * writes it to `files/paintlab.png`, for judging how paint drags, mixes and
 * runs dry. Run with
 *
 *     adb shell am start -n com.yume.app/.MainActivity --ez yume_harness true --es yume_harness_only paintlab
 *     adb exec-out run-as com.yume.app cat files/paintlab.png > paintlab.png
 */
object PaintLab {
    private const val TAG = "PaintLab"
    private const val W = 2400
    private const val H = 1900

    private class Lab(val session: DrawingSession, val engine: DrawingEngine) {
        fun use(p: BrushPreset) {
            session.presets = session.presets.filter { it.id != p.id } + p
            session.category = p.category
            session.activePresetId = p.id
            session.tool = when (p.category) {
                BrushCategory.Brush -> Tool.Brush
                BrushCategory.Eraser -> Tool.Eraser
                BrushCategory.Smudge -> Tool.Smudge
            }
            session.runCommands()
        }

        fun lib(id: String, size: Float, tweak: (BrushPreset) -> BrushPreset = { it }) =
            use(tweak(BrushLibrary.defaults.first { it.id == id }.copy(size = size)))

        /** A straight-ish stroke with a gentle wave and a pressure swell. */
        fun stroke(x0: Float, y0: Float, x1: Float, y1: Float, wave: Float = 6f, p0: Float = 0.5f, p1: Float = 1f) {
            val n = (kotlin.math.hypot(x1 - x0, y1 - y0) / 5f).toInt().coerceAtLeast(2)
            for (i in 0..n) {
                val t = i / n.toFloat()
                val x = x0 + (x1 - x0) * t
                val y = y0 + (y1 - y0) * t + sin(t * PI * 2).toFloat() * wave
                val p = p0 + (p1 - p0) * sin(t * PI).toFloat()
                if (i == 0) session.pushInput(InputEvent.Down(0, x, y, p, 0f, true, false))
                else session.pushInput(InputEvent.Move(0, floatArrayOf(x), floatArrayOf(y), floatArrayOf(p), 0f))
                session.runInput()
            }
            session.pushInput(InputEvent.Up(0))
            session.runInput()
        }

        /**
         * A hand-like stroke along a curve: the pen lands with a few px of
         * wobble at low pressure, presses in, and eases off before lifting.
         */
        fun handStroke(x0: Float, y0: Float, x1: Float, y1: Float, bend: Float, rnd: java.util.Random) {
            val len = kotlin.math.hypot(x1 - x0, y1 - y0)
            val n = (len / 6f).toInt().coerceAtLeast(8)
            val nx = -(y1 - y0) / len
            val ny = (x1 - x0) / len
            for (i in 0..n) {
                val t = i / n.toFloat()
                val b = sin(t * PI).toFloat() * bend
                var x = x0 + (x1 - x0) * t + nx * b
                var y = y0 + (y1 - y0) * t + ny * b
                if (i < 4) { x += (rnd.nextFloat() - 0.5f) * 6f; y += (rnd.nextFloat() - 0.5f) * 6f }
                val p = when {
                    t < 0.12f -> 0.25f + 0.65f * (t / 0.12f)
                    t > 0.82f -> 0.9f - 0.8f * ((t - 0.82f) / 0.18f)
                    else -> 0.9f
                } + (rnd.nextFloat() - 0.5f) * 0.04f
                if (i == 0) session.pushInput(InputEvent.Down(0, x, y, p, 0f, true, false))
                else session.pushInput(InputEvent.Move(0, floatArrayOf(x), floatArrayOf(y), floatArrayOf(p), 0f))
                session.runInput()
            }
            session.pushInput(InputEvent.Up(0))
            session.runInput()
        }

        fun block(x: Float, y: Float, w: Float, h: Float, colour: Int) {
            lib("gouache-opaque", 46f) { it.copy(realPaint = false, wetMix = 0f, pressureSize = 0f, pressureOpacity = 0f, grain = 0f) }
            session.color = colour
            var yy = y
            while (yy < y + h) {
                stroke(x, yy, x + w, yy, wave = 0f, p0 = 1f, p1 = 1f)
                yy += 18f
            }
        }
    }

    /**
     * Dual brushes: a sheet of every built-in one (`files/duallab.png`), then
     * checks: tiled and dense layers alike, undo, and the speed of a stroke.
     */
    fun dual(app: YumeApp): String {
        val out = StringBuilder()
        val w = 2000
        val h = 1500
        val old = TileStoreConfig.useSparseLayers
        val px = arrayOfNulls<IntArray>(2)
        try {
            for (sparse in listOf(true, false)) {
                TileStoreConfig.useSparseLayers = sparse
                val engine = DrawingEngine(w, h)
                engine.backgroundColor = -1
                val session = DrawingSession("dl", "DL", engine, History())
                session.view.setViewport(w, h)
                session.view.pan(w / 2f, h / 2f)
                session.assist = 0f
                session.quickShapeEnabled = false
                val lab = Lab(session, engine)
                val list = BrushLibrary.defaults.filter { it.dual != null }
                list.forEachIndexed { i, p ->
                    val y = 110f + i * 190f
                    if (p.category == BrushCategory.Eraser) {
                        lab.lib("marker", 130f) { it.copy(pressureSize = 0f) }
                        session.color = 0xFF3A6EA5.toInt()
                        session.runCommands()
                        lab.stroke(80f, y, 1900f, y, wave = 0f)
                    }
                    lab.lib(p.id, p.size)
                    session.color = 0xFF20242C.toInt()
                    session.runCommands()
                    lab.stroke(80f, y, 1000f, y, wave = 40f)
                    lab.lib(p.id, p.size) { it.copy(opacity = 0.5f) }
                    session.color = 0xFFB03A48.toInt()
                    session.runCommands()
                    lab.stroke(1080f, y - 40f, 1900f, y + 40f, wave = 20f)
                    lab.stroke(1080f, y + 40f, 1900f, y - 40f, wave = 20f)
                }
                engine.compositeAll()
                val shown = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val c = android.graphics.Canvas(shown)
                c.drawColor(-1)
                c.drawBitmap(engine.layers[0].tiles.copyAll(), 0f, 0f, null)
                px[if (sparse) 0 else 1] = IntArray(w * h).also { shown.getPixels(it, 0, w, 0, 0, w, h) }
                if (sparse) File(app.filesDir, "duallab.png").outputStream().use { shown.compress(Bitmap.CompressFormat.PNG, 100, it) }
                var guard = 0
                while (session.history.canUndo && guard++ < 200) { session.undo(); session.runCommands() }
                val left = engine.layers[0].tiles.copyAll().let { b -> IntArray(w * h).also { b.getPixels(it, 0, w, 0, 0, w, h) } }.count { it ushr 24 != 0 }
                out.append("duallab ${if (sparse) "tiled" else "dense"}: ${list.size} brushes, undo ${if (left == 0) "PASS" else "FAIL ($left px left)"}\n")
            }
            var off = 0
            var worst = 0
            for (i in px[0]!!.indices) {
                val a = px[0]!![i]
                val b = px[1]!![i]
                if (a == b) continue
                off++
                for (s in intArrayOf(0, 8, 16)) worst = maxOf(worst, kotlin.math.abs((a shr s and 255) - (b shr s and 255)))
            }
            val rows = IntArray(h / 190 + 1)
            for (i in px[0]!!.indices) if (px[0]!![i] != px[1]!![i]) rows[i / w / 190]++
            if (off > 0) out.append("duallab differing px per brush: ${rows.joinToString()}\n")
            out.append("duallab tiled = dense: ${if (worst <= 2) "PASS" else "FAIL"} ($off px differ, worst $worst)\n")
            // An eraser only ever takes paint away, also where its second tip did not go.
            for (sparse in listOf(true, false)) for (second in listOf(false, true)) {
                TileStoreConfig.useSparseLayers = sparse
                val engine = DrawingEngine(1000, 500)
                val session = DrawingSession("de", "DE", engine, History())
                session.view.setViewport(1000, 500)
                session.view.pan(500f, 250f)
                session.assist = 0f
                session.quickShapeEnabled = false
                val lab = Lab(session, engine)
                fun alpha() = engine.layers[0].tiles.copyAll().let { b -> IntArray(500000).also { b.getPixels(it, 0, 1000, 0, 0, 1000, 500) } }
                lab.lib("marker", 130f) { it.copy(pressureSize = 0f) }
                session.color = 0xFF3A6EA5.toInt()
                session.runCommands()
                lab.stroke(80f, 250f, 900f, 250f, wave = 0f)
                val before = alpha()
                lab.lib("dual-crumbly-eraser", 70f) { if (second) it else it.copy(dual = null, opacity = 0.5f) }
                lab.stroke(80f, 250f, 900f, 250f, wave = 40f)
                val after = alpha()
                var more = 0
                var most = 0
                for (i in after.indices) {
                    val d = (after[i] ushr 24) - (before[i] ushr 24)
                    if (d > 0) more++
                    most = maxOf(most, d)
                }
                out.append("duallab eraser ${if (sparse) "tiled" else "dense"} ${if (second) "dual" else "half"}: ${if (most <= 1) "PASS" else "FAIL"} ($more px gained paint, by up to $most)\n")
            }
            TileStoreConfig.useSparseLayers = true
            for (size in listOf(46f, 150f, 400f)) for (on in listOf(false, true)) {
                val engine = DrawingEngine(4096, 4096)
                val session = DrawingSession("db", "DB", engine, History())
                session.view.setViewport(4096, 4096)
                session.view.pan(2048f, 2048f)
                session.assist = 0f
                val lab = Lab(session, engine)
                lab.lib("dual-dry-ink", size) { if (on) it else it.copy(dual = null) }
                val t = System.nanoTime()
                lab.stroke(300f, 1500f, 3800f, 2500f, wave = 300f)
                out.append("duallab speed ${size.toInt()} px ${if (on) "dual " else "plain"}: %.1f ms per 1000 px\n".format((System.nanoTime() - t) / 1e6 / 3.7))
            }
        } finally {
            TileStoreConfig.useSparseLayers = old
        }
        return out.toString()
    }

    /**
     * How fast the real-paint brushes keep up with a quick pen on a big canvas:
     * one long wavy stroke, sampled every 25 px (about 6000 px/s at 240 Hz),
     * over paint that is already there. `ms/kpx` is painting time per 1000 px
     * of stroke (under about 80 the brush keeps up with a 12000 px/s flick);
     * `comp` is bringing the picture up to date, every fourth sample, as the
     * frames would.
     */
    fun bench(): String {
        val oldS = TileStoreConfig.useSparseLayers
        TileStoreConfig.useSparseLayers = true
        val out = StringBuilder()
        try {
            for (side in intArrayOf(4096, 8192)) {
                val engine = DrawingEngine(side, side)
                engine.backgroundColor = 0xFFF3EEE4.toInt()
                val session = DrawingSession("lab", "Paint bench", engine, History())
                session.view.setViewport(side, side)
                session.view.pan(side / 2f, side / 2f)
                session.presets = BrushLibrary.defaults
                session.assist = 0f
                session.quickShapeEnabled = false
                val lab = Lab(session, engine)
                engine.selectLayer(engine.layers.first().id)
                lab.lib("marker", 400f)
                session.color = 0xFF1F4E9C.toInt()
                for (k in 0 until 5) lab.stroke(100f, 300f + k * 420f, side - 100f, 300f + k * 420f, wave = 0f, p0 = 1f, p1 = 1f)
                session.color = 0xFFE07A2E.toInt()
                val ids = listOf("rp-oil-flat", "rp-oil-round", "rp-dry", "rp-smear", "flat-brush", "gouache", "studio-pen")
                val sizes = if (side == 4096) floatArrayOf(8f, 16f, 32f, 64f, 128f, 256f) else floatArrayOf(16f, 64f)
                for (id in ids) for (size in sizes) {
                    lab.lib(id, size)
                    var best = Double.MAX_VALUE
                    var bestComp = 0.0
                    var parts = ""
                    val n = 150
                    for (round in 0 until 3) {
                        StrokePainter.resetMixStats()
                        var paint = 0L
                        var comp = 0L
                        for (i in 0..n) {
                            val x = 150f + i * 25f
                            val y = 900f + sin(i * 0.12) .toFloat() * 350f
                            val t0 = System.nanoTime()
                            if (i == 0) session.pushInput(InputEvent.Down(0, x, y, 0.9f, 0f, true, false))
                            else session.pushInput(InputEvent.Move(0, floatArrayOf(x), floatArrayOf(y), floatArrayOf(0.9f), 0f))
                            session.runInput()
                            val t1 = System.nanoTime()
                            paint += t1 - t0
                            if (i % 4 == 0) { engine.flush(); comp += System.nanoTime() - t1 }
                        }
                        val len = n * 25f * 1.6f
                        val per = paint / 1e6 / (len / 1000.0)
                        if (per < best) {
                            best = per
                            bestComp = comp / 1e6 / (len / 1000.0)
                            parts = StrokePainter.mixStats()
                        }
                        session.pushInput(InputEvent.Up(0))
                        session.runInput()
                        session.runCommands()
                        engine.flush()
                    }
                    out.append("%d %-13s %4.0f px: %7.1f ms/kpx comp %5.1f %s\n".format(side, id, size, best, bestComp, parts))
                }
                Runtime.getRuntime().gc()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "paintbench failed", t)
            out.append("paintbench: FAIL ${t.javaClass.simpleName}: ${t.message}\n")
        } finally {
            TileStoreConfig.useSparseLayers = oldS
        }
        return out.toString()
    }

    /**
     * The real-paint brush under everything that changes how a dab lands:
     * selections, alpha lock, symmetry, pattern wrap, masks, undo, tiny tips.
     * Each case is painted on tiled and on dense layers, which must agree, and
     * the sheet (`files/paintcheck.png`, tiled above dense) is for comparing builds.
     * A selection is the exception: tiled layers skip the dabs outside it, so
     * the brush starts running dry where it enters, not where the pen landed.
     */
    fun check(app: YumeApp): String {
        val oldS = TileStoreConfig.useSparseLayers
        val out = StringBuilder()
        val names = listOf("plain", "selection", "alpha-lock", "symmetry", "radial", "pattern", "sample-all", "undo", "mask", "tiny")
        val cell = 500
        val sheet = Bitmap.createBitmap(names.size * cell, 2 * cell, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(sheet)
        try {
            for ((i, name) in names.withIndex()) {
                val shots = listOf(true, false).map { sparse ->
                    TileStoreConfig.useSparseLayers = sparse
                    checkCase(name, cell)
                }
                for ((r, b) in shots.withIndex()) canvas.drawBitmap(b, (i * cell).toFloat(), (r * cell).toFloat(), null)
                val px = shots.map { b -> IntArray(cell * cell).also { b.getPixels(it, 0, cell, 0, 0, cell, cell) } }
                var worst = 0
                var off = 0
                for (k in px[0].indices) {
                    val a = px[0][k]
                    val b = px[1][k]
                    if (a == b) continue
                    off++
                    for (sh in intArrayOf(0, 8, 16)) worst = maxOf(worst, kotlin.math.abs(((a shr sh) and 255) - ((b shr sh) and 255)))
                }
                out.append("paintcheck %-11s %s tiled/dense differ: %d px, by up to %d\n".format(name, if (worst <= 2) "PASS" else if (name == "selection") "known" else "FAIL", off, worst))
            }
            File(app.filesDir, "paintcheck.png").outputStream().use { sheet.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } catch (t: Throwable) {
            Log.e(TAG, "paintcheck failed", t)
            out.append("paintcheck: FAIL ${t.javaClass.simpleName}: ${t.message}\n")
        } finally {
            TileStoreConfig.useSparseLayers = oldS
        }
        return out.toString()
    }

    private fun checkCase(name: String, side: Int): Bitmap {
        val engine = DrawingEngine(side, side)
        engine.backgroundColor = 0xFFF3EEE4.toInt()
        val session = DrawingSession("lab", "Paint check", engine, History())
        session.view.setViewport(side, side)
        session.view.pan(side / 2f, side / 2f)
        session.presets = BrushLibrary.defaults
        session.assist = 0f
        session.quickShapeEnabled = false
        val lab = Lab(session, engine)
        val layer = engine.layers.first()
        engine.selectLayer(layer.id)
        lab.block(60f, 100f, 180f, 280f, 0xFF1F4E9C.toInt())
        lab.block(240f, 100f, 180f, 280f, 0xFFF2C14E.toInt())
        session.color = 0xFFC8102E.toInt()
        // One that runs dry, so that is covered too.
        val oil = { size: Float -> lab.lib("rp-oil-round", size) { it.copy(dryout = 0.3f) } }
        oil(48f)
        val mid = side / 2f
        when (name) {
            "selection" -> {
                val clip = android.graphics.Path().apply { addOval(100f, 120f, 400f, 360f, android.graphics.Path.Direction.CW) }
                engine.setSelection(android.graphics.Region().apply { setPath(clip, android.graphics.Region(0, 0, side, side)) })
            }
            "alpha-lock" -> layer.alphaLock = true
            "symmetry" -> { engine.symmetryX = true; engine.symmetryY = true; engine.symmetryLocked = true }
            "radial" -> { engine.symmetryRadial = 6; engine.symmetryMirror = true; engine.symmetryLocked = true }
            "pattern" -> engine.patternMode = 2
            "sample-all" -> {
                engine.selectLayer(engine.newLayer(name = "over").id)
                lab.lib("rp-oil-round", 48f) { it.copy(sampleAll = true, dryout = 0.3f) }
            }
            "mask" -> { engine.addMask(layer); layer.editMask = true; session.color = 0xFF000000.toInt() }
        }
        when (name) {
            "tiny" -> for (k in 0 until 8) {
                oil(3f + k * 2f)
                lab.stroke(20f, 60f + k * 48f, side - 20f, 80f + k * 48f, wave = 14f)
            }
            "symmetry", "radial" -> {
                lab.stroke(mid - 8f, mid - 10f, side - 60f, 60f)
                lab.stroke(mid + 40f, mid + 6f, mid + 160f, mid + 30f)
            }
            else -> {
                lab.stroke(-20f, 180f, side + 20f, 200f, wave = 20f)
                lab.lib("rp-smear", 60f) { it.copy(sampleAll = name == "sample-all") }
                lab.stroke(120f, -10f, 330f, side + 10f, wave = 20f)
                if (name == "undo") {
                    oil(70f)
                    lab.stroke(40f, 420f, 460f, 80f)
                    session.undo()
                    session.runCommands()
                }
            }
        }
        session.runCommands()
        engine.compositeAll()
        return engine.flatten()
    }

    /**
     * The same stroke at falling pressure with the brushes that run dry, and
     * one that swells from nothing and back (`files/pressurelab.png`): how the
     * paint breaks up as the touch gets lighter.
     */
    fun pressure(app: YumeApp): String {
        val oldS = TileStoreConfig.useSparseLayers
        TileStoreConfig.useSparseLayers = true
        return try {
            val engine = DrawingEngine(W, H)
            engine.backgroundColor = 0xFFF3EEE4.toInt()
            val session = DrawingSession("lab", "Pressure lab", engine, History())
            session.view.setViewport(W, H)
            session.view.pan(W / 2f, H / 2f)
            session.presets = BrushLibrary.defaults
            session.assist = 0f
            session.quickShapeEnabled = false
            val lab = Lab(session, engine)
            engine.selectLayer(engine.layers.first().id)
            val ids = listOf("rp-oil-round", "rp-oil-flat", "oil-paint", "gouache", "acr-round", "rp-dry")
            val levels = floatArrayOf(0.5f, 0.3f, 0.2f, 0.15f, 0.1f, 0.06f, 0.03f)
            val cw = W / ids.size.toFloat()
            for ((c, id) in ids.withIndex()) {
                for ((half, size) in listOf(70f, 20f).withIndex()) {
                    lab.lib(id, size) { it.copy(dryout = BrushLibrary.formerDryout[id] ?: it.dryout) }
                    session.color = 0xFF1F4E9C.toInt()
                    val top = if (half == 0) 70f else 1130f
                    val gap = if (half == 0) 115f else 70f
                    for ((k, p) in levels.withIndex()) {
                        val y = top + k * gap
                        lab.stroke(c * cw + 30f, y, (c + 1) * cw - 30f, y, p0 = p, p1 = p)
                    }
                    val y = top + levels.size * gap
                    lab.stroke(c * cw + 30f, y, (c + 1) * cw - 30f, y, p0 = 0.02f, p1 = 0.6f)
                }
            }
            session.runCommands()
            engine.compositeAll()
            val flat = engine.flatten()
            File(app.filesDir, "pressurelab.png").outputStream().use { flat.compress(Bitmap.CompressFormat.PNG, 100, it) }
            flat.recycle()
            "pressurelab: ${ids.size} brushes\n"
        } catch (t: Throwable) {
            Log.e(TAG, "pressurelab failed", t)
            "pressurelab: FAIL ${t.javaClass.simpleName}: ${t.message}\n"
        } finally {
            TileStoreConfig.useSparseLayers = oldS
        }
    }

    /** Four hand-like strokes with each of a dozen non-pen presets: start, lift and variety. */
    fun strokes(app: YumeApp): String {
        val oldS = TileStoreConfig.useSparseLayers
        TileStoreConfig.useSparseLayers = true
        val t0 = System.nanoTime()
        return try {
            val engine = DrawingEngine(W, H)
            engine.backgroundColor = 0xFFF7F4EE.toInt()
            val session = DrawingSession("lab", "Stroke lab", engine, History())
            session.view.setViewport(W, H)
            session.view.pan(W / 2f, H / 2f)
            session.presets = BrushLibrary.defaults
            session.assist = 0f
            session.quickShapeEnabled = false
            val lab = Lab(session, engine)
            engine.selectLayer(engine.layers.first().id)
            val ids = listOf(
                "flat-brush", "acr-flat", "rp-oil-flat", "oil-paint",
                "round-brush", "gouache", "acrylic", "acr-dry",
                "watercolor", "wc-round", "charcoal", "soft-brush"
            )
            val rnd = java.util.Random(7)
            val cw = W / 4f
            val ch = H / 3f
            for ((k, id) in ids.withIndex()) {
                val cx = (k % 4) * cw
                val cy = (k / 4) * ch
                lab.lib(id, 60f)
                session.color = 0xFF3A4048.toInt()
                for (j in 0 until 4) {
                    val x = cx + 90f + j * 120f
                    lab.handStroke(x, cy + 70f, x + 60f, cy + ch - 70f, -70f, rnd)
                }
                Log.i(TAG, "strokes $id done")
            }
            session.runCommands()
            engine.compositeAll()
            val flat = engine.flatten()
            File(app.filesDir, "strokelab.png").outputStream().use { flat.compress(Bitmap.CompressFormat.PNG, 100, it) }
            flat.recycle()
            "strokelab: ${ids.size} brushes in ${(System.nanoTime() - t0) / 1_000_000} ms\n"
        } catch (t: Throwable) {
            Log.e(TAG, "strokelab failed", t)
            "strokelab: FAIL ${t.javaClass.simpleName}: ${t.message}\n"
        } finally {
            TileStoreConfig.useSparseLayers = oldS
        }
    }

    fun run(app: YumeApp): String {
        val oldS = TileStoreConfig.useSparseLayers
        TileStoreConfig.useSparseLayers = true
        val t0 = System.nanoTime()
        return try {
            val engine = DrawingEngine(W, H)
            engine.backgroundColor = 0xFFF3EEE4.toInt()
            val session = DrawingSession("lab", "Paint lab", engine, History())
            session.view.setViewport(W, H)
            session.view.pan(W / 2f, H / 2f)
            session.presets = BrushLibrary.defaults
            session.assist = 0f
            session.quickShapeEnabled = false
            val lab = Lab(session, engine)
            engine.selectLayer(engine.layers.first().id)

            // Ground: bands of colour every row drags across.
            val bands = intArrayOf(
                0xFFC8102E.toInt(), 0xFFF2C14E.toInt(), 0xFF1F4E9C.toInt(),
                0xFFF7F4EE.toInt(), 0xFF2A2A30.toInt(), 0xFF3C8D5A.toInt()
            )
            val rows = listOf(
                "legacy oil" to { l: Lab -> l.lib("oil-paint", 64f) { it.copy(realPaint = false) } },
                "Wet Oil Round" to { l: Lab -> l.lib("rp-oil-round", 64f) },
                "Wet Oil Flat" to { l: Lab -> l.lib("rp-oil-flat", 80f) },
                "Wet Knife" to { l: Lab -> l.lib("rp-knife", 64f) },
                "Bristle Blender" to { l: Lab -> l.lib("rp-blender-bristle", 70f) },
                "Wet Smear" to { l: Lab -> l.lib("rp-smear", 70f) },
                "Dry Brush" to { l: Lab -> l.lib("rp-dry", 70f) },
                "Acrylic" to { l: Lab -> l.lib("acrylic", 64f) }
            )
            val left = 120f
            val bandW = 300f
            val top = 80f
            val rowH = 190f
            for ((i, c) in bands.withIndex()) lab.block(left + i * bandW, top, bandW, rows.size * rowH, c)
            for ((r, row) in rows.withIndex()) {
                row.second(lab)
                session.color = 0xFFE07A2E.toInt()
                val y = top + r * rowH + rowH * 0.5f
                lab.stroke(left - 60f, y, left + bands.size * bandW + 60f, y, wave = 10f)
                Log.i(TAG, "row ${row.first} done")
            }

            // Pigment: blue then yellow, overlapped, with and without pigment mixing.
            val py = top + rows.size * rowH + 90f
            for ((k, pig) in listOf(false, true).withIndex()) {
                val x = left + k * 1100f
                lab.lib("rp-oil-round", 90f) { it.copy(pigment = pig, dryout = 0f, bristles = 0f) }
                session.color = 0xFF1E3F9E.toInt()
                lab.stroke(x, py, x + 900f, py, wave = 0f, p0 = 1f, p1 = 1f)
                session.color = 0xFFF4D23C.toInt()
                lab.stroke(x, py + 40f, x + 900f, py + 40f, wave = 0f, p0 = 1f, p1 = 1f)
                lab.stroke(x, py + 20f, x + 900f, py + 20f, wave = 0f, p0 = 1f, p1 = 1f)
            }

            session.runCommands()
            engine.compositeAll()
            val flat = engine.flatten()
            File(app.filesDir, "paintlab.png").outputStream().use { flat.compress(Bitmap.CompressFormat.PNG, 100, it) }
            flat.recycle()
            "paintlab: ${rows.size} rows in ${(System.nanoTime() - t0) / 1_000_000} ms\n"
        } catch (t: Throwable) {
            Log.e(TAG, "paintlab failed", t)
            "paintlab: FAIL ${t.javaClass.simpleName}: ${t.message}\n"
        } finally {
            TileStoreConfig.useSparseLayers = oldS
        }
    }
}
