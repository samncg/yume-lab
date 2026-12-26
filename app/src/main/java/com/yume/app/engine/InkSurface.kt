package com.yume.app.engine

import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import java.nio.IntBuffer
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The stroke being painted by a plain brush or eraser, held as coverage.
 *
 * Laying every dab straight into the layer costs 100-400 us however small the
 * brush is, and a pen moving fast needs thousands of dabs a second: the paint
 * fell behind the pen. Here a dab only adds to a coverage map (15 bits a
 * pixel, so soft brushes do not band), and the layer is written once per
 * frame: pre-stroke pixels + colour x coverage.
 *
 * Because the coverage is kept apart from the layer, the end of the stroke can
 * be drawn ahead to the pen and taken back before the next frame ([beginTail],
 * [retractTail]), and a pencil's coverage can meet the tooth of the paper.
 */
internal class InkSurface(private val engine: DrawingEngine) {

    enum class Mode { Paint, Erase, PaintInside }

    /** Everything about a stroke that does not change along it. */
    class Look(
        val tip: InkTip,
        val mode: Mode,
        /** ARGB, unpremultiplied. */
        val color: Int,
        /** The most coverage the stroke reaches, however often it crosses itself. */
        val opacity: Float,
        /** How much the paper's tooth shows, 0 (none) .. 1. */
        val paper: Float,
        /** The tone follows the pressure, rather than building up from dab to dab. */
        val wash: Boolean = false
    )

    private class Tile(val tx: Int, val ty: Int, val rect: Rect, val cover: ShortArray) {
        /** Document px changed since the layer was last written. */
        val dirty = Rect()
        /** The coverage without the live tail, while one is drawn here. */
        var kept: ShortArray? = null
        val tail = Rect()
        /** Pre-stroke pixels when they are not the capture's (see [bake]). */
        var base: IntArray? = null
    }

    private val tiles = LinkedHashMap<Long, Tile>()
    private val pool = ArrayList<ShortArray>()
    private var look: Look? = null
    private var store: TileStore? = null
    private var capture: TileCapture? = null
    private var dense: Canvas? = null
    private var clip: Path? = null
    private var t = 256
    private var inTail = false
    private var hasTail = false

    private var scratch: Bitmap? = null
    private var scratchCanvas: Canvas? = null
    private var out = IntArray(0)
    private val copy = Paint().apply { blendMode = BlendMode.SRC }
    private val clear = Paint().apply { blendMode = BlendMode.SRC }
    private val from = Rect()
    private val part = Rect()

    // Pre-stroke pixels of the tiles written last: usually the same few again.
    private val baseKeys = LongArray(BASES) { Long.MIN_VALUE }
    private val bases = arrayOfNulls<IntArray>(BASES)
    private var baseNext = 0

    val active: Boolean get() = look != null

    fun begin(look: Look, store: TileStore?, capture: TileCapture?, dense: Canvas?, clip: Path?) {
        release()
        this.look = look
        this.store = store
        this.capture = capture
        this.dense = dense
        this.clip = clip
        t = store?.tileSize ?: 256
        if (out.size != t * t) {
            out = IntArray(t * t)
            scratch?.recycle()
            scratch = null
            pool.clear()
            bases.fill(null)
        }
        if (scratch == null) {
            scratch = Bitmap.createBitmap(t, t, Bitmap.Config.ARGB_8888)
            scratchCanvas = Canvas(scratch!!)
        }
    }

    /** Forgets the stroke; what [flush] wrote stays in the layer. */
    fun release() {
        for (tile in tiles.values) recycle(tile)
        tiles.clear()
        marking = false
        forget(newer)
        forget(older)
        baked.clear()
        baseKeys.fill(Long.MIN_VALUE)
        look = null
        store = null
        capture = null
        dense = null
        clip = null
        inTail = false
        hasTail = false
    }

    private fun recycle(tile: Tile) {
        if (pool.size < POOL) pool.add(tile.cover)
        tile.kept?.let { if (pool.size < POOL) pool.add(it) }
        tile.kept = null
    }

    private fun buffer(clear: Boolean): ShortArray {
        val b = pool.removeLastOrNull() ?: return ShortArray(t * t)
        if (clear) b.fill(0)
        return b
    }

    // ------------------------------------------------------------- live tail

