package com.yume.app.engine

import android.graphics.Rect
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/** What the Text panel shows while a text is open. */
data class TextEditUi(
    val layerId: Long,
    val spec: TextSpec,
    /** Counts up for every text opened: the panel starts afresh. */
    val session: Int,
    /** Counts up when the words themselves were tapped: the keyboard should come. */
    val focus: Int,
    val isNew: Boolean,
    /** The text's font is an imported one this device does not have. */
    val fontMissing: Boolean
)

/** Which of a text's colours the colour panel is choosing. */
enum class TextColorTarget(val label: String) { Text("Text"), Outline("Outline"), Fill("Balloon"), Line("Line") }

/**
 * The text tool: makes text layers and edits them in place. While a text is
 * open its layer is drawn anew from its [TextSpec] after every change; when
 * it is closed the whole edit becomes one undo step. Owner thread only.
 */
class TextEditor(
    private val engine: DrawingEngine,
    private val scale: () -> Float,
    /** Screen px per dp: handles keep their size on every screen. */
    private val dp: () -> Float,
    /** Records a pixel step. */
    private val push: (HistoryAction) -> Unit,
    /** Records a step that changed the layer list, given the state before it. */
    private val pushStructure: (DocumentState, String, EditKind) -> Unit,
    private val changed: () -> Unit
) {
    private class Edit(val layer: Layer, val start: TextSpec, val capture: TileCapture, val before: DocumentState?) {
        var spec = start
        var art: TextArt? = null
        /** What the layer's pixels may cover now; cleared before they are drawn again. */
        var drawn: Rect? = null
        var dirty = false
        /** Something was set or dragged, so even an empty balloon is meant. */
        var touched = false
        /** A tail was placed by hand: it stays where it points. */
        var tailSet = false
        val nameStart: String = layer.name
        /** The layer is named after its words (a name the user gave it stays). */
        val named = before != null || nameStart == start.layerName()
    }

    private var edit: Edit? = null
    private var session = 0
    private var focus = 0

    /** The look the next new text starts with. */
    var style: TextSpec? = null

    val editing: Boolean get() = edit != null
    val spec: TextSpec? get() = edit?.spec
    val layerId: Long get() = edit?.layer?.id ?: -1L

    fun ui(): TextEditUi? = edit?.let {
        TextEditUi(it.layer.id, it.spec, session, focus, it.before != null, !TextFonts.available(it.spec.font))
    }

    private fun art(e: Edit): TextArt = e.art ?: TextArt(e.spec).also { e.art = it }

    // ------------------------------------------------------------ open, close

    /** A new text at ([x], [y]) looking like [look]. The caller checked there is room for a layer. */
    fun beginNew(x: Float, y: Float, look: TextSpec) {
        commit()
        val before = engine.snapshotState()
        var s = look.copy(text = "", cx = x, cy = y)
        s.balloon?.let { b -> if (b.tails.isEmpty() && b.shape != BalloonShape.Box) s = s.copy(balloon = b.copy(tails = listOf(firstTail(s)))) }
        val layer = engine.newLayer(name = s.layerName(), at = engine.activeIndex + 1)
        // Left-aligned words start where the canvas was tapped.
        if (s.balloon == null) {
            val half = TextArt(s).textHw
            s = when {
                s.vertical -> s.copy(cx = x)
                s.align == 0 -> s.copy(cx = x + half)
                s.align == 2 -> s.copy(cx = x - half)
                else -> s
            }
        }
        layer.text = s
        edit = Edit(layer, s, TileCapture(layer.tiles), before).also { it.dirty = true }
        session++
        focus++
        changed()
    }

    /** Opens a text layer. [focusText]: the words are to be typed in right away. */
    fun beginExisting(layer: Layer, focusText: Boolean) {
        if (edit?.layer === layer) return
        commit()
        val s = layer.text ?: return
        if (engine.layerById(layer.id) !== layer) return
        engine.selectLayer(layer.id)
        layer.editMask = false
        edit = Edit(layer, s, TileCapture(layer.tiles), null).also {
            it.drawn = layer.tiles.nonEmptyBounds()
        }
        session++
        if (focusText) focus++
        changed()
    }

    /**
     * Closes the open text, keeping what was made of it as one undo step.
     * Returns true when a step was recorded (an unchanged text, or a new one
     * left empty, records none).
     */
    fun commit(): Boolean {
        val e = edit ?: return false
        flush()
        edit = null
        drag = 0
        val layer = e.layer
        if (engine.layerById(layer.id) !== layer) {
            // Its layer is gone (undone or deleted under it).
            e.capture.release()
            changed()
            return false
        }
        val empty = e.spec.isBlank && (e.spec.balloon == null || !e.touched)
        if (e.before != null) {
            e.capture.release()
            if (empty) {
                engine.restoreState(e.before)
                engine.markDirtyAll()
                changed()
                return false
            }
            style = e.spec.styleOnly()
            layer.name = e.spec.layerName()
            layer.tiles.pruneEmptyTiles(Rect(0, 0, engine.width, engine.height))
            layer.touch()
            pushStructure(e.before, if (e.spec.balloon != null) "Speech balloon" else "Text", EditKind.LayerAdd)
            changed()
            return true
        }
        if (e.spec == e.start) {
            e.capture.restore()
            e.capture.release()
            engine.markDirty(e.drawn ?: Rect(0, 0, engine.width, engine.height))
            changed()
            return false
        }
        if (empty && engine.layers.size > 1) {
            // All its words were deleted: the layer goes with them.
            e.capture.restore()
            e.capture.release()
            layer.text = e.start
            layer.name = e.nameStart
            val before = engine.stateNow()
            if (engine.deleteLayer(layer.id)) {
                engine.markDirtyAll()
                pushStructure(before, "Delete text", EditKind.LayerDelete)
            }
            changed()
            return true
        }
        style = e.spec.styleOnly()
        val change = TextChange(e.start, e.spec, e.nameStart, layer.name)
        val area = Rect(e.capture.bounds)
        val action = (if (area.isEmpty) null else engine.makeTilePatch(
            layer, e.capture, area, "Edit text", EditKind.Text, capturedOnly = true
        )) ?: TilePixelAction(layer.id, Rect(), emptyList(), "Edit text", EditKind.Text, "", 0, false)
        action.text = change
        layer.tiles.pruneEmptyTiles(Rect(0, 0, engine.width, engine.height))
        layer.touch()
        push(action)
        changed()
        return true
    }

    /** Closes the open text and puts it back as it was when opened. */
    fun cancel() {
        val e = edit ?: return
        if (e.before != null) {
            e.spec = e.spec.copy(text = "", balloon = null)
            e.dirty = false
        } else {
            e.spec = e.start
            e.layer.text = e.start
            e.layer.name = e.nameStart
            e.dirty = false
        }
        commit()
    }

    // ------------------------------------------------------------ changes

    /**
     * Changes the open text. The edge its lines are aligned to stays where it
     * is when its size changes ([anchored]); a balloon grows about its centre.
     */
    fun update(anchored: Boolean = true, f: (TextSpec) -> TextSpec) {
        val e = edit ?: return
        var s = f(e.spec)
        if (s == e.spec) return
        e.touched = e.touched || s.text == e.spec.text
        if (e.before != null && !e.tailSet) s.balloon?.let { b ->
            // A new balloon grows with its words: its first tail keeps clear of it.
            if (b.tails.size == 1) s = s.copy(balloon = b.copy(tails = listOf(nextTail(s, b.copy(tails = emptyList())).copy(width = b.tails[0].width))))
        }
        if (anchored && s.balloon == null && e.spec.balloon == null) {
            val was = art(e)
            val now = TextArt(s)
            val dx: Float
            val dy: Float
            if (s.vertical) {
                // Columns start at the right.
                dx = was.textHw - now.textHw
                dy = when (s.align) { 1 -> 0f; 2 -> was.textHh - now.textHh; else -> now.textHh - was.textHh }
            } else {
                dx = when (s.align) { 1 -> 0f; 2 -> was.textHw - now.textHw; else -> now.textHw - was.textHw }
                dy = if (abs(s.arc) > 0.01f) 0f else now.textHh - was.textHh
            }
            if (s.vertical == e.spec.vertical && (dx != 0f || dy != 0f)) {
                val p = FloatArray(2)
                s.toDocument(dx, dy, p)
                s = s.copy(cx = p[0], cy = p[1])
            }
        }
        set(e, s)
    }

    private fun set(e: Edit, s: TextSpec) {
        e.spec = s
        e.art = null
        e.layer.text = s
        if (e.named) e.layer.name = s.layerName()
        e.dirty = true
        changed()
    }

    /** Draws the open text's layer anew if it changed. True when it did. */
    fun flush(): Boolean {
        val e = edit ?: return false
        if (!e.dirty) return false
        e.dirty = false
        val a = art(e)
        val next = a.bounds()
        val area = Rect(next)
        e.drawn?.let { if (!it.isEmpty) area.union(it) }
        val full = Rect(0, 0, engine.width, engine.height)
        if (area.intersect(full)) {
            TileOps.captureRect(e.capture, area)
            TextArt.redraw(e.layer.tiles, e.drawn?.takeIf { !it.isEmpty }, a)
            engine.markDirty(area)
        }
        e.drawn = next
        return true
    }

    fun addTail() = update { s ->
        val b = s.balloon ?: return@update s
        if (b.tails.size >= BalloonSpec.MAX_TAILS) return@update s
        s.copy(balloon = b.copy(tails = b.tails + nextTail(s, b)))
    }

    private fun firstTail(s: TextSpec): BalloonTail = nextTail(s, s.balloon ?: BalloonSpec())

    /** A tail down to one side, then down to the other, then up. */
    private fun nextTail(s: TextSpec, b: BalloonSpec): BalloonTail {
        val a = TextArt(s.copy(balloon = b.copy(tails = emptyList())))
        val reach = max(s.size * 1.3f, min(a.hw, a.hh) * 0.9f)
        val k = b.tails.size
        val side = if (k % 2 == 0) -1f else 1f
        val down = if (k < 2) 1f else -1f
        return BalloonTail(side * a.hw * 0.45f, down * (a.hh + reach), bend = -side * down * 0.25f)
    }

    /** Gives the text a balloon of [shape], or takes it away (null). */
    fun setBalloon(shape: BalloonShape?) = update { s ->
        val b = s.balloon
        when {
            shape == null -> s.copy(balloon = null)
            b != null -> s.copy(balloon = b.copy(shape = shape))
            else -> {
                val n = BalloonSpec(shape = shape)
                // Comic lettering sits in the middle of its balloon.
                val c = s.copy(balloon = n, align = if (s.vertical) s.align else 1)
                if (shape == BalloonShape.Box) c else c.copy(balloon = n.copy(tails = listOf(nextTail(c, n))))
            }
        }
    }

    // ------------------------------------------------------------ on the canvas

    /** The topmost visible text under the document point, or null. */
    fun layerAt(x: Float, y: Float, usable: (Layer) -> Boolean): Layer? {
        val slack = 10f / scale().coerceAtLeast(1e-3f)
        for (i in engine.layers.indices.reversed()) {
            val l = engine.layers[i]
            val s = l.text ?: continue
            if (!l.shown || !usable(l)) continue
            if (TextArt(s).contains(x, y, slack)) return l
        }
        return null
    }

    /** Where the open text's handles are, document px. */
    class Handles(
        /** The frame's corners, clockwise from the top left. */
        val frame: FloatArray,
        val rotate: FloatArray,
        /** Where the rotate handle's stalk starts. */
        val stalk: FloatArray,
        /** Sets the line length; null when the text is bent. */
        val side: FloatArray?,
        /** For every tail: its tip, then the middle of its curve. */
        val tails: List<FloatArray>
    )

    fun handles(): Handles? {
        val e = edit ?: return null
        val s = e.spec
        val a = art(e)
        val k = dp() / scale().coerceAtLeast(1e-3f)
        val m = (if (s.balloon == null) 5f else 3f) * k
        val w = a.hw + m
        val h = a.hh + m
        fun at(x: Float, y: Float) = FloatArray(2).also { s.toDocument(x, y, it) }
        val frame = FloatArray(8)
        for ((i, c) in arrayOf(-w to -h, w to -h, w to h, -w to h).withIndex()) {
            val p = at(c.first, c.second)
            frame[i * 2] = p[0]; frame[i * 2 + 1] = p[1]
        }
        val b = s.balloon
        return Handles(
            frame,
            at(0f, -h - 28f * k), at(0f, -h),
            if (abs(s.arc) > 0.01f && !s.vertical) null else if (s.vertical) at(0f, h) else at(w, 0f),
            if (b == null) emptyList() else b.tails.map { t ->
                val p = FloatArray(2)
                BalloonShapes.tailMiddle(b, t, a.hw, a.hh, p)
                val tip = at(t.x, t.y)
                val mid = at(p[0], p[1])
                floatArrayOf(tip[0], tip[1], mid[0], mid[1])
            }
        )
    }

    /**
     * What is at the document point: 0 nothing, 1..4 a corner, 5 rotate,
     * 6 the text itself, 7 the line length, 10+ a tail's tip, 20+ its bend.
     */
    fun hit(x: Float, y: Float): Int {
        val e = edit ?: return 0
        val h = handles() ?: return 0
        val reach = 22f * dp() / scale().coerceAtLeast(1e-3f)
        var best = 0
        var near = reach
        fun look(px: Float, py: Float, code: Int, bonus: Float = 1f) {
            val d = hypot(x - px, y - py) / bonus
            if (d < near) { near = d; best = code }
        }
        for ((i, t) in h.tails.withIndex()) {
            look(t[0], t[1], TAIL + i, 1.3f)
            look(t[2], t[3], BEND + i, 0.75f)
        }
        look(h.rotate[0], h.rotate[1], ROTATE, 1.2f)
        h.side?.let { look(it[0], it[1], SIDE) }
        for (k in 0..3) look(h.frame[k * 2], h.frame[k * 2 + 1], k + 1)
        val p = FloatArray(2)
        e.spec.toLocal(x, y, p)
        val a = art(e)
        // Well inside a small text, dragging moves it even near a handle.
        if (best in 1..SIDE && abs(p[0]) < a.hw * 0.55f && abs(p[1]) < a.hh * 0.55f) return MOVE
        if (best != 0) return best
        return if (a.contains(x, y, reach * 0.4f)) MOVE else 0
    }

    private var drag = 0
    private var dragFrom: TextSpec? = null
    private var grabX = 0f
    private var grabY = 0f
    private var startX = 0f
    private var startY = 0f
    private val anchor = FloatArray(2)
    private val corner = FloatArray(2)
    private var startHw = 0f
    private var startHh = 0f

    val dragging: Boolean get() = drag != 0

    /** Corner [i] of the text's frame on the document: 0 top left, then clockwise. */
    private fun cornerAt(s: TextSpec, a: TextArt, i: Int, out: FloatArray) =
        s.toDocument(if (i == 1 || i == 2) a.hw else -a.hw, if (i >= 2) a.hh else -a.hh, out)

    fun startDrag(code: Int, x: Float, y: Float) {
        val e = edit ?: return
        val h = handles() ?: return
        drag = code
        if (code >= TAIL) e.tailSet = true
        dragFrom = e.spec
        startX = x
        startY = y
        val a = art(e)
        startHw = a.textHw
        startHh = a.textHh
        when (code) {
            in 1..4 -> {
                // The text's own corners: the handles stand a little outside
                // them, by a distance that does not grow with the text.
                cornerAt(e.spec, a, code - 1, corner)
                cornerAt(e.spec, a, (code + 1) % 4, anchor)
                grabX = x - corner[0]; grabY = y - corner[1]
            }
            in TAIL until BEND -> h.tails.getOrNull(code - TAIL)?.let { grabX = x - it[0]; grabY = y - it[1] }
            in BEND until BEND + 9 -> h.tails.getOrNull(code - BEND)?.let { grabX = x - it[2]; grabY = y - it[3] }
            SIDE -> h.side?.let { grabX = x - it[0]; grabY = y - it[1] }
            else -> { grabX = 0f; grabY = 0f }
        }
    }

    fun dragTo(x: Float, y: Float) {
        val e = edit ?: return
        val from = dragFrom ?: return
        val p = FloatArray(2)
        e.touched = true
        when (drag) {
            MOVE -> set(e, from.copy(cx = from.cx + x - startX, cy = from.cy + y - startY))
            ROTATE -> {
                var a = (atan2(y - from.cy, x - from.cx) * 180f / PI.toFloat()) + 90f
                val snapped = round(a / 15f) * 15f
                if (abs(a - snapped) < 3f) a = snapped
                a = ((a + 180f) % 360f + 360f) % 360f - 180f
                set(e, from.copy(angle = a))
            }
            in 1..4 -> {
                // The opposite corner stays; everything grows along the diagonal.
                val dx = corner[0] - anchor[0]
                val dy = corner[1] - anchor[1]
                val len2 = max(1f, dx * dx + dy * dy)
                val k0 = ((x - grabX - anchor[0]) * dx + (y - grabY - anchor[1]) * dy) / len2
                val lo = TextSpec.MIN_SIZE / from.size
                val hi = min(TextSpec.MAX_SIZE, max(engine.width, engine.height) * 1.5f) / from.size
                val k = k0.coerceIn(lo, max(lo, hi))
                val s = from.transformed(k, anchor[0] * (1f - k), anchor[1] * (1f - k))
                // Laid out anew, a text is not exactly k times as large: put the corner back.
                cornerAt(s, TextArt(s), (drag + 1) % 4, p)
                set(e, s.copy(cx = s.cx + anchor[0] - p[0], cy = s.cy + anchor[1] - p[1]))
            }
            SIDE -> {
                from.toLocal(x - grabX, y - grabY, p)
                val b = from.balloon
                val least = from.size * 1.05f
                if (b != null) {
                    val fit = TextArt.bodyFit(b.shape)
                    val w = if (from.vertical) (abs(p[1]) - b.padY * from.size) / fit * 2f else (abs(p[0]) - b.padX * from.size) / fit * 2f
                    set(e, from.copy(wrap = max(least, w)))
                } else {
                    val along = if (from.vertical) p[1] + startHh else p[0] + startHw
                    val wrap = max(least, along)
                    val s = from.copy(wrap = wrap)
                    // The far edge stays put.
                    val now = TextArt(s)
                    if (from.vertical) s.toDocument(startHw - now.textHw, now.textHh - startHh, p)
                    else s.toDocument(now.textHw - startHw, now.textHh - startHh, p)
                    set(e, s.copy(cx = p[0], cy = p[1]))
                }
            }
            in TAIL until BEND -> {
                from.toLocal(x - grabX, y - grabY, p)
                tail(e, from, drag - TAIL) { it.copy(x = p[0], y = p[1]) }
            }
            in BEND until BEND + 9 -> {
                from.toLocal(x - grabX, y - grabY, p)
                val a = art(e)
                val b = from.balloon ?: return
                tail(e, from, drag - BEND) { it.copy(bend = BalloonShapes.bendFor(b, it, a.hw, a.hh, p[0], p[1])) }
            }
        }
    }

    private fun tail(e: Edit, from: TextSpec, i: Int, f: (BalloonTail) -> BalloonTail) {
        val b = from.balloon ?: return
        if (i !in b.tails.indices) return
        set(e, from.copy(balloon = b.copy(tails = b.tails.mapIndexed { k, t -> if (k == i) f(t) else t })))
    }

    fun endDrag() {
        drag = 0
        dragFrom = null
    }

    /** A touch that became a pinch: what it dragged goes back. */
    fun cancelDrag() {
        val from = dragFrom
        val e = edit
        if (drag != 0 && from != null && e != null) set(e, from)
        endDrag()
    }

    fun wantKeyboard() {
        focus++
        changed()
    }

    companion object {
        const val ROTATE = 5
        const val MOVE = 6
        const val SIDE = 7
        const val TAIL = 10
        const val BEND = 20
    }
}
