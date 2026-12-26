package com.yume.app.engine

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The "real paint" model: what a loaded brush does to wet paint.
 *
 * The brush carries a **reservoir**, an N x N grid of paint in the tip's own
 * frame (so it turns with the tip). Every dab:
 *
 * 1. **Pick-up.** The reservoir takes in some of the paint under the tip,
 *    pixel by pixel. What it carried from the last dab stays where it was in
 *    the tip, so a stroke drags streaks of the colours it passed through
 *    instead of averaging them into one flat colour.
 * 2. **Fresh paint.** The reservoir is refreshed toward the brush colour by the
 *    colour rate, scaled by how much paint is left ([Reservoir.load]) and, with
 *    bristles, by each bristle's own load.
 * 3. **Deposit.** The reservoir is laid down: the layer moves toward it by the
 *    tip's coverage (a premultiplied lerp, so dragging a clean brush across
 *    paint thins it, as a real one does). Once the brush is running dry, only
 *    the tooth of the canvas catches paint (dry brush).
 *
 * Rates are per unit of distance, not per dab, so the stroke looks the same at
 * any spacing. Colour is mixed in float (no 8-bit stalls) and, with
 * [pigment], in log-reflectance space, which is subtractive: blue and yellow
 * make green instead of grey.
 *
 * Pure arithmetic on int / float arrays: [StrokePainter] does all of the
 * bitmap reading, resampling and writing.
 */
internal class PaintMixer {

    /** One brush's carried paint. Mirror / radial copies each get their own. */
    class Reservoir(size: Int) {
        val c0 = FloatArray(size)
        val c1 = FloatArray(size)
        val c2 = FloatArray(size)
        val a = FloatArray(size)
        var primed = false
        var load = 1f
        var lastX = 0f
        var lastY = 0f
        /** Direction of travel, smoothed over about half a diameter (jitter-proof). */
        var dirX = 0f
        var dirY = 0f
        /** Distance travelled, for the streaks of a drying brush. */
        var travel = 0f
    }

    /**
     * Fills `under` and takes the output band by band, on whichever core is
     * mixing that band, instead of in passes of their own.
     */
    interface Rows {
        fun under(v0: Int, v1: Int)
        fun done(v0: Int, v1: Int)
    }

    /** Reservoir edge in texels (fixed for a stroke). */
    var n = 0
        private set

    private val reservoirs = ArrayList<Reservoir>()

    /** Tip coverage at N x N, 0..1 (the dab bitmap, resampled once per stroke). */
    var mask = FloatArray(0)
        private set

    // Bristles: per-stroke random load and width per bristle.
    private var bristleCount = 0
    private var bristleLoad = FloatArray(0)
    private var bristleWidth = FloatArray(0)

    // Parameters for the stroke.
    private var pickup = 0f
    private var colourRate = 1f
    private var dryLength = 0f
    private var startLoad = 1f
    /** How ragged the stroke's two edges are (0 = the tip's clean edge). */
    private var rough = 0f
    private var hair = FloatArray(0)
    /** How far each bristle's load wanders along the stroke. */
    private var drift = 0.18f
    private var bristleNow = FloatArray(72)
    private var bristles = 0f
    var pigment = false
        private set
    /** A blender: no colour of its own, the first dab fills it from the canvas. */
    private var blender = false
    private var diameter = 1f
    /** The brush's spacing (fraction of a diameter): the first dab's step. */
    private var firstStep = 0.05f

    // Brush colour, in mixing space.
    private var b0 = 0f
    private var b1 = 0f
    private var b2 = 0f