    /** A tile's coverage as it was at a [mark], and what has been painted on it since. */
    private class Saved(val tile: Tile, val cover: ShortArray) { val rect = Rect() }

    private var marking = false
    private var newer = LinkedHashMap<Tile, Saved>()
    private var older = LinkedHashMap<Tile, Saved>()

    /**
     * Remembers the coverage as it is now, so that [rollBack] can return to
     * it. The mark before this one is kept as well; any older is forgotten.
     */
    fun mark() {
        if (look == null) return
        marking = true
        forget(older)
        val o = older
        older = newer
        newer = o
    }

    private fun forget(m: LinkedHashMap<Tile, Saved>) {
        for (s in m.values) if (pool.size < POOL) pool.add(s.cover)
        m.clear()
    }

    /** Takes back all that was painted since the last mark, or since the one before it. */
    fun rollBack(toOlder: Boolean) {
        retractTail()
        restore(newer)
        if (toOlder) restore(older)
    }

    private fun restore(m: LinkedHashMap<Tile, Saved>) {
        for (s in m.values) {
            val r = s.rect
            if (r.isEmpty) continue
            val w = r.width()
            for (y in r.top until r.bottom) {
                val i = (y - s.tile.rect.top) * t + r.left - s.tile.rect.left
                System.arraycopy(s.cover, i, s.tile.cover, i, w)
            }
            union(s.tile.dirty, r)
        }
        forget(m)
    }

    /** Dabs from here on are the live tail, until [endTail]. */
    fun beginTail() { inTail = true }

    fun endTail() { inTail = false }

    /** Takes the live tail back out of the coverage. */
    fun retractTail() {
        if (!hasTail) return
        hasTail = false
        for (tile in tiles.values) {
            val kept = tile.kept ?: continue
            val r = tile.tail
            val w = r.width()
            for (y in r.top until r.bottom) {
                val i = (y - tile.rect.top) * t + r.left - tile.rect.left
                System.arraycopy(kept, i, tile.cover, i, w)
            }
            union(tile.dirty, r)
            r.setEmpty()
            if (pool.size < POOL) pool.add(kept)
            tile.kept = null
        }
    }

    // ------------------------------------------------------------------ dabs

    private val box = Rect()

    /**
     * Adds one dab centred on ([x], [y]) (document px), [half] px in radius.
     * [alpha] is what it lays down at the middle of the tip. Returns the
     * document rectangle it may have touched, or null when it missed.
     */
    fun dab(x: Float, y: Float, half: Float, alpha: Float, angle: Float): Rect? {
        val l = look ?: return null
        val reach = l.tip.reach(half, angle)
        box.set(
            max(0, floor(x - reach).toInt()), max(0, floor(y - reach).toInt()),
            min(engine.width, ceil(x + reach).toInt()), min(engine.height, ceil(y + reach).toInt())
        )
        if (box.isEmpty) return null
        val wash = l.wash
        // A wash takes the tone the brush's overlapping dabs would build up to.
        val tone = if (wash) (1f - alpha.coerceIn(0f, 1f)).let { 1f - it * it * it * it } else alpha
        val a = (tone * ONE + 0.5f).toInt().coerceIn(0, ONE)
        if (a == 0) return null
        l.tip.aim(x, y, half, angle)
        for (ty in box.top / t..(box.bottom - 1) / t) {
            for (tx in box.left / t..(box.right - 1) / t) {
                val tile = tileAt(tx, ty)
                part.set(box)
                if (!part.intersect(tile.rect)) continue
                if (inTail) {
                    if (tile.kept == null) {
                        tile.kept = buffer(false).also { System.arraycopy(tile.cover, 0, it, 0, it.size) }
                        hasTail = true
                    }
                    union(tile.tail, part)
                } else if (marking) {
                    val s = newer[tile] ?: Saved(tile, buffer(false).also { System.arraycopy(tile.cover, 0, it, 0, it.size) })
                        .also { newer[tile] = it }
                    union(s.rect, part)
                }
                union(tile.dirty, part)
                val cover = tile.cover
                val left = part.left
                val right = part.right
                val top = part.top
                val base = -tile.rect.top * t - tile.rect.left
                MixPool.rows(part.height(), SHARE_ROWS) { r0, r1 ->
                    l.tip.lay(cover, base, t, left, right, top + r0, top + r1, a, wash)
                }
            }
        }
        return box
    }

