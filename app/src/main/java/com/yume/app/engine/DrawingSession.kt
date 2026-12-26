package com.yume.app.engine

import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class AdjustmentKind(val label: String) {
    Hue("Hue"),
    Saturation("Saturation"),
    Brightness("Brightness"),
    Blur("Blur"),
    Noise("Noise"),
    Sharpen("Sharpen"),
    MotionBlur("Motion blur"),
    Curves("Curves"),
    Levels("Levels"),
    ColorBalance("Colour balance"),
    GradientMap("Gradient map"),
    Posterize("Posterize"),
    Threshold("Threshold"),
    Bloom("Bloom"),
    Glitch("Glitch"),
    Halftone("Halftone"),
    Aberration("Chromatic aberration"),
    Mosaic("Mosaic"),
    LineArt("Extract line art"),
    Glow("Glow"),
    LensFlare("Lens flare"),
    Clouds("Clouds"),
    Anime("Anime background");

    /** Effects run by the exact chunked kernels (preview and Apply alike). */
    val isEffect: Boolean get() = this == Bloom || this == Glitch || this == Halftone || this == Aberration ||
        this == Mosaic || this == LineArt || this == Glow || this == LensFlare || this == Clouds || this == Anime

    /** Driven by a lookup table built from the panel's editor, not the amount. */
    val isTone: Boolean get() = this == Curves || this == Levels || this == ColorBalance || this == GradientMap ||
        this == Posterize || this == Threshold
}

data class LayerSnapshotData(
    val name: String,
    /** Pixels when resident; null for a layer that is still on disk. */
    val bitmap: Bitmap?,
    val opacity: Float,
    val blend: LayerBlend,
    val visible: Boolean,
    val alphaLock: Boolean,
    val id: Long = 0L,
    /** Fills follow this layer's lines (Procreate's reference layer). */
    val reference: Boolean = false,
    val revision: Int = 0,
    val locked: Boolean = false,
    val clipping: Boolean = false,
    val mask: Bitmap? = null,
    val maskFile: File? = null,
    val maskEnabled: Boolean = true,
    val groupId: Long = 0L,
    /** A cel not on the current frame: visible, but not drawn now. */
    val offFrame: Boolean = false,
    /** Source file for a non-resident layer, so it can be saved without decoding. */
    val file: File? = null,
    /** Resident sparse store that still needs assembling for a PNG write. */
    val sparse: TileStore? = null,
    /** Resident sparse mask that still needs assembling for a PNG write. */
    val maskSparse: TileStore? = null,
    /** The layer's live store (dense or sparse), for whole-document copies. */
    val store: TileStore? = null,
    val maskStore: TileStore? = null,
    /** A text layer's words and look, so it opens editable. */
    val text: TextSpec? = null
)

/** Frames a new animation starts with (one second at 12 fps). */
const val DEFAULT_FRAMES = 12

/** Onion skins are drawn from a picture this big (long edge). */
private const val ONION_MAX_PX = 1600f

/** Playback frames: all of them fit in about this much memory, each between these sizes. */
private const val PLAY_BUDGET_BYTES = 300L * 1024 * 1024
/** The 3D scene's long edge when it is placed on a layer. */
const val SCENE_LAYER_PX = 4096
/** Steps of 3D undo kept. */
const val SCENE_UNDO_MAX = 100
private const val PLAY_MIN_PX = 320
private const val PLAY_MAX_PX = 1600

data class GroupSnapshotData(
    val id: Long,
    val name: String,
    val opacity: Float,
    val blend: LayerBlend,
    val visible: Boolean,
    val locked: Boolean,
    val expanded: Boolean,
    /** An animation folder (its layers are cels). */
    val animated: Boolean = false,
    /** Its timeline: (frame, index of the cel in the layer list; -1 = blank). */
    val celKeys: List<Pair<Int, Int>> = emptyList()
)

data class DocumentSnapshot(
    val title: String,
    val width: Int,
    val height: Int,
    val background: Int,
    val activeIndex: Int,
    val layers: List<LayerSnapshotData>,
    val groups: List<GroupSnapshotData> = emptyList(),
    val symmetryX: Boolean = false,
    val symmetryY: Boolean = false,
    val symmetryXPos: Float = -1f,
    val symmetryYPos: Float = -1f,
    /** [DrawingEngine.extrasJson]: guides, radial symmetry and later settings. */
    val extras: String = "",
    /**
     * Runs a block that reads sparse layer tiles on the thread that owns the
     * engine (the render thread while it runs), so a save never mutates tile
     * maps (evicted-tile loads) concurrently with painting. Returns false when
     * the owner did not run it in time; the caller then keeps the old file.
     */
    val onOwner: (() -> Unit) -> Boolean = { it(); true },
    /**
     * Draws the document as it looks (groups, clipping, masks, blend modes)
     * scaled to fit [maxPx], from the live composite. Owner thread only; null
     * when the composite is not the plain document (solo view, live preview).
     */
    val composeThumb: ((maxPx: Int) -> Bitmap?)? = null,
    /** Journal slot of each layer's store / mask store (-1 = none), by index. */
    val slots: IntArray = IntArray(0),
    val maskSlots: IntArray = IntArray(0)
)

/** One autosave's worth of journal data, captured on the owner thread. */
class JournalBatch(
    val snapshot: DocumentSnapshot,
    val changes: List<TileJournal.Change>
)

/** One persisted history step (pixel edits only). */
data class PersistedHistoryEntry(
    val actionId: Long,
    val label: String,
    val kind: EditKind,
    val detail: String,
    val swatch: Int,
    val layerIndex: Int,
    val rect: Rect,
    /** Rectangle form (dense edits): the region before and after. */
    val before: Bitmap?,
    val after: Bitmap?,
    val mask: Boolean = false,
    /**
     * Tile form (sparse edits of any size, 8K included): only the changed
     * tiles' crops, as the in-memory step holds them. Null for rectangle form.
     */
    val tiles: List<PersistedTile>? = null,
    val tileSize: Int = 0,
    /**
     * A layer-structure step (add, order, properties, groups): its before
     * and after states as JSON (layers and groups by id). Null for pixels.
     */
    val structure: String? = null,
    /** The layer's id (pixel steps), so a restored step finds its layer even if the order changed. */
    val layerId: Long = -1L,
    /** The step's files are already on disk from an earlier save: only its record is rewritten. */
    val reused: Boolean = false,
    /** What the step did to its layer's text ([TextChange]), as JSON. */
    val text: String? = null
)

/** One changed tile of a persisted step; a null crop means the tile was empty. */
class PersistedTile(
    val tx: Int,
    val ty: Int,
    val clip: Rect,
    val before: Bitmap?,
    val after: Bitmap?,
    /**
     * A crop that is a whole flat tile is kept as its raw pixel value
     * (-1 when not): no 256 KB copy and no file, and it comes back as the
     * shared solid it was. A whole-canvas fill at 16K is 4096 such tiles.
     */
    val beforeSolid: Long = -1L,
    val afterSolid: Long = -1L,
    /** Loaded history: the crop's saved PNG, decoded only when needed. */
    val beforeFile: java.io.File? = null,
    val afterFile: java.io.File? = null,
    /**
     * A step too big to copy at once: the saver reads each crop here when it
     * writes it (true = before), an owned bitmap or null for an empty tile.
     * Throws when the step can no longer be read (it left the history).
     */
    val fetch: ((Boolean) -> Bitmap?)? = null
)

data class PersistedHistory(
    val appliedCount: Int,
    val entries: List<PersistedHistoryEntry>
)

/**
 * Bridges the UI (main thread) and the drawing engine (render thread).
 *
 * UI gestures go into [inputs], UI commands into [commands]; the render loop
 * drains both, mutates the document and publishes an immutable
 * [EditorUiState] snapshot back to Compose.
 */
