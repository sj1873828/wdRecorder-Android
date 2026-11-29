package org.fossify.voicerecorder.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

class RecordingWaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    interface OnTimelineInteractionListener {
        fun onScrubStart()
        fun onScrub(positionMs: Long)
        fun onScrubEnd(positionMs: Long)
        fun onBookmarkTapped(bookmarkMs: Long, index: Int)
    }

    companion object {
        const val SAMPLE_INTERVAL_MS = 100L
    }

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val barWidth = 3f * density
    private val barGap = 5f * density
    private val barStep = barWidth + barGap
    private val pxPerSecond = 10f * barStep // 10 samples/sec * 8dp = 80dp/sec
    private val pxPerMs = pxPerSecond / 1000f

    private val rulerHeight = 42f * density
    private val bottomPinSpace = 28f * density

    private val samples = ArrayList<Float>()
    private val pauseMarks = ArrayList<Long>()
    private val bookmarks = ArrayList<Long>()

    private var totalRecordedMs = 0L
    private var targetCursorMs = 0f
    private var displayCursorMs = 0f
    private var lastFrameTimeMs = 0L
    private var isPreviewPlaying = false
    private var previewAnchorMs = 0L
    private var previewAnchorUptimeMs = 0L

    var isLiveRecording: Boolean = false
        set(value) {
            field = value
            if (value) {
                isPreviewPlaying = false
                lastFrameTimeMs = SystemClock.uptimeMillis()
            }
            postInvalidateOnAnimation()
        }

    var isScrubbingEnabled: Boolean = false

    var isPausedState: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var chunkColor: Int = Color.parseColor("#0288D1")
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

    var interactionListener: OnTimelineInteractionListener? = null

    private var playheadShaderDirty = true
    private var lastShaderHeight = -1

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val rulerLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val rulerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11f * density
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        fontFeatureSettings = "tnum"
    }
    private val playheadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val markerStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }
    private val pauseBadgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val pauseBadgeBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }

    private val rectF = RectF()
    private val tagPath = Path()

    private var downX = 0f
    private var lastTouchX = 0f
    private var isDragging = false

    init {
        setWillNotDraw(false)
        setBackgroundColor(Color.TRANSPARENT)
    }

    fun getCurrentCursorMs(): Long = targetCursorMs.toLong().coerceIn(0L, totalRecordedMs)

    fun getTotalRecordedMs(): Long = totalRecordedMs

    fun update(amplitude: Int, elapsedMs: Long = -1L, preSmoothed: Float = -1f) {
        val smoothed = if (preSmoothed in 0f..1f) {
            preSmoothed.coerceIn(0.06f, 1f)
        } else {
            val clamped = amplitude.coerceIn(0, 32767) / 32767f
            val normalized = if (clamped < 0.015f) {
                0.06f
            } else {
                sqrt(clamped.toDouble()).toFloat().coerceIn(0.08f, 1f)
            }
            val prev = samples.lastOrNull() ?: 0.08f
            (normalized * 0.80f + prev * 0.20f).coerceIn(0.06f, 1f)
        }
        samples.add(smoothed)

        val computedMs = if (elapsedMs > 0L) {
            maxOf(elapsedMs, samples.size * SAMPLE_INTERVAL_MS)
        } else {
            samples.size * SAMPLE_INTERVAL_MS
        }
        totalRecordedMs = computedMs
        targetCursorMs = computedMs.toFloat()
        if (abs(targetCursorMs - displayCursorMs) > 320f) {
            displayCursorMs = targetCursorMs
        }
        postInvalidateOnAnimation()
    }

    fun setPreviewPlaybackSync(isPlaying: Boolean, positionMs: Long, forceSnap: Boolean = false) {
        val clamped = positionMs.coerceIn(0L, totalRecordedMs)
        val now = SystemClock.uptimeMillis()
        val wasPlaying = isPreviewPlaying
        isPreviewPlaying = isPlaying

        if (forceSnap || !isPlaying) {
            previewAnchorMs = clamped
            previewAnchorUptimeMs = now
            targetCursorMs = clamped.toFloat()
            displayCursorMs = clamped.toFloat()
        } else {
            val staleWarmup = wasPlaying && clamped == previewAnchorMs && (now - previewAnchorUptimeMs) < 180L
            if (!staleWarmup || clamped > previewAnchorMs) {
                previewAnchorMs = clamped
                previewAnchorUptimeMs = now
            }
            if (abs(clamped - displayCursorMs) > 450f) {
                displayCursorMs = clamped.toFloat()
                targetCursorMs = clamped.toFloat()
            }
        }
        if (isPlaying && !wasPlaying) {
            lastFrameTimeMs = now
            previewAnchorUptimeMs = now
            postInvalidateOnAnimation()
        } else if (!isPlaying) {
            lastFrameTimeMs = 0L
            invalidate()
        }
    }

    fun syncState(
        amplitudes: List<Float>,
        pauseMarksMs: List<Long>,
        bookmarksMs: List<Long>,
        recordedMs: Long,
        snapCursorToEnd: Boolean = false
    ) {
        samples.clear()
        samples.addAll(amplitudes)
        pauseMarks.clear()
        pauseMarks.addAll(pauseMarksMs)
        bookmarks.clear()
        bookmarks.addAll(bookmarksMs)

        totalRecordedMs = maxOf(recordedMs, samples.size * SAMPLE_INTERVAL_MS)
        if (snapCursorToEnd || isLiveRecording) {
            targetCursorMs = totalRecordedMs.toFloat()
            if (!isLiveRecording || abs(targetCursorMs - displayCursorMs) > 260f) {
                displayCursorMs = targetCursorMs
            }
        } else {
            targetCursorMs = targetCursorMs.coerceIn(0f, totalRecordedMs.toFloat())
            displayCursorMs = displayCursorMs.coerceIn(0f, totalRecordedMs.toFloat())
        }
        postInvalidateOnAnimation()
    }

    fun setCursorPositionMs(positionMs: Long, animate: Boolean = false) {
        val clamped = positionMs.coerceIn(0L, totalRecordedMs).toFloat()
        targetCursorMs = clamped
        previewAnchorMs = clamped.toLong()
        if (!animate || !isPreviewPlaying) {
            displayCursorMs = clamped
        }
        postInvalidateOnAnimation()
    }

    fun recreate() {
        samples.clear()
        pauseMarks.clear()
        bookmarks.clear()
        totalRecordedMs = 0L
        targetCursorMs = 0f
        displayCursorMs = 0f
        previewAnchorMs = 0L
        previewAnchorUptimeMs = 0L
        isPreviewPlaying = false
        lastFrameTimeMs = 0L
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isScrubbingEnabled || totalRecordedMs <= 0L) {
            return super.onTouchEvent(event)
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = event.x
                lastTouchX = event.x
                isDragging = false
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dxFromDown = event.x - downX
                if (!isDragging && abs(dxFromDown) > touchSlop) {
                    isDragging = true
                    interactionListener?.onScrubStart()
                }
                if (isDragging) {
                    val stepDx = event.x - lastTouchX
                    lastTouchX = event.x
                    val deltaMs = stepDx / pxPerMs
                    val nextCursor = (targetCursorMs - deltaMs).coerceIn(0f, totalRecordedMs.toFloat())
                    targetCursorMs = nextCursor
                    displayCursorMs = nextCursor
                    previewAnchorMs = nextCursor.toLong()
                    interactionListener?.onScrub(nextCursor.toLong())
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (isDragging) {
                    isDragging = false
                    interactionListener?.onScrubEnd(targetCursorMs.toLong())
                } else {
                    handleTap(event.x)
                }
                performClick()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (isDragging) {
                    isDragging = false
                    interactionListener?.onScrubEnd(targetCursorMs.toLong())
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    private fun handleTap(tapX: Float) {
        if (bookmarks.isEmpty() || width <= 0) return
        val centerX = width / 2f
        val hitThreshold = 26f * density
        var closestIdx = -1
        var closestDist = Float.MAX_VALUE

        bookmarks.forEachIndexed { idx, bmMs ->
            val x = centerX + (bmMs - displayCursorMs) * pxPerMs
            val dist = abs(tapX - x)
            if (dist < hitThreshold && dist < closestDist) {
                closestDist = dist
                closestIdx = idx
            }
        }

        if (closestIdx >= 0) {
            val targetMs = bookmarks[closestIdx]
            setCursorPositionMs(targetMs, animate = true)
            interactionListener?.onBookmarkTapped(targetMs, closestIdx)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        val now = SystemClock.uptimeMillis()
        val dtMs = if (lastFrameTimeMs == 0L) 16f else (now - lastFrameTimeMs).coerceIn(1L, 50L).toFloat()
        lastFrameTimeMs = now

        var needsMoreFrames = false
        when {
            isLiveRecording && !isDragging -> {
                displayCursorMs += dtMs
                val drift = targetCursorMs - displayCursorMs
                if (abs(drift) > 260f) {
                    displayCursorMs = targetCursorMs
                } else {
                    displayCursorMs += drift * 0.06f
                }
                needsMoreFrames = true
            }

            isPreviewPlaying && !isDragging -> {
                val anchorAge = if (previewAnchorUptimeMs == 0L) 0L else (now - previewAnchorUptimeMs).coerceIn(0L, 450L)
                val expectedMs = (previewAnchorMs + anchorAge).toFloat().coerceIn(0f, totalRecordedMs.toFloat())
                val drift = expectedMs - displayCursorMs
                if (abs(drift) > 450f) {
                    displayCursorMs = expectedMs
                } else {
                    var step = dtMs
                    if (drift > 4f) {
                        step += (drift * 0.08f).coerceAtMost(dtMs * 0.5f)
                    } else if (drift < -4f) {
                        val brake = ((-drift - 4f) / 70f).coerceIn(0f, 0.90f)
                        step *= (1f - brake)
                    }
                    displayCursorMs = (displayCursorMs + step).coerceIn(0f, totalRecordedMs.toFloat())
                }
                targetCursorMs = displayCursorMs
                needsMoreFrames = true
            }

            else -> {
                val dtSeconds = dtMs / 1000f
                val cursorDiff = targetCursorMs - displayCursorMs
                if (abs(cursorDiff) > 1.5f) {
                    val alpha = 1f - exp((-18f * dtSeconds).toDouble()).toFloat()
                    displayCursorMs += cursorDiff * alpha
                    needsMoreFrames = true
                } else {
                    displayCursorMs = targetCursorMs
                }
            }
        }

        val centerX = width / 2f
        val waveTop = rulerHeight + 6f * density
        val waveBottom = (height - bottomPinSpace).coerceAtLeast(waveTop + 40f * density)
        val waveCenterY = (waveTop + waveBottom) / 2f
        val maxBarHeight = minOf((waveBottom - waveTop) * 0.62f, 200f * density).coerceAtLeast(16f * density)
        val minDotHeight = 5f * density
        val radius = barWidth / 2f

        val visibleLeftMs = displayCursorMs - centerX / pxPerMs
        val visibleRightMs = displayCursorMs + (width - centerX) / pxPerMs

        // 1. Draw Top Timeline Ruler
        drawTimelineRuler(canvas, centerX, visibleLeftMs, visibleRightMs)

        // 2. Draw Pause Markers along Timeline Ruler
        drawPauseMarkers(canvas, centerX, waveTop, visibleLeftMs, visibleRightMs)

        // 3. Draw Waveform Bars (recorded samples + dimmed trimmed region + dotted future)
        val startSampleIndex = floor((visibleLeftMs - SAMPLE_INTERVAL_MS) / SAMPLE_INTERVAL_MS.toDouble())
            .toInt().coerceAtLeast(0)
        val endSampleIndex = ceil((visibleRightMs + SAMPLE_INTERVAL_MS) / SAMPLE_INTERVAL_MS.toDouble())
            .toInt().coerceAtLeast(startSampleIndex)

        for (i in startSampleIndex..endSampleIndex) {
            val sampleCenterMs = i * SAMPLE_INTERVAL_MS + SAMPLE_INTERVAL_MS / 2f
            val x = centerX + (sampleCenterMs - displayCursorMs) * pxPerMs
            if (x + barWidth < 0f || x - barWidth > width) continue

            if (i < samples.size) {
                val level = samples[i].coerceIn(0.05f, 1f)
                val barHeight = (minDotHeight + level * (maxBarHeight - minDotHeight))
                    .coerceAtLeast(minDotHeight)

                val isPastCursor = !isLiveRecording && sampleCenterMs > displayCursorMs + 20f
                barPaint.color = waveBarColor
                barPaint.alpha = when {
                    isPastCursor -> 85
                    isPausedState -> 215
                    else -> 245
                }

                rectF.set(
                    x - barWidth / 2f,
                    waveCenterY - barHeight / 2f,
                    x + barWidth / 2f,
                    waveCenterY + barHeight / 2f
                )
                canvas.drawRoundRect(rectF, radius, radius, barPaint)
            } else {
                // Dotted baseline ahead of recorded end
                barPaint.color = waveBarColor
                barPaint.alpha = 52
                val dotHeight = 5.5f * density
                rectF.set(
                    x - barWidth / 2f,
                    waveCenterY - dotHeight / 2f,
                    x + barWidth / 2f,
                    waveCenterY + dotHeight / 2f
                )
                canvas.drawRoundRect(rectF, radius, radius, barPaint)
            }
        }

        // 4. Draw Bookmark / Audio Note Pins
        drawBookmarkPins(canvas, centerX, waveCenterY, waveBottom, visibleLeftMs, visibleRightMs)

        // 5. Draw Center Vertical Playhead Line (using app primary color, fading at top & bottom)
        if (playheadShaderDirty || lastShaderHeight != height) {
            lastShaderHeight = height
            playheadShaderDirty = false
            val lineTop = rulerHeight * 0.45f
            val lineBottom = (height - 4f * density).coerceAtLeast(lineTop + 40f * density)
            val transparentPrimary = Color.argb(0, Color.red(chunkColor), Color.green(chunkColor), Color.blue(chunkColor))
            playheadPaint.shader = LinearGradient(
                0f,
                lineTop,
                0f,
                lineBottom,
                intArrayOf(transparentPrimary, chunkColor, chunkColor, transparentPrimary),
                floatArrayOf(0f, 0.14f, 0.86f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        val playheadTop = rulerHeight * 0.45f
        val playheadBottom = (height - 4f * density).coerceAtLeast(playheadTop + 40f * density)
        canvas.drawLine(centerX, playheadTop, centerX, playheadBottom, playheadPaint)

        if (needsMoreFrames) {
            postInvalidateOnAnimation()
        } else {
            lastFrameTimeMs = 0L
        }
    }

    private fun drawTimelineRuler(
        canvas: Canvas,
        centerX: Float,
        visibleLeftMs: Float,
        visibleRightMs: Float
    ) {
        val ruleY = rulerHeight - 10f * density
        rulerLinePaint.color = waveBarColor
        rulerLinePaint.alpha = 38
        canvas.drawLine(0f, ruleY, width.toFloat(), ruleY, rulerLinePaint)

        val startSec = floor(visibleLeftMs / 1000.0).toInt().coerceAtLeast(0)
        val endSec = ceil(visibleRightMs / 1000.0).toInt().coerceAtLeast(startSec)

        for (sec in startSec..endSec) {
            val secMs = sec * 1000L
            val x = centerX + (secMs - displayCursorMs) * pxPerMs

            // Major second tick
            rulerLinePaint.color = waveBarColor
            rulerLinePaint.alpha = 85
            canvas.drawLine(x, ruleY, x, ruleY + 8f * density, rulerLinePaint)

            // Timestamp label above major tick
            rulerTextPaint.color = waveBarColor
            rulerTextPaint.alpha = 155
            canvas.drawText(formatRulerTime(sec), x, ruleY - 7f * density, rulerTextPaint)

            // 4 minor sub-ticks between seconds (every 200ms)
            rulerLinePaint.alpha = 45
            for (sub in 1..4) {
                val subX = x + (sub * 200L) * pxPerMs
                if (subX in -10f..(width + 10f)) {
                    canvas.drawLine(subX, ruleY, subX, ruleY + 4f * density, rulerLinePaint)
                }
            }
        }
    }

    private fun drawPauseMarkers(
        canvas: Canvas,
        centerX: Float,
        waveTop: Float,
        visibleLeftMs: Float,
        visibleRightMs: Float
    ) {
        if (pauseMarks.isEmpty()) return
        val ruleY = rulerHeight - 10f * density

        markerStrokePaint.color = chunkColor
        markerStrokePaint.alpha = 185
        pauseBadgePaint.color = chunkColor
        pauseBadgePaint.alpha = 235

        for (pauseMs in pauseMarks) {
            if (pauseMs < visibleLeftMs - 300f || pauseMs > visibleRightMs + 300f) continue
            val x = centerX + (pauseMs - displayCursorMs) * pxPerMs

            // Vertical pause mark tick from ruler into upper waveform
            canvas.drawLine(x, ruleY, x, waveTop + 20f * density, markerStrokePaint)

            // Compact pause badge sitting right on the ruler hairline
            val badgeW = 14f * density
            val badgeH = 12f * density
            rectF.set(x - badgeW / 2f, ruleY - badgeH / 2f, x + badgeW / 2f, ruleY + badgeH / 2f)
            canvas.drawRoundRect(rectF, 4f * density, 4f * density, pauseBadgePaint)

            // Tiny pause bars inside badge
            val barW = 2f * density
            val barH = 6f * density
            val gap = 2f * density
            canvas.drawRect(
                x - gap / 2f - barW,
                ruleY - barH / 2f,
                x - gap / 2f,
                ruleY + barH / 2f,
                pauseBadgeBarPaint
            )
            canvas.drawRect(
                x + gap / 2f,
                ruleY - barH / 2f,
                x + gap / 2f + barW,
                ruleY + barH / 2f,
                pauseBadgeBarPaint
            )
        }
    }

    private fun drawBookmarkPins(
        canvas: Canvas,
        centerX: Float,
        waveCenterY: Float,
        waveBottom: Float,
        visibleLeftMs: Float,
        visibleRightMs: Float
    ) {
        if (bookmarks.isEmpty()) return
        markerStrokePaint.color = chunkColor
        markerStrokePaint.alpha = 255
        markerPaint.color = chunkColor
        markerPaint.alpha = 255

        val pinTop = waveCenterY - 22f * density
        val pinBottom = (waveBottom + 4f * density).coerceAtMost(height - 16f * density)

        for (bmMs in bookmarks) {
            if (bmMs < visibleLeftMs - 400f || bmMs > visibleRightMs + 400f) continue
            val x = centerX + (bmMs - displayCursorMs) * pxPerMs

            // Thin bookmark stem
            canvas.drawLine(x, pinTop, x, pinBottom, markerStrokePaint)

            // Tag / bookmark head at bottom of stem (matching reference screenshot)
            val tagW = 9f * density
            val tagH = 12f * density
            val tipH = 3f * density
            tagPath.reset()
            tagPath.moveTo(x, pinBottom)
            tagPath.lineTo(x + tagW / 2f, pinBottom + tipH)
            tagPath.lineTo(x + tagW / 2f, pinBottom + tagH)
            tagPath.lineTo(x - tagW / 2f, pinBottom + tagH)
            tagPath.lineTo(x - tagW / 2f, pinBottom + tipH)
            tagPath.close()
            canvas.drawPath(tagPath, markerPaint)

            // Small white hole dot inside tag
            barPaint.color = Color.WHITE
            barPaint.alpha = 255
            canvas.drawCircle(x, pinBottom + tagH * 0.55f, 1.4f * density, barPaint)
        }
    }

    private fun formatRulerTime(totalSeconds: Int): String {
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            String.format("%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format("%02d:%02d", minutes, seconds)
        }
    }
}
