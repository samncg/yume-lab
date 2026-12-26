package com.yume.app.engine

/**
 * Raw input from the canvas view. Coordinates are in screen space; the render
 * thread maps them into document space using the live view transform, which is
 * both correct for queued events and keeps gesture maths off the UI thread.
 */
sealed interface InputEvent {

    data class Down(
        val pointerId: Int,
        val x: Float,
        val y: Float,
        val pressure: Float,
        val tilt: Float,
        val stylus: Boolean,
        val eraserButton: Boolean,
        /** Pen azimuth in radians (AXIS_ORIENTATION), for tilt-following stamps. */
        val orientation: Float = 0f,
        /** When the pen landed (ns, the uptime clock), or 0. */
        val timeNs: Long = 0L,
        /** The zoom the stroke was drawn at, where a gesture has changed it since; or 0. */
        val viewScale: Float = 0f
    ) : InputEvent

    data class Move(
        val pointerId: Int,
        val xs: FloatArray,
        val ys: FloatArray,
        val pressures: FloatArray,
        val tilt: Float,
        val orientation: Float = 0f,
        /** When each point was sampled (ns, the uptime clock), or null when it was not a pen or finger. */
        val times: LongArray? = null,
        /**
         * The samples as the pen reported them, four numbers each: x, y (not
         * steadied, as [xs] and [ys] are), tilt and orientation. Strokes are
         * painted from these ([com.yume.app.input.InkPath]).
         */
        val pen: FloatArray? = null
    ) : InputEvent

    data class Up(
        val pointerId: Int,
        /** When the pen left (ns, the clock of [Down.timeNs]), or 0. */
        val timeNs: Long = 0L
    ) : InputEvent

    /** Two-finger pan/zoom/rotate. */
    data class Gesture(
        val focusX: Float,
        val focusY: Float,
        val scaleFactor: Float,
        val angleDelta: Float,
        val panX: Float,
        val panY: Float,
        /** First event of a new multi-finger gesture. */
        val first: Boolean = false
    ) : InputEvent

    /** Multi-finger tap: 2 = undo, 3 = redo, 4 = toggle interface. */
    data class Tap(val fingers: Int) : InputEvent

    data class Hover(
        val x: Float, val y: Float, val visible: Boolean,
        val tilt: Float = 0f, val orientation: Float = 0f
    ) : InputEvent

    data class PickStart(val x: Float, val y: Float) : InputEvent
    data class PickMove(val x: Float, val y: Float) : InputEvent
    data object PickEnd : InputEvent

    /**
     * The stylus/finger has been held still at the end of a stroke: snap the
     * stroke to a straight line (Procreate's QuickShape).
     */
    data object QuickShape : InputEvent

    /**
     * A finger is held down ([on]) while the pen holds a snapped shape: it
     * turns perfect, a circle, a square, a line at a round angle.
     */
    data class PerfectShape(val on: Boolean) : InputEvent

    /** Drops the in-progress stroke (long press eyedropper, cancel). */
    data object CancelStroke : InputEvent
}