    /** Keys of tiles let go by [bake]; crossing them again starts from the painted layer. */
    private val baked = HashSet<Long>()

    private fun tileAt(tx: Int, ty: Int): Tile {
        val k = (tx.toLong() shl 32) or (ty.toLong() and 0xFFFFFFFFL)
        tiles[k]?.let { return it }
        if (tiles.size >= MAX_TILES) bake()
        val rect = Rect(tx * t, ty * t, min(engine.width, tx * t + t), min(engine.height, ty * t + t))
        capture?.capture(tx, ty)
        val tile = Tile(tx, ty, rect, buffer(true))
        if (k in baked) tile.base = IntArray(t * t).also { readLive(tile, it) }
        tiles[k] = tile
        return tile
    }

    /**
     * A stroke all over a huge canvas would hold hundreds of megabytes of
     * coverage: the tiles touched longest ago are written and let go.
     */
    private fun bake() {
        val old = tiles.entries.filter { it.value.kept == null && it.value !in newer && it.value !in older }.take(MAX_TILES / 4)
        for ((k, tile) in old) {
            write(tile)
            baked.add(k)
            tiles.remove(k)
            recycle(tile)
        }
    }

    // ----------------------------------------------------------- to the layer

    /** Writes what changed since the last call into the layer. */
    fun flush() {
        if (look == null) return
        for (tile in tiles.values) write(tile)
    }

    private fun write(tile: Tile) {
        val r = tile.dirty
        if (r.isEmpty) return
        val s = scratch ?: return
        val l = look ?: return
        val base = baseOf(tile)
        val w = r.width()
        val h = r.height()
        MixPool.rows(h, WRITE_ROWS) { r0, r1 -> compose(tile, base, l, r.left, r.top + r0, w, r1 - r0) }
        s.copyPixelsFromBuffer(IntBuffer.wrap(out))
        from.set(r)
        from.offset(-tile.rect.left, -tile.rect.top)
        val st = store
        if (st == null) {
            dense?.drawBitmap(s, from, r, copy)
        } else {
            val sel = clip
            val before = if (sel != null && tile.base == null) capture?.beforeAt(tile.tx, tile.ty) else null
            st.editTile(tile.tx, tile.ty) { c ->
                if (sel != null) {
                    // Along the selection's soft edge only part of this lands:
                    // always over the old pixels, or it would creep up with
                    // every frame.
                    if (before != null) c.drawBitmap(before, from, r, copy)
                    else if (tile.base == null) c.drawRect(r, clear.apply { color = st.defaultPixel })
                    c.clipPath(sel)
                }
                c.drawBitmap(s, from, r, copy)
            }
        }
        engine.markDirty(r)
        r.setEmpty()
    }

    /** Pre-stroke pixels of [tile], premultiplied, red in the low byte. */
    private fun baseOf(tile: Tile): IntArray {
        tile.base?.let { return it }
        val k = (tile.tx.toLong() shl 32) or (tile.ty.toLong() and 0xFFFFFFFFL)
        for (i in 0 until BASES) if (baseKeys[i] == k) return bases[i]!!
        val i = baseNext
        baseNext = (baseNext + 1) % BASES
        val b = bases[i] ?: IntArray(t * t).also { bases[i] = it }
        val c = scratchCanvas!!
        val s = scratch!!
        val st = store
        if (st != null) {
            val before = capture?.beforeAt(tile.tx, tile.ty)
            c.drawColor(st.defaultPixel, BlendMode.SRC)
            if (before != null) c.drawBitmap(before, 0f, 0f, copy)
        } else {
            c.drawColor(0, BlendMode.SRC)
            c.drawBitmap(engine.strokeBase, tile.rect, Rect(0, 0, tile.rect.width(), tile.rect.height()), copy)
        }
        s.copyPixelsToBuffer(IntBuffer.wrap(b))
        baseKeys[i] = k
        return b
    }

    private fun readLive(tile: Tile, into: IntArray) {
        val c = scratchCanvas!!
        c.drawColor(0, BlendMode.SRC)
        val st = store ?: return
        st.readTileCopy(tile.tx, tile.ty)?.let { c.drawBitmap(it, 0f, 0f, copy); it.recycle() }
            ?: c.drawColor(st.defaultPixel, BlendMode.SRC)
        scratch!!.copyPixelsToBuffer(IntBuffer.wrap(into))
    }