class DrawingSession(
    val documentId: String,
    var title: String,
    val engine: DrawingEngine,
    val history: History
) {
    val view = ViewTransform()

    /** The 3D scene is being worked on: one-finger touches act on it. */
    @Volatile var sceneEditing = false
        private set
    /** One-finger touches go to the 3D scene. */
    val sceneTouch: Boolean get() = sceneEditing && engine.scene3d.visible
    @Volatile var sceneAccent: Int = 0xFF6FA8E8.toInt()
    /** Screen pixels per dp, for the size of the handles. */
    internal var sceneDp = android.content.res.Resources.getSystem().displayMetrics.density

    /** Text layers and speech balloons: made and edited in place. */
    internal val text = TextEditor(
        engine = engine,
        scale = { view.scale },
        dp = { sceneDp },
        push = { history.push(it) },
        pushStructure = { before, label, kind -> pushStructural(before, label, kind) },
        changed = { requestState() }
    )
    /** The touch that moves a handle of the open text, or the text itself. */
    private var textGrab = 0
    private var textMoved = false
    private var textGrabX = 0f
    private var textGrabY = 0f
    /** Which of the text's colours a colour picked now belongs to. */
    @Volatile var textColorTarget = TextColorTarget.Text
        private set
    private val sceneOverlay = SceneOverlay { wakeListener?.invoke() }
    private val sceneGizmo = SceneGizmo()
    internal val sceneEditor = SceneEditor(
        view = ::sceneView,
        get = { engine.scene3d },
        set = { engine.scene3d = it },
        record = { recordScene(it, engine.scene3d, null); sceneUndoGroup = null }
    )

    /** The 3D scene's undo and redo (see setSceneInternal); first, as the first UI state reads them. */
    private val sceneUndo = ArrayList<Scene3D>()
    private val sceneRedo = ArrayList<Scene3D>()

    /** Largest legacy rectangle we are willing to materialise for one history
     * entry when persisting a sparse edit (before + after). */
    private val PERSIST_PATCH_BUDGET = 64L * 1024L * 1024L

    // The settings of each Effects-panel insert (manga lines, materials,
    // frames), kept while the session lasts; the panel shows them again when
    // it reopens. Declared before anything builds the UI state.
    @Volatile private var mangaParams = MangaParams()
    @Volatile private var materialParams = MaterialParams()
    @Volatile private var framesLayout = FramesLayout.presets[0].second

    /** What the panel wants previewed (null: nothing); taken up once per frame. */
    @Volatile private var insertRequested: InsertKind? = null
    @Volatile private var insertDirty = false

    // Background removal state, read by buildState (so declared before _uiState).
    private var cutOut: CutOutState? = null
    @Volatile private var cutOutPhase = CutOutPhase.None
    @Volatile private var cutOutModel: com.yume.app.ai.AiModel? = null
    @Volatile private var cutOutError: String? = null
    @Volatile private var cutOutNote: String? = null
    @Volatile private var cutOutSettings = com.yume.app.ai.BgSettings()
    /** 0 off (fingers pan), 1 paint keep marks, 2 paint remove marks. */
    @Volatile var cutOutBrush = 0
        private set
    /** Mark brush radius in screen px. */
    @Volatile var cutOutBrushSize = 28f
        private set
    private val _uiState = MutableStateFlow(EditorUiState(loaded = true, title = title))
    val uiState: StateFlow<EditorUiState> = _uiState.asStateFlow()

    internal val commands = ConcurrentLinkedQueue<() -> Unit>()
    internal val inputs = ConcurrentLinkedQueue<InputEvent>()

    @Volatile
    var wakeListener: (() -> Unit)? = null

    // ---- state written on the UI thread, read on the render thread ----
    @Volatile var tool: Tool = Tool.Brush
    @Volatile var category: BrushCategory = BrushCategory.Brush
    @Volatile var presets: List<BrushPreset> = BrushLibrary.defaults
    @Volatile var activePresetId: String = "studio-pen"
    @Volatile var color: Int = Color.BLACK
    @Volatile var fingerPaint: Boolean = true
    @Volatile var selectionShape: SelectionShape = SelectionShape.Lasso
    @Volatile var selectionOp: SelectionOp = SelectionOp.Replace
    @Volatile var chromeVisible: Boolean = true
    @Volatile var assist: Float = 0.3f
    @Volatile var quickShapeEnabled: Boolean = true
    @Volatile var colorMode: ColorMode = ColorMode.Wheel
    @Volatile var harmony: Harmony = Harmony.Complementary

    /** Sample the active layer instead of the flattened composite. */
    @Volatile var eyedropperLayerOnly: Boolean = false

    /**
     * Colour tolerance for the automatic (magic wand) selection: the largest
     * per-channel difference still selected, 1..[TOLERANCE_MAX] (255 takes
     * everything, so soft stroke edges can be included).
     */
    @Volatile var wandTolerance: Int = 30

    // Paint bucket / ColorDrop (Stage 4.1).
    @Volatile var fillTolerance: Int = 30
    @Volatile var fillLayerOnly: Boolean = false
    @Volatile var fillSelection: Boolean = true
    @Volatile var fillExpand: Int = 1
    /** Gap closing for fills, in document px (0: off). */
    @Volatile var fillGap: Int = 0

    // Clone tool: where it copies from (document px; NaN until set), and the
    // source's offset from the brush, fixed by the first stroke after the
    // source is set and kept for the strokes after it (aligned cloning).
    @Volatile var cloneSourceX = Float.NaN
    @Volatile var cloneSourceY = Float.NaN
    private var cloneDx = Float.NaN
    private var cloneDy = Float.NaN
    /** Clone what is shown (all layers) rather than the current layer. */
    @Volatile var cloneAllLayers = false

    /** Direction of the motion blur adjustment, in degrees. */
    @Volatile var motionAngle: Float = 0f

    fun chooseMotionAngle(deg: Float) {
        motionAngle = deg
        requestState()
    }

    /** Pixels an adjustment reads beyond what it writes (0 = per pixel). */
    private fun haloOf(kind: AdjustmentKind): Int = when (kind) {
        AdjustmentKind.Blur -> blurHalo
        AdjustmentKind.Sharpen -> 2
        AdjustmentKind.MotionBlur -> MOTION_MAX_RADIUS + 1
        // Effects: the widest any of their settings can reach on this canvas
        // (the settings may change while the preview runs).
        AdjustmentKind.Bloom, AdjustmentKind.Glitch, AdjustmentKind.Halftone,
        AdjustmentKind.Aberration, AdjustmentKind.Mosaic, AdjustmentKind.Glow, AdjustmentKind.Anime ->
            Kernels.maxEffectHalo(kind, engine.width, engine.height)
        else -> 0
    }

    // Gradient tool (Stage 4.1).
    @Volatile var gradientKind: Gradients.Kind = Gradients.Kind.Linear
    /** End colour. Defaults to transparent, i.e. "fade out the current colour". */
    @Volatile var gradientSecond: Int = 0x00FFFFFF
    /** Drag guide shown while placing a gradient: x0, y0, x1, y1 in document px. */
    @Volatile var gradientGuide: FloatArray? = null

    /** Notified whenever the brush library changes so it can be persisted. */
    var onPresetsChanged: ((List<BrushPreset>) -> Unit)? = null
    /** Surfaces a message (such as a memory guard) to the editor UI. */
    @Volatile var onMessage: ((String) -> Unit)? = null
    /** Screen pixels taken by the toolbar, used when fitting the canvas. */
    @Volatile var chromeTopInset: Float = 0f
    @Volatile private var stateDirty: Boolean = true

    val recentColors = ArrayList<Int>()
    val palette = ArrayList(EditorUiState.defaultPalette)

    // ---- render-thread only ----
    private val painter = StrokePainter(engine)

    private val _busy = kotlinx.coroutines.flow.MutableStateFlow(false)
    /** A long operation (undo/redo, adjustment, transform, merge…) is running. */
    val busy: kotlinx.coroutines.flow.StateFlow<Boolean> = _busy

    private inline fun <T> working(block: () -> T): T {
        _busy.value = true
        try {
            return block()
        } finally {
            _busy.value = false
        }
    }

    /**
     * Runs [block] so the user can stop it from the working card. On a cancel
     * [onCancel] puts back whatever was already changed. False when cancelled.
     */
    private inline fun cancellable(onCancel: () -> Unit, block: () -> Unit): Boolean {
        OpCancel.arm()
        try {
            block()
            return true
        } catch (e: OperationCancelled) {
            runCatching(onCancel)
            onMessage?.invoke("Cancelled")
            requestState()
            return false
        } finally {
            OpCancel.disarm()
        }
    }

    /**
     * Where the pen is predicted to be a few ms ahead (view px), drawn as the
     * stroke's leading tip until the real samples arrive. Set by the view.
     */
    @Volatile var predictedTip: FloatArray? = null

    /** The stroke painter, for harness timings. */
    internal fun painterForDebug(): StrokePainter = painter

    /** True while a brush / eraser / smudge stroke is being painted. */
    val strokeInProgress: Boolean get() = painter.isActive

    /**
     * The brush cursor while a stroke is live: x, y and dab diameter in
     * document px, following pressure, tilt and the start taper. Null when no
     * stroke is in progress.
     */
    fun liveCursor(): FloatArray? {
        if (!painter.isActive || painter.liveSize <= 0f) return null
        return floatArrayOf(painter.liveX, painter.liveY, painter.liveSize)
    }

    /** Adjustments apply to every visible, unlocked layer instead of the active one. */
    @Volatile var adjustAllLayers: Boolean = false

    fun chooseAdjustAllLayers(all: Boolean) {
        if (all == adjustAllLayers) return
        // The live preview belongs to one scope: start over in the new one.
        post { cancelAdjustmentInternal() }
        adjustAllLayers = all
        requestState()
    }

    /** Renames the document (shown in the editor; written with the next save). */
    fun renameDocument(name: String) = post {
        title = name
        requestState()
    }
    private var transform: TransformSession? = null
    private var strokeLayer: Layer? = null
    private var strokePreset: BrushPreset? = null
    @Volatile private var quickShaping = false
    /** The pen holds a stroke that snapped to a shape, and can still change it. */
    val shapeHeld: Boolean get() = quickShaping
    private var qsPerfect = false
    // The freehand stroke's points, for QuickShape recognition (doc px).
    private var qsXs = FloatArray(512)
    private var qsYs = FloatArray(512)
    private var qsCount = 0
    private var qsPressureSum = 0f
    private var qsPressureCount = 0
    /** The recognised shape, and where the pen was when it snapped. */
    private var qsShape: ShapePath? = null
    private var qsAnchorX = 0f
    private var qsAnchorY = 0f
    private var qsCenterX = 0f
    private var qsCenterY = 0f
    private var qsPressure = 1f

    /** Liquify tool settings and engine. */
    @Volatile var liquifyMode: LiquifyMode = LiquifyMode.Push
        private set
    @Volatile var liquifySize: Float = 160f
        private set
    @Volatile var liquifyStrength: Float = 0.5f
        private set
    private val liquify by lazy { Liquify(engine) }
    private var liquifyLastX = 0f
    private var liquifyLastY = 0f

    /** Shape tool settings. */
    @Volatile var shapeKind: ShapeKind = ShapeKind.Ellipse
        private set
    @Volatile var shapePerfect: Boolean = false
        private set
    @Volatile var shapeSides: Int = 5
        private set
    private var shapeDragging = false
    private var strokeStartX = 0f
    private var strokeStartY = 0f
    private var strokeLastX = 0f
    private var strokeLastY = 0f

    private var selecting = false
    private var selectStartX = 0f
    private var selectStartY = 0f
    private var selectLastX = 0f
    private var selectLastY = 0f
    private var selectingPath: Path? = null

    private var movingSelection = false
    private var selectionMoveBase: Region? = null
    private var selectionMoveStartX = 0f
    private var selectionMoveStartY = 0f

    /** Auto (magic wand) selection: armed on down, run on tap-up only. */
    private var autoSelectPending = false
    private var autoSelectX = 0f
    private var autoSelectY = 0f
    /** True when the tap landed inside the selection, so a drag may move it. */
    private var autoSelectCanMove = false
    /** Where the finger landed, in screen pixels (zoom independent). */
    private var wandDownX = 0f
    private var wandDownY = 0f

    /** Open property edit (opacity drag) waiting to be committed to history. */
    private var propEditBefore: DocumentState? = null
    private var propEditTarget = 0L
    private var propEditLastMs = 0L
    private var propEditLabel = ""

    /**
     * Bumped whenever a persisted property changes without pushing history
     * (visibility, opacity, blend mode, order-free flags, symmetry, ...). It is
     * folded into [EditorUiState.documentVersion] so the debounced autosave
     * still lands these changes on disk.
     */
    private var propertyVersion = 0

    private fun touchProperties() {
        propertyVersion++
    }

    /** 0 = none, 1 = vertical axis, 2 = horizontal axis. */
    private var draggingGuide = 0
    /** Where a dragged guide / handle was, to put it back on a cancel. */
    private var dragRestoreX = 0f
    private var dragRestoreY = 0f
    private var transformDragStart: Any? = null
    /** The transform handle being dragged (distort corner / warp point), or -1. */
    private var draggingTransformHandle = -1
    /** Chosen transform mode; carried into each new transform. */
    private var transformMode = TransformMode.Free
    /** Fill / text: the touch that lands, acted on when it lifts. */
    private var tapPending = false
    private var tapX = 0f
    private var tapY = 0f

    private enum class GestureKind { Undecided, View, Content }
    /** How the current two-finger gesture is being read (transform tool). */
    private var gestureKind = GestureKind.Undecided
    private var gesturePan = 0f
    private var gestureScale = 1f
    private var gestureTurn = 0f

    private var draggingTransform = false
    private var dragLastDocX = 0f
    private var dragLastDocY = 0f

    private var picking = false

    private var adjustSnapshot: Bitmap? = null
    /** Sparse documents snapshot the tiles instead of the whole canvas. */
    private var adjustCapture: TileCapture? = null
    private var adjustBounds: Rect = Rect()
    /** True while an adjustment is being previewed, dense or sparse. */
    private val adjusting: Boolean get() = adjustSnapshot != null || adjustCapture != null || adjustKind != null

    /** Pixels the adjustment being previewed will rewrite (all layers counted). */
    @Volatile private var adjustPixels = 0L

    /** Expected duration of the operation running now, in ms (0 = unknown). */
    @Volatile var workEtaMs = 0L
        private set

    /**
     * About how long Apply will take for [kind], in seconds (0 when nothing
     * is being previewed). Learned from earlier applies on this device.
     */
    fun adjustEstimateSeconds(kind: AdjustmentKind): Float {
        val mp = adjustPixels / 1_000_000f
        if (mp <= 0f) return 0f
        var rate = synchronized(adjustRates) { adjustRates[kind] } ?: defaultRate(kind)
        if (kind == AdjustmentKind.MotionBlur) rate *= (0.25f + adjustAmount.coerceIn(0f, 1f) * 1.5f)
        return mp * rate
    }

    private fun defaultRate(kind: AdjustmentKind): Float = when (kind) {
        AdjustmentKind.Hue, AdjustmentKind.Saturation, AdjustmentKind.Brightness -> 0.02f
        AdjustmentKind.Blur -> 0.15f
        AdjustmentKind.Noise -> 0.04f
        AdjustmentKind.Sharpen -> 0.12f
        AdjustmentKind.MotionBlur -> 0.2f
        // Measured on a 3072 px canvas (tablet, 8 threads).
        AdjustmentKind.Bloom -> 0.1f
        AdjustmentKind.Halftone -> 0.065f
        AdjustmentKind.Aberration -> 0.06f
        AdjustmentKind.Glitch -> 0.03f
        AdjustmentKind.Mosaic -> 0.04f
        AdjustmentKind.LineArt -> 0.03f
        AdjustmentKind.Glow -> 0.1f
        AdjustmentKind.LensFlare -> 0.05f
        AdjustmentKind.Clouds -> 0.08f
        AdjustmentKind.Anime -> 0.15f
        else -> 0.03f
    }
    private var adjustKind: AdjustmentKind? = null
    private var adjustAmount = 0f
    private var adjustProxy: Bitmap? = null
    /** Unfiltered small copy of the layer the GPU previews filter (built once per adjustment). */
    private var adjustBase: Bitmap? = null
    private var adjustBaseKind: AdjustmentKind? = null
    /** Tiles the bake writes (a blur spreads 3 * radius past the content). */
    private var adjustWork: Rect = Rect()

    @Volatile private var pendingPreviewKind: AdjustmentKind? = null
    @Volatile private var pendingPreviewAmount = 0f
    @Volatile private var hasPendingPreview = false

    private var historyCacheVersion = -1
    private var historyCache: List<HistoryEntry> = emptyList()

    private val thumbs = HashMap<Long, Pair<Int, Bitmap>>()
    private val maskThumbs = HashMap<Long, Pair<Int, Bitmap>>()

    /** Preview path for an in-progress selection drag, in document space. */
    var selectionPreview: Path? = null
        private set

    var hoverX = 0f
        private set
    var hoverY = 0f
        private set
    var hoverVisible = false
        private set

    init {
        view.setDocument(engine.width, engine.height)
        engine.ensureLayer()
        history.onChanged = { requestState() }
        history.onPush = { noteTextPixels(it) }
        engine.beforeSnapshot = { text.commit() }
        engine.patchSpill = { history.spill }
        _uiState.value = buildState()
    }

    // ------------------------------------------------------------- plumbing

    fun post(block: () -> Unit) {
        commands.add(block)
        wakeListener?.invoke()
    }

    /** Next free journal slot (recovery sets it past the recovered ones). */
    var nextJournalSlot: Int = 0

    /**
     * Captures every sparse store's changes since the last autosave as journal
     * records, plus a snapshot of the document structure (owner thread).
     * [isNew] tells whether a store has no base PNG yet (then it is dumped in
     * full). Returns null when the document cannot be journaled (a dense layer)
     * or the batch would be larger than [maxBytes]; the caller then does a full
     * save instead.
     */
    fun collectJournal(isNew: (layerId: Long, mask: Boolean) -> Boolean, maxBytes: Long): JournalBatch? {
        val changes = ArrayList<TileJournal.Change>()
        var bytes = 0L
        for (l in engine.layers) {
            for (mask in listOf(false, true)) {
                val st = (if (mask) l.maskTiles else l.tiles) ?: continue
                val sp = st as? SparseTileStore ?: return null
                var full = false
                if (sp.journalSlot < 0) {
                    sp.journalSlot = nextJournalSlot++
                    full = isNew(l.id, mask)
                } else if (isNew(l.id, mask) && sp.journalHasChanges()) {
                    full = false
                }
                if (!full && !sp.journalHasChanges()) continue
                if (!full && !sp.isResident) continue
                val got = sp.journalCollect(sp.journalSlot, full, changes, maxBytes - bytes)
                // Over the budget: no journal this time, a full save instead
                // (the store keeps its pending changes for it).
                if (got < 0L) return null
                bytes += got
                if (bytes > maxBytes) return null
            }
        }
        val snap = snapshotNow()
        return JournalBatch(snap, changes)
    }

    /** Takes the pending journal state of every sparse store (before a full save). */
    fun journalTakeAll(): List<Pair<SparseTileStore, Pair<Set<Long>, Boolean>>> {
        val out = ArrayList<Pair<SparseTileStore, Pair<Set<Long>, Boolean>>>()
        for (l in engine.layers) {
            for (st in listOf(l.tiles, l.maskTiles)) {
                val sp = st as? SparseTileStore ?: continue
                out.add(sp to sp.journalTake())
            }
        }
        return out
    }

    /** The render thread while a renderer drives this session, else null. */
    @Volatile var ownerThread: Thread? = null

    /**
     * Runs [block] on the owner thread and waits (at most [timeoutMs]). Inline
     * when called on the owner or when no renderer is attached (harness, or
     * after the renderer stopped).
     */
    fun runOnOwner(timeoutMs: Long = 30_000L, block: () -> Unit): Boolean {
        val owner = ownerThread
        if (owner == null || owner === Thread.currentThread()) {
            block()
            return true
        }
        val latch = CountDownLatch(1)
        val claimed = java.util.concurrent.atomic.AtomicBoolean(false)
        var error: Throwable? = null
        post {
            if (claimed.compareAndSet(false, true)) {
                try {
                    block()
                } catch (t: Throwable) {
                    error = t
                } finally {
                    latch.countDown()
                }
            }
        }
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (!latch.await(50L, TimeUnit.MILLISECONDS)) {
            // The renderer stopped before it ran the block: run it here. The
            // claim makes sure it runs exactly once either way.
            if (ownerThread == null && claimed.compareAndSet(false, true)) {
                return runCatching(block).isSuccess
            }
            if (System.nanoTime() > deadline) return false
        }
        return error == null
    }

    private var lastInputAt = 0L

    /**
     * When painting last fell behind the pen (uptime ms): QuickShape waits
     * until the stroke on screen has caught up, then for its hold.
     */
    @Volatile var backlogAt = 0L

    fun pushInput(event: InputEvent) {
        // Time spent: the gaps between inputs, except long pauses.
        val now = android.os.SystemClock.uptimeMillis()
        val gap = now - lastInputAt
        if (lastInputAt > 0L && gap in 0L until ACTIVE_GAP_MS) engine.activeMs += gap
        lastInputAt = now
        // A move carrying many points (a fast finger or pen batches them) is
        // queued point by point: each point is painted on its own either
        // way, and the render loop can then draw a frame between them
        // instead of only after the whole batch (with a huge brush one batch
        // could take a fifth of a second).
        if (event is InputEvent.Move && event.xs.size > 1) {
            for (i in event.xs.indices) {
                inputs.add(
                    InputEvent.Move(
                        event.pointerId, floatArrayOf(event.xs[i]), floatArrayOf(event.ys[i]),
                        floatArrayOf(event.pressures[i]), event.tilt, event.orientation,
                        event.times?.let { t -> longArrayOf(t[i]) },
                        event.pen?.copyOfRange(i * 4, i * 4 + 4)
                    )
                )
            }
        } else {
            inputs.add(event)
        }
        wakeListener?.invoke()
    }

    fun requestState() {
        stateDirty = true
        wakeListener?.invoke()
    }

    /** Whether the active brush is a drawing instrument (gets ink previews). */
    val activeIsPen: Boolean get() = activePreset.penLike

    private val activePreset: BrushPreset
        get() = presets.firstOrNull { it.id == activePresetId } ?: presets.first()

    /**
     * The preset the hover cursor previews: the painting tools only (a
     * selection or fill cursor stays a plain ring).
     */
    val cursorPreset: BrushPreset?
        get() = if (tool == Tool.Brush || tool == Tool.Eraser || tool == Tool.Smudge || tool == Tool.Clone) activePreset else null

    @Volatile var hoverTilt = 0f
        private set
    @Volatile var hoverOrientation = 0f
        private set
    @Volatile var hoverDirection = 0f
        private set
    private var hoverDirX = 0f
    private var hoverDirY = 0f

    /** The dab the next stroke lays down at the lowest pressure, where the pen hovers. */
    fun cursorDab(): StrokePainter.CursorDab? {
        val p = cursorPreset ?: return null
        return StrokePainter.cursorDab(p, hoverTilt, hoverOrientation, hoverDirection)
    }

    /** Brush diameter in document pixels, used for the hover cursor. */
    val brushSize: Float get() = activePreset.size
    val brushOpacity: Float get() = activePreset.opacity

    val transformActive: Boolean get() = transform != null

    /** The live transform's matrix values (harness checks), or null. */
    fun transformValues(): FloatArray? = transform?.let { t -> FloatArray(9).also { t.matrix.getValues(it) } }

    private fun presetsOf(category: BrushCategory): List<BrushPreset> {
        val filtered = presets.filter { it.category == category }
        return filtered.ifEmpty { presets }
    }

    // ------------------------------------------------------- render loop API

    fun runCommands() {
        while (true) {
            val cmd = commands.poll() ?: break
            workSince = android.os.SystemClock.uptimeMillis()
            try {
                cmd()
            } catch (t: Throwable) {
                android.util.Log.e("Yume", "command failed", t)
            } finally {
                workSince = 0L
            }
        }
    }

    /**
     * When the command or input event the render thread is running started
     * (0 when idle). Moves while drawing are left out: they are the stroke
     * itself, never a wait. The editor shows its working card from this, so
     * every slow tool (fill, auto-select, shapes, transform…) gets it.
     */
    @Volatile private var workSince = 0L

    /** How long the current piece of work has been running, in ms. */
    fun workingMillis(now: Long = android.os.SystemClock.uptimeMillis()): Long {
        val s = workSince
        return if (s == 0L) 0L else now - s
    }

    /** How the stroke being painted looks as plain ink (fixed when it starts: switching tools or colours mid-stroke changes nothing). */
    class LiveInk(val eraser: Boolean, val color: Int, val opacity: Float)

    /** The stroke being painted, for [pendingInk]'s preview; null for smudge. */
    @Volatile var liveInk: LiveInk? = null
        private set

    /**
     * How strokes still waiting in the queue (drawn after the one being
     * painted) will look: the tool as it is now, since that is what paints
     * them. Null when the tool does not lay down ink.
     */
    fun queuedInk(): LiveInk? = if (!activePreset.penLike || sceneTouch) null else when (tool) {
        Tool.Brush -> LiveInk(false, color, brushOpacity)
        Tool.Eraser -> LiveInk(true, color, brushOpacity)
        else -> null
    }

    /**
     * The pen's points not painted yet (screen px, x/y pairs into [out]),
     * oldest first: the rest of the stroke being painted, then any strokes
     * drawn after it that wait in the queue. A NaN x starts a queued stroke
     * at the point after it. Owner thread. Returns the count of pairs.
     */
    fun pendingInk(out: FloatArray, queued: Boolean = true): Int {
        var n = 0
        // Collecting the current stroke (only while it is being painted).
        var inStroke = painter.isActive
        var segStart = 0
        var full = false
        fun put(x: Float, y: Float) {
            if (n * 2 + 1 >= out.size) { full = true; return }
            out[n * 2] = x
            out[n * 2 + 1] = y
            n++
        }
        fun add(e: InputEvent) {
            when (e) {
                is InputEvent.Move -> if (inStroke) for (i in e.xs.indices) put(e.xs[i], e.ys[i])
                is InputEvent.Down -> if (queued && !inStroke) {
                    segStart = n
                    put(Float.NaN, 0f)
                    put(e.x, e.y)
                    inStroke = true
                }
                is InputEvent.Up -> inStroke = false
                InputEvent.CancelStroke -> {
                    // A touch that became a gesture: its ink never lands.
                    if (inStroke && segStart < n && out[segStart * 2].isNaN()) n = segStart
                    inStroke = false
                }
                else -> {}
            }
        }
        for (e in splitMoves) { add(e); if (full) return n }
        for (e in inputs) { add(e); if (full) return n }
        return n
    }

    /** Harness: measure the live-painting tip cache outside the render loop. */
    @Volatile var fastDabsForTest = false

    /** The rest of a long move, painted a few dabs per render-loop turn. */
    private val splitMoves = ArrayDeque<InputEvent>()
    private var lastInX = Float.NaN
    private var lastInY = Float.NaN

    /**
     * Live painting only: a move far from the previous point (a fast finger
     * over a zoomed-out 8K canvas with a huge brush can be a dozen dabs of
     * 900 px, a fifth of a second) is cut into pieces of a few dabs along the
     * same line, so a frame is drawn between them. The first piece is
     * returned; the rest wait in [splitMoves].
     */
    private fun splitLongMove(event: InputEvent): InputEvent {
        when (event) {
            is InputEvent.Down -> { lastInX = event.x; lastInY = event.y; return event }
            is InputEvent.Move -> {}
            else -> return event
        }
        val x1 = event.xs.last()
        val y1 = event.ys.last()
        val x0 = lastInX
        val y0 = lastInY
        lastInX = x1
        lastInY = y1
        if (event.xs.size != 1 || !strokeInProgress || x0.isNaN() || !painter.isActive) return event
        // Painted from the pen's own samples: the painter stops for a frame by itself.
        if (painter.pathOn) return event
        // The stroke's own brush: the tool may have changed since it started.
        val preset = strokePreset ?: return event
        // Screen px per piece: about four dabs at the brush's full size.
        val dabDoc = preset.size * kotlin.math.max(0.02f, preset.spacing)
        val pieceScreen = kotlin.math.max(6f, dabDoc * 4f * view.scale)
        val dist = kotlin.math.hypot(x1 - x0, y1 - y0)
        val pieces = kotlin.math.ceil(dist / pieceScreen).toInt()
        if (pieces <= 1) return event
        val p1 = event.pressures[0]
        val first = InputEvent.Move(event.pointerId, floatArrayOf(x0 + (x1 - x0) / pieces), floatArrayOf(y0 + (y1 - y0) / pieces), floatArrayOf(p1), event.tilt, event.orientation)
        for (k in pieces downTo 2) {
            val f = k / pieces.toFloat()
            splitMoves.addFirst(
                InputEvent.Move(event.pointerId, floatArrayOf(x0 + (x1 - x0) * f), floatArrayOf(y0 + (y1 - y0) * f), floatArrayOf(p1), event.tilt, event.orientation)
            )
        }
        return first
    }

    /**
     * Pan / zoom while painting still trails the pen: the two-finger gesture
     * waits behind the stroke's unpainted points in the queue, so the view
     * froze until a big stroke finished. Gestures queued behind such a
     * backlog are applied at once instead. The points before them are in
     * screen space as the old view showed it, so each is carried over to
     * where the same document point sits in the new view; they then paint
     * exactly where they would have. Returns whether the view changed.
     */
    private fun hoistGestures(): Boolean {
        if (transform != null) return false
        var changed = false
        while (true) {
            var gesture: InputEvent.Gesture? = null
            var before = 0
            var downs = 0
            for (e in inputs) {
                if (e is InputEvent.Gesture) { gesture = e; break }
                if (e is InputEvent.Tap) {
                    // An undo tap behind the stroke still being painted: the
                    // stroke goes now instead of after it is fully painted.
                    if (e.fingers != 2 || downs > 0 || !painter.isActive) return changed
                    splitMoves.clear()
                    repeat(before) { inputs.poll() }
                    inputs.poll() // the tap
                    dropLiveStroke()
                    return true
                }
                if (e is InputEvent.Down) downs++
                when (e) {
                    is InputEvent.Move, is InputEvent.Up, is InputEvent.Hover,
                    is InputEvent.Down, InputEvent.CancelStroke, InputEvent.QuickShape, is InputEvent.PerfectShape -> before++
                    else -> return changed
                }
            }
            if (gesture == null) return changed
            // Already next in line with nothing to paint first: the normal path.
            if (before == 0 && splitMoves.isEmpty()) return changed
            val prefix = ArrayList<InputEvent>(splitMoves.size + before)
            prefix.addAll(splitMoves)
            splitMoves.clear()
            repeat(before) { inputs.poll()?.let { prefix.add(it) } }
            inputs.poll() // the gesture (only this thread takes from the queue)
            val inverseBefore = android.graphics.Matrix().also { view.matrix.invert(it) }
            val scaleBefore = view.scale
            handle(gesture)
            changed = true
            val pt = FloatArray(2)
            fun carry(x: Float, y: Float): FloatArray {
                pt[0] = x
                pt[1] = y
                inverseBefore.mapPoints(pt)
                view.matrix.mapPoints(pt)
                return pt
            }
            if (!lastInX.isNaN()) {
                carry(lastInX, lastInY)
                lastInX = pt[0]
                lastInY = pt[1]
            }
            for (e in prefix) {
                splitMoves.addLast(when (e) {
                    is InputEvent.Move -> {
                        val xs = FloatArray(e.xs.size)
                        val ys = FloatArray(e.ys.size)
                        for (i in xs.indices) {
                            carry(e.xs[i], e.ys[i])
                            xs[i] = pt[0]
                            ys[i] = pt[1]
                        }
                        val pen = e.pen?.copyOf()
                        if (pen != null) for (i in xs.indices) {
                            carry(pen[i * 4], pen[i * 4 + 1])
                            pen[i * 4] = pt[0]
                            pen[i * 4 + 1] = pt[1]
                        }
                        e.copy(xs = xs, ys = ys, pen = pen)
                    }
                    is InputEvent.Down -> carry(e.x, e.y).let {
                        // Smoothed as it was drawn, not as it is seen now.
                        e.copy(x = it[0], y = it[1], viewScale = if (e.viewScale > 0f) e.viewScale else scaleBefore)
                    }
                    is InputEvent.Hover -> carry(e.x, e.y).let { e.copy(x = it[0], y = it[1]) }
                    else -> e
                })
            }
        }
    }

    fun runInput(budgetNs: Long = Long.MAX_VALUE): Boolean {
        var changed = false
        // A time budget: a big brush can take longer to paint than the
        // finger takes to move, and draining the queue in one go would show
        // nothing until the stroke ends. Past the budget the frame is drawn
        // and the rest is painted in the next turns.
        val start = System.nanoTime()
        val live = budgetNs != Long.MAX_VALUE
        // Live painting may reuse resampled big tips (exact painting, as in
        // the harness, never does).
        painter.fastDabs = live || fastDabsForTest
        painter.inkAllowed = live || inkForTest
        if (live) changed = hoistGestures()
        while (true) {
            if (painter.pending) {
                changed = true
                if (!painter.layPending(if (live) start + budgetNs else Long.MAX_VALUE)) {
                    backlogAt = android.os.SystemClock.uptimeMillis()
                    break
                }
            }
            if (changed && System.nanoTime() - start > budgetNs && (inputs.isNotEmpty() || splitMoves.isNotEmpty())) {
                // Still painting what the pen already drew.
                backlogAt = android.os.SystemClock.uptimeMillis()
                break
            }
            var event = splitMoves.removeFirstOrNull() ?: inputs.poll() ?: break
            if (live) event = splitLongMove(event)
            val timed = event !is InputEvent.Move && event !is InputEvent.Hover &&
                event !is InputEvent.PickMove && event !is InputEvent.Gesture
            if (timed) workSince = android.os.SystemClock.uptimeMillis()
            val evT0 = System.nanoTime()
            changed = try {
                handle(event).also {
                    val evMs = (System.nanoTime() - evT0) / 1_000_000
                    if (com.yume.app.BuildConfig.DEBUG && evMs > 100) {
                        android.util.Log.w("YumeStall", "event ${event.javaClass.simpleName} ${evMs} ms")
                    }
                } || changed
            } catch (t: Throwable) {
                android.util.Log.e("Yume", "input failed: ${event.javaClass.simpleName}", t)
                changed
            } finally {
                if (timed) workSince = 0L
            }
        }
        // The stroke's end, up to the pen, and what was painted, to the layer.
        if (painter.present(predictAheadMs)) changed = true
        return changed
    }

    /** How far ahead of the pen a live stroke is drawn (ms); 0 when prediction is off. */
    @Volatile var predictAheadMs = 0f

    /** The live stroke keeps up with the pen by itself: no preview is drawn over it. */
    val strokeIsInk: Boolean get() = painter.inkOn

    /** Harness: paint as the render loop does (see [StrokePainter.inkAllowed]). */
    @Volatile var inkForTest = false

    fun publishIfNeeded(): Boolean {
        if (!stateDirty) return false
        stateDirty = false
        _uiState.value = buildState()
        return true
    }

    fun rebuildTransformIfNeeded() {
        val t = transform ?: return
        if (t.needsRebuild) t.rebuild()
    }

    // --------------------------------------------------------------- input

    private fun handle(event: InputEvent): Boolean {
        // A touch while the animation plays only stops it.
        if (playing && event is InputEvent.Down) {
            stopPlaybackInternal()
            playSwallow = true
            return true
        }
        if (playSwallow) {
            if (event is InputEvent.Up || event is InputEvent.CancelStroke) playSwallow = false
            if (event !is InputEvent.Gesture) return true
        }
        val doc = FloatArray(2)
        return when (event) {
            is InputEvent.Down -> {
                view.toDocument(event.x, event.y, doc)
                // The pen has landed: hide the hover ring immediately.
                hoverVisible = false
                wandDownX = event.x
                wandDownY = event.y
                when {
                    // A previewed insert takes one-finger touches (frames are
                    // laid out, focus lines aimed); two fingers still pan.
                    inserting -> insertDown(event.x, event.y, doc[0], doc[1])
                    // Background removal: marks to keep or remove.
                    cuttingOut -> cutOutDown(doc[0], doc[1])
                    // Working on the 3D scene: one finger looks round, moves, poses or aims.
                    sceneTouch -> { sceneEditor.down(event.x, event.y); requestState() }
                    tryHandleDrag(doc[0], doc[1]) -> Unit
                    tryGuideDrag(doc[0], doc[1]) -> Unit
                    tool == Tool.Selection -> beginSelectionOrMove(doc[0], doc[1])
                    tool == Tool.Transform && transform?.mode == TransformMode.Tilt3D -> beginTilt(event.x, event.y)
                    tool == Tool.Transform -> {
                        if (transform == null) startTransform(explain = true)
                        beginTransformDrag(doc[0], doc[1])
                    }
                    // Fill and new text act when the touch lifts: a touch that
                    // turns into a two-finger pan never fills or places text.
                    tool == Tool.Text -> textDown(doc[0], doc[1])
                    tool == Tool.Fill -> {
                        tapPending = true
                        tapX = doc[0]
                        tapY = doc[1]
                    }
                    tool == Tool.Gradient -> gradientGuide = floatArrayOf(doc[0], doc[1], doc[0], doc[1])
                    tool == Tool.Shape -> shapeDown(doc[0], doc[1], event.pressure)
                    tool == Tool.Liquify -> beginLiquify(doc[0], doc[1])
                    tool == Tool.Clone && cloneSourceX.isNaN() && !event.eraserButton -> {
                        setCloneSource(doc[0], doc[1])
                        onMessage?.invoke("Clone source set. Paint to copy from it; hold still to move it.")
                    }
                    else -> beginStroke(
                        doc[0], doc[1], event.pressure, event.tilt, event.eraserButton,
                        event.orientation, event.timeNs, event.viewScale
                    )
                }
                true
            }

            is InputEvent.Move -> {
                var changed = false
                for (i in event.xs.indices) {
                    view.toDocument(event.xs[i], event.ys[i], doc)
                    when {
                        centerDragging -> {
                            moveCenter(doc[0], doc[1])
                            changed = true
                        }
                        cutOutStroke != null -> {
                            cutOutMove(doc[0], doc[1])
                            changed = true
                        }
                        sceneEditor.busy -> {
                            // Only where the finger is now: each step bends a figure anew.
                            if (i == event.xs.size - 1) sceneMove(event.xs[i], event.ys[i])
                            changed = true
                        }
                        framesDrag != 0 -> {
                            framesMove(doc[0], doc[1])
                            changed = true
                        }
                        draggingHandle != NO_HANDLE -> {
                            moveHandle(doc[0], doc[1])
                            changed = true
                        }
                        liquify.active -> {
                            moveLiquify(doc[0], doc[1], event.pressures[i])
                            changed = true
                        }
                        draggingGuide != 0 -> {
                            moveGuide(doc[0], doc[1])
                            changed = true
                        }
                        picking -> sampleColor(doc[0], doc[1])
                        tapPending && tool == Tool.Fill -> {
                            if (abs(event.xs[i] - wandDownX) > 30f) {
                                // Press and drag sideways: fill now, then the
                                // drag sets the threshold (right raises it).
                                tapPending = false
                                fillAdjusting = true
                                fillAdjustBase = fillTolerance
                                dropActive = true
                                dropX = tapX
                                dropY = tapY
                                dropFill = color
                                dropComposite = false
                                val before = history.version
                                fillAtInternal(tapX, tapY, color, false)
                                dropVersion = if (history.version != before) history.version else -1
                                changed = true
                            }
                        }
                        fillAdjusting -> {
                            val t = (fillAdjustBase + ((event.xs[i] - wandDownX) / 3f).toInt()).coerceIn(1, TOLERANCE_MAX)
                            if (t != fillTolerance) adjustFillTolerance(t)
                        }
                        autoSelectPending -> {
                            // A drag is not a tap. Measure in screen pixels so the
                            // test behaves the same at any zoom level: zoomed in,
                            // a short finger drag covers very few document px.
                            if (hypot(event.xs[i] - wandDownX, event.ys[i] - wandDownY) > 30f) {
                                autoSelectPending = false
                                // Started inside the selection: dragging it moves
                                // the outline rather than selecting again.
                                if (autoSelectCanMove) {
                                    autoSelectCanMove = false
                                    movingSelection = true
                                }
                            }
                        }
                        movingSelection -> {
                            moveSelection(doc[0], doc[1])
                            changed = true
                        }
                        selecting -> {
                            updateSelection(doc[0], doc[1])
                            changed = true
                        }
                        tool == Tool.Gradient && gradientGuide != null -> {
                            val g = gradientGuide!!
                            gradientGuide = floatArrayOf(g[0], g[1], doc[0], doc[1])
                            changed = true
                        }
                        tilting3D -> {
                            moveTilt(event.xs[i], event.ys[i])
                            changed = true
                        }
                        draggingTransformHandle >= 0 -> {
                            transform?.moveHandle(draggingTransformHandle, doc[0], doc[1])
                            changed = true
                        }
                        draggingTransform -> {
                            transform?.translate(doc[0] - dragLastDocX, doc[1] - dragLastDocY)
                            dragLastDocX = doc[0]
                            dragLastDocY = doc[1]
                            changed = true
                        }
                        editDrag != 0 -> {
                            editShapeMove(doc[0], doc[1])
                            changed = true
                        }
                        tool == Tool.Text && (textGrab != 0 || tapPending) -> {
                            // Only where the finger is now: every step draws the text anew.
                            if (i == event.xs.size - 1 &&
                                textMove(doc[0], doc[1], hypot(event.xs[i] - wandDownX, event.ys[i] - wandDownY))
                            ) changed = true
                        }
                        shapeDragging || quickShaping -> {
                            // Shapes follow the pen as a light preview; the brush
                            // stamps them once, when the pen lifts.
                            strokeLastX = doc[0]
                            strokeLastY = doc[1]
                            updateShapePreview()
                            changed = true
                        }
                        painter.isActive -> {
                            strokeLastX = doc[0]
                            strokeLastY = doc[1]
                            recordStrokePoint(doc[0], doc[1], event.pressures[i])
                            event.times?.let { InkTrace.painted(it[i]) }
                            var tilt = event.tilt
                            strokeOri = event.orientation
                            strokeTime = event.times?.get(i) ?: 0L
                            val pen = event.pen
                            if (painter.pathOn && pen != null) {
                                view.toDocument(pen[i * 4], pen[i * 4 + 1], doc)
                                tilt = pen[i * 4 + 2]
                                strokeOri = pen[i * 4 + 3]
                            }
                            if (assistActive()) {
                                assistedMove(doc[0], doc[1], event.pressures[i], tilt)
                            } else {
                                strokeTo(doc[0], doc[1], event.pressures[i], tilt)
                            }
                            changed = true
                        }
                    }
                }
                changed
            }

            is InputEvent.Up -> {
                if (fillAdjusting) {
                    fillAdjusting = false
                    dropActive = false
                    dropVersion = -1
                    onMessage?.invoke("Fill threshold ${(fillTolerance * 100 + TOLERANCE_MAX / 2) / TOLERANCE_MAX}%")
                }
                if (tapPending) {
                    tapPending = false
                    if (tool == Tool.Fill) fillAtInternal(tapX, tapY, color, false)
                    else if (tool == Tool.Text) textTap(tapX, tapY)
                }
                val guide = gradientGuide
                if (tool == Tool.Gradient && guide != null) {
                    gradientGuide = null
                    // A tap (no drag) does nothing: a gradient needs a direction.
                    if (hypot(guide[2] - guide[0], guide[3] - guide[1]) * view.scale > 6f) {
                        applyGradientInternal(guide[0], guide[1], guide[2], guide[3])
                    }
                }
                when {
                    centerDragging -> centerDragging = false
                    editDrag != 0 -> editDrag = 0
                    textGrab != 0 -> textUp()
                    framesDrag != 0 -> framesUp()
                    sceneEditor.busy -> sceneUp()
                    cutOutStroke != null -> cutOutUp()
                    draggingHandle != NO_HANDLE -> {
                        draggingHandle = NO_HANDLE
                        touchProperties()
                    }
                    draggingGuide != 0 -> draggingGuide = 0
                    liquify.active -> liquify.end()?.let { history.push(it) }
                    shapeDragging || quickShaping -> finishShape()
                    painter.isActive -> endStroke(event.timeNs)
                    movingSelection -> {
                        movingSelection = false
                        selectionMoveBase = null
                    }
                    autoSelectPending -> runAutoSelect()
                    selecting -> endSelection()
                    draggingTransformHandle >= 0 -> draggingTransformHandle = -1
                    draggingTransform -> draggingTransform = false
                    tilting3D -> tilting3D = false
                }
                requestState()
                true
            }

            is InputEvent.Gesture -> {
                val t = transform
                if (event.first) {
                    gestureKind = GestureKind.Undecided
                    gesturePan = 0f
                    gestureScale = 1f
                    gestureTurn = 0f
                }
                if (t != null && gestureKind != GestureKind.View) {
                    // Transform: two fingers pan the view like everywhere else.
                    // Only a gesture that is clearly a pinch or a twist before
                    // it travels scales / rotates the content.
                    gesturePan += hypot(event.panX, event.panY)
                    gestureScale *= event.scaleFactor
                    gestureTurn += event.angleDelta
                    if (gestureKind == GestureKind.Undecided) {
                        if (abs(ln(gestureScale.coerceAtLeast(0.01f))) > TRANSFORM_PINCH_LOG || abs(gestureTurn) > TRANSFORM_TWIST_DEG) {
                            gestureKind = GestureKind.Content
                            view.toDocument(event.focusX, event.focusY, doc)
                            // Catch up on what the fingers did while undecided.
                            t.scaleRotate(doc[0], doc[1], gestureScale, gestureTurn)
                        } else if (gesturePan > TRANSFORM_PAN_PX) {
                            gestureKind = GestureKind.View
                        }
                        if (event.panX != 0f || event.panY != 0f) {
                            view.applyGesture(event.focusX, event.focusY, 1f, 0f, event.panX, event.panY)
                        }
                    } else {
                        view.toDocument(event.focusX, event.focusY, doc)
                        t.scaleRotate(doc[0], doc[1], event.scaleFactor, event.angleDelta)
                        if (event.panX != 0f || event.panY != 0f) {
                            view.applyGesture(event.focusX, event.focusY, 1f, 0f, event.panX, event.panY)
                        }
                    }
                    requestState()
                } else {
                    view.applyGesture(
                        event.focusX, event.focusY,
                        event.scaleFactor, event.angleDelta,
                        event.panX, event.panY
                    )
                    requestState()
                }
                true
            }

            is InputEvent.Tap -> {
                when (event.fingers) {
                    2 -> doUndo()
                    3 -> doRedo()
                    4 -> toggleChrome()
                }
                true
            }

            is InputEvent.Hover -> {
                view.toDocument(event.x, event.y, doc)
                // Direction of travel while hovering (for brushes that turn
                // with the stroke), once the pen has moved a few pixels.
                val mdx = doc[0] - hoverDirX
                val mdy = doc[1] - hoverDirY
                if (mdx * mdx + mdy * mdy > (6f / view.scale).let { it * it }) {
                    hoverDirection = Math.toDegrees(kotlin.math.atan2(mdy, mdx).toDouble()).toFloat()
                    hoverDirX = doc[0]
                    hoverDirY = doc[1]
                }
                hoverX = doc[0]
                hoverY = doc[1]
                hoverTilt = event.tilt
                hoverOrientation = event.orientation
                hoverVisible = event.visible && !painter.isActive
                true
            }

            is InputEvent.PickStart -> {
                view.toDocument(event.x, event.y, doc)
                if (tool == Tool.Clone) {
                    setCloneSource(doc[0], doc[1])
                    onMessage?.invoke("Clone source set")
                    return true
                }
                picking = true
                sampleColor(doc[0], doc[1])
                requestState()
                true
            }

            is InputEvent.PickMove -> {
                view.toDocument(event.x, event.y, doc)
                if (tool == Tool.Clone) {
                    // Still held: the source follows the finger.
                    setCloneSource(doc[0], doc[1])
                    return true
                }
                sampleColor(doc[0], doc[1])
                true
            }

            InputEvent.PickEnd -> {
                picking = false
                requestState()
                true
            }

            InputEvent.CancelStroke -> {
                // A touch that became a pan: an insert edit it began is dropped.
                centerDragging = false
                if (editDrag != 0) {
                    editDrag = 0
                    editShape?.restore(editDragFrom)
                    updateEditPreview()
                }
                if (textGrab != 0) {
                    textGrab = 0
                    text.cancelDrag()
                }
                cutOutCancelStroke()
                if (sceneEditor.busy) {
                    sceneEditor.cancel()
                    requestState()
                }
                framesDrag = 0
                framesGhost = null
                if (painter.isActive) {
                    painter.cancel()
                    painter.releaseTileCapture()
                    FrameLogger.strokeActive = false
                    engine.endStrokeCache()
                    strokeLayer = null
                    strokePreset = null
                } else if (quickShaping || shapeDragging) {
                    // A snapped QuickShape has already put the freehand pixels
                    // back; only its capture and the preview remain.
                    painter.releaseTileCapture()
                    FrameLogger.strokeActive = false
                    engine.endStrokeCache()
                    strokeLayer = null
                    strokePreset = null
                }
                shapeDragging = false
                shapePreview = null
                // A touch that became a two-finger gesture leaves no trace:
                // liquify, a moved selection or transform, dragged guides and
                // pending taps are all put back as they were.
                if (liquify.active) liquify.end()?.let { action ->
                    action.undo(engine)
                    history.discard(action)
                }
                tapPending = false
                if (fillAdjusting) {
                    // Became a two-finger gesture: the preview fill goes.
                    fillAdjusting = false
                    dropActive = false
                    // Taken back without leaving a step to redo.
                    if (dropVersion >= 0 && dropVersion == history.version) working {
                        val fill = history.peekUndo()
                        doUndoWork()
                        if (fill != null) history.dropRedo(fill)
                    }
                    dropVersion = -1
                    fillTolerance = fillAdjustBase
                }
                gradientGuide = null
                if (movingSelection || autoSelectCanMove) {
                    selectionMoveBase?.let { engine.setSelection(Region(it)) }
                    movingSelection = false
                    selectionMoveBase = null
                }
                if (draggingTransform || draggingTransformHandle >= 0 || tilting3D) {
                    transformDragStart?.let { transform?.restoreState(it) }
                    requestState()
                }
                tilting3D = false
                draggingTransformHandle = -1
                transformDragStart = null
                if (draggingHandle != NO_HANDLE) {
                    if (draggingHandle == CENTER_HANDLE) {
                        engine.symmetryXPos = dragRestoreX
                        engine.symmetryYPos = dragRestoreY
                    } else {
                        engine.guides.moveHandle(draggingHandle, dragRestoreX, dragRestoreY)
                    }
                    draggingHandle = NO_HANDLE
                }
                if (draggingGuide != 0) {
                    engine.symmetryXPos = dragRestoreX
                    engine.symmetryYPos = dragRestoreY
                    draggingGuide = 0
                    touchProperties()
                }
                // The gesture turned into a multi-touch pan/zoom: drop the
                // pending magic wand instead of selecting under the fingers.
                autoSelectPending = false
                autoSelectCanMove = false
                selecting = false
                selectingPath = null
                selectionPreview = null
                draggingTransform = false
                quickShaping = false
                true
            }

            is InputEvent.PerfectShape -> {
                if (quickShaping && qsPerfect != event.on) {
                    qsPerfect = event.on
                    updateShapePreview()
                }
                true
            }

            InputEvent.QuickShape -> {
                // Big enough on screen (not in document px, which depends on
                // zoom). A closed circle ends where it began: its size counts.
                var x0 = strokeStartX; var x1 = strokeStartX
                var y0 = strokeStartY; var y1 = strokeStartY
                for (k in 0 until qsCount) {
                    x0 = min(x0, qsXs[k]); x1 = max(x1, qsXs[k])
                    y0 = min(y0, qsYs[k]); y1 = max(y1, qsYs[k])
                }
                val length = hypot(max(x1, strokeLastX) - min(x0, strokeLastX), max(y1, strokeLastY) - min(y0, strokeLastY))
                if (quickShapeEnabled && length * view.scale > 24f && painter.isActive &&
                    strokePreset != null && !quickShaping && !shapeDragging
                ) {
                    // What did the user mean? A line, polyline, polygon or
                    // ellipse; nothing when the stroke fits none of them.
                    val shape = ShapeGeometry.recognize(qsXs, qsYs, qsCount)
                        ?: if (qsCount >= 2 && hypot(strokeLastX - strokeStartX, strokeLastY - strokeStartY) * view.scale > 24f) ShapeGeometry.line(strokeStartX, strokeStartY, strokeLastX, strokeLastY) else null
                    if (shape != null) {
                        quickShaping = true
                        qsPerfect = false
                        qsShape = shape
                        qsAnchorX = strokeLastX
                        qsAnchorY = strokeLastY
                        var cx = 0f
                        var cy = 0f
                        val n = if (shape.closed) shape.size - 1 else shape.size
                        for (k in 0 until n) { cx += shape.xs[k]; cy += shape.ys[k] }
                        qsCenterX = cx / n
                        qsCenterY = cy / n
                        qsPressure = if (qsPressureCount > 0) qsPressureSum / qsPressureCount else 1f
                        // The freehand stroke leaves the pixels (its pre-stroke
                        // capture is kept) and the preview morphs from it into
                        // the clean shape.
                        val (fx, fy) = resamplePath(qsXs, qsYs, qsCount, MORPH_POINTS)
                        qsFreeXs = fx
                        qsFreeYs = fy
                        painter.cancel()
                        qsMorphStart = android.os.SystemClock.uptimeMillis()
                        updateShapePreview()
                    }
                }
                true
            }
        }
    }

    // ------------------------------------------------------- drawing guides

    /** Guide handles (vanishing points, ruler ends) are draggable while the Guides panel is open. */
    @Volatile var guideEditing: Boolean = false
        private set
    private var draggingHandle = NO_HANDLE
    private var assistLocked = false
    /** What the assisted stroke follows once locked (a line, circle, ellipse or curve). */
    private var assistSnap: GuideSnap? = null
    private val assistTmp = FloatArray(2)

    fun setGuideEditing(value: Boolean) = post {
        guideEditing = value
        requestState()
    }

    private fun tryHandleDrag(x: Float, y: Float): Boolean {
        if (!guideEditing) return false
        val reach = 34f / max(view.scale, 0.0001f)
        val g = engine.guides
        var best = NO_HANDLE
        var bestD = reach
        for (i in 0 until g.handleCount()) {
            val d = hypot(x - g.handleX(i), y - g.handleY(i))
            if (d <= bestD) { bestD = d; best = i }
        }
        // The radial symmetry centre is a handle too.
        if (engine.symmetryRadial >= 2) {
            val d = hypot(x - engine.symmetryXPos, y - engine.symmetryYPos)
            if (d <= bestD) { bestD = d; best = CENTER_HANDLE }
        }
        draggingHandle = best
        if (best == CENTER_HANDLE) {
            dragRestoreX = engine.symmetryXPos
            dragRestoreY = engine.symmetryYPos
        } else if (best != NO_HANDLE) {
            dragRestoreX = g.handleX(best)
            dragRestoreY = g.handleY(best)
        }
        return best != NO_HANDLE
    }

    private fun moveHandle(x: Float, y: Float) {
        if (draggingHandle == CENTER_HANDLE) {
            engine.symmetryXPos = x.coerceIn(0f, engine.width.toFloat())
            engine.symmetryYPos = y.coerceIn(0f, engine.height.toFloat())
        } else {
            engine.guides.moveHandle(draggingHandle, x, y)
        }
    }

    private fun assistActive(): Boolean =
        engine.guides.visible && engine.guides.assist && strokePreset?.category != BrushCategory.Smudge

    /**
     * Assisted drawing: the stroke waits until it has moved a little, picks
     * the guide family whose direction at the start is closest to that
     * movement (a line, a fisheye arc, a concentric ellipse, the curve or a
     * curve alongside it), and from then on every point is projected onto it.
     * A stroke that starts on the ruler or the curve is drawn on it.
     */
    private fun assistedMove(x: Float, y: Float, pressure: Float, tilt: Float) {
        val g = engine.guides
        if (!assistLocked) {
            val moved = hypot(x - strokeStartX, y - strokeStartY)
            if (moved * view.scale < 14f) return
            val snaps = g.snapsFrom(strokeStartX, strokeStartY, 40f / view.scale.coerceAtLeast(1e-3f))
            if (snaps.isEmpty()) {
                strokeTo(x, y, pressure, tilt)
                return
            }
            val mx = (x - strokeStartX) / moved
            val my = (y - strokeStartY) / moved
            var best: GuideSnap? = null
            var bestDot = -1f
            for (sn in snaps) {
                // The family's direction where the stroke starts (on it).
                sn.project(strokeStartX, strokeStartY, assistTmp)
                sn.tangent(assistTmp[0], assistTmp[1], assistTmp)
                val d = abs(mx * assistTmp[0] + my * assistTmp[1])
                if (d > bestDot) { bestDot = d; best = sn }
            }
            assistSnap = best
            assistLocked = true
        }
        val sn = assistSnap
        if (sn == null) {
            strokeTo(x, y, pressure, tilt)
            return
        }
        sn.project(x, y, assistTmp)
        strokeTo(assistTmp[0], assistTmp[1], pressure, tilt)
    }

    private var strokeOri = 0f
    private var strokeTime = 0L

    /** The stroke goes on to ([x], [y]), at [strokeTime] with the pen at [strokeOri]. */
    private fun strokeTo(x: Float, y: Float, pressure: Float, tilt: Float) {
        if (painter.pathOn) {
            painter.sample(x, y, pressure, tilt, strokeOri, strokeTime)
        } else {
            painter.orientation = strokeOri
            painter.move(x, y, pressure, tilt)
        }
    }

    fun setGuideMode(mode: GuideMode) = post {
        engine.guides.mode = mode
        touchProperties()
        requestState()
    }

    fun setGuideAssist(value: Boolean) = post {
        engine.guides.assist = value
        touchProperties()
        requestState()
    }

    fun setGridSize(value: Float) = post {
        engine.guides.gridSize = value.coerceIn(8f, 4096f)
        touchProperties()
        requestState()
    }

    fun setVanishingPoints(count: Int) = post {
        val before = engine.guides.vpCount
        engine.guides.vpCount = count.coerceIn(1, 3)
        // A point that is switched on comes in where it can be seen and
        // dragged (older documents kept the third one far below). Points
        // already in use stay where the user put them, on or off the canvas.
        val g = engine.guides
        for (i in before until g.vpCount) {
            if (g.vpX[i] !in 0f..engine.width.toFloat() || g.vpY[i] !in 0f..engine.height.toFloat()) {
                g.vpX[i] = g.vpX[i].coerceIn(engine.width * 0.05f, engine.width * 0.95f)
                g.vpY[i] = g.vpY[i].coerceIn(engine.height * 0.05f, engine.height * 0.95f)
            }
        }
        touchProperties()
        requestState()
    }

    /** Pattern mode (0 off, 1 tile, 2 brick, 3 half drop): see [DrawingEngine.patternMode]. */
    fun setPatternMode(mode: Int) = post {
        engine.patternMode = mode.coerceIn(0, 3)
        touchProperties()
        engine.markDirtyAll()
        requestState()
    }

    fun setFisheyePoints(count: Int) = post {
        engine.guides.fishCount = if (count == 5) 5 else 4
        touchProperties()
        requestState()
    }

    fun setRadialSymmetry(segments: Int) = post {
        engine.symmetryRadial = if (segments < 2) 0 else segments.coerceAtMost(32)
        if (engine.symmetryRadial >= 2 && engine.symmetryXPos <= 0f) {
            engine.symmetryXPos = engine.width / 2f
            engine.symmetryYPos = engine.height / 2f
        }
        touchProperties()
        requestState()
    }

    fun setSymmetryMirror(value: Boolean) = post {
        engine.symmetryMirror = value
        touchProperties()
        requestState()
    }

    // ------------------------------------------------------- symmetry guides

    private fun tryGuideDrag(x: Float, y: Float): Boolean {
        if (engine.symmetryLocked) return false
        if (!engine.symmetryX && !engine.symmetryY) return false
        if (tool == Tool.Selection || tool == Tool.Transform || tool == Tool.Fill ||
            tool == Tool.Gradient
        ) {
            return false
        }
        val threshold = 30f / max(view.scale, 0.0001f)
        dragRestoreX = engine.symmetryXPos
        dragRestoreY = engine.symmetryYPos
        if (engine.symmetryX && abs(x - engine.symmetryXPos) <= threshold) {
            draggingGuide = 1
            return true
        }
        if (engine.symmetryY && abs(y - engine.symmetryYPos) <= threshold) {
            draggingGuide = 2
            return true
        }
        return false
    }

    private fun moveGuide(x: Float, y: Float) {
        if (draggingGuide == 1) {
            engine.symmetryXPos = x.coerceIn(0f, engine.width.toFloat())
        } else if (draggingGuide == 2) {
            engine.symmetryYPos = y.coerceIn(0f, engine.height.toFloat())
        }
        touchProperties()
        requestState()
    }

    // --------------------------------------------------------------- strokes

    private fun beginStroke(
        x: Float,
        y: Float,
        pressure: Float,
        tilt: Float,
        eraserButton: Boolean,
        orientation: Float = 0f,
        timeNs: Long = 0L,
        drawnAtScale: Float = 0f
    ) {
        celForPainting()
        val layer = engine.activeLayer ?: return
        if (!layer.shown) {
            onMessage?.invoke("This layer is hidden. Show it to draw on it.")
            return
        }
        if (!editable(layer)) return
        if (blockedByPreview() || blockedByText(layer)) return

        var brush = activePreset
        if (eraserButton && brush.category != BrushCategory.Eraser) {
            brush = presets.firstOrNull { it.category == BrushCategory.Eraser } ?: brush
        }
        // Smudging a coverage mask has no sensible meaning; treat it as a no-op.
        if (layer.editMask && layer.hasMask && brush.category == BrushCategory.Smudge) return
        strokeLayer = layer
        strokePreset = brush
        strokeStartX = x
        strokeStartY = y
        strokeLastX = x
        strokeLastY = y
        quickShaping = false
        qsShape = null
        qsCount = 0
        qsPressureSum = 0f
        qsPressureCount = 0
        recordStrokePoint(x, y, pressure)
        assistLocked = false
        assistSnap = null
        val cloning = tool == Tool.Clone && !cloneSourceX.isNaN() && brush.category == BrushCategory.Brush
        if (cloning && cloneDx.isNaN()) {
            // Aligned: the first stroke after setting the source fixes the
            // offset; later strokes keep it, wherever they start.
            // Whole pixels: the copy is then exact, never resampled.
            cloneDx = kotlin.math.round(cloneSourceX - x)
            cloneDy = kotlin.math.round(cloneSourceY - y)
        }
        painter.begin(
            layer, brush, color, x, y, pressure, tilt, assistStrength = assist,
            cloneOffset = if (cloning) floatArrayOf(cloneDx, cloneDy) else null,
            cloneFromComposite = cloneAllLayers,
            pen = if (painter.inkAllowed) StrokePainter.PenStart(
                if (drawnAtScale > 0f) drawnAtScale else view.scale, timeNs,
                com.yume.app.data.AppSettings.motionFiltering, orientation
            ) else null
        )
        // No plain-ink preview for a painting brush: a flat line on top of
        // paint that mixes, streaks and fades shows something it will not be.
        liveInk = if (brush.category == BrushCategory.Smudge || cloning || !brush.penLike || painter.inkOn) null
            else LiveInk(brush.category == BrushCategory.Eraser, color, brush.opacity)
        FrameLogger.strokeActive = true
        InkTrace.begin()
        // Cache the layers below for the tiles this stroke touches, so a frame
        // composites the stroke instead of the whole stack.
        engine.beginStrokeCache()
    }

    /**
     * Replaces the freehand stroke with a straight line from its origin to the
     * current point. The pre-stroke snapshot is kept, so this is cheap enough
     * to run on every pointer move while the user adjusts the line.
     */
    private fun recordStrokePoint(x: Float, y: Float, pressure: Float) {
        qsPressureSum += pressure
        qsPressureCount++
        if (qsCount > 0 && hypot(x - qsXs[qsCount - 1], y - qsYs[qsCount - 1]) < 1.5f) return
        if (qsCount == qsXs.size) {
            if (qsCount >= 8192) return
            qsXs = qsXs.copyOf(qsCount * 2)
            qsYs = qsYs.copyOf(qsCount * 2)
        }
        qsXs[qsCount] = x
        qsYs[qsCount] = y
        qsCount++
    }

    /**
     * Redraws the snapped QuickShape as the pen keeps moving: a line's end
     * follows the pen; other shapes scale and turn about their centre, the way
     * the pen moves relative to where it was when the shape snapped. The
     * pre-stroke snapshot is kept, so this is cheap enough for every move.
     */
    /** The QuickShape as the pen has adjusted it since it snapped. */
    private fun adjustedQuickShape(): ShapePath? =
        looseQuickShape()?.let { if (qsPerfect) ShapeGeometry.perfect(it) else it }

    private fun looseQuickShape(): ShapePath? {
        val shape = qsShape ?: return null
        return when (shape.kind) {
            "line" -> ShapeGeometry.line(shape.xs[0], shape.ys[0], strokeLastX, strokeLastY)
            else -> {
                val d0 = hypot(qsAnchorX - qsCenterX, qsAnchorY - qsCenterY)
                val d1 = hypot(strokeLastX - qsCenterX, strokeLastY - qsCenterY)
                if (d0 < 4f) {
                    shape
                } else {
                    val scale = (d1 / d0).coerceIn(0.05f, 20f)
                    val a0 = kotlin.math.atan2(qsAnchorY - qsCenterY, qsAnchorX - qsCenterX)
                    val a1 = kotlin.math.atan2(strokeLastY - qsCenterY, strokeLastX - qsCenterX)
                    // Closed shapes only scale: a turning ellipse feels unsteady.
                    val angle = if (shape.closed) 0f else a1 - a0
                    shape.transformed(qsCenterX, qsCenterY, scale, angle)
                }
            }
        }
    }

    /** What the shape tool or QuickShape would stamp right now. */
    private fun currentShape(): ShapePath? = when {
        shapeDragging -> if (hypot(strokeLastX - shapeStartX, strokeLastY - shapeStartY) < 1f) null
        else ShapeGeometry.fromDrag(shapeKind, shapeStartX, shapeStartY, strokeLastX, strokeLastY, shapePerfect, shapeSides)
        quickShaping -> adjustedQuickShape()
        else -> null
    }

    /** A shape being placed, drawn by the renderer as a plain stroked path. */
    class ShapePreview(
        val xs: FloatArray, val ys: FloatArray, val closed: Boolean,
        val width: Float, val color: Int
    )

    /** Read by the renderer each frame (render thread, so no locking). */
    var shapePreview: ShapePreview? = null
        private set
    private var qsFreeXs = FloatArray(0)
    private var qsFreeYs = FloatArray(0)
    private var qsMorphStart = 0L

    private fun morphProgress(): Float {
        if (!quickShaping || qsFreeXs.isEmpty()) return 1f
        val t = ((android.os.SystemClock.uptimeMillis() - qsMorphStart) / MORPH_MS.toFloat()).coerceIn(0f, 1f)
        return 1f - (1f - t) * (1f - t) * (1f - t)
    }

    private fun updateShapePreview() {
        val brush = strokePreset ?: return
        val shape = currentShape()
        if (shape == null) {
            shapePreview = null
            return
        }
        val pressure = if (quickShaping) qsPressure else shapePressure
        val width = max(1.5f, brush.size * (1f - brush.pressureSize.coerceIn(0f, 1f) * (1f - pressure)))
        val tint = if (brush.category == BrushCategory.Eraser) 0x99A6A6AE.toInt()
        else {
            val a = (brush.opacity * 255f).toInt().coerceIn(40, 255)
            (a shl 24) or (color and 0x00FFFFFF)
        }
        val e = morphProgress()
        if (e < 1f) {
            val (tx, ty) = resamplePath(shape.xs, shape.ys, shape.size, MORPH_POINTS)
            val n = MORPH_POINTS
            val xs = FloatArray(n) { qsFreeXs[it] + (tx[it] - qsFreeXs[it]) * e }
            val ys = FloatArray(n) { qsFreeYs[it] + (ty[it] - qsFreeYs[it]) * e }
            shapePreview = ShapePreview(xs, ys, closed = false, width = width, color = tint)
        } else {
            shapePreview = ShapePreview(shape.xs, shape.ys, shape.closed, width, tint)
        }
    }

    /** Stamps the placed shape with the brush and ends it as one stroke. */
    private fun finishShape() {
        val shape = currentShape()
        shapePreview = null
        if (shape == null) {
            if (quickShaping) {
                // Nothing to draw any more: the freehand pixels are already back.
                painter.clearTileCapture()
            }
            strokeLayer = null
            strokePreset = null
            shapeDragging = false
            quickShaping = false
            FrameLogger.strokeActive = false
            return
        }
        if (shapeDragging) {
            startEditShape()
            return
        }
        paintShape(shape, qsPressure, fresh = false)
        endStroke()
    }

    // ------------------------------------------------------ editable shapes

    /**
     * A shape that was placed but not stamped yet: its corners, rotation and
     * position stay adjustable (and the colour, sides and roundness follow
     * the panel) until it is applied.
     */
    class EditShape(
        var kind: ShapeKind,
        var cx: Float, var cy: Float, var hw: Float, var hh: Float, var angle: Float,
        var sides: Int, var roundness: Float,
        val layer: Layer, val brush: BrushPreset
    ) {
        fun path(): ShapePath = ShapeGeometry.editable(kind, cx, cy, hw, hh, angle, sides, roundness)
        fun copy(): FloatArray = floatArrayOf(cx, cy, hw, hh, angle)
        fun restore(f: FloatArray?) {
            f ?: return
            cx = f[0]; cy = f[1]; hw = f[2]; hh = f[3]; angle = f[4]
        }
        /** Document position of box corner [k] (0 top-left, clockwise). */
        fun corner(k: Int, out: FloatArray) {
            val sx = if (k == 1 || k == 2) 1f else -1f
            val sy = if (k >= 2) 1f else -1f
            local(sx * hw, sy * hh, out)
        }
        fun local(x: Float, y: Float, out: FloatArray) {
            val c = kotlin.math.cos(angle)
            val s = kotlin.math.sin(angle)
            out[0] = cx + x * c - y * s
            out[1] = cy + x * s + y * c
        }
    }

    private var editShape: EditShape? = null
    /** 0 none, 1..4 a corner, 5 rotate, 6 move. */
    private var editDrag = 0
    private var editDragFrom: FloatArray? = null
    private var editGrabX = 0f
    private var editGrabY = 0f
    /** Corner or line-end drags: the opposite corner (or end), fixed at touch-down. */
    private val editAnchor = FloatArray(2)
    /** The brush the preview was last drawn with (it changes when its size or opacity does). */
    private var editPreviewBrush: BrushPreset? = null

    /**
     * The shape's brush as it is now: the size and opacity sliders replace
     * the preset with a changed copy, and the shape follows them.
     */
    private fun editBrush(e: EditShape): BrushPreset = presets.firstOrNull { it.id == e.brush.id } ?: e.brush
    @Volatile var shapeRoundness = 0f
        private set

    private fun startEditShape() {
        val layer = strokeLayer
        val brush = strokePreset
        shapeDragging = false
        FrameLogger.strokeActive = false
        strokeLayer = null
        strokePreset = null
        if (layer == null || brush == null) return
        val x0 = shapeStartX
        val y0 = shapeStartY
        val x1 = strokeLastX
        val y1 = strokeLastY
        val e = when (shapeKind) {
            ShapeKind.Line -> {
                val len = hypot(x1 - x0, y1 - y0)
                EditShape(shapeKind, (x0 + x1) / 2f, (y0 + y1) / 2f, len / 2f, 0f,
                    kotlin.math.atan2(y1 - y0, x1 - x0), shapeSides, shapeRoundness, layer, brush)
            }
            ShapeKind.Polygon, ShapeKind.Star -> {
                // Dragged from the centre to a corner, as before.
                val r = hypot(x1 - x0, y1 - y0)
                EditShape(shapeKind, x0, y0, r, r, kotlin.math.atan2(y1 - y0, x1 - x0) + (Math.PI / 2).toFloat(),
                    shapeSides, shapeRoundness, layer, brush)
            }
            else -> {
                var w = (x1 - x0) / 2f
                var h = (y1 - y0) / 2f
                if (shapePerfect) {
                    val m = max(abs(w), abs(h))
                    w = if (w < 0) -m else m
                    h = if (h < 0) -m else m
                }
                EditShape(shapeKind, x0 + w, y0 + h, abs(w).coerceAtLeast(1f), abs(h).coerceAtLeast(1f), 0f,
                    shapeSides, shapeRoundness, layer, brush)
            }
        }
        editShape = e
        updateEditPreview()
        requestState()
    }

    private fun updateEditPreview() {
        val e = editShape ?: return
        val brush = editBrush(e)
        editPreviewBrush = brush
        val width = max(1.5f, brush.size)
        val a = (brush.opacity * 255f).toInt().coerceIn(40, 255)
        val tint = if (brush.category == BrushCategory.Eraser) 0x99A6A6AE.toInt() else (a shl 24) or (color and 0x00FFFFFF)
        val p = e.path()
        shapePreview = ShapePreview(p.xs, p.ys, p.closed, width, tint)
    }

    /** A touch with the shape tool: edit the shape being placed, or start a new one. */
    private fun shapeDown(x: Float, y: Float, pressure: Float) {
        val e = editShape
        if (e != null) {
            val hit = editShapeHit(e, x, y)
            if (hit != 0) {
                editDrag = hit
                editDragFrom = e.copy()
                if (hit in 1..4) {
                    // Hold the corner (or end) where it was grabbed, and pin
                    // the opposite one where it is now.
                    val grabbed = FloatArray(2)
                    if (e.kind == ShapeKind.Line) {
                        e.local(if (hit == 1) -e.hw else e.hw, 0f, grabbed)
                        e.local(if (hit == 1) e.hw else -e.hw, 0f, editAnchor)
                    } else {
                        e.corner(hit - 1, grabbed)
                        e.corner((hit + 1) % 4, editAnchor)
                    }
                    editGrabX = x - grabbed[0]
                    editGrabY = y - grabbed[1]
                } else {
                    editGrabX = x - e.cx
                    editGrabY = y - e.cy
                }
                return
            }
            // Outside it: the shape is done; a new one starts here.
            applyEditShapeInternal()
        }
        beginShape(x, y, pressure)
    }

    private fun editShapeHit(e: EditShape, x: Float, y: Float): Int {
        val reach = 46f / view.scale.coerceAtLeast(1e-3f)
        val p = FloatArray(2)
        if (e.kind == ShapeKind.Line) {
            // The two ends resize and turn it; anywhere along it moves it.
            for (k in 0..1) {
                e.local(if (k == 0) -e.hw else e.hw, 0f, p)
                if (hypot(x - p[0], y - p[1]) < reach) return if (k == 0) 1 else 3
            }
        } else {
            for (k in 0..3) {
                e.corner(k, p)
                if (hypot(x - p[0], y - p[1]) < reach) return k + 1
            }
            rotateHandle(e, p)
            if (hypot(x - p[0], y - p[1]) < reach) return 5
        }
        // Inside the box (or near a line): move.
        val c = kotlin.math.cos(-e.angle)
        val s = kotlin.math.sin(-e.angle)
        val lx = (x - e.cx) * c - (y - e.cy) * s
        val ly = (x - e.cx) * s + (y - e.cy) * c
        val pad = reach * 0.5f
        return if (abs(lx) <= e.hw + pad && abs(ly) <= e.hh + pad) 6 else 0
    }

    /** The rotate handle: above the box's top edge (in screen terms, a fixed gap). */
    private fun rotateHandle(e: EditShape, out: FloatArray) {
        e.local(0f, -e.hh - 44f / view.scale.coerceAtLeast(1e-3f), out)
    }

    private fun editShapeMove(x: Float, y: Float) {
        val e = editShape ?: return
        when (editDrag) {
            6 -> {
                e.cx = x - editGrabX
                e.cy = y - editGrabY
            }
            5 -> {
                var a = kotlin.math.atan2(y - e.cy, x - e.cx) + (Math.PI / 2).toFloat()
                // Snap to 15 degree steps when close.
                val step = (Math.PI / 12).toFloat()
                val snapped = kotlin.math.round(a / step) * step
                if (abs(a - snapped) < 0.06f) a = snapped
                e.angle = a
            }
            in 1..4 -> {
                // Where the grabbed corner (or end) goes: under the finger,
                // as far from it as when it was grabbed.
                val tx = x - editGrabX
                val ty = y - editGrabY
                val o = editAnchor
                if (e.kind == ShapeKind.Line) {
                    // Ends: the other end stays put.
                    e.cx = (o[0] + tx) / 2f
                    e.cy = (o[1] + ty) / 2f
                    e.hw = hypot(tx - o[0], ty - o[1]) / 2f
                    e.angle = if (editDrag == 1) kotlin.math.atan2(o[1] - ty, o[0] - tx) else kotlin.math.atan2(ty - o[1], tx - o[0])
                } else {
                    // The opposite corner stays put: the box spans from it to
                    // the dragged corner, along the shape's own axes.
                    val c = kotlin.math.cos(e.angle)
                    val s = kotlin.math.sin(e.angle)
                    val dx = tx - o[0]
                    val dy = ty - o[1]
                    var lx = dx * c + dy * s
                    var ly = -dx * s + dy * c
                    // "Perfect" keeps squares, circles and regular polygons
                    // even: the corner lands on the square's corner.
                    if (shapePerfect) {
                        val m = max(abs(lx), abs(ly))
                        lx = if (lx < 0f) -m else m
                        ly = if (ly < 0f) -m else m
                    }
                    e.hw = (abs(lx) / 2f).coerceAtLeast(1f)
                    e.hh = (abs(ly) / 2f).coerceAtLeast(1f)
                    e.cx = o[0] + (lx * c - ly * s) / 2f
                    e.cy = o[1] + (lx * s + ly * c) / 2f
                }
            }
        }
        updateEditPreview()
    }

    /** Stamps the shape being edited with its brush (one undo step). */
    fun applyEditShape() = post { applyEditShapeInternal() }

    private fun applyEditShapeInternal() {
        val e = editShape ?: return
        editShape = null
        editDrag = 0
        shapePreview = null
        if (!engine.layers.contains(e.layer) || !editable(e.layer)) {
            onMessage?.invoke("The shape's layer is locked or gone; the shape was not drawn.")
            requestState()
            return
        }
        strokeLayer = e.layer
        strokePreset = editBrush(e)
        engine.beginStrokeCache()
        paintShape(e.path(), 1f, fresh = true)
        endStroke()
        requestState()
    }

    fun cancelEditShape() = post { cancelEditShapeInternal() }

    private fun cancelEditShapeInternal() {
        if (editShape == null) return
        editShape = null
        editDrag = 0
        shapePreview = null
        requestState()
    }

    fun setShapeRoundness(value: Float) {
        shapeRoundness = value.coerceIn(0f, 1f)
        post {
            editShape?.let { it.roundness = shapeRoundness; updateEditPreview() }
            requestState()
        }
    }

    /** For the renderer: the editing box (4 corners), and the rotate handle, or null. */
    fun editShapeHandles(): FloatArray? {
        val e = editShape ?: return null
        val out = FloatArray(12)
        val p = FloatArray(2)
        if (e.kind == ShapeKind.Line) {
            e.local(-e.hw, 0f, p); out[0] = p[0]; out[1] = p[1]
            e.local(e.hw, 0f, p); out[2] = p[0]; out[3] = p[1]
            return out.copyOf(4)
        }
        for (k in 0..3) { e.corner(k, p); out[k * 2] = p[0]; out[k * 2 + 1] = p[1] }
        rotateHandle(e, p)
        out[8] = p[0]; out[9] = p[1]
        e.local(0f, -e.hh, p)
        out[10] = p[0]; out[11] = p[1]
        return out
    }

    /** Harness: the shape being edited (null when none). */
    fun editShapeForTest(): EditShape? = editShape

    /**
     * Per frame (render thread): the QuickShape morph, and liquify modes that
     * keep working while the pen is held still. True while there is motion.
     */
    fun tickFrame(): Boolean {
        var work = playing
        if (text.flush()) work = true
        if (editShape != null) {
            val p = shapePreview
            val e = editShape
            // The colour, or the brush's size or opacity, changed while editing.
            if (p != null && e != null && (editBrush(e) !== editPreviewBrush ||
                    (p.color and 0x00FFFFFF) != (color and 0x00FFFFFF) && e.brush.category != BrushCategory.Eraser)) updateEditPreview()
        }
        if (quickShaping && morphProgress() < 1f) {
            updateShapePreview()
            work = true
        } else if (quickShaping && shapePreview != null && qsMorphStart != 0L) {
            // The last morph frame lands exactly on the shape.
            qsMorphStart = 0L
            updateShapePreview()
            work = true
        }
        if (liquify.active && liquifyMode != LiquifyMode.Push) {
            val now = android.os.SystemClock.uptimeMillis()
            if (now - liquifyHoldLast >= LIQUIFY_HOLD_MS) {
                liquifyHoldLast = now
                liquify.dab(liquifyMode, liquifyLastX, liquifyLastY, liquifySize / 2f, 0f, 0f, liquifyStrength * 0.45f)
            }
            work = true
        }
        return work
    }
    private var liquifyHoldLast = 0L

    /** Paints [shape] with the stroke's brush from the pre-stroke pixels. */
    private fun paintShape(shape: ShapePath, pressure: Float, fresh: Boolean = false) {
        val layer = strokeLayer ?: return
        val brush = strokePreset ?: return
        painter.cancel()
        // Smoothing would lag the vertices, so shapes use a non-streamlined
        // version of the brush, at the stroke's average pressure. A QuickShape
        // reuses its freehand stroke's pre-stroke capture; a shape tool drag
        // takes a fresh one.
        // An open one is drawn by an even hand, so that its ends are a stroke's.
        val drawn = painter.inkAllowed && !shape.closed
        painter.begin(
            layer, brush.copy(smoothing = 0f), color,
            shape.xs[0], shape.ys[0], pressure, 0f,
            captureBase = fresh, assistStrength = 0f, startTaper = !shape.closed,
            pen = if (drawn) StrokePainter.PenStart(view.scale, HAND_NS, 0f, strokeOri) else null
        )
        if (!drawn) {
            for (k in 1 until shape.size) painter.move(shape.xs[k], shape.ys[k], pressure, 0f)
            return
        }
        var t = HAND_NS
        val step = HAND_STEP / max(view.scale, 0.0001f)
        for (k in 1 until shape.size) {
            val x0 = shape.xs[k - 1]
            val y0 = shape.ys[k - 1]
            val dx = shape.xs[k] - x0
            val dy = shape.ys[k] - y0
            val n = kotlin.math.ceil(hypot(dx, dy) / step).toInt().coerceIn(1, 4000)
            for (i in 1..n) {
                t += HAND_NS
                painter.sample(x0 + dx * i / n, y0 + dy * i / n, pressure, 0f, strokeOri, t)
            }
        }
    }

    // ------------------------------------------------------------- liquify

    private fun beginLiquify(x: Float, y: Float) {
        val layer = engine.activeLayer ?: return
        if (!layer.visible || !editable(layer)) return
        if (blockedByPreview() || blockedByText(layer)) return
        liquify.begin(layer)
        liquifyLastX = x
        liquifyLastY = y
        liquifyHoldLast = android.os.SystemClock.uptimeMillis()
        // Twirl, pinch, expand and restore act on a press that does not move.
        if (liquifyMode != LiquifyMode.Push) liquify.dab(liquifyMode, x, y, liquifySize / 2f, 0f, 0f, liquifyStrength)
    }

    /** Dabs along the pen's path, a quarter of the radius apart. */
    private fun moveLiquify(x: Float, y: Float, pressure: Float) {
        val r = liquifySize / 2f
        val dist = hypot(x - liquifyLastX, y - liquifyLastY)
        val step = max(2f, r * 0.25f)
        if (dist < step) return
        val n = (dist / step).toInt().coerceIn(1, 64)
        val strength = liquifyStrength * (0.35f + 0.65f * pressure.coerceIn(0f, 1f))
        val dx = (x - liquifyLastX) / n
        val dy = (y - liquifyLastY) / n
        for (k in 1..n) {
            val t = k / n.toFloat()
            liquify.dab(
                liquifyMode,
                liquifyLastX + (x - liquifyLastX) * t, liquifyLastY + (y - liquifyLastY) * t,
                r, dx, dy, strength
            )
        }
        liquifyLastX = x
        liquifyLastY = y
    }

    fun setLiquifyMode(mode: LiquifyMode) {
        liquifyMode = mode
        requestState()
    }

    fun setLiquifySize(value: Float) {
        liquifySize = value.coerceIn(8f, 1200f)
        requestState()
    }

    fun setLiquifyStrength(value: Float) {
        liquifyStrength = value.coerceIn(0.02f, 1f)
        requestState()
    }

    // ------------------------------------------------------------ shape tool

    private var shapeStartX = 0f
    private var shapeStartY = 0f
    private var shapePressure = 1f

    private fun beginShape(x: Float, y: Float, pressure: Float) {
        celForPainting()
        val layer = engine.activeLayer ?: return
        if (!layer.shown || !editable(layer)) return
        if (blockedByPreview() || blockedByText(layer)) return
        val brush = presets.firstOrNull { it.id == activePresetId && it.category == BrushCategory.Brush }
            ?: presets.firstOrNull { it.category == BrushCategory.Brush } ?: return
        strokeLayer = layer
        strokePreset = brush
        strokeStartX = x
        strokeStartY = y
        strokeLastX = x
        strokeLastY = y
        shapeStartX = x
        shapeStartY = y
        // Shapes are drawn at an even weight; a light press still draws a line.
        shapePressure = 1f
        quickShaping = false
        shapeDragging = true
        shapePreview = null
        FrameLogger.strokeActive = true
    }

    /** Arc-length resampling of a path into [n] points (for the morph). */
    private fun resamplePath(xs: FloatArray, ys: FloatArray, count: Int, n: Int): Pair<FloatArray, FloatArray> {
        val ox = FloatArray(n)
        val oy = FloatArray(n)
        if (count <= 0) return ox to oy
        if (count == 1) { ox.fill(xs[0]); oy.fill(ys[0]); return ox to oy }
        val cum = FloatArray(count)
        for (i in 1 until count) cum[i] = cum[i - 1] + hypot(xs[i] - xs[i - 1], ys[i] - ys[i - 1])
        val total = max(cum[count - 1], 1e-3f)
        var j = 0
        for (k in 0 until n) {
            val t = total * k / (n - 1)
            while (j < count - 2 && cum[j + 1] < t) j++
            val seg = max(cum[j + 1] - cum[j], 1e-6f)
            val f = ((t - cum[j]) / seg).coerceIn(0f, 1f)
            ox[k] = xs[j] + (xs[j + 1] - xs[j]) * f
            oy[k] = ys[j] + (ys[j + 1] - ys[j]) * f
        }
        return ox to oy
    }

    fun setShapeKind(kind: ShapeKind) {
        shapeKind = kind
        // A shape being edited changes kind and keeps its box.
        post {
            editShape?.let {
                it.kind = kind
                if (kind != ShapeKind.Line && it.hh < 1f) it.hh = (it.hw * 0.6f).coerceAtLeast(1f)
                updateEditPreview()
            }
            requestState()
        }
    }

    fun setShapePerfect(value: Boolean) {
        shapePerfect = value
        requestState()
    }

    fun setShapeSides(value: Int) {
        shapeSides = value.coerceIn(3, 24)
        post {
            editShape?.let { it.sides = shapeSides; updateEditPreview() }
            requestState()
        }
    }

    private fun endStroke(liftedNs: Long = 0L) {
        InkTrace.end()
        val layer = strokeLayer
        val brush = strokePreset
        val tileCapture = painter.tileCapture
        painter.end(liftedNs)
        painter.clearTileCapture()
        FrameLogger.strokeActive = false
        engine.endStrokeCache()
        val touched = Rect(painter.dirty)
        painter.dirty.setEmpty()
        if (layer != null && !touched.isEmpty) {
            val (label, kind) = when (brush?.category) {
                BrushCategory.Eraser -> "Erase stroke" to EditKind.Erase
                BrushCategory.Smudge -> "Smudge stroke" to EditKind.Stroke
                else -> "Brush stroke" to EditKind.Stroke
            }
            val patchText = when {
                shapeDragging -> shapeKind.label
                quickShaping -> "QuickShape " + (qsShape?.kind ?: "line")
                else -> label
            }
            val sizePx = (brush?.size ?: 0f).roundToInt()
            val detail = if (brush != null) "${brush.name} · $sizePx px" else ""
            val swatch = if (brush?.category == BrushCategory.Eraser) 0 else color
            if (tileCapture != null) {
                engine.makeTilePatch(layer, tileCapture, touched, patchText, kind, detail, swatch)?.let {
                    history.push(it)
                }
            } else {
                engine.makePatch(layer, touched, patchText, kind, detail, swatch)?.let {
                    history.push(it)
                }
            }
            layer.touch()
            engine.strokeCount++
            // The colour only becomes "recent" once it has been used.
            if (brush?.category == BrushCategory.Brush) addRecent(swatch)
        } else {
            tileCapture?.release()
        }
        strokeLayer = null
        strokePreset = null
        shapeDragging = false
        quickShaping = false
        TileCache.active?.let { if (it.evictEveryOp) it.evictTo() }
        requestState()
    }

    // ------------------------------------------------------------- selection

    private fun beginSelectionOrMove(x: Float, y: Float) {
        val region = engine.selection
        val inside = region != null && region.contains(x.toInt(), y.toInt())
        if (selectionShape == SelectionShape.Automatic) {
            // A tap always re-runs the wand, even inside an existing selection;
            // if the finger then drags, the gesture turns into moving the
            // outline instead (see the move handler).
            autoSelectPending = true
            autoSelectX = x
            autoSelectY = y
            autoSelectCanMove = inside
            if (inside) {
                selectionMoveBase = Region(region!!)
                selectionMoveStartX = x
                selectionMoveStartY = y
            }
            return
        }
        if (inside) {
            movingSelection = true
            selectionMoveBase = Region(region!!)
            selectionMoveStartX = x
            selectionMoveStartY = y
            return
        }
        beginSelection(x, y)
    }

    private fun moveSelection(x: Float, y: Float) {
        val base = selectionMoveBase ?: return
        val dx = (x - selectionMoveStartX).roundToInt()
        val dy = (y - selectionMoveStartY).roundToInt()
        val moved = Region(base)
        moved.translate(dx, dy)
        engine.setSelection(moved)
    }

    private fun beginSelection(x: Float, y: Float) {
        if (selectionShape == SelectionShape.Automatic) {
            // Defer the flood fill until the finger lifts. A two-finger pan
            // cancels the gesture, so panning never re-runs the wand.
            autoSelectPending = true
            autoSelectX = x
            autoSelectY = y
            return
        }
        selecting = true
        selectStartX = x
        selectStartY = y
        selectLastX = x
        selectLastY = y
        val path = Path()
        if (selectionShape == SelectionShape.Lasso) path.moveTo(x, y)
        selectingPath = path
        selectionPreview = path
    }

    private fun updateSelection(x: Float, y: Float) {
        val path = selectingPath ?: return
        when (selectionShape) {
            SelectionShape.Rectangle -> {
                path.reset()
                path.addRect(
                    min(selectStartX, x), min(selectStartY, y),
                    max(selectStartX, x), max(selectStartY, y),
                    Path.Direction.CW
                )
            }
            SelectionShape.Ellipse -> {
                path.reset()
                path.addOval(
                    RectF(
                        min(selectStartX, x), min(selectStartY, y),
                        max(selectStartX, x), max(selectStartY, y)
                    ),
                    Path.Direction.CW
                )
            }
            SelectionShape.Lasso -> {
                if (hypot(x - selectLastX, y - selectLastY) > 1.5f) {
                    path.lineTo(x, y)
                    selectLastX = x
                    selectLastY = y
                }
            }
            SelectionShape.Automatic -> Unit
        }
        selectionPreview = path
    }

    private fun endSelection() {
        val path = selectingPath
        selecting = false
        selectingPath = null
        selectionPreview = null
        if (path == null) return
        if (selectionShape == SelectionShape.Lasso) path.close()
        val region = SelectionUtil.pathToRegion(path, engine.width, engine.height)
        engine.applySelection(region, selectionOp)
        // Stay in the selection tool so the outline can be dragged around;
        // picking a brush clips painting to the selection.
        requestState()
    }

    /** Runs the deferred magic wand for a completed tap. */
    private fun runAutoSelect() {
        cancellable({}) { runAutoSelectWork() }
    }

    private fun runAutoSelectWork() {
        if (!autoSelectPending) return
        autoSelectPending = false
        autoSelectCanMove = false
        selectionMoveBase = null
        val x = autoSelectX.toInt().coerceIn(0, engine.width - 1)
        val y = autoSelectY.toInt().coerceIn(0, engine.height - 1)
        val step = if (engine.width.toLong() * engine.height > 1_000_000L) 2 else 1
        val grid = engine.compositeGrid(step)
        val region = try {
            SelectionUtil.magicWandGrid(grid, x, y, wandTolerance)
        } finally {
            grid.release()
        }
        engine.applySelection(region, selectionOp)
        requestState()
    }

    // ----------------------------------------------------------- transform

    private fun beginTransformDrag(x: Float, y: Float) {
        val t = transform ?: return
        transformDragStart = t.state()
        // On a handle (distort corner, warp point): that handle follows the pen.
        val pts = t.handles()
        val reach = 34f / max(view.scale, 0.0001f)
        var best = -1
        var bestD = reach
        for (i in 0 until pts.size / 2) {
            val d = hypot(x - pts[i * 2], y - pts[i * 2 + 1])
            if (d <= bestD) { bestD = d; best = i }
        }
        if (best >= 0) {
            draggingTransformHandle = best
            return
        }
        draggingTransform = true
        dragLastDocX = x
        dragLastDocY = y
    }

    fun chooseTransformMode(mode: TransformMode) = post {
        val t = transform
        if (mode == TransformMode.Tilt3D && t != null && t.mode != TransformMode.Tilt3D && !t.begin3D()) {
            onMessage?.invoke("A warped picture can't be tilted in 3D. Tilt it first, then warp.")
            return@post
        }
        transformMode = mode
        t?.mode = mode
        requestState()
    }

    /** The content being transformed, turned in 3D (see [TransformSession.set3D]). */
    fun setTransform3D(tilt: Float, turn: Float, spin: Float, depth: Float) = post {
        val t = transform ?: return@post
        if (t.mode != TransformMode.Tilt3D) return@post
        t.set3D(tilt, turn, spin, depth)
        requestState()
    }

    /** A one-finger drag in 3D mode: sideways turns the content, up and down tips it. */
    private var tilting3D = false
    private var tiltLastX = 0f
    private var tiltLastY = 0f

    private fun beginTilt(sx: Float, sy: Float) {
        val t = transform ?: return
        transformDragStart = t.state()
        tilting3D = true
        tiltLastX = sx
        tiltLastY = sy
    }

    private fun moveTilt(sx: Float, sy: Float) {
        val t = transform ?: return
        val dx = sx - tiltLastX
        val dy = sy - tiltLastY
        tiltLastX = sx
        tiltLastY = sy
        t.set3D(t.tilt - dy * 0.3f, t.turn + dx * 0.3f, t.spin, t.depth)
    }

    /** Distort corners / warp points, and the outline, for the renderer (document px). */
    fun transformHandles(): FloatArray? = transform?.handles()
    fun transformOutlines(): List<FloatArray>? = transform?.outlines()

    private fun startTransform(explain: Boolean = false) {
        if (transform != null) return
        val layer = engine.activeLayer ?: return
        if (!editable(layer)) {
            if (explain) onMessage?.invoke(
                when {
                    layer.locked -> "This layer is locked."
                    !layer.visible -> "This layer is hidden: show it to transform it."
                    else -> "This layer's folder is hidden or locked."
                }
            )
            return
        }
        if (blockedByPreview()) return
        if (layer.text != null && engine.selection == null && !(layer.editMask && layer.hasMask) && engine.activeGroupId == 0L) {
            // Moved, resized and turned as text: no pixel is resampled.
            openTextTool()
            text.beginExisting(layer, focusText = false)
            onMessage?.invoke("Drag the text to move it, a corner to resize it, the top dot to turn it.")
            requestState()
            return
        }
        // 3D is for the transform it was chosen in; a new one starts flat.
        if (transformMode == TransformMode.Tilt3D) transformMode = TransformMode.Free
        transform = TransformSession(engine, layer, engine.selection).also {
            it.mode = transformMode
            if (transformMode == TransformMode.Tilt3D) it.begin3D()
        }
        engine.markDirtyAll()
        requestState()
    }

    private fun commitTransformInternal() = working { commitTransformInternalWork() }

    private fun commitTransformInternalWork() {
        val current = transform ?: return
        val action = current.commit()
        transform = null
        if (action != null) history.push(action)
        engine.markDirtyAll()
        requestState()
    }

    private fun cancelTransformInternal() {
        transform?.cancel()
        transform = null
        engine.markDirtyAll()
        requestState()
    }

    fun commitTransform() = post { commitTransformInternal() }

    fun cancelTransform() = post { cancelTransformInternal() }

    fun flipTransform(horizontal: Boolean) {
        post {
            val t = transform ?: return@post
            if (horizontal) t.flipHorizontal() else t.flipVertical()
            requestState()
        }
    }

    // -------------------------------------------------------------- tools

    /** Tool settings as JSON, for carrying them to the next project. */
    fun toolStateJson(): String = org.json.JSONObject().apply {
        put("tool", tool.name)
        put("activePresetId", activePresetId)
        put("color", color)
        put("assist", assist.toDouble())
        put("quickShape", quickShapeEnabled)
        put("fillTolerance", fillTolerance)
        put("fillLayerOnly", fillLayerOnly)
        put("fillSelection", fillSelection)
        put("fillExpand", fillExpand)
        put("fillGap", fillGap)
        put("cloneAllLayers", cloneAllLayers)
        put("effects", org.json.JSONObject().apply {
            for ((k, v) in effectParamsByKind) put(k.name, org.json.JSONArray(v.map { it.toDouble() }))
        })
        put("wandTolerance", wandTolerance)
        put("eyedropperLayerOnly", eyedropperLayerOnly)
        put("selectionShape", selectionShape.name)
        put("colorMode", colorMode.name)
        put("harmony", harmony.name)
    }.toString()

    /** Restores [toolStateJson]; unknown or missing values keep the current ones. */
    fun applyToolState(json: String) {
        val o = runCatching { org.json.JSONObject(json) }.getOrNull() ?: return
        o.optString("activePresetId", "").takeIf { id -> presets.any { it.id == id } }?.let { selectPreset(it) }
        Tool.entries.firstOrNull { it.name == o.optString("tool") }?.let { t ->
            if (t != Tool.Transform) chooseTool(t)
        }
        if (o.has("color")) color = o.getInt("color")
        assist = o.optDouble("assist", assist.toDouble()).toFloat().coerceIn(0f, 1f)
        quickShapeEnabled = o.optBoolean("quickShape", quickShapeEnabled)
        fillTolerance = o.optInt("fillTolerance", fillTolerance)
        fillLayerOnly = o.optBoolean("fillLayerOnly", fillLayerOnly)
        fillSelection = o.optBoolean("fillSelection", fillSelection)
        fillExpand = o.optInt("fillExpand", fillExpand)
        fillGap = o.optInt("fillGap", fillGap).coerceIn(0, FILL_GAP_MAX)
        cloneAllLayers = o.optBoolean("cloneAllLayers", cloneAllLayers)
        o.optJSONObject("effects")?.let { e ->
            for (k in AdjustmentKind.entries) {
                val a = e.optJSONArray(k.name) ?: continue
                val d = EffectSettings.defaults(k)
                effectParamsByKind[k] = FloatArray(d.size) { i -> if (i < a.length()) a.optDouble(i, d[i].toDouble()).toFloat() else d[i] }
            }
        }
        wandTolerance = o.optInt("wandTolerance", wandTolerance)
        eyedropperLayerOnly = o.optBoolean("eyedropperLayerOnly", eyedropperLayerOnly)
        SelectionShape.entries.firstOrNull { it.name == o.optString("selectionShape") }?.let { selectionShape = it }
        ColorMode.entries.firstOrNull { it.name == o.optString("colorMode") }?.let { colorMode = it }
        Harmony.entries.firstOrNull { it.name == o.optString("harmony") }?.let { harmony = it }
        requestState()
    }

    /** A fresh session's tool settings from the user's defaults (Settings). */
    fun applyDefaults(
        tool0: Tool, brushId: String, eraserId: String, smudgeId: String,
        color0: Int, assist0: Float, fillTolerance0: Int, quickShape0: Boolean
    ) {
        // The eraser and blender pick their default when first chosen.
        defaultPresetFor[BrushCategory.Brush] = brushId
        defaultPresetFor[BrushCategory.Eraser] = eraserId
        defaultPresetFor[BrushCategory.Smudge] = smudgeId
        presets.firstOrNull { it.id == brushId && it.category == BrushCategory.Brush }?.let { activePresetId = it.id }
        color = color0
        assist = assist0.coerceIn(0f, 1f)
        fillTolerance = fillTolerance0
        quickShapeEnabled = quickShape0
        applyToolOptionDefaults(com.yume.app.data.Customization.toolDefaults)
        if (tool0 != Tool.Brush && tool0 != Tool.Transform) chooseTool(tool0)
        requestState()
    }

    /** Each tool's starting options from Settings (JSON; missing keys keep the built-in ones). */
    fun applyToolOptionDefaults(json: String) {
        val o = runCatching { org.json.JSONObject(json) }.getOrNull() ?: return
        SelectionShape.entries.firstOrNull { it.name == o.optString("selectionShape") }?.let { selectionShape = it }
        wandTolerance = o.optInt("wandTolerance", wandTolerance).coerceIn(1, 100)
        fillLayerOnly = o.optBoolean("fillLayerOnly", fillLayerOnly)
        fillSelection = o.optBoolean("fillSelection", fillSelection)
        fillExpand = o.optInt("fillExpand", fillExpand).coerceIn(0, 8)
        fillGap = o.optInt("fillGap", fillGap).coerceIn(0, FILL_GAP_MAX)
        cloneAllLayers = o.optBoolean("cloneAllLayers", cloneAllLayers)
        o.optJSONObject("effects")?.let { e ->
            for (k in AdjustmentKind.entries) {
                val a = e.optJSONArray(k.name) ?: continue
                val d = EffectSettings.defaults(k)
                effectParamsByKind[k] = FloatArray(d.size) { i -> if (i < a.length()) a.optDouble(i, d[i].toDouble()).toFloat() else d[i] }
            }
        }
        Gradients.Kind.entries.firstOrNull { it.name == o.optString("gradientKind") }?.let { gradientKind = it }
        ShapeKind.entries.firstOrNull { it.name == o.optString("shapeKind") }?.let { shapeKind = it }
        shapePerfect = o.optBoolean("shapePerfect", shapePerfect)
        shapeSides = o.optInt("shapeSides", shapeSides).coerceIn(3, 12)
        LiquifyMode.entries.firstOrNull { it.name == o.optString("liquifyMode") }?.let { liquifyMode = it }
        liquifySize = o.optDouble("liquifySize", liquifySize.toDouble()).toFloat().coerceIn(10f, 600f)
        liquifyStrength = o.optDouble("liquifyStrength", liquifyStrength.toDouble()).toFloat().coerceIn(0f, 1f)
    }

    /** Preset each brush family starts with when first chosen (id, empty = first). */
    private val defaultPresetFor = HashMap<BrushCategory, String>()

    /** The preset last used in each brush family, so switching back restores it. */
    private val lastPresetFor = HashMap<BrushCategory, String>()

    private fun rememberActivePreset() {
        presets.firstOrNull { it.id == activePresetId }?.let { lastPresetFor[it.category] = it.id }
    }

    fun chooseTool(newTool: Tool) {
        if (newTool == tool) {
            // Transform again after one was applied or cancelled (or refused).
            if (newTool == Tool.Transform) post { if (transform == null) startTransform(explain = true) }
            return
        }
        // Leaving the transform tool commits what the user arranged.
        if (tool == Tool.Transform && transform != null) {
            post { commitTransformInternal() }
        }
        // A pending adjustment preview stays pending across tool changes
        // (drawing waits for Apply / Cancel).
        if (tool == Tool.Liquify && newTool != Tool.Liquify) post { liquify.releaseBase() }
        if (tool == Tool.Shape && newTool != Tool.Shape) post { applyEditShapeInternal() }
        if (tool == Tool.Text && newTool != Tool.Text) post { text.commit() }
        rememberActivePreset()
        tool = newTool
        when (newTool) {
            Tool.Brush -> category = BrushCategory.Brush
            Tool.Eraser -> category = BrushCategory.Eraser
            Tool.Smudge -> category = BrushCategory.Smudge
            Tool.Clone -> category = BrushCategory.Brush
            Tool.Selection, Tool.Transform, Tool.Fill, Tool.Gradient,
            Tool.Shape, Tool.Liquify, Tool.Text, Tool.Picker -> Unit
        }
        if (newTool == Tool.Brush || newTool == Tool.Eraser || newTool == Tool.Smudge || newTool == Tool.Clone) {
            val list = presetsOf(category)
            if (list.none { it.id == activePresetId }) {
                // The one used last in this family, else the user's default.
                val last = lastPresetFor[category]
                val wanted = defaultPresetFor[category]
                activePresetId = list.firstOrNull { it.id == last }?.id
                    ?: list.firstOrNull { it.id == wanted }?.id ?: list.first().id
            }
        }
        if (newTool == Tool.Transform) {
            post { startTransform(explain = true) }
        }
        requestState()
    }

    fun selectPreset(id: String) {
        rememberActivePreset()
        activePresetId = id
        presets.firstOrNull { it.id == id }?.let { p ->
            when (p.category) {
                // The clone tool paints with brushes: choosing one keeps cloning.
                BrushCategory.Brush -> if (tool != Tool.Clone) tool = Tool.Brush
                BrushCategory.Eraser -> tool = Tool.Eraser
                BrushCategory.Smudge -> tool = Tool.Smudge
            }
            category = p.category
        }
        requestState()
    }

    fun updatePreset(block: (BrushPreset) -> BrushPreset) {
        val id = activePresetId
        presets = presets.map { if (it.id == id) block(it) else it }
        onPresetsChanged?.invoke(presets)
        requestState()
    }

    fun chooseColorMode(mode: ColorMode) {
        colorMode = mode
        requestState()
    }

    fun chooseHarmony(scheme: Harmony) {
        harmony = scheme
        requestState()
    }

    /** Restores a built-in brush to its factory settings. */
    fun resetActivePreset() {
        val current = presets.firstOrNull { it.id == activePresetId } ?: return
        if (!current.builtIn) return
        val factory = BrushLibrary.defaults.firstOrNull { it.id == current.id } ?: return
        presets = presets.map { if (it.id == current.id) factory else it }
        onPresetsChanged?.invoke(presets)
        requestState()
    }

    /** Saves the current settings as a new preset in the active family. */
    fun savePresetAs(name: String) {
        val source = activePreset
        val id = "user-${System.currentTimeMillis()}"
        val created = source.copy(
            id = id,
            name = name.ifBlank { "Custom" },
            builtIn = false,
            group = "Custom"
        )
        val index = presets.indexOfFirst { it.id == source.id }
        val list = presets.toMutableList()
        list.add(if (index >= 0) index + 1 else list.size, created)
        presets = list
        activePresetId = id
        onPresetsChanged?.invoke(presets)
        requestState()
    }

    /** Adds imported presets after the active one and selects the first. */
    fun importPresets(list: List<BrushPreset>) {
        if (list.isEmpty()) return
        val index = presets.indexOfFirst { it.id == activePresetId }
        val all = presets.toMutableList()
        all.addAll(if (index >= 0) index + 1 else all.size, list)
        presets = all
        val first = list.first()
        tool = when (first.category) {
            BrushCategory.Eraser -> Tool.Eraser
            BrushCategory.Smudge -> Tool.Smudge
            BrushCategory.Brush -> Tool.Brush
        }
        category = first.category
        activePresetId = first.id
        onPresetsChanged?.invoke(presets)
        requestState()
    }

    /** Removes a user preset (built-ins cannot be deleted). */
    fun deleteActivePreset() {
        val current = presets.firstOrNull { it.id == activePresetId } ?: return
        if (current.builtIn) return
        val remaining = presets.filter { it.id != current.id }
        if (remaining.isEmpty()) return
        presets = remaining
        val sameFamily = remaining.filter { it.category == current.category }
        activePresetId = (sameFamily.firstOrNull() ?: remaining.first()).id
        onPresetsChanged?.invoke(presets)
        requestState()
    }

    fun setBrushSize(value: Float) =
        updatePreset { it.copy(size = value.coerceIn(1f, 900f)) }

    fun setBrushOpacity(value: Float) =
        updatePreset { it.copy(opacity = value.coerceIn(0.02f, 1f)) }

    fun updateAssist(value: Float) {
        assist = value.coerceIn(0f, 1f)
        requestState()
    }

    fun setQuickShape(value: Boolean) {
        quickShapeEnabled = value
        requestState()
    }

    fun chooseColor(value: Int) {
        if (Color.alpha(value) == 0) return
        // Picking a colour does not make it recent; only using it on the canvas
        // does (see endStroke / fillLayer).
        color = value
        // With a text open, the colour is for it.
        if (tool == Tool.Text) post { if (text.editing) setTextColor(value) }
        requestState()
    }

    /** Back to the colour painted with before this one (and again to return). */
    fun swapColor() {
        val other = recentColors.firstOrNull { it != color } ?: return
        chooseColor(other)
    }

    private fun addRecent(value: Int) {
        if (recentColors.firstOrNull() == value) return
        recentColors.remove(value)
        recentColors.add(0, value)
        while (recentColors.size > 12) recentColors.removeAt(recentColors.size - 1)
    }

    private fun sampleColor(x: Float, y: Float) {
        val px = x.toInt().coerceIn(0, engine.width - 1)
        val py = y.toInt().coerceIn(0, engine.height - 1)
        val sampled = if (eyedropperLayerOnly) {
            engine.activeLayer?.tiles?.getPixel(px, py) ?: return
        } else {
            engine.currentCompositePixel(px, py)
        }
        if (Color.alpha(sampled) == 0) return
        color = sampled
        requestState()
    }

    fun chooseEyedropperSource(layerOnly: Boolean) {
        eyedropperLayerOnly = layerOnly
        requestState()
    }

    fun chooseFillTolerance(value: Int) {
        fillTolerance = value.coerceIn(1, TOLERANCE_MAX)
        requestState()
    }

    fun chooseFillLayerOnly(value: Boolean) {
        fillLayerOnly = value
        requestState()
    }

    fun chooseFillSelection(value: Boolean) {
        fillSelection = value
        requestState()
    }

    fun chooseFillExpand(value: Int) {
        fillExpand = value.coerceIn(0, 4)
        requestState()
    }

    fun chooseFillGap(value: Int) {
        fillGap = value.coerceIn(0, FILL_GAP_MAX)
        requestState()
    }

    fun chooseCloneAllLayers(value: Boolean) {
        cloneAllLayers = value
        requestState()
    }

    /** Sets where the clone tool copies from; the next stroke fixes the offset. */
    fun setCloneSource(x: Float, y: Float) {
        cloneSourceX = x.coerceIn(0f, engine.width.toFloat())
        cloneSourceY = y.coerceIn(0f, engine.height.toFloat())
        cloneDx = Float.NaN
        cloneDy = Float.NaN
        requestState()
    }

    fun clearCloneSource() = post {
        cloneSourceX = Float.NaN
        cloneSourceY = Float.NaN
        cloneDx = Float.NaN
        cloneDy = Float.NaN
        requestState()
    }

    /**
     * Where the clone source marker goes (document px), or null: under the
     * brush plus the offset while painting or hovering once aligned, else on
     * the source itself.
     */
    fun cloneMarker(): FloatArray? {
        if (tool != Tool.Clone || cloneSourceX.isNaN()) return null
        if (!cloneDx.isNaN()) {
            val live = liveCursor()
            if (live != null) return floatArrayOf(live[0] + cloneDx, live[1] + cloneDy)
            if (hoverVisible) return floatArrayOf(hoverX + cloneDx, hoverY + cloneDy)
        }
        return floatArrayOf(cloneSourceX, cloneSourceY)
    }

    /** Where the last paint bucket spent its time (harness timing). */
    @Volatile var lastFillProfile: String = ""

    /** Paint bucket at a document point (harness / programmatic use). */
    fun fillAt(x: Float, y: Float, color: Int = this.color) = post { fillAtInternal(x, y, color, false) }

    /**
     * ColorDrop: the colour chip was dragged onto the canvas and released at
     * view coordinates ([vx], [vy]). Fills the region under it with the current
     * colour, sampled from every visible layer as Procreate does.
     */
    fun colorDropAt(vx: Float, vy: Float) = post {
        val doc = FloatArray(2)
        view.toDocument(vx, vy, doc)
        fillAtInternal(doc[0], doc[1], dropColor(), true)
    }

    /** ColorDrop's colour: the current colour at the current opacity setting. */
    private fun dropColor(): Int {
        val a = (Color.alpha(color) * brushOpacity.coerceIn(0f, 1f) + 0.5f).toInt().coerceIn(1, 255)
        return (color and 0x00FFFFFF) or (a shl 24)
    }

    // ColorDrop with a threshold: drop and hold, then slide to adjust. The
    // paint bucket shares it: press and drag sideways.
    private var dropX = 0f
    private var dropY = 0f
    private var dropVersion = -1
    /**
     * A drop or bucket drag is being adjusted. Refills queued by the slide
     * run only while it is: after the finger lifts or the touch turns into a
     * pan, a late one would fill again.
     */
    private var dropActive = false
    @Volatile private var dropPendingTolerance = -1
    /** The colour and sampling of the fill being adjusted. */
    private var dropFill = 0
    private var dropComposite = true

    /** The chip was held still over the canvas: fill there and remember it. */
    fun colorDropBegin(vx: Float, vy: Float) = post {
        val doc = FloatArray(2)
        view.toDocument(vx, vy, doc)
        dropX = doc[0]
        dropY = doc[1]
        dropFill = dropColor()
        dropComposite = true
        dropActive = true
        val before = history.version
        fillAtInternal(dropX, dropY, dropFill, true)
        dropVersion = if (history.version != before) history.version else -1
    }

    /**
     * The finger slides while held: refill the same spot at [tolerance]
     * (the previous preview fill is undone first). Calls coalesce: only the
     * latest value is applied.
     */
    fun colorDropAdjust(tolerance: Int) {
        val first = dropPendingTolerance < 0
        dropPendingTolerance = tolerance.coerceIn(1, TOLERANCE_MAX)
        if (!first) return
        post {
            val t = dropPendingTolerance
            dropPendingTolerance = -1
            if (!dropActive || t < 0 || t == fillTolerance && dropVersion == history.version) return@post
            if (dropVersion >= 0 && dropVersion == history.version) doUndo()
            fillTolerance = t
            val before = history.version
            fillAtInternal(dropX, dropY, dropFill, dropComposite)
            dropVersion = if (history.version != before) history.version else -1
            requestState()
        }
    }

    /** Paint bucket drag: refill the pressed spot at [tolerance] (coalesced). */
    private var fillAdjusting = false
    private var fillAdjustBase = 0

    private fun adjustFillTolerance(tolerance: Int) = colorDropAdjust(tolerance)

    /** Marks [id] as the reference layer (fills follow its lines), or clears it. */
    fun toggleReference(id: Long) = post {
        val layer = engine.layerById(id) ?: return@post
        val on = !layer.reference
        for (l in engine.layers) l.reference = false
        layer.reference = on
        touchProperties()
        requestState()
    }

    /** The finger lifted: keep the last fill (and its tolerance for next time). */
    fun colorDropEnd() = post {
        dropActive = false
        dropVersion = -1
        requestState()
    }

    /**
     * Flood-fills the region around (x, y) on the active layer (or its mask).
     *
     * The region comes from the streaming wand grid at full resolution, over
     * the composite or the current layer only, so a fill never materialises a
     * canvas-sized bitmap. It is grown by [fillExpand] px so anti-aliased line
     * edges do not leave a halo, clipped to the selection, and painted per tile
     * through the store's write canvas with an integer-rect clip path, which is
     * exact and identical on the dense and the sparse store.
     */
    private fun fillAtInternal(fx: Float, fy: Float, fillColor: Int, compositeOnly: Boolean) {
        var cap: TileCapture? = null
        cancellable({
            cap?.let {
                it.restore()
                it.release()
                engine.markDirtyAll()
            }
        }) { fillAtWork(fx, fy, fillColor, compositeOnly) { cap = it } }
    }

    /**
     * [paint] drawn over a flat tile ([before] = its shared solid, or null
     * for an absent tile reading as [defaultPixel]): the shared solid of the
     * result, or null when it is not flat. Drawn on a real tile-sized copy, so
     * the bytes are exactly those of drawing on the tile itself.
     */
    private fun flatFillResult(before: Bitmap?, defaultPixel: Int, w: Int, h: Int, paint: Paint): Bitmap? {
        val scratch = before?.copy(Bitmap.Config.ARGB_8888, true)
            ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
                if (defaultPixel != 0) {
                    val px = IntArray(w * h) { defaultPixel }
                    it.copyPixelsFromBuffer(java.nio.IntBuffer.wrap(px))
                }
            }
        try {
            if (scratch.width != w || scratch.height != h) return null
            Canvas(scratch).drawPaint(paint)
            val buf = java.nio.IntBuffer.allocate(w * h)
            scratch.copyPixelsToBuffer(buf)
            val px = buf.array()
            val raw = px[0]
            for (v in px) if (v != raw) return null
            return SolidTiles.obtain(scratch, raw, scratch.getPixel(0, 0))
        } finally {
            scratch.recycle()
        }
    }

    private fun fillAtWork(fx: Float, fy: Float, fillColor: Int, compositeOnly: Boolean, onCapture: (TileCapture) -> Unit) {
        celForPainting()
        val layer = engine.activeLayer ?: return
        if (!editable(layer) || layer.offFrame || blockedByText(layer)) return
        if (blockedByPreview()) return
        val x = fx.toInt()
        val y = fy.toInt()
        if (x !in 0 until engine.width || y !in 0 until engine.height) return
        val t0 = System.nanoTime()
        val store = layer.paintStore
        val mask = layer.editMask && layer.hasMask
        val sel = engine.selection
        val region: android.graphics.Region
        if (fillSelection && sel != null && sel.contains(x, y)) {
            region = android.graphics.Region(sel)
        } else {
            fun storeGrid(s: TileStore) = WandGrid(
                engine.width, engine.height, 1,
                s as? SparseTileStore,
                if (s.isSparse) null else s.sharedBitmap(),
                if (s.isSparse) s.defaultPixel else 0
            )
            // A reference layer (its lines) decides the regions unless the
            // fill samples the current layer only.
            val reference = engine.layers.firstOrNull { it.reference }
            val grid = when {
                fillLayerOnly && !compositeOnly -> storeGrid(store)
                reference != null -> storeGrid(reference.tiles)
                else -> {
                    engine.flushAll()
                    engine.compositeGrid(1)
                }
            }
            region = try {
                SelectionUtil.magicWandGrid(grid, x, y, fillTolerance, fillGap)
            } finally {
                grid.release()
            }
            if (fillExpand > 0 && !region.isEmpty) {
                val grown = android.graphics.Region(region)
                val shifted = android.graphics.Region()
                for (d in 1..fillExpand) {
                    for ((dx, dy) in listOf(d to 0, -d to 0, 0 to d, 0 to -d)) {
                        shifted.set(region)
                        shifted.translate(dx, dy)
                        grown.op(shifted, android.graphics.Region.Op.UNION)
                    }
                }
                region.set(grown)
            }
            region.op(0, 0, engine.width, engine.height, android.graphics.Region.Op.INTERSECT)
            if (sel != null) region.op(sel, android.graphics.Region.Op.INTERSECT)
        }
        if (region.isEmpty) return
        val bounds = Rect(region.bounds)
        if (!bounds.intersect(0, 0, engine.width, engine.height)) return
        val t1 = System.nanoTime()
        val capture = TileOps.capture(store, bounds)
        onCapture(capture)
        val paint = android.graphics.Paint().apply {
            // Masks are alpha coverage (composited with DST_IN): a mask fill
            // hides, exactly like painting a mask (DST_OUT) does.
            color = if (mask) 0xFF000000.toInt() else fillColor
            isAntiAlias = false
            blendMode = when {
                mask -> android.graphics.BlendMode.DST_OUT
                layer.alphaLock -> android.graphics.BlendMode.SRC_ATOP
                else -> android.graphics.BlendMode.SRC_OVER
            }
        }
        if (store.isSparse) {
            // Tile by tile, each clipped to its own part of the region (one
            // path for the whole region was gigabytes for a fragmented region,
            // a fill around noise or texture). Same bytes as drawing it all.
            // A tile the region covers completely: an opaque fill is just the
            // colour, and any fill over a flat tile is flat too, so both
            // become one shared solid each (no pixels to draw or keep).
            val sp = store as? SparseTileStore
            val opaqueNormal = !mask && !layer.alphaLock && Color.alpha(fillColor) == 255
            val flatResults = HashMap<Long, Bitmap?>()
            val ts = store.tileSize
            val tile = Rect()
            val part = android.graphics.Region()
            for (ty in bounds.top / ts..(bounds.bottom - 1) / ts) {
                for (tx in bounds.left / ts..(bounds.right - 1) / ts) {
                    OpCancel.check()
                    tile.set(tx * ts, ty * ts, min(engine.width, (tx + 1) * ts), min(engine.height, (ty + 1) * ts))
                    part.set(region)
                    if (!part.op(tile, android.graphics.Region.Op.INTERSECT) || part.isEmpty) continue
                    if (part.isRect && part.bounds == tile) {
                        if (opaqueNormal) {
                            store.fillRect(tile, fillColor)
                            continue
                        }
                        val flat = sp?.flatColourAt(tx, ty) ?: -1L
                        if (sp != null && flat >= 0L) {
                            // The fill drawn once on a copy of the flat tile.
                            val fk = (flat shl 24) xor (tile.width().toLong() shl 12) xor tile.height().toLong()
                            val result = flatResults.getOrPut(fk) {
                                flatFillResult(sp.sharedSolidAt(tx, ty), store.defaultPixel, tile.width(), tile.height(), paint)
                            }
                            if (result != null) {
                                store.putTileRegion(tx, ty, tile, result)
                                continue
                            }
                        }
                        store.withWriteCanvas(Rect(tile)) { c ->
                            val save = c.save()
                            c.clipRect(tile)
                            c.drawPaint(paint)
                            c.restoreToCount(save)
                        }
                    } else {
                        val partPath = SelectionUtil.regionFillPath(part)
                        store.withWriteCanvas(Rect(part.bounds)) { c ->
                            val save = c.save()
                            c.clipPath(partPath)
                            c.drawPaint(paint)
                            c.restoreToCount(save)
                        }
                    }
                }
            }
        } else {
            val path = SelectionUtil.regionFillPath(region)
            store.withWriteCanvas(bounds) { c ->
                val save = c.save()
                c.clipPath(path)
                c.drawPaint(paint)
                c.restoreToCount(save)
            }
        }
        val t2 = System.nanoTime()
        engine.makeTilePatch(
            layer, capture, bounds, "Fill", EditKind.LayerFill, "Tolerance ${tolerancePercent(fillTolerance)}%", fillColor
        )?.let { history.push(it) }
        val t3 = System.nanoTime()
        lastFillProfile = "[${SelectionUtil.lastProfile}] region=${(t1 - t0) / 1_000_000}ms paint=${(t2 - t1) / 1_000_000}ms history=${(t3 - t2) / 1_000_000}ms"
        layer.touch()
        engine.markDirty(bounds)
        if (!mask) addRecent(fillColor)
        requestState()
    }

    fun chooseGradientKind(kind: Gradients.Kind) {
        gradientKind = kind
        requestState()
    }

    fun chooseGradientSecond(value: Int) {
        gradientSecond = value
        requestState()
    }

    /** Swaps the current colour and the gradient's end colour. */
    fun swapGradientColors() {
        val second = gradientSecond
        // A transparent end colour swaps to an opaque start: keep its RGB.
        gradientSecond = color
        color = if ((second ushr 24) == 0) second or 0xFF000000.toInt() else second
        requestState()
    }

    /** Applies a gradient from (x0, y0) to (x1, y1) in document px (harness / API). */
    fun applyGradient(x0: Float, y0: Float, x1: Float, y1: Float) = post {
        applyGradientInternal(x0, y0, x1, y1)
    }

    /**
     * Paints the gradient over the whole active layer (or mask), clipped to the
     * selection. The pixels are generated 256 px at a time and blitted 1:1, so
     * neither store needs a canvas-sized bitmap and both produce the same bytes.
     */
    private fun applyGradientInternal(x0: Float, y0: Float, x1: Float, y1: Float) {
        val layer = engine.activeLayer ?: return
        if (!editable(layer)) return
        if (blockedByPreview() || blockedByText(layer)) return
        val store = layer.paintStore
        val mask = layer.editMask && layer.hasMask
        val sel = engine.selection
        val bounds = Rect(0, 0, engine.width, engine.height)
        if (sel != null && !bounds.intersect(sel.bounds)) return
        val capture = TileOps.capture(store, bounds)
        val selPath = sel?.let { SelectionUtil.regionFillPath(it) }
        val c1 = color
        val c2 = gradientSecond
        val kind = gradientKind
        val paint = android.graphics.Paint().apply {
            isFilterBitmap = false
            blendMode = when {
                mask -> android.graphics.BlendMode.DST_OUT
                layer.alphaLock -> android.graphics.BlendMode.SRC_ATOP
                else -> android.graphics.BlendMode.SRC_OVER
            }
        }
        val clip = Rect()
        val chunk = 256
        val px = IntArray(chunk * chunk)
        store.withWriteCanvas(bounds) { c ->
            if (!c.getClipBounds(clip)) return@withWriteCanvas
            val save = c.save()
            if (selPath != null) c.clipPath(selPath)
            var cy = clip.top
            while (cy < clip.bottom) {
                val ch = minOf(chunk, clip.bottom - cy)
                var cx = clip.left
                while (cx < clip.right) {
                    val cw = minOf(chunk, clip.right - cx)
                    Gradients.render(kind, x0, y0, x1, y1, c1, c2, cx, cy, cw, ch, px)
                    val bmp = TileOps.scratch(cw, ch)
                    bmp.setPixels(px, 0, cw, 0, 0, cw, ch)
                    c.drawBitmap(bmp, cx.toFloat(), cy.toFloat(), paint)
                    cx += cw
                }
                cy += ch
            }
            c.restoreToCount(save)
        }
        engine.makeTilePatch(
            layer, capture, bounds, "Gradient", EditKind.LayerFill, kind.label, c1
        )?.let { history.push(it) }
        layer.touch()
        engine.markDirty(bounds)
        if (!mask) addRecent(c1)
        requestState()
    }

    fun chooseWandTolerance(value: Int) {
        wandTolerance = value.coerceIn(1, TOLERANCE_MAX)
        requestState()
    }

    fun toggleChrome() {
        chromeVisible = !chromeVisible
        requestState()
    }

    // ------------------------------------------------------------- layers

    private fun pushStructural(before: DocumentState, label: String, kind: EditKind) {
        // Layers moved, deleted or merged: the timeline follows them.
        engine.tidyAnimation()
        val after = engine.snapshotState()
        history.push(LayersAction(before, after, label, kind))
        engine.markDirtyAll()
        requestState()
    }

    /** Locked layers, and layers inside a hidden or locked group, refuse edits. */
    private fun editable(layer: Layer): Boolean {
        if (layer.locked) return false
        if (!layer.visible) return false
        val group = engine.groupById(layer.groupId)
        return group == null || (group.visible && !group.locked)
    }

    fun addLayer() = post {
        if (!MemoryBudget.fitsDocument(engine.width, engine.height, engine.layers.size + 1)) {
            onMessage?.invoke(
                MemoryBudget.documentRefusal(engine.width, engine.height, engine.layers.size + 1)
            )
            return@post
        }
        val before = engine.snapshotState()
        engine.newLayer(at = engine.activeIndex + 1)
        pushStructural(before, "Add layer", EditKind.LayerAdd)
    }

    /** Adds an imported bitmap as a new layer, scaled to fit the canvas. */
    fun addImageLayer(source: Bitmap, name: String) = post {
        if (!MemoryBudget.fitsDocument(engine.width, engine.height, engine.layers.size + 1)) {
            onMessage?.invoke(
                MemoryBudget.documentRefusal(engine.width, engine.height, engine.layers.size + 1)
            )
            return@post
        }
        val before = engine.snapshotState()
        val canvasBytes = engine.width.toLong() * engine.height * 4L
        if (canvasBytes > LARGE_CANVAS_BYTES) {
            // Very large canvases: draw the picture straight into the new
            // layer's tiles instead of building a canvas-sized bitmap first.
            val layer = engine.newLayer(name = name, at = engine.activeIndex + 1)
            val scale = min(engine.width.toFloat() / source.width, engine.height.toFloat() / source.height)
            val w = source.width * scale
            val h = source.height * scale
            val left = (engine.width - w) / 2f
            val top = (engine.height - h) / 2f
            val dst = RectF(left, top, left + w, top + h)
            val p = Paint(Paint.FILTER_BITMAP_FLAG)
            layer.tiles.withWriteCanvas(Rect(left.toInt(), top.toInt(), (left + w).toInt() + 1, (top + h).toInt() + 1)) { c ->
                c.drawBitmap(source, null, dst, p)
            }
            engine.markDirtyAll()
        } else {
            val scaled = fitToCanvas(source, engine.width, engine.height)
            engine.newLayer(name = name, bitmap = scaled, at = engine.activeIndex + 1)
        }
        pushStructural(before, "Import image", EditKind.Import)
    }

    // ------------------------------------------------- manga, frames, materials

    /**
     * Adds manga focus lines or speed lines as a new layer in the current
     * colour at once (no preview; see [previewManga]). [thickness] is the
     * widest end in document px.
     */
    fun addMangaLines(
        speed: Boolean, count: Int, thickness: Float, clear: Float,
        variation: Float, angleDeg: Float, seed: Long
    ) = post {
        val p = MangaParams(speed, count, thickness, clear, variation, angleDeg, seed)
        bakeInsert(MangaArt.build(p, engine.width, engine.height, engine.selection, color))
    }

    /** Adds a [rows] x [cols] grid of comic panels as a new layer at once. */
    fun addComicFrames(rows: Int, cols: Int, gutter: Float, margin: Float, border: Float) = post {
        val layout = FramesLayout(cols.coerceIn(1, 12), rows.coerceIn(1, 12), gutter, margin, border).fillEmpty()
        if (!layout.fits(engine.width, engine.height)) {
            onMessage?.invoke("Those frames do not fit: use fewer panels or smaller gutters.")
            return@post
        }
        bakeInsert(FramesArt.build(layout, engine.width, engine.height))
    }

    /**
     * Adds a material (tone, pattern or texture, see [Material]) as a new
     * layer at once: over the selection when there is one, else the whole
     * canvas. [ink] is 0 for the current colour, 1 black, 2 white.
     */
    fun addMaterial(kind: MaterialKind, size: Float, angleDeg: Float, density: Float, ink: Int, seed: Int) = post {
        val p = MaterialParams(kind, size, angleDeg, density, ink, seed)
        bakeInsert(MaterialArt.build(p, engine.width, engine.height, engine.selection, color))
    }

    /**
     * Paints [art] into a new layer above the active one, as one undo step.
     * It can be stopped from the working card (the half-made layer goes).
     */
    private fun bakeInsert(art: InsertArt) {
        if (!MemoryBudget.fitsDocument(engine.width, engine.height, engine.layers.size + 1)) {
            onMessage?.invoke(MemoryBudget.documentRefusal(engine.width, engine.height, engine.layers.size + 1))
            return
        }
        val before = engine.snapshotState()
        val layer = engine.newLayer(name = art.label, at = engine.activeIndex + 1)
        val done = working {
            cancellable({ LayersAction(before, engine.snapshotState(), "", EditKind.LayerAdd).undo(engine) }) {
                armedForTest?.invoke()
                art.bake(layer)
            }
        }
        if (!done) {
            engine.markDirtyAll()
            requestState()
            return
        }
        layer.touch()
        engine.markDirtyAll()
        pushStructural(before, art.label, EditKind.LayerAdd)
        requestState()
    }


    /** What is previewed now (render thread). */
    private var insertKind: InsertKind? = null
    private var insertArt: InsertArt? = null
    private var insertColor = 0
    private var insertOverview: Bitmap? = null
    private var insertOverviewScale = 1f
    private var insertPatch: Bitmap? = null
    private var insertPatchRect: RectF? = null
    private var insertAbove = 0L
    private val insertGen = java.util.concurrent.atomic.AtomicInteger()
    private var patchKey: String? = null
    private var patchViewKey: String? = null
    private var patchViewSince = 0L
    private val patchExecutor by lazy {
        java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "yume-insert-patch").apply { isDaemon = true } }
    }

    /** Previews manga lines with [p] (focus or speed lines by [MangaParams.speed]). */
    fun previewManga(p: MangaParams) {
        mangaParams = p
        requestInsert(if (p.speed) InsertKind.SpeedLines else InsertKind.FocusLines)
    }

    fun previewMaterial(p: MaterialParams) {
        materialParams = p
        requestInsert(InsertKind.Material)
    }

    /** Previews comic frames laid out as [layout] (also changed by dragging on the canvas). */
    fun previewFrames(layout: FramesLayout) {
        framesLayout = layout
        requestInsert(InsertKind.Frames)
    }

    private fun requestInsert(kind: InsertKind) {
        insertRequested = kind
        insertDirty = true
        wakeListener?.invoke()
    }

    /** Adds the previewed insert as a new layer. */
    fun applyInsert() {
        insertDirty = false
        post { applyInsertInternal() }
    }

    fun cancelInsert() {
        insertDirty = false
        insertRequested = null
        post { cancelInsertInternal() }
    }

    fun mangaParamsNow(): MangaParams = mangaParams
    fun materialParamsNow(): MaterialParams = materialParams
    fun framesLayoutNow(): FramesLayout = framesLayout

    /** Harness: what is previewed now. */
    fun insertKindForTest(): InsertKind? = insertKind

    private fun buildInsertArt(kind: InsertKind): InsertArt? = when (kind) {
        InsertKind.FocusLines, InsertKind.SpeedLines ->
            MangaArt.build(mangaParams, engine.width, engine.height, engine.selection, color)
        InsertKind.Material ->
            MaterialArt.build(materialParams, engine.width, engine.height, engine.selection, color)
        InsertKind.Frames -> {
            val l = framesLayout
            if (!l.fits(engine.width, engine.height)) {
                onMessage?.invoke("Those frames do not fit: use fewer rows or columns, or smaller gutters.")
                null
            } else FramesArt.build(l, engine.width, engine.height)
        }
    }

    /** Uses the current colour (so a colour change redraws the preview). */
    private fun usesColor(kind: InsertKind): Boolean = when (kind) {
        InsertKind.FocusLines, InsertKind.SpeedLines -> true
        InsertKind.Material -> materialParams.ink == 0
        InsertKind.Frames -> false
    }

    /** Render thread, once per frame: brings the insert preview up to date. True while it is busy. */
    private fun tickInsert(): Boolean {
        if (insertDirty) {
            insertDirty = false
            val k = insertRequested
            if (k == null) {
                if (insertKind != null) cancelInsertInternal()
                return false
            }
            showInsert(k)
            return true
        }
        val k = insertKind ?: return false
        if (usesColor(k) && insertColor != color) {
            showInsert(k)
            return true
        }
        // The new layer goes above the active one: follow it.
        val above = engine.activeLayer?.id ?: 0L
        if (above != insertAbove) applyInsertPreview()
        return updatePatch()
    }

    private fun showInsert(kind: InsertKind) {
        // One preview at a time: a pending adjustment goes, as when another
        // adjustment is chosen.
        if (adjusting) cancelAdjustmentInternal()
        if (cuttingOut) cancelCutOutInternal()
        val art = buildInsertArt(kind) ?: run {
            // Nothing to show (frames that do not fit): nothing is pending
            // either, unless an earlier preview is still up.
            if (insertKind == null) {
                insertRequested = null
                requestState()
            }
            return
        }
        insertKind = kind
        insertArt = art
        insertColor = color
        val limit = if (kind == InsertKind.Material) 1024f else 2048f
        val scale = minOf(1f, limit / maxOf(engine.width, engine.height))
        val w = max(1, (engine.width * scale).toInt())
        val h = max(1, (engine.height * scale).toInt())
        val reuse = insertOverview
        val bmp = if (reuse != null && !reuse.isRecycled && reuse.width == w && reuse.height == h) reuse
        else Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        workSince = android.os.SystemClock.uptimeMillis()
        try {
            art.render(bmp, 0f, 0f, w.toFloat() / engine.width)
        } finally {
            workSince = 0L
        }
        if (bmp !== reuse) reuse?.recycle()
        insertOverview = bmp
        insertOverviewScale = w.toFloat() / engine.width
        // The sharp patch belonged to the old art.
        insertGen.incrementAndGet()
        val oldPatch = insertPatch
        insertPatch = null
        insertPatchRect = null
        patchKey = null
        applyInsertPreview()
        oldPatch?.recycle()
        requestState()
    }

    private fun applyInsertPreview() {
        val overview = insertOverview ?: return
        insertAbove = engine.activeLayer?.id ?: 0L
        engine.applyPreview(
            LayerPreview(LayerPreview.NO_LAYER, null, null, InsertImage(insertAbove, overview, insertPatch, insertPatchRect))
        )
    }

    /**
     * Zoomed in past the overview's detail, a sharp copy of what is on
     * screen is drawn in the background once the view stops moving.
     */
    private fun updatePatch(): Boolean {
        val art = insertArt ?: return false
        val scale = minOf(1f, view.scale)
        if (scale <= insertOverviewScale * 1.25f) {
            if (insertPatch != null) {
                insertGen.incrementAndGet()
                val old = insertPatch
                insertPatch = null
                insertPatchRect = null
                patchKey = null
                applyInsertPreview()
                old?.recycle()
            }
            return false
        }
        val pts = floatArrayOf(0f, 0f, view.viewWidth.toFloat(), 0f, view.viewWidth.toFloat(), view.viewHeight.toFloat(), 0f, view.viewHeight.toFloat())
        val d = FloatArray(2)
        var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
        for (i in 0 until 4) {
            view.toDocument(pts[i * 2], pts[i * 2 + 1], d)
            l = min(l, d[0]); t = min(t, d[1]); r = max(r, d[0]); b = max(b, d[1])
        }
        val padX = (r - l) * 0.1f
        val padY = (b - t) * 0.1f
        val rect = Rect(
            max(0, (l - padX).toInt()), max(0, (t - padY).toInt()),
            min(engine.width, (r + padX).toInt() + 1), min(engine.height, (b + padY).toInt() + 1)
        )
        if (rect.isEmpty) return false
        var s = scale
        // At most about 8 megapixels.
        val px = rect.width().toFloat() * rect.height() * s * s
        if (px > 8e6f) s *= kotlin.math.sqrt(8e6f / px)
        val key = "${rect.left},${rect.top},${rect.right},${rect.bottom},${(s * 1000).toInt()}"
        if (key == patchKey) return false
        val now = android.os.SystemClock.uptimeMillis()
        if (key != patchViewKey) {
            patchViewKey = key
            patchViewSince = now
            return true
        }
        if (now - patchViewSince < 120L) return true
        patchKey = key
        val gen = insertGen.get()
        val w = max(1, (rect.width() * s).toInt())
        val h = max(1, (rect.height() * s).toInt())
        val drawScale = w.toFloat() / rect.width()
        val left = rect.left.toFloat()
        val top = rect.top.toFloat()
        val target = RectF(rect)
        patchExecutor.execute {
            val bmp = try {
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { art.render(it, left, top, drawScale) }
            } catch (t: Throwable) {
                android.util.Log.w("Yume", "insert preview patch failed", t)
                null
            } ?: return@execute
            post {
                if (gen == insertGen.get() && insertKind != null) {
                    val old = insertPatch
                    insertPatch = bmp
                    insertPatchRect = target
                    applyInsertPreview()
                    old?.recycle()
                } else bmp.recycle()
            }
        }
        return false
    }

    private fun clearInsertPreview() {
        insertGen.incrementAndGet()
        if (insertKind != null && engine.preview?.insert != null) engine.applyPreview(null)
        insertKind = null
        insertArt = null
        insertOverview?.recycle()
        insertOverview = null
        insertPatch?.recycle()
        insertPatch = null
        insertPatchRect = null
        patchKey = null
        framesDrag = 0
        framesGhost = null
        centerDragging = false
    }

    private fun applyInsertInternal() {
        val k = insertRequested ?: insertKind
        insertRequested = null
        insertDirty = false
        if (k == null) return
        val art = buildInsertArt(k)
        clearInsertPreview()
        if (art != null) bakeInsert(art) else requestState()
    }

    private fun cancelInsertInternal() {
        insertRequested = null
        insertDirty = false
        clearInsertPreview()
        requestState()
    }

    /** An insert preview is waiting for Apply or Cancel. */
    private val inserting: Boolean get() = insertKind != null || insertRequested != null

    // ------------------------------------------- editing on the canvas

    /** Focus lines: the centre being dragged. */
    private var centerDragging = false

    // Frames: 1 = drawing a new panel, 2 = moving one, 3 = resizing one.
    private var framesDrag = 0
    private var framesIndex = -1
    private var framesStart = IntArray(2)
    private var framesGrab = IntArray(2)
    private var framesGhost: FramePanel? = null
    private var framesGhostValid = true
    private var framesMoved = false
    private var framesWasSelected = false

    /** How near (screen px) a touch must land to grab a handle. */
    private val HANDLE_HIT = 46f

    private fun nearOnScreen(dx: Float, dy: Float, sx: Float, sy: Float): Boolean {
        val p = FloatArray(2)
        view.toScreen(dx, dy, p)
        return hypot(p[0] - sx, p[1] - sy) <= HANDLE_HIT
    }

    /** A touch while an insert is previewed: edits it, or is refused. */
    private fun insertDown(sx: Float, sy: Float, x: Float, y: Float) {
        when (insertKind) {
            InsertKind.Frames -> framesDown(sx, sy, x, y)
            InsertKind.FocusLines -> if (engine.selection?.isEmpty == false) {
                onMessage?.invoke("Focus lines aim at the selection. Clear it to aim them anywhere.")
            } else {
                centerDragging = true
                moveCenter(x, y)
            }
            else -> blockedByPreview()
        }
    }

    private fun moveCenter(x: Float, y: Float) {
        mangaParams = mangaParams.copy(
            centerX = x.coerceIn(0f, engine.width.toFloat()),
            centerY = y.coerceIn(0f, engine.height.toFloat())
        )
        insertDirty = true
        requestState()
    }

    private fun framesDown(sx: Float, sy: Float, x: Float, y: Float) {
        val l = framesLayout
        val geo = l.geometry(engine.width, engine.height)
        framesMoved = false
        // The selected panel's delete button.
        if (l.selected in l.panels.indices) {
            val r = l.rectOf(l.panels[l.selected], geo)
            if (nearOnScreen(r.right, r.top, sx, sy)) {
                setFrames(l.copy(panels = l.panels.filterIndexed { i, _ -> i != l.selected }, selected = -1))
                return
            }
        }
        // A corner handle: resize.
        for ((i, p) in l.panels.withIndex()) {
            val r = l.rectOf(p, geo)
            if (nearOnScreen(r.right, r.bottom, sx, sy)) {
                framesDrag = 3
                framesIndex = i
                framesGhost = p
                framesGhostValid = true
                framesWasSelected = l.selected == i
                framesLayout = l.copy(selected = i)
                requestState()
                return
            }
        }
        val cell = l.cellAt(x, y, geo)
        for ((i, p) in l.panels.withIndex()) {
            if (l.rectOf(p, geo).contains(x, y)) {
                framesDrag = 2
                framesIndex = i
                framesGrab = intArrayOf(cell[0] - p.col, cell[1] - p.row)
                framesGhost = p
                framesGhostValid = true
                framesWasSelected = l.selected == i
                framesLayout = l.copy(selected = i)
                requestState()
                return
            }
        }
        framesDrag = 1
        framesIndex = -1
        framesStart = cell
        val p = FramePanel(cell[0], cell[1], 1, 1)
        framesGhost = p
        framesGhostValid = l.valid(p)
    }

    private fun framesMove(x: Float, y: Float) {
        val l = framesLayout
        val geo = l.geometry(engine.width, engine.height)
        val cell = l.cellAt(x, y, geo)
        val old = framesGhost ?: return
        val next = when (framesDrag) {
            1 -> FramePanel(
                min(framesStart[0], cell[0]), min(framesStart[1], cell[1]),
                abs(cell[0] - framesStart[0]) + 1, abs(cell[1] - framesStart[1]) + 1
            )
            2 -> {
                val p = l.panels.getOrNull(framesIndex) ?: return
                p.copy(
                    col = (cell[0] - framesGrab[0]).coerceIn(0, l.cols - p.w),
                    row = (cell[1] - framesGrab[1]).coerceIn(0, l.rows - p.h)
                )
            }
            3 -> {
                val p = l.panels.getOrNull(framesIndex) ?: return
                p.copy(w = (cell[0] - p.col + 1).coerceIn(1, l.cols - p.col), h = (cell[1] - p.row + 1).coerceIn(1, l.rows - p.row))
            }
            else -> return
        }
        if (next != old) {
            framesMoved = true
            framesGhost = next
            framesGhostValid = l.valid(next, framesIndex)
        }
    }

    private fun framesUp() {
        val l = framesLayout
        val ghost = framesGhost
        val mode = framesDrag
        framesDrag = 0
        framesGhost = null
        if (ghost == null) return
        when {
            // A tap on the selected panel lets go of it.
            mode == 2 && !framesMoved -> if (framesWasSelected) {
                framesLayout = l.copy(selected = -1)
                requestState()
            }
            mode == 3 && !framesMoved -> Unit
            !framesGhostValid -> onMessage?.invoke("Panels can't overlap.")
            mode == 1 -> setFrames(l.copy(panels = l.panels + ghost, selected = l.panels.size))
            else -> setFrames(l.copy(panels = l.panels.mapIndexed { i, p -> if (i == framesIndex) ghost else p }))
        }
    }

    private fun setFrames(layout: FramesLayout) {
        framesLayout = layout
        insertDirty = true
        requestState()
    }

    /** What the renderer draws over a frames preview (document px), or null. */
    class FramesOverlay(
        val cells: List<RectF>,
        val panels: List<RectF>,
        val selected: Int,
        val ghost: RectF?,
        val ghostValid: Boolean,
        /** The panels' border width (document px), so the outline can sit inside it. */
        val border: Float
    )

    fun framesOverlay(): FramesOverlay? {
        if (insertKind != InsertKind.Frames) return null
        val l = framesLayout
        val geo = l.geometry(engine.width, engine.height)
        val cells = ArrayList<RectF>()
        for (r in 0 until l.rows) for (c in 0 until l.cols) cells.add(l.rectOf(FramePanel(c, r, 1, 1), geo))
        return FramesOverlay(
            cells, l.panels.map { l.rectOf(it, geo) }, l.selected,
            framesGhost?.let { l.rectOf(it, geo) }, framesGhostValid, l.border
        )
    }

    /** Where focus lines point, while they are previewed and can be dragged (document px). */
    fun focusCenterMarker(): FloatArray? {
        if (insertKind != InsertKind.FocusLines || engine.selection?.isEmpty == false) return null
        val p = mangaParams
        if (!p.centerX.isNaN()) return floatArrayOf(p.centerX, p.centerY)
        return MangaArt.defaultCenter(engine.width, engine.height, null)
    }

    // ------------------------------------------------------------------ text

    /** How a new text looks: like the last one, else as Settings has it, in the current colour. */
    private fun newTextStyle(): TextSpec = (text.style ?: defaultTextStyle()).copy(color = color)

    private fun defaultTextStyle(): TextSpec {
        val d = com.yume.app.data.Customization
        val fonts = TextFonts.SYSTEM
        return TextSpec(
            font = fonts[d.tdInt("textFont", 0).coerceIn(0, fonts.size - 1)].id,
            size = d.tdFloat("textSize", 96f).coerceIn(TextSpec.MIN_SIZE, 600f),
            bold = d.tdBool("textBold", false),
            italic = d.tdBool("textItalic", false),
            align = d.tdInt("textAlign", 0).coerceIn(0, 2),
            vertical = d.tdBool("textVertical", false),
            outline = d.tdFloat("textOutline", 0f).coerceIn(0f, 0.2f),
            outlineColor = if (d.tdBool("textOutlineWhite", true)) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        )
    }

    private fun roomForText(): Boolean {
        if (MemoryBudget.fitsDocument(engine.width, engine.height, engine.layers.size + 1)) return true
        onMessage?.invoke(MemoryBudget.documentRefusal(engine.width, engine.height, engine.layers.size + 1))
        return false
    }

    /** A finger or pen lands with the text tool. */
    private fun textDown(x: Float, y: Float) {
        textMoved = false
        textGrabX = x
        textGrabY = y
        textGrab = text.hit(x, y)
        if (textGrab != 0) text.startDrag(textGrab, x, y)
        else {
            tapPending = true
            tapX = x
            tapY = y
        }
    }

    private fun textMove(x: Float, y: Float, screen: Float): Boolean {
        if (textGrab == 0) {
            // Dragging a text that is not open picks it up.
            if (!tapPending || screen < 9f * sceneDp) return false
            val l = text.layerAt(textGrabX, textGrabY, ::editable) ?: return false
            tapPending = false
            if (blockedByPreview()) return false
            text.beginExisting(l, focusText = false)
            textGrab = TextEditor.MOVE
            text.startDrag(textGrab, textGrabX, textGrabY)
        }
        if (!textMoved && screen < 5f * sceneDp) return false
        textMoved = true
        text.dragTo(x, y)
        return true
    }

    private fun textUp() {
        val code = textGrab
        textGrab = 0
        text.endDrag()
        // A tap on the open text: its words are to be typed.
        if (code == TextEditor.MOVE && !textMoved) text.wantKeyboard()
        requestState()
    }

    /** A tap with the text tool: opens the text there, closes the open one, or starts a new one. */
    private fun textTap(x: Float, y: Float) {
        val wasOpen = text.editing
        text.commit()
        val l = text.layerAt(x, y, ::editable)
        when {
            l != null -> if (!blockedByPreview()) text.beginExisting(l, focusText = true)
            wasOpen -> Unit
            else -> {
                if (blockedByPreview() || !roomForText()) return
                textColorTarget = TextColorTarget.Text
                text.beginNew(x, y, newTextStyle())
            }
        }
        requestState()
    }

    /** Changes the open text, or (when none is open) how the next one will look. */
    fun updateText(f: (TextSpec) -> TextSpec) = post {
        if (text.editing) text.update(f = f)
        else {
            val s = f(newTextStyle())
            if (s.color != color && Color.alpha(s.color) != 0) color = s.color
            text.style = s.styleOnly()
        }
        requestState()
    }

    fun setBalloon(shape: BalloonShape?) = post {
        if (text.editing) text.setBalloon(shape)
        else text.style = newTextStyle().let { s ->
            when {
                shape == null -> s.copy(balloon = null)
                s.balloon != null -> s.copy(balloon = s.balloon.copy(shape = shape))
                else -> s.copy(balloon = BalloonSpec(shape = shape), align = if (s.vertical) s.align else 1)
            }
        }
        requestState()
    }

    fun addBalloonTail() = post { text.addTail() }

    fun commitText() = post { text.commit(); requestState() }

    fun cancelText() = post { text.cancel(); requestState() }

    /** How far [showText] moved the view, and where that left it. */
    private var textPan: FloatArray? = null

    /**
     * Moves the view when the open text is hidden by the keyboard or its own
     * panel ([panel] and [keyboardTop], in canvas view px). [below] is true
     * when the panel lies under the visible part, as on a phone.
     */
    fun showText(panel: android.graphics.RectF, keyboardTop: Float, below: Boolean) = post {
        val f = text.handles()?.frame ?: return@post
        val box = android.graphics.RectF()
        val p = FloatArray(2)
        for (k in 0..3) {
            view.toScreen(f[k * 2], f[k * 2 + 1], p)
            if (k == 0) box.set(p[0], p[1], p[0], p[1]) else box.union(p[0], p[1])
        }
        val gap = 12f * sceneDp
        val top = chromeTopInset + gap
        val bottom = (if (below) minOf(keyboardTop, panel.top) else keyboardTop) - gap
        var dx = 0f
        var dy = 0f
        if (bottom > top && (box.top < top || box.bottom > bottom)) {
            dy = if (box.height() > bottom - top) top - box.top else (top + bottom) / 2f - box.centerY()
        }
        box.offset(0f, dy)
        if (!below && android.graphics.RectF.intersects(box, panel)) {
            // Beside the panel, without pushing the text off the other edge.
            dx = (panel.left - gap - box.right).coerceAtLeast(gap - box.left).coerceAtMost(0f)
        }
        if (dx == 0f && dy == 0f) return@post
        val was = textPan
        view.pan(dx, dy)
        textPan = floatArrayOf(dx + (was?.get(0) ?: 0f), dy + (was?.get(1) ?: 0f), view.tx, view.ty, view.scale)
        requestState()
    }

    /** The text is closed: a view that was only moved to show it goes back. */
    fun textClosed() = post {
        setTextColorTarget(TextColorTarget.Text)
        val p = textPan ?: return@post
        textPan = null
        if (view.tx == p[2] && view.ty == p[3] && view.scale == p[4]) {
            view.pan(-p[0], -p[1])
            requestState()
        }
    }

    /** Opens a text layer for editing with the text tool (Layers panel). */
    fun editTextLayer(id: Long) = post {
        val l = engine.layerById(id) ?: return@post
        if (l.text == null || blockedByPreview()) return@post
        if (!editable(l)) {
            onMessage?.invoke("This text's layer is locked or hidden.")
            return@post
        }
        if (transform != null) commitTransformInternalWork()
        openTextTool()
        text.beginExisting(l, focusText = true)
        requestState()
    }

    private fun openTextTool() {
        if (tool == Tool.Shape) applyEditShapeInternal()
        if (tool == Tool.Liquify) liquify.releaseBase()
        tool = Tool.Text
    }

    fun deleteText() = post {
        val id = text.layerId
        if (id < 0L) return@post
        text.cancel()
        val before = engine.snapshotState()
        if (engine.layers.size > 1 && engine.deleteLayer(id)) pushStructural(before, "Delete text", EditKind.LayerDelete)
        requestState()
    }

    /** Makes a text layer plain pixels, to be painted on (the words can no longer be edited). */
    fun textToPixels(id: Long) = post {
        text.commit()
        val l = engine.layerById(id) ?: return@post
        if (l.text == null) return@post
        val before = engine.snapshotState()
        l.text = null
        pushStructural(before, "Text to pixels", EditKind.Text)
        onMessage?.invoke("The text is pixels now. Undo makes it text again.")
    }

    /** The painting colour, while the colour panel works on an outline or a balloon. */
    @Volatile private var paintColor: Int? = null

    fun setTextColorTarget(t: TextColorTarget) {
        if (t != TextColorTarget.Text) {
            if (paintColor == null) paintColor = color
        } else {
            // A balloon's white is not what the next stroke should be.
            paintColor?.let { color = it }
            paintColor = null
        }
        textColorTarget = t
        requestState()
    }

    private fun setTextColor(value: Int) {
        text.update { s ->
            when (textColorTarget) {
                TextColorTarget.Text -> s.copy(color = value)
                TextColorTarget.Outline -> s.copy(outlineColor = value)
                TextColorTarget.Fill -> s.copy(balloon = s.balloon?.let { it.copy(fill = (value and 0xFFFFFF) or (it.fill and 0xFF000000.toInt())) })
                TextColorTarget.Line -> s.copy(balloon = s.balloon?.copy(line = value))
            }
        }
    }

    /**
     * True (with a word of why) when [layer] is a text whose pixels must not
     * be painted on. Its mask can be.
     */
    private fun blockedByText(layer: Layer): Boolean {
        if (layer.text == null || (layer.editMask && layer.hasMask)) return false
        onMessage?.invoke("This is a text layer. Tap the words with the Text tool to change them, or paint on another layer.")
        return true
    }

    /**
     * A pixel edit that landed on a text layer (an adjustment, a cut, a
     * clear): its pixels are no longer what its words would draw, so it stops
     * being text, in the same undo step.
     */
    private fun noteTextPixels(action: HistoryAction) {
        if (action is GroupAction) {
            action.actions.forEach { noteTextPixels(it) }
            return
        }
        val mask = when (action) {
            is TilePixelAction -> action.mask
            is PixelAction -> action.mask
            else -> return
        }
        if (mask || action.text != null) return
        val l = engine.layerById(action.layerId) ?: return
        val was = l.text ?: return
        if (text.editing && text.layerId == l.id) return
        action.text = TextChange(was, null, l.name, l.name)
        l.text = null
        onMessage?.invoke("The text became pixels. Undo makes it text again.")
    }

    /**
     * Adds a text in one step, with ([x], [y]) the top-left of its first line
     * (the alignment edge when it is not left-aligned; the top right of the
     * first column when vertical).
     */
    fun addTextLayer(
        words: String, x: Float, y: Float, sizePx: Float, font: String,
        bold: Boolean, italic: Boolean, align: Int, color: Int,
        vertical: Boolean = false,
        /** Outline width in document px (0: none), drawn under the letters. */
        outline: Float = 0f,
        outlineColor: Int = 0xFFFFFFFF.toInt()
    ) = post {
        if (words.isBlank() || !roomForText()) return@post
        val s = TextSpec(
            text = words, font = font, size = sizePx.coerceIn(TextSpec.MIN_SIZE, 2000f), color = color,
            bold = bold, italic = italic, align = align, vertical = vertical,
            outline = (outline / sizePx).coerceIn(0f, 1f), outlineColor = outlineColor
        )
        val a = TextArt(s)
        val cx = when {
            vertical -> x - a.textHw
            align == 1 -> x
            align == 2 -> x - a.textHw
            else -> x + a.textHw
        }
        placeText(s.copy(cx = cx, cy = y + a.textHh))
    }

    /** Adds [spec] as a layer of its own, as it is (one step). */
    internal fun placeText(spec: TextSpec) {
        text.commit()
        val kept = text.style
        text.beginNew(spec.cx, spec.cy, spec.copy(balloon = null))
        text.update(anchored = false) { spec }
        text.commit()
        text.style = kept
    }

    private fun fitToCanvas(source: Bitmap, width: Int, height: Int): Bitmap {
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val scale = min(width.toFloat() / source.width, height.toFloat() / source.height)
        val w = source.width * scale
        val h = source.height * scale
        val left = (width - w) / 2f
        val top = (height - h) / 2f
        val p = Paint(Paint.FILTER_BITMAP_FLAG)
        c.drawBitmap(source, null, RectF(left, top, left + w, top + h), p)
        return out
    }

    fun duplicateLayer() = post {
        val gid = engine.activeGroupId
        if (gid != 0L) {
            val before = engine.snapshotState()
            if (engine.duplicateGroup(gid)) pushStructural(before, "Duplicate group", EditKind.LayerDuplicate)
            return@post
        }
        val id = engine.activeLayer?.id ?: return@post
        val src = engine.layerById(id) ?: return@post
        // The copy is a new full-canvas surface; decoding a swapped-out source
        // adds one more. Refuse rather than risk an OOM.
        val extra = 1 + if (src.isResident) 0 else 1
        if (!engine.canAfford(extra)) {
            onMessage?.invoke(MemoryBudget.decodeRefusal(engine.width, engine.height, extra))
            return@post
        }
        val before = engine.snapshotState()
        engine.duplicateLayer(id)
        pushStructural(before, "Duplicate layer", EditKind.LayerDuplicate)
    }

    fun mergeDown() = post { working { mergeDownWork() } }

    private fun mergeDownWork() {
        val gid = engine.activeGroupId
        if (gid != 0L) {
            val before = engine.snapshotState()
            if (engine.mergeGroup(gid)) pushStructural(before, "Merge group", EditKind.LayerOrder)
            return
        }
        val id = engine.activeLayer?.id ?: return
        val extra = engine.mergeCost(id)
        if (extra > 0 && !engine.canAfford(extra)) {
            onMessage?.invoke(MemoryBudget.decodeRefusal(engine.width, engine.height, extra))
            return
        }
        val before = engine.snapshotState()
        var merged = false
        // The merged layer is built on the side: a cancel changes nothing.
        cancellable({ engine.markDirtyAll() }) { merged = engine.mergeDown(id) }
        if (merged) {
            // Replayable: redo recomputes the merge from the restored layers.
            history.push(MergeAction(before, upperId = id, label = "Merge down"))
            engine.markDirtyAll()
            requestState()
        }
    }

    fun deleteLayer() = post {
        val gid = engine.activeGroupId
        if (gid != 0L) {
            val before = engine.snapshotState()
            if (engine.deleteGroup(gid)) pushStructural(before, "Delete group", EditKind.LayerDelete)
            return@post
        }
        val id = engine.activeLayer?.id ?: return@post
        val before = engine.snapshotState()
        if (engine.deleteLayer(id)) {
            pushStructural(before, "Delete layer", EditKind.LayerDelete)
        }
    }

    fun clearLayer() = post {
        val layer = engine.activeLayer ?: return@post
        if (!editable(layer)) return@post
        val mask = layer.editMask && layer.hasMask
        val store = layer.paintStore
        val bounds = editBounds(store)
        if (bounds.isEmpty) {
            requestState()
            return@post
        }
        val capture = TileOps.capture(store, bounds)
        engine.clearLayer(layer.id)
        engine.makeTilePatch(
            layer, capture, bounds,
            if (mask) "Clear mask" else "Clear layer", EditKind.LayerClear
        )?.let { history.push(it) }
        requestState()
    }

    fun fillLayer(color: Int) = post { working { fillLayerWork(color) } }

    private fun fillLayerWork(color: Int) {
        val layer = engine.activeLayer ?: return
        if (!editable(layer)) return
        val mask = layer.editMask && layer.hasMask
        val store = layer.paintStore
        val bounds = Rect(0, 0, engine.width, engine.height)
        val capture = TileOps.capture(store, bounds)
        engine.fillLayer(layer.id, color)
        engine.makeTilePatch(
            layer, capture, bounds, "Fill layer", EditKind.LayerFill, "", color
        )?.let { history.push(it) }
        if (!mask) addRecent(color)
        requestState()
    }

    fun selectLayer(id: Long) = post {
        if (adjusting) commitAdjustmentInternal()
        if (text.editing && text.layerId != id) text.commit()
        engine.selectLayer(id)
        // A cel that is not on this frame: go to where it first shows, so
        // what is drawn on it can be seen.
        val layer = engine.layerById(id)
        val g = layer?.let { engine.groupById(it.groupId) }
        if (layer != null && layer.offFrame && g != null && g.animated) {
            g.keys.firstOrNull { it.celId == id }?.let { engine.setFrame(it.frame) }
        }
        requestState()
    }

    // ------------------------------------------------------------- animation

    private fun timelineTracks(): List<TimelineTrack> {
        if (!engine.isAnimated) return emptyList()
        return engine.groups.filter { it.animated }
            .sortedByDescending { g -> engine.layers.indexOfLast { it.groupId == g.id } }
            .map { g ->
                val cels = engine.layers.filter { it.groupId == g.id }
                TimelineTrack(
                    groupId = g.id,
                    name = g.name,
                    keys = g.keys,
                    celNumbers = cels.withIndex().associate { (i, l) -> l.id to i + 1 },
                    visible = g.visible,
                    locked = g.locked,
                    active = engine.activeLayer?.groupId == g.id
                )
            }
    }

    /**
     * The timeline's cell for [frame] of folder [groupId] was tapped: go there
     * and select the cel shown (on an empty frame, a cel of that folder, so
     * the next stroke starts a new cel there).
     */
    fun focusTrack(groupId: Long, frame: Int) = post {
        if (adjusting) commitAdjustmentInternal()
        engine.setFrame(frame)
        val g = animGroup(groupId)
        if (g != null) {
            val cel = engine.exposedCel(g)
            val target = if (cel != 0L && engine.layerById(cel) != null) cel
                else engine.layers.lastOrNull { it.groupId == g.id }?.id
            if (target != null) engine.selectLayer(target)
        }
        touchProperties()
        requestState()
    }

    /** [keys] with [frame] set to [cel] (0 = blank), tidied: sorted, no key repeating the one before. */
    private fun keyed(keys: List<CelKey>, frame: Int, cel: Long): List<CelKey> =
        tidyKeys(keys.filter { it.frame != frame } + CelKey(frame, cel))

    /**
     * [cel] on [frame] for that frame alone ("on ones"): unless the next frame
     * has a key of its own, a blank follows, so a new drawing covers one
     * frame. A longer hold comes from removing that blank.
     */
    private fun keyedOnOne(keys: List<CelKey>, frame: Int, cel: Long): List<CelKey> {
        var k = keys.filter { it.frame != frame } + CelKey(frame, cel)
        if (frame + 1 < engine.frameCount && keys.none { it.frame == frame + 1 }) k = k + CelKey(frame + 1, 0L)
        return tidyKeys(k)
    }

    private fun tidyKeys(keys: List<CelKey>): List<CelKey> {
        val out = ArrayList<CelKey>()
        for (k in keys.sortedBy { it.frame }) {
            if (k.frame < 0) continue
            val prev = out.lastOrNull()?.celId ?: 0L
            if (k.celId == prev) continue
            out.add(k)
        }
        return out
    }

    /** Where a new cel of [g] goes: above its top layer, so the folder stays together. */
    private fun celSlot(g: LayerGroup): Int = engine.layers.indexOfLast { it.groupId == g.id } + 1

    private fun newCelLayer(g: LayerGroup): Layer {
        val n = engine.layers.count { it.groupId == g.id } + 1
        val cel = engine.newLayer("Cel $n", at = celSlot(g))
        cel.groupId = g.id
        return cel
    }

    /**
     * Before painting in an animation folder on a frame where the selected
     * cel is not shown: paint the cel that is (or a new one, on a blank frame).
     */
    private fun celForPainting() {
        val layer = engine.activeLayer ?: return
        if (!layer.offFrame) return
        val g = engine.groupById(layer.groupId)?.takeIf { it.animated }
        if (g == null) {
            // Not (or no longer) in an animation folder: always shown.
            engine.tidyAnimation()
            return
        }
        if (g.locked || !g.visible) return
        val shown = engine.exposedCel(g)
        if (shown != 0L && engine.layerById(shown) != null) {
            engine.selectLayer(shown)
            return
        }
        val before = engine.snapshotState()
        val cel = newCelLayer(g)
        g.keys = keyedOnOne(g.keys, engine.currentFrame, cel.id)
        engine.applyFrame()
        pushStructural(before, "New cel", EditKind.Timeline)
    }

    /** A new animation folder above the selected layer, with one cel on the first frame. */
    fun newAnimationFolder() = post {
        if (adjusting) commitAdjustmentInternal()
        val before = engine.snapshotState()
        if (engine.frameCount < 2) engine.frameCount = DEFAULT_FRAMES
        val active = engine.activeLayer
        val at = if (active == null) engine.layers.size
            else if (active.groupId != 0L) engine.layers.indexOfLast { it.groupId == active.groupId } + 1
            else engine.activeIndex + 1
        val g = engine.newGroup("Animation ${engine.groups.count { it.animated } + 1}")
        g.animated = true
        val cel = engine.newLayer("Cel 1", at = at)
        cel.groupId = g.id
        g.keys = keyedOnOne(emptyList(), 0, cel.id)
        engine.setFrame(0)
        engine.selectLayer(cel.id)
        pushStructural(before, "New animation folder", EditKind.Timeline)
    }

    /** Goes to [frame]; in an animation folder, the cel shown there is selected. */
    fun setFrame(frame: Int) = post {
        engine.setFrame(frame)
        followCel()
        touchProperties()
        requestState()
    }

    private fun followCel() {
        val active = engine.activeLayer ?: return
        val g = engine.groupById(active.groupId)?.takeIf { it.animated } ?: return
        val cel = engine.exposedCel(g)
        if (cel != 0L && cel != active.id && engine.layerById(cel) != null) engine.selectLayer(cel)
    }

    private fun animGroup(id: Long): LayerGroup? = engine.groupById(id)?.takeIf { it.animated }

    /** A timeline edit: one undo step, then the frame's cels shown and the right one selected. */
    private inline fun timelineEdit(label: String, block: () -> Boolean) {
        if (adjusting) commitAdjustmentInternal()
        val before = engine.snapshotState()
        if (!block()) return
        engine.applyFrame()
        followCel()
        pushStructural(before, label, EditKind.Timeline)
    }

    /** A new, empty cel on [frame] of folder [groupId] (it holds until the next key). */
    fun newCel(groupId: Long, frame: Int) = post {
        timelineEdit("New cel") {
            val g = animGroup(groupId) ?: return@timelineEdit false
            val cel = newCelLayer(g)
            g.keys = keyedOnOne(g.keys, frame, cel.id)
            engine.setFrame(frame)
            engine.selectLayer(cel.id)
            true
        }
    }

    /** A copy of the cel shown on [frame] (or the last one before it), keyed on [frame]. */
    fun duplicateCel(groupId: Long, frame: Int) = post {
        timelineEdit("Duplicate cel") {
            val g = animGroup(groupId) ?: return@timelineEdit false
            val src = g.keys.lastOrNull { it.frame <= frame && it.celId != 0L && engine.layerById(it.celId) != null }?.celId
                ?: return@timelineEdit false
            val copy = engine.duplicateLayer(src) ?: return@timelineEdit false
            // The copy sits right above its source, inside the folder.
            copy.name = "Cel ${engine.layers.count { it.groupId == g.id }}"
            g.keys = keyedOnOne(g.keys, frame, copy.id)
            engine.setFrame(frame)
            engine.selectLayer(copy.id)
            true
        }
    }

    /** Nothing from folder [groupId] on [frame] (until its next key). */
    fun blankFrame(groupId: Long, frame: Int) = post {
        timelineEdit("Blank frame") {
            val g = animGroup(groupId) ?: return@timelineEdit false
            g.keys = keyed(g.keys, frame, 0L)
            true
        }
    }

    /** Shows cel [celId] of folder [groupId] from [frame] on (reusing a drawing). */
    fun exposeCel(groupId: Long, frame: Int, celId: Long) = post {
        timelineEdit("Show cel") {
            val g = animGroup(groupId) ?: return@timelineEdit false
            if (engine.layerById(celId)?.groupId != g.id) return@timelineEdit false
            g.keys = keyed(g.keys, frame, celId)
            true
        }
    }

    /** Removes the key on [frame]: the cel before it holds on. */
    fun removeKey(groupId: Long, frame: Int) = post {
        timelineEdit("Remove key") {
            val g = animGroup(groupId) ?: return@timelineEdit false
            if (g.keys.none { it.frame == frame }) return@timelineEdit false
            g.keys = tidyKeys(g.keys.filter { it.frame != frame })
            true
        }
    }

    /** Moves the key on [from] to [to] (longer or shorter holds). */
    fun moveKey(groupId: Long, from: Int, to: Int) = post {
        timelineEdit("Move key") {
            val g = animGroup(groupId) ?: return@timelineEdit false
            val k = g.keys.firstOrNull { it.frame == from } ?: return@timelineEdit false
            if (to == from || to < 0 || to >= engine.frameCount) return@timelineEdit false
            g.keys = tidyKeys(g.keys.filter { it.frame != from && it.frame != to } + CelKey(to, k.celId))
            true
        }
    }

    /**
     * Moves the cel keyed on [from], with its hold, so it starts on [to]: the
     * frames it leaves go blank, it covers what was under it, and what showed
     * after its new place carries on after it.
     */
    fun moveCel(groupId: Long, from: Int, to: Int) = post {
        timelineEdit("Move cel") {
            val g = animGroup(groupId) ?: return@timelineEdit false
            val k = g.keys.firstOrNull { it.frame == from && it.celId != 0L } ?: return@timelineEdit false
            val count = engine.frameCount
            if (to == from || to < 0 || to >= count) return@timelineEdit false
            val len = (g.keys.firstOrNull { it.frame > from }?.frame ?: count) - from
            // Lifted out: its frames show nothing.
            val lifted = tidyKeys(g.keys.filter { it.frame != from } + CelKey(from, 0L))
            val end = to + len
            val after = if (end < count) {
                var id = 0L
                for (key in lifted) { if (key.frame > end) break; id = key.celId }
                id
            } else null
            val placed = lifted.filter { it.frame < to || it.frame >= end } + CelKey(to, k.celId) +
                (if (after != null && lifted.none { it.frame == end }) listOf(CelKey(end, after)) else emptyList())
            g.keys = tidyKeys(placed)
            engine.setFrame(to)
            engine.selectLayer(k.celId)
            true
        }
    }

    /** A frame inserted before [at] in every folder (later keys move right). */
    fun insertFrame(at: Int) = post {
        timelineEdit("Insert frame") {
            if (engine.frameCount >= MAX_FRAMES) return@timelineEdit false
            for (g in engine.groups) if (g.animated) {
                g.keys = tidyKeys(g.keys.map { if (it.frame >= at && it.frame > 0) CelKey(it.frame + 1, it.celId) else it })
            }
            engine.frameCount += 1
            true
        }
    }

    /** Frame [at] removed from every folder (later keys move left). */
    fun deleteFrame(at: Int) = post {
        timelineEdit("Delete frame") {
            if (engine.frameCount <= 1) return@timelineEdit false
            for (g in engine.groups) if (g.animated) {
                // The cel keyed on the frame carries on from there, unless
                // the next frame has a key of its own.
                val next = g.keys.firstOrNull { it.frame == at + 1 }
                val moved = g.keys.mapNotNull {
                    when {
                        it.frame < at -> it
                        it.frame == at -> if (next == null) CelKey(at, it.celId) else null
                        else -> CelKey(it.frame - 1, it.celId)
                    }
                }
                g.keys = tidyKeys(moved)
            }
            engine.frameCount -= 1
            engine.currentFrame = engine.currentFrame.coerceIn(0, engine.frameCount - 1)
            true
        }
    }

    /** The animation's length, in frames. */
    fun setFrameCount(n: Int) = post {
        timelineEdit("Animation length") {
            val c = n.coerceIn(1, MAX_FRAMES)
            if (c == engine.frameCount) return@timelineEdit false
            engine.frameCount = c
            engine.currentFrame = engine.currentFrame.coerceIn(0, c - 1)
            true
        }
    }

    // ------------------------------------------------------------- 3D scene

    /** The scene as it is on the screen now. */
    private fun sceneView(): SceneView {
        val p = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f)
        view.matrix.mapPoints(p)
        val w = if (view.viewWidth > 0) view.viewWidth else engine.width
        val h = if (view.viewHeight > 0) view.viewHeight else engine.height
        return SceneView(
            engine.scene3d, engine.width, engine.height, floatArrayOf(p[2] - p[0], p[3] - p[1], p[4] - p[0], p[5] - p[1], p[0], p[1]),
            sceneDp, 0f, view.topInset, w.toFloat(), h.toFloat()
        )
    }

    fun setSceneEditing(on: Boolean) = post {
        sceneEditing = on
        if (!on) sceneEditor.choice = SceneChoice()
        // The figures are read and made ready before the first is added.
        else Thread { runCatching { for (b in FigureBody.entries) FigureMesh.of(b).deform(FloatArray(Joint.POSE_SIZE)) } }.start()
        requestState()
    }

    /**
     * Sets the scene. Unless only the camera moved, the scene as it was goes
     * on the 3D undo list; changes with the same [group] made close together
     * (one slider drag) make one step.
     */
    private fun setSceneInternal(s: Scene3D, group: String? = null) {
        recordScene(engine.scene3d, s, group)
        engine.scene3d = s
        touchProperties()
        requestState()
    }

    // ---- the scene's own undo and redo

    /** Scenes to go back to (newest last), and forward to after an undo. */
    // (sceneUndo and sceneRedo are declared at the top: the first state is built before this point.)
    private var sceneUndoGroup: String? = null
    private var sceneUndoAt = 0L

    /** The camera is not part of the scene's history (as in Blender, the view is not undone). */
    private fun sameButCamera(a: Scene3D, b: Scene3D): Boolean =
        a.copy(yaw = 0f, pitch = 0f, distance = 1f, fov = 40f, targetX = 0f, targetY = 0f, targetZ = 0f) ==
            b.copy(yaw = 0f, pitch = 0f, distance = 1f, fov = 40f, targetX = 0f, targetY = 0f, targetZ = 0f)

    private fun recordScene(before: Scene3D, after: Scene3D, group: String?) {
        if (sameButCamera(before, after)) return
        val now = android.os.SystemClock.uptimeMillis()
        val joined = group != null && group == sceneUndoGroup && now - sceneUndoAt < 1200L && sceneUndo.isNotEmpty()
        sceneUndoGroup = group
        sceneUndoAt = now
        if (joined) return
        sceneUndo.add(before)
        if (sceneUndo.size > SCENE_UNDO_MAX) sceneUndo.removeAt(0)
        sceneRedo.clear()
    }

    /** Takes the camera of [current] (undo never moves the view). */
    private fun keepCamera(target: Scene3D, current: Scene3D) = target.copy(
        yaw = current.yaw, pitch = current.pitch, distance = current.distance, fov = current.fov,
        targetX = current.targetX, targetY = current.targetY, targetZ = current.targetZ
    )

    private fun sceneUndoInternal() {
        val prev = sceneUndo.removeLastOrNull() ?: return
        val cur = engine.scene3d
        sceneRedo.add(cur)
        engine.scene3d = keepCamera(prev, cur)
        sceneUndoGroup = null
        afterSceneStep()
    }

    private fun sceneRedoInternal() {
        val next = sceneRedo.removeLastOrNull() ?: return
        val cur = engine.scene3d
        sceneUndo.add(cur)
        engine.scene3d = keepCamera(next, cur)
        sceneUndoGroup = null
        afterSceneStep()
    }

    private fun afterSceneStep() {
        sceneEditor.tidy()
        touchProperties()
        requestState()
    }

    fun sceneUndo() = post { sceneUndoInternal() }
    fun sceneRedo() = post { sceneRedoInternal() }

    /** Any change to the scene (camera, light, grid, look). */
    fun updateScene(change: (Scene3D) -> Scene3D) = post { setSceneInternal(change(engine.scene3d), "scene") }

    /** Changes object [index]. */
    fun updateSceneObject(index: Int, change: (Object3D) -> Object3D) = post {
        val s = engine.scene3d
        if (index !in s.objects.indices) return@post
        setSceneInternal(s.copy(objects = s.objects.toMutableList().also { it[index] = change(it[index]) }), "object$index")
    }

    /** Changes light [index]. */
    fun updateSceneLight(index: Int, change: (Light3D) -> Light3D) = post {
        val s = engine.scene3d
        if (index !in s.lights.indices) return@post
        setSceneInternal(s.copy(lights = s.lights.toMutableList().also { it[index] = change(it[index]) }), "light$index")
    }

    /** A step of its own on the 3D undo list, made by the scene editor. */
    private fun sceneStep(change: () -> Unit) {
        val before = engine.scene3d
        change()
        recordScene(before, engine.scene3d, null)
        sceneUndoGroup = null
        touchProperties()
        requestState()
    }

    /** The chosen part of figure [index] back to rest. */
    fun resetScenePart(index: Int) = post {
        val o = engine.scene3d.objects.getOrNull(index) ?: return@post
        val part = sceneEditor.choice.part ?: return@post
        val pose = o.pose?.copyOf(Joint.POSE_SIZE) ?: return@post
        val rest = Poses.named("Stand")
        val joints = when (part) {
            Grab.Head -> listOf(Joint.Neck, Joint.Head)
            Grab.Chest -> listOf(Joint.Waist, Joint.Chest)
            Grab.ElbowL -> listOf(Joint.ShoulderL, Joint.ElbowL); Grab.ElbowR -> listOf(Joint.ShoulderR, Joint.ElbowR)
            Grab.KneeL -> listOf(Joint.HipL, Joint.KneeL); Grab.KneeR -> listOf(Joint.HipR, Joint.KneeR)
            else -> listOf(part.joint)
        }
        for (j in joints) for (k in 0 until Joint.PER) pose[j.at + k] = rest[j.at + k]
        sceneStep { engine.scene3d = engine.scene3d.let { s -> s.copy(objects = s.objects.toMutableList().also { it[index] = o.copy(pose = pose) }) } }
    }

    /** A new object, standing beside the others, selected. */
    fun addSceneObject(shape: Shape3D, body: FigureBody = FigureBody.Male) = post {
        val s = engine.scene3d
        if (s.objects.size >= Scene3D.MAX_OBJECTS) {
            onMessage?.invoke("A scene holds up to ${Scene3D.MAX_OBJECTS} objects.")
            return@post
        }
        // Next to the camera's target, stepping sideways for each object already there.
        val yaw = Math.toRadians(s.yaw.toDouble())
        val step = 0.8f * s.objects.size
        val side = if (s.objects.size % 2 == 0) 1f else -1f
        val x = s.targetX + (kotlin.math.cos(yaw) * step * side * 0.5f).toFloat()
        val z = s.targetZ - (kotlin.math.sin(yaw) * step * side * 0.5f).toFloat()
        val o = Scene3D.create(shape, x, z, body).copy(turn = s.yaw)
        val n = s.copy(objects = s.objects + o, visible = true)
        // The first one: the camera comes to it.
        setSceneInternal(if (s.objects.isEmpty()) framed(n, null) else n)
        sceneEditor.choice = SceneChoice(s.objects.size)
        requestState()
    }

    fun removeSceneObject(index: Int) = post { sceneStep { sceneEditor.removeObject(index) } }

    fun duplicateSceneObject(index: Int) = post { sceneStep { sceneEditor.copyObject(index) } }

    fun selectSceneObject(index: Int) = post {
        sceneEditor.choice = if (index in engine.scene3d.objects.indices) SceneChoice(index) else SceneChoice()
        requestState()
    }

    /** A new light, in view above and beside what the camera looks at, selected. */
    fun addSceneLight(type: LightType) = post {
        val s = engine.scene3d
        if (s.lights.size >= Scene3D.MAX_LIGHTS) {
            onMessage?.invoke("A scene holds up to ${Scene3D.MAX_LIGHTS} lights.")
            return@post
        }
        setSceneInternal(s.copy(lights = s.lights + SceneEditor.newLight(type, s)))
        sceneEditor.choice = SceneChoice(light = s.lights.size)
        requestState()
    }

    fun removeSceneLight(index: Int) = post { sceneStep { sceneEditor.removeLight(index) } }

    fun duplicateSceneLight(index: Int) = post { sceneStep { sceneEditor.copyLight(index) } }

    fun selectSceneLight(index: Int) = post {
        sceneEditor.choice = if (index in engine.scene3d.lights.indices) SceneChoice(light = index) else SceneChoice()
        requestState()
    }

    /** Moves the view by a drag on one of its buttons: slides it, comes nearer, or looks around. */
    fun scenePan(dx: Float, dy: Float) = post { sceneEditor.pan(dx, dy); requestState() }
    fun sceneZoom(by: Float) = post { sceneEditor.zoom(by); requestState() }
    fun sceneOrbit(dx: Float, dy: Float) = post { sceneEditor.orbit(dx, dy); requestState() }

    /** Points the camera at the chosen object, or at all of them, filling most of the canvas. */
    fun frameScene() = post {
        setSceneInternal(framed(engine.scene3d, engine.scene3d.objects.getOrNull(sceneEditor.choice.obj)))
    }

    private fun framed(s: Scene3D, only: Object3D?): Scene3D {
        val box = SceneEditor.bounds(if (only != null) listOf(only) else s.objects) ?: return s.copy(targetX = 0f, targetY = 0.9f, targetZ = 0f, distance = 5f)
        val mid = (box.first + box.second) * 0.5f
        val size = box.second - box.first
        val long = kotlin.math.hypot(size.x, size.z)
        // The lens spans the canvas's shorter side.
        val w = engine.width.toFloat(); val h = engine.height.toFloat(); val short = minOf(w, h)
        val half = maxOf(size.y / 2f * short / h, long / 2f * short / w, 0.1f) * 1.32f
        val d = half / kotlin.math.tan(Math.toRadians(s.fov / 2.0)).toFloat() + long / 2f
        return s.copy(targetX = mid.x, targetY = mid.y, targetZ = mid.z, distance = d.coerceIn(0.6f, 60f))
    }

    /**
     * Render thread: the scene drawn for the canvas (the document's shape),
     * or null when it is hidden. [wait] for the full picture (tests).
     */
    fun scene3dOverlay(wait: Boolean = false): Bitmap? {
        val s = engine.scene3d
        if (!s.visible) return null
        return sceneOverlay.picture(
            s, engine.width, engine.height, if (sceneEditing) sceneEditor.tidy().obj else -1, sceneAccent,
            moving = sceneEditor.dragging, wait = wait
        )
    }

    /** Render thread: the scene's handles, over the canvas in screen pixels. */
    fun drawSceneHandles(canvas: android.graphics.Canvas) {
        if (!sceneEditing || !engine.scene3d.visible) return
        sceneGizmo.draw(canvas, sceneEditor.handles(), sceneEditor.active, sceneEditor.dragging, sceneAccent)
    }

    /** How long the last picture made during a drag took (ms), and its longer side (tests). */
    fun sceneSpeed(): Pair<Float, Int> = sceneOverlay.quickMs to sceneOverlay.quickSize

    private fun sceneMove(sx: Float, sy: Float) {
        sceneEditor.move(sx, sy)
        requestState()
    }

    private fun sceneUp() {
        sceneEditor.up()
        touchProperties()
        requestState()
    }

    /**
     * The scene's objects and their shadows (no grid or horizon) drawn at
     * the canvas size onto a new layer, as one undo step.
     */
    fun placeSceneOnLayer() = post {
        val s = engine.scene3d
        if (s.objects.isEmpty()) return@post
        val long = maxOf(engine.width, engine.height).coerceAtLeast(1)
        val target = minOf(long, SCENE_LAYER_PX)
        val w = (engine.width.toLong() * target / long).toInt().coerceAtLeast(1)
        val h = (engine.height.toLong() * target / long).toInt().coerceAtLeast(1)
        val r = runCatching { Scene3DRenderer.render(s.copy(grid = false, horizon = false), w, h) }.getOrNull() ?: return@post
        addImageLayer(r, "3D render")
        onMessage?.invoke("The 3D scene is on a new layer.")
    }

    // ---- frame ranges: copy, paste, duplicate, delete

    /** Copied frames: each folder's cels, frame by frame (0 = blank), by folder id. */
    private class FrameClip(val length: Int, val cels: Map<Long, LongArray>)
    private var frameClip: FrameClip? = null

    private fun clampRange(a: Int, b: Int): IntRange? {
        val lo = minOf(a, b).coerceAtLeast(0)
        val hi = maxOf(a, b).coerceAtMost(engine.frameCount - 1)
        return if (lo > hi) null else lo..hi
    }

    /** Remembers frames [a]..[b] of every animation folder, for [pasteFrames]. */
    fun copyFrames(a: Int, b: Int) = post {
        val r = clampRange(a, b) ?: return@post
        frameClip = FrameClip(
            r.last - r.first + 1,
            engine.groups.filter { it.animated }.associate { g -> g.id to LongArray(r.last - r.first + 1) { engine.exposedCel(g, r.first + it) } }
        )
        requestState()
    }

    /**
     * The copied frames inserted before frame [at], as new drawings (copies of
     * the cels, so changing them leaves the originals alone). Folders that
     * were not copied hold on through the new frames.
     */
    fun pasteFrames(at: Int) = post {
        val clip = frameClip ?: return@post
        timelineEdit("Paste frames") { insertClip(clip, at.coerceIn(0, engine.frameCount)) }
    }

    /** Frames [a]..[b] copied in right after themselves. */
    fun duplicateFrames(a: Int, b: Int) = post {
        val r = clampRange(a, b) ?: return@post
        val clip = FrameClip(
            r.last - r.first + 1,
            engine.groups.filter { it.animated }.associate { g -> g.id to LongArray(r.last - r.first + 1) { engine.exposedCel(g, r.first + it) } }
        )
        timelineEdit("Duplicate frames") { insertClip(clip, r.last + 1) }
    }

    private fun insertClip(clip: FrameClip, at: Int): Boolean {
        val len = clip.length
        if (len <= 0 || engine.frameCount + len > MAX_FRAMES) return false
        val oldCount = engine.frameCount
        // One copy per drawing, however often it is shown.
        val copies = HashMap<Long, Long>()
        for (g in engine.groups) if (g.animated) {
            val shownAt = if (at < oldCount) engine.exposedCel(g, at) else 0L
            val shifted = g.keys.map { if (it.frame >= at) CelKey(it.frame + len, it.celId) else it }
            val pattern = clip.cels[g.id]
            if (pattern == null) {
                g.keys = tidyKeys(shifted)
                continue
            }
            val added = ArrayList<CelKey>()
            for (i in 0 until len) {
                val src = pattern[i]
                val cel = when {
                    src == 0L -> 0L
                    copies.containsKey(src) -> copies.getValue(src)
                    engine.layerById(src)?.groupId == g.id -> {
                        val copy = engine.duplicateLayer(src)
                        if (copy == null) 0L else {
                            copy.name = "Cel ${engine.layers.count { it.groupId == g.id }}"
                            copies[src] = copy.id
                            copy.id
                        }
                    }
                    else -> 0L
                }
                added.add(CelKey(at + i, cel))
            }
            // What followed the paste point carries on after the new frames.
            if (at < oldCount && shifted.none { it.frame == at + len }) added.add(CelKey(at + len, shownAt))
            g.keys = tidyKeys(shifted.filter { it.frame < at || it.frame >= at + len } + added)
        }
        engine.frameCount = oldCount + len
        engine.rangeStart = -1
        engine.rangeEnd = -1
        engine.setFrame(at)
        return true
    }

    /** Frames [a]..[b] removed from every folder (later frames move left). */
    fun deleteFrames(a: Int, b: Int) = post {
        timelineEdit("Delete frames") {
            val r = clampRange(a, b) ?: return@timelineEdit false
            val len = r.last - r.first + 1
            if (len >= engine.frameCount) return@timelineEdit false
            for (g in engine.groups) if (g.animated) {
                val after = if (r.last + 1 < engine.frameCount) engine.exposedCel(g, r.last + 1) else null
                val kept = g.keys.filter { it.frame < r.first } +
                    g.keys.filter { it.frame > r.last }.map { CelKey(it.frame - len, it.celId) }
                g.keys = tidyKeys(if (after != null && kept.none { it.frame == r.first }) kept + CelKey(r.first, after) else kept)
            }
            engine.frameCount -= len
            engine.rangeStart = -1
            engine.rangeEnd = -1
            engine.currentFrame = engine.currentFrame.coerceIn(0, engine.frameCount - 1)
            true
        }
    }

    /** Plays (and can export) frames [a]..[b] only; a negative [a] plays every frame again. */
    fun setPlayRange(a: Int, b: Int) = post {
        val r = if (a < 0) null else clampRange(a, b)
        engine.rangeStart = r?.first ?: -1
        engine.rangeEnd = r?.last ?: -1
        if (playing) stopPlaybackInternal()
        touchProperties()
        requestState()
    }

    /** The animation's sound: a file in the document's folder (null: none). Saved with the document. */
    fun setAudio(file: String?, name: String?) = post {
        engine.audioFile = file
        engine.audioName = if (file == null) null else name
        engine.audioMuted = false
        touchProperties()
        requestState()
    }

    fun setAudioMuted(muted: Boolean) = post {
        engine.audioMuted = muted
        touchProperties()
        requestState()
    }

    /** 0 loop, 1 ping-pong, 2 once. */
    fun setPlayMode(mode: Int) = post {
        engine.playMode = mode.coerceIn(0, 2)
        if (playing) playStart = android.os.SystemClock.uptimeMillis()
        touchProperties()
        requestState()
    }

    fun setOnionOptions(colors: Int = engine.onionColors, allFolders: Boolean = engine.onionAllFolders) = post {
        engine.onionColors = colors.coerceIn(0, ONION_COLOURS.size)
        engine.onionAllFolders = allFolders
        touchProperties()
        requestState()
    }

    fun setFps(value: Int) = post {
        engine.fps = value.coerceIn(1, 60)
        if (playing) playStart = android.os.SystemClock.uptimeMillis()
        touchProperties()
        requestState()
    }

    // ---- onion skins

    fun setOnionSkin(on: Boolean, before: Int = engine.onionBefore, after: Int = engine.onionAfter, opacity: Float = engine.onionOpacity) = post {
        engine.onionSkin = on
        engine.onionBefore = before.coerceIn(0, 5)
        engine.onionAfter = after.coerceIn(0, 5)
        engine.onionOpacity = opacity.coerceIn(0.05f, 1f)
        touchProperties()
        requestState()
    }

    private var onionBitmap: Bitmap? = null
    private var onionKey = ""

    /**
     * Render thread: the onion skins of the animation folder being drawn in,
     * as a small picture of the whole canvas (null when off). Earlier cels are
     * tinted red, later ones green, fainter the further away; rebuilt only when
     * the frame, those cels or the settings change.
     */
    fun onionOverlay(): Bitmap? {
        if (!engine.onionSkin || playing) return null
        val active = engine.activeLayer?.let { engine.groupById(it.groupId) }?.takeIf { it.animated }
        val folders = if (engine.onionAllFolders) engine.groups.filter { it.animated && it.visible }
            else listOfNotNull(active)
        if (folders.isEmpty()) return null
        val picks = ArrayList<Triple<Layer, Int, Float>>()
        // Tint 0: the cel's own colours.
        val colours = ONION_COLOURS.getOrNull(engine.onionColors) ?: (0 to 0)
        for (g in folders) {
            val here = engine.exposedCel(g)
            val seen = HashSet<Long>().apply { add(here); add(0L) }
            fun collect(dir: Int, count: Int, tint: Int) {
                var f = engine.currentFrame
                var found = 0
                while (found < count) {
                    f += dir
                    if (f < 0 || f >= engine.frameCount) break
                    val id = engine.exposedCel(g, f)
                    if (id in seen) continue
                    seen.add(id)
                    val layer = engine.layerById(id) ?: continue
                    found++
                    picks.add(Triple(layer, tint, engine.onionOpacity * (1f - (found - 1) * 0.3f).coerceAtLeast(0.25f)))
                }
            }
            collect(-1, engine.onionBefore, colours.first)
            collect(1, engine.onionAfter, colours.second)
        }
        if (picks.isEmpty()) return null
        val key = picks.joinToString { "${it.first.id}:${it.first.revision}:${it.second}:${it.third}" } + ":${engine.width}x${engine.height}"
        if (key == onionKey && onionBitmap != null) return onionBitmap
        val scale = minOf(1f, ONION_MAX_PX / maxOf(engine.width, engine.height).toFloat())
        val bw = (engine.width * scale).toInt().coerceAtLeast(1)
        val bh = (engine.height * scale).toInt().coerceAtLeast(1)
        val bmp = onionBitmap?.takeIf { it.width == bw && it.height == bh }?.also { it.eraseColor(0) }
            ?: run { onionBitmap?.recycle(); Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888) }
        val c = Canvas(bmp)
        c.scale(bw.toFloat() / engine.width, bh.toFloat() / engine.height)
        // Furthest first, so the nearest frames sit on top.
        for ((layer, tint, alpha) in picks.reversed()) {
            val p = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                if (tint != 0) colorFilter = android.graphics.PorterDuffColorFilter(tint, android.graphics.PorterDuff.Mode.SRC_IN)
                this.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
            }
            layer.tiles.drawInto(c, p)
        }
        onionBitmap = bmp
        onionKey = key
        return bmp
    }

    // ---- playback

    @Volatile var playing = false
        private set
    /** The rest of the touch that stopped playback is ignored. */
    private var playSwallow = false
    private var playFrames: Array<Bitmap?>? = null
    private var playFramesKey = ""
    @Volatile private var playStart = 0L

    /** Plays the animation from small prepared frames (prepared again after edits), or stops it. */
    fun togglePlayback() = post {
        if (playing) stopPlaybackInternal() else startPlaybackInternal()
    }

    fun stopPlayback() = post { stopPlaybackInternal() }

    private fun stopPlaybackInternal() {
        if (!playing) return
        playing = false
        requestState()
    }

    private fun startPlaybackInternal() {
        val range = engine.playRange()
        val first = range.first
        val n = range.last - range.first + 1
        if (n < 2 || engine.width <= 0) return
        if (adjusting) commitAdjustmentInternal()
        if (blockedByPreview()) return
        val key = "${history.version}:$first:$n:${engine.width}x${engine.height}:" +
            engine.groups.filter { it.animated }.joinToString { "${it.id}${it.keys}${it.visible}${it.opacity}" } +
            engine.layers.joinToString { "${it.id}:${it.revision}:${it.visible}" }
        if (playFrames == null || playFramesKey != key || playFrames?.size != n) {
            // Small enough that every frame fits in about 300 MB.
            val aspect = engine.width.toFloat() / engine.height
            val perFrame = PLAY_BUDGET_BYTES / n / 4f
            val longFit = kotlin.math.sqrt(perFrame * maxOf(aspect, 1f / aspect)).toInt()
            val maxPx = longFit.coerceIn(PLAY_MIN_PX, PLAY_MAX_PX)
            val keep = engine.currentFrame
            val frames = arrayOfNulls<Bitmap>(n)
            val ok = cancellable({ frames.forEach { it?.recycle() } }) {
                working {
                    for (f in 0 until n) {
                        OpCancel.check()
                        OpCancel.progress = f / n.toFloat()
                        frames[f] = engine.renderFrame(first + f, maxPx)
                    }
                }
            }
            engine.setFrame(keep)
            if (!ok || frames.any { it == null }) {
                frames.forEach { it?.recycle() }
                return
            }
            playFrames?.forEach { it?.recycle() }
            playFrames = frames
            playFramesKey = key
        }
        playFirst = first
        playing = true
        playStart = android.os.SystemClock.uptimeMillis()
        requestState()
    }

    /** The first frame of what is playing (prepared frames are counted from it). */
    @Volatile private var playFirst = 0

    /**
     * Which prepared frame shows after [step] frame times, in the play mode;
     * -1 once a single play has finished.
     */
    internal fun playStep(step: Long, n: Int): Int = when (engine.playMode) {
        1 -> if (n < 2) 0 else {
            val period = 2 * n - 2
            val p = (step % period).toInt()
            if (p < n) p else period - p
        }
        2 -> if (step >= n) -1 else step.toInt()
        else -> (step % n).toInt()
    }

    private fun playStepNow(n: Int): Int {
        val t = android.os.SystemClock.uptimeMillis() - playStart
        return playStep(t * engine.fps / 1000L, n)
    }

    /** The frame being played (for the timeline), or -1. Any thread. */
    fun playbackIndex(): Int {
        if (!playing) return -1
        val n = playFrames?.size ?: return -1
        if (n == 0) return -1
        val i = playStepNow(n)
        return playFirst + (if (i < 0) n - 1 else i)
    }

    /** Render thread: the frame to show while playing, or null. */
    fun playbackFrame(): Bitmap? {
        if (!playing) return null
        val frames = playFrames ?: return null
        if (frames.isEmpty()) return null
        val i = playStepNow(frames.size)
        if (i < 0) {
            // Played once: stop on the last frame.
            post { if (playing && playStepNow(frames.size) < 0) stopPlaybackInternal() }
            return frames[frames.size - 1]
        }
        return frames[i]
    }

    fun selectGroup(id: Long) = post {
        if (adjusting) commitAdjustmentInternal()
        engine.selectGroup(id)
        requestState()
    }

    fun setLayerOpacity(id: Long, value: Float) = post {
        val layer = engine.layerById(id) ?: return@post
        // Inside a group the group's opacity governs the layer, so the slider is
        // read-only for its children.
        if (layer.groupId != 0L) return@post
        beginPropertyEdit(id, "Layer opacity")
        layer.opacity = value.coerceIn(0f, 1f)
        touchProperties()
        engine.markLayerDirty(layer)
        requestState()
    }

    /** Captures the state before a slider drag so it becomes one undo step. */
    private fun beginPropertyEdit(id: Long, label: String) {
        val now = android.os.SystemClock.uptimeMillis()
        if (propEditBefore == null || propEditTarget != id || now - propEditLastMs > 1500L) {
            propEditBefore = engine.snapshotState()
            propEditTarget = id
            propEditLabel = label
        }
        propEditLastMs = now
    }

    /** Called when the slider is released: records the change in history. */
    fun commitPropertyEdit() = post {
        val before = propEditBefore ?: return@post
        propEditBefore = null
        history.push(
            LayersAction(before, engine.snapshotState(), propEditLabel, EditKind.Opacity)
        )
        requestState()
    }

    fun setLayerBlend(id: Long, blend: LayerBlend) = post {
        engine.layerById(id)?.let {
            it.blend = blend
            touchProperties()
            engine.markLayerDirty(it)
            requestState()
        }
    }

    fun toggleLayerVisibility(id: Long) = post {
        val layer = engine.layerById(id) ?: return@post
        if (!layer.visible) {
            // Showing a swapped-out layer decodes its pixels (and mask).
            var extra = 1
            if (layer.maskEnabled && layer.hasMask && !layer.maskResident) extra++
            if (!engine.canAfford(extra)) {
                onMessage?.invoke(MemoryBudget.decodeRefusal(engine.width, engine.height, extra))
                return@post
            }
        }
        layer.visible = !layer.visible
        touchProperties()
        engine.markLayerDirty(layer)
        requestState()
    }

    fun toggleAlphaLock(id: Long) = post {
        engine.layerById(id)?.let {
            it.alphaLock = !it.alphaLock
            touchProperties()
            requestState()
        }
    }

    fun toggleLayerLock(id: Long) = post {
        engine.layerById(id)?.let {
            it.locked = !it.locked
            touchProperties()
            requestState()
        }
    }

    fun toggleClipping(id: Long) = post {
        engine.layerById(id)?.let {
            it.clipping = !it.clipping
            touchProperties()
            engine.markLayerDirty(it)
            requestState()
        }
    }

    // ------------------------------------------------- AI background removal

    /** The background-removal tool (render thread). */
    private class CutOutState(
        val layer: Layer,
        /** The layer at most 2048 px, for the preview. */
        val small: Bitmap,
        /** The picture on the model's grid. */
        val grid: IntArray
    ) {
        var model: com.yume.app.ai.AiModel? = null
        var raw: FloatArray? = null
        var refined: FloatArray? = null
        val hints = ByteArray(com.yume.app.ai.CutOut.N * com.yume.app.ai.CutOut.N)
        val strokes = ArrayList<CutOutStroke>()
        var proxy: Bitmap? = null
        @Volatile var gen = 0
        /** The model run the matte comes from, and the newest refine shown. */
        var baseGen = 0
        var shownGen = 0
        @Volatile var run: ai.onnxruntime.OrtSession.RunOptions? = null
    }

    /** A keep (1) or remove (2) mark, in document px. */
    class CutOutStroke(val mode: Int, val radius: Float) {
        var points = FloatArray(32)
        var count = 0
        fun add(x: Float, y: Float) {
            if (count * 2 + 2 > points.size) points = points.copyOf(points.size * 2)
            points[count * 2] = x
            points[count * 2 + 1] = y
            count++
        }
    }

    enum class CutOutPhase { None, NeedsModel, Finding, Ready, Failed }

    private var cutOutStroke: CutOutStroke? = null
    private val aiExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "yume-ai").apply { isDaemon = true }
    }

    private val cuttingOut: Boolean get() = cutOut != null

    /** Starts background removal on the active layer (or re-checks the model after a download). */
    fun startCutOut(settings: com.yume.app.ai.BgSettings) = post {
        cutOutSettings = settings
        val st = cutOut
        if (st != null) {
            // After a download, or the subject changed: run the right model.
            chooseCutOutModel(st)
            return@post
        }
        if (inserting) cancelInsertInternal()
        if (adjusting) cancelAdjustmentInternal()
        val layer = engine.activeLayer ?: return@post
        if (!editable(layer)) {
            onMessage?.invoke("This layer is locked or hidden.")
            return@post
        }
        if (layer.editMask && layer.hasMask) {
            onMessage?.invoke("Background removal works on the layer’s pixels: switch off mask editing first.")
            return@post
        }
        if (editBounds(layer.tiles).isEmpty) {
            onMessage?.invoke("This layer is empty.")
            return@post
        }
        val small = working { layerSmallCopy(layer) }
        val next = CutOutState(layer, small, com.yume.app.ai.CutOut.grid(small))
        cutOut = next
        cutOutError = null
        chooseCutOutModel(next)
    }

    private fun chooseCutOutModel(st: CutOutState) {
        val model = com.yume.app.ai.CutOut.modelFor(cutOutSettings.subject, st.grid)
        cutOutModel = model
        val store = com.yume.app.ai.AiDownloads.storeOrNull()
        if (store == null || !store.isReady(model)) {
            cutOutPhase = CutOutPhase.NeedsModel
            requestState()
            return
        }
        if (st.model == model && st.raw != null) {
            cutOutPhase = CutOutPhase.Ready
            refineCutOut()
            return
        }
        st.model = model
        st.raw = null
        cutOutPhase = CutOutPhase.Finding
        val gen = ++st.gen
        st.baseGen = gen
        val opts = ai.onnxruntime.OrtSession.RunOptions()
        st.run = opts
        requestState()
        val file = store.file(model)
        aiExecutor.execute {
            val seg = com.yume.app.ai.Segmenter(file)
            val result = runCatching { seg.matte(st.grid, opts) }
            val noSubject = result.isSuccess && seg.lastPeak < com.yume.app.ai.Segmenter.NO_SUBJECT
            runCatching { opts.close() }
            post {
                if (cutOut !== st || st.gen != gen) return@post
                st.run = null
                result.onSuccess { raw ->
                    // No clear subject: keep everything and let marks decide.
                    st.raw = if (noSubject) FloatArray(raw.size) { 1f } else raw
                    cutOutNote = if (noSubject) "No clear subject found. Mark what to remove (or keep) and the matching area follows." else null
                    cutOutPhase = CutOutPhase.Ready
                    refineCutOut()
                }.onFailure { t ->
                    android.util.Log.w("Yume", "background removal failed", t)
                    cutOutError = if (t is OutOfMemoryError) "Not enough memory for the model" else (t.message ?: "The model could not run")
                    cutOutPhase = CutOutPhase.Failed
                    requestState()
                }
            }
        }
    }

    /** New settings: the matte is refined again (fast) and the preview follows. */
    /**
     * New settings show on the sliders at once; the matte follows when it is
     * worked out (only the latest settings are, while a slider moves).
     */
    fun setCutOutSettings(settings: com.yume.app.ai.BgSettings) {
        val old = cutOutSettings
        cutOutSettings = settings
        requestState()
        post {
            val st = cutOut ?: return@post
            if (settings.subject != old.subject) chooseCutOutModel(st) else refineCutOut()
        }
    }

    fun setCutOutBrush(mode: Int, size: Float = cutOutBrushSize) {
        cutOutBrush = mode.coerceIn(0, 2)
        cutOutBrushSize = size.coerceIn(4f, 200f)
        requestState()
    }

    fun clearCutOutMarks() = post {
        val st = cutOut ?: return@post
        st.strokes.clear()
        st.hints.fill(0)
        refineCutOut()
    }

    private fun refineCutOut() {
        val st = cutOut ?: return
        val raw = st.raw ?: run { requestState(); return }
        val s = cutOutSettings
        val hints = if (st.strokes.isEmpty()) null else st.hints.copyOf()
        val gen = ++st.gen
        val scale = com.yume.app.ai.CutOut.gridScale(engine.width, engine.height)
        aiExecutor.execute {
            // Settings moved on while this waited: only the newest is worth working out.
            if (st.gen != gen || cutOut !== st) return@execute
            val refined = runCatching { com.yume.app.ai.Matte.refine(raw, st.grid, hints, s, scale) }.getOrNull()
            val proxy = refined?.let { r -> runCatching { com.yume.app.ai.CutOut.applied(st.small, r) }.getOrNull() }
            post {
                // A newer result than the one on screen is shown even while a
                // slider still moves, so the preview keeps up with the drag.
                if (cutOut !== st || gen < st.baseGen || gen <= st.shownGen || refined == null || proxy == null) {
                    proxy?.recycle()
                    return@post
                }
                st.shownGen = gen
                st.refined = refined
                val old = st.proxy
                st.proxy = proxy
                engine.applyPreview(LayerPreview(st.layer.id, null, proxy))
                old?.recycle()
                requestState()
            }
        }
    }

    /** Ends the tool without changing the layer. */
    fun cancelCutOut() = post { cancelCutOutInternal() }

    private fun cancelCutOutInternal() {
        val st = cutOut ?: return
        cutOut = null
        st.gen++
        runCatching { st.run?.setTerminate(true) }
        if (engine.preview?.proxy === st.proxy && st.proxy != null) engine.applyPreview(null)
        st.proxy?.recycle()
        st.proxy = null
        st.small.recycle()
        cutOutStroke = null
        cutOutPhase = CutOutPhase.None
        cutOutError = null
        cutOutNote = null
        // The model's memory goes once nothing runs on it.
        aiExecutor.execute { com.yume.app.ai.Onnx.closeIdle() }
        engine.markDirtyAll()
        requestState()
    }

    /**
     * Applies the cut-out. [output]: 0 a layer mask (editable, undoable),
     * 1 erase the background pixels, 2 copy the subject to a new layer (the
     * original is hidden, not changed).
     */
    fun applyCutOut(output: Int) = post { working { applyCutOutWork(output) } }

    private fun applyCutOutWork(output: Int) {
        val st = cutOut ?: return
        // Applied before the preview caught up with the last slider move:
        // work the matte out from the settings as they are now.
        val raw = st.raw
        val m = if (raw != null && st.shownGen != st.gen && st.gen > st.baseGen) {
            val hints = if (st.strokes.isEmpty()) null else st.hints
            runCatching {
                com.yume.app.ai.Matte.refine(raw, st.grid, hints, cutOutSettings, com.yume.app.ai.CutOut.gridScale(engine.width, engine.height))
            }.getOrNull() ?: st.refined
        } else st.refined
        if (m == null) return
        val layer = st.layer
        if (!engine.layers.contains(layer)) {
            cancelCutOutInternal()
            return
        }
        cancelCutOutPreviewOnly(st)
        val w = engine.width
        val h = engine.height
        when (output) {
            0 -> {
                val before = engine.snapshotState()
                val added = !layer.hasMask && engine.addMask(layer)
                layer.editMask = true
                val store = layer.maskTiles ?: return
                val patch = matteEdit(layer, store, Rect(0, 0, w, h), m, "Remove background")
                if (added) {
                    val structural = LayersAction(before, engine.snapshotState(), "Add layer mask", EditKind.LayerMask)
                    history.push(
                        if (patch != null) GroupAction(listOf(structural, patch), "Remove background", EditKind.LayerMask)
                        else structural
                    )
                } else if (patch != null) {
                    history.push(patch)
                }
            }
            1 -> matteEdit(layer, layer.tiles, editBounds(layer.tiles), m, "Remove background")?.let { history.push(it) }
            else -> {
                if (!engine.canAfford(1)) {
                    onMessage?.invoke("Not enough memory for another layer.")
                    return
                }
                val before = engine.snapshotState()
                val copy = engine.duplicateLayer(layer.id) ?: return
                copy.name = layer.name + " (cut out)"
                copy.editMask = false
                val patch = matteEdit(copy, copy.tiles, editBounds(copy.tiles), m, "Remove background")
                layer.visible = false
                engine.selectLayer(copy.id)
                val structural = LayersAction(before, engine.snapshotState(), "Cut out to new layer", EditKind.LayerDuplicate)
                history.push(if (patch != null) GroupAction(listOf(structural, patch), "Cut out to new layer", EditKind.LayerDuplicate) else structural)
            }
        }
        layer.touch()
        cancelCutOutInternal()
        engine.markDirtyAll()
        requestState()
    }

    /** Ends the preview of [st] (before writing the result). */
    private fun cancelCutOutPreviewOnly(st: CutOutState) {
        if (engine.preview?.proxy === st.proxy && st.proxy != null) engine.applyPreview(null)
    }

    /** Multiplies the alpha of [store] over [bounds] by the matte; the undo step. */
    private fun matteEdit(layer: Layer, store: TileStore, bounds: Rect, m: FloatArray, label: String): HistoryAction? {
        if (bounds.isEmpty) return null
        val w = engine.width
        val h = engine.height
        val capture = TileOps.capture(store, bounds)
        TileOps.forEachTile(store, bounds, 0) { patch, pad, tile ->
            val pw = pad.width()
            val ph = pad.height()
            val px = IntArray(pw * ph)
            patch.getPixels(px, 0, pw, 0, 0, pw, ph)
            com.yume.app.ai.CutOut.multiply(px, pad, w, h, m)
            patch.setPixels(px, 0, pw, 0, 0, pw, ph)
            TileOps.writePart(store, patch, pad, tile)
        }
        return engine.makeTilePatch(layer, capture, bounds, label, EditKind.Adjust)
    }

    /** The layer drawn at most 2048 px (the preview's size). */
    private fun layerSmallCopy(layer: Layer): Bitmap {
        val scale = minOf(1f, 2048f / maxOf(engine.width, engine.height))
        val w = max(1, (engine.width * scale).toInt())
        val h = max(1, (engine.height * scale).toInt())
        val small = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(small)
        c.scale(w.toFloat() / engine.width, h.toFloat() / engine.height)
        layer.tiles.drawInto(c, Paint(Paint.FILTER_BITMAP_FLAG))
        return small
    }

    // Marks painted on the canvas while the tool is open.

    private fun cutOutDown(x: Float, y: Float) {
        val st = cutOut ?: return
        if (cutOutBrush == 0) {
            onMessage?.invoke("Choose Keep or Remove to mark the picture, or use two fingers to move it.")
            return
        }
        if (st.raw == null) return
        val s = CutOutStroke(cutOutBrush, cutOutBrushSize / view.scale.coerceAtLeast(1e-3f))
        s.add(x, y)
        st.strokes.add(s)
        cutOutStroke = s
        stampCutOut(st, s.mode, s.radius, x, y, x, y)
    }

    private fun cutOutMove(x: Float, y: Float) {
        val st = cutOut ?: return
        val s = cutOutStroke ?: return
        val px = s.points[(s.count - 1) * 2]
        val py = s.points[(s.count - 1) * 2 + 1]
        s.add(x, y)
        stampCutOut(st, s.mode, s.radius, px, py, x, y)
    }

    private fun cutOutUp() {
        if (cutOutStroke == null) return
        cutOutStroke = null
        refineCutOut()
    }

    private fun cutOutCancelStroke() {
        val st = cutOut ?: return
        val s = cutOutStroke ?: return
        cutOutStroke = null
        st.strokes.remove(s)
        st.hints.fill(0)
        for (k in st.strokes) {
            for (i in 0 until k.count) {
                val j = max(0, i - 1)
                stampCutOut(st, k.mode, k.radius, k.points[j * 2], k.points[j * 2 + 1], k.points[i * 2], k.points[i * 2 + 1])
            }
        }
        requestState()
    }

    /** Fills the mark's discs from (x0, y0) to (x1, y1) on the grid. */
    private fun stampCutOut(st: CutOutState, mode: Int, radius: Float, x0: Float, y0: Float, x1: Float, y1: Float) {
        val n = com.yume.app.ai.CutOut.N
        val sx = n.toFloat() / engine.width
        val sy = n.toFloat() / engine.height
        val rx = max(0.6f, radius * sx)
        val ry = max(0.6f, radius * sy)
        val steps = max(1, (hypot((x1 - x0) * sx, (y1 - y0) * sy) / (min(rx, ry) * 0.5f)).toInt())
        for (k in 0..steps) {
            val t = k.toFloat() / steps
            val cx = (x0 + (x1 - x0) * t) * sx
            val cy = (y0 + (y1 - y0) * t) * sy
            val gx0 = max(0, (cx - rx).toInt())
            val gx1 = min(n - 1, (cx + rx).toInt())
            val gy0 = max(0, (cy - ry).toInt())
            val gy1 = min(n - 1, (cy + ry).toInt())
            for (gy in gy0..gy1) for (gx in gx0..gx1) {
                val dx = (gx + 0.5f - cx) / rx
                val dy = (gy + 0.5f - cy) / ry
                if (dx * dx + dy * dy <= 1f) st.hints[gy * n + gx] = mode.toByte()
            }
        }
        requestState()
    }

    /** The marks to draw over the canvas: (mode, radius, points) in document px. */
    fun cutOutMarks(): List<CutOutStroke>? = cutOut?.strokes?.toList()

    /** Harness: the refined matte now (null until ready). */
    fun cutOutMatteForTest(): FloatArray? = cutOut?.refined
    fun cutOutPhaseForTest(): CutOutPhase = cutOutPhase

    // ----------------------------------------------------------- masks

    fun addLayerMask() = post {
        val layer = engine.activeLayer ?: return@post
        val before = engine.snapshotState()
        if (engine.addMask(layer)) {
            pushStructural(before, "Add layer mask", EditKind.LayerMask)
        }
    }

    fun removeLayerMask() = post {
        val layer = engine.activeLayer ?: return@post
        if (!layer.hasMask) return@post
        val before = engine.snapshotState()
        engine.removeMask(layer)
        pushStructural(before, "Remove layer mask", EditKind.LayerMask)
    }

    fun toggleEditMask() = post {
        val layer = engine.activeLayer ?: return@post
        if (!layer.hasMask) return@post
        layer.editMask = !layer.editMask
        layer.touch()
        requestState()
    }

    fun toggleMaskEnabled() = post {
        val layer = engine.activeLayer ?: return@post
        if (!layer.hasMask) return@post
        layer.maskEnabled = !layer.maskEnabled
        layer.touch()
        touchProperties()
        engine.markLayerDirty(layer)
        requestState()
    }

    // ---------------------------------------------------------- groups

    /** Wraps the active layer in a group, or focuses the group it is in. */
    fun groupActiveLayer() = post {
        val id = engine.activeLayer?.id ?: return@post
        val before = engine.snapshotState()
        if (engine.groupLayer(id) != null) {
            pushStructural(before, "Group layer", EditKind.LayerOrder)
        }
    }

    fun ungroupActive() = post {
        val gid = engine.activeGroupId.takeIf { it != 0L }
            ?: engine.activeLayer?.groupId ?: 0L
        if (gid == 0L) return@post
        val before = engine.snapshotState()
        if (engine.ungroup(gid)) pushStructural(before, "Ungroup", EditKind.LayerOrder)
    }

    fun setGroupOpacity(id: Long, value: Float) = post {
        engine.groupById(id)?.let {
            beginPropertyEdit(id, "Group opacity")
            it.opacity = value.coerceIn(0f, 1f)
            touchProperties()
            engine.markGroupDirty(id)
            requestState()
        }
    }

    fun setGroupBlend(id: Long, blend: LayerBlend) = post {
        engine.groupById(id)?.let {
            it.blend = blend
            touchProperties()
            engine.markGroupDirty(id)
            requestState()
        }
    }

    fun toggleGroupVisibility(id: Long) = post {
        engine.groupById(id)?.let {
            it.visible = !it.visible
            touchProperties()
            engine.markGroupDirty(id)
            requestState()
        }
    }

    fun toggleGroupLock(id: Long) = post {
        engine.groupById(id)?.let {
            it.locked = !it.locked
            touchProperties()
            requestState()
        }
    }

    fun toggleGroupExpanded(id: Long) = post {
        engine.groupById(id)?.let {
            it.expanded = !it.expanded
            touchProperties()
            requestState()
        }
    }

    fun renameGroup(id: Long, name: String) = post {
        engine.groupById(id)?.let {
            it.name = name.ifBlank { "Group" }
            touchProperties()
            requestState()
        }
    }

    /** Shows only the active layer, or everything if it is already isolated. */
    fun toggleSoloLayer() = post {
        val id = engine.activeLayer?.id ?: return@post
        engine.setSoloLayer(if (engine.soloLayerId == id) null else id)
        requestState()
    }

    fun renameLayer(id: Long, name: String) = post {
        engine.layerById(id)?.let {
            it.name = name.ifBlank { "Layer" }
            touchProperties()
            requestState()
        }
    }

    /** Moves a layer to an absolute position in the stack (engine order). */
    fun moveLayerTo(id: Long, targetIndex: Int, groupId: Long? = null) = post {
        val from = engine.indexOf(id)
        if (from < 0) return@post
        val to = targetIndex.coerceIn(0, engine.layers.size - 1)
        val layer = engine.layers[from]
        if (from == to && (groupId == null || layer.groupId == groupId)) return@post
        val before = engine.snapshotState()
        val oldGroup = layer.groupId
        if (groupId != null) engine.moveLayerInto(from, to, groupId) else engine.moveLayer(from, to)
        val label = when {
            groupId == null || groupId == oldGroup -> "Reorder layers"
            groupId != 0L -> "Move into group"
            else -> "Move out of group"
        }
        pushStructural(before, label, EditKind.LayerOrder)
    }

    /** Moves a layer one slot up (delta > 0) or down in the stack. */
    fun nudgeLayer(id: Long, delta: Int) = post {
        val from = engine.indexOf(id)
        if (from < 0) return@post
        val to = (from + delta).coerceIn(0, engine.layers.size - 1)
        if (from == to) return@post
        val before = engine.snapshotState()
        engine.moveLayer(from, to)
        pushStructural(before, "Reorder layers", EditKind.LayerOrder)
    }

    fun setBackgroundColor(value: Int) = post {
        engine.backgroundColor = value
        touchProperties()
        engine.markDirtyAll()
        requestState()
    }

    fun setSymmetry(x: Boolean, y: Boolean) = post {
        engine.symmetryX = x
        engine.symmetryY = y
        touchProperties()
        requestState()
    }

    fun setSymmetryLocked(value: Boolean) = post {
        engine.symmetryLocked = value
        touchProperties()
        requestState()
    }

    fun centerSymmetry() = post {
        engine.symmetryXPos = engine.width / 2f
        engine.symmetryYPos = engine.height / 2f
        touchProperties()
        requestState()
    }

    fun setFingerPainting(value: Boolean) {
        fingerPaint = value
        requestState()
    }

    /**
     * Allocates the big scratch surfaces up front so the first stroke or the
     * first adjustment does not allocate them inside a gesture. Called when a
     * document opens and when a painting tool is picked.
     */
    fun warmup() = post {
        engine.reserveScratch()
        painter.preallocate()
    }

    /**
     * Debug switch (debuggable builds only): documents created or opened from
     * now on store their pixels as sparse tiles. The open document keeps the
     * storage it was loaded with, because the engine captures the mode when the
     * store is created.
     */
    fun setSparseLayers(value: Boolean) = post {
        TileStoreConfig.useSparseLayers = value
        onMessage?.invoke(
            if (value) "Sparse layers on for documents opened from now on"
            else "Sparse layers off for documents opened from now on"
        )
        requestState()
    }

    fun chooseSelectionShape(shape: SelectionShape) {
        selectionShape = shape
        requestState()
    }

    fun chooseSelectionOp(op: SelectionOp) {
        selectionOp = op
        requestState()
    }

    fun selectAll() = post {
        engine.selectAll()
        requestState()
    }

    fun clearSelection() = post {
        engine.clearSelection()
        requestState()
    }

    fun invertSelection() = post {
        engine.invertSelection()
        requestState()
    }

    // ------------------------------------------------------ copy and paste

    /** Copies the selection (or the whole layer) of the active layer. */
    fun copy() = post { working { copyWork(merged = false, cut = false) } }

    /** Copies what is visible (every layer, flattened) in the selection. */
    fun copyMerged() = post { working { copyWork(merged = true, cut = false) } }

    /** Copies the selection of the active layer, then clears it. */
    fun cut() = post { working { copyWork(merged = false, cut = true) } }

    /** Pastes the clipboard as a new layer and picks it up to place. */
    fun paste() = post { working { pasteWork() } }

    /** [paste], then the transform tool so the pasted layer can be placed (UI thread). */
    fun pasteToPlace() {
        paste()
        chooseTool(Tool.Transform)
    }

    private fun copyWork(merged: Boolean, cut: Boolean): Boolean {
        if (transform != null) commitTransformInternalWork()
        val layer = engine.activeLayer
        if (!merged) {
            if (layer == null) return false
            if (layer.editMask && layer.hasMask) {
                onMessage?.invoke("Copy takes the layer’s pixels: switch off mask editing first.")
                return false
            }
            if (cut && !editable(layer)) {
                onMessage?.invoke("This layer is locked.")
                return false
            }
        }
        val sel = engine.selection?.takeIf { !it.isEmpty }
        val area = if (merged) Rect(0, 0, engine.width, engine.height) else editBounds(layer!!.tiles)
        if (sel != null && !area.intersect(sel.bounds)) area.setEmpty()
        if (area.isEmpty) {
            onMessage?.invoke("Nothing to copy here.")
            return false
        }
        val bytes = area.width().toLong() * area.height() * 4L
        if (bytes > clipboardMaxBytes()) {
            onMessage?.invoke("That is too big to copy (${MemoryBudget.formatMb(bytes)}). Select a smaller area.")
            return false
        }
        val out = try {
            Bitmap.createBitmap(area.width(), area.height(), Bitmap.Config.ARGB_8888)
        } catch (e: OutOfMemoryError) {
            onMessage?.invoke("Not enough memory to copy that.")
            return false
        }
        if (merged) engine.readFlattened(area, out) else layer!!.tiles.readRectInto(area, out)
        if (sel != null) {
            // Only the selected pixels: clear what lies outside the selection.
            val outside = Region(area)
            outside.op(sel, Region.Op.DIFFERENCE)
            if (!outside.isEmpty) {
                val c = Canvas(out)
                c.translate(-area.left.toFloat(), -area.top.toFloat())
                c.clipPath(SelectionUtil.regionFillPath(outside))
                c.drawColor(0, BlendMode.CLEAR)
            }
        }
        if (isClear(out)) {
            out.recycle()
            onMessage?.invoke("Nothing to copy here.")
            return false
        }
        PixelClipboard.set(out, area.left, area.top)
        if (cut) {
            val store = layer!!.tiles
            val capture = TileOps.capture(store, area)
            store.withWriteCanvas(area) { c ->
                if (sel != null) c.clipPath(SelectionUtil.regionFillPath(sel))
                c.drawColor(0, BlendMode.CLEAR)
            }
            store.pruneEmptyTiles(area)
            engine.makeTilePatch(layer, capture, area, "Cut", EditKind.LayerClear)?.let { history.push(it) }
            layer.touch()
            engine.markDirty(area)
        }
        onMessage?.invoke(if (cut) "Cut" else if (merged) "Copied (all layers)" else "Copied")
        requestState()
        return true
    }

    private fun isClear(bmp: Bitmap): Boolean {
        val w = bmp.width
        val row = IntArray(w)
        for (y in 0 until bmp.height) {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            for (v in row) if (v ushr 24 != 0) return false
        }
        return true
    }

    /** The largest copy the clipboard holds: a quarter of the canvas budget, at most 512 MB. */
    private fun clipboardMaxBytes(): Long =
        minOf(MemoryBudget.canvasBudget / 4, 512L * 1024L * 1024L)

    private fun pasteWork() {
        val clip = PixelClipboard.bitmap
        if (clip == null || clip.isRecycled) {
            onMessage?.invoke("Copy something first.")
            return
        }
        if (transform != null) commitTransformInternalWork()
        if (!MemoryBudget.fitsDocument(engine.width, engine.height, engine.layers.size + 1)) {
            onMessage?.invoke(MemoryBudget.documentRefusal(engine.width, engine.height, engine.layers.size + 1))
            return
        }
        val w = engine.width
        val h = engine.height
        // Where it was copied from when that spot is inside this canvas (the
        // same artwork); otherwise centred, shrunk to fit when it is bigger.
        val dst = RectF()
        if (PixelClipboard.left >= 0 && PixelClipboard.top >= 0 &&
            PixelClipboard.left + clip.width <= w && PixelClipboard.top + clip.height <= h
        ) {
            dst.set(
                PixelClipboard.left.toFloat(), PixelClipboard.top.toFloat(),
                (PixelClipboard.left + clip.width).toFloat(), (PixelClipboard.top + clip.height).toFloat()
            )
        } else {
            val scale = min(1f, min(w.toFloat() / clip.width, h.toFloat() / clip.height))
            val cw = clip.width * scale
            val ch = clip.height * scale
            dst.set((w - cw) / 2f, (h - ch) / 2f, (w + cw) / 2f, (h + ch) / 2f)
        }
        val before = engine.snapshotState()
        val layer = engine.newLayer(name = "Pasted", at = engine.activeIndex + 1)
        val bounds = Rect(
            kotlin.math.floor(dst.left).toInt(), kotlin.math.floor(dst.top).toInt(),
            kotlin.math.ceil(dst.right).toInt(), kotlin.math.ceil(dst.bottom).toInt()
        )
        bounds.intersect(0, 0, w, h)
        layer.tiles.withWriteCanvas(bounds) { c ->
            c.drawBitmap(clip, null, dst, Paint(Paint.FILTER_BITMAP_FLAG))
        }
        engine.markDirtyAll()
        pushStructural(before, "Paste", EditKind.LayerAdd)
        // Picked up whole, ready to move: the selection belonged to the copy.
        engine.clearSelection()
        if (tool == Tool.Transform) startTransform()
        requestState()
    }

    fun undo() = post { doUndo() }

    fun redo() = post { doRedo() }

    private fun doUndo() = working { doUndoWork() }

    private fun doUndoWork() {
        // The 3D panel is open: undo is the scene's, the painting is untouched.
        if (sceneEditing) {
            sceneUndoInternal()
            return
        }
        if (dropLiveStroke()) return
        // The open text is closed first: undo then takes back what was made of it.
        if (text.editing && !text.commit()) {
            requestState()
            return
        }
        if (inserting) {
            cancelInsertInternal()
            return
        }
        if (cuttingOut) {
            cancelCutOutInternal()
            return
        }
        if (editShape != null) {
            cancelEditShapeInternal()
            return
        }
        if (transform != null) cancelTransformInternal()
        cancelAdjustmentInternal()
        val action = history.peekUndo() ?: return
        if (!ensureHistoryBudget(action, undo = true)) return
        if (history.undo(engine)) {
            // Pixel edits mark exactly the tiles they put back; only layer
            // structure changes need the whole canvas recomposited (at 16K
            // that is 4096 tiles, many of them read from disk).
            if (!marksOwnDamage(action)) engine.markDirtyAll()
            requestState()
        }
    }

    /**
     * Undo while a stroke is still being painted (a big brush trailing the
     * pen, or a finger still down): the stroke itself is what goes. Its
     * painted part is put back and its unpainted points then do nothing
     * (the painter is no longer active). Undoing the step before it instead
     * restored old pixels under the half-painted stroke, which went on
     * painting over them: a garbled canvas.
     */
    private fun dropLiveStroke(): Boolean {
        if (!painter.isActive) return false
        handle(InputEvent.CancelStroke)
        requestState()
        return true
    }

    private fun doRedo() = working {
        // The 3D panel is open: redo is the scene's.
        if (sceneEditing) sceneRedoInternal() else doRedoWork()
    }

    private fun doRedoWork() {
        // Redoing under a half-painted stroke would mix the two.
        if (painter.isActive) return
        text.commit()
        if (inserting) {
            cancelInsertInternal()
            return
        }
        if (cuttingOut) {
            cancelCutOutInternal()
            return
        }
        val action = history.peekRedo() ?: return
        if (!ensureHistoryBudget(action, undo = false)) return
        if (history.redo(engine)) {
            if (!marksOwnDamage(action)) engine.markDirtyAll()
            requestState()
        }
    }

    /** True for steps whose undo / redo marks exactly the area it changes. */
    private fun marksOwnDamage(action: HistoryAction): Boolean = when (action) {
        is TilePixelAction, is PixelAction -> true
        is GroupAction -> action.actions.all { marksOwnDamage(it) }
        else -> false
    }

    /**
     * Refuses a history step that would have to decode more layers than the
     * budget allows, instead of letting the render thread run out of memory.
     */
    private fun ensureHistoryBudget(action: HistoryAction, undo: Boolean): Boolean {
        val target = if (undo) action.undoState() else action.redoState()
        if (target != null) {
            if (engine.canAffordState(target)) return true
            val extra = (engine.stateBitmapNeed(target) - engine.visibleBitmapNeed())
                .coerceAtLeast(1)
            onMessage?.invoke(MemoryBudget.decodeRefusal(engine.width, engine.height, extra))
            return false
        }
        val extra = when (action) {
            is PixelAction -> {
                val layer = engine.layerById(action.layerId)
                var n = 0
                if (layer != null && !layer.isResident) n++
                if (action.mask && layer != null && !layer.maskResident) n++
                n
            }
            is TilePixelAction -> {
                val layer = engine.layerById(action.layerId)
                var n = 0
                if (layer != null && !layer.isResident) n++
                if (action.mask && layer != null && !layer.maskResident) n++
                n
            }
            is MergeAction -> engine.mergeCost(action.upperId)
            else -> 0
        }
        if (extra == 0 || engine.canAfford(extra)) return true
        onMessage?.invoke(MemoryBudget.decodeRefusal(engine.width, engine.height, extra))
        return false
    }

    /** Conservative check for jump/delete, which may visit many states. */
    private fun historyFits(): Boolean {
        // Sparse states hold tiles, not full-canvas bitmaps.
        if (engine.compositeIsSparse) return true
        val need = history.maxStateBitmapNeed(engine)
        if (MemoryBudget.fitsBitmaps(engine.width, engine.height, need)) return true
        val extra = (need - engine.visibleBitmapNeed()).coerceAtLeast(1)
        onMessage?.invoke(MemoryBudget.decodeRefusal(engine.width, engine.height, extra))
        return false
    }

    // ------------------------------------------------------------- history

    fun revertHistory(index: Int) = post {
        if (transform != null) cancelTransformInternal()
        text.commit()
        cancelAdjustmentInternal()
        if (!historyFits()) return@post
        history.revertTo(engine, index + 1)
        engine.markDirtyAll()
        requestState()
    }

    fun deleteHistoryAt(index: Int) = post {
        if (transform != null) transform = null
        text.commit()
        cancelAdjustmentInternal()
        if (!historyFits()) return@post
        history.deleteAt(engine, index)
        engine.markDirtyAll()
        requestState()
    }

    fun clearHistory() = post {
        history.clear()
        requestState()
    }

    // -------------------------------------------------------- adjustments

    /**
     * Document region an adjustment can change. A transparent store only has
     * content inside its non-empty bounds; a mask (default opaque) covers the
     * whole canvas, because every untouched pixel is opaque white.
     */
    private fun editBounds(store: TileStore): Rect {
        val full = Rect(0, 0, engine.width, engine.height)
        if (!store.isSparse || store.defaultPixel != 0) return full
        val b = store.nonEmptyBounds()
        if (!b.intersect(0, 0, engine.width, engine.height)) return Rect()
        return b
    }

    /** Largest blur halo a preview or a bake can reach (3 passes x 24 px). */
    private val blurHalo = 3 * 24 + 2
    private val MOTION_MAX_RADIUS = 48

    private fun growBounds(r: Rect, by: Int): Rect {
        val out = Rect(r)
        out.left = max(0, out.left - by)
        out.top = max(0, out.top - by)
        out.right = min(engine.width, out.right + by)
        out.bottom = min(engine.height, out.bottom + by)
        return out
    }

    /** Applies [block] per tile over the store's content and records it. */
    private fun pixelEdit(layer: Layer, label: String, block: (Bitmap) -> Unit) {
        val store = layer.paintStore
        val bounds = editBounds(store)
        if (bounds.isEmpty) {
            requestState()
            return
        }
        val capture = TileOps.capture(store, bounds)
        val done = cancellable({
            capture.restore()
            capture.release()
            engine.markDirtyAll()
        }) {
            TileOps.forEachTile(store, bounds, 0) { patch, pad, tile ->
                block(patch)
                TileOps.writePart(store, patch, pad, tile)
            }
        }
        if (!done) return
        engine.makeTilePatch(layer, capture, bounds, label, EditKind.Adjust)?.let { history.push(it) }
        layer.touch()
        engine.markDirtyAll()
        requestState()
    }

    /**
     * Live preview requests are coalesced: the UI only records the latest
     * value and the render loop picks it up once per frame. Without this a
     * slider drag floods the queue with expensive proxy rebuilds.
     */
    fun previewAdjustment(kind: AdjustmentKind, amount: Float) {
        pendingPreviewKind = kind
        pendingPreviewAmount = amount
        hasPendingPreview = true
        wakeListener?.invoke()
    }

    /** Called on the render thread once per frame. */
    fun consumePendingPreview(): Boolean {
        val insertBusy = tickInsert()
        if (!hasPendingPreview) return insertBusy
        // A Cancel or Apply asked for before this preview has not run yet:
        // it goes first (next frame), or it would undo this preview.
        if (queuedEnds.get() > 0) return true
        hasPendingPreview = false
        val kind = pendingPreviewKind ?: return false
        // The first preview of a big layer builds its small copy: that shows
        // the working card like any other slow step.
        workSince = android.os.SystemClock.uptimeMillis()
        try {
            if (kind.isEffect) {
                // Effects can take a while: the working card's Cancel (and the
                // panel's) stops the preview and drops the adjustment.
                previewRunning = true
                cancellable({ cancelAdjustmentInternal() }) {
                    armedForTest?.invoke()
                    applyPreviewInternal(kind, pendingPreviewAmount)
                }
            } else {
                applyPreviewInternal(kind, pendingPreviewAmount)
            }
        } finally {
            previewRunning = false
            workSince = 0L
        }
        return true
    }

    /** An effect preview is being made on the render thread now. */
    @Volatile private var previewRunning = false

    /** Harness: runs once an effect preview or a material can be cancelled. */
    @Volatile var armedForTest: (() -> Unit)? = null

    /** Harness: the adjustment pending now, or null. */
    fun pendingAdjustForTest(): AdjustmentKind? = adjustKind

    /** The layer a pending preview belongs to (not whatever is active later). */
    private var adjustLayer: Layer? = null

    /** Blocks drawing tools while a preview is pending; true when blocked. */
    private fun blockedByPreview(): Boolean {
        if (adjusting) {
            onMessage?.invoke("Apply or cancel the adjustment preview first (Effects).")
            return true
        }
        if (cuttingOut) {
            onMessage?.invoke("Apply or cancel the background removal first (Effects).")
            return true
        }
        val k = insertKind ?: insertRequested ?: return false
        onMessage?.invoke("Apply or cancel the ${k.label.lowercase()} preview first (Effects).")
        return true
    }

    private fun applyPreviewInternal(kind: AdjustmentKind, amount: Float) {
        // One preview at a time: a pending insert goes.
        if (inserting) cancelInsertInternal()
        if (cuttingOut) cancelCutOutInternal()
        text.commit()
        val layer = (if (adjusting) adjustLayer?.takeIf { engine.layers.contains(it) } else null)
            ?: engine.activeLayer ?: return
        if (!adjusting) {
            adjustLayer = layer
            dropEffectBase()
        }
        if (!editable(layer)) return
        val store = layer.paintStore
        if (!adjusting) {
            // A blur writes up to 3 * radius past the content and reads another
            // 3 * radius beyond that, so the snapshot has to cover the widest
            // halo any amount can produce, while the bake only writes the inner
            // region. Outside the snapshot a tile reads as the store default,
            // which is correct there because the content really is empty.
            val base = editBounds(store)
            if (base.isEmpty) return
            val halo = haloOf(kind)
            adjustWork = if (halo > 0) growBounds(base, halo) else base
            adjustBounds = if (halo > 0) growBounds(base, halo * 2) else base
            // Sparse layers are not copied here: a preview never touches the
            // layer, so the undo copy is taken when Apply bakes it. (Copying a
            // painted 16K layer first made every preview start with a wait.)
            var px = base.width().toLong() * base.height()
            if (adjustAllLayers) {
                for (other in engine.layers) {
                    if (other === layer || !other.visible || !editable(other)) continue
                    val ob = editBounds(other.paintStore)
                    px += ob.width().toLong() * ob.height()
                }
            }
            adjustPixels = px
            if (adjustSnapshot == null && !store.isSparse) {
                adjustSnapshot = store.readRect(Rect(0, 0, engine.width, engine.height))
            }
        }
        val snapshot = adjustSnapshot
        if (!store.isSparse && snapshot == null) return
        adjustKind = kind
        adjustAmount = amount

        val preview = when (kind) {
            AdjustmentKind.Hue -> LayerPreview(
                previewTarget(layer),
                ColorMatrixColorFilter(Adjustments.hsvMatrix(amount, 1f, 1f)),
                null
            )
            AdjustmentKind.Saturation -> LayerPreview(
                previewTarget(layer),
                ColorMatrixColorFilter(Adjustments.hsvMatrix(0f, 1f + amount, 1f)),
                null
            )
            AdjustmentKind.Brightness -> LayerPreview(
                previewTarget(layer),
                ColorMatrixColorFilter(Adjustments.hsvMatrix(0f, 1f, 1f + amount)),
                null
            )
            AdjustmentKind.Blur -> {
                // Sparse layers build the proxy from their tiles, so no
                // canvas-sized snapshot is needed for the live preview.
                val proxy = gpuPreview(store, snapshot, kind, amount)
                    ?: if (store.isSparse) blurProxyFromStore(store, amount)
                    else Adjustments.blurProxyInto(snapshot!!, amount, adjustProxy)
                adjustProxy = proxy
                LayerPreview(layer.id, null, proxy)
            }
            // Sharpen and motion blur preview on the GPU (a reduced copy:
            // close, while Apply bakes the exact CPU kernels). Without a GPU,
            // and for noise (grain at preview size would mislead), no preview.
            AdjustmentKind.Sharpen, AdjustmentKind.MotionBlur, AdjustmentKind.Noise ->
                gpuPreview(store, snapshot, kind, amount)?.let { proxy ->
                    adjustProxy = proxy
                    LayerPreview(layer.id, null, proxy)
                }
            AdjustmentKind.Curves, AdjustmentKind.Levels, AdjustmentKind.ColorBalance,
            AdjustmentKind.GradientMap, AdjustmentKind.Posterize, AdjustmentKind.Threshold -> {
                val lut = toneLut ?: return
                val proxy = toneProxy(store, snapshot, lut)
                adjustProxy = proxy
                LayerPreview(layer.id, null, proxy)
            }
            AdjustmentKind.Bloom,
            AdjustmentKind.Glitch,
            AdjustmentKind.Halftone,
            AdjustmentKind.Aberration,
            AdjustmentKind.Mosaic,
            AdjustmentKind.LineArt,
            AdjustmentKind.Glow,
            AdjustmentKind.LensFlare,
            AdjustmentKind.Clouds,
            AdjustmentKind.Anime ->
                effectPreview(store, snapshot, kind, amount)?.let { proxy ->
                    adjustProxy = proxy
                    LayerPreview(layer.id, null, proxy)
                }
        }
        engine.applyPreview(preview)
        requestState()
    }

    /** The lookup table the tone adjustments (curves, levels, ...) preview and bake. */
    @Volatile var toneLut: ToneLut? = null
        private set

    /** Live preview of a tone adjustment built by the panel's editor. */
    fun previewTone(kind: AdjustmentKind, lut: ToneLut) {
        toneLut = lut
        previewAdjustment(kind, 1f)
    }

    /**
     * Reduced-resolution copy of the layer with the tone table applied, for
     * the live preview: at most 2048 px on its long edge, so an 8K layer never
     * needs a full-size working copy while the user drags a curve.
     */
    private fun toneProxy(store: TileStore, snapshot: Bitmap?, lut: ToneLut): Bitmap {
        val scale = minOf(1f, 2048f / maxOf(engine.width, engine.height))
        val w = max(1, (engine.width * scale).toInt())
        val h = max(1, (engine.height * scale).toInt())
        val reuse = adjustProxy
        val small = if (reuse != null && !reuse.isRecycled && reuse.width == w && reuse.height == h) reuse
        else Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(small)
        c.drawColor(0, BlendMode.CLEAR)
        val p = Paint(Paint.FILTER_BITMAP_FLAG)
        if (snapshot != null) {
            c.drawBitmap(snapshot, null, RectF(0f, 0f, w.toFloat(), h.toFloat()), p)
        } else {
            val save = c.save()
            c.scale(w.toFloat() / engine.width, h.toFloat() / engine.height)
            store.drawInto(c, p)
            c.restoreToCount(save)
        }
        lut.apply(small)
        return small
    }

    /**
     * A filter preview made on the GPU: [kind] at [amount] applied to a small
     * copy of the layer (quarter size for blur, at most 2048 px otherwise).
     * The copy is made once per adjustment; each slider move is one GPU pass.
     * Null when the GPU is not usable (the caller falls back).
     */
    private fun gpuPreview(store: TileStore, snapshot: Bitmap?, kind: AdjustmentKind, amount: Float): Bitmap? {
        if (android.os.Build.VERSION.SDK_INT < 33 || !GpuFilter.available) return null
        // One small copy serves every filter, so switching between them
        // does not rebuild it.
        val scale = minOf(1f, 2048f / maxOf(engine.width, engine.height))
        val w = max(1, (engine.width * scale).toInt())
        val h = max(1, (engine.height * scale).toInt())
        var base = adjustBase
        if (base == null || base.isRecycled || base.width != w || base.height != h) {
            base?.recycle()
            if (snapshot == null && !store.isSparse) return null
            base = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(base)
            val p = Paint(Paint.FILTER_BITMAP_FLAG)
            if (snapshot != null) {
                c.drawBitmap(snapshot, null, RectF(0f, 0f, w.toFloat(), h.toFloat()), p)
            } else {
                val save = c.save()
                c.scale(w.toFloat() / engine.width, h.toFloat() / engine.height)
                store.drawInto(c, p)
                c.restoreToCount(save)
            }
            adjustBase = base
            adjustBaseKind = kind
        }
        val px = w.toFloat() / engine.width
        // A shader that does not build on this GPU means no GPU preview.
        val effect = try { when (kind) {
            AdjustmentKind.Blur -> GpuFilter.blurEffect((amount * 24f).toInt().coerceIn(1, 24), px)
            AdjustmentKind.Sharpen -> GpuFilter.sharpenEffect(amount.coerceIn(0f, 1f) * 2f)
            AdjustmentKind.MotionBlur ->
                GpuFilter.motionEffect(amount.coerceIn(0f, 1f) * MOTION_MAX_RADIUS * px, motionAngle)
            AdjustmentKind.Noise ->
                GpuFilter.noiseEffect((amount.coerceIn(0f, 1f) * 90f).toInt().coerceIn(1, 120) / 255f)
            else -> return null
        } } catch (t: IllegalArgumentException) {
            android.util.Log.w("YumeGpu", "preview shader failed", t)
            return null
        }
        val out = GpuFilter.apply(base, effect) ?: return null
        val reuse = adjustProxy
        val proxy = if (reuse != null && !reuse.isRecycled && reuse.width == w && reuse.height == h) reuse
        else Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(proxy).drawBitmap(out, 0f, 0f, Paint().apply { blendMode = BlendMode.SRC })
        out.recycle()
        return proxy
    }

    /** Small unfiltered copy of the layer the effect previews run on (at most 1024 px). */
    private var effectBase: Bitmap? = null

    /** Harness: the current preview picture (effects), or null. */
    fun previewProxyForTest(): Bitmap? = adjustProxy

    /**
     * An effect's preview: the same kernel as Apply, on a copy of the layer
     * at most 1024 px across, with its distances scaled to match.
     */
    private fun effectPreview(store: TileStore, snapshot: Bitmap?, kind: AdjustmentKind, amount: Float): Bitmap? {
        val scale = minOf(1f, 1024f / maxOf(engine.width, engine.height))
        val w = max(1, (engine.width * scale).toInt())
        val h = max(1, (engine.height * scale).toInt())
        var base = effectBase
        if (base == null || base.isRecycled || base.width != w || base.height != h) {
            base?.recycle()
            if (snapshot == null && !store.isSparse) return null
            base = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(base)
            val p = Paint(Paint.FILTER_BITMAP_FLAG)
            if (snapshot != null) {
                c.drawBitmap(snapshot, null, RectF(0f, 0f, w.toFloat(), h.toFloat()), p)
            } else {
                val save = c.save()
                c.scale(w.toFloat() / engine.width, h.toFloat() / engine.height)
                store.drawInto(c, p)
                c.restoreToCount(save)
            }
            effectBase = base
        }
        val reuse = adjustProxy
        val proxy = if (reuse != null && !reuse.isRecycled && reuse.width == w && reuse.height == h) reuse
        else Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val pc = Canvas(proxy)
        val src = Paint().apply { blendMode = BlendMode.SRC }
        pc.drawBitmap(base, 0f, 0f, src)
        try {
            runEffect(kind, w, h, Rect(0, 0, w, h), amount, Kernels.bitmapSource(base)) { r, bmp ->
                pc.drawBitmap(bmp, r.left.toFloat(), r.top.toFloat(), src)
            }
        } catch (t: Throwable) {
            if (proxy !== reuse) proxy.recycle()
            throw t
        }
        return proxy
    }

    private fun runEffect(
        kind: AdjustmentKind, w: Int, h: Int, bounds: Rect, amount: Float,
        source: Kernels.Source, write: (Rect, Bitmap) -> Unit
    ) = Kernels.effect(kind, w, h, bounds, amount, effectParams(kind), source, write)

    /** Each effect's extra settings (see [EffectSettings]), kept for the session. */
    private val effectParamsByKind = java.util.concurrent.ConcurrentHashMap<AdjustmentKind, FloatArray>()

    fun effectParams(kind: AdjustmentKind): FloatArray =
        effectParamsByKind.getOrPut(kind) { EffectSettings.defaults(kind) }

    /** Changes one of [kind]'s settings; the live preview follows on its next update. */
    fun setEffectParam(kind: AdjustmentKind, index: Int, value: Float) {
        val next = effectParams(kind).copyOf()
        if (index !in next.indices) return
        next[index] = value
        effectParamsByKind[kind] = next
        requestState()
    }

    /**
     * Quarter-resolution blurred copy of a tile store, used as the live blur
     * preview. Built from the layer's own tiles so the document is never
     * materialised. The compositor stretches it over the whole canvas.
     */
    private fun blurProxyFromStore(store: TileStore, amount: Float): Bitmap {
        val w = max(1, engine.width / 4)
        val h = max(1, engine.height / 4)
        val reuse = adjustProxy
        val small = if (reuse != null && !reuse.isRecycled &&
            reuse.width == w && reuse.height == h
        ) {
            reuse
        } else {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        }
        val c = Canvas(small)
        c.drawColor(0, BlendMode.CLEAR)
        val p = Paint(Paint.FILTER_BITMAP_FLAG)
        val ts = store.tileSize
        store.forEachTileIn(Rect(0, 0, engine.width, engine.height)) { tx, ty, tile ->
            val x0 = tx * ts * 0.25f
            val y0 = ty * ts * 0.25f
            c.drawBitmap(
                tile, null,
                RectF(x0, y0, x0 + tile.width * 0.25f, y0 + tile.height * 0.25f),
                p
            )
        }
        Adjustments.blur(small, (amount * 24f * 0.25f).toInt().coerceIn(1, 10))
        return small
    }

    private var bakeWrites = 0

    /**
     * Keeps the tile cache near its budget while a big bake writes: written
     * tiles go to disk here, under the working card, instead of all at once
     * on the first frame after Apply (at 16K that was one frame of ~17 s).
     */
    private fun bakeSafePoint() {
        if (++bakeWrites % 32 == 0) TileCache.active?.safePoint()
    }

    /** Adjustments whose bake captures each tile just before writing it. */
    private fun lazyCapture(kind: AdjustmentKind): Boolean =
        kind == AdjustmentKind.Sharpen || kind == AdjustmentKind.MotionBlur || kind.isEffect

    private fun previewTarget(layer: Layer): Long =
        if (adjustAllLayers) LayerPreview.ALL_LAYERS else layer.id

    private fun commitAdjustmentInternal(dropQueued: Boolean = true) = working { commitAdjustmentInternalWork(dropQueued) }

    private fun commitAdjustmentInternalWork(dropQueued: Boolean = true) {
        if (dropQueued) hasPendingPreview = false
        dropEffectBase()
        val layer = adjustLayer?.takeIf { engine.layers.contains(it) } ?: engine.activeLayer
        adjustLayer = null
        val dense = adjustSnapshot
        val eager = adjustCapture
        val bounds = Rect(adjustBounds)
        val kind = adjustKind
        val amount = adjustAmount
        engine.applyPreview(null)
        adjustProxy?.recycle()
        adjustProxy = null
        adjustBase?.recycle()
        adjustBase = null
        adjustBaseKind = null
        adjustSnapshot = null
        adjustCapture = null
        adjustKind = null
        adjustWork.setEmpty()
        if (layer == null || kind == null) {
            requestState()
            return
        }
        val work = if (adjustWork.isEmpty) bounds else Rect(adjustWork)
        val pixels = adjustPixels
        adjustPixels = 0L
        adjustAmount = amount
        val startedAt = android.os.SystemClock.uptimeMillis()
        adjustPixels = pixels
        workEtaMs = (adjustEstimateSeconds(kind) * 1000f).toLong()
        adjustPixels = 0L
        // The undo copy of the layer, taken now that it is really needed. The
        // chunked kernels fill it as they write, so tiles they leave alone
        // (empty, flat) are never copied.
        val capture = eager ?: if (dense == null && layer.paintStore.isSparse) {
            if (lazyCapture(kind)) TileCapture(layer.paintStore) else TileOps.capture(layer.paintStore, bounds)
        } else null
        val actions = ArrayList<HistoryAction>()
        var inFlight: TileCapture? = capture
        val baked = cancellable({
            // The layer being baked goes back from its capture; finished
            // layers are undone.
            inFlight?.let {
                it.restore()
                it.release()
            }
            for (a in actions.asReversed()) {
                a.undo(engine)
                history.discard(a)
            }
            engine.markDirtyAll()
        }) {
        bakeAdjustment(layer, capture, dense, bounds, work, kind, amount)?.let { actions.add(it) }
        inFlight = null
        layer.touch()
        if (adjustAllLayers) {
            // Same adjustment on every other visible, unlocked layer, each from
            // its own pre-edit snapshot; all of it is one undo step.
            val full = Rect(0, 0, engine.width, engine.height)
            val halo = haloOf(kind)
            for (other in engine.layers) {
                if (other === layer || !other.visible || !editable(other)) continue
                val store = other.paintStore
                val base = editBounds(store)
                if (base.isEmpty) continue
                val b = if (halo > 0) growBounds(base, halo * 2) else base
                val w = if (halo > 0) growBounds(base, halo) else base
                val cap = if (!store.isSparse) null
                else if (lazyCapture(kind)) TileCapture(store) else TileOps.capture(store, b)
                val snap = if (store.isSparse) null else store.readRect(full)
                inFlight = cap
                bakeAdjustment(other, cap, snap, b, w, kind, amount)?.let { actions.add(it) }
                inFlight = null
                other.touch()
            }
        }
        }
        workEtaMs = 0L
        // Back within the cache budget before the screen catches up.
        OpCancel.progress = 1f
        TileCache.active?.safePoint()
        if (!baked) return
        // Remember how fast this device did it, for the next estimate.
        val mp = pixels / 1_000_000f
        if (mp > 2f) {
            var rate = (android.os.SystemClock.uptimeMillis() - startedAt) / 1000f / mp
            if (kind == AdjustmentKind.MotionBlur) rate /= (0.25f + amount.coerceIn(0f, 1f) * 1.5f)
            synchronized(adjustRates) {
                val old = adjustRates[kind]
                adjustRates[kind] = if (old == null) rate else old * 0.4f + rate * 0.6f
            }
        }
        when (actions.size) {
            0 -> Unit
            1 -> history.push(actions[0])
            else -> history.push(GroupAction(actions, "Adjust ${kind.label} · all layers", EditKind.Adjust))
        }
        layer.touch()
        engine.markDirtyAll()
        requestState()
    }

    /**
     * Bakes one adjustment into [layer] from its pre-edit state ([capture] for
     * sparse stores, [snapshot] for dense ones) and returns the undo entry.
     */
    private fun bakeAdjustment(
        layer: Layer,
        capture: TileCapture?,
        snapshot0: Bitmap?,
        bounds: Rect,
        work: Rect,
        kind: AdjustmentKind,
        amount: Float
    ): HistoryAction? {
        if (capture != null) {
            // Sparse: bake tile by tile from the pre-edit snapshot.
            val store = layer.paintStore
            when (kind) {
                AdjustmentKind.Hue -> TileOps.applyFilter(
                    store, work, ColorMatrixColorFilter(Adjustments.hsvMatrix(amount, 1f, 1f))
                )
                AdjustmentKind.Saturation -> TileOps.applyFilter(
                    store, work, ColorMatrixColorFilter(Adjustments.hsvMatrix(0f, 1f + amount, 1f))
                )
                AdjustmentKind.Brightness -> TileOps.applyFilter(
                    store, work, ColorMatrixColorFilter(Adjustments.hsvMatrix(0f, 1f, 1f + amount))
                )
                AdjustmentKind.Blur ->
                    TileOps.blur(store, capture, work, (amount * 24f).toInt().coerceIn(1, 24))
                AdjustmentKind.Noise -> TileOps.noise(store, work, amount.coerceIn(0f, 1f))
                AdjustmentKind.Sharpen -> Kernels.sharpen(
                    engine.width, engine.height, work, amount.coerceIn(0f, 1f) * 2f,
                    Kernels.captureSource(capture, lazy = true)
                ) { r, bmp ->
                    TileOps.captureRect(capture, r)
                    store.writeRect(r, bmp, Rect(0, 0, r.width(), r.height()))
                    bakeSafePoint()
                }
                AdjustmentKind.MotionBlur -> Kernels.motionBlur(
                    engine.width, engine.height, work,
                    (amount.coerceIn(0f, 1f) * MOTION_MAX_RADIUS).toInt(), motionAngle,
                    Kernels.captureSource(capture, lazy = true)
                ) { r, bmp ->
                    TileOps.captureRect(capture, r)
                    store.writeRect(r, bmp, Rect(0, 0, r.width(), r.height()))
                    bakeSafePoint()
                }
                AdjustmentKind.Curves, AdjustmentKind.Levels, AdjustmentKind.ColorBalance,
                AdjustmentKind.GradientMap, AdjustmentKind.Posterize, AdjustmentKind.Threshold ->
                    toneLut?.let { TileOps.tone(store, work, it) }
                AdjustmentKind.Bloom,
                AdjustmentKind.Glitch,
                AdjustmentKind.Halftone,
                AdjustmentKind.Aberration,
                AdjustmentKind.Mosaic,
                AdjustmentKind.LineArt,
                AdjustmentKind.Glow,
                AdjustmentKind.LensFlare,
                AdjustmentKind.Clouds,
                AdjustmentKind.Anime -> runEffect(
                    kind, engine.width, engine.height, work, amount,
                    Kernels.captureSource(capture, lazy = true)
                ) { r, bmp ->
                    TileOps.captureRect(capture, r)
                    store.writeRect(r, bmp, Rect(0, 0, r.width(), r.height()))
                    bakeSafePoint()
                }
            }
            // The action covers the whole snapshot region: a blurred tile past
            // the work rect is unchanged, and copying it costs nothing extra.
            return engine.makeTilePatch(
                layer, capture, bounds, "Adjust ${kind.label}", EditKind.Adjust,
                capturedOnly = lazyCapture(kind)
            )
        } else {
            val snapshot = snapshot0
            if (snapshot == null) return null
            // Bake from the untouched snapshot; both bitmaps become the entry.
            val target = copyPixels(snapshot)
            when (kind) {
                AdjustmentKind.Hue -> Adjustments.hsb(target, amount, 1f, 1f)
                AdjustmentKind.Saturation -> Adjustments.hsb(target, 0f, 1f + amount, 1f)
                AdjustmentKind.Brightness -> Adjustments.hsb(target, 0f, 1f, 1f + amount)
                AdjustmentKind.Blur ->
                    Adjustments.blur(target, (amount * 24f).toInt().coerceIn(1, 24))
                AdjustmentKind.Noise -> Adjustments.noise(target, amount.coerceIn(0f, 1f))
                // Same chunked kernels as the sparse path, so both stores match.
                AdjustmentKind.Sharpen -> Kernels.sharpen(
                    engine.width, engine.height, Rect(0, 0, engine.width, engine.height),
                    amount.coerceIn(0f, 1f) * 2f, Kernels.bitmapSource(snapshot)
                ) { r, bmp ->
                    android.graphics.Canvas(target).drawBitmap(
                        bmp, r.left.toFloat(), r.top.toFloat(),
                        Paint().apply { blendMode = BlendMode.SRC }
                    )
                }
                AdjustmentKind.MotionBlur -> Kernels.motionBlur(
                    engine.width, engine.height, Rect(0, 0, engine.width, engine.height),
                    (amount.coerceIn(0f, 1f) * MOTION_MAX_RADIUS).toInt(), motionAngle,
                    Kernels.bitmapSource(snapshot)
                ) { r, bmp ->
                    android.graphics.Canvas(target).drawBitmap(
                        bmp, r.left.toFloat(), r.top.toFloat(),
                        Paint().apply { blendMode = BlendMode.SRC }
                    )
                }
                AdjustmentKind.Curves, AdjustmentKind.Levels, AdjustmentKind.ColorBalance,
                AdjustmentKind.GradientMap, AdjustmentKind.Posterize, AdjustmentKind.Threshold -> toneLut?.apply(target)
                AdjustmentKind.Bloom,
                AdjustmentKind.Glitch,
                AdjustmentKind.Halftone,
                AdjustmentKind.Aberration,
                AdjustmentKind.Mosaic,
                AdjustmentKind.LineArt,
                AdjustmentKind.Glow,
                AdjustmentKind.LensFlare,
                AdjustmentKind.Clouds,
                AdjustmentKind.Anime -> runEffect(
                    kind, engine.width, engine.height, Rect(0, 0, engine.width, engine.height), amount,
                    Kernels.bitmapSource(snapshot)
                ) { r, bmp ->
                    android.graphics.Canvas(target).drawBitmap(
                        bmp, r.left.toFloat(), r.top.toFloat(),
                        Paint().apply { blendMode = BlendMode.SRC }
                    )
                }
            }
            val full = Rect(0, 0, engine.width, engine.height)
            layer.tiles.writeRect(full, target)
            return PixelAction(
                layer.id, full,
                snapshot, target, "Adjust ${kind.label}", EditKind.Adjust
            )
        }
        return null
    }

    /**
     * [dropQueued]: also drop a preview waiting for its frame. The working
     * card's Cancel does (that preview belongs to what is being cancelled); a
     * Cancel from the panel does not, because the panel already dropped it and
     * anything waiting now was asked for after the Cancel (another effect).
     */
    private fun cancelAdjustmentInternal(dropQueued: Boolean = true) {
        if (dropQueued) hasPendingPreview = false
        dropEffectBase()
        engine.applyPreview(null)
        adjustProxy?.recycle()
        adjustProxy = null
        adjustBase?.recycle()
        adjustBase = null
        adjustBaseKind = null
        val layer = adjustLayer?.takeIf { engine.layers.contains(it) } ?: engine.activeLayer
        adjustLayer = null
        val capture = adjustCapture
        val snapshot = adjustSnapshot
        if (layer != null && capture != null) {
            capture.restore()
            capture.release()
            layer.touch()
            engine.markDirtyAll()
        } else if (layer != null && snapshot != null) {
            blitFull(layer, snapshot)
            layer.touch()
            engine.markDirtyAll()
        }
        adjustCapture = null
        adjustSnapshot = null
        adjustKind = null
        adjustPixels = 0L
        adjustWork.setEmpty()
        requestState()
    }

    /**
     * Apply / Cancel drop any preview still waiting for its frame first: a slow
     * effect's queued preview ran after a Cancel and brought the effect back.
     */
    fun commitAdjustment() {
        hasPendingPreview = false
        queuedEnds.incrementAndGet()
        post {
            queuedEnds.decrementAndGet()
            commitAdjustmentInternal(dropQueued = false)
        }
    }

    fun cancelAdjustment() {
        hasPendingPreview = false
        // An effect preview still being made stops now instead of finishing first.
        if (previewRunning) OpCancel.requested = true
        queuedEnds.incrementAndGet()
        post {
            queuedEnds.decrementAndGet()
            cancelAdjustmentInternal(dropQueued = false)
        }
    }

    /**
     * Panel Cancels and Applies posted but not run yet. A preview asked for
     * after one (choosing another effect cancels the current one first) waits
     * for it, and it leaves that preview alone: it used to clear it, so a
     * chosen effect showed nothing until a slider moved.
     */
    private val queuedEnds = java.util.concurrent.atomic.AtomicInteger()

    /** Drops the small copy effect previews run on (it shows the layer as it was). */
    private fun dropEffectBase() {
        effectBase?.recycle()
        effectBase = null
    }

    private fun blitFull(layer: Layer, source: Bitmap) {
        layer.tiles.writeRect(Rect(0, 0, engine.width, engine.height), source)
    }

    fun invertColors() = post { working { invertColorsWork() } }

    private fun invertColorsWork() {
        val layer = engine.activeLayer ?: return
        pixelEdit(layer, "Invert") { Adjustments.invert(it) }
    }

    fun grayscale() = post { working { grayscaleWork() } }

    private fun grayscaleWork() {
        val layer = engine.activeLayer ?: return
        pixelEdit(layer, "Grayscale") { Adjustments.grayscale(it) }
    }

    // ------------------------------------------------------------ viewport

    fun fitToScreen() = post {
        view.fit()
        requestState()
    }

    /** Mirrors the view left-right, to check a drawing with fresh eyes. */
    fun toggleMirrorView() = post {
        // Keep the document point at the screen centre where it is.
        val c = FloatArray(2)
        view.toDocument(view.viewWidth / 2f, view.viewHeight / 2f, c)
        view.mirrored = !view.mirrored
        view.update()
        val m = FloatArray(2)
        view.toScreen(c[0], c[1], m)
        view.pan(view.viewWidth / 2f - m[0], view.viewHeight / 2f - m[1])
        requestState()
    }

    val viewMirrored: Boolean get() = view.mirrored

    /** Zoom to 100 % (one document pixel per screen pixel) around the screen centre. */
    fun zoomActualSize() = post {
        if (view.scale > 0f) {
            view.applyGesture(view.viewWidth / 2f, view.viewHeight / 2f, 1f / view.scale, 0f, 0f, 0f)
            requestState()
        }
    }

    fun resetRotation() = post {
        view.setRotation(0f)
        requestState()
    }

    fun zoomBy(factor: Float) = post {
        view.applyGesture(
            view.viewWidth / 2f, view.viewHeight / 2f,
            factor, 0f, 0f, 0f
        )
        requestState()
    }

    // ------------------------------------------------------------ snapshot

    fun snapshotBlocking(): DocumentSnapshot? {
        val latch = CountDownLatch(1)
        var snapshot: DocumentSnapshot? = null
        post {
            snapshot = snapshotNow()
            latch.countDown()
        }
        if (!latch.await(6, TimeUnit.SECONDS)) return null
        return snapshot
    }

    /**
     * Builds the document snapshot synchronously. Call this from the render
     * thread (or a harness with no render loop); [snapshotBlocking] is the UI
     * thread wrapper.
     */
    fun snapshotNow(): DocumentSnapshot = text.flush().let { DocumentSnapshot(
        title = title,
        width = engine.width,
        height = engine.height,
        background = engine.backgroundColor,
        activeIndex = engine.activeIndex,
        layers = engine.layers.map {
            LayerSnapshotData(
                name = it.name,
                bitmap = it.tiles.sharedBitmap(),
                opacity = it.opacity,
                blend = it.blend,
                visible = it.visible,
                alphaLock = it.alphaLock,
                id = it.id,
                reference = it.reference,
                revision = it.revision,
                locked = it.locked,
                clipping = it.clipping,
                mask = it.maskTiles?.sharedBitmap(),
                maskFile = it.maskTiles?.backingFile(),
                maskEnabled = it.maskEnabled,
                groupId = it.groupId,
                offFrame = it.offFrame,
                file = it.tiles.backingFile(),
                sparse = if (it.tiles.isSparse) it.tiles else null,
                maskSparse = it.maskTiles?.takeIf { m -> m.isSparse },
                store = it.tiles,
                maskStore = it.maskTiles,
                text = it.text
            )
        },
        groups = engine.groups.map {
            GroupSnapshotData(
                id = it.id,
                name = it.name,
                opacity = it.opacity,
                blend = it.blend,
                visible = it.visible,
                locked = it.locked,
                expanded = it.expanded,
                animated = it.animated,
                celKeys = it.keys.map { k -> k.frame to if (k.celId == 0L) -1 else engine.indexOf(k.celId) }
            )
        },
        onOwner = { block -> runOnOwner(block = block) },
        composeThumb = { maxPx -> engine.compositeThumb(maxPx) },
        slots = IntArray(engine.layers.size) { (engine.layers[it].tiles as? SparseTileStore)?.journalSlot ?: -1 },
        maskSlots = IntArray(engine.layers.size) {
            (engine.layers[it].maskTiles as? SparseTileStore)?.journalSlot ?: -1
        },
        symmetryX = engine.symmetryX,
        symmetryY = engine.symmetryY,
        symmetryXPos = engine.symmetryXPos,
        symmetryYPos = engine.symmetryYPos,
        extras = engine.extrasJson()
    ) }

    /**
     * Streams the flattened document as a PNG into [out], band by band from the
     * sparse composite (read on the owner thread). Returns false on failure, or
     * when the composite changed while it was being encoded (the caller then
     * discards the partial export).
     */
    fun exportBandedTo(out: java.io.OutputStream): Boolean {
        if (!runOnOwner { engine.compositeAll() }) return false
        val st = engine.compositeTiles ?: return false
        val w = engine.width
        val h = engine.height
        val bandRows = st.tileSize
        val band = Bitmap.createBitmap(w, minOf(bandRows, h), Bitmap.Config.ARGB_8888)
        val rect = android.graphics.Rect()
        return try {
            val before = st.modCount
            BandedPng.encode(out, w, h, bandRows) { y0, rows, px ->
                com.yume.app.data.Exporter.progress = (y0 + rows).toFloat() / h
                rect.set(0, y0, w, y0 + rows)
                if (!runOnOwner { st.readRectInto(rect, band) }) {
                    throw java.io.IOException("timed out")
                }
                band.getPixels(px, 0, w, 0, 0, w, rows)
            }
            out.flush()
            st.modCount == before
        } catch (e: java.io.IOException) {
            false
        } finally {
            band.recycle()
        }
    }

    fun flattenBlocking(): Bitmap? {
        val latch = CountDownLatch(1)
        var result: Bitmap? = null
        post {
            result = engine.flatten()
            latch.countDown()
        }
        if (!latch.await(6, TimeUnit.SECONDS)) return null
        return result
    }

    /** Swaps hidden layers to disk so memory stays bounded after a save. */
    fun sweepMemoryBlocking(budget: Long, write: (Layer) -> java.io.File?) {
        val latch = CountDownLatch(1)
        post {
            try {
                engine.releaseHiddenLayers(budget, write)
            } finally {
                latch.countDown()
            }
        }
        latch.await(8, TimeUnit.SECONDS)
    }

    /** Serialisable view of the newest replayable run of edits. */
    fun historyForDiskBlocking(saved: Set<Long> = emptySet()): PersistedHistory? {
        val latch = CountDownLatch(1)
        var out: PersistedHistory? = null
        post {
            out = historyForDiskNow(saved)
            latch.countDown()
        }
        if (!latch.await(6, TimeUnit.SECONDS)) return null
        return out
    }

    /** Saved group id -> this session's group id (groups get new ids when a project opens). */
    private var restoreGroupIds: Map<Long, Long> = emptyMap()
    /** Saved layer id -> this session's layer id (layers get new ids when a project opens). */
    private var restoreLayerIds: Map<Long, Long> = emptyMap()

    /** Ids of history steps that read their crops from the saved history files (owner thread). */
    fun fileBackedHistoryIds(): Set<Long> = history.actionsForPersist().filterIsInstance<TilePixelAction>()
        .filter { a -> a.changes.any { it.beforeFile != null || it.afterFile != null } }
        .mapTo(HashSet()) { it.id }

    /** True when every layer and group [s] names is in the document now. */
    private fun stateResolvable(s: DocumentState): Boolean =
        s.layers.all { engine.layerById(it.layer.id) === it.layer } &&
            s.groups.all { engine.groupById(it.group.id) === it.group }

    private fun stateJson(s: DocumentState): org.json.JSONObject = org.json.JSONObject().apply {
        put("layers", org.json.JSONArray().apply {
            for (ls in s.layers) put(org.json.JSONObject().apply {
                val p = ls.props
                put("id", ls.layer.id); put("name", p.name); put("opacity", p.opacity.toDouble())
                put("blend", p.blend.name); put("visible", p.visible); put("alphaLock", p.alphaLock)
                put("locked", p.locked); put("clipping", p.clipping); put("maskEnabled", p.maskEnabled)
                put("groupId", p.groupId); put("editMask", p.editMask); put("reference", p.reference)
                p.text?.let { put("text", it.toJson()) }
            })
        })
        put("groups", org.json.JSONArray().apply {
            for (g in s.groups) put(org.json.JSONObject().apply {
                put("id", g.group.id); put("name", g.name); put("opacity", g.opacity.toDouble())
                put("blend", g.blend.name); put("visible", g.visible); put("locked", g.locked)
                put("expanded", g.expanded)
                if (g.animated) {
                    put("animated", true)
                    put("keys", org.json.JSONArray().apply {
                        for (k in g.keys) put(org.json.JSONArray().put(k.frame).put(k.celId))
                    })
                }
            })
        })
        if (s.frameCount > 0) put("frames", s.frameCount)
        put("active", s.activeIndex)
        put("activeGroup", s.activeGroupId)
    }

    /** The state [o] describes, with today's layer and group objects; null if one is missing. */
    private fun stateFromJson(o: org.json.JSONObject): DocumentState? {
        val la = o.optJSONArray("layers") ?: return null
        val layers = ArrayList<LayerState>(la.length())
        for (i in 0 until la.length()) {
            val j = la.getJSONObject(i)
            val lid = j.optLong("id")
            // Without an id map (a project saved before layer ids were kept)
            // a structure step cannot be matched to its layers.
            val layer = engine.layerById(restoreLayerIds[lid] ?: return null) ?: return null
            layers.add(LayerState(layer, LayerProps(
                name = j.optString("name", layer.name),
                opacity = j.optDouble("opacity", 1.0).toFloat(),
                blend = LayerBlend.fromName(j.optString("blend", "Normal")),
                visible = j.optBoolean("visible", true),
                alphaLock = j.optBoolean("alphaLock", false),
                reference = j.optBoolean("reference", false),
                locked = j.optBoolean("locked", false),
                clipping = j.optBoolean("clipping", false),
                maskEnabled = j.optBoolean("maskEnabled", true),
                groupId = j.optLong("groupId", 0L).let { g -> if (g == 0L) 0L else restoreGroupIds[g] ?: g },
                editMask = j.optBoolean("editMask", false),
                // A state saved before text layers existed has none.
                text = TextSpec.fromJson(j.optJSONObject("text"))
            )))
        }
        val ga = o.optJSONArray("groups") ?: org.json.JSONArray()
        val groups = ArrayList<GroupState>(ga.length())
        for (i in 0 until ga.length()) {
            val j = ga.getJSONObject(i)
            val gid = j.optLong("id")
            val g = engine.groupById(restoreGroupIds[gid] ?: gid) ?: return null
            val keys = ArrayList<CelKey>()
            j.optJSONArray("keys")?.let { ka ->
                for (k in 0 until ka.length()) {
                    val pair = ka.optJSONArray(k) ?: continue
                    val cel = pair.optLong(1)
                    keys.add(CelKey(pair.optInt(0), if (cel == 0L) 0L else restoreLayerIds[cel] ?: return null))
                }
            }
            groups.add(GroupState(
                g, j.optString("name", g.name), j.optDouble("opacity", 1.0).toFloat(),
                LayerBlend.fromName(j.optString("blend", "Normal")), j.optBoolean("visible", true),
                j.optBoolean("locked", false), j.optBoolean("expanded", true),
                j.optBoolean("animated", false), keys
            ))
        }
        return DocumentState(layers, groups, o.optInt("active", 0), o.optLong("activeGroup", 0L), o.optInt("frames", 0))
    }

    /**
     * [historyForDiskBlocking] on the owner thread. Steps whose files an
     * earlier save already wrote ([saved]) are described without copying
     * their pixels again.
     */
    fun historyForDiskNow(saved: Set<Long> = emptySet()): PersistedHistory {
        run {
            val (run, applied) = history.persistableRun { action ->
                when (action) {
                    is PixelAction, is TilePixelAction -> engine.indexOf(action.layerId) >= 0
                    // Layer structure persists while every layer and group it
                    // names is still in the document (a deleted layer's pixels
                    // live only in memory).
                    is LayersAction -> stateResolvable(action.before) && stateResolvable(action.after)
                    else -> false
                }
            }
            val entries = ArrayList<PersistedHistoryEntry>(run.size)
            var copied = 0L
            // Walk newest to oldest, stopping at an edit whose layer is gone or
            // whose legacy rectangle would exceed the persist budget.
            for (action in run.asReversed()) {
                if (action is LayersAction) {
                    entries.add(PersistedHistoryEntry(
                        actionId = action.id, label = action.label, kind = action.kind,
                        detail = "", swatch = 0, layerIndex = -1, rect = Rect(),
                        before = null, after = null,
                        structure = org.json.JSONObject().apply {
                            put("before", stateJson(action.before))
                            put("after", stateJson(action.after))
                        }.toString()
                    ))
                    continue
                }
                val index = engine.indexOf(action.layerId)
                if (index < 0) break
                if (action.id in saved && (action is TilePixelAction || action is PixelAction)) {
                    entries.add(PersistedHistoryEntry(
                        actionId = action.id, label = action.label, kind = action.kind,
                        detail = "", swatch = 0, layerIndex = index, rect = Rect(),
                        before = null, after = null, layerId = action.layerId, reused = true
                    ))
                    continue
                }
                val entry = when (action) {
                    is PixelAction -> PersistedHistoryEntry(
                        actionId = action.id,
                        label = action.label,
                        kind = action.kind,
                        detail = action.detail,
                        swatch = action.swatch,
                        layerIndex = index,
                        rect = Rect(action.rect),
                        before = action.before,
                        after = action.after,
                        mask = action.mask,
                        layerId = action.layerId,
                        text = action.text?.toJson()
                    )
                    is TilePixelAction -> {
                        val layerNow = engine.layers[index]
                        val store = if (action.mask) layerNow.maskTiles ?: break else layerNow.tiles
                        // Copies: the save writes them off this thread while
                        // the history may trim or spill the originals. Crops on
                        // disk (spilled, streamed or restored) are read here as
                        // fresh bitmaps, without pulling the step into memory.
                        // One step too big to copy ends the saved history.
                        val stepBytes = action.changes.size.toLong() * store.tileSize * store.tileSize * 8L
                        val spill = action.stream ?: history.spill
                        if (stepBytes > PERSIST_STEP_MAX || copied + stepBytes > PERSIST_TOTAL_MAX) {
                            // Too big to copy in one go (a huge brush across a
                            // 12K canvas): the saver fetches it tile by tile
                            // instead. Breaking here used to end the saved
                            // history at this step, so one big stroke wiped
                            // every step before it from disk.
                            entries.add(lazyEntry(action, index, store.tileSize))
                            continue
                        }
                        val tiles = try {
                            action.changes.map { c ->
                                val bRaw = c.before?.let { SolidTiles.rawOf(it) }
                                val aRaw = c.after?.let { SolidTiles.rawOf(it) }
                                fun side(before: Boolean, raw: Int?): Bitmap? {
                                    if (raw != null) return null
                                    val (b, owned) = c.cropFor(before, spill)
                                    return if (b == null) null else if (owned) b else b.copy(Bitmap.Config.ARGB_8888, false)
                                }
                                PersistedTile(
                                    c.tx, c.ty, Rect(c.clip),
                                    side(true, bRaw),
                                    side(false, aRaw),
                                    beforeSolid = bRaw?.let { it.toLong() and 0xFFFFFFFFL } ?: -1L,
                                    afterSolid = aRaw?.let { it.toLong() and 0xFFFFFFFFL } ?: -1L
                                )
                            }
                        } catch (e: java.io.IOException) {
                            android.util.Log.w("YumeHistory", "step ${action.id} unreadable, saved history ends there", e)
                            break
                        }
                        copied += stepBytes
                        PersistedHistoryEntry(
                            actionId = action.id,
                            label = action.label,
                            kind = action.kind,
                            detail = action.detail,
                            swatch = action.swatch,
                            layerIndex = index,
                            rect = Rect(action.bounds),
                            before = null,
                            after = null,
                            mask = action.mask,
                            tiles = tiles,
                            tileSize = store.tileSize,
                            layerId = action.layerId,
                            text = action.text?.toJson()
                        )
                    }
                    else -> break
                }
                entries.add(entry)
            }
            entries.reverse()
            val dropped = run.size - entries.size
            return PersistedHistory((applied - dropped).coerceAtLeast(0), entries)
        }
    }

    /**
     * [action] described for the saver without copying its pixels: each crop
     * is read on the owner thread when the saver writes it, one at a time.
     */
    private fun lazyEntry(action: TilePixelAction, index: Int, tileSize: Int): PersistedHistoryEntry {
        val tiles = action.changes.map { c ->
            val bRaw = c.before?.let { SolidTiles.rawOf(it) }
            val aRaw = c.after?.let { SolidTiles.rawOf(it) }
            // Both sides come in one owner turn: the "after" crop waits here
            // for the saver's next call (it writes before, then after).
            var heldAfter: Bitmap? = null
            var holding = false
            PersistedTile(
                c.tx, c.ty, Rect(c.clip), null, null,
                beforeSolid = bRaw?.let { it.toLong() and 0xFFFFFFFFL } ?: -1L,
                afterSolid = aRaw?.let { it.toLong() and 0xFFFFFFFFL } ?: -1L,
                fetch = { before ->
                    if (!before && holding) {
                        holding = false
                        heldAfter.also { heldAfter = null }
                    } else if (before && aRaw == null) {
                        val (b, a) = fetchCrops(action, c, true, true)
                        heldAfter = a
                        holding = true
                        b
                    } else {
                        fetchCrops(action, c, before, !before).let { if (before) it.first else it.second }
                    }
                }
            )
        }
        return PersistedHistoryEntry(
            actionId = action.id, label = action.label, kind = action.kind,
            detail = action.detail, swatch = action.swatch, layerIndex = index,
            rect = Rect(action.bounds), before = null, after = null, mask = action.mask,
            tiles = tiles, tileSize = tileSize, layerId = action.layerId,
            text = action.text?.toJson()
        )
    }

    /** Crops of a still-live step (the sides asked for), copied in one owner turn (see [lazyEntry]). */
    private fun fetchCrops(action: TilePixelAction, c: TileChange, wantBefore: Boolean, wantAfter: Boolean): Pair<Bitmap?, Bitmap?> {
        var outB: Bitmap? = null
        var outA: Bitmap? = null
        var failure: Throwable? = null
        val ran = runOnOwner {
            try {
                if (!history.contains(action)) throw java.io.IOException("step ${action.id} left the history")
                val spill = action.stream ?: history.spill
                fun side(before: Boolean): Bitmap? {
                    val (b, owned) = c.cropFor(before, spill)
                    return if (b == null) null else if (owned) b else b.copy(Bitmap.Config.ARGB_8888, false)
                }
                if (wantBefore) outB = side(true)
                if (wantAfter) outA = side(false)
            } catch (t: Throwable) {
                outB?.recycle()
                outB = null
                failure = t
            }
        }
        if (!ran) throw java.io.IOException("editor closed before step ${action.id} was saved")
        failure?.let { throw it }
        return outB to outA
    }

    /** Re-attaches edits restored from disk to the freshly loaded layers. */
    fun restoreHistory(
        persisted: PersistedHistory,
        groupIds: Map<Long, Long> = emptyMap(),
        layerIds: Map<Long, Long> = emptyMap()
    ) {
        restoreGroupIds = groupIds
        restoreLayerIds = layerIds
        post {
            val actions = ArrayList<HistoryAction>(persisted.entries.size)
            fun build(entry: PersistedHistoryEntry): HistoryAction? {
                val structure = entry.structure
                if (structure != null) {
                    val o = runCatching { org.json.JSONObject(structure) }.getOrNull() ?: return null
                    val b = o.optJSONObject("before")?.let { stateFromJson(it) } ?: return null
                    val a = o.optJSONObject("after")?.let { stateFromJson(it) } ?: return null
                    val action = LayersAction(b, a, entry.label, entry.kind)
                    action.id = entry.actionId
                    HistoryAction.bumpCounterTo(entry.actionId)
                    return action
                }
                // By saved id through the open's id map; by position for
                // histories saved before ids were recorded.
                val mapped = if (entry.layerId >= 0L) restoreLayerIds[entry.layerId] else null
                val layer = (if (mapped != null) engine.layerById(mapped) else null)
                    ?: engine.layers.getOrNull(entry.layerIndex) ?: return null
                val tiles = entry.tiles
                if (tiles != null) {
                    val store = if (entry.mask) layer.maskTiles else layer.tiles
                    // Tile steps only fit a store with the same tile grid.
                    if (store == null || !store.isSparse || store.tileSize != entry.tileSize) return null
                    val action = TilePixelAction(
                        layerId = layer.id,
                        bounds = Rect(entry.rect),
                        changes = tiles.map {
                            fun solid(raw: Long) = if (raw < 0L) null
                            else SolidTiles.solid(raw.toInt(), it.clip.width(), it.clip.height())
                            TileChange(
                                it.tx, it.ty, Rect(it.clip),
                                it.before ?: solid(it.beforeSolid),
                                it.after ?: solid(it.afterSolid)
                            ).apply {
                                // Left in the saved PNGs until undone or redone.
                                beforeFile = it.beforeFile
                                afterFile = it.afterFile
                            }
                        },
                        label = entry.label,
                        kind = entry.kind,
                        detail = entry.detail,
                        swatch = entry.swatch,
                        mask = entry.mask
                    )
                    action.text = TextChange.parse(entry.text)
                    action.id = entry.actionId
                    HistoryAction.bumpCounterTo(entry.actionId)
                    return action
                }
                val before = entry.before ?: return null
                val after = entry.after ?: return null
                val action = PixelAction(
                    layerId = layer.id,
                    rect = Rect(entry.rect),
                    before = before,
                    after = after,
                    label = entry.label,
                    kind = entry.kind,
                    detail = entry.detail,
                    swatch = entry.swatch,
                    mask = entry.mask
                )
                action.text = TextChange.parse(entry.text)
                action.id = entry.actionId
                HistoryAction.bumpCounterTo(entry.actionId)
                return action
            }
            // A step that cannot be rebuilt (its layer is gone, a file is
            // missing) cuts the history there: an undo step drops itself and
            // everything older, a redo step itself and everything newer, so the
            // steps kept always undo straight back from what is on screen.
            var applied = persisted.appliedCount
            for ((i, entry) in persisted.entries.withIndex()) {
                val action = build(entry)
                if (action != null) {
                    actions.add(action)
                    continue
                }
                if (i < persisted.appliedCount) {
                    actions.clear()
                    applied = persisted.appliedCount - (i + 1)
                } else {
                    break
                }
            }
            history.restoreFromDisk(actions, applied.coerceIn(0, actions.size))
            engine.markDirtyAll()
            requestState()
        }
    }

    // --------------------------------------------------------- ui snapshot

    private fun buildState(): EditorUiState {
        val activeNodeId = if (engine.activeGroupId != 0L) engine.activeGroupId
            else (engine.activeLayer?.id ?: -1L)
        val rows = ArrayList<LayerUi>(engine.layers.size + engine.groups.size)
        val emittedGroups = HashSet<Long>()
        var i = engine.layers.size - 1
        while (i >= 0) {
            val layer = engine.layers[i]
            val gid = layer.groupId
            if (gid != 0L) {
                val group = engine.groupById(gid)
                if (group != null && emittedGroups.add(gid)) {
                    rows.add(
                        LayerUi(
                            id = group.id,
                            name = group.name,
                            visible = group.visible,
                            opacity = group.opacity,
                            blend = group.blend,
                            alphaLock = false,
                            thumb = null,
                            isGroup = true,
                            locked = group.locked,
                            expanded = group.expanded
                        )
                    )
                }
                if (group == null || group.expanded) rows.add(layerUiOf(layer, 1))
                i--
            } else {
                rows.add(layerUiOf(layer, 0))
                i--
            }
        }
        if (historyCacheVersion != history.version) {
            historyCache = history.entries()
            historyCacheVersion = history.version
        }
        val preset = activePreset
        return EditorUiState(
            loaded = true,
            title = title,
            width = engine.width,
            height = engine.height,
            layers = rows,
            activeLayerId = activeNodeId,
            canUndo = if (sceneEditing) sceneUndo.isNotEmpty() else history.canUndo,
            canRedo = if (sceneEditing) sceneRedo.isNotEmpty() else history.canRedo,
            tool = tool,
            category = category,
            presets = presetsOf(category),
            activePresetId = activePresetId,
            brushSize = preset.size,
            brushOpacity = preset.opacity,
            color = color,
            recentColors = recentColors.toList(),
            palette = palette.toList(),
            selectionShape = selectionShape,
            selectionOp = selectionOp,
            hasSelection = engine.selection != null,
            canPaste = !PixelClipboard.isEmpty,
            transforming = transform != null,
            transformMode = transformMode,
            transformTilt = transform?.let { floatArrayOf(it.tilt, it.turn, it.spin, it.depth) } ?: floatArrayOf(0f, 0f, 0f, 0.6f),
            symmetryX = engine.symmetryX,
            symmetryY = engine.symmetryY,
            symmetryXPos = (engine.symmetryXPos / engine.width).coerceIn(0f, 1f),
            symmetryYPos = (engine.symmetryYPos / engine.height).coerceIn(0f, 1f),
            symmetryLocked = engine.symmetryLocked,
            symmetryRadial = engine.symmetryRadial,
            symmetryMirror = engine.symmetryMirror,
            guideMode = engine.guides.mode,
            guideAssist = engine.guides.assist,
            gridSize = engine.guides.gridSize,
            vanishingPoints = engine.guides.vpCount,
            frameCount = engine.frameCount,
            fps = engine.fps,
            onionColors = engine.onionColors,
            onionAllFolders = engine.onionAllFolders,
            playMode = engine.playMode,
            rangeStart = if (engine.hasPlayRange) engine.rangeStart else -1,
            rangeEnd = if (engine.hasPlayRange) engine.rangeEnd else -1,
            framesCopied = frameClip?.length ?: 0,
            scene3d = engine.scene3d,
            sceneEditing = sceneEditing,
            sceneSelected = sceneEditor.choice.obj,
            scenePart = sceneEditor.choice.part,
            sceneLight = sceneEditor.choice.light,
            sceneCanUndo = sceneUndo.isNotEmpty(),
            sceneCanRedo = sceneRedo.isNotEmpty(),
            audioFile = engine.audioFile,
            audioName = engine.audioName,
            audioMuted = engine.audioMuted,
            currentFrame = engine.currentFrame,
            tracks = timelineTracks(),
            onionSkin = engine.onionSkin,
            onionBefore = engine.onionBefore,
            onionAfter = engine.onionAfter,
            onionOpacity = engine.onionOpacity,
            playing = playing,
            fisheyePoints = engine.guides.fishCount,
            patternMode = engine.patternMode,
            soloLayerId = engine.soloLayerId ?: -1L,
            assist = assist,
            quickShape = quickShapeEnabled,
            shapeKind = shapeKind,
            liquifyMode = liquifyMode,
            strokeCount = engine.strokeCount,
            liquifySize = liquifySize,
            liquifyStrength = liquifyStrength,
            shapePerfect = shapePerfect,
            shapeSides = shapeSides,
            shapeEditing = editShape?.kind,
            textEdit = text.ui(),
            textStyle = newTextStyle(),
            textColorTarget = textColorTarget,
            shapeRoundness = shapeRoundness,
            history = historyCache,
            adjusting = adjusting,
            pendingAdjust = adjustKind,
            pendingAdjustAmount = adjustAmount,
            pendingInsert = insertKind ?: insertRequested,
            manga = mangaParams,
            material = materialParams,
            frames = framesLayout,
            cutOutPhase = cutOutPhase,
            cutOutModel = cutOutModel,
            cutOutError = cutOutError,
            cutOutNote = cutOutNote,
            cutOutSettings = cutOutSettings,
            cutOutBrush = cutOutBrush,
            cutOutBrushSize = cutOutBrushSize,
            cutOutMarks = cutOut?.strokes?.size ?: 0,
            colorMode = colorMode,
            harmony = harmony,
            eyedropperLayerOnly = eyedropperLayerOnly,
            wandTolerance = wandTolerance,
            fillTolerance = fillTolerance,
            fillLayerOnly = fillLayerOnly,
            fillSelection = fillSelection,
            fillExpand = fillExpand,
            fillGap = fillGap,
            cloneSourceSet = !cloneSourceX.isNaN(),
            cloneAllLayers = cloneAllLayers,
            referenceLayer = engine.layers.firstOrNull { it.reference }?.name,
            gradientKind = gradientKind,
            gradientSecond = gradientSecond,
            motionAngle = motionAngle,
            adjustAllLayers = adjustAllLayers,
            sparseLayers = TileStoreConfig.useSparseLayers,
            documentVersion = history.version + propertyVersion,
            backgroundColor = engine.backgroundColor,
            zoom = view.zoomFactor(),
            rotation = view.rotationDeg,
            fingerPaint = fingerPaint,
            chromeVisible = chromeVisible,
            eyedropperActive = picking
        )
    }

    private fun layerUiOf(layer: Layer, depth: Int): LayerUi {
        val cached = thumbs[layer.id]
        val thumb = if (cached != null && cached.first == layer.revision) {
            cached.second
        } else {
            val fresh = thumbOf(layer, 128)
            if (fresh != null) thumbs[layer.id] = layer.revision to fresh
            fresh
        }
        val hasMask = layer.hasMask
        val maskThumb = if (!hasMask) null else {
            val cachedMask = maskThumbs[layer.id]
            if (cachedMask != null && cachedMask.first == layer.revision) {
                cachedMask.second
            } else {
                maskThumbOf(layer, 128)?.also {
                    maskThumbs[layer.id] = layer.revision to it
                }
            }
        }
        return LayerUi(
            id = layer.id,
            name = layer.name,
            visible = layer.visible,
            opacity = layer.opacity,
            blend = layer.blend,
            alphaLock = layer.alphaLock,
            reference = layer.reference,
            thumb = thumb,
            locked = layer.locked,
            clipping = layer.clipping,
            hasMask = hasMask,
            maskEnabled = layer.maskEnabled,
            editingMask = layer.editMask && hasMask,
            isText = layer.text != null,
            maskThumb = maskThumb,
            depth = depth
        )
    }

    /**
     * Thumbnail for a layer that may be swapped out. Resident layers use the
     * full bitmap; swapped-out ones are decoded at thumbnail size so a hidden
     * layer never has to be pulled back into memory just to draw its row.
     */
    private fun thumbOf(layer: Layer, maxPx: Int): Bitmap? {
        if (layer.tiles.isResident) return engine.thumb(layer, maxPx)
        val file = layer.tiles.backingFile() ?: return null
        val sampled = Layer.decodeSampled(file, maxPx) ?: return null
        return engine.thumbOf(sampled, maxPx, layer.opacity).also {
            if (sampled !== it) sampled.recycle()
        }
    }

    /** Mask thumbnail, sampling the mask file when it is swapped out. */
    private fun maskThumbOf(layer: Layer, maxPx: Int): Bitmap? {
        val store = layer.maskTiles ?: return null
        if (store.isResident) return engine.maskThumb(layer, maxPx)
        val file = store.backingFile() ?: return null
        val sampled = Layer.decodeSampled(file, maxPx) ?: return null
        return engine.maskThumbOf(sampled, maxPx).also {
            if (sampled !== it) sampled.recycle()
        }
    }
}

