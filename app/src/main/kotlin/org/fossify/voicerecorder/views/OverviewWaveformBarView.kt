package org.fossify.voicerecorder.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.graphics.ColorUtils
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class OverviewWaveformBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    interface Listener {
        fun onOverviewSelectionChanged(startMs: Long, endMs: Long)
        fun onOverviewScrubOrPan(positionMs: Long)
    }

    private enum class DragTarget {
        NONE,
        HANDLE_START,
        HANDLE_END,
        VIEWPORT_PAN,
        SCRUB_JUMP
    }

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    var accentColor: Int = Color.parseColor("#0288D1")
        set(value) {
            field = value
            invalidate()
        }

    var waveBarColor: Int = Color.WHITE
        set(value) {
            field = value
            invalidate()
        }

    var listener: Listener? = null

    private var peaks: FloatArray = FloatArray(0)
    private var totalDurationMs: Long = 0L
    private var selectionStartMs: Long = 0L
    private var selectionEndMs: Long = 0L
    private var cursorMs: Long = 0L
    private var viewportStartMs: Float = 0f
    private var visibleSpanMs: Float = 0f

    var pendingPlacement: EditableWaveformView.PendingPlacementTarget = EditableWaveformView.PendingPlacementTarget.NONE
        set(value) {
            field = value
            invalidate()
        }

    private var dragTarget = DragTarget.NONE
    private var downX = 0f
    private var lastX = 0f
    private var isDragging = false

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val selectionFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val viewportFramePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * density
    }
    private val handleBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val handleChevronPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val playheadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
    }

    private val rectF = RectF()
    private val chevronPath = Path()

    init {
        setWillNotDraw(false)
        setBackgroundColor(Color.TRANSPARENT)
    }

    fun setData(
        peaks: FloatArray,
        durationMs: Long,
        startMs: Long,
        endMs: Long,
        cursorMs: Long,
        viewportStartMs: Float,
        visibleSpanMs: Float
    ) {
        this.peaks = peaks
        this.totalDurationMs = max(1000L, durationMs)
        this.selectionStartMs = startMs.coerceIn(0L, this.totalDurationMs)
        this.selectionEndMs = endMs.coerceIn(this.selectionStartMs, this.totalDurationMs)
        this.cursorMs = cursorMs.coerceIn(0L, this.totalDurationMs)
        this.viewportStartMs = viewportStartMs.coerceAtLeast(0f)
        this.visibleSpanMs = visibleSpanMs.coerceIn(0f, this.totalDurationMs.toFloat())
        invalidate()
    }

    private fun msToX(ms: Float): Float {
        val w = width.toFloat()
        if (totalDurationMs <= 0L || w <= 0f) return 0f
        return (ms / totalDurationMs.toFloat()) * w
    }

    private fun xToMs(x: Float): Float {
        val w = width.toFloat()
        if (totalDurationMs <= 0L || w <= 0f) return 0f
        return ((x / w) * totalDurationMs.toFloat()).coerceIn(0f, totalDurationMs.toFloat())
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (totalDurationMs <= 0L || width <= 0) return super.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = event.x
                lastX = event.x
                isDragging = false

                if (pendingPlacement != EditableWaveformView.PendingPlacementTarget.NONE) {
                    dragTarget = DragTarget.SCRUB_JUMP
                    applyPendingPlacementAt(event.x)
                    return true
                }

                val startX = msToX(selectionStartMs.toFloat())
                val endX = msToX(selectionEndMs.toFloat())
                val handleRadius = 24f * density

                val distStart = abs(event.x - startX)
                val distEnd = abs(event.x - endX)

                dragTarget = when {
                    distStart <= handleRadius && distStart <= distEnd -> DragTarget.HANDLE_START
                    distEnd <= handleRadius -> DragTarget.HANDLE_END
                    else -> {
                        val vpLeft = msToX(viewportStartMs)
                        val vpRight = msToX(viewportStartMs + visibleSpanMs)
                        if (visibleSpanMs > 0f && event.x in vpLeft..vpRight) {
                            DragTarget.VIEWPORT_PAN
                        } else {
                            DragTarget.SCRUB_JUMP
                        }
                    }
                }
                if (dragTarget == DragTarget.SCRUB_JUMP) {
                    listener?.onOverviewScrubOrPan(xToMs(event.x).toLong())
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!isDragging && abs(event.x - downX) > touchSlop) {
                    isDragging = true
                }
                if (isDragging || pendingPlacement != EditableWaveformView.PendingPlacementTarget.NONE) {
                    val stepDx = event.x - lastX
                    lastX = event.x

                    if (pendingPlacement != EditableWaveformView.PendingPlacementTarget.NONE) {
                        applyPendingPlacementAt(event.x)
                        return true
                    }

                    when (dragTarget) {
                        DragTarget.HANDLE_START -> {
                            val newStart = xToMs(event.x).toLong().coerceIn(0L, (selectionEndMs - 200L).coerceAtLeast(0L))
                            selectionStartMs = newStart
                            listener?.onOverviewSelectionChanged(selectionStartMs, selectionEndMs)
                            invalidate()
                        }

                        DragTarget.HANDLE_END -> {
                            val newEnd = xToMs(event.x).toLong().coerceIn((selectionStartMs + 200L).coerceAtMost(totalDurationMs), totalDurationMs)
                            selectionEndMs = newEnd
                            listener?.onOverviewSelectionChanged(selectionStartMs, selectionEndMs)
                            invalidate()
                        }

                        DragTarget.VIEWPORT_PAN -> {
                            val deltaMs = (stepDx / width.toFloat()) * totalDurationMs.toFloat()
                            viewportStartMs = (viewportStartMs + deltaMs).coerceIn(0f, (totalDurationMs.toFloat() - visibleSpanMs).coerceAtLeast(0f))
                            listener?.onOverviewScrubOrPan(viewportStartMs.toLong())
                            invalidate()
                        }

                        DragTarget.SCRUB_JUMP -> {
                            val targetMs = xToMs(event.x).toLong()
                            listener?.onOverviewScrubOrPan(targetMs)
                        }

                        DragTarget.NONE -> Unit
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (pendingPlacement != EditableWaveformView.PendingPlacementTarget.NONE) {
                    applyPendingPlacementAt(event.x)
                }
                isDragging = false
                dragTarget = DragTarget.NONE
                performClick()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    private fun applyPendingPlacementAt(x: Float) {
        val tappedMs = xToMs(x).toLong().coerceIn(0L, totalDurationMs)
        if (pendingPlacement == EditableWaveformView.PendingPlacementTarget.START) {
            selectionStartMs = tappedMs.coerceIn(0L, (selectionEndMs - 200L).coerceAtLeast(0L))
        } else if (pendingPlacement == EditableWaveformView.PendingPlacementTarget.END) {
            selectionEndMs = tappedMs.coerceIn((selectionStartMs + 200L).coerceAtMost(totalDurationMs), totalDurationMs)
        }
        listener?.onOverviewSelectionChanged(selectionStartMs, selectionEndMs)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val isLight = ColorUtils.calculateLuminance(waveBarColor) < 0.45

        // Background pill track surface
        bgPaint.color = waveBarColor
        bgPaint.alpha = if (isLight) 22 else 32
        rectF.set(0f, 4f * density, w, h - 4f * density)
        canvas.drawRoundRect(rectF, h / 2f, h / 2f, bgPaint)

        // Selection range highlight fill
        val selLeft = msToX(selectionStartMs.toFloat())
        val selRight = msToX(selectionEndMs.toFloat())
        selectionFillPaint.color = accentColor
        selectionFillPaint.alpha = 55
        canvas.drawRect(selLeft, 4f * density, selRight, h - 4f * density, selectionFillPaint)

        // Waveform bars
        if (peaks.isNotEmpty()) {
            val barCount = min(peaks.size, (w / (2f * density)).toInt()).coerceAtLeast(32)
            val step = w / barCount.toFloat()
            val barW = (step * 0.55f).coerceAtLeast(1.2f * density)
            val centerY = h / 2f
            val maxH = (h * 0.76f).coerceAtLeast(12f * density)
            val minH = 2.5f * density

            for (i in 0 until barCount) {
                val x = i * step + step / 2f
                val pIdx = ((i.toFloat() / barCount) * peaks.lastIndex).toInt().coerceIn(0, peaks.lastIndex)
                val peakVal = peaks[pIdx]
                val barH = (minH + peakVal * (maxH - minH)).coerceAtLeast(minH)

                val centerMs = (i.toFloat() / barCount) * totalDurationMs
                val inside = centerMs in selectionStartMs.toFloat()..selectionEndMs.toFloat()

                barPaint.color = waveBarColor
                barPaint.alpha = if (inside) 240 else if (isLight) 100 else 75
                rectF.set(x - barW / 2f, centerY - barH / 2f, x + barW / 2f, centerY + barH / 2f)
                canvas.drawRoundRect(rectF, barW / 2f, barW / 2f, barPaint)
            }
        }

        // Viewport rect frame when zoomed in
        if (visibleSpanMs > 0f && visibleSpanMs < totalDurationMs.toFloat() * 0.98f) {
            val vpLeft = msToX(viewportStartMs)
            val vpRight = msToX(viewportStartMs + visibleSpanMs)
            viewportFramePaint.color = waveBarColor
            viewportFramePaint.alpha = if (isLight) 180 else 220
            rectF.set(vpLeft, 2f * density, vpRight, h - 2f * density)
            canvas.drawRoundRect(rectF, 6f * density, 6f * density, viewportFramePaint)
        }

        // Playhead hairline
        val cx = msToX(cursorMs.toFloat())
        playheadPaint.color = ColorUtils.blendARGB(accentColor, Color.WHITE, 0.2f)
        canvas.drawLine(cx, 0f, cx, h, playheadPaint)

        // Selection handles < and >
        handleBoxPaint.color = accentColor
        handleChevronPaint.color = Color.WHITE

        val handleW = 16f * density
        val handleH = h - 4f * density
        val cornerR = 4f * density

        // Start handle <
        if (selLeft in -20f..(w + 20f)) {
            rectF.set(selLeft - handleW / 2f, 2f * density, selLeft + handleW / 2f, h - 2f * density)
            canvas.drawRoundRect(rectF, cornerR, cornerR, handleBoxPaint)

            chevronPath.reset()
            val midY = h / 2f
            chevronPath.moveTo(selLeft + 2.5f * density, midY - 4.5f * density)
            chevronPath.lineTo(selLeft - 2.5f * density, midY)
            chevronPath.lineTo(selLeft + 2.5f * density, midY + 4.5f * density)
            canvas.drawPath(chevronPath, handleChevronPaint)
        }

        // End handle >
        if (selRight in -20f..(w + 20f)) {
            rectF.set(selRight - handleW / 2f, 2f * density, selRight + handleW / 2f, h - 2f * density)
            canvas.drawRoundRect(rectF, cornerR, cornerR, handleBoxPaint)

            chevronPath.reset()
            val midY = h / 2f
            chevronPath.moveTo(selRight - 2.5f * density, midY - 4.5f * density)
            chevronPath.lineTo(selRight + 2.5f * density, midY)
            chevronPath.lineTo(selRight - 2.5f * density, midY + 4.5f * density)
            canvas.drawPath(chevronPath, handleChevronPaint)
        }
    }
}