    /** Rows of the layer: [base] with the stroke's colour laid over it. */
    private fun compose(tile: Tile, base: IntArray, l: Look, left: Int, top: Int, w: Int, h: Int) {
        val ca = l.color ushr 24
        val cr = (l.color shr 16) and 0xFF
        val cg = (l.color shr 8) and 0xFF
        val cb = l.color and 0xFF
        val limit = (l.opacity.coerceIn(0f, 1f) * ca / 255f * ONE + 0.5f).toInt()
        val cover = tile.cover
        val paper = if (l.paper > 0f) PaperGrain.table(l.paper) else null
        val height = if (paper != null) PaperGrain.height else null
        val mode = l.mode
        val dst = out
        for (y in top until top + h) {
            var i = (y - tile.rect.top) * t + left - tile.rect.left
            val row = (y and 7) shl 3
            val ph = (y and PaperGrain.MASK) * PaperGrain.SIZE
            for (x in left until left + w) {
                val b = base[i]
                var c = cover[i].toInt()
                if (c != 0 && height != null) {
                    c = paper!![(c shr 8 shl 8) or (height[ph + (x and PaperGrain.MASK)].toInt() and 0xFF)].toInt()
                }
                if (c == 0) {
                    dst[i++] = b
                    continue
                }
                // 0 .. 32768, so that full coverage is exactly the colour.
                var a = (c * limit + HALF) shr 15
                a += a shr 14
                val ia = 32768 - a
                // A fraction of a level is spread over neighbours, not rounded off.
                val d = DITHER[row or (x and 7)]
                val ba = b ushr 24
                val br = b and 0xFF
                val bg = (b shr 8) and 0xFF
                val bb = (b shr 16) and 0xFF
                dst[i++] = when (mode) {
                    Mode.Paint -> {
                        ((ba * ia + 255 * a + d) shr 15 shl 24) or ((bb * ia + cb * a + d) shr 15 shl 16) or
                            ((bg * ia + cg * a + d) shr 15 shl 8) or ((br * ia + cr * a + d) shr 15)
                    }
                    Mode.Erase -> {
                        ((ba * ia + d) shr 15 shl 24) or ((bb * ia + d) shr 15 shl 16) or
                            ((bg * ia + d) shr 15 shl 8) or ((br * ia + d) shr 15)
                    }
                    Mode.PaintInside -> {
                        (ba shl 24) or ((bb * ia + cb * ba / 255 * a + d) shr 15 shl 16) or
                            ((bg * ia + cg * ba / 255 * a + d) shr 15 shl 8) or ((br * ia + cr * ba / 255 * a + d) shr 15)
                    }
                }
            }
        }
    }

    private fun union(into: Rect, r: Rect) {
        if (into.isEmpty) into.set(r) else into.union(r)
    }

    companion object {
        /** Full coverage. */
        const val ONE = 32767
        private const val HALF = 16384
        private const val BASES = 8
        private const val POOL = 48
        /** Tiles of coverage a stroke may hold (128 KB each). */
        private const val MAX_TILES = 640
        /** Rows from which laying a dab, or writing a tile, is shared between cores. */
        private const val SHARE_ROWS = 160
        private const val WRITE_ROWS = 200

        /** An 8 x 8 ordered pattern, 0 until 32768. */
        private val DITHER = IntArray(64).also { m ->
            for (y in 0 until 8) for (x in 0 until 8) {
                var v = 0
                var a = x xor y
                var b = y
                for (bit in 0 until 3) {
                    v = (v shl 2) or ((a and 1) shl 1) or (b and 1)
                    a = a shr 1
                    b = b shr 1
                }
                m[y * 8 + x] = v * 512 + 256
            }
        }
    }
}

/** The shape of a dab: how much of it lands on each pixel. */
internal abstract class InkTip {
    /** How far from its centre a dab of radius [half] can reach. */
    abstract fun reach(half: Float, angle: Float): Float

    /** Sets where the next [lay] calls put the dab. */
    abstract fun aim(x: Float, y: Float, half: Float, angle: Float)