    /**
     * Sets up a stroke.
     *
     * [tipAlpha] is the dab's coverage at [size] x [size] (0..255).
     * [wetMix] is how much canvas colour gets into the brush (0 = pure brush
     * colour, 1 = a blender that adds no colour), [drag] how long carried paint
     * persists, [dryout] how fast the brush runs out of paint along a stroke (0 = never),
     * [bristles] how strongly individual bristle streaks show.
     */
    fun begin(
        size: Int, tipAlpha: IntArray, brushDiameter: Float,
        wetMix: Float, drag: Float, dryout: Float, bristles: Float,
        pigment: Boolean, blender: Boolean, seed: Int, spacing: Float = 0.05f,
        variety: Float = 0f, roughEdges: Float = 0f
    ) {
        rough = roughEdges.coerceIn(0f, 1f)
        firstStep = spacing.coerceIn(0.01f, 1f)
        n = size
        val nn = size * size
        if (mask.size < nn) mask = FloatArray(nn)
        for (i in 0 until nn) mask[i] = tipAlpha[i] / 255f
        if (hair.size < nn) hair = FloatArray(nn)
        java.util.Arrays.fill(hair, 0, nn, 1f)
        touching = null
        reservoirs.clear()
        this.pigment = pigment
        this.blender = blender
        diameter = max(1f, brushDiameter)
        val wm = wetMix.coerceIn(0f, 1f)
        val dg = drag.coerceIn(0f, 1f)
        // Both rates are per brush diameter travelled. Pick-up against fresh
        // paint sets how much of the canvas shows in the stroke: at a mix of
        // 0.5 roughly a third, streaky, which reads as wet-into-wet oil.
        if (blender) {
            pickup = 1f - 0.85f * dg
            colourRate = 0f
        } else {
            pickup = 0.7f * wm * (1f - 0.6f * dg)
            colourRate = (1f - wm) * (0.6f + 0.4f * (1f - wm))
        }
        val dry = dryout.coerceIn(0f, 1f)
        // Distance (in brush diameters) over which a full brush empties.
        dryLength = if (dry <= 0.001f) 0f else 3f + 90f * (1f - dry).pow(1.6f)
        this.bristles = bristles.coerceIn(0f, 1f)
        // Variety: the brush is dipped differently each time, so one stroke
        // carries more paint, runs dry later and takes up more of the canvas.
        val vr = variety.coerceIn(0f, 1f)
        drift = 0.18f + 0.3f * vr
        var vh = seed * 0x27D4EB2D + 0x165667B1
        fun vrnd(): Float {
            vh = vh xor (vh shl 13); vh = vh xor (vh ushr 17); vh = vh xor (vh shl 5)
            return (vh ushr 8) / 16777216f - 0.5f
        }
        // Never so little that the stroke starts out dry (that begins at 0.75).
        startLoad = (1f - vr * 0.12f * (vrnd() + 0.5f)).coerceIn(0.85f, 1f)
        dryLength *= 1f + vr * 0.6f * vrnd()
        pickup = (pickup * (1f + vr * 0.35f * vrnd())).coerceIn(0f, 0.98f)
        bristleCount = (brushDiameter / 2.6f).toInt().coerceIn(8, 72)
        if (bristleLoad.size < bristleCount) {
            bristleLoad = FloatArray(bristleCount)
            bristleWidth = FloatArray(bristleCount)
        }
        var h = seed xor 0x2545F491
        fun rnd(): Float {
            h = h xor (h shl 13); h = h xor (h ushr 17); h = h xor (h shl 5)
            return (h ushr 8) / 16777216f
        }
        for (k in 0 until bristleCount) {
            // Most bristles are well loaded; a few carry little paint.
            val r = rnd()
            bristleLoad[k] = 0.35f + 0.65f * sqrt(r)
            bristleWidth[k] = 0.45f + 0.5f * rnd()
        }
    }

    // Noise along the stroke, per bristle. Across the tip each bristle sits at
    // one fixed lattice position, so a dab needs only a few values per bristle
    // and the texels blend between them: the same numbers as working the
    // noise out for every texel, without doing it tens of thousands of times.
    private class Along {
        var v = FloatArray(0)
        var row0 = 0
        var rows = 0
        fun fill(count: Int, kx: Float, ox: Float, from: Float, to: Float) {
            row0 = floor(from).toInt() - 1
            rows = floor(to).toInt() + 3 - row0
            if (v.size < count * rows) v = FloatArray(count * rows)
            for (k in 0 until count) {
                val x = k * kx + ox
                val fx = floor(x)
                val ix = fx.toInt()
                var tx = x - fx
                tx = tx * tx * (3f - 2f * tx)
                for (j in 0 until rows) {
                    val a = hash(ix, row0 + j)
                    val b = hash(ix + 1, row0 + j)
                    v[k * rows + j] = a + (b - a) * tx
                }
            }
        }
        fun at(k: Int, y: Float): Float {
            var iy = y.toInt()
            if (iy > y) iy--
            var ty = y - iy
            ty = ty * ty * (3f - 2f * ty)
            val i = k * rows + iy - row0
            val top = v[i]
            return top + (v[i + 1] - top) * ty
        }
    }

