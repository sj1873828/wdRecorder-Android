package org.fossify.voicerecorder.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.graphics.ColorUtils
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class WaveformSeekBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    interface OnWaveformSeekListener {
        fun onProgressChanged(progress: Int, fromUser: Boolean)
        fun onStartTrackingTouch()
        fun onStopTrackingTouch()
    }

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    var max: Int = 100
        set(value) {
            field = max(1, value)
            invalidate()
        }

    var progress: Int = 0
        set(value) {
            field = value.coerceIn(0, max)
            invalidate()
        }

    var textColor: Int = Color.WHITE
        set(value) {
            field = value
            invalidate()
        }

    var primaryColor: Int = Color.parseColor("#0288D1")
        set(value) {
            field = value
            invalidate()
        }

    var waveBackgroundColor: Int = Color.TRANSPARENT
        set(value) {
            field = value
            invalidate()
        }

    var onSeekListener: OnWaveformSeekListener? = null

    var progressTintList: android.content.res.ColorStateList? = null
        set(value) {
            field = value
            value?.defaultColor?.let { primaryColor = it }
            invalidate()
        }

    var thumbTintList: android.content.res.ColorStateList? = null
        set(value) {
            field = value
            value?.defaultColor?.let { primaryColor = it }
            invalidate()
        }

    fun setOnWaveformSeekListener(listener: OnWaveformSeekListener?) {
        onSeekListener = listener
    }

    private var peaks: FloatArray? = null
    private var isLoopActive = false
    private var loopStartFraction = 0f
    private var loopEndFraction = 1f

    private var isDragging = false
    private var downX = 0f

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val loopRangePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rectF = RectF()

    init {
        setWillNotDraw(false)
        setBackgroundColor(Color.TRANSPARENT)
    }

    fun setColors(text: Int, primary: Int, bg: Int) {
        textColor = text
        primaryColor = primary
        waveBackgroundColor = bg
    }

    fun setWavePeaks(newPeaks: FloatArray?) {
        peaks = newPeaks
        invalidate()
    }

    fun setLoopRange(active: Boolean, startFraction: Float, endFraction: Float) {
        isLoopActive = active
        loopStartFraction = startFraction.coerceIn(0f, 1f)
        loopEndFraction = endFraction.coerceIn(loopStartFraction, 1f)
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (max <= 0) return super.onTouchEvent(event)

        val w = width.toFloat()
        if (w <= 0f) return super.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = event.x
                isDragging = false
                onSeekListener?.onStartTrackingTouch()
                updateProgressFromTouch(event.x)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = abs(event.x - downX)
                if (!isDragging && dx > touchSlop) {
                    isDragging = true
                }
                updateProgressFromTouch(event.x)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                updateProgressFromTouch(event.x)
                onSeekListener?.onStopTrackingTouch()
                isDragging = false
                performClick()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    private fun updateProgressFromTouch(x: Float) {
        val w = width.toFloat() - paddingStart - paddingEnd
        if (w <= 0f) return
        val relX = (x - paddingStart).coerceIn(0f, w)
        val fraction = relX / w
        val newProg = (fraction * max).toInt().coerceIn(0, max)
        if (newProg != progress) {
            progress = newProg
            onSeekListener?.onProgressChanged(newProg, true)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val contentLeft = paddingStart.toFloat()
        val contentRight = w - paddingEnd.toFloat()
        val contentTop = paddingTop.toFloat()
        val contentBottom = h - paddingBottom.toFloat()
        val contentWidth = contentRight - contentLeft
        val contentHeight = contentBottom - contentTop

        if (contentWidth <= 0f || contentHeight <= 0f) return

        // Draw loop range highlight if active
        if (isLoopActive) {
            val loopLeft = contentLeft + loopStartFraction * contentWidth
            val loopRight = contentLeft + loopEndFraction * contentWidth
            loopRangePaint.color = primaryColor
            loopRangePaint.alpha = 45
            canvas.drawRect(loopLeft, contentTop, loopRight, contentBottom, loopRangePaint)
        }

        val currentPeaks = peaks
        val barCount = 48.min(contentWidth / (3f * density)).toInt().coerceAtLeast(16)
        val step = contentWidth / barCount.toFloat()
        val barW = (step * 0.55f).coerceAtLeast(1.5f * density)
        val radius = barW / 2f
        val centerY = (contentTop + contentBottom) / 2f
        val maxH = contentHeight * 0.85f
        val minH = 3f * density

        val progressFraction = if (max > 0) progress.toFloat() / max.toFloat() else 0f
        val splitX = contentLeft + progressFraction * contentWidth

        val isLight = ColorUtils.calculateLuminance(textColor) < 0.45

        for (i in 0 until barCount) {
            val x = contentLeft + i * step + step / 2f
            val peakVal = if (currentPeaks != null && currentPeaks.isNotEmpty()) {
                val pIdx = ((i.toFloat() / barCount) * currentPeaks.lastIndex).toInt().coerceIn(0, currentPeaks.lastIndex)
                currentPeaks[pIdx]
            } else {
                0.35f
            }

            val barH = (minH + peakVal * (maxH - minH)).coerceAtLeast(minH)
            val isPlayed = x <= splitX

            barPaint.color = if (isPlayed) primaryColor else textColor
            barPaint.alpha = if (isPlayed) {
                255
            } else {
                if (isLight) 115 else 85
            }

            rectF.set(x - barW / 2f, centerY - barH / 2f, x + barW / 2f, centerY + barH / 2f)
            canvas.drawRoundRect(rectF, radius, radius, barPaint)
        }

        // Draw playhead indicator thumb line
        thumbPaint.color = primaryColor
        canvas.drawRect(splitX - 1.2f * density, contentTop, splitX + 1.2f * density, contentBottom, thumbPaint)
    }

    private fun Int.min(other: Float): Int = if (this < other) this else other.toInt()
}