    /**
     * Adds the dab to rows [y0] until [y1], columns [x0] until [x1] of a
     * coverage map (index = [base] + y * [stride] + x). With [wash], coverage
     * rises toward what the dab asks for and no further, so the tone follows
     * the pressure; without, overlapping dabs build up.
     */
    abstract fun lay(cover: ShortArray, base: Int, stride: Int, x0: Int, x1: Int, y0: Int, y1: Int, alpha: Int, wash: Boolean)

    /** Mirrored left to right (stroke variety). */
    var flip = false

    /**
     * One pixel of a dab. [full] is how much of the pixel lies inside the tip,
     * and [a] how much of that this dab fills. Coverage never passes [full]:
     * a stroke is hundreds of overlapping dabs, and if each added to the
     * half-covered pixels along its edge they would all fill up, leaving a
     * jagged line.
     */
    protected fun put(cover: ShortArray, i: Int, full: Int, a: Int, wash: Boolean) {
        val c = cover[i].toInt()
        if (wash) {
            val to = (full * a + 16384) shr 15
            if (to > c) cover[i] = (c + (((to - c) * WASH + 128) shr 8)).toShort()
            // Going over it again darkens it a little more.
            else cover[i] = (c + ((((InkSurface.ONE - c) * to) shr 15) * AGAIN shr 8)).toShort()
        } else if (full > c) {
            cover[i] = (c + (((full - c) * a + 16384) shr 15)).toShort()
        }
    }

    private companion object {
        /** Share of the gap a wash dab closes, of 256. */
        const val WASH = 120
        /** What a wash dab adds where its tone is already reached, of 256. */
        const val AGAIN = 3
    }
}

/** The tip each brush paints with, made once per look. */
internal object InkTips {
    private val cache = object : LinkedHashMap<String, InkTip>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, InkTip>) = size > 24
    }

    /** How much of the paper shows through [brush] (0 = it paints smooth). */
    fun paper(brush: BrushPreset): Float = when {
        brush.grainId != "yume-paper" -> 0f
        wash(brush) -> (0.35f + brush.grain).coerceIn(0f, 1f)
        else -> (0.2f + 0.7f * brush.grain).coerceIn(0f, 1f)
    }

    /**
     * A pencil line takes its tone from the pressure alone. Shading (a low
     * flow) builds up, stroke over stroke.
     */
    fun wash(brush: BrushPreset): Boolean = brush.grainId == "yume-paper" && brush.flow >= 0.5f

    @Synchronized
    fun of(brush: BrushPreset): InkTip {
        // The paper's grain belongs to the canvas, not to the tip.
        val b = if (paper(brush) > 0f) brush.copy(grain = 0f, grainId = "") else brush
        return cache.getOrPut(b.dabKey) {
            // A little grain in a round tip fills in as its dabs overlap.
            if (b.shapeId.isEmpty() && b.grain <= 0.3f && b.grainId.isEmpty()) RoundTip(BrushDab.profile(b))
            else ShapeTip(BrushDab.dab(b), cutOut = b.shapeId.isNotEmpty())
        }
    }
}

/**
 * A round tip. Coverage comes from a table over the distance from the centre,
 * averaged over a pixel's area, so a line 2 px wide is as clean as one 200 px
 * wide (scaling a 256 px picture of a disc down to 6 px was not).
 */
internal class RoundTip(private val profile: (Float) -> Float) : InkTip() {
    /** Per squared distance: pixel area inside the tip (high half), and how much of it a dab fills. */
    private val tables = arrayOfNulls<IntArray>(LEVELS)
    /** Entries at the middle that are fully inside at full strength. */
    private val solids = IntArray(LEVELS)
    private var table = IntArray(0)
    private var solid = 0
    private var cx = 0f
    private var cy = 0f
    private var scale = 0f
    private var edge = 0f

    override fun reach(half: Float, angle: Float) = half + 0.75f

    override fun aim(x: Float, y: Float, half: Float, angle: Float) {
        cx = x - 0.5f
        cy = y - 0.5f
        // The size of a pixel against the tip's radius picks the table.
        val px = 1f / max(0.25f, half)
        val level = (kotlin.math.ln(px / MIN_PX) / STEP).let { floor(it + 0.5f).toInt() }.coerceIn(0, LEVELS - 1)
        table = tables[level] ?: build(MIN_PX * kotlin.math.exp(level * STEP)).also {
            tables[level] = it
            var n = 0
            while (n < N && it[n] == FULL) n++
            solids[level] = n
        }
        solid = solids[level]
        edge = half + 0.71f
        val span = 1f + 0.71f * MIN_PX * kotlin.math.exp(level * STEP)
        scale = (N - 1) / (half * half * span * span)
    }