    /** A window of the paper's noise lattice, kept while the dabs stay inside it. */
    private class Lattice {
        var v = FloatArray(0)
        var x0 = 0
        var y0 = 0
        var w = 0
        var h = 0
        fun cover(l: Float, t: Float, r: Float, b: Float) {
            val ix0 = floor(l).toInt() - 1
            val iy0 = floor(t).toInt() - 1
            val ix1 = floor(r).toInt() + 3
            val iy1 = floor(b).toInt() + 3
            if (ix0 >= x0 && iy0 >= y0 && ix1 <= x0 + w && iy1 <= y0 + h) return
            x0 = ix0 - LATTICE_PAD
            y0 = iy0 - LATTICE_PAD
            w = ix1 - ix0 + 2 * LATTICE_PAD
            h = iy1 - iy0 + 2 * LATTICE_PAD
            if (v.size < w * h) v = FloatArray(w * h)
            for (y in 0 until h) for (x in 0 until w) v[y * w + x] = hash(x0 + x, y0 + y)
        }
        fun at(x: Float, y: Float): Float {
            var ix = x.toInt()
            if (ix > x) ix--
            var iy = y.toInt()
            if (iy > y) iy--
            var tx = x - ix
            var ty = y - iy
            tx = tx * tx * (3f - 2f * tx)
            ty = ty * ty * (3f - 2f * ty)
            val i = (iy - y0) * w + ix - x0
            val a = v[i]
            val c = v[i + w]
            val top = a + (v[i + 1] - a) * tx
            val bot = c + (v[i + w + 1] - c) * tx
            return top + (bot - top) * ty
        }
    }

    private val edgeSlow = Along()
    private val edgeFast = Along()
    private val skip = Along()
    private val grain = Lattice()
    private val weave = Lattice()

    /**
     * Canvas tooth, 0..1, fixed to the document: fine grain plus a coarser
     * weave. Read from the windows, which must cover the dab's box.
     */
    private fun toothAt(x: Float, y: Float): Float {
        val t = 0.62f * grain.at(x, y) + 0.38f * weave.at(x * 0.31f + 17.3f, y * 0.31f - 5.1f)
        return if (t < 1f) t else 1f
    }

    /** Replaces the tip mask (same size as [begin]'s) as the tip changes mid-stroke. */
    fun setMask(tipAlpha: IntArray) {
        for (i in 0 until n * n) mask[i] = tipAlpha[i] / 255f
    }

    /** Per-texel hair load 0..1 across the tip (same size as [begin]'s): thin paint where low. */
    fun setHair(load: FloatArray) {
        System.arraycopy(load, 0, hair, 0, n * n)
    }


    /** Which of the tip's hairs touch the canvas, 0..1 per texel (as a brush lands or lifts); null = all. */
    fun setTouching(share: FloatArray?) { touching = share }
    private var touching: FloatArray? = null

    /** Sets the brush colour (ARGB, alpha ignored) for the next dabs. */
    fun setColour(argb: Int) {
        b0 = toMix((argb shr 16) and 0xFF)
        b1 = toMix((argb shr 8) and 0xFF)
        b2 = toMix(argb and 0xFF)
    }

    private fun reservoir(copy: Int): Reservoir {
        while (reservoirs.size <= copy) reservoirs.add(Reservoir(n * n))
        return reservoirs[copy]
    }

