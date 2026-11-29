package org.fossify.voicerecorder.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import androidx.core.graphics.ColorUtils
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

class EditableWaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class DisplayMode {
        PLAYER_SCROLL,
        EDITOR_RANGE
    }

    interface Listener {
        fun onSeekRequested(positionMs: Long, fromUser: Boolean)
        fun onSelectionChanged(startMs: Long, endMs: Long, fromUser: Boolean)
        fun onZoomChanged(zoomFactor: Float)
        fun onBookmarkClicked(bookmarkMs: Long, index: Int)
    }

    private enum class DragTarget {
        NONE,
        SCROLL_PAN,
        PLAYHEAD,
        HANDLE_START,
        HANDLE_END
    }

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    // Geometry constants
    private val rulerHeight = 36f * density
    private val editorSidePadding = 18f * density
    private val handleSize = 26f * density
    private val bottomReadoutSpace = 28f * density

    // Fixed index-anchored bar grid for PLAYER_SCROLL (prevents bar-swapping/jumping)
    private val playerBarWidth = 3f * density
    private val playerBarGap = 4.5f * density
    private val playerBarStep = playerBarWidth + playerBarGap
    private val playerBarIntervalMs = 100L
    private val playerPxPerMs = playerBarStep / playerBarIntervalMs.toFloat()

    // State
    var displayMode: DisplayMode = DisplayMode.PLAYER_SCROLL
        set(value) {
            field = value
            playheadShaderDirty = true
            invalidate()
        }

    var isCutMode: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var isLoopRangeVisible: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var accentColor: Int = Color.parseColor("#0288D1")
        set(value) {
            field = value
            playheadShaderDirty = true
            invalidate()
        }

    var waveBarColor: Int = Color.WHITE
        set(value) {
            field = value
            invalidate()
        }

    var listener: Listener? = null

    enum class PendingPlacementTarget {
        NONE,
        START,
        END
    }

    var pendingPlacement: PendingPlacementTarget = PendingPlacementTarget.NONE
        set(value) {
            field = value
            invalidate()
        }

    var onPlacementCompleted: (() -> Unit)? = null

    private var peaks: FloatArray = FloatArray(0)
    private var bucketMs: Long = 50L
    private var totalDurationMs: Long = 0L

    private var cursorMs: Long = 0L
    private var displayCursorMs: Float = 0f
    private var anchorPositionMs: Long = 0L
    private var anchorUptimeMs: Long = 0L
    private var isPlaybackActive: Boolean = false
    private var playbackSpeed: Float = 1f
    private var lastFrameUptimeMs: Long = 0L

    private var selectionStartMs: Long = 0L
    private var selectionEndMs: Long = 0L
    private val bookmarksMs = ArrayList<Long>()

    // Zoom & viewport (for EDITOR_RANGE)
    private var zoomFactor: Float = 1f
    private val minZoom = 1f
    private val maxZoom = 12f
    private var viewportStartMs: Float = 0f

    // Interaction
    private var dragTarget = DragTarget.NONE
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var isDragging = false

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (displayMode != DisplayMode.EDITOR_RANGE || totalDurationMs <= 0L) return false
                val nextZoom = (zoomFactor * detector.scaleFactor).coerceIn(minZoom, maxZoom)
                setZoomFactorInternal(nextZoom, anchorX = detector.focusX, notify = true)
                return true
            }
        }
    )

    // Paints
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rulerLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val rulerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11f * density
        textAlign = Paint.Align.CENTER
        fontFeatureSettings = "tnum"
    }
    private val cursorReadoutPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11.5f * density
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        fontFeatureSettings = "tnum"
    }
    private val playheadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.1f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val selectionFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val handleLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val dashedLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        pathEffect = DashPathEffect(floatArrayOf(6f * density, 4f * density), 0f)
    }
    private val handleBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val handleChevronPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val bookmarkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val bookmarkStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.4f * density
    }

    private val rectF = RectF()
    private val chevronPath = Path()
    private val tagPath = Path()
    private var playheadShaderDirty = true
    private var lastShaderHeight = -1

    init {
        setWillNotDraw(false)
        setBackgroundColor(Color.TRANSPARENT)
    }

    fun setWaveformData(
        peaks: FloatArray,
        bucketMs: Long,
        durationMs: Long,
        bookmarks: List<Long>,
        resetSelection: Boolean = true
    ) {
        this.peaks = peaks
        this.bucketMs = bucketMs.coerceAtLeast(10L)
        this.totalDurationMs = durationMs.coerceAtLeast(0L)
        this.bookmarksMs.clear()
        this.bookmarksMs.addAll(bookmarks.sorted())
        if (resetSelection) {
            this.selectionStartMs = 0L
            this.selectionEndMs = this.totalDurationMs
            this.cursorMs = this.cursorMs.coerceIn(0L, this.totalDurationMs)
            this.displayCursorMs = this.cursorMs.toFloat()
            this.anchorPositionMs = this.cursorMs
            this.zoomFactor = 1f
            this.viewportStartMs = 0f
        } else {
            this.selectionStartMs = this.selectionStartMs.coerceIn(0L, this.totalDurationMs)
            this.selectionEndMs = this.selectionEndMs.coerceIn(this.selectionStartMs, this.totalDurationMs)
            this.cursorMs = this.cursorMs.coerceIn(0L, this.totalDurationMs)
            this.displayCursorMs = this.cursorMs.toFloat()
            this.anchorPositionMs = this.cursorMs
        }
        clampViewport()
        invalidate()
    }

    fun setBookmarks(bookmarks: List<Long>) {
        bookmarksMs.clear()
        bookmarksMs.addAll(bookmarks.sorted())
        invalidate()
    }

    fun setPlaybackSync(isPlaying: Boolean, positionMs: Long, speed: Float = 1f, forceSnap: Boolean = false) {
        val clamped = positionMs.coerceIn(0L, totalDurationMs)
        val now = SystemClock.uptimeMillis()
        val wasPlaying = isPlaybackActive
        isPlaybackActive = isPlaying
        playbackSpeed = speed.coerceIn(0.5f, 3f)

        if (forceSnap || !isPlaying) {
            anchorPositionMs = clamped
            anchorUptimeMs = now
            cursorMs = clamped
            displayCursorMs = clamped.toFloat()
            if (displayMode == DisplayMode.EDITOR_RANGE && zoomFactor > 1.02f && dragTarget == DragTarget.NONE) {
                keepPlayheadVisibleInEditor(displayCursorMs, allowScrollLeft = true)
            }
        } else {
            // Avoid resetting anchor backwards if AudioTrack is still warming up at the start position
            val staleWarmup = wasPlaying && clamped == anchorPositionMs && (now - anchorUptimeMs) < 180L
            if (!staleWarmup || clamped > anchorPositionMs) {
                anchorPositionMs = clamped
                anchorUptimeMs = now
            }
            if (abs(clamped - displayCursorMs) > 450f) {
                displayCursorMs = clamped.toFloat()
                cursorMs = clamped
                if (displayMode == DisplayMode.EDITOR_RANGE && zoomFactor > 1.02f && dragTarget == DragTarget.NONE) {
                    keepPlayheadVisibleInEditor(displayCursorMs, allowScrollLeft = true)
                }
            }
        }

        if (isPlaying && !wasPlaying) {
            lastFrameUptimeMs = now
            anchorUptimeMs = now
            postInvalidateOnAnimation()
        } else if (!isPlaying) {
            lastFrameUptimeMs = 0L
            invalidate()
        }
    }

    fun setCursorPositionMs(posMs: Long) {
        val clamped = posMs.coerceIn(0L, totalDurationMs)
        cursorMs = clamped
        anchorPositionMs = clamped
        anchorUptimeMs = SystemClock.uptimeMillis()
        if (!isPlaybackActive || abs(clamped - displayCursorMs) > 450f) {
            displayCursorMs = clamped.toFloat()
        }
        if (displayMode == DisplayMode.EDITOR_RANGE && zoomFactor > 1.02f && dragTarget == DragTarget.NONE) {
            keepPlayheadVisibleInEditor(displayCursorMs, allowScrollLeft = true)
        }
        postInvalidateOnAnimation()
    }

    private fun keepPlayheadVisibleInEditor(cursorPosMs: Float, allowScrollLeft: Boolean = false) {
        val span = getEditorVisibleSpanMs()
        if (span <= 0f || zoomFactor <= 1.02f) {
            viewportStartMs = 0f
            return
        }
        if (allowScrollLeft && cursorPosMs < viewportStartMs + span * 0.08f) {
            viewportStartMs = cursorPosMs - span * 0.15f
            clampViewport()
        } else if (cursorPosMs > viewportStartMs + span * 0.52f) {
            viewportStartMs = cursorPosMs - span * 0.52f
            clampViewport()
        }
    }

    fun setSelectionRangeMs(startMs: Long, endMs: Long, notify: Boolean = false) {
        val clampedStart = startMs.coerceIn(0L, (totalDurationMs - 150L).coerceAtLeast(0L))
        val clampedEnd = endMs.coerceIn((clampedStart + 150L).coerceAtMost(totalDurationMs), totalDurationMs)
        selectionStartMs = clampedStart
        selectionEndMs = clampedEnd
        invalidate()
        if (notify) {
            listener?.onSelectionChanged(selectionStartMs, selectionEndMs, false)
        }
    }

    fun getSelectionStartMs(): Long = selectionStartMs
    fun getSelectionEndMs(): Long = selectionEndMs
    fun getCursorMs(): Long = cursorMs
    fun getZoomFactor(): Float = zoomFactor

    fun zoomIn() {
        val next = (zoomFactor * 1.6f).coerceIn(minZoom, maxZoom)
        setZoomFactorInternal(next, anchorX = width / 2f, notify = true)
    }

    fun zoomOut() {
        val next = (zoomFactor / 1.6f).coerceIn(minZoom, maxZoom)
        setZoomFactorInternal(next, anchorX = width / 2f, notify = true)
    }

    private fun setZoomFactorInternal(newZoom: Float, anchorX: Float, notify: Boolean) {
        if (totalDurationMs <= 0L || width <= 0) {
            zoomFactor = newZoom
            return
        }
        val oldPxPerMs = getEditorPxPerMs()
        val anchorMs = viewportStartMs + ((anchorX - editorSidePadding) / oldPxPerMs)
        zoomFactor = newZoom.coerceIn(minZoom, maxZoom)
        val newPxPerMs = getEditorPxPerMs()
        viewportStartMs = anchorMs - ((anchorX - editorSidePadding) / newPxPerMs)
        clampViewport()
        invalidate()
        if (notify) {
            listener?.onZoomChanged(zoomFactor)
        }
    }

    private fun getEditorContentWidth(): Float {
        return (width - editorSidePadding * 2f).coerceAtLeast(40f * density)
    }

    private fun getEditorPxPerMs(): Float {
        if (totalDurationMs <= 0L) return 0.1f
        return (getEditorContentWidth() / totalDurationMs.toFloat()) * zoomFactor
    }

    private fun getEditorVisibleSpanMs(): Float {
        if (totalDurationMs <= 0L) return 0f
        return (totalDurationMs.toFloat() / zoomFactor).coerceAtMost(totalDurationMs.toFloat())
    }

    private fun clampViewport() {
        if (totalDurationMs <= 0L || zoomFactor <= 1.01f) {
            viewportStartMs = 0f
            return
        }
        val maxStart = (totalDurationMs.toFloat() - getEditorVisibleSpanMs()).coerceAtLeast(0f)
        viewportStartMs = viewportStartMs.coerceIn(0f, maxStart)
    }

    private fun msToX(ms: Float): Float {
        return if (displayMode == DisplayMode.PLAYER_SCROLL) {
            val centerX = width / 2f
            centerX + (ms - displayCursorMs) * playerPxPerMs
        } else {
            editorSidePadding + (ms - viewportStartMs) * getEditorPxPerMs()
        }
    }

    private fun xToMs(x: Float): Float {
        return if (displayMode == DisplayMode.PLAYER_SCROLL) {
            val centerX = width / 2f
            (displayCursorMs + (x - centerX) / playerPxPerMs).coerceIn(0f, totalDurationMs.toFloat())
        } else {
            val pxPerMs = getEditorPxPerMs()
            (viewportStartMs + (x - editorSidePadding) / pxPerMs).coerceIn(0f, totalDurationMs.toFloat())
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (totalDurationMs <= 0L) return super.onTouchEvent(event)

        if (displayMode == DisplayMode.EDITOR_RANGE) {
            scaleDetector.onTouchEvent(event)
            if (scaleDetector.isInProgress) {
                dragTarget = DragTarget.NONE
                return true
            }
        }

        val waveTop = rulerHeight + 6f * density
        val waveBottom = (height - bottomReadoutSpace).coerceAtLeast(waveTop + 40f * density)
        val hasHandles = (displayMode == DisplayMode.EDITOR_RANGE) || isLoopRangeVisible

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = event.x
                downY = event.y
                lastX = event.x
                isDragging = false
                dragTarget = DragTarget.NONE

                if (pendingPlacement != PendingPlacementTarget.NONE) {
                    val tappedMs = xToMs(event.x).toLong().coerceIn(0L, totalDurationMs)
                    if (pendingPlacement == PendingPlacementTarget.START) {
                        selectionStartMs = tappedMs.coerceIn(0L, (selectionEndMs - 200L).coerceAtLeast(0L))
                        dragTarget = DragTarget.HANDLE_START
                    } else if (pendingPlacement == PendingPlacementTarget.END) {
                        selectionEndMs = tappedMs.coerceIn((selectionStartMs + 200L).coerceAtMost(totalDurationMs), totalDurationMs)
                        dragTarget = DragTarget.HANDLE_END
                    }
                    listener?.onSelectionChanged(selectionStartMs, selectionEndMs, true)
                    invalidate()
                    return true
                }

                if (hasHandles) {
                    val startX = msToX(selectionStartMs.toFloat())
                    val endX = msToX(selectionEndMs.toFloat())
                    val hitRadius = 30f * density

                    val distStart = abs(event.x - startX)
                    val distEnd = abs(event.x - endX)

                    val nearBottomStart = distStart <= hitRadius && event.y >= waveTop + (waveBottom - waveTop) * 0.45f
                    val nearTopEnd = distEnd <= hitRadius && event.y <= waveTop + (waveBottom - waveTop) * 0.55f

                    dragTarget = when {
                        nearBottomStart -> DragTarget.HANDLE_START
                        nearTopEnd -> DragTarget.HANDLE_END
                        distStart <= hitRadius * 0.85f && distStart <= distEnd -> DragTarget.HANDLE_START
                        distEnd <= hitRadius * 0.85f -> DragTarget.HANDLE_END
                        displayMode == DisplayMode.EDITOR_RANGE && abs(event.x - msToX(displayCursorMs)) <= 24f * density ->
                            DragTarget.PLAYHEAD
                        displayMode == DisplayMode.EDITOR_RANGE && zoomFactor > 1.05f ->
                            DragTarget.SCROLL_PAN
                        displayMode == DisplayMode.EDITOR_RANGE ->
                            DragTarget.PLAYHEAD
                        else -> DragTarget.SCROLL_PAN
                    }
                } else {
                    dragTarget = DragTarget.SCROLL_PAN
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dxTotal = event.x - downX
                if (!isDragging && abs(dxTotal) > touchSlop) {
                    isDragging = true
                }
                if (isDragging || pendingPlacement != PendingPlacementTarget.NONE) {
                    val stepDx = event.x - lastX
                    lastX = event.x

                    if (pendingPlacement != PendingPlacementTarget.NONE) {
                        val tappedMs = xToMs(event.x).toLong().coerceIn(0L, totalDurationMs)
                        if (pendingPlacement == PendingPlacementTarget.START) {
                            selectionStartMs = tappedMs.coerceIn(0L, (selectionEndMs - 200L).coerceAtLeast(0L))
                        } else if (pendingPlacement == PendingPlacementTarget.END) {
                            selectionEndMs = tappedMs.coerceIn((selectionStartMs + 200L).coerceAtMost(totalDurationMs), totalDurationMs)
                        }
                        listener?.onSelectionChanged(selectionStartMs, selectionEndMs, true)
                        invalidate()
                        return true
                    }

                    when (dragTarget) {
                        DragTarget.HANDLE_START -> {
                            val newStart = xToMs(event.x).toLong()
                                .coerceIn(0L, (selectionEndMs - 200L).coerceAtLeast(0L))
                            if (newStart != selectionStartMs) {
                                selectionStartMs = newStart
                                listener?.onSelectionChanged(selectionStartMs, selectionEndMs, true)
                                invalidate()
                            }
                        }

                        DragTarget.HANDLE_END -> {
                            val newEnd = xToMs(event.x).toLong()
                                .coerceIn((selectionStartMs + 200L).coerceAtMost(totalDurationMs), totalDurationMs)
                            if (newEnd != selectionEndMs) {
                                selectionEndMs = newEnd
                                listener?.onSelectionChanged(selectionStartMs, selectionEndMs, true)
                                invalidate()
                            }
                        }

                        DragTarget.PLAYHEAD -> {
                            val newCursor = xToMs(event.x).toLong().coerceIn(0L, totalDurationMs)
                            cursorMs = newCursor
                            displayCursorMs = newCursor.toFloat()
                            anchorPositionMs = newCursor
                            listener?.onSeekRequested(cursorMs, true)
                            invalidate()
                        }

                        DragTarget.SCROLL_PAN -> {
                            if (displayMode == DisplayMode.PLAYER_SCROLL) {
                                val deltaMs = (stepDx / playerPxPerMs)
                                val nextMs = (displayCursorMs - deltaMs).coerceIn(0f, totalDurationMs.toFloat())
                                displayCursorMs = nextMs
                                cursorMs = nextMs.toLong()
                                anchorPositionMs = cursorMs
                                listener?.onSeekRequested(cursorMs, true)
                                invalidate()
                            } else {
                                val deltaMs = (stepDx / getEditorPxPerMs())
                                viewportStartMs -= deltaMs
                                clampViewport()
                                invalidate()
                            }
                        }

                        DragTarget.NONE -> Unit
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (pendingPlacement != PendingPlacementTarget.NONE) {
                    pendingPlacement = PendingPlacementTarget.NONE
                    onPlacementCompleted?.invoke()
                } else if (!isDragging) {
                    handleSingleTap(event.x)
                }
                isDragging = false
                dragTarget = DragTarget.NONE
                performClick()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                isDragging = false
                dragTarget = DragTarget.NONE
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    private fun handleSingleTap(tapX: Float) {
        if (totalDurationMs <= 0L) return

        if (bookmarksMs.isNotEmpty()) {
            val hitRadius = 22f * density
            var closestIdx = -1
            var closestDist = Float.MAX_VALUE
            bookmarksMs.forEachIndexed { idx, bm ->
                val x = msToX(bm.toFloat())
                val d = abs(tapX - x)
                if (d < hitRadius && d < closestDist) {
                    closestDist = d
                    closestIdx = idx
                }
            }
            if (closestIdx >= 0) {
                val bmMs = bookmarksMs[closestIdx]
                cursorMs = bmMs
                displayCursorMs = bmMs.toFloat()
                anchorPositionMs = bmMs
                listener?.onSeekRequested(bmMs, true)
                listener?.onBookmarkClicked(bmMs, closestIdx)
                invalidate()
                return
            }
        }

        if (displayMode == DisplayMode.EDITOR_RANGE) {
            val tappedMs = xToMs(tapX).toLong().coerceIn(0L, totalDurationMs)
            cursorMs = tappedMs
            displayCursorMs = tappedMs.toFloat()
            anchorPositionMs = tappedMs
            listener?.onSeekRequested(cursorMs, true)
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        // Advance displayCursorMs linearly & monotonically on every vsync frame when playing
        val now = SystemClock.uptimeMillis()
        if (isPlaybackActive && dragTarget != DragTarget.PLAYHEAD && dragTarget != DragTarget.SCROLL_PAN) {
            val dtMs = if (lastFrameUptimeMs == 0L) 16L else (now - lastFrameUptimeMs).coerceIn(1L, 50L)
            lastFrameUptimeMs = now

            val anchorAgeMs = if (anchorUptimeMs == 0L) 0L else (now - anchorUptimeMs).coerceIn(0L, 450L)
            val expectedMs = (anchorPositionMs + anchorAgeMs * playbackSpeed).coerceIn(0f, totalDurationMs.toFloat())
            val drift = expectedMs - displayCursorMs

            if (abs(drift) > 450f) {
                displayCursorMs = expectedMs
            } else {
                var step = dtMs * playbackSpeed
                if (drift > 4f) {
                    step += (drift * 0.08f).coerceAtMost(dtMs * playbackSpeed * 0.5f)
                } else if (drift < -4f) {
                    // Never jump or pull backwards; gently yield forward speed until audio clock catches up
                    val brake = ((-drift - 4f) / 70f).coerceIn(0f, 0.90f)
                    step *= (1f - brake)
                }
                displayCursorMs = (displayCursorMs + step).coerceIn(0f, totalDurationMs.toFloat())
            }
            cursorMs = displayCursorMs.toLong().coerceIn(0L, totalDurationMs)

            if (displayMode == DisplayMode.EDITOR_RANGE && zoomFactor > 1.02f) {
                keepPlayheadVisibleInEditor(displayCursorMs, allowScrollLeft = false)
            }
            postInvalidateOnAnimation()
        } else {
            lastFrameUptimeMs = 0L
        }

        val waveTop = rulerHeight + 10f * density
        val waveBottom = (height - bottomReadoutSpace).coerceAtLeast(waveTop + 40f * density)
        val waveCenterY = (waveTop + waveBottom) / 2f
        val maxBarHeight = ((waveBottom - waveTop) * 0.84f).coerceAtLeast(16f * density)
        val minBarHeight = 4f * density

        val visibleLeftMs = xToMs(0f)
        val visibleRightMs = xToMs(width.toFloat())

        // 1. Ruler
        drawTimelineRuler(canvas, visibleLeftMs, visibleRightMs)

        // 2. Selection background highlight
        val drawSelection = (displayMode == DisplayMode.EDITOR_RANGE) || isLoopRangeVisible
        if (drawSelection && totalDurationMs > 0L) {
            val selLeft = msToX(selectionStartMs.toFloat()).coerceIn(0f, width.toFloat())
            val selRight = msToX(selectionEndMs.toFloat()).coerceIn(selLeft, width.toFloat())
            selectionFillPaint.color = accentColor
            selectionFillPaint.alpha = if (isCutMode) 56 else 40
            canvas.drawRect(selLeft, waveTop - 4f * density, selRight, waveBottom + 4f * density, selectionFillPaint)
        }

        // 3. Waveform Bars
        if (displayMode == DisplayMode.PLAYER_SCROLL) {
            drawPlayerWaveformBars(
                canvas = canvas,
                waveCenterY = waveCenterY,
                maxBarHeight = maxBarHeight,
                minBarHeight = minBarHeight,
                visibleLeftMs = visibleLeftMs,
                visibleRightMs = visibleRightMs
            )
        } else {
            drawEditorWaveformBars(
                canvas = canvas,
                waveCenterY = waveCenterY,
                maxBarHeight = maxBarHeight,
                minBarHeight = minBarHeight
            )
        }

        // 4. Bookmarks along bottom edge
        drawBookmarks(canvas, waveTop, waveBottom)

        // 5. Playhead cursor line (+ millisecond readout in Editor Mode)
        drawPlayhead(canvas, waveTop, waveBottom)

        // 6. Start / End trim & loop handles
        if (drawSelection && totalDurationMs > 0L) {
            drawSelectionHandles(canvas, waveTop, waveBottom)
        }
    }

    private fun drawTimelineRuler(canvas: Canvas, visibleLeftMs: Float, visibleRightMs: Float) {
        val ruleY = rulerHeight - 6f * density
        rulerLinePaint.color = waveBarColor
        rulerLinePaint.alpha = 32
        canvas.drawLine(0f, ruleY, width.toFloat(), ruleY, rulerLinePaint)

        val pxPerSec = if (displayMode == DisplayMode.PLAYER_SCROLL) {
            playerPxPerMs * 1000f
        } else {
            getEditorPxPerMs() * 1000f
        }

        val minLabelDistPx = 64f * density
        val rawSecStep = (minLabelDistPx / pxPerSec.coerceAtLeast(1f))
        val majorStepSec = when {
            rawSecStep <= 1f -> 1
            rawSecStep <= 2f -> 2
            rawSecStep <= 5f -> 5
            rawSecStep <= 10f -> 10
            rawSecStep <= 15f -> 15
            rawSecStep <= 30f -> 30
            else -> 60
        }

        val maxSec = ceil(totalDurationMs / 1000.0).toInt().coerceAtLeast(1)
        val startSec = (floor(visibleLeftMs / 1000.0).toInt() / majorStepSec) * majorStepSec
        val endSec = ceil(visibleRightMs / 1000.0).toInt().coerceAtMost(maxSec + majorStepSec)

        var sec = startSec.coerceAtLeast(0)
        while (sec <= endSec) {
            val secMs = sec * 1000f
            val x = msToX(secMs)
            if (x in -30f..(width + 30f)) {
                rulerLinePaint.color = waveBarColor
                rulerLinePaint.alpha = 85
                canvas.drawLine(x, ruleY, x, ruleY + 8f * density, rulerLinePaint)

                rulerTextPaint.color = waveBarColor
                rulerTextPaint.alpha = 155
                canvas.drawText(formatMmSs(sec), x, ruleY - 7f * density, rulerTextPaint)
            }

            rulerLinePaint.alpha = 42
            for (sub in 1..4) {
                val subMs = secMs + (sub * majorStepSec * 1000f) / 5f
                val subX = msToX(subMs)
                if (subX in -10f..(width + 10f) && subMs <= totalDurationMs + 500f) {
                    canvas.drawLine(subX, ruleY, subX, ruleY + 4f * density, rulerLinePaint)
                }
            }
            sec += majorStepSec
        }
    }

    private fun drawPlayerWaveformBars(
        canvas: Canvas,
        waveCenterY: Float,
        maxBarHeight: Float,
        minBarHeight: Float,
        visibleLeftMs: Float,
        visibleRightMs: Float
    ) {
        if (peaks.isEmpty() || totalDurationMs <= 0L) return
        val radius = playerBarWidth / 2f
        val maxBarIndex = floor(totalDurationMs / playerBarIntervalMs.toDouble()).toInt().coerceAtLeast(0)
        val startIdx = floor(visibleLeftMs / playerBarIntervalMs.toDouble()).toInt().coerceAtLeast(0)
        val endIdx = ceil(visibleRightMs / playerBarIntervalMs.toDouble()).toInt().coerceAtMost(maxBarIndex)

        val bucketsPerBar = (playerBarIntervalMs / bucketMs).toInt().coerceAtLeast(1)

        for (barIdx in startIdx..endIdx) {
            val barCenterMs = barIdx * playerBarIntervalMs + playerBarIntervalMs / 2f
            if (barCenterMs > totalDurationMs) break
            val x = msToX(barCenterMs)
            if (x + playerBarWidth < 0f || x - playerBarWidth > width) continue

            val peakStartIdx = (barIdx * bucketsPerBar).coerceIn(0, peaks.lastIndex)
            val peakEndIdx = (peakStartIdx + bucketsPerBar - 1).coerceIn(peakStartIdx, peaks.lastIndex)
            var peakVal = 0f
            for (p in peakStartIdx..peakEndIdx) {
                if (peaks[p] > peakVal) peakVal = peaks[p]
            }

            val level = peakVal.coerceIn(0.05f, 1f)
            val barH = (minBarHeight + level * (maxBarHeight - minBarHeight)).coerceAtLeast(minBarHeight)

            val isPlayed = barCenterMs <= displayCursorMs
            barPaint.color = waveBarColor
            barPaint.alpha = when {
                isLoopRangeVisible && barCenterMs in selectionStartMs.toFloat()..selectionEndMs.toFloat() ->
                    if (isPlayed) 245 else 185
                isPlayed -> 240
                else -> 80
            }

            rectF.set(
                x - playerBarWidth / 2f,
                waveCenterY - barH / 2f,
                x + playerBarWidth / 2f,
                waveCenterY + barH / 2f
            )
            canvas.drawRoundRect(rectF, radius, radius, barPaint)
        }
    }

    private fun drawEditorWaveformBars(
        canvas: Canvas,
        waveCenterY: Float,
        maxBarHeight: Float,
        minBarHeight: Float
    ) {
        if (peaks.isEmpty() || totalDurationMs <= 0L) return
        val pxPerMs = getEditorPxPerMs()
        val barWidth = 2.8f * density
        val barGap = 3.2f * density
        val barStep = barWidth + barGap
        val radius = barWidth / 2f

        // Anchor bar grid to fixed timeline intervals from t = 0 so zoom panning never shimmers
        val stepMs = (barStep / pxPerMs).coerceAtLeast(bucketMs.toFloat())
        val contentLeft = editorSidePadding
        val contentRight = width - editorSidePadding
        val visibleStartMs = viewportStartMs.coerceAtLeast(0f)
        val visibleEndMs = (viewportStartMs + (contentRight - contentLeft) / pxPerMs).coerceAtMost(totalDurationMs.toFloat())

        val firstSlot = floor(visibleStartMs / stepMs).toInt().coerceAtLeast(0)
        val lastSlot = ceil(visibleEndMs / stepMs).toInt().coerceAtLeast(firstSlot)

        for (slot in firstSlot..lastSlot) {
            val slotStartMs = slot * stepMs
            val slotEndMs = (slot + 1) * stepMs
            val centerMs = (slotStartMs + slotEndMs) * 0.5f
            if (centerMs > totalDurationMs) break

            val x = msToX(centerMs)
            if (x < contentLeft - barWidth || x > contentRight + barWidth) continue

            val idxStart = (slotStartMs / bucketMs).toInt().coerceIn(0, peaks.lastIndex)
            val idxEnd = (slotEndMs / bucketMs).toInt().coerceIn(idxStart, peaks.lastIndex)
            var maxPeak = 0f
            for (idx in idxStart..idxEnd) {
                if (peaks[idx] > maxPeak) maxPeak = peaks[idx]
            }

            val barH = (minBarHeight + maxPeak * (maxBarHeight - minBarHeight)).coerceAtLeast(minBarHeight)
            val insideRange = centerMs >= selectionStartMs && centerMs <= selectionEndMs

            barPaint.color = waveBarColor
            barPaint.alpha = if (isCutMode) {
                if (insideRange) 88 else 242
            } else {
                if (insideRange) 245 else 72
            }

            rectF.set(x - barWidth / 2f, waveCenterY - barH / 2f, x + barWidth / 2f, waveCenterY + barH / 2f)
            canvas.drawRoundRect(rectF, radius, radius, barPaint)
        }
    }

    private fun drawBookmarks(canvas: Canvas, waveTop: Float, waveBottom: Float) {
        if (bookmarksMs.isEmpty()) return
        val bmAccent = ColorUtils.blendARGB(accentColor, Color.WHITE, 0.2f)
        bookmarkPaint.color = bmAccent
        bookmarkStrokePaint.color = bmAccent

        val stemTop = waveTop + 8f * density
        val stemBottom = waveBottom - 2f * density
        val tagW = 8.5f * density
        val tagH = 11f * density
        val tipH = 3f * density

        for (bm in bookmarksMs) {
            val x = msToX(bm.toFloat())
            if (x < -16f || x > width + 16f) continue

            canvas.drawLine(x, stemTop, x, stemBottom, bookmarkStrokePaint)
            tagPath.reset()
            tagPath.moveTo(x, stemBottom)
            tagPath.lineTo(x + tagW / 2f, stemBottom + tipH)
            tagPath.lineTo(x + tagW / 2f, stemBottom + tagH)
            tagPath.lineTo(x - tagW / 2f, stemBottom + tagH)
            tagPath.lineTo(x - tagW / 2f, stemBottom + tipH)
            tagPath.close()
            canvas.drawPath(tagPath, bookmarkPaint)
        }
    }

    private fun drawPlayhead(canvas: Canvas, waveTop: Float, waveBottom: Float) {
        val x = if (displayMode == DisplayMode.PLAYER_SCROLL) {
            width / 2f
        } else {
            msToX(displayCursorMs)
        }
        if (x < -8f || x > width + 8f) return

        val lineTop = rulerHeight * 0.45f
        val lineBottom = waveBottom + 4f * density

        if (playheadShaderDirty || lastShaderHeight != height) {
            lastShaderHeight = height
            playheadShaderDirty = false
            val lineColor = if (displayMode == DisplayMode.EDITOR_RANGE) {
                ColorUtils.blendARGB(accentColor, Color.WHITE, 0.22f)
            } else {
                accentColor
            }
            val transparent = ColorUtils.setAlphaComponent(lineColor, 0)
            playheadPaint.shader = LinearGradient(
                0f,
                lineTop,
                0f,
                lineBottom,
                intArrayOf(transparent, lineColor, lineColor, transparent),
                floatArrayOf(0f, 0.12f, 0.88f, 1f),
                Shader.TileMode.CLAMP
            )
        }

        canvas.drawLine(x, lineTop, x, lineBottom, playheadPaint)

        if (displayMode == DisplayMode.EDITOR_RANGE) {
            cursorReadoutPaint.color = waveBarColor
            cursorReadoutPaint.alpha = 200
            val textX = x.coerceIn(28f * density, (width - 28f * density).coerceAtLeast(28f * density))
            canvas.drawText(formatMmSsTenths(displayCursorMs.toLong()), textX, height - 6f * density, cursorReadoutPaint)
        }
    }

    private fun drawSelectionHandles(canvas: Canvas, waveTop: Float, waveBottom: Float) {
        val startX = msToX(selectionStartMs.toFloat())
        val endX = msToX(selectionEndMs.toFloat())
        val lineTop = waveTop - 6f * density
        val lineBottom = waveBottom + 4f * density

        handleLinePaint.color = accentColor
        dashedLinePaint.color = accentColor
        handleBoxPaint.color = accentColor
        handleChevronPaint.color = Color.WHITE

        val cornerR = 6f * density
        val halfBox = handleSize / 2f

        if (startX in -30f..(width + 30f)) {
            if (isCutMode) {
                canvas.drawLine(startX, lineTop, startX, lineBottom, dashedLinePaint)
            } else {
                canvas.drawLine(startX, lineTop, startX, lineBottom, handleLinePaint)
            }
            val boxCenterY = lineBottom - halfBox + 2f * density
            rectF.set(startX - halfBox, boxCenterY - halfBox, startX + halfBox, boxCenterY + halfBox)
            canvas.drawRoundRect(rectF, cornerR, cornerR, handleBoxPaint)

            val cw = 4f * density
            val ch = 4.5f * density
            chevronPath.reset()
            chevronPath.moveTo(startX - cw * 0.5f, boxCenterY - ch)
            chevronPath.lineTo(startX + cw * 0.7f, boxCenterY)
            chevronPath.lineTo(startX - cw * 0.5f, boxCenterY + ch)
            canvas.drawPath(chevronPath, handleChevronPaint)
        }

        if (endX in -30f..(width + 30f)) {
            if (isCutMode) {
                canvas.drawLine(endX, lineTop, endX, lineBottom, dashedLinePaint)
            } else {
                canvas.drawLine(endX, lineTop, endX, lineBottom, handleLinePaint)
            }
            val boxCenterY = lineTop + halfBox - 2f * density
            rectF.set(endX - halfBox, boxCenterY - halfBox, endX + halfBox, boxCenterY + halfBox)
            canvas.drawRoundRect(rectF, cornerR, cornerR, handleBoxPaint)

            val cw = 4f * density
            val ch = 4.5f * density
            chevronPath.reset()
            chevronPath.moveTo(endX + cw * 0.5f, boxCenterY - ch)
            chevronPath.lineTo(endX - cw * 0.7f, boxCenterY)
            chevronPath.lineTo(endX + cw * 0.5f, boxCenterY + ch)
            canvas.drawPath(chevronPath, handleChevronPaint)
        }
    }

    private fun formatMmSs(totalSec: Int): String {
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) {
            String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.ROOT, "%02d:%02d", m, s)
        }
    }

    private fun formatMmSsTenths(ms: Long): String {
        val clamped = ms.coerceAtLeast(0L)
        val totalSec = clamped / 1000L
        val tenths = (clamped % 1000L) / 100L
        val m = (totalSec / 60L)
        val s = (totalSec % 60L)
        return String.format(Locale.ROOT, "%02d:%02d.%d", m, s, tenths)
    }
}