    /** Coverage by squared distance, for a pixel [px] tip radii wide. */
    private fun build(px: Float): IntArray {
        val span = 1f + 0.71f * px
        val k = if (px > 0.4f) 8 else if (px > 0.05f) 6 else 4
        val out = IntArray(N + 1)
        for (i in 0 until N) {
            val r = span * sqrt(i / (N - 1f))
            var sum = 0f
            var inside = 0f
            for (v in 0 until k) {
                val oy = ((v + 0.5f) / k - 0.5f) * px
                for (u in 0 until k) {
                    val d = hypot(r + ((u + 0.5f) / k - 0.5f) * px, oy)
                    // The rim itself, as a ramp one sample wide.
                    val w = ((1f - d) / px * k + 0.5f).coerceIn(0f, 1f)
                    if (w > 0f) {
                        sum += profile(min(d, 1f)) * w
                        inside += w
                    }
                }
            }
            if (inside <= 0f) continue
            val full = (inside / (k * k) * InkSurface.ONE + 0.5f).toInt().coerceIn(0, InkSurface.ONE)
            val fill = (sum / inside * InkSurface.ONE + 0.5f).toInt().coerceIn(0, InkSurface.ONE)
            out[i] = (full shl 16) or fill
        }
        return out
    }

    override fun lay(cover: ShortArray, base: Int, stride: Int, x0: Int, x1: Int, y0: Int, y1: Int, alpha: Int, wash: Boolean) {
        val lut = table
        val k = scale
        // Inside this radius every pixel of an opaque dab ends up full.
        val core = if (alpha == InkSurface.ONE && !wash) (solid - 1) / k else -1f
        for (y in y0 until y1) {
            val dy = y - cy
            val d2 = dy * dy
            val chord = edge * edge - d2
            if (chord <= 0f) continue
            val half = sqrt(chord)
            val a = max(x0, ceil(cx - half).toInt())
            val b = min(x1 - 1, floor(cx + half).toInt())
            val row = base + y * stride
            if (core > d2) {
                val inner = sqrt(core - d2)
                val c0 = max(a, ceil(cx - inner).toInt())
                val c1 = min(b, floor(cx + inner).toInt())
                if (c1 > c0) {
                    span(cover, row, a, c0, d2, lut, k, alpha, wash)
                    java.util.Arrays.fill(cover, row + c0, row + c1 + 1, InkSurface.ONE.toShort())
                    span(cover, row, c1 + 1, b + 1, d2, lut, k, alpha, wash)
                    continue
                }
            }
            span(cover, row, a, b + 1, d2, lut, k, alpha, wash)
        }
    }

    private fun span(cover: ShortArray, row: Int, from: Int, to: Int, d2: Float, lut: IntArray, k: Float, alpha: Int, wash: Boolean) {
        for (x in from until to) {
            val dx = x - cx
            val n = ((dx * dx + d2) * k).toInt()
            if (n >= N) continue
            val e = lut[n]
            val m = ((e and 0xFFFF) * alpha + 16384) shr 15
            if (m != 0) put(cover, row + x, e ushr 16, m, wash)
        }
    }

    private companion object {
        const val N = 2048
        const val FULL = (InkSurface.ONE shl 16) or InkSurface.ONE
        const val LEVELS = 40
        /** Pixel sizes the tables cover: radius 600 px down to under 1 px, in steps of 19 %. */
        const val MIN_PX = 1f / 600f
        const val STEP = 0.18f
    }
}

/** A tip from a picture (an imported or built-in shape), scaled down without shimmer. */
internal class ShapeTip(source: Bitmap, cutOut: Boolean) : InkTip() {
    private class Level(val w: Int, val h: Int, val a: ShortArray)

    private val levels = ArrayList<Level>()
    /** A cut-out rather than a soft puff: its half-covered pixels are its edges. */
    private val crisp: Boolean

