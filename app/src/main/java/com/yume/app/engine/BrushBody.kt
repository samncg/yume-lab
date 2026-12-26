package com.yume.app.engine

import kotlin.math.max
import kotlin.math.min

/**
 * How the tip of a brush takes to the paper, bends and leaves it. Worked out
 * from the brush's own settings, so brushes people made or changed behave like
 * the one they started from. Used by live strokes only.
 *
 * A pen's nib is stiff: it opens and closes a little with the pressure. A
 * pointed brush lands on its point, spreads as it is pressed, keeps its spread
 * for a moment when the pressure goes, and leaves in a point again. A flat
 * brush is a row of hairs that land and leave one by one, and it swings round
 * a corner behind the hand instead of snapping to the new direction.
 */
internal class BrushBody private constructor(
    /** 0 a stiff nib .. 1 long soft hair: how slowly the spread follows the pressure. */
    val hair: Float,
    /** Width of the first touch, as a share of the full width. */
    val lands: Float,
    /** Brush widths until the tip has opened. */
    val opens: Float,
    /** Brush widths over which a quick stroke closes at its end (0 = it leaves as it was pressed). */
    val closes: Float,
    /** Width where a quick stroke ends, as a share of the full width. */
    val leaves: Float,
    /** A flat row of hairs. */
    val row: Boolean,
    /** Comes to a point: a press without a stroke leaves a drop, not a disc. */
    val pointed: Boolean
) {
    /** Brush widths over which a stroke closes that left at [quick] (0 slow .. 1 fast). */
    fun closing(quick: Float): Float = closes * (hair * 0.3f + (1f - hair * 0.3f) * quick)

    /** Width at the very end, for the same. A brush lifted slowly still draws its hairs together. */
    fun end(quick: Float): Float {
        val slow = 1f - 0.6f * hair
        return slow + (leaves - slow) * quick
    }

    companion object {
        /** The width [u] of the way (0 the end .. 1) into the closing stretch. */
        fun close(u: Float, quick: Float): Float {
            val v = u.coerceIn(0f, 1f)
            val round = 1f - (1f - v) * (1f - v)
            // A slow lift rounds off, a flick runs out in a long point. Both
            // leave the full width smoothly, without a shoulder.
            val long = v * (1.15f + v * (0.7f - 0.85f * v))
            return round + (long - round) * quick
        }

        /** The width [u] of the way (0 the first touch .. 1) into the opening stretch. */
        fun open(u: Float): Float {
            val v = 1f - u.coerceIn(0f, 1f)
            return 1f - v * v
        }

        fun of(b: BrushPreset): BrushBody {
            val s = b.pressureSize.coerceIn(0f, 1f)
            val lift = b.taperOut.coerceIn(0f, 1f)
            val nib = BrushBody(0f, 1f - 0.6f * s, 0.9f, 0f, 1f, row = false, pointed = false)
            if (b.category == BrushCategory.Eraser || b.group == "Airbrushing" || b.spacing >= 0.5f || b.sprayCount > 1) return nib
            if (b.category == BrushCategory.Smudge) {
                return BrushBody(0.4f, 1f - 0.6f * s, 0.9f, 0f, 1f, row = b.rotationMode == 1, pointed = false)
            }
            // A cut nib or a chisel marker: its edge makes the ends of the line.
            if (b.penLike && b.shapeId.isNotEmpty()) return BrushBody(0f, 1f, 1f, 0f, 1f, row = false, pointed = false)
            val round = b.shapeId.isEmpty() && b.rotationMode == 0
            val hairy = b.realPaint || b.wetMix > 0.001f || b.bleeds || b.group in PAINT
            return when {
                // Ink, sumi and script brushes, a crow quill: all size from pressure.
                round && s >= 0.85f -> BrushBody(1f, 0.1f, 1.5f, max(2.8f, lift * 3f), 0.05f, row = false, pointed = true)
                b.rotationMode == 1 && !b.penLike -> BrushBody(0.6f, 0.92f, 0.5f, 0f, 1f, row = true, pointed = false)
                hairy -> BrushBody(0.7f, 1f - 0.75f * min(1f, s * 1.3f), 1.0f, 1.2f * s, 0.35f, row = false, pointed = false)
                // Pens and pencils.
                else -> BrushBody(
                    0f, 1f - 0.8f * s, 0.9f + 0.4f * s, max(2.4f * s, if (b.penLike) lift * 3f else 0f), 1f - 0.92f * s,
                    row = false, pointed = false
                )
            }
        }

        private val PAINT = setOf("Painting", "Real Paint", "Acrylic", "Watercolour")
    }
}