    /**
     * One dab.
     *
     * [under] holds the canvas under the tip at N x N (unpremultiplied ARGB,
     * as `Bitmap.getPixels` gives it), resampled into the tip frame. On return
     * [outColour] holds the paint to lay down (unpremultiplied ARGB, alpha =
     * paint alpha x coverage) and [outCover] the coverage alone (in the alpha
     * channel). The caller lerps the layer toward [outColour] by [outCover].
     *
     * [cx], [cy] is the dab centre, [half] its radius and [angle] its rotation
     * (degrees), all in document space: the tip frame is mapped back onto the
     * canvas for the paper tooth, which is fixed to the canvas. With [io],
     * [under] is filled and the output taken as the rows are mixed.
     *
     * [touch] is how much of its paint the brush gives up at this pressure: a
     * tip barely resting on the canvas skips like one that has run dry, and
     * covers again as soon as it is pressed, since the paint is still in it.
     */
    fun dab(
        copy: Int, under: IntArray, outColour: IntArray, outCover: IntArray,
        cx: Float, cy: Float, half: Float, angle: Float, alpha: Float,
        underIsLayer: Boolean = false, io: Rows? = null, touch: Float = 1f
    ) {
        val r = reservoir(copy)
        val nn = n * n
        val dist = if (r.primed) kotlin.math.hypot(cx - r.lastX, cy - r.lastY) else 0f
        // Direction of travel in the tip frame (for the bristles).
        if (dist > 0.01f) {
            // Bristles follow the stroke's path, not each dab's jittered step.
            val w = (dist / (0.5f * diameter)).coerceIn(0.05f, 1f)
            r.dirX += ((cx - r.lastX) / dist - r.dirX) * w
            r.dirY += ((cy - r.lastY) / dist - r.dirY) * w
        }
        val travel = if (r.dirX * r.dirX + r.dirY * r.dirY > 1e-4f)
            Math.toDegrees(kotlin.math.atan2(r.dirY.toDouble(), r.dirX.toDouble())).toFloat() else angle
        // Steps in brush diameters: rates are per distance, not per dab.
        val steps = if (r.primed) (dist / max(1f, 2f * half)).coerceIn(0.002f, 2f) else firstStep
        val pick = 1f - (1f - pickup).pow(steps)
        val rate = 1f - (1f - colourRate).pow(steps)

        if (!r.primed) {
            r.load = startLoad
            if (blender) {
                io?.under(0, n)
                for (i in 0 until nn) loadPixel(r, i, under[i])
            } else {
                for (i in 0 until nn) {
                    r.c0[i] = b0; r.c1[i] = b1; r.c2[i] = b2; r.a[i] = 1f
                }
            }
        } else if (dryLength > 0f) {
            r.load = max(0f, r.load - dist / (dryLength * diameter))
        }
        r.primed = true
        r.lastX = cx
        r.lastY = cy
        r.travel += dist

        val load = r.load
        // Tip frame -> document: centre + rotate(angle) * (texel - n/2) * texel size.
        val texel = 2f * half / n
        val rad = Math.toRadians(angle.toDouble())
        val ca = cos(rad).toFloat()
        val sa = sin(rad).toFloat()
        // Bristles run along the travel direction, so they are spaced across it.
        val rel = Math.toRadians((travel - angle).toDouble())
        val px = -sin(rel).toFloat()
        val py = cos(rel).toFloat()
        val tx = cos(rel).toFloat()
        val ty = sin(rel).toFloat()
        val toothScale = 1f / max(3f, texel * 1.2f)
        // A drying bristle skips in streaks a third of a diameter long.
        val streakScale = 1f / max(2f, 0.35f * 2f * half)
        val hn = n * 0.5f
        val bc = bristleCount
        if (bristles > 0f) {
            // Bristles pick up and shed paint as the brush moves: each one's
            // load wanders slowly (over a couple of diameters) around its own.
            if (bristleNow.size < bc) bristleNow = FloatArray(bc)
            val along = r.travel / diameter * 0.45f
            for (k in 0 until bc) {
                val w = valueNoise(k * 7.31f + 11.7f, along) - 0.5f
                bristleNow[k] = (bristleLoad[k] + drift * 2f * w).coerceIn(0.15f, 1f)
            }
        }

        // Everything below is per texel: what can be worked out once per dab is.
        val given = load * touch
        // (A brush that never runs dry stays loaded: only a light touch gets it here.)
        val drying = !blender && given < 0.75f
        val span = 0.7072f * n * texel + 1f
        if (rough > 0f) {
            val a0 = (r.travel - span) / diameter
            val a1 = (r.travel + span) / diameter
            edgeSlow.fill(bc, 5.93f, 3.3f, a0 * 0.9f, a1 * 0.9f)
            edgeFast.fill(bc, 2.17f, 9.1f, a0 * 3.2f, a1 * 3.2f)
        }
        if (drying) skip.fill(bc, 13.7f, 0.5f, (r.travel - span) * streakScale, (r.travel + span) * streakScale)
        if (rough > 0f || drying) {
            val l = (cx - span) * toothScale
            val t = (cy - span) * toothScale
            val rr = (cx + span) * toothScale
            val b = (cy + span) * toothScale
            grain.cover(l, t, rr, b)
            weave.cover(l * 0.31f + 17.3f, t * 0.31f - 5.1f, rr * 0.31f + 17.3f, b * 0.31f - 5.1f)
        }
        val bristly = bristles > 0f
        val touches = touching
        val edgeFrom = 1f - rough * 0.8f
        val rc0 = r.c0
        val rc1 = r.c1
        val rc2 = r.c2
        val ra = r.a

        // Each texel has its own paint and writes only itself, so rows can be
        // mixed on several cores at once with the same result.
        MixPool.rows(n, MixPool.MIX_ROWS) { v0, v1 ->
          io?.under(v0, v1)
          for (v in v0 until v1) {
            val ly = v + 0.5f - hn
            for (u in 0 until n) {
                val i = v * n + u
                var m = mask[i]
                if (touches != null) m *= touches[i]
                // How thick the paint this texel lays is (lean hairs, dry
                // gaps); the tip's soft falloff is not thinness, only reach.
                var mt = hair[i]
                if (m <= 0.002f) {
                    outColour[i] = 0
                    outCover[i] = 0
                    continue
                }
                val lx = u + 0.5f - hn

                // Bristle under this texel.
                var bLoad = 1f
                val s = clamp((lx * px + ly * py) / n + 0.5f, 0f, 0.9999f) * bc
                val k = min(s.toInt(), bc - 1)
                if (bristly) {
                    bLoad = bristleNow[k]
                    if (underIsLayer) {
                        // As paint thickness: blended smoothly between
                        // neighbouring bristles, since a gap a texel wide
                        // only aliases into a woven pattern.
                        val sc = s - 0.5f
                        val k0 = if (sc < 0f) -1 else sc.toInt()
                        val fr = sc - k0
                        val l0 = bristleNow[if (k0 < 0) 0 else k0]
                        val l1 = bristleNow[if (k0 + 1 < bc) k0 + 1 else bc - 1]
                        val bl = l0 + (l1 - l0) * fr * fr * (3f - 2f * fr)
                        mt *= 1f - bristles * 0.9f * (1f - bl)
                    } else {
                        val f = abs((s - k) - 0.5f) * 2f
                        val w = bristleWidth[k]
                        val edge = 1f - smooth(w - 0.3f, w + 0.05f, f)
                        mt *= 1f - bristles * (1f - edge * (0.55f + 0.45f * bLoad))
                    }
                }

                // Ragged edges: the hairs at the sides of a brush end at
                // different widths, and which ones reach shifts slowly along
                // the stroke; right at the edge the paper's tooth breaks the
                // paint up. Reach only: the paint is no thinner.
                if (rough > 0f) {
                    val across = abs(s / bc - 0.5f) * 2f
                    if (across > edgeFrom) {
                        val alongR = (r.travel + (lx * tx + ly * ty) * texel) / diameter
                        val nz = 0.65f * edgeSlow.at(k, alongR * 0.9f) +
                            0.35f * edgeFast.at(k, alongR * 3.2f)
                        val reach = 1f - rough * (0.1f + 0.6f * nz)
                        m *= 1f - smooth(reach - 0.07f, reach + 0.02f, across)
                        if (m > 0.002f) {
                            val gx = cx + (lx * ca - ly * sa) * texel
                            val gy = cy + (lx * sa + ly * ca) * texel
                            val fringe = smooth(reach - 0.3f, reach, across)
                            m *= 1f - fringe * rough * (1f - toothAt(gx * toothScale, gy * toothScale))
                        }
                    }
                }

                // 1. Pick-up.
                val p = under[i]
                if (pick > 0f) mixInto(r, i, p, pick)
                // 2. Fresh paint, less of it from a lean bristle or a dry brush.
                val fresh = rate * load * (if (bristly) 0.5f + 0.5f * bLoad else 1f)
                if (fresh > 0f) {
                    val aa = ra[i]
                    val wB = fresh
                    val wA = (1f - fresh) * aa
                    val t = if (wA + wB > 1e-6f) wB / (wA + wB) else 1f
                    rc0[i] += (b0 - rc0[i]) * t
                    rc1[i] += (b1 - rc1[i]) * t
                    rc2[i] += (b2 - rc2[i]) * t
                    ra[i] = aa + (1f - aa) * fresh
                }

                // 3. Dry brush: as the paint runs out, each bristle skips in
                // streaks along the stroke and only the canvas tooth catches it.
                if (drying) {
                    val gx = cx + (lx * ca - ly * sa) * texel
                    val gy = cy + (lx * sa + ly * ca) * texel
                    val along = (r.travel + (lx * tx + ly * ty) * texel) * streakScale
                    val grit = 0.45f * toothAt(gx * toothScale, gy * toothScale) +
                        0.55f * skip.at(k, along)
                    val b = given * (if (bristly) 0.7f + 0.3f * bLoad else 1f)
                    val centre = 1.05f - b * 1.7f
                    // Where a drying bristle skips, paint does not reach at
                    // all (reach, not thickness: the gap keeps what is under).
                    m *= smooth(centre - 0.1f, centre + 0.1f, grit)
                }

                var cover = clamp((if (underIsLayer) m else m * mt) * alpha, 0f, 1f)
                if (underIsLayer) {
                    // Reach eases out: a texel well inside the tip settles on
                    // its film in a dab or two, so the dab's position along
                    // the stroke leaves no pattern.
                    val q = 1f - cover
                    cover = 1f - q * q * kotlin.math.sqrt(q)
                }
                var pa = clamp(ra[i], 0f, 1f)
                var c0 = fromMix(rc0[i])
                var c1 = fromMix(rc1[i])
                var c2 = fromMix(rc2[i])
                if (underIsLayer) {
                    // A lean hair or a thin streak lays a thin film of paint
                    // over what was there before the stroke. The layer moves
                    // toward that film, so however many dabs pass, a streak
                    // stays a streak, and paint below never turns see-through.
                    // Against the tip's own loaded hairs: the body is solid,
                    // lean streaks and the soft rim go thin.
                    // Only a clearly lean hair lays thin paint; a fair load
                    // covers, as paint does.
                    val thick = smooth(0.3f, 0.85f, mt)
                    val fa = pa * thick
                    val ua = (p ushr 24) / 255f
                    val ta = fa + ua * (1f - fa)
                    if (ta > 0.0005f) {
                        val wu = ua * (1f - fa) / ta
                        val wf = fa / ta
                        c0 = clampByte((c0 * wf + ((p shr 16) and 0xFF) * wu + 0.5f).toInt())
                        c1 = clampByte((c1 * wf + ((p shr 8) and 0xFF) * wu + 0.5f).toInt())
                        c2 = clampByte((c2 * wf + (p and 0xFF) * wu + 0.5f).toInt())
                    }
                    pa = ta
                    // A lean hair pulls the layer only as hard as it is loaded,
                    // so later dabs never scrape away paint already laid.
                    cover *= 0.35f + 0.65f * thick
                }
                outCover[i] = (cover * 255f + 0.5f).toInt() shl 24 or 0x00FFFFFF
                val oa = clampByte((pa * cover * 255f + 0.5f).toInt())
                outColour[i] = (oa shl 24) or (c0 shl 16) or (c1 shl 8) or c2
            }
          }
          io?.done(v0, v1)
        }
    }