    init {
        val w = source.width
        val h = source.height
        val px = IntArray(w * h)
        source.getPixels(px, 0, w, 0, 0, w, h)
        var some = 0
        var between = 0
        for (p in px) {
            val a = p ushr 24
            if (a > 12) some++
            if (a in 13..175) between++
        }
        crisp = cutOut && between * 4 < some
        levels.add(Level(w, h, ShortArray(w * h) { ((px[it] ushr 24) * InkSurface.ONE / 255).toShort() }))
        while (levels.last().w > 4 && levels.last().h > 4) {
            val p = levels.last()
            val nw = p.w / 2
            val nh = p.h / 2
            levels.add(Level(nw, nh, ShortArray(nw * nh) {
                val x = it % nw * 2
                val y = it / nw * 2 * p.w
                ((p.a[y + x] + p.a[y + x + 1] + p.a[y + p.w + x] + p.a[y + p.w + x + 1] + 2) shr 2).toShort()
            }))
        }
    }

    private var level = levels[0]
    private var ux = 0f
    private var uy = 0f
    private var vx = 0f
    private var vy = 0f
    private var u0 = 0f
    private var v0 = 0f

    override fun reach(half: Float, angle: Float) = (if (angle != 0f) half * 1.4143f else half) + 1f

    override fun aim(x: Float, y: Float, half: Float, angle: Float) {
        val size = max(0.5f, half * 2f)
        // The first level no finer than the pixels it lands on.
        var i = 0
        while (i < levels.size - 1 && levels[i].w > size * 1.35f) i++
        val l = levels[i]
        level = l
        val rad = Math.toRadians(-angle.toDouble())
        val c = cos(rad).toFloat() / size
        val s = sin(rad).toFloat() / size
        val m = if (flip) -1f else 1f
        ux = m * c * l.w
        uy = m * -s * l.w
        vx = s * l.h
        vy = c * l.h
        u0 = (0.5f + m * (-(x - 0.5f) * c + (y - 0.5f) * s)) * l.w - 0.5f
        v0 = (0.5f - (x - 0.5f) * s - (y - 0.5f) * c) * l.h - 0.5f
    }

    override fun lay(cover: ShortArray, base: Int, stride: Int, x0: Int, x1: Int, y0: Int, y1: Int, alpha: Int, wash: Boolean) {
        val l = level
        val w = l.w
        val h = l.h
        val src = l.a
        val du = (ux * 65536f).toInt()
        val dv = (vx * 65536f).toInt()
        for (y in y0 until y1) {
            val us = u0 + y * uy
            val vs = v0 + y * vy
            // Only the pixels that fall on the picture.
            // (Rows may be shared between threads: nothing is kept in fields.)
            val across = clip(x0, x1, us, ux, w - 0.01f)
            val both = clip((across shr 32).toInt(), across.toInt(), vs, vx, h - 0.01f)
            val enter = (both shr 32).toInt()
            val leave = both.toInt()
            if (enter >= leave) continue
            var i = base + y * stride + enter
            // One up, so that whole and fraction split the same below zero.
            var u = ((us + enter * ux + 1f) * 65536f).toInt()
            var v = ((vs + enter * vx + 1f) * 65536f).toInt()
            for (x in enter until leave) {
                val iu = (u shr 16) - 1
                val iv = (v shr 16) - 1
                val fu = (u shr 8) and 0xFF
                val fv = (v shr 8) and 0xFF
                u += du
                v += dv
                val m16: Int
                if (iu >= 0 && iv >= 0 && iu + 1 < w && iv + 1 < h) {
                    val k = iv * w + iu
                    val top = src[k] * (256 - fu) + src[k + 1] * fu
                    val bottom = src[k + w] * (256 - fu) + src[k + w + 1] * fu
                    m16 = ((top shr 8) * (256 - fv) + (bottom shr 8) * fv) shr 8
                } else {
                    val a = at(src, iu, iv, w, h)
                    val b = at(src, iu + 1, iv, w, h)
                    val c = at(src, iu, iv + 1, w, h)
                    val d = at(src, iu + 1, iv + 1, w, h)
                    m16 = (((a * (256 - fu) + b * fu) shr 8) * (256 - fv) + ((c * (256 - fu) + d * fu) shr 8) * fv) shr 8
                }
                if (m16 > 0) {
                    if (crisp) put(cover, i, m16, alpha, wash)
                    else {
                        val m = (m16 * alpha + 16384) shr 15
                        if (m != 0) put(cover, i, InkSurface.ONE, m, wash)
                    }
                }
                i++
            }
        }
    }

