package com.yume.app.engine

import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.RectF
import com.yume.app.input.InkPath
import com.yume.app.input.InkPoints
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * The heart of the brush engine.
 *
 * Input points are stabilised (assist), smoothed (streamline), converted to
 * pressure/tilt, then stamped along the path at a spacing proportional to the
 * current diameter.
 *
 * With a dense layer the stamp is one textured quad blit straight onto the
 * layer. Sparse layers have no whole-canvas surface, so each dab is rendered
 * once into a small reusable scratch bitmap sized to the dab itself and then
 * blended into the affected tiles with unscaled 1:1 blits. The scratch follows
 * the brush, never the canvas, so painting memory is independent of the
 * document size. See the Stage 2 notes in docs/reference/README.md.
 */
class StrokePainter(private val engine: DrawingEngine) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val tileWritePaint = Paint().apply {
        blendMode = BlendMode.SRC
        isFilterBitmap = false
    }
    private val stampRect = Rect()
    private val dart = RectF()
    private var random: Random = Random(0x5EED5EED)
    private val exactDice = random
    /** For live strokes, whose end may be painted twice: the same throws come again. */
    private val liveDice = Dice()

    private class Dice : Random() {
        var state = 0x5EED5EEDL
        override fun nextBits(bitCount: Int): Int {
            state += -0x61c8864680b583ebL
            var z = state
            z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
            z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
            z = z xor (z ushr 31)
            return ((z ushr 32).toInt() ushr (32 - bitCount)) and (-bitCount shr 31)
        }
    }

    // Smudge machinery: sample the pixels under the previous stamp, mask them to
    // the dab shape, and stamp them at the current position. That drags real
    // texture along the stroke instead of painting a flat colour.
    private val smudgeBuffer = Bitmap.createBitmap(SMUDGE_RES, SMUDGE_RES, Bitmap.Config.ARGB_8888)
    private val smudgeCanvas = Canvas(smudgeBuffer)
    private val smudgeSrcPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val smudgeMaskPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val smudgeDstPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val smudgeSrcRect = Rect()
    private val smudgeDstRect = RectF()
    private val smudgeFullRect = RectF()
    private var lastStampX = 0f
    private var lastStampY = 0f

    // Dab scratch: each dab is rendered here as colour + coverage and then
    // blended into the layer 1:1. Sized to the dab and never to the canvas, so
    // painting memory does not grow with the document, and the exact same
    // scratch geometry is used for the dense and the sparse store, which is what
    // keeps their results identical.
    private var dabScratch: Bitmap? = null
    private var dabScratchCanvas: Canvas? = null
    private val dabScratchPaint = Paint(
        Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG
    )
    private val dabBlendPaint = Paint()
    private val dabSrcRect = Rect()
    private val dabDstRect = Rect()
    private val dabBounds = Rect()
    private val dabBoundsF = RectF()

    /** Scratch holding the smudge source region (dab bbox), never the canvas. */
    private var smudgePatch: Bitmap? = null
    private val smudgePatchRect = Rect()

    // Clone: each dab copies the pixels [cloneDx], [cloneDy] away (from the
    // layer, or from the picture as shown when [cloneComposite]), cut to the
    // dab, at full resolution.
    private var clone = false
    private var cloneDx = 0f
    private var cloneDy = 0f
    private var cloneComposite = false
    private var clonePatch: Bitmap? = null
    private var clonePatchCanvas: Canvas? = null
    private val cloneSrcRect = Rect()
    private val cloneMaskPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { blendMode = BlendMode.DST_IN }
    private val clonePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val cloneMaskRect = RectF()
    /** A dab whose source changes every time: never from the tip cache. */
    private var noTipCache = false

    private var canvas: Canvas? = null
    private var store: TileStore? = null
    private var selectionClip: Path? = null
    private var selectionBounds: RectF? = null
    private var layer: Layer? = null
    private var preset: BrushPreset? = null
    private var dab: Bitmap? = null
    private var clipped = false

    var isActive = false
        private set

    /** Union of everything this stroke has touched, in document space. */
    val dirty = Rect()

    /**
     * Per-tile "before" snapshot for a sparse stroke. Owned by the session once
     * the stroke ends; null on the dense path.
     */
    var tileCapture: TileCapture? = null
        private set

    private var lastX = 0f
    private var lastY = 0f
    private var smoothX = 0f
    private var smoothY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var distanceSinceStamp = 0f
    private var pressure = 1f
    private var tilt = 0f
    private var smudge = false
    private var baseAlpha = 1f

    /**
     * Stroke opacity below 1: the stroke is painted at its flow into shadow
     * tiles (a private copy of the pre-stroke layer), and the layer shows
     * pre-stroke + opacity * (shadow - pre-stroke). However often the stroke
     * crosses itself it never gets more opaque than the opacity, the way a
     * stroke layer at that opacity would look. 1 = off (dabs straight in).
     */
    private var strokeOpacity = 1f

    private class Shadow(val bmp: Bitmap, val canvas: Canvas, val base: IntArray) {
        /** Dual brush: document pixels not shown on the layer yet. */
        val stale = Rect()
    }

    /**
     * Dual brush: the stroke builds up in the shadow tiles, and what shows on
     * the layer is that stroke seen through what the second tip has covered.
     */
    private val dualMask = DualMask()
    private var dual = false
    /** The stamps going through [stampCopies] are the second tip's. */
    private var layingDual = false
    private val dualRect = Rect()

    private val shadows = HashMap<Long, Shadow>()
    private var shadowPx = IntArray(0)
    private var shadowOut: Bitmap? = null
    private val shadowSrcPaint = Paint().apply { blendMode = BlendMode.SRC }
    private val shadowRect = Rect()
    private val shadowSrc = Rect()

    private fun releaseShadows() {
        dualMask.release()
        for (sh in shadows.values) sh.bmp.recycle()
        shadows.clear()
    }

    /** The shadow tile ([tx], [ty]) of the stroke, made from the pre-stroke pixels. */
    private fun shadowAt(tx: Int, ty: Int, t: Int): Shadow {
        val k = (tx.toLong() shl 32) or (ty.toLong() and 0xFFFFFFFFL)
        shadows[k]?.let { return it }
        val bmp = AllocTracker.bitmap("stroke.shadow", t, t)
        val c = Canvas(bmp)
        val st = store
        if (st != null) {
            tileCapture?.capture(tx, ty)
            val before = tileCapture?.beforeAt(tx, ty)
            // Its own size: the tiles at the canvas's right and bottom edges are
            // smaller, and stretched to a full one they moved the paint in them.
            if (before == null) c.drawColor(st.defaultPixel, BlendMode.SRC)
            else c.drawBitmap(before, null, Rect(0, 0, before.width, before.height), shadowSrcPaint)
        } else {
            val src = Rect(tx * t, ty * t, min(engine.width, tx * t + t), min(engine.height, ty * t + t))
            c.drawBitmap(engine.strokeBase, src, Rect(0, 0, src.width(), src.height()), shadowSrcPaint)
        }
        val base = IntArray(t * t)
        bmp.getPixels(base, 0, t, 0, 0, t, t)
        return Shadow(bmp, c, base).also { shadows[k] = it }
    }

    /**
     * Stamps the prepared dab (scratch + [dabBlendPaint] over [px]) into the
     * shadow tiles and shows pre-stroke + opacity * change on the layer.
     */
    private fun stampBuffered(scratch: Bitmap, px: Rect) {
        val st = store
        val t = st?.tileSize ?: 256
        val sel = selectionClip
        val o256 = (strokeOpacity * 256f).toInt().coerceIn(0, 256)
        val ty1 = (px.bottom - 1) / t
        val tx1 = (px.right - 1) / t
        for (ty in px.top / t..ty1) {
            for (tx in px.left / t..tx1) {
                val sh = shadowAt(tx, ty, t)
                val ox = tx * t
                val oy = ty * t
                val sc = sh.canvas
                val s0 = sc.save()
                sc.translate(-ox.toFloat(), -oy.toFloat())
                if (sel != null) sc.clipPath(sel)
                sc.drawBitmap(scratch, dabSrcRect, dabDstRect, dabBlendPaint)
                sc.restoreToCount(s0)
                val r = shadowRect
                r.set(max(px.left, ox), max(px.top, oy), min(px.right, ox + t), min(px.bottom, oy + t))
                if (!r.intersect(0, 0, engine.width, engine.height)) continue
                // A dual brush shows its stroke once per input step: the
                // second tip changes it as well.
                if (dual) sh.stale.union(r) else showShadow(sh, tx, ty, t, r, o256)
            }
        }
    }

    /** Dual brush: brings the layer up to date with the stroke and the second tip. */
    private fun flushDual() {
        if (!dual) return
        val t = store?.tileSize ?: 256
        val o256 = (strokeOpacity * 256f).toInt().coerceIn(0, 256)
        for ((k, sh) in shadows) {
            if (sh.stale.isEmpty) continue
            val tx = (k shr 32).toInt()
            val ty = k.toInt()
            if (sh.stale.intersect(tx * t, ty * t, tx * t + t, ty * t + t) && sh.stale.intersect(0, 0, engine.width, engine.height)) {
                showShadow(sh, tx, ty, t, sh.stale, o256)
            }
            sh.stale.setEmpty()
        }
    }

    /** One stamp of the second tip: more (or less) of the stroke shows there. */
    private fun layDual(x: Float, y: Float, size: Float, angle: Float) {
        dualMask.stamp(x, y, size, angle, dualRect)
        if (!dualRect.intersect(0, 0, engine.width, engine.height)) return
        val t = store?.tileSize ?: 256
        for (ty in dualRect.top / t..(dualRect.bottom - 1) / t) {
            for (tx in dualRect.left / t..(dualRect.right - 1) / t) {
                shadows[(tx.toLong() shl 32) or (ty.toLong() and 0xFFFFFFFFL)]?.stale?.union(dualRect)
            }
        }
        engine.markDirty(dualRect)
        if (dirty.isEmpty) dirty.set(dualRect) else dirty.union(dualRect)
    }

    /** Shows [r] (document px, inside shadow tile [tx], [ty]) of the stroke on the layer. */
    private fun showShadow(sh: Shadow, tx: Int, ty: Int, t: Int, r: Rect, o256: Int) {
        val st = store
        val ox = tx * t
        val oy = ty * t
        val w = r.width()
        val h = r.height()
        if (shadowPx.size < w * h) shadowPx = IntArray(w * h)
        val a = shadowPx
        sh.bmp.getPixels(a, 0, w, r.left - ox, r.top - oy, w, h)
        val base = sh.base
        // The second tip's tiles are 256 px, as the layer's are.
        val keep = dualMask.keep
        val mask = if (dual) dualMask.read(r.left, r.top, w, h) else null
        var i = 0
        for (yy in 0 until h) {
            var bi = (r.top - oy + yy) * t + (r.left - ox)
            for (xx in 0 until w) {
                val sv = a[i]
                val bv = base[bi++]
                a[i] = if (sv == bv) bv
                else if (dual) lerpPremul(bv, sv, o256 * keep[if (mask == null) 0 else mask[i] ushr 24] shr 8)
                else lerpPremul(bv, sv, o256)
                i++
            }
        }
        var out = shadowOut
        if (out == null || out.isRecycled || out.width < w || out.height < h) {
            val nw = max(w, out?.width ?: 0)
            val nh = max(h, out?.height ?: 0)
            out?.recycle()
            out = Bitmap.createBitmap(nw, nh, Bitmap.Config.ARGB_8888)
            shadowOut = out
        }
        val ob = out!!
        ob.setPixels(a, 0, w, 0, 0, w, h)
        shadowSrc.set(0, 0, w, h)
        if (st == null) {
            canvas?.drawBitmap(ob, shadowSrc, r, shadowSrcPaint)
        } else {
            tileCapture?.capture(tx, ty)
            st.editTile(tx, ty) { tc -> tc.drawBitmap(ob, shadowSrc, r, shadowSrcPaint) }
        }
    }

    /** b + o * (s - b) on premultiplied colour; [b], [s] and the result unpremultiplied ARGB. */
    private fun lerpPremul(b: Int, s: Int, o256: Int): Int {
        val ba = b ushr 24
        val sa = s ushr 24
        val a = ba + (((sa - ba) * o256) shr 8)
        if (a <= 0) return 0
        val bR = ((b shr 16) and 0xFF) * ba
        val bG = ((b shr 8) and 0xFF) * ba
        val bB = (b and 0xFF) * ba
        val r = bR + (((((s shr 16) and 0xFF) * sa) - bR) * o256 shr 8)
        val g = bG + (((((s shr 8) and 0xFF) * sa) - bG) * o256 shr 8)
        val bl = bB + ((((s and 0xFF) * sa) - bB) * o256 shr 8)
        val half = a / 2
        return (a shl 24) or
            (((r + half) / a).coerceIn(0, 255) shl 16) or
            (((g + half) / a).coerceIn(0, 255) shl 8) or
            ((bl + half) / a).coerceIn(0, 255)
    }

    /** Distance travelled in this stroke, drives the taper-in. */
    private var travel = 0f

    // Natural strokes (presets with lift taper or variety; never pens).
    /** A stroke whose tip follows the direction waits until it has one. */
    private var startPending = false
    /** Pen speed in px per input sample, smoothed: how hard the lift flicks. */
    private var moveSpeed = 0f
    private var waitsForDirection = false
    /** This stroke's tip is mirrored (variety). */
    private var strokeFlip = false
    /** This stroke's tip angle offset in degrees (variety). */
    private var strokeAngle = 0f
    /** This stroke's own copy of the tip (variety), reused by the next stroke. */
    private var strokeDab: Bitmap? = null
    /** The same tip before the hair load: what the mixer uses for reach. */
    private var strokeDabRaw: Bitmap? = null
    // Hair load across the tip, which drifts as the stroke goes (variety).
    private var tipPx = IntArray(0)
    private var tipOut = IntArray(0)
    private var tipBin = IntArray(0)
    private val tipProfile = FloatArray(TIP_BINS)
    private var tipSeed = 0
    private var tipBands = 12f
    private var tipDeep = 0f
    private var tipEvolving = false
    /** Distance along this stroke, and where the tip was last refreshed. */
    private var strokeTravel = 0f
    private var tipTravel = 0f

    /** The brush's pressure curve (null = linear). */
    private var curve: PressureCurve? = null
    /** Pen speed (document px per input sample, smoothed) for velocity dynamics. */
    private var speed = 0f
    private var velocityOn = false
    /** Per-dab colour jitter: last colour and its filter, reused while equal. */
    private var jitterFilterColor = 0
    private var jitterFilter: android.graphics.ColorFilter? = null

    // Wet bleed scratch: the patch under the brush, its pixels and the mask.
    private var bleedPatch: Bitmap? = null
    private var bleedMask: Bitmap? = null
    private var bleedMaskCanvas: Canvas? = null
    private var bleedPx = IntArray(0)
    private var bleedM = IntArray(0)
    private val bleedRect = Rect()
    private val bleedDst = RectF()
    private val bleedMaskPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private fun mapPressure(p: Float): Float {
        val c = curve ?: return p
        return c.map(p).coerceIn(0.02f, 1f)
    }

    /** Input stabiliser strength (0..1) shared by all brushes. */
    private var assist = 0f
    private val assistXs = FloatArray(24)
    private val assistYs = FloatArray(24)
    private val assistPs = FloatArray(24)

    /** The pen's own (mapped) pressure at the latest sample, unsmoothed. */
    private var rawPressure = 1f
    private var assistCount = 0
    private var assistHead = 0

    fun begin(
        target: Layer,
        brush: BrushPreset,
        color: Int,
        x: Float,
        y: Float,
        initialPressure: Float,
        initialTilt: Float,
        captureBase: Boolean = true,
        assistStrength: Float = 0f,
        startTaper: Boolean = true,
        /** Clone: the source's offset from the brush (dx, dy), or null to paint. */
        cloneOffset: FloatArray? = null,
        cloneFromComposite: Boolean = false,
        /** Live painting: the pen's own samples follow in [sample]. */
        pen: PenStart? = null
    ) {
        dropLive()
        layer = target
        preset = brush
        random = if (pen != null) liveDice else exactDice
        clone = cloneOffset != null
        cloneDx = cloneOffset?.get(0) ?: 0f
        cloneDy = cloneOffset?.get(1) ?: 0f
        cloneComposite = cloneFromComposite
        smudge = brush.category == BrushCategory.Smudge && !clone
        dab = BrushDab.dab(brush)
        curve = PressureCurve.of(brush.pressureCurve)
        velocityOn = brush.velocitySize != 0f || brush.velocityOpacity != 0f
        speed = 0f
        jitterFilter = null
        // Per-stroke colour jitter: the whole stroke takes one varied colour.
        val strokeColor = if (brush.category == BrushCategory.Brush &&
            (brush.strokeHueJitter > 0f || brush.strokeSatJitter > 0f || brush.strokeLumJitter > 0f)
        ) {
            jitterColor(color, brush.strokeHueJitter, brush.strokeSatJitter, brush.strokeLumJitter)
        } else {
            color
        }.let { c ->
            // Variety: paint is never mixed twice the same, a hair of colour.
            val v = if (brush.penLike) 0f else brush.variety
            if (v > 0f && brush.category == BrushCategory.Brush) {
                jitterColor(c, 0.012f * v, 0.05f * v, 0.04f * v)
            } else c
        }
        val v = if (brush.penLike) 0f else brush.variety
        if (v > 0f) {
            strokeFlip = random.nextBoolean()
            strokeAngle = (random.nextFloat() - 0.5f) * 2f * 9f * v
        } else {
            strokeFlip = false
            strokeAngle = 0f
        }
        moveSpeed = 0f
        tipEvolving = false
        body = BrushBody.of(brush)
        touchAll()
        lifting = false
        closeLen = 0f
        strokeTravel = 0f
        tipTravel = 0f
        if (v > 0f) dab?.let { base -> varyTip(base, brush, v)?.let { dab = it } }
        clearTipCache()
        dirty.setEmpty()
        assist = assistStrength.coerceIn(0f, 1f)
        assistCount = 0
        assistHead = 0

        paint.reset()
        paint.isAntiAlias = true
        paint.isFilterBitmap = true
        paint.isDither = true
        // Painting a mask subtracts coverage (hides); the eraser puts coverage
        // back (reveals). That matches "paint to hide" expectations.
        val maskMode = target.editMask && target.hasMask
        paint.blendMode = when {
            maskMode && brush.category == BrushCategory.Eraser -> BlendMode.SRC_OVER
            maskMode -> BlendMode.DST_OUT
            brush.category == BrushCategory.Eraser -> BlendMode.DST_OUT
            target.alphaLock -> BlendMode.SRC_ATOP
            brush.category == BrushCategory.Brush -> BrushPreset.blendMode(brush.blend)
            else -> BlendMode.SRC_OVER
        }
        paint.colorFilter = when {
            maskMode && brush.category == BrushCategory.Eraser ->
                PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
            maskMode -> null
            brush.category == BrushCategory.Brush -> PorterDuffColorFilter(strokeColor, PorterDuff.Mode.SRC_IN)
            else -> null
        }

        // Opacity caps the whole stroke (see [strokeOpacity]); the flow is
        // what each dab lays down. Smudge and wet-bleed brushes keep the old
        // per-dab meaning: they move paint that is already there.
        releaseShadows()
        strokeOpacity = if (!smudge && !brush.bleeds && !brush.realPaint && brush.opacity < 0.995f &&
            (brush.category == BrushCategory.Brush || brush.category == BrushCategory.Eraser)
        ) brush.opacity.coerceIn(0.01f, 1f) else 1f
        baseAlpha = if (strokeOpacity < 1f) brush.flow.coerceIn(0.02f, 1f)
        else (brush.opacity * brush.flow).coerceIn(0.02f, 1f)
        brushColor = strokeColor
        mixColor = strokeColor
        mixFilter = null
        travelAngle = 0f
        mixOn = brush.realPaint && !clone && !maskMode &&
            ((brush.category == BrushCategory.Brush && brush.sprayCount <= 1) || smudge)
        if (mixOn) setupMixer(brush, strokeColor)
        val second = if (clone) null else brush.activeDual
        dual = second != null
        if (second != null) dualMask.begin(second)
        surface.begin(surfaceTarget)
        val tip = if (inkAllowed) inkTip(brush, maskMode) else null
        inkOn = tip != null
        if (tip != null) {
            tip.flip = strokeFlip
            baseAlpha = brush.flow.coerceIn(0.02f, 1f)
        }

        val useSparse = target.paintStore.isSparse
        if (useSparse) {
            val existing = tileCapture
            if (captureBase || existing == null || existing.store !== target.paintStore) {
                existing?.release()
                tileCapture = TileCapture(target.paintStore)
            }
            store = target.paintStore
            // The dab is rendered into the scratch with a neutral blend and then
            // composited with the real one, so the scratch only has to hold the
            // dab's colour and coverage.
            selectionClip = engine.selectionClip
            selectionBounds = selectionClip?.let { p ->
                RectF().also { p.computeBounds(it, true) }
            }
            canvas = null
            clipped = false
        } else {
            tileCapture?.release()
            tileCapture = null
            store = null
            selectionClip = null
            selectionBounds = null
            paint.isFilterBitmap = true
            smudgeDstPaint.isFilterBitmap = true
            val c = target.paintStore.writeCanvas()
            val selPath = engine.selectionClip
            if (selPath != null) {
                c.save()
                c.clipPath(selPath)
                clipped = true
            } else {
                clipped = false
            }
            canvas = c
            engine.captureStrokeBase(target, captureBase)
        }
        if (tip != null) {
            ink.begin(
                InkSurface.Look(
                    tip,
                    when {
                        maskMode && brush.category == BrushCategory.Eraser -> InkSurface.Mode.Paint
                        maskMode || brush.category == BrushCategory.Eraser -> InkSurface.Mode.Erase
                        target.alphaLock -> InkSurface.Mode.PaintInside
                        else -> InkSurface.Mode.Paint
                    },
                    if (maskMode) Color.WHITE else strokeColor,
                    brush.opacity.coerceIn(0.01f, 1f),
                    InkTips.paper(brush),
                    InkTips.wash(brush)
                ),
                store, tileCapture, canvas, selectionClip
            )
        }

        lastX = x
        lastY = y
        smoothX = x
        smoothY = y
        lastRawX = x
        lastRawY = y
        lastStampX = x
        lastStampY = y
        distanceSinceStamp = 0f
        // A drawn shape starts at full size: no taper where its ends meet.
        travel = if (startTaper) 0f else 1e9f
        pressure = mapPressure(initialPressure.coerceIn(0.02f, 1f))
        rawPressure = pressure
        tilt = initialTilt.coerceIn(0f, 1f)
        isActive = true
        if (pen != null) {
            pathOn = true
            pathScale = pen.scale.coerceIn(0.001f, 1000f)
            pathP = initialPressure.coerceIn(0f, 1f)
            orientation = pen.orientation
            path.begin(
                x * pathScale, y * pathScale, pathP, tilt, orientation, pen.timeNs,
                pen.tremor, assist, brush.smoothing
            )
            // Scattered dabs would jump about if the live end were redrawn.
            steady = inkOn && brush.jitter <= 0.05f && brush.sprayCount <= 1 && brush.rotationMode != 3 &&
                brush.sizeJitter <= 0f && brush.opacityJitter <= 0f && brush.angleJitter <= 0f
            tailStale = false
            tailAhead = 0f
            sampledAt = System.nanoTime()
            restPoints = 0
            peakP = pathP
            landedX = x
            landedY = y
            resting = true
            spread = pressure
            tipAngle = 0f
            val shaped = brush.shapeId.isNotEmpty() && !brush.shapeId.startsWith("yume-")
            swingsHalf = !shaped
        }

        // A tip that turns with the stroke has no direction yet: stamped now it
        // would point anywhere, and the first jittery millimetres would fan
        // it about into a scatter of dabs. It is laid once the pen has moved.
        startPending = brush.rotationMode == 1 && !brush.penLike &&
            (brush.taperOut > 0f || brush.variety > 0f)
        // A live stroke waits to see whether it is a line, which starts thin,
        // or a dot (shown meanwhile by [layTail]).
        waitsForDirection = startPending
        if (pathOn && startTaper && brush.spacing < 0.5f && brush.sprayCount <= 1) startPending = true
        if (!startPending) stampAt(x, y, sizeFor(pressure, tilt), alphaFor(pressure, tilt))
        surface.flush()
        flushDual()
        if (inkOn) ink.flush()
        marks = 0
        if (pathOn && inkOn && body.closes > 0f && startTaper) mark()
    }

    // --------------------------------------------------------- live strokes

    /** How a live stroke starts; see [sample]. */
    class PenStart(
        /** Screen px per document px: smoothing is judged on the screen. */
        val scale: Float,
        val timeNs: Long,
        /** Motion filtering, 0..1. */
        val tremor: Float,
        val orientation: Float
    )

    /** Live painting: plain brushes are painted as coverage ([InkSurface]). */
    @Volatile var inkAllowed = false

    /** The stroke is painted from the pen's own samples ([sample], not [move]). */
    var pathOn = false
        private set

    /** The stroke is painted as coverage: it keeps up with the pen by itself. */
    @Volatile var inkOn = false
        private set

    private val path = InkPath()
    private var pathScale = 1f
    /** The pen's pressure (before the brush's curve) where the painted line ends. */
    private var pathP = 1f
    private val points = InkPoints()
    private var pointsLaid = 0
    private val tailPoints = InkPoints()
    private val ink = InkSurface(engine)
    private var steady = false
    private var tailStale = false
    private var tailAhead = 0f
    private var sampledAt = 0L
    private var speedNow = 0f
    /** The pen is still where it landed (a hand never holds it quite still)... */
    private var resting = false
    private var landedX = 0f
    private var landedY = 0f
    /** ...for this many points of the line, and this is the hardest it pressed. */
    private var restPoints = 0
    private var peakP = 0f
    private var tailing = false

    // ------------------------------------------------- how the tip behaves

    private var body = BrushBody.of(BrushPreset("", "", BrushCategory.Brush))
    /** Pressure as the hairs show it: they spread at once, and draw together slowly. */
    private var spread = 1f
    /** Which way a flat tip points. It swings round behind the hand. */
    private var tipAngle = 0f
    /** Turned half round the tip looks the same, so it never swings further than it has to. */
    private var swingsHalf = true

    /** Everything about the painted line that changes from dab to dab. */
    private class Place {
        val f = FloatArray(19)
        var startPending = false
        var resting = false
        var restPoints = 0
        var dice = 0L
        /** The pen points laid since. */
        val held = InkPoints()
    }

    private val tailPlace = Place()
    // The last two places the line can be taken back to, to close it as the pen lifts.
    private var newMark = Place()
    private var oldMark = Place()
    private var marks = 0
    private val again = InkPoints()

    private fun keep(p: Place) {
        val f = p.f
        f[0] = lastX; f[1] = lastY; f[2] = distanceSinceStamp
        f[3] = pressure; f[4] = rawPressure; f[5] = pathP; f[6] = tilt; f[7] = orientation
        f[8] = travel; f[9] = strokeTravel; f[10] = travelAngle; f[11] = speed
        f[12] = lastStampSize; f[13] = lastStampAlpha; f[14] = lastStampX; f[15] = lastStampY
        f[16] = peakP; f[17] = spread; f[18] = tipAngle
        p.startPending = startPending
        p.resting = resting
        p.restPoints = restPoints
        p.dice = liveDice.state
    }

    private fun goBack(p: Place) {
        val f = p.f
        lastX = f[0]; lastY = f[1]; distanceSinceStamp = f[2]
        pressure = f[3]; rawPressure = f[4]; pathP = f[5]; tilt = f[6]; orientation = f[7]
        travel = f[8]; strokeTravel = f[9]; travelAngle = f[10]; speed = f[11]
        lastStampSize = f[12]; lastStampAlpha = f[13]; lastStampX = f[14]; lastStampY = f[15]
        peakP = f[16]; spread = f[17]; tipAngle = f[18]
        startPending = p.startPending
        resting = p.resting
        restPoints = p.restPoints
        liveDice.state = p.dice
    }

    /** From here the line can be painted again; the place before this one is kept too. */
    private fun mark() {
        val o = oldMark
        oldMark = newMark
        newMark = o
        keep(newMark)
        newMark.held.clear()
        marks = min(2, marks + 1)
        ink.mark()
    }

    /** The longest stretch at the end that may be painted again, document px. */
    private fun closeReach(width: Float): Float = min(width * body.closing(1f), CLOSE_MAX / pathScale)

    // The end of a stroke that is being closed: how long the closing stretch
    // is (0 = not closing), what is left of the line, and the width it began with.
    private var closeLen = 0f
    private var closeLeft = 0f
    private var closeAfter = 0f
    private var closeQuick = 0f
    private var closeSize = 0f
    private var closeTo = 1f

    /** The share of its width the closing tip still has. */
    private fun closing(): Float = closeTo + (1f - closeTo) * BrushBody.close(closeLeft / closeLen, closeQuick)

    /**
     * The last of the line, with the tip closing toward the end. A pen leaves
     * the glass in a few milliseconds, at almost full pressure; the point a
     * brush draws out as it is lifted has to be put into the line already
     * painted, so its end is taken back and painted again.
     */
    private fun layClosing(quick: Float) {
        var rest = 0f
        var px = lastX
        var py = lastY
        for (i in pointsLaid until points.size) {
            val x = points.x(i) / pathScale
            val y = points.y(i) / pathScale
            rest += hypot(x - px, y - py)
            px = x
            py = y
        }
        val width = max(lastStampSize, max(newMark.f[12], if (marks > 1) oldMark.f[12] else 0f))
        val len = min(
            min(width * body.closing(quick), CLOSE_MAX / pathScale),
            // A dab of a stroke opens and closes: a leaf, not half of one.
            (strokeTravel + rest) * 0.62f
        )
        if (len * pathScale < 1.5f) {
            layPending()
            return
        }
        val toOld = marks > 1 && strokeTravel + rest - newMark.f[9] < len
        val from = (if (toOld) oldMark else newMark).f[9]
        again.clear()
        if (toOld) again.addAll(oldMark.held)
        again.addAll(newMark.held)
        again.addAll(points, pointsLaid)
        points.clear()
        pointsLaid = 0
        ink.rollBack(toOld)
        goBack(if (toOld) oldMark else newMark)
        marks = 0
        var left = 0f
        px = lastX
        py = lastY
        for (i in 0 until again.size) {
            val x = again.x(i) / pathScale
            val y = again.y(i) / pathScale
            left += hypot(x - px, y - py)
            px = x
            py = y
        }
        closeQuick = quick
        closeSize = 0f
        closeTo = 1f
        closeLeft = left
        // (From where it can be painted again, unless that is the very start.)
        closeLen = if (from > 0f) min(len, left) else len
        for (i in 0 until again.size) {
            val x = again.x(i) / pathScale
            val y = again.y(i) / pathScale
            left -= hypot(x - lastX, y - lastY)
            closeAfter = max(0f, left)
            layTo(x, y, again.p(i), again.tilt(i), again.ori(i))
        }
        closeLen = 0f
        again.clear()
    }

    /** The hairs follow the pen's pressure over the next [step] of the line. */
    private fun bend(step: Float) {
        val want = mapPressure(pathP)
        if (body.hair > 0f) {
            val over = max(1f, sizeFor(want, tilt)) * body.hair * (if (want > spread) 0.2f else 0.5f)
            spread += (want - spread) * (1f - kotlin.math.exp(-step / over))
        } else {
            spread = want
        }
        pressure = spread
    }

    /** How far a flat tip still has to turn, in degrees. */
    private fun toSwing(): Float {
        val d = travelAngle - tipAngle
        val turn = if (swingsHalf) 180f else 360f
        return d - turn * kotlin.math.round(d / turn)
    }

    /** A flat tip turns toward the way it is drawn over about half its width. */
    private fun swing(step: Float, size: Float) {
        tipAngle += toSwing() * (1f - kotlin.math.exp(-step / max(1f, size * 0.35f)))
    }

    // Which hairs of a flat tip touch the paper, as it lands and as it lifts.
    private val tipTouch = FloatArray(TIP_BINS) { 1f }
    private var touchesAll = true
    private var lifting = false
    private var mixTouch = FloatArray(0)

    private fun touchAll() {
        if (!touchesAll) tipTouch.fill(1f)
        touchesAll = true
    }

    /**
     * The hairs come down one after the other over the first part of the
     * stroke ([landed], in brush widths) and leave the same way ([gone], 0..1
     * of the way off), the outer ones last and first: the ends of the stroke
     * are as uneven as the hairs are, not the outline of a stamp.
     */
    private fun touchHairs(landed: Float, gone: Float) {
        touchesAll = landed >= LAND_SPAN && gone <= 0f
        if (touchesAll) {
            tipTouch.fill(1f)
            return
        }
        for (b in 0 until TIP_BINS) {
            val u = (b + 0.5f) / TIP_BINS
            val side = kotlin.math.abs(u - 0.5f) * 2f
            if (gone > 0f) {
                val n = 0.55f * streakNoise(tipSeed + 911, u * tipBands * 1.1f) + 0.45f * streakNoise(tipSeed + 517, u * tipBands * 3.1f)
                val leaves = (0.1f + 1.15f * n - 0.3f * side * side).coerceIn(0.04f, 1f)
                tipTouch[b] = ((leaves - gone) / 0.07f + 0.5f).coerceIn(0f, 1f)
            } else {
                val n = 0.55f * streakNoise(tipSeed + 311, u * tipBands * 0.8f) + 0.45f * streakNoise(tipSeed + 133, u * tipBands * 2.3f)
                val lands = LAND_SPAN * (0.72f * n * n + 0.2f * side * side)
                tipTouch[b] = ((landed - lands) / 0.05f + 0.5f).coerceIn(0f, 1f)
            }
        }
    }

    /** Hands the touching hairs to the mixer. */
    private fun mixTouches() {
        if (!mixOn || mixBin.size != mixN * mixN) return
        if (touchesAll) {
            mixer.setTouching(null)
            return
        }
        if (mixTouch.size != mixBin.size) mixTouch = FloatArray(mixBin.size)
        for (i in mixBin.indices) mixTouch[i] = tipTouch[mixBin[i]]
        mixer.setTouching(mixTouch)
    }

    /**
     * The next stamp is a dot, not the start of a line: no taper. */
    private var dotting = false

    /** Part of the line is smoothed but not painted yet. */
    val pending: Boolean get() = pointsLaid < points.size

    private fun dropLive() {
        ink.release()
        inkOn = false
        pathOn = false
        path.stop()
        points.clear()
        pointsLaid = 0
    }

    /**
     * The tip for painting [brush] as coverage, or null when its dabs have to
     * meet the layer one by one (they mix with it, change colour, or blend).
     */
    private fun inkTip(brush: BrushPreset, maskMode: Boolean): InkTip? {
        if (clone || smudge || mixOn || dual || tipEvolving || brush.bleeds) return null
        if (brush.category == BrushCategory.Brush && !maskMode && (
                brush.wetMix > 0.001f || brush.blend != "Normal" ||
                    brush.hueJitter > 0f || brush.satJitter > 0f || brush.lumJitter > 0f)
        ) return null
        return InkTips.of(brush)
    }

    /**
     * One pen sample, as the pen reported it (document px, [tNs] its time or
     * 0). The line it completes is painted by [layPending].
     */
    fun sample(x: Float, y: Float, pressureIn: Float, tiltIn: Float, orientationIn: Float, tNs: Long) {
        if (!isActive || !pathOn) return
        path.add(
            x * pathScale, y * pathScale, pressureIn.coerceIn(0f, 1f), tiltIn.coerceIn(0f, 1f),
            orientationIn, tNs, points
        )
        lastRawX = x
        lastRawY = y
        // The speed settings are in document px per sample of a 240 Hz pen.
        speedNow = path.speed / pathScale / 240f
        moveSpeed = speedNow
        tailStale = true
        sampledAt = System.nanoTime()
    }

    /**
     * Paints the line [sample] has made, until [deadline] (System.nanoTime);
     * returns whether all of it is done.
     */
    fun layPending(deadline: Long = Long.MAX_VALUE): Boolean {
        if (!pending) return true
        if (inkOn) ink.retractTail()
        val brush = preset
        if (brush == null) {
            points.clear()
            pointsLaid = 0
            return true
        }
        // Between looks at the clock: a few dabs of a big brush.
        val piece = max(6f / pathScale, brush.size * max(0.02f, brush.spacing) * 4f)
        while (pointsLaid < points.size) {
            val i = pointsLaid
            val x = points.x(i) / pathScale
            val y = points.y(i) / pathScale
            val d = hypot(x - lastX, y - lastY)
            var moved = false
            if (deadline != Long.MAX_VALUE && d > piece * 1.5f) {
                val f = piece / d
                val fromX = lastX
                val fromY = lastY
                layTo(
                    lastX + (x - lastX) * f, lastY + (y - lastY) * f,
                    pathP + (points.p(i) - pathP) * f, tilt + (points.tilt(i) - tilt) * f,
                    orientation + (points.ori(i) - orientation) * f
                )
                // Too short a piece for a stroke that waits to see where it is
                // going ([layTo] leaves the pen where it was): cut the same
                // again it would never get any further, and everything drawn
                // after it would wait for good. The whole way is laid instead.
                moved = lastX != fromX || lastY != fromY
            }
            if (!moved) {
                layTo(x, y, points.p(i), points.tilt(i), points.ori(i))
                pointsLaid++
                if (marks > 0) {
                    newMark.held.addAll(points, i, 1)
                    if (strokeTravel - newMark.f[9] > closeReach(max(lastStampSize, newMark.f[12]))) mark()
                }
            }
            if (pointsLaid < points.size && System.nanoTime() > deadline) {
                surface.flush()
                flushDual()
                return false
            }
        }
        points.clear()
        pointsLaid = 0
        surface.flush()
        flushDual()
        return true
    }

    /**
     * Dabs on to ([x], [y]). Size, opacity and angle run along with the pen's
     * pressure and tilt from dab to dab, so the line swells and thins evenly.
     */
    private fun layTo(x: Float, y: Float, p: Float, tiltTo: Float, oriTo: Float) {
        val brush = preset ?: return
        val x0 = lastX
        val y0 = lastY
        val dx = x - x0
        val dy = y - y0
        val dist = hypot(dx, dy)
        if (!tailing) {
            if (p > peakP) peakP = p
            // A pen held where it landed: the dot grows as it presses.
            if (resting) {
                val room = max(3f / pathScale, sizeFor(mapPressure(p), tiltTo) * 0.2f)
                if (hypot(x - landedX, y - landedY) > room) resting = false
                else if (!waitsForDirection && ++restPoints > REST_POINTS) {
                    startPending = false
                    dot(p, tiltTo)
                }
            }
        }
        if (startPending && dist < (if (waitsForDirection) max(2f, sizeFor(mapPressure(p), tiltTo) * 0.3f) else 1.2f / pathScale)) return
        val p0 = pathP
        val t0 = tilt
        val o0 = orientation
        if (dist > 0.01f) travelAngle = Math.toDegrees(kotlin.math.atan2(dy, dx).toDouble()).toFloat()
        if (startPending) {
            startPending = false
            tipAngle = travelAngle
            pressure = mapPressure(p)
            spread = pressure
            if (body.row && tipEvolving) evolveTip(sizeFor(pressure, tiltTo), force = true)
            stampAt(x0, y0, sizeFor(pressure, tiltTo), alphaFor(pressure, tiltTo))
        }
        val spacing = when {
            brush.bleeds -> max(0.1f, brush.spacing)
            smudge -> max(0.06f, brush.spacing)
            else -> max(0.02f, brush.spacing)
        }
        var done = 0f
        var guard = 0
        while (guard++ < 8192) {
            if (closeLen > 0f) closeLeft = closeAfter + dist - done
            // As wide as it will be drawn: a narrow tip needs its dabs closer.
            val size = drawn(sizeFor(if (body.hair > 0f) spread else mapPressure(pathP), tilt))
            // Swinging round, the outer hairs go much further than the middle.
            val apart = if (body.row) spacing / (1f + kotlin.math.abs(toSwing()) * 0.035f) else spacing
            val step = max(if (inkOn) min(0.8f, max(0.25f, size * 0.25f)) else 0.8f, size * apart)
            val need = max(0f, step - distanceSinceStamp)
            if (done + need > dist) {
                distanceSinceStamp += dist - done
                break
            }
            done += need
            val f = if (dist > 1e-6f) done / dist else 1f
            distanceSinceStamp = 0f
            travel += step
            strokeTravel += step
            pathP = p0 + (p - p0) * f
            tilt = t0 + (tiltTo - t0) * f
            orientation = o0 + (oriTo - o0) * f
            if (velocityOn) speed += (speedNow - speed) * 0.15f
            bend(step)
            rawPressure = pressure
            val sized = sizeFor(pressure, tilt)
            if (closeLen > 0f) closeLeft = closeAfter + dist - done
            if (body.row) swing(step, sized)
            evolveTip(sized)
            stampAt(x0 + dx * f, y0 + dy * f, sized, alphaFor(pressure, tilt))
        }
        pathP = p
        tilt = tiltTo
        orientation = oriTo
        pressure = if (body.hair > 0f) spread else mapPressure(p)
        rawPressure = pressure
        lastX = x
        lastY = y
    }

    /** A full round dot under a resting pen pressed to [p], where that is bigger than what is there. */
    private fun dot(p: Float, tiltNow: Float) {
        val sized = sizeFor(mapPressure(p), tiltNow)
        if (sized <= liveSize * 1.04f) return
        dotting = true
        val alpha = alphaFor(mapPressure(p), tiltNow)
        if (body.pointed) {
            // Laid on its side, the brush leaves a drop: its point shows
            // where the pen points, up and to the left for a right hand.
            val a = if (tiltNow > 0.08f) orientation else -0.785f
            val ux = kotlin.math.sin(a)
            val uy = -kotlin.math.cos(a)
            for (k in DROP downTo 1) {
                val f = k / DROP.toFloat()
                stampAt(landedX + ux * sized * 0.62f * f, landedY + uy * sized * 0.62f * f, sized * (1f - 0.7f * f * f - 0.08f * f), alpha)
            }
        }
        // As dark as a line is, not as a single touch.
        repeat(if (body.closes > 0f) 3 else 1) { stampAt(landedX, landedY, sized, alpha) }
        dotting = false
    }

    /**
     * Once per frame, after [layPending]: draws the stroke on from where its
     * smoothing has got to up to the pen (and [aheadMs] beyond, where it is
     * heading), and brings the layer up to date. That end is taken back when
     * the next samples show where the pen really went.
     */
    fun present(aheadMs: Float): Boolean {
        if (!isActive || !inkOn) return false
        if (pathOn && steady && !pending) {
            // A pen at rest sends nothing: the guess has to be taken back.
            val ahead = if (System.nanoTime() - sampledAt < STILL_NS) aheadMs else 0f
            if (!tailStale && ahead == tailAhead) return false
            tailStale = false
            tailAhead = ahead
            ink.retractTail()
            layTail(ahead)
        } else if (!tailStale) {
            return false
        } else {
            tailStale = false
        }
        ink.flush()
        return true
    }

    private fun layTail(aheadMs: Float) {
        path.tail(tailPoints, aheadMs)
        if (tailPoints.size == 0) return
        keep(tailPlace)
        // Its own dice: what is drawn ahead must not change what is painted.
        val dice = random
        random = Random(7)
        val slive = liveSize
        tailing = true
        ink.beginTail()
        if (startPending && resting && !waitsForDirection) {
            liveSize = 0f
            dot(peakP, tilt)
        }
        for (i in 0 until tailPoints.size) {
            layTo(
                tailPoints.x(i) / pathScale, tailPoints.y(i) / pathScale,
                tailPoints.p(i), tailPoints.tilt(i), tailPoints.ori(i)
            )
        }
        ink.endTail()
        tailing = false
        liveSize = slive
        random = dice
        goBack(tailPlace)
    }

    fun move(x: Float, y: Float, pressureIn: Float, tiltIn: Float) {
        if (!isActive) return
        val brush = preset ?: return

        if (velocityOn) {
            val d = hypot(x - lastRawX, y - lastRawY)
            speed += (d - speed) * 0.3f
        }
        moveSpeed += (hypot(x - lastRawX, y - lastRawY) - moveSpeed) * 0.35f
        lastRawX = x
        lastRawY = y
        val mapped = mapPressure(pressureIn.coerceIn(0.02f, 1f))
        rawPressure = mapped
        var targetP = mapped

        // 1. Stroke assist: average the last few raw samples. A wide average
        //    removes hand tremor without adding much latency.
        var targetX = x
        var targetY = y
        if (assist > 0.01f) {
            assistXs[assistHead] = x
            assistYs[assistHead] = y
            assistPs[assistHead] = mapped
            assistHead = (assistHead + 1) % assistXs.size
            if (assistCount < assistXs.size) assistCount++

            val wanted = (1 + assist * (assistXs.size - 1)).toInt().coerceAtMost(assistCount)
            var sx = 0f
            var sy = 0f
            var sp = 0f
            var idx = assistHead - 1
            for (i in 0 until wanted) {
                if (idx < 0) idx += assistXs.size
                sx += assistXs[idx]
                sy += assistYs[idx]
                sp += assistPs[idx]
                idx--
            }
            targetX = sx / wanted
            targetY = sy / wanted
            // Pressure averaged over the same samples: it must lag exactly as
            // much as the position, or lifting the pen thins the stroke far
            // behind the point where the pen left.
            targetP = sp / wanted
        }

        // 2. Streamline: chase the (assisted) target.
        val k = 1f - (brush.smoothing.coerceIn(0f, 1f) * 0.88f)
        smoothX += (targetX - smoothX) * max(k, 0.08f)
        smoothY += (targetY - smoothY) * max(k, 0.08f)

        // Pressure follows at the streamline rate when that is slower than its
        // own (0.45), for the same reason.
        pressure += (targetP - pressure) * min(0.45f, max(k, 0.08f))
        tilt += (tiltIn.coerceIn(0f, 1f) - tilt) * 0.3f

        val size = sizeFor(pressure, tilt)
        // Smudge and wet bleed need a coarser stamp interval: each stamp
        // reads and rewrites pixels.
        val spacingFactor = when {
            brush.bleeds -> max(0.1f, brush.spacing)
            smudge -> max(0.06f, brush.spacing)
            else -> max(0.02f, brush.spacing)
        }
        val step = max(0.8f, size * spacingFactor)

        var dx = smoothX - lastX
        var dy = smoothY - lastY
        val dist = hypot(dx, dy)
        if (dist < 0.0005f) return

        val ux = dx / dist
        val uy = dy / dist
        travelAngle = Math.toDegrees(kotlin.math.atan2(uy, ux).toDouble()).toFloat()
        if (startPending) {
            // Wait for a settled direction, then lay the first dab facing it.
            if (dist < max(2f, size * 0.3f)) return
            startPending = false
            stampAt(lastX, lastY, size, alphaFor(pressure, tilt))
        }
        var remaining = dist
        var px = lastX
        var py = lastY
        var guard = 0

        while (distanceSinceStamp + remaining >= step && guard < 4096) {
            val advance = step - distanceSinceStamp
            px += ux * advance
            py += uy * advance
            remaining -= advance
            distanceSinceStamp = 0f
            travel += step
            strokeTravel += step
            val tipT0 = System.nanoTime()
            evolveTip(size)
            mixTipNs += System.nanoTime() - tipT0
            stampAt(px, py, size, alphaFor(pressure, tilt))
            guard++
        }
        surface.flush()
        flushDual()
        if (inkOn) ink.flush()
        distanceSinceStamp += remaining
        lastX = smoothX
        lastY = smoothY
    }

    /** The pen lifted, at [tNs] (its samples' clock) or 0. */
    fun end(tNs: Long = 0L) {
        if (!isActive) return
        var closed = false
        // Assist and streamline both lag behind the input; close the gap so the
        // stroke always reaches the point where the user lifted the pen.
        val brush = preset
        if (pathOn && brush != null) {
            if (inkOn) ink.retractTail()
            // Whether it is a line or a dot shows once all of it is laid.
            layPending()
            // The line runs on to where the pen left; a quick one tapers out,
            // unless the brush has its own way of lifting off.
            liftSpeed = path.liftSpeed(tNs)
            liftP = path.pressure
            closed = marks > 0 && !resting
            val lifts = !closed && (brush.taperOut > 0f && !brush.penLike || !inkOn && body.hair > 0f)
            path.finish(
                points,
                flick = liftSpeed > 0f && !lifts && (brush.pressureSize > 0.05f || brush.pressureOpacity > 0.05f),
                fade = !closed
            )
            if (closed) layClosing(quickness()) else layPending()
        }
        if (brush != null && startPending) {
            // A tap: the pen never moved far enough to have a direction.
            startPending = false
            if (!touchesAll) { touchAll(); mixTouches() }
            if (!pathOn) stampAt(lastX, lastY, sizeFor(pressure, tilt), alphaFor(pressure, tilt))
            else {
                liveSize = 0f
                dot(peakP, tilt)
            }
        } else if (pathOn && resting) {
            // A tap leaves a dot as big as it was pressed.
            dot(peakP, tilt)
        }
        var endX = lastX
        var endY = lastY
        if (brush != null) {
            val dx = lastRawX - lastX
            val dy = lastRawY - lastY
            if (!pathOn && hypot(dx, dy) > 0.75f) {
                endX = lastRawX
                endY = lastRawY
                // The pen is lifting, so the last pressure is near zero: drawn at
                // that size alone the gap became a thin stub or a dot sticking
                // out of the full-width stroke. It narrows from the last stamp
                // instead, so the stroke tapers into the lift point.
                // Down to the pressure the pen really had when it left.
                var endSize = sizeFor(rawPressure, tilt)
                var endAlpha = alphaFor(rawPressure, tilt)
                val fromSize = if (lastStampSize > 0f) lastStampSize else endSize
                val fromAlpha = if (lastStampSize > 0f) lastStampAlpha else endAlpha
                if (brush.taperOut > 0f && !brush.penLike) {
                    // A brush does not come to a point as it lifts: it keeps
                    // most of its width, and the lift fade (liftTail) ends it.
                    endSize = max(endSize, fromSize * 0.85f)
                    endAlpha = max(endAlpha, fromAlpha * 0.8f)
                }
                stampTaper(lastX, lastY, lastRawX, lastRawY, fromSize, endSize, fromAlpha, endAlpha)
            }
            if (pathOn && !inkOn && body.hair > 0f && lastStampSize > 0f) {
                if (!resting) liftOff(brush, endX, endY)
            } else if (brush.taperOut > 0f && !brush.penLike && lastStampSize > 0f && !closed && !(pathOn && resting)) {
                liftTail(brush, endX, endY)
            }
        }
        surface.flush()
        surface.drop()
        flushDual()
        if (inkOn) ink.flush()
        dropLive()
        dual = false
        val c = canvas
        if (c != null && clipped) {
            runCatching { c.restore() }
        }
        canvas = null
        layer = null
        preset = null
        dab = null
        isActive = false
        clipped = false
        store = null
        selectionClip = null
        selectionBounds = null
        releaseShadows()
        clearTipCache()
        strokeOpacity = 1f
        // tileCapture deliberately survives: the session turns it into a patch.
    }

    /**
     * How a brush that paints into the canvas leaves it (live strokes): it
     * moves on the way the hand was going while its tip draws together, or,
     * a flat one, while its hairs come off one after the other.
     */
    private fun liftOff(brush: BrushPreset, x: Float, y: Float) {
        val size0 = lastStampSize
        val alpha0 = lastStampAlpha
        val quick = quickness()
        val row = body.row && tipEvolving
        val lift = if (body.pointed) 1f else if (brush.taperOut > 0f) brush.taperOut.coerceIn(0f, 1f) else 0.8f
        val len = lift * size0 * (if (row) 0.3f + 0.75f * quick else 0.2f + 1.0f * quick)
        if (len < 1.5f) return
        val way = path.heading().let { if (it.isNaN()) travelAngle else it }
        val a = Math.toRadians(way.toDouble())
        val ux = kotlin.math.cos(a).toFloat()
        val uy = kotlin.math.sin(a).toFloat()
        val spacing = max(0.03f, if (brush.bleeds) max(0.1f, brush.spacing) else brush.spacing)
        val narrow = if (row) 0.9f else 1f - (if (body.pointed) 0.95f else 0.75f) * (0.2f + 0.8f * quick)
        // Oils stop where the hairs do; a wash runs dry.
        val thin = if (row) 0.55f else if (body.pointed) 0.8f else if (brush.realPaint) 0.45f else 0.02f
        lifting = true
        var t = max(0.8f, size0 * spacing)
        var guard = 0
        while (t <= len && guard++ < 512) {
            val f = t / len
            val size = size0 * (1f + (narrow - 1f) * (if (row) f * f else f * (0.35f + 0.65f * f)))
            val step = max(0.8f, size * spacing)
            travel += step
            strokeTravel += step
            if (row) {
                swing(step, size)
                touchHairs(1f, f)
                evolveTip(size, force = true)
            }
            stampAt(x + ux * t, y + uy * t, size, alpha0 * (1f + (thin - 1f) * f * f))
            t += step
        }
    }

    /** How quickly the pen was leaving when it lifted (px/s), and how hard it still pressed. */
    private var liftSpeed = 0f
    private var liftP = 0f

    /** The same as 0 (it had stopped) .. 1 (a flick). */
    private fun quickness(): Float {
        val u = ((liftSpeed - 90f) / 1300f).coerceIn(0f, 1f)
        return u * (2f - u)
    }

    /**
     * Lift taper: a brush leaving the canvas keeps moving for a moment while
     * its bristles come off. It does not come to a point: it keeps most of its
     * width while the paint thins away to nothing, a soft feathered end. A
     * flick leaves a longer fade than a stop.
     */
    private fun liftTail(brush: BrushPreset, x: Float, y: Float) {
        val size0 = lastStampSize
        val alpha0 = lastStampAlpha
        val flick = (moveSpeed / max(1f, size0 * 0.06f)).coerceIn(0.4f, 1.4f)
        val len = brush.taperOut.coerceIn(0f, 1f) * size0 * 0.45f * flick
        if (len < 1.5f) return
        val a = Math.toRadians(travelAngle.toDouble())
        val x1 = x + kotlin.math.cos(a).toFloat() * len
        val y1 = y + kotlin.math.sin(a).toFloat() * len
        stampTaper(x, y, x1, y1, size0, size0 * 0.85f, alpha0 * 0.6f, 0.004f)
    }

    /**
     * This stroke's own tip: the shared tip, mirrored at random, and for a tip
     * that turns with the stroke, with its hairs loaded unevenly, a pattern
     * that runs along the stroke as streaks. A real brush never carries paint
     * the same way twice.
     */
    private fun varyTip(base: Bitmap, brush: BrushPreset, v: Float): Bitmap? {
        val shaped = brush.shapeId.isNotEmpty()
        val streaks = brush.rotationMode == 1
        if (!shaped && !streaks) return null
        val w = base.width
        val h = base.height
        val out = strokeDab?.takeIf { !it.isRecycled && it.width == w && it.height == h }
            ?: runCatching { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) }.getOrNull()
                ?.also { strokeDab?.recycle(); strokeDab = it }
            ?: return null
        val c = Canvas(out)
        c.drawColor(0, BlendMode.CLEAR)
        if (strokeFlip && shaped) c.scale(-1f, 1f, w * 0.5f, h * 0.5f)
        c.drawBitmap(base, 0f, 0f, null)
        if (!streaks) return out
        // Streaks run along the travel direction, which in the tip's own frame
        // lies at -(rotation + angle offset); the load varies across it.
        val a = Math.toRadians((-(brush.rotation + strokeAngle)).toDouble())
        val qx = -kotlin.math.sin(a).toFloat()
        val qy = kotlin.math.cos(a).toFloat()
        val nn = w * h
        if (tipPx.size != nn) { tipPx = IntArray(nn); tipOut = IntArray(nn); tipBin = IntArray(nn) }
        out.getPixels(tipPx, 0, w, 0, 0, w, h)
        strokeDabRaw = strokeDabRaw?.takeIf { !it.isRecycled && it.width == w && it.height == h }
            ?: runCatching { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) }.getOrNull()
                ?.also { strokeDabRaw?.recycle() }
        strokeDabRaw?.setPixels(tipPx, 0, w, 0, 0, w, h)
        val cx = w * 0.5f
        val cy = h * 0.5f
        val inv = 1f / max(w, h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val u = ((x - cx) * qx + (y - cy) * qy) * inv // -0.71 .. 0.71
                tipBin[y * w + x] = ((u / 1.42f + 0.5f) * TIP_BINS).toInt().coerceIn(0, TIP_BINS - 1)
            }
        }
        tipSeed = random.nextInt()
        // Lattice points across the tip: hair groups no finer than a few px
        // at the brush's size, or the pattern aliases into a weave.
        tipBands = (brush.size / 4f).coerceIn(6f, 32f) * (0.75f + random.nextFloat() * 0.5f)
        tipDeep = 0.5f * v
        tipEvolving = true
        applyTipPhase(out, 0f)
        return out
    }

    /**
     * Writes the tip's hair load at [phase] (brush widths along the stroke):
     * two thirds of the pattern hold for the whole stroke, one third wanders,
     * so the texture shifts gently as the brush picks up and sheds paint.
     */
    private fun applyTipPhase(out: Bitmap, phase: Float, redraw: Boolean = true) {
        val row = phase * 0.4f
        val r0 = floor(row).toInt()
        val fr = (row - r0).let { it * it * (3f - 2f * it) }
        for (b in 0 until TIP_BINS) {
            val u = (b + 0.5f) / TIP_BINS
            val still = 0.6f * streakNoise(tipSeed, u * tipBands) +
                0.4f * streakNoise(tipSeed + 77, u * tipBands * 2.1f)
            val m0 = streakNoise(tipSeed + 1013 * r0 + 5, u * tipBands * 1.5f)
            val m1 = streakNoise(tipSeed + 1013 * (r0 + 1) + 5, u * tipBands * 1.5f)
            val n = 0.65f * still + 0.35f * (m0 + (m1 - m0) * fr)
            tipProfile[b] = (1f - tipDeep * (1f - n)).coerceIn(0f, 1f)
        }
        // Real paint takes the hair load straight from the profile (hairNow);
        // only brushes that stamp the tip itself need its picture redrawn.
        if (!redraw) return
        val src = tipPx
        val dst = tipOut
        for (i in src.indices) {
            val p = src[i]
            val al = p ushr 24
            dst[i] = if (al == 0) 0 else (((al * tipProfile[tipBin[i]] * tipTouch[tipBin[i]]).toInt()) shl 24) or (p and 0xFFFFFF)
        }
        out.setPixels(dst, 0, out.width, 0, 0, out.width, out.height)
    }

    /** Moves the hair load along once the brush has gone a third of its width. */
    private fun evolveTip(size: Float, force: Boolean = false) {
        if (!tipEvolving) return
        // While the brush comes down, more of its hairs touch with every step.
        val landing = pathOn && body.row && !lifting && (!touchesAll || strokeTravel < size * LAND_SPAN)
        if (landing) touchHairs(strokeTravel / max(1f, size) + 0.03f, 0f)
        else if (!force && strokeTravel - tipTravel < max(4f, size * 0.33f)) return
        tipTravel = strokeTravel
        val out = strokeDab ?: return
        if (out.isRecycled) return
        val stamps = !mixOn || preset?.bleeds == true
        applyTipPhase(out, strokeTravel / max(1f, size), redraw = stamps)
        if (stamps) clearTipCache()
        if (mixOn && mixBin.size == mixN * mixN) mixer.setHair(hairNow())
        if (pathOn) mixTouches()
    }

    /** Smooth 1D value noise in 0..1. */
    private fun streakNoise(seed: Int, t: Float): Float {
        val i = floor(t).toInt()
        val f = t - i
        fun h(k: Int): Float {
            var x = (k * 374761393) xor (seed * 668265263)
            x = (x xor (x ushr 13)) * 1274126177
            return ((x xor (x ushr 16)) and 0xFFFF) / 65535f
        }
        val s = f * f * (3f - 2f * f)
        return h(i) + (h(i + 1) - h(i)) * s
    }

    private fun sizeFor(pressure: Float, tilt: Float): Float {
        val brush = preset ?: return 1f
        val p = 1f - brush.pressureSize.coerceIn(0f, 1f) * (1f - pressure)
        val t = 1f + brush.tiltSize.coerceIn(0f, 1f) * tilt * 2.2f
        // Coverage can thin out to a hair; a stamped tip breaks up below 1.2 px.
        val least = if (inkOn) 0.5f else 1.2f
        if (velocityOn && brush.velocitySize != 0f) {
            val v = (1f + brush.velocitySize * speedFactor(brush)).coerceAtLeast(0.15f)
            return max(least, brush.size * p * t * v)
        }
        return max(least, brush.size * p * t)
    }

    /** 0 (still) .. 1 (fast), relative to the brush size. */
    private fun speedFactor(brush: BrushPreset): Float =
        (speed / max(2f, brush.size * 0.35f)).coerceIn(0f, 1f)

    private fun alphaFor(pressure: Float, tilt: Float): Float {
        val brush = preset ?: return 1f
        val p = 1f - brush.pressureOpacity.coerceIn(0f, 1f) * (1f - pressure)
        val to = brush.tiltOpacity.coerceIn(0f, 1f)
        // Leaning the pen shades lighter (exactly 1 when the brush ignores tilt).
        val t = if (to > 0f) 1f - to * tilt * 0.75f else 1f
        if (velocityOn && brush.velocityOpacity != 0f) {
            val v = (1f + brush.velocityOpacity * speedFactor(brush)).coerceIn(0.05f, 2f)
            return (baseAlpha * p * t * v).coerceIn(0.004f, 1f)
        }
        return (baseAlpha * p * t).coerceIn(0.004f, 1f)
    }

    /**
     * Taper so a stroke starts as a point instead of a full-size blob, which
     * is what a stylus press looks like when the pen lands at full pressure.
     */
    private fun taper(size: Float): Float {
        if (pathOn || inkOn) {
            // The pen presses down before it gets going, which alone would
            // start every line with a ball: it grows over the first stretch.
            // From a dot the pen was held for, it goes on at full width.
            val over = max(4f, size * body.opens)
            if (dotting || (pathOn && restPoints > REST_POINTS) || travel >= over || body.lands >= 1f) return size
            return size * (body.lands + (1f - body.lands) * BrushBody.open(travel / over))
        }
        val full = max(6f, size * 1.1f)
        if (travel >= full) return size
        val f = 0.42f + 0.58f * (travel / full)
        return size * f.coerceIn(0.42f, 1f)
    }

    /** The width a dab is drawn with: [size], narrower where the stroke opens or closes. */
    private fun drawn(size: Float): Float {
        val s = taper(size)
        if (closeLen <= 0f || closeLeft >= closeLen) return s
        if (closeSize <= 0f) {
            closeSize = s
            // Easing off, the pen thins the line itself: only the rest is added.
            val own = (taper(sizeFor(mapPressure(liftP), tilt)) / max(0.01f, s)).coerceIn(0.02f, 1f)
            closeTo = min(1f, body.end(closeQuick) / own)
        }
        return max(0.5f, s * closing())
    }

    /** Pen azimuth in radians, set by the session before each move. */
    @Volatile var orientation = 0f
    /** Direction of travel in degrees (for direction-following stamps). */
    private var travelAngle = 0f
    /** Wet mix: the colour the brush is carrying right now. */
    private var mixColor = 0
    private var mixFilterColor = 0
    private var mixFilter: android.graphics.ColorFilter? = null
    private var brushColor = 0

    /** Where the pen is painting and how big the dab is right now (cursor). */
    @Volatile var liveX = 0f
        private set
    @Volatile var liveY = 0f
        private set
    @Volatile var liveSize = 0f
        private set

    /** A stamp, plus its repeats across the tile's edges in pattern mode. */
    private fun stampWrap(x: Float, y: Float, size: Float, alpha: Float, ang: Float) {
        stampInternal(x, y, size, alpha, ang)
        if (engine.patternMode == 0) return
        val b = engine.patternBasis()
        val r = size * 0.75f + 2f
        val w = engine.width.toFloat()
        val h = engine.height.toFloat()
        for (j in -1..1) for (i in -1..1) {
            if (i == 0 && j == 0) continue
            val ox = x + i * b[0] + j * b[2]
            val oy = y + i * b[1] + j * b[3]
            if (ox + r < 0f || oy + r < 0f || ox - r > w || oy - r > h) continue
            stampInternal(ox, oy, size, alpha, ang)
        }
    }

    private fun stampAt(x: Float, y: Float, size0: Float, alpha0: Float) {
        mixCopy = 0
        lastStampSize = size0
        lastStampAlpha = alpha0
        var size = size0
        var alpha = alpha0
        val brush0 = preset
        if (brush0 != null && brush0.taperIn > 0f && !dotting) {
            // Fade in over the first taperIn brush widths.
            val f = (travel / max(1f, brush0.taperIn * brush0.size)).coerceIn(0f, 1f)
            size *= 0.25f + 0.75f * f
            alpha *= f
        }
        val sized = drawn(size)
        if (closeLen > 0f && closeLeft < closeLen) {
            // A line that is lighter for less pressure pales as it thins.
            alpha *= 1f - (brush0?.pressureOpacity ?: 0f).coerceIn(0f, 1f) * 0.75f * (1f - closing())
        }
        liveX = x
        liveY = y
        liveSize = sized
        if (dual) {
            layingDual = true
            dualMask.advance(x, y, sized, travelAngle, Math.toDegrees(orientation.toDouble()).toFloat()) { dx, dy, ds, da ->
                stampCopies(dx, dy, ds, 1f, da)
            }
            layingDual = false
        }
        val ang = stampAngle()
        stampCopies(x, y, sized, alpha, ang)
        lastStampX = x
        lastStampY = y
    }

    /** One stamp and its symmetry copies. */
    private fun stampCopies(x: Float, y: Float, sized: Float, alpha: Float, ang: Float) {
        stampWrap(x, y, sized, alpha, ang)
        if (engine.symmetryX) {
            stampWrap(engine.symmetryXPos * 2f - x, y, sized, alpha, if (ang == 0f) 0f else 180f - ang)
        }
        if (engine.symmetryY) {
            stampWrap(x, engine.symmetryYPos * 2f - y, sized, alpha, -ang)
        }
        if (engine.symmetryX && engine.symmetryY) {
            stampWrap(
                engine.symmetryXPos * 2f - x,
                engine.symmetryYPos * 2f - y,
                sized,
                alpha,
                if (ang == 0f) 0f else ang + 180f
            )
        }
        val radial = engine.symmetryRadial
        if (radial >= 2) {
            // Copies rotated about the symmetry centre; with mirror on, each
            // segment is also reflected across its own axis.
            val cx = engine.symmetryXPos
            val cy = engine.symmetryYPos
            val dx = x - cx
            val dy = y - cy
            val step = (2.0 * Math.PI / radial)
            for (k in 0 until radial) {
                val a = step * k
                val c = kotlin.math.cos(a).toFloat()
                val s = kotlin.math.sin(a).toFloat()
                val turn = (360f / radial) * k
                if (k > 0) stampWrap(cx + dx * c - dy * s, cy + dx * s + dy * c, sized, alpha, if (ang == 0f) 0f else ang + turn)
                if (engine.symmetryMirror) {
                    // Reflect across the horizontal axis, then rotate.
                    stampWrap(cx + dx * c + dy * s, cy + dx * s - dy * c, sized, alpha, if (ang == 0f) 0f else turn - ang)
                }
            }
        }
    }

    /** Size / alpha of the last stamp of the stroke (0 = none yet). */
    private var lastStampSize = 0f
    private var lastStampAlpha = 0f

    /**
     * Stamps from (x0, y0) to (x1, y1) with size and alpha moving linearly
     * from the first values to the second, spacing following the size.
     */
    private fun stampTaper(
        x0: Float, y0: Float, x1: Float, y1: Float,
        size0: Float, size1: Float, alpha0: Float, alpha1: Float
    ) {
        val brush = preset ?: return
        val dx = x1 - x0
        val dy = y1 - y0
        val dist = hypot(dx, dy)
        if (dist < 0.001f) return
        val ux = dx / dist
        val uy = dy / dist
        val spacing = max(0.02f, brush.spacing)
        var t = max(0.8f, size0 * spacing)
        var guard = 0
        while (t <= dist && guard < 4096) {
            val f = t / dist
            val size = size0 + (size1 - size0) * f
            travel += max(0.8f, size * spacing)
            stampAt(x0 + ux * t, y0 + uy * t, size, alpha0 + (alpha1 - alpha0) * f)
            t += max(0.8f, size * spacing)
            guard++
        }
    }

    private fun stampLine(x0: Float, y0: Float, x1: Float, y1: Float, size: Float, alpha: Float) {
        val brush = preset ?: return
        val step = max(0.8f, size * max(0.02f, brush.spacing))
        val dx = x1 - x0
        val dy = y1 - y0
        val dist = hypot(dx, dy)
        if (dist < 0.001f) return
        val ux = dx / dist
        val uy = dy / dist
        var t = step
        var guard = 0
        while (t <= dist && guard < 4096) {
            travel += step
            stampAt(x0 + ux * t, y0 + uy * t, size, alpha)
            t += step
            guard++
        }
    }

    /** The stamp angle in degrees for the preset's rotation mode (0 = upright). */
    private fun stampAngle(): Float {
        val brush = preset ?: return 0f
        val base = when (brush.rotationMode) {
            1 -> if (pathOn && body.row) tipAngle else travelAngle
            2 -> Math.toDegrees(orientation.toDouble()).toFloat()
            3 -> random.nextFloat() * 360f
            else -> 0f
        }
        return base + brush.rotation + strokeAngle
    }

    /**
     * Wet mix: before a dab, the carried colour takes in some of the layer's
     * colour under the dab and drifts back toward the brush colour, so paint
     * smears into what is already there (oil, watercolour). Reads the layer
     * store, so dense and sparse layers mix identically.
     */
    private fun wetMixAt(x: Float, y: Float, brush: BrushPreset) {
        val target = layer ?: return
        val ix = x.toInt()
        val iy = y.toInt()
        if (ix < 0 || iy < 0 || ix >= engine.width || iy >= engine.height) return
        val under = target.paintStore.getPixel(ix, iy)
        val ua = under ushr 24
        val pick = brush.wetMix.coerceIn(0f, 1f) * 0.35f * (ua / 255f)
        val back = (1f - brush.wetMix.coerceIn(0f, 1f)) * 0.08f + 0.02f
        fun ch(c: Int, sh: Int) = (c shr sh) and 0xFF
        fun mix(sh: Int): Int {
            var v = ch(mixColor, sh).toFloat()
            v += (ch(under, sh) - v) * pick
            v += (ch(brushColor, sh) - v) * back
            return v.toInt().coerceIn(0, 255)
        }
        mixColor = (0xFF shl 24) or (mix(16) shl 16) or (mix(8) shl 8) or mix(0)
        if (mixFilter == null || mixColor != mixFilterColor) {
            mixFilterColor = mixColor
            mixFilter = PorterDuffColorFilter(mixColor, PorterDuff.Mode.SRC_IN)
        }
        paint.colorFilter = mixFilter
    }

    private fun stampInternal(x: Float, y: Float, size: Float, alpha: Float, angle: Float = 0f) {
        if (layingDual) {
            layDual(x, y, size, angle)
            return
        }
        val d = dab ?: return
        val brush = preset ?: return

        var sx = x
        var sy = y
        if (brush.jitter > 0.01f) {
            sx += (random.nextFloat() - 0.5f) * brush.jitter * size * 2f
            sy += (random.nextFloat() - 0.5f) * brush.jitter * size * 2f
        }

        var sz = size
        var al = alpha
        var ang = angle
        // Per-dab dynamics; nothing is drawn from the generator unless used.
        if (brush.sizeJitter > 0f) sz *= 1f - brush.sizeJitter * 0.85f * random.nextFloat()
        if (brush.opacityJitter > 0f) al *= 1f - brush.opacityJitter * random.nextFloat()
        if (brush.angleJitter > 0f) ang += (random.nextFloat() - 0.5f) * 2f * brush.angleJitter

        val half = sz * 0.5f
        if (half < (if (inkOn) 0.1f else 0.3f)) return

        val profile = CompositeProfile.enabled
        val t0 = if (profile) System.nanoTime() else 0L
        var reachExtra = 0f
        if (brush.sprayCount > 1) {
            // Spray: several small particles scattered over the brush disc.
            val pHalf = max(0.5f, half * brush.sprayParticle.coerceIn(0.05f, 1f))
            val spread = half * (1f + brush.jitter)
            for (k in 0 until brush.sprayCount) {
                val a = random.nextFloat() * 6.2831855f
                val r = spread * kotlin.math.sqrt(random.nextFloat())
                dabOnce(d, brush, sx + kotlin.math.cos(a) * r, sy + kotlin.math.sin(a) * r, pHalf, al, ang)
            }
            reachExtra = spread - half + pHalf
        } else {
            dabOnce(d, brush, sx, sy, half, al, ang)
        }
        if (profile) {
            CompositeProfile.paintNanos += System.nanoTime() - t0
            CompositeProfile.paintDabs++
        }

        // A rotated stamp reaches past its square: up to the half-diagonal.
        var reach = if (ang != 0f) half * 1.4143f else half
        reach += reachExtra
        if (brush.bleeds) reach = max(reach, half * (1f + brush.bleedSpread) + 1f)
        stampRect.set(
            (sx - reach).toInt() - 2,
            (sy - reach).toInt() - 2,
            (sx + reach).toInt() + 2,
            (sy + reach).toInt() + 2
        )
        // Coverage reaches the layer, and marks it, once per frame.
        if (!inkOn) engine.markDirty(stampRect)
        if (dirty.isEmpty) dirty.set(stampRect) else dirty.union(stampRect)
    }

    /** One dab: smudge, wet bleed, or paint (with colour jitter and wet mix). */
    private fun dabOnce(d: Bitmap, brush: BrushPreset, sx: Float, sy: Float, half: Float, alpha: Float, angle: Float) {
        if (inkOn) {
            ink.dab(sx, sy, half, alpha, angle)
            return
        }
        val maskEdit = layer?.editMask == true
        if (clone) {
            stampClone(d, sx, sy, half, alpha)
            return
        }
        if (mixOn) {
            stampMix(brush, sx, sy, half, alpha, angle)
            if (brush.bleeds && !maskEdit) {
                // The bleed works on the layer itself.
                surface.flush()
                surface.drop()
                stampBleed(d, brush, sx, sy, half, alpha, if (smudge) brush.bleed else brush.bleed * 0.7f, brush.bleedPaint)
            }
            return
        }
        if (smudge) {
            if (brush.bleeds && !maskEdit) {
                stampBleed(d, brush, sx, sy, half, alpha, brush.bleed, brush.bleedPaint)
            } else {
                stampSmudge(d, brush, sx, sy, half)
            }
            return
        }
        if (brush.wetMix > 0.001f && brush.category == BrushCategory.Brush && !maskEdit) {
            wetMixAt(sx, sy, brush)
        }
        if (brush.category == BrushCategory.Brush && !maskEdit &&
            (brush.hueJitter > 0f || brush.satJitter > 0f || brush.lumJitter > 0f)
        ) {
            val base = if (brush.wetMix > 0.001f) mixColor else brushColor
            val c = jitterColor(base, brush.hueJitter, brush.satJitter, brush.lumJitter)
            if (jitterFilter == null || c != jitterFilterColor) {
                jitterFilterColor = c
                jitterFilter = PorterDuffColorFilter(c, PorterDuff.Mode.SRC_IN)
            }
            paint.colorFilter = jitterFilter
        }
        paint.alpha = (alpha * 255f).toInt().coerceIn(1, 255)
        dabAngle = angle
        drawDab(d, sx - half, sy - half, sx + half, sy + half, paint)
        dabAngle = 0f
        // A wet brush: the paint just laid down bleeds into its surroundings.
        if (brush.bleeds && brush.category == BrushCategory.Brush && !maskEdit) {
            stampBleed(d, brush, sx, sy, half, alpha, brush.bleed * 0.7f, brush.bleedPaint)
        }
    }

    /** [c] with hue / saturation / lightness varied at random by the given amounts. */
    private fun jitterColor(c: Int, h: Float, s: Float, l: Float): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(c, hsv)
        if (h > 0f) hsv[0] = ((hsv[0] + (random.nextFloat() - 0.5f) * 2f * h * 180f) % 360f + 360f) % 360f
        if (s > 0f) hsv[1] = (hsv[1] + (random.nextFloat() - 0.5f) * 2f * s * 0.6f).coerceIn(0f, 1f)
        if (l > 0f) hsv[2] = (hsv[2] + (random.nextFloat() - 0.5f) * 2f * l * 0.5f).coerceIn(0f, 1f)
        return Color.HSVToColor(c ushr 24, hsv)
    }

    /**
     * Wet bleed under one dab ([WetBleed]): reads the pixels around the brush,
     * diffuses them where the (widened) dab covers, and writes them back 1:1.
     */
    private fun stampBleed(
        d: Bitmap, brush: BrushPreset, x: Float, y: Float, half: Float,
        alpha: Float, strength: Float, paintAmount: Float
    ) {
        val target = layer ?: return
        val reach = half * (1f + brush.bleedSpread)
        val rect = bleedRect
        rect.set(
            floor(x - reach).toInt() - 1, floor(y - reach).toInt() - 1,
            ceil(x + reach).toInt() + 1, ceil(y + reach).toInt() + 1
        )
        if (!rect.intersect(0, 0, engine.width, engine.height)) return
        val sel = selectionClip
        val selBounds = selectionBounds
        if (sel != null && selBounds != null) {
            dabBoundsF.set(rect)
            if (!RectF.intersects(selBounds, dabBoundsF)) return
        }
        val w = rect.width()
        val h = rect.height()
        val n = w * h
        val patch = bleedPatch?.takeIf { !it.isRecycled && it.width >= w && it.height >= h }
            ?: Bitmap.createBitmap(max(w, bleedPatch?.width ?: 0), max(h, bleedPatch?.height ?: 0), Bitmap.Config.ARGB_8888)
                .also { bleedPatch?.recycle(); bleedPatch = it }
        val maskBmp = bleedMask?.takeIf { !it.isRecycled && it.width >= w && it.height >= h }
            ?: Bitmap.createBitmap(patch.width, patch.height, Bitmap.Config.ARGB_8888)
                .also { bleedMask?.recycle(); bleedMask = it; bleedMaskCanvas = Canvas(it) }
        val mc = bleedMaskCanvas ?: Canvas(maskBmp).also { bleedMaskCanvas = it }
        if (bleedPx.size < n) {
            bleedPx = IntArray(n)
            bleedM = IntArray(n)
        }
        // The layer under the brush, exactly as stored (both stores alike).
        val sub = if (patch.width == w && patch.height == h) patch
        else Bitmap.createBitmap(patch, 0, 0, w, h)
        val b0 = System.nanoTime()
        target.paintStore.readRectInto(rect, sub)
        sub.getPixels(bleedPx, 0, w, 0, 0, w, h)
        bleedRead += System.nanoTime() - b0
        // The widened dab as the bleed mask, scaled by the stroke's alpha.
        mc.drawColor(0, BlendMode.CLEAR)
        bleedDst.set(x - reach - rect.left, y - reach - rect.top, x + reach - rect.left, y + reach - rect.top)
        bleedMaskPaint.alpha = 255
        mc.drawBitmap(d, null, bleedDst, bleedMaskPaint)
        maskBmp.getPixels(bleedM, 0, w, 0, 0, w, h)
        val k = alpha.coerceIn(0f, 1f) / max(0.02f, (brush.opacity * brush.flow).coerceIn(0.02f, 1f))
        val scale = k.coerceIn(0f, 1f)
        for (i in 0 until n) bleedM[i] = ((bleedM[i] ushr 24) * scale).toInt()
        WetBleed.apply(
            bleedPx, w, h, bleedM, rect.left, rect.top,
            half, strength.coerceIn(0f, 1f),
            brushColor, paintAmount.coerceIn(0f, 1f) * (brush.opacity * brush.flow).coerceIn(0f, 1f),
            target.alphaLock
        )
        val b1 = System.nanoTime()
        sub.setPixels(bleedPx, 0, w, 0, 0, w, h)
        blitReplace(sub, rect)
        bleedWrite += System.nanoTime() - b1
        bleedDabs++
        if (sub !== patch) sub.recycle()
    }

    /** Wet-bleed stage timings (ns) and dab count, read by the harness. */
    var bleedRead = 0L
    var bleedWrite = 0L
    var bleedDabs = 0

    /** Writes [src] (its top-left [rect] size) over [rect] of the layer, 1:1, replacing. */
    private fun blitReplace(src: Bitmap, rect: Rect) {
        dabBlendPaint.reset()
        dabBlendPaint.blendMode = BlendMode.SRC
        dabBlendPaint.isAntiAlias = false
        dabBlendPaint.isFilterBitmap = false
        dabSrcRect.set(0, 0, rect.width(), rect.height())
        dabDstRect.set(rect)
        val st = store
        if (st == null) {
            val c = canvas ?: return
            c.drawBitmap(src, dabSrcRect, dabDstRect, dabBlendPaint)
            return
        }
        val sel = selectionClip
        val tileSize = st.tileSize
        val ty1 = (rect.bottom - 1) / tileSize
        val tx1 = (rect.right - 1) / tileSize
        for (ty in rect.top / tileSize..ty1) {
            for (tx in rect.left / tileSize..tx1) {
                tileCapture?.capture(tx, ty)
                st.editTile(tx, ty) { tc ->
                    if (sel != null) tc.clipPath(sel)
                    tc.drawBitmap(src, dabSrcRect, dabDstRect, dabBlendPaint)
                }
            }
        }
    }

    private fun drawDab(
        source: Bitmap,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        blit: Paint
    ) {
        stampDab(source, left, top, right, bottom, blit)
    }

    /**
     * Stamps one dab, identically for the dense bitmap and for sparse tiles.
     *
     * Two passes. First the dab is resampled into a scratch bitmap sized to the
     * dab's own bounding box with a plain SRC_OVER blend and no colour
     * modulation, so the scratch ends up holding exactly the dab's coverage.
     * Then the scratch is drawn into the layer 1:1 with the *real* paint (the
     * colour filter, the alpha and the blend mode — DST_OUT for the eraser,
     * SRC_ATOP for alpha lock, the mask and clipping rules, the smudge alpha).
     * Colour filter, alpha and blend therefore run in one pipeline, which is the
     * same pipeline as drawing the dab straight onto the layer; the only extra
     * step is that the resampled coverage is rounded to 8 bits once, instead of
     * being modulated first and rounded twice. That keeps the accumulated
     * difference of a soft, hundreds-of-dabs stroke at the 1 LSB level.
     *
     * It also needs no read-back of the layer and no canvas-sized surface: the
     * scratch is bounded by the brush, so a dab's cost does not depend on the
     * document size.
     *
     * The selection clip is applied to the *destination* (the tile canvas or the
     * layer canvas), which keeps the "leave the pixel alone" semantics of a
     * canvas clip.
     */
    /** Angle of the dab being stamped (degrees), read by [stampDab]. */
    private var dabAngle = 0f

    private fun stampDab(
        source: Bitmap,
        left0: Float,
        top0: Float,
        right0: Float,
        bottom0: Float,
        blit: Paint
    ) {
        var left = left0
        var top = top0
        var right = right0
        var bottom = bottom0
        val rot = dabAngle
        // Live painting with a huge round-ish tip: snap the dab to half a
        // pixel and its size to a whole pixel, so neighbouring dabs share a
        // resampled tip from [tipCache] (the resample is most of a big dab's
        // cost). Invisible at this size; off for exact (harness) painting.
        val cacheable = fastDabs && !noTipCache && rot == 0f && (right0 - left0) >= FAST_DAB_MIN
        if (cacheable) {
            val size = kotlin.math.round(right0 - left0)
            left = kotlin.math.round(left0 * 2f) / 2f
            top = kotlin.math.round(top0 * 2f) / 2f
            right = left + size
            bottom = top + size
        }
        // Integer bounding box of the dab plus one pixel of margin: a filtered,
        // antialiased edge can reach past its own rect.
        val px = dabBounds
        if (rot != 0f) {
            // Rotated: the scratch must hold the turned square.
            val cx = (left + right) * 0.5f
            val cy = (top + bottom) * 0.5f
            val r = (right - left) * 0.5f * 1.4143f
            px.set(floor(cx - r).toInt(), floor(cy - r).toInt(), ceil(cx + r).toInt(), ceil(cy + r).toInt())
        } else {
            px.set(
                floor(left).toInt(), floor(top).toInt(),
                ceil(right).toInt(), ceil(bottom).toInt()
            )
        }
        px.inset(-1, -1)
        px.intersect(0, 0, engine.width, engine.height)
        if (px.isEmpty) return

        val sel = selectionClip
        val selBounds = selectionBounds
        if (sel != null && selBounds != null) {
            dabBoundsF.set(px)
            if (!RectF.intersects(selBounds, dabBoundsF)) return
        }

        val w = px.width()
        val h = px.height()
        dart.set(left, top, right, bottom)
        // A cached tip fits only an unclipped dab (its pixels sit at the same
        // place relative to the box).
        val fullW = ceil(right).toInt() - floor(left).toInt() + 2
        val fullH = ceil(bottom).toInt() - floor(top).toInt() + 2
        val tipKey = if (cacheable && w == fullW && h == fullH) {
            TipKey(System.identityHashCode(source), source.generationId, (right - left).toInt(),
                ((left - floor(left)) * 2f).toInt(), ((top - floor(top)) * 2f).toInt(),
                blit.isAntiAlias, blit.isDither)
        } else null
        val cached = tipKey?.let { tipCache[it] }
        if (tipKey != null) { if (cached != null) tipHits++ else tipMisses++ } else if (cacheable) tipSkips++
        if (cached != null) {
            blendDabFrom(cached, px, w, h, blit)
            return
        }
        val scratch = (if (tipKey != null) newTip(w, h) else ensureDabScratch(w, h)) ?: return
        val sc = if (tipKey != null) Canvas(scratch) else (dabScratchCanvas ?: return)

        // 1. Dab colour + coverage, at the dab's real document position.
        val s0 = sc.save()
        sc.clipRect(0, 0, w, h)
        sc.drawColor(0, BlendMode.CLEAR)
        sc.restoreToCount(s0)

        dabScratchPaint.reset()
        dabScratchPaint.isAntiAlias = blit.isAntiAlias
        dabScratchPaint.isFilterBitmap = true
        dabScratchPaint.isDither = blit.isDither
        dabScratchPaint.blendMode = BlendMode.SRC_OVER
        // No colour filter and no alpha here: this pass captures the resampled
        // coverage only. Modulating it here would round the source twice and
        // accumulate a visible bias on a soft stroke.
        val s1 = sc.save()
        sc.translate(-px.left.toFloat(), -px.top.toFloat())
        // Rotation happens only here, in the resample: the blend pass below is
        // the same 1:1 blit for every store.
        if (rot != 0f) sc.rotate(rot, dart.centerX(), dart.centerY())
        sc.drawBitmap(source, null, dart, dabScratchPaint)
        sc.restoreToCount(s1)
        if (tipKey != null) {
            tipCache[tipKey] = scratch
            blendDabFrom(scratch, px, w, h, blit)
            return
        }

        // 2. Modulate and blend with the real paint, 1:1.
        dabBlendPaint.reset()
        dabBlendPaint.blendMode = blit.blendMode
        dabBlendPaint.isAntiAlias = false
        dabBlendPaint.isFilterBitmap = false
        dabBlendPaint.isDither = blit.isDither
        dabBlendPaint.alpha = blit.alpha
        dabBlendPaint.colorFilter = blit.colorFilter
        dabSrcRect.set(0, 0, w, h)
        dabDstRect.set(px)

        if ((strokeOpacity < 1f || dual) && blit === paint) {
            stampBuffered(scratch, px)
            return
        }
        val st = store
        if (st == null) {
            val c = canvas ?: return
            // The layer canvas already carries the selection clip.
            c.drawBitmap(scratch, dabSrcRect, dabDstRect, dabBlendPaint)
            return
        }
        statDabs++
        statWritePx += w.toLong() * h.toLong()
        val tileSize = st.tileSize
        val ty1 = (px.bottom - 1) / tileSize
        val tx1 = (px.right - 1) / tileSize
        for (ty in px.top / tileSize..ty1) {
            for (tx in px.left / tileSize..tx1) {
                statWriteDraws++
                tileCapture?.capture(tx, ty)
                st.editTile(tx, ty) { tc ->
                    if (sel != null) tc.clipPath(sel)
                    tc.drawBitmap(scratch, dabSrcRect, dabDstRect, dabBlendPaint)
                }
            }
        }
    }

    /** Live painting (the render loop): big dabs may reuse a cached resampled tip. */
    @Volatile var fastDabs = false
    @JvmField var tipHits = 0L
    @JvmField var tipMisses = 0L
    @JvmField var tipSkips = 0L

    private data class TipKey(
        val source: Int, val generation: Int, val size: Int,
        val fx: Int, val fy: Int, val aa: Boolean, val dither: Boolean
    )

    /** Recently resampled big tips, least recently used dropped first. */
    private val tipCache = object : java.util.LinkedHashMap<TipKey, Bitmap>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<TipKey, Bitmap>): Boolean {
            if (size > TIP_CACHE_MAX) {
                eldest.value.recycle()
                return true
            }
            return false
        }
    }

    private fun newTip(w: Int, h: Int): Bitmap? =
        runCatching { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) }.getOrNull()

    /** Drops the cached tips (a stroke ended: the next may use another brush). */
    fun clearTipCache() {
        tipCache.values.forEach { it.recycle() }
        tipCache.clear()
    }

    /** Pass 2 from an already resampled tip: exactly the blend [stampDab] does. */
    private fun blendDabFrom(tip: Bitmap, px: Rect, w: Int, h: Int, blit: Paint) {
        val sel = selectionClip
        dabBlendPaint.reset()
        dabBlendPaint.blendMode = blit.blendMode
        dabBlendPaint.isAntiAlias = false
        dabBlendPaint.isFilterBitmap = false
        dabBlendPaint.isDither = blit.isDither
        dabBlendPaint.alpha = blit.alpha
        dabBlendPaint.colorFilter = blit.colorFilter
        dabSrcRect.set(0, 0, w, h)
        dabDstRect.set(px)
        if ((strokeOpacity < 1f || dual) && blit === paint) {
            stampBuffered(tip, px)
            return
        }
        val st = store
        if (st == null) {
            val c = canvas ?: return
            c.drawBitmap(tip, dabSrcRect, dabDstRect, dabBlendPaint)
            return
        }
        val tileSize = st.tileSize
        val ty1 = (px.bottom - 1) / tileSize
        val tx1 = (px.right - 1) / tileSize
        for (ty in px.top / tileSize..ty1) {
            for (tx in px.left / tileSize..tx1) {
                tileCapture?.capture(tx, ty)
                st.editTile(tx, ty) { tc ->
                    if (sel != null) tc.clipPath(sel)
                    tc.drawBitmap(tip, dabSrcRect, dabDstRect, dabBlendPaint)
                }
            }
        }
    }

    /**
     * Grows the dab scratch to hold at least [w] x [h]. One bitmap is reused for
     * the session; its size follows the brush, never the canvas.
     */
    private fun ensureDabScratch(w: Int, h: Int): Bitmap? {
        if (w <= 0 || h <= 0) return null
        val cur = dabScratch
        if (cur != null && !cur.isRecycled && cur.width >= w && cur.height >= h) return cur
        val nw = max(w, cur?.width ?: 0)
        val nh = max(h, cur?.height ?: 0)
        cur?.recycle()
        val bmp = AllocTracker.bitmap("stroke.dab", nw, nh)
        dabScratch = bmp
        dabScratchCanvas = Canvas(bmp)
        return bmp
    }

    /** Grows the smudge source patch to at least [w] x [h]. */
    private fun ensureSmudgePatch(w: Int, h: Int): Bitmap? {
        if (w <= 0 || h <= 0) return null
        val cur = smudgePatch
        if (cur != null && !cur.isRecycled && cur.width >= w && cur.height >= h) return cur
        val nw = max(w, cur?.width ?: 0)
        val nh = max(h, cur?.height ?: 0)
        cur?.recycle()
        val bmp = Bitmap.createBitmap(nw, nh, Bitmap.Config.ARGB_8888)
        smudgePatch = bmp
        return bmp
    }

    /**
     * Warms the dab scratch so the first stroke does not allocate inside the
     * gesture. Its size follows the current brush.
     */
    fun preallocate() {
        val size = ((preset?.size ?: 192f).toInt().coerceIn(32, 512)) + 8
        ensureDabScratch(size, size)
        ensureSmudgePatch(size, size)
    }

    // ------------------------------------------------------------ real paint

    /** True while the stroke paints with [PaintMixer]. */
    private var mixOn = false
    /** Which symmetry / pattern copy the next mixer dab belongs to. */
    private var mixCopy = 0
    private val mixer = PaintMixer()
    private var mixN = 0
    private var mixIn: Bitmap? = null
    private var mixInCanvas: Canvas? = null
    private var mixOutColour: Bitmap? = null
    private var mixOutCover: Bitmap? = null
    private var mixUnder = IntArray(0)
    private var mixColourPx = IntArray(0)
    private var mixCoverPx = IntArray(0)
    private var mixPatch: Bitmap? = null
    private var mixScratchColour: Bitmap? = null
    private var mixScratchCover: Bitmap? = null
    private var mixScratchColourCanvas: Canvas? = null
    private var mixScratchCoverCanvas: Canvas? = null
    private val mixRect = Rect()
    private val mixSrc = Rect()
    private val mixSamplePaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { blendMode = BlendMode.SRC }
    private val mixCoverPaint = Paint().apply { blendMode = BlendMode.DST_OUT }
    private val mixAddPaint = Paint().apply { blendMode = BlendMode.PLUS }
    private val mixLockPaint = Paint().apply { blendMode = BlendMode.SRC_ATOP }

    /** The canvas around the tip, in memory, while a real-paint stroke works on it. */
    private val surface = PaintSurface()
    private val writePaint = Paint().apply { blendMode = BlendMode.SRC }

    private val surfaceTarget = object : PaintSurface.Target {
        // The brush meets the wet paint that was there before the stroke:
        // reading the live layer, its trailing bristles would only pick up
        // what its own leading bristles had just laid, and the stroke would
        // turn into its own colour (or, for a blender, smear its first dab
        // across everything). What it carries along comes from the reservoir.
        override fun readBase(rect: Rect, out: Bitmap) {
            val st = store
            val c = Canvas(out)
            if (st == null) {
                c.drawColor(0, BlendMode.CLEAR)
                c.drawBitmap(engine.strokeBase, rect, Rect(0, 0, rect.width(), rect.height()), writePaint)
                return
            }
            // Tiles the stroke has not touched are still as they were.
            st.readRectInto(rect, out)
            val cap = tileCapture ?: return
            val t = st.tileSize
            c.clipRect(0, 0, rect.width(), rect.height())
            c.translate(-rect.left.toFloat(), -rect.top.toFloat())
            for (ty in rect.top / t..(rect.bottom - 1) / t) {
                for (tx in rect.left / t..(rect.right - 1) / t) {
                    if (!cap.has(tx, ty)) continue
                    val before = cap.beforeAt(tx, ty)
                    if (before != null) {
                        c.drawBitmap(before, (tx * t).toFloat(), (ty * t).toFloat(), writePaint)
                    } else {
                        val k = c.save()
                        c.clipRect(tx * t, ty * t, tx * t + t, ty * t + t)
                        c.drawColor(st.defaultPixel, BlendMode.SRC)
                        c.restoreToCount(k)
                    }
                }
            }
        }

        override fun readLive(rect: Rect, out: Bitmap) {
            (store ?: layer?.paintStore ?: return).readRectInto(rect, out)
        }

        override fun write(rect: Rect, src: Bitmap, from: Rect) {
            val st = store
            if (st == null) {
                canvas?.drawBitmap(src, from, rect, writePaint)
                return
            }
            val sel = selectionClip
            val ts = st.tileSize
            for (ty in rect.top / ts..(rect.bottom - 1) / ts) {
                for (tx in rect.left / ts..(rect.right - 1) / ts) {
                    tileCapture?.capture(tx, ty)
                    st.editTile(tx, ty) { tc ->
                        if (sel != null) tc.clipPath(sel)
                        tc.drawBitmap(src, from, rect, writePaint)
                    }
                }
            }
        }
    }

    private val mixRows = object : PaintMixer.Rows {
        private var win: PaintSurface.Window? = null
        private var x = 0f
        private var y = 0f
        private var half = 1f
        private var angle = 0f
        fun set(w: PaintSurface.Window, x: Float, y: Float, half: Float, angle: Float) {
            win = w; this.x = x; this.y = y; this.half = half; this.angle = angle
        }
        override fun under(v0: Int, v1: Int) {
            surface.sample(win ?: return, x, y, half, angle, mixN, mixer.mask, mixUnder, v0, v1)
        }
        override fun done(v0: Int, v1: Int) = surface.pack(mixN, mixColourPx, mixCoverPx, v0, v1)
    }

    /**
     * Sizes the reservoir from the brush (one texel per pixel up to
     * [MIX_MAX]) and samples the tip's coverage at that size once.
     */
    /** A tip's alpha resampled to [n] x [n] (the current tip by default). */
    private fun tipAlpha(n: Int, from: Bitmap? = dab): IntArray? {
        val d = from ?: return null
        val tip = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
        Canvas(tip).drawBitmap(d, null, RectF(0f, 0f, n.toFloat(), n.toFloat()),
            Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        val px = IntArray(n * n)
        tip.getPixels(px, 0, n, 0, 0, n, n)
        tip.recycle()
        for (i in px.indices) px[i] = px[i] ushr 24
        return px
    }

    private fun setupMixer(brush: BrushPreset, colour: Int) {
        val n = ceil(brush.size).toInt().coerceIn(12, MIX_MAX)
        if (n != mixN || mixIn?.isRecycled != false) {
            mixIn?.recycle(); mixOutColour?.recycle(); mixOutCover?.recycle()
            mixIn = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
            mixInCanvas = Canvas(mixIn!!)
            mixOutColour = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
            mixOutCover = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
            mixUnder = IntArray(n * n)
            mixColourPx = IntArray(n * n)
            mixCoverPx = IntArray(n * n)
            mixN = n
        }
        // With a hair-load pattern the mixer takes the clean tip for reach and
        // the pattern separately as paint thickness.
        val raw = strokeDabRaw?.takeIf { tipEvolving && !it.isRecycled }
        val px = tipAlpha(n, raw ?: dab) ?: return
        mixer.begin(
            n, px, brush.size,
            wetMix = brush.wetMix, drag = brush.drag, dryout = brush.dryout,
            bristles = brush.bristles, pigment = brush.pigment,
            blender = smudge, seed = random.nextInt(), spacing = brush.spacing,
            variety = if (brush.penLike) 0f else brush.variety,
            roughEdges = if (brush.penLike || smudge) 0f else brush.roughEdges
        )
        mixer.setColour(colour)
        if (raw != null) {
            setupHairBins(n)
            mixer.setHair(hairNow())
        }
    }

    /** Which hair of [tipProfile] each mixer texel belongs to, for this stroke. */
    private var mixBin = IntArray(0)
    private var mixHair = FloatArray(0)

    private fun setupHairBins(n: Int) {
        val w = strokeDab?.width ?: return
        val h = strokeDab?.height ?: w
        if (mixBin.size != n * n) { mixBin = IntArray(n * n); mixHair = FloatArray(n * n) }
        for (y in 0 until n) {
            val sy = ((y + 0.5f) * h / n).toInt().coerceIn(0, h - 1)
            for (x in 0 until n) {
                val sx = ((x + 0.5f) * w / n).toInt().coerceIn(0, w - 1)
                mixBin[y * n + x] = tipBin[sy * w + sx]
            }
        }
    }

    /** This stroke's hair load in the mixer's tip frame. */
    private fun hairNow(): FloatArray {
        val bin = mixBin
        val out = mixHair
        for (i in bin.indices) out[i] = tipProfile[bin[i]]
        return out
    }

    /**
     * How much of its paint a real-paint brush gives up at the pen's pressure:
     * all of it, except at a very light touch, where the hairs only graze the
     * canvas. A brush that runs dry sooner also needs a firmer touch. One that
     * never runs dry keeps its paint however long the stroke, but skips at a
     * light touch all the same.
     */
    private fun touchFor(brush: BrushPreset): Float {
        val dry = brush.dryout.coerceIn(0f, 1f)
        val full = 0.2f + 0.15f * dry
        val t = ((pressure - TOUCH_NONE) / (full - TOUCH_NONE)).coerceIn(0f, 1f)
        return TOUCH_MIN + (1f - TOUCH_MIN) * t
    }

    /**
     * One real-paint dab: read the canvas under the tip into the tip frame,
     * let [PaintMixer] pick up, mix and dry, then lerp the layer toward the
     * result by the tip's coverage. The mixer's output is resampled into a
     * scratch the size of the dab's box and blitted 1:1, like [stampDab], so
     * dense and tiled layers get the same pixels.
     */
    private fun stampMix(brush: BrushPreset, x: Float, y: Float, half: Float, alpha: Float, angle: Float) {
        val target = layer ?: return
        val n = mixN
        val copy = mixCopy++

        val reach = (if (angle != 0f) half * 1.4143f else half) + 1f
        val px = mixRect
        px.set(floor(x - reach).toInt(), floor(y - reach).toInt(), ceil(x + reach).toInt(), ceil(y + reach).toInt())
        if (!px.intersect(0, 0, engine.width, engine.height)) return
        val sel = selectionClip
        val selBounds = selectionBounds
        if (sel != null && selBounds != null) {
            dabBoundsF.set(px)
            if (!RectF.intersects(selBounds, dabBoundsF)) return
        }
        // Per-dab colour jitter changes what the brush is loaded with.
        if (!smudge && (brush.hueJitter > 0f || brush.satJitter > 0f || brush.lumJitter > 0f)) {
            mixer.setColour(jitterColor(brushColor, brush.hueJitter, brush.satJitter, brush.lumJitter))
        }
        if (!brush.sampleAll) {
            val t0 = System.nanoTime()
            val win = surface.acquire(copy, px, engine.width, engine.height) ?: return
            mixRows.set(win, x, y, half, angle)
            surface.prepareTip(n)
            val t1 = System.nanoTime()
            mixer.dab(copy, mixUnder, mixColourPx, mixCoverPx, x, y, half, angle, alpha, underIsLayer = true, io = mixRows, touch = touchFor(brush))
            val t2 = System.nanoTime()
            surface.lay(win, px, x, y, half, angle, n, target.alphaLock)
            mixDabs++
            mixReadNs += t1 - t0
            mixMixNs += t2 - t1
            mixWriteNs += System.nanoTime() - t2
            return
        }
        // Mixing with every visible layer needs the picture as it is at this
        // dab, so each one goes through the layer itself.
        val inCanvas = mixInCanvas ?: return
        val w = px.width()
        val h = px.height()

        val t0 = System.nanoTime()
        // 1. The canvas under the tip, into the tip frame.
        // Grow-only scratches: the dab size changes with pressure on every dab.
        val patch = mixPatch?.takeIf { !it.isRecycled && it.width >= w && it.height >= h }
            ?: Bitmap.createBitmap(max(w, mixPatch?.width ?: 0), max(h, mixPatch?.height ?: 0), Bitmap.Config.ARGB_8888)
                .also { mixPatch?.recycle(); mixPatch = it }
        mixSrc.set(0, 0, w, h)
        engine.readCompositeRect(px, patch)
        val scale = n / (2f * half)
        inCanvas.drawColor(0, BlendMode.CLEAR)
        val s0 = inCanvas.save()
        inCanvas.translate(n * 0.5f, n * 0.5f)
        inCanvas.scale(scale, scale)
        if (angle != 0f) inCanvas.rotate(-angle)
        inCanvas.translate(px.left - x, px.top - y)
        dabBoundsF.set(0f, 0f, w.toFloat(), h.toFloat())
        inCanvas.drawBitmap(patch, mixSrc, dabBoundsF, mixSamplePaint)
        inCanvas.restoreToCount(s0)
        mixIn!!.getPixels(mixUnder, 0, n, 0, 0, n, n)

        val t1 = System.nanoTime()
        // 2. Mix.
        mixer.dab(copy, mixUnder, mixColourPx, mixCoverPx, x, y, half, angle, alpha, touch = touchFor(brush))
        val t2 = System.nanoTime()
        mixDabs++
        mixReadNs += t1 - t0
        mixMixNs += t2 - t1
        val outC = mixOutColour ?: return
        val outM = mixOutCover ?: return
        outC.setPixels(mixColourPx, 0, n, 0, 0, n, n)
        outM.setPixels(mixCoverPx, 0, n, 0, 0, n, n)

        // 3. Back to the dab's box in document space.
        var sC = mixScratchColour
        var sM = mixScratchCover
        if (sC == null || sM == null || sC.isRecycled || sC.width < w || sC.height < h) {
            val nw = max(w, sC?.width ?: 0)
            val nh = max(h, sC?.height ?: 0)
            sC?.recycle(); sM?.recycle()
            sC = Bitmap.createBitmap(nw, nh, Bitmap.Config.ARGB_8888)
            sM = Bitmap.createBitmap(nw, nh, Bitmap.Config.ARGB_8888)
            mixScratchColour = sC; mixScratchCover = sM
            mixScratchColourCanvas = Canvas(sC); mixScratchCoverCanvas = Canvas(sM)
        }
        val inv = 1f / scale
        fun resample(src: Bitmap, c: Canvas) {
            c.drawColor(0, BlendMode.CLEAR)
            val k = c.save()
            c.clipRect(0, 0, w, h)
            c.translate(x - px.left, y - px.top)
            if (angle != 0f) c.rotate(angle)
            c.scale(inv, inv)
            c.translate(-n * 0.5f, -n * 0.5f)
            c.drawBitmap(src, 0f, 0f, mixSamplePaint)
            c.restoreToCount(k)
        }
        resample(outC, mixScratchColourCanvas ?: return)
        resample(outM, mixScratchCoverCanvas ?: return)

        // 4. Lerp the layer toward the paint: out = layer * (1 - cover) + paint * cover.
        val lock = target.alphaLock
        fun apply(c: Canvas) {
            if (lock) {
                c.drawBitmap(sC, mixSrc, px, mixLockPaint)
            } else {
                c.drawBitmap(sM, mixSrc, px, mixCoverPaint)
                c.drawBitmap(sC, mixSrc, px, mixAddPaint)
            }
        }
        val st = store
        if (st == null) {
            apply(canvas ?: return)
            mixWriteNs += System.nanoTime() - t2
            return
        }
        val ts = st.tileSize
        for (ty in px.top / ts..(px.bottom - 1) / ts) {
            for (tx in px.left / ts..(px.right - 1) / ts) {
                tileCapture?.capture(tx, ty)
                st.editTile(tx, ty) { tc ->
                    if (sel != null) tc.clipPath(sel)
                    apply(tc)
                }
            }
        }
        mixWriteNs += System.nanoTime() - t2
    }

    /**
     * Lifts the pixels under the previous stamp into [smudgeBuffer], cuts them to
     * a soft dab, and lays them down at the current position. Repeating along the
     * stroke pulls texture from where the brush has been to where it is going.
     */
    private fun stampSmudge(
        d: Bitmap,
        brush: BrushPreset,
        x: Float,
        y: Float,
        half: Float
    ) {
        val target = layer ?: return
        smudgeSrcRect.set(
            (lastStampX - half).toInt(),
            (lastStampY - half).toInt(),
            (lastStampX + half).toInt(),
            (lastStampY + half).toInt()
        )
        if (!smudgeSrcRect.intersect(0, 0, engine.width, engine.height)) return

        val diameter = half * 2f
        val scale = SMUDGE_RES / diameter
        smudgeCanvas.drawColor(0, BlendMode.CLEAR)

        // Map the (possibly clipped) source rect into buffer space.
        smudgeDstRect.set(
            (smudgeSrcRect.left - (lastStampX - half)) * scale,
            (smudgeSrcRect.top - (lastStampY - half)) * scale,
            (smudgeSrcRect.right - (lastStampX - half)) * scale,
            (smudgeSrcRect.bottom - (lastStampY - half)) * scale
        )
        smudgeSrcPaint.blendMode = BlendMode.SRC
        // Sample the source region into a dab-sized patch and scale that into the
        // buffer. Both stores go through the patch, so the scaled draw has the
        // same source geometry either way and the result cannot depend on how the
        // layer happens to be stored.
        val sw = smudgeSrcRect.width()
        val sh = smudgeSrcRect.height()
        val patch = ensureSmudgePatch(sw, sh)
        if (patch == null) return
        target.paintStore.readRectInto(smudgeSrcRect, patch)
        smudgePatchRect.set(0, 0, sw, sh)
        smudgeCanvas.drawBitmap(patch, smudgePatchRect, smudgeDstRect, smudgeSrcPaint)

        // Feather the lifted patch with the dab so the smudge has soft edges.
        smudgeMaskPaint.blendMode = BlendMode.DST_IN
        smudgeFullRect.set(0f, 0f, SMUDGE_RES.toFloat(), SMUDGE_RES.toFloat())
        smudgeCanvas.drawBitmap(d, null, smudgeFullRect, smudgeMaskPaint)

        smudgeDstPaint.alpha = (brush.smudgeAmount * 255f).toInt().coerceIn(1, 255)
        smudgeDstPaint.blendMode = BlendMode.SRC_OVER
        drawDab(smudgeBuffer, x - half, y - half, x + half, y + half, smudgeDstPaint)
    }

    /**
     * Clone: copies the pixels under the dab moved by the clone offset (the
     * layer, or the picture as shown), cuts them to the dab, and lays them
     * down here. Full resolution: the patch is the dab's own size.
     */
    private fun stampClone(d: Bitmap, x: Float, y: Float, half: Float, alpha: Float) {
        val target = layer ?: return
        // On whole pixels, at a whole-pixel offset: every pixel is copied
        // as it is (the dab's coverage does the softening).
        val dstL = floor(x - half).toInt()
        val dstT = floor(y - half).toInt()
        val size = (ceil(x + half).toInt() - dstL).coerceAtLeast(1)
        val left = dstL + cloneDx.toInt()
        val top = dstT + cloneDy.toInt()
        cloneSrcRect.set(left, top, left + size, top + size)
        var p = clonePatch
        if (p == null || p.width < size || p.height < size) {
            p?.recycle()
            p = runCatching { Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888) }.getOrNull() ?: return
            clonePatch = p
            clonePatchCanvas = Canvas(p)
        }
        val pc = clonePatchCanvas ?: return
        pc.drawColor(0, BlendMode.CLEAR)
        val clip = Rect(cloneSrcRect)
        if (!clip.intersect(0, 0, engine.width, engine.height)) return
        // The source, read where it lies inside the canvas (outside: nothing).
        val part = runCatching {
            Bitmap.createBitmap(clip.width(), clip.height(), Bitmap.Config.ARGB_8888)
        }.getOrNull() ?: return
        try {
            val comp = engine.compositeTiles
            if (cloneComposite && comp != null) comp.readRectInto(clip, part)
            else if (cloneComposite) engine.readFlattened(clip, part)
            else target.paintStore.readRectInto(clip, part)
            pc.drawBitmap(part, (clip.left - left).toFloat(), (clip.top - top).toFloat(), null)
        } finally {
            part.recycle()
        }
        // Cut to the dab's shape and softness, at the dab's real position.
        // DST_IN only touches where the dab is drawn: the rim of the patch
        // around it must be cleared too, or its square edges show.
        cloneMaskRect.set(x - half - dstL, y - half - dstT, x + half - dstL, y + half - dstT)
        pc.drawBitmap(d, null, cloneMaskRect, cloneMaskPaint)
        val rim = pc.save()
        pc.clipOutRect(cloneMaskRect)
        pc.drawColor(0, BlendMode.CLEAR)
        pc.restoreToCount(rim)
        clonePaint.alpha = (alpha * 255f).toInt().coerceIn(1, 255)
        clonePaint.blendMode = if (layer?.alphaLock == true && layer?.editMask != true) BlendMode.SRC_ATOP else BlendMode.SRC_OVER
        val sub = if (p.width == size && p.height == size) p else Bitmap.createBitmap(p, 0, 0, size, size)
        noTipCache = true
        try {
            drawDab(sub, dstL.toFloat(), dstT.toFloat(), (dstL + size).toFloat(), (dstT + size).toFloat(), clonePaint)
        } finally {
            noTipCache = false
            if (sub !== p) sub.recycle()
        }
    }

    /** Rolls the layer back to the pre-stroke snapshot. */
    fun cancel() {
        dropLive()
        surface.drop()
        dual = false
        val target = layer
        val c = canvas
        if (c != null && clipped) runCatching { c.restore() }
        if (target != null) {
            val cap = tileCapture
            if (cap != null && cap.store === target.paintStore) {
                cap.restore()
                engine.markDirty(dirty)
            } else {
                engine.restoreFromBase(target, dirty)
            }
        }
        dirty.setEmpty()
        releaseShadows()
        strokeOpacity = 1f
        canvas = null
        layer = null
        preset = null
        dab = null
        isActive = false
        clipped = false
        store = null
        selectionClip = null
        selectionBounds = null
        clearTipCache()
        // tileCapture is kept so a quick-shape redraw starts from the original
        // pre-stroke pixels.
    }

    /** Forgets the tile snapshot after the session has consumed it. */
    fun clearTileCapture() {
        tileCapture = null
    }

    /** Cancels the stroke and frees the snapshot (gesture aborted). */
    fun releaseTileCapture() {
        tileCapture?.release()
        tileCapture = null
    }

    /** What one dab of a stroke with [preset] looks like (see [cursorDab]). */
    class CursorDab(val size: Float, val alpha: Float, val angle: Float)

    companion object {
        /**
         * The dab a stroke with [brush] lays down at the lowest pressure, for
         * the hover cursor: the same size, alpha and angle rules as a stroke
         * ([sizeFor], [alphaFor], [stampAngle], stroke opacity), with the pen
         * at rest (no speed), past the start taper, and the random parts
         * (jitter, random angle) at their neutral value. [alpha] is the
         * opacity the stroke builds up where its dabs overlap: dab alpha
         * accumulated over ~1/spacing dabs, capped by the stroke opacity.
         * The harness ("cursordab") checks it against a real stroke.
         */
        fun cursorDab(brush: BrushPreset, tilt: Float, orientation: Float, directionDeg: Float): CursorDab {
            val curve = PressureCurve.of(brush.pressureCurve)
            val pressure = (curve?.map(0.02f) ?: 0.02f).coerceIn(0.02f, 1f)
            val t = tilt.coerceIn(0f, 1f)
            // sizeFor at rest.
            val ps = 1f - brush.pressureSize.coerceIn(0f, 1f) * (1f - pressure)
            val ts = 1f + brush.tiltSize.coerceIn(0f, 1f) * t * 2.2f
            val size = max(1.2f, brush.size * ps * ts)
            // alphaFor at rest, with begin()'s base alpha and stroke opacity.
            val smudge = brush.category == BrushCategory.Smudge
            val strokeOpacity = if (!smudge && !brush.bleeds && brush.opacity < 0.995f &&
                (brush.category == BrushCategory.Brush || brush.category == BrushCategory.Eraser)
            ) brush.opacity.coerceIn(0.01f, 1f) else 1f
            val baseAlpha = if (strokeOpacity < 1f) brush.flow.coerceIn(0.02f, 1f)
            else (brush.opacity * brush.flow).coerceIn(0.02f, 1f)
            val pa = 1f - brush.pressureOpacity.coerceIn(0f, 1f) * (1f - pressure)
            val to = brush.tiltOpacity.coerceIn(0f, 1f)
            val ta = if (to > 0f) 1f - to * t * 0.75f else 1f
            val dabAlpha = (baseAlpha * pa * ta).coerceIn(0.004f, 1f)
            // How the stroke builds up on its centre line: every dab whose
            // footprint covers a point adds its own tip coverage there (read
            // from the real dab), composited the way the stroke composites
            // (1 - product of (1 - alpha * coverage)), then capped by the
            // stroke opacity. The cursor draws the dab so that its centre
            // shows exactly that.
            val profile = dabProfile(brush)
            val n = profile.size
            val step = max(0.8f, size * max(0.02f, brush.spacing))
            var keep = 1.0
            if (n > 0) {
                var k = -(size / 2f / step).toInt() - 1
                while (k * step <= size / 2f) {
                    val d = k * step
                    if (kotlin.math.abs(d) < size / 2f) {
                        val idx = (n / 2f + d / size * n).toInt().coerceIn(0, n - 1)
                        keep *= (1.0 - dabAlpha * profile[idx])
                    }
                    k++
                }
            }
            val centre = ((1.0 - keep).toFloat() * strokeOpacity).coerceIn(0f, 1f)
            val c0 = if (n > 0) profile[n / 2] else 1f
            val alpha = (if (n > 0) centre / max(0.05f, c0) else dabAlpha * strokeOpacity).coerceIn(0.004f, 1f)
            val base = when (brush.rotationMode) {
                1 -> directionDeg
                2 -> Math.toDegrees(orientation.toDouble()).toFloat()
                else -> 0f
            }
            return CursorDab(size, alpha, base + brush.rotation)
        }

        private val profiles = HashMap<String, FloatArray>()

        /** Coverage (0..1) across the middle of [brush]'s dab, a 5-row band averaged. */
        private fun dabProfile(brush: BrushPreset): FloatArray = synchronized(profiles) {
            profiles.getOrPut(brush.dabKey) {
                val dab = runCatching { BrushDab.dab(brush) }.getOrNull() ?: return@getOrPut FloatArray(0)
                val w = dab.width
                val h = dab.height
                val rows = 5
                val y0 = (h / 2 - rows / 2).coerceIn(0, max(0, h - rows))
                val px = IntArray(w * rows)
                dab.getPixels(px, 0, w, 0, y0, w, minOf(rows, h - y0))
                FloatArray(w) { x ->
                    var sum = 0
                    for (r in 0 until rows) sum += px[r * w + x] ushr 24
                    sum / (rows * 255f)
                }
            }
        }

        /** Resolution of the smudge sample buffer (1:1 with the dab rect). */
        private const val SMUDGE_RES = 128
        /** Largest real-paint reservoir edge, in texels. */
        private const val MIX_MAX = 112
private const val TIP_BINS = 128

        // Debug counters read by the harness benchmark; harmless in the app.
        /** Real paint: the pressure at which a brush barely marks, and how much paint it still gives. */
        private const val TOUCH_NONE = 0.03f
        private const val TOUCH_MIN = 0.22f

        // Real paint: dabs, and time in the tip refresh, the canvas read, the
        // mixing and the write back (ns), for the paint benchmark.
        @JvmField var mixDabs = 0L
        @JvmField var mixTipNs = 0L
        @JvmField var mixReadNs = 0L
        @JvmField var mixMixNs = 0L
        @JvmField var mixWriteNs = 0L
        fun resetMixStats() { mixDabs = 0; mixTipNs = 0; mixReadNs = 0; mixMixNs = 0; mixWriteNs = 0 }
        fun mixStats(): String {
            val d = max(1L, mixDabs) * 1000.0
            return "dabs %d us/dab: tip %.1f read %.1f mix %.1f write %.1f".format(
                mixDabs, mixTipNs / d, mixReadNs / d, mixMixNs / d, mixWriteNs / d)
        }
        @JvmField var statDabs = 0L
        @JvmField var statWriteDraws = 0L
        @JvmField var statWritePx = 0L

        fun resetStats() {
            statDabs = 0
            statWriteDraws = 0
            statWritePx = 0
        }
    }
}

/** A pen silent for this long has stopped. */
private const val STILL_NS = 14_000_000L
/** Points (about one per 4 ms) after which a pen that has not moved is resting. */
private const val REST_POINTS = 18
/** The most of a line that is painted again to close it as the pen lifts, px on the screen. */
private const val CLOSE_MAX = 340f
/** Brush widths over which the hairs of a flat brush come down. */
private const val LAND_SPAN = 0.42f
/** Discs in the point of a pressed brush's drop. */
private const val DROP = 7
/** Dabs at least this wide (document px) may reuse a cached tip while painting live. */
private const val FAST_DAB_MIN = 200f
/** Cached tips kept (a 900 px tip is about 3 MB). */
private const val TIP_CACHE_MAX = 12