    /** Takes [t] of canvas pixel [p] into the reservoir texel [i] (alpha-weighted). */
    private fun mixInto(r: Reservoir, i: Int, p: Int, t: Float) {
        val pa = (p ushr 24) / 255f
        val aa = r.a[i]
        val wB = t * pa
        val wA = (1f - t) * aa
        if (wA + wB > 1e-6f && pa > 0f) {
            val w = wB / (wA + wB)
            r.c0[i] += (toMix((p shr 16) and 0xFF) - r.c0[i]) * w
            r.c1[i] += (toMix((p shr 8) and 0xFF) - r.c1[i]) * w
            r.c2[i] += (toMix(p and 0xFF) - r.c2[i]) * w
        }
        // A loaded brush crossing bare canvas picks up nothing: its paint stays
        // as opaque as it was and only moves toward paint that is there. A
        // blender carries no paint of its own, so it does thin out into
        // empty canvas, the way a smear fades.
        r.a[i] = aa + (pa - aa) * (if (blender) t else t * pa)
    }

    private fun loadPixel(r: Reservoir, i: Int, p: Int) {
        r.c0[i] = toMix((p shr 16) and 0xFF)
        r.c1[i] = toMix((p shr 8) and 0xFF)
        r.c2[i] = toMix(p and 0xFF)
        r.a[i] = (p ushr 24) / 255f
    }