private const val NO_HANDLE = -1
private const val CENTER_HANDLE = 99
/** Above this many bytes per layer, imports avoid canvas-sized bitmaps. */
private const val LARGE_CANVAS_BYTES = 64L * 1024L * 1024L
/** A snapped line is drawn as by a pen that reports every 4 ms and moves this far (screen px) in between. */
private const val HAND_NS = 4_000_000L
private const val HAND_STEP = 6f
/** QuickShape morph: points and duration. */
private const val MORPH_POINTS = 160
private const val MORPH_MS = 240L
/** Liquify modes repeat this often while the pen rests. */
private const val LIQUIFY_HOLD_MS = 33L

/**
 * Transform tool: a two-finger gesture scales / rotates the content only when
 * it pinches by ~7% or twists by 8 degrees before it has panned 48 px;
 * otherwise it moves the view.
 */
private const val TRANSFORM_PINCH_LOG = 0.07f
private const val TRANSFORM_TWIST_DEG = 8f
private const val TRANSFORM_PAN_PX = 48f

/** Largest wand / paint bucket tolerance: a full channel difference. */
const val TOLERANCE_MAX = 255

/** Largest fill gap closing, document px. */
const val FILL_GAP_MAX = 20

/** A tolerance as the percentage the sliders show (100% = everything). */
fun tolerancePercent(tolerance: Int): Int = (tolerance * 100 + TOLERANCE_MAX / 2) / TOLERANCE_MAX

/** Seconds per megapixel each adjustment took on this device (this run). */
private val adjustRates = HashMap<AdjustmentKind, Float>()

/** Pauses longer than this between inputs do not count as time spent. */
private const val ACTIVE_GAP_MS = 120_000L

/** "2h 13m", "13m", "under a minute" for a duration in milliseconds. */
fun formatTimeSpent(ms: Long): String {
    val m = ms / 60_000L
    return when {
        m < 1L -> "under a minute"
        m < 60L -> "${m}m"
        else -> "${m / 60}h ${m % 60}m"
    }
}

/** One saved history step may copy at most this much, and one save in all. */
private const val PERSIST_STEP_MAX = 192L * 1024 * 1024
private const val PERSIST_TOTAL_MAX = 320L * 1024 * 1024
