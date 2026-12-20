package com.yume.app.debug

import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Log
import com.yume.app.YumeApp
import com.yume.app.engine.BalloonShape
import com.yume.app.engine.BalloonSpec
import com.yume.app.engine.BalloonTail
import com.yume.app.engine.BrushLibrary
import com.yume.app.engine.DrawingEngine
import com.yume.app.engine.DrawingSession
import com.yume.app.engine.History
import com.yume.app.engine.InputEvent
import com.yume.app.engine.Layer
import com.yume.app.engine.TextArt
import com.yume.app.engine.TextSpec
import com.yume.app.engine.TileStoreConfig
import com.yume.app.engine.Tool
import java.io.File
import kotlin.math.abs

/**
 * Debug-only: the text tool. `textlab` draws a sheet of texts and balloons to
 * `files/textlab.png`; `textcheck` runs the editor through making, changing,
 * undoing, saving and opening texts, on tiled and dense layers.
 */
object TextLab {
    private const val TAG = "TextLab"

    private fun oval(text: String, x: Float, y: Float, shape: BalloonShape, size: Float = 54f, tails: List<BalloonTail> = emptyList()) =
        TextSpec(text = text, size = size, cx = x, cy = y, align = 1, balloon = BalloonSpec(shape = shape, tails = tails))