    // ------------------------------------------------------------ colour space

    private fun toMix(byte: Int): Float = if (pigment) LOG_IN[byte] else byte / 255f

    private fun fromMix(v: Float): Int {
        if (!pigment) return clampByte((v * 255f + 0.5f).toInt())
        val idx = ((v - LOG_MIN) * LOG_OUT_SCALE + 0.5f).toInt().let { if (it < 0) 0 else if (it >= LOG_STEPS) LOG_STEPS - 1 else it }
        return LOG_OUT[idx].toInt() and 0xFF
    }

    companion object {
        /** Lattice cells kept around a dab, so a moving brush rarely needs new ones. */
        private const val LATTICE_PAD = 8
        private fun clamp(v: Float, lo: Float, hi: Float): Float = if (v < lo) lo else if (v > hi) hi else v
        private fun clampByte(v: Int): Int = if (v < 0) 0 else if (v > 255) 255 else v

        /** Darkest reflectance pigment mixing reaches (log space needs a floor). */
        private const val R_MIN = 1f / 1500f
        private val LOG_MIN = ln(R_MIN)
        private const val LOG_STEPS = 4096
        private val LOG_OUT_SCALE = (LOG_STEPS - 1) / -LOG_MIN

        /** sRGB byte -> ln(linear reflectance). */
        private val LOG_IN = FloatArray(256) { b ->
            ln(max(R_MIN, srgbToLinear(b / 255f)))
        }

        /** ln(linear reflectance), quantised over [LOG_MIN, 0] -> sRGB byte. */
        private val LOG_OUT = ByteArray(LOG_STEPS) { k ->
            val l = LOG_MIN + k / LOG_OUT_SCALE
            val lin = exp(l)
            (linearToSrgb(lin) * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
        }

        private fun srgbToLinear(c: Float): Float =
            if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)

        private fun linearToSrgb(c: Float): Float =
            if (c <= 0.0031308f) c * 12.92f else 1.055f * c.pow(1f / 2.4f) - 0.055f

        private fun smooth(e0: Float, e1: Float, x: Float): Float {
            val t = clamp((x - e0) / (e1 - e0), 0f, 1f)
            return t * t * (3f - 2f * t)
        }

        private fun hash(x: Int, y: Int): Float {
            var h = x * 374761393 + y * 668265263
            h = (h xor (h ushr 13)) * 1274126177
            h = h xor (h ushr 16)
            return (h and 0xFFFF) / 65535f
        }

        private fun valueNoise(x: Float, y: Float): Float {
            val fx = floor(x)
            val fy = floor(y)
            val ix = fx.toInt()
            val iy = fy.toInt()
            var tx = x - fx
            var ty = y - fy
            tx = tx * tx * (3f - 2f * tx)
            ty = ty * ty * (3f - 2f * ty)
            val a = hash(ix, iy)
            val b = hash(ix + 1, iy)
            val c = hash(ix, iy + 1)
            val d = hash(ix + 1, iy + 1)
            val top = a + (b - a) * tx
            val bot = c + (d - c) * tx
            return top + (bot - top) * ty
        }
    }
}