    /** The part of [a] until [b] where s + x * d lies above -0.99 and below [hi], as two ints. */
    private fun clip(a: Int, b: Int, s: Float, d: Float, hi: Float): Long {
        var lo = a
        var end = b
        if (kotlin.math.abs(d) < 1e-6f) {
            if (s <= -0.99f || s >= hi) end = lo
        } else {
            val p = (-0.99f - s) / d
            val q = (hi - s) / d
            lo = max(lo.toFloat(), ceil(min(p, q))).toInt()
            end = min(end.toFloat(), floor(max(p, q)) + 1f).toInt()
        }
        return (lo.toLong() shl 32) or (max(lo, end).toLong() and 0xFFFFFFFFL)
    }

    private fun at(src: ShortArray, x: Int, y: Int, w: Int, h: Int) =
        if (x < 0 || y < 0 || x >= w || y >= h) 0 else src[y * w + x].toInt()
}

/**
 * The tooth of drawing paper: a tiling height map that stays put on the
 * canvas. Graphite touches the high points first and reaches into the hollows
 * as the pen presses harder, so a light stroke is broken and grainy, and going
 * over it again darkens the same points.
 */
internal object PaperGrain {
    const val SIZE = 512
    const val MASK = SIZE - 1

    /** Heights 0..255, spread evenly, so a coverage of 30 % fills 30 % of the paper. */
    val height: ByteArray by lazy { build() }

    private val tables = HashMap<Int, ShortArray>()

    /** Coverage (15 bit, top 7 bits used) and height to the coverage that lands. */
    @Synchronized
    fun table(amount: Float): ShortArray {
        val key = (amount.coerceIn(0f, 1f) * 32f + 0.5f).toInt()
        return tables.getOrPut(key) {
            val k = key / 32f
            val soft = 1.7f
            ShortArray(128 * 256) {
                val c = (it shr 8) / 127f
                val h = 1f - (it and 0xFF) / 255f
                val tooth = ((c * (1f + soft) - h) / soft).coerceIn(0f, 1f)
                // Even fully pressed, the deepest hollows stay a little lighter.
                val full = tooth * (1f - 0.2f * h * h)
                ((c + (full - c) * k) * InkSurface.ONE).toInt().coerceIn(0, InkSurface.ONE).toShort()
            }
        }
    }

    private fun build(): ByteArray {
        val acc = FloatArray(SIZE * SIZE)
        // Grain two or three px across, with finer and coarser unevenness,
        // and a slight lie of the fibres.
        val cells = intArrayOf(512, 256, 128, 40)
        val weight = floatArrayOf(0.45f, 1f, 0.55f, 0.25f)
        val rnd = kotlin.random.Random(41)
        for ((o, n) in cells.withIndex()) {
            val m = if (o == 1) n * 3 / 4 else n
            val grid = FloatArray(n * m) { rnd.nextFloat() - 0.5f }
            for (y in 0 until SIZE) {
                val gy = y * m / SIZE.toFloat()
                val y0 = gy.toInt()
                val fy = (gy - y0).let { it * it * (3 - 2 * it) }
                val a = y0 % m * n
                val b = (y0 + 1) % m * n
                for (x in 0 until SIZE) {
                    val gx = x * n / SIZE.toFloat()
                    val x0 = gx.toInt()
                    val fx = (gx - x0).let { it * it * (3 - 2 * it) }
                    val c0 = x0 % n
                    val c1 = (x0 + 1) % n
                    val top = grid[a + c0] * (1 - fx) + grid[a + c1] * fx
                    val bot = grid[b + c0] * (1 - fx) + grid[b + c1] * fx
                    acc[y * SIZE + x] += (top * (1 - fy) + bot * fy) * weight[o]
                }
            }
        }
        // Ranked, so every height is equally common.
        val sorted = acc.copyOf().also { it.sort() }
        return ByteArray(acc.size) {
            var r = java.util.Arrays.binarySearch(sorted, acc[it])
            if (r < 0) r = -r - 1
            (r.toLong() * 255 / (acc.size - 1)).toInt().toByte()
        }
    }
}