    fun sheet(app: YumeApp): String {
        val bmp = Bitmap.createBitmap(2400, 1900, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(0xFFB9D3E6.toInt())
        val t = System.nanoTime()
        val down = listOf(BalloonTail(-70f, 190f, 0.3f))
        val list = listOf(
            oval("I told you\nnot to open\nthat door!", 300f, 220f, BalloonShape.Oval, tails = down),
            oval("It was like\nthis already", 780f, 200f, BalloonShape.Rounded, tails = listOf(BalloonTail(60f, 190f, -0.5f))),
            oval("Three hours later", 1260f, 120f, BalloonShape.Box, size = 46f),
            oval("Did they\nnotice me?", 1260f, 360f, BalloonShape.Thought, tails = listOf(BalloonTail(-170f, 210f, 0.2f))),
            oval("LOOK OUT!!", 1800f, 220f, BalloonShape.Shout, size = 72f, tails = listOf(BalloonTail(-120f, 250f, 0f, 0.5f))),
            oval("psst… over\nhere", 300f, 680f, BalloonShape.Whisper, tails = listOf(BalloonTail(150f, 180f, 0.6f))),
            oval("N-no way…", 780f, 640f, BalloonShape.Shaky, tails = listOf(BalloonTail(0f, 190f, 0.8f))),
            oval("We said it\ntogether!", 1260f, 800f, BalloonShape.Oval, tails = listOf(BalloonTail(-200f, 200f, 0.3f), BalloonTail(200f, 210f, -0.3f))),
            oval("A long line in a balloon that breaks by itself where it must", 1840f, 700f, BalloonShape.Oval, size = 44f, tails = down).copy(wrap = 360f, caps = true),
            TextSpec("Bent up", size = 110f, cx = 340f, cy = 1080f, arc = 0.5f, color = 0xFFC0304A.toInt(), outline = 0.06f, bold = true),
            TextSpec("Hanging down", size = 80f, cx = 860f, cy = 1080f, arc = -0.45f, font = "serif"),
            TextSpec("Round and round and round it goes ", size = 46f, cx = 1300f, cy = 1200f, arc = 1f),
            TextSpec("Two lines\non one arc", size = 70f, cx = 1800f, cy = 1120f, arc = 0.3f, align = 1, font = "casual"),
            TextSpec("Turned", size = 90f, cx = 320f, cy = 1420f, angle = -18f, font = "cursive", outline = 0.08f, outlineColor = 0xFF203060.toInt(), color = -1),
            TextSpec("そんな「はず」は、\nないだろー！？", size = 60f, cx = 2220f, cy = 1480f, vertical = true),
            TextSpec("今日は12月。\nきょうは…", size = 60f, cx = 720f, cy = 1560f, vertical = true, align = 1, balloon = BalloonSpec(tails = listOf(BalloonTail(-160f, 280f, 0.4f)))),
            TextSpec("Spaced out", size = 64f, cx = 1200f, cy = 1500f, letterSpacing = 0.35f, font = "sans-serif-black"),
            TextSpec("Wrapped to the width it was given, aligned to the right", size = 44f, cx = 1720f, cy = 1540f, align = 2, wrap = 420f),
            oval("", 1200f, 1700f, BalloonShape.Oval, size = 80f, tails = down)
        )
        for (s in list) TextArt(s).draw(c)
        val ms = (System.nanoTime() - t) / 1e6
        File(app.filesDir, "textlab.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return "textlab: ${list.size} texts in %.0f ms\n".format(ms)
    }

    private fun hash(l: Layer): String {
        val b = l.tiles.copyAll()
        val px = IntArray(b.width * b.height)
        b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        return "%08x".format(px.contentHashCode())
    }

    private fun ink(l: Layer): Int {
        val b = l.tiles.copyAll()
        val px = IntArray(b.width * b.height)
        b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        return px.count { it ushr 24 != 0 }
    }

    /** The layer is exactly what its words draw. */
    private fun drawn(l: Layer, w: Int, h: Int): String {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        l.text?.let { TextArt(it).draw(Canvas(b)) }
        val a = IntArray(w * h)
        val c = IntArray(w * h)
        b.getPixels(a, 0, w, 0, 0, w, h)
        l.tiles.copyAll().getPixels(c, 0, w, 0, 0, w, h)
        var worst = 0
        var off = 0
        for (i in a.indices) {
            val d = abs((a[i] ushr 24) - (c[i] ushr 24))
            if (d > 0) off++
            if (d > worst) worst = d
        }
        // A curve drawn one tile at a time is antialiased a little differently
        // here and there along its edge (a quarter step); nothing else may be.
        return if (worst <= 8 || (worst <= 64 && off < 1000)) "same" else "DIFFERS (worst $worst, $off px)"
    }

    fun check(app: YumeApp): String {
        val out = StringBuilder()
        var bad = 0
        fun ok(name: String, pass: Boolean, note: String = "") {
            if (!pass) bad++
            out.append("textcheck $name: ${if (pass) "PASS" else "FAIL"} $note\n")
        }
        val hashes = HashMap<Boolean, MutableList<String>>()
        for (sparse in listOf(true, false)) {
            val old = TileStoreConfig.useSparseLayers
            TileStoreConfig.useSparseLayers = sparse
            val tag = if (sparse) "tiled" else "dense"
            val marks = ArrayList<String>().also { hashes[sparse] = it }
            val w = 1200
            val h = 900
            val ps = app.projectStore
            var project: String? = null
            try {
                val e = DrawingEngine(w, h)
                e.backgroundColor = -1
                val s = DrawingSession("tc", "TC", e, History())
                s.view.setViewport(w, h)
                s.view.pan(w / 2f, h / 2f)
                s.presets = BrushLibrary.defaults
                s.activePresetId = "studio-pen"
                s.assist = 0f
                s.quickShapeEnabled = false
                var said: String? = null
                s.onMessage = { said = it }
                fun run() { s.runCommands(); s.runInput(); s.tickFrame(); e.flush() }
                fun touch(vararg p: Float) {
                    s.pushInput(InputEvent.Down(0, p[0], p[1], 1f, 0f, false, false)); run()
                    var i = 2
                    while (i < p.size) {
                        s.pushInput(InputEvent.Move(0, floatArrayOf(p[i]), floatArrayOf(p[i + 1]), floatArrayOf(1f), 0f)); run()
                        i += 2
                    }
                    s.pushInput(InputEvent.Up(0)); run()
                }
                run()
                val layers0 = e.layers.size
                s.color = 0xFF102040.toInt()
                s.chooseTool(Tool.Text); run()

                // A tap makes a text; nothing typed leaves nothing behind.
                touch(400f, 300f)
                ok("$tag tap opens a new text", s.text.editing && e.layers.size == layers0 + 1)
                touch(1100f, 850f)
                ok("$tag an empty text leaves nothing", !s.text.editing && e.layers.size == layers0 && s.history.totalCount == 0)

                // Typed, styled, dragged, closed: one step.
                touch(400f, 300f)
                for (t in listOf("H", "He", "Hel", "Hello")) { s.updateText { it.copy(text = t) }; run() }
                val left0 = s.text.spec!!.let { it.cx - TextArt(it).textHw }
                s.updateText { it.copy(text = "Hello there") }; run()
                val left1 = s.text.spec!!.let { it.cx - TextArt(it).textHw }
                ok("$tag typing keeps the left edge", abs(left0 - left1) < 1f, "($left0, $left1)")
                touch(400f, 300f, 430f, 320f, 500f, 400f)
                val at = s.text.spec!!
                s.commitText(); run()
                val l = e.layers.last()
                ok("$tag one undo step", s.history.totalCount == 1 && l.text?.text == "Hello there" && l.name == "Text: Hello there", "(${s.history.totalCount}, ${l.name})")
                ok("$tag pixels are the words'", drawn(l, w, h) == "same", drawn(l, w, h))
                marks.add(hash(l))
                val v1 = hash(l)

                // Opened again by a tap, changed, undone and redone.
                touch(at.cx, at.cy)
                ok("$tag a tap opens it again", s.text.editing && s.text.layerId == l.id)
                s.updateText { it.copy(text = "Changed\nwords", size = 70f, bold = true) }; run()
                s.setBalloon(BalloonShape.Oval); run()
                s.commitText(); run()
                val v2 = hash(l)
                marks.add(v2)
                ok("$tag balloon added", l.text?.balloon?.tails?.size == 1 && l.name.startsWith("Balloon") && drawn(l, w, h) == "same", drawn(l, w, h))
                s.undo(); run()
                ok("$tag undo brings back words and pixels", hash(l) == v1 && l.text?.text == "Hello there" && l.name == "Text: Hello there")
                s.redo(); run()
                ok("$tag redo", hash(l) == v2 && l.text?.text == "Changed\nwords")

                // Opened and closed unchanged: no step, no change.
                val n = s.history.totalCount
                s.editTextLayer(l.id); run(); s.commitText(); run()
                ok("$tag looking changes nothing", s.history.totalCount == n && hash(l) == v2)
                s.editTextLayer(l.id); run(); s.updateText { it.copy(angle = 30f) }; run(); s.cancelText(); run()
                ok("$tag undo changes", s.history.totalCount == n && hash(l) == v2 && l.text?.angle == 0f)

                // Resizing by a corner keeps the opposite corner.
                s.editTextLayer(l.id); run()
                val h0 = s.text.handles()!!.frame.copyOf()
                val size0 = s.text.spec!!.size
                touch(h0[4], h0[5], h0[4] + 40f, h0[5] + 30f, h0[4] + 90f, h0[5] + 70f)
                val h1 = s.text.handles()!!.frame
                ok("$tag corner resize", s.text.spec!!.size > size0 * 1.1f && abs(h1[0] - h0[0]) < 0.1f && abs(h1[1] - h0[1]) < 0.1f,
                    "(${s.text.spec!!.size}, moved ${h1[0] - h0[0]}, ${h1[1] - h0[1]})")
                // The tail's tip goes where it is dragged.
                val tip = s.text.handles()!!.tails[0]
                touch(tip[0], tip[1], tip[0] - 30f, tip[1] + 40f, tip[0] - 60f, tip[1] + 60f)
                val tip1 = s.text.handles()!!.tails[0]
                ok("$tag tail follows", abs(tip1[0] - tip[0] + 60f) < 2f && abs(tip1[1] - tip[1] - 60f) < 2f)
                // Undo with the text open takes the whole edit back.
                s.undo(); run()
                ok("$tag undo while open", !s.text.editing && hash(l) == v2)
                s.redo(); run()
                marks.add(hash(l))
                ok("$tag after resize", drawn(l, w, h) == "same", drawn(l, w, h))

                // Painting on it is refused; an adjustment makes it pixels, and undo makes it text.
                e.selectLayer(l.id)
                s.chooseTool(Tool.Brush); run()
                val v3 = hash(l)
                said = null
                touch(300f, 300f, 400f, 320f, 600f, 400f)
                ok("$tag brush refused", hash(l) == v3 && said != null)
                s.fillLayer(0xFF30A040.toInt()); run()
                ok("$tag filling makes pixels", l.text == null && hash(l) != v3)
                s.undo(); run()
                ok("$tag undo makes text", l.text != null && hash(l) == v3)

                // The transform tool opens the text instead of resampling it.
                s.chooseTool(Tool.Transform); run()
                ok("$tag transform edits the text", s.text.editing && s.tool == Tool.Text)
                // Anything structural closes it first.
                s.updateText { it.copy(color = 0xFFAA2020.toInt()) }; run()
                s.addLayer(); run()
                ok("$tag a new layer closes it", !s.text.editing && s.history.entries().takeLast(2).map { it.label } == listOf("Edit text", "Add layer"),
                    s.history.entries().takeLast(2).joinToString { it.label })
                s.undo(); run()
                val v4 = hash(l)

                // The copy is a text too.
                e.selectLayer(l.id)
                s.duplicateLayer(); run()
                val copy = e.layers[e.indexOf(l.id) + 1]
                ok("$tag duplicate", copy.text == l.text && hash(copy) == v4)

                // Deleting every word deletes the layer.
                s.editTextLayer(copy.id); run()
                s.setBalloon(null); s.updateText { it.copy(text = "") }; run(); s.commitText(); run()
                ok("$tag no words, no layer", e.indexOf(copy.id) < 0)
                s.undo(); run()
                ok("$tag and back", e.indexOf(copy.id) >= 0 && hash(copy) == v4 && copy.text == l.text)

                // Saved and opened: still text, with its undo history.
                val p = ps.createProject("harness-text-$tag", w, h, -1)
                project = p.id
                val steps = s.history.totalCount
                repeat(3) {
                    val snap = s.snapshotNow()
                    val hist = s.historyForDiskNow(ps.savedHistoryIds(p.id))
                    ps.saveProject(p.id, snap)
                    ps.saveHistory(p.id, hist, ps.historyStamp(p.id))
                }
                val lp = ps.loadProject(p.id)!!
                val e2 = DrawingEngine(lp.width, lp.height)
                for (d in lp.layers) {
                    val ly = e2.newLayer(name = d.name, bitmap = d.bitmap, backingFile = d.file)
                    ly.opacity = d.opacity; ly.visible = d.visible; ly.text = d.text
                }
                val k = e.indexOf(l.id)
                val back = e2.layers[k]
                ok("$tag saved and opened", back.text == l.text && hash(back) == v4 && ink(back) > 0)
                val s2 = DrawingSession("tc2", "TC2", e2, History())
                val ids = HashMap<Long, Long>()
                lp.layers.forEachIndexed { i, d -> if (d.id != 0L) ids[d.id] = e2.layers[i].id }
                ps.loadHistory(p.id, ps.historyStamp(p.id))?.let { s2.restoreHistory(it, emptyMap(), ids) }
                s2.runCommands()
                // Back to before the colour change, through the saved steps.
                var guard = 0
                while (s2.history.canUndo && back.text?.color == 0xFFAA2020.toInt() && guard++ < 20) { s2.undo(); s2.runCommands() }
                // Saved tile steps only come back on tiled layers (the app's own kind).
                if (sparse) ok("$tag undo after opening", back.text != null && back.text?.color != 0xFFAA2020.toInt() && hash(back) == v3,
                    "(${s2.history.totalCount} of $steps steps kept, $guard undone)")
                s2.editTextLayer(back.id); s2.runCommands()
                s2.updateText { it.copy(text = "After") }; s2.runCommands(); s2.commitText(); s2.runCommands()
                ok("$tag edited after opening", drawn(back, w, h) == "same", drawn(back, w, h))

                // Cropped and enlarged copies of the canvas keep it editable.
                val snap = s.snapshotNow()
                for (scale in listOf(false, true)) {
                    val id = ps.createCanvasCopy(snap, "harness-text-copy", if (scale) 1800 else 1000, if (scale) 1350 else 800, scale, if (scale) 0 else 100, if (scale) 0 else 50)
                    val d = id?.let { ps.loadProject(it) }?.layers?.getOrNull(k)
                    val want = if (scale) l.text!!.size * 1.5f else l.text!!.cx - 100f
                    val got = if (scale) d?.text?.size else d?.text?.cx
                    ok("$tag canvas copy (${if (scale) "larger" else "cropped"})", got != null && abs(got - want) < 0.5f, "($got, $want)")
                    id?.let { ps.deleteProject(it) }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "textcheck", t)
                bad++
                out.append("textcheck $tag: FAIL ${t.javaClass.simpleName}: ${t.message} at ${t.stackTrace.firstOrNull { "yume" in it.className }}\n")
            } finally {
                project?.let { runCatching { ps.deleteProject(it) } }
                TileStoreConfig.useSparseLayers = old
            }
        }
        val a = hashes[true].orEmpty()
        val b = hashes[false].orEmpty()
        out.append("textcheck tiled = dense: ${if (a == b && a.isNotEmpty()) "PASS" else "differs $a $b"}\n")
        out.append("textcheck: ${if (bad == 0) "ALL PASS" else "$bad FAILED"}\n")
        return out.toString()
    }
}
