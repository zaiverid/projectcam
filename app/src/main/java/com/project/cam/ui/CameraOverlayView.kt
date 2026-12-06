package com.project.cam.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.project.cam.storage.AspectRatioMode
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Lightweight Canvas overlay drawn over CameraX PreviewView:
 * - Live aspect ratio framing bars (4:3, 16:9, 1:1, 3:4)
 * - 3x3 Rule-of-Thirds Grid
 * - Horizon Spirit Level indicator (turns green when level)
 * - Tap-to-Focus reticle
 * - Moon / Face bounding box reticle
 * - Leak-free Focus Peaking cyan edge overlay
 */
class CameraOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var showGrid: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    var showLevel: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    var aspectRatio: AspectRatioMode = AspectRatioMode.RATIO_4_3
        set(value) {
            field = value
            invalidate()
        }

    private var rollDegrees: Float = 0f
    private var isLevel: Boolean = true
    private var focusX: Float = -1f
    private var focusY: Float = -1f
    private var detectedBoxNormalized: RectF? = null
    private var detectedLabel: String = ""
    private var focusPeakingBitmap: Bitmap? = null

    private val maskPaint = Paint().apply {
        color = Color.argb(215, 0, 0, 0)
        style = Paint.Style.FILL
    }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(90, 255, 255, 255)
        strokeWidth = 1.5f
    }

    private val levelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeWidth = 3f
        strokeCap = Paint.Cap.ROUND
    }

    private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFC107")
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    private val detectionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#22D3EE")
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    private val detectionTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#22D3EE")
        textSize = 30f
        isFakeBoldText = true
    }

    private val peakingRect = Rect()
    private val clearFocusRunnable = Runnable {
        focusX = -1f
        focusY = -1f
        invalidate()
    }

    fun updateLevel(rollDeg: Float, level: Boolean) {
        rollDegrees = rollDeg
        isLevel = level
        if (showLevel) invalidate()
    }

    fun showFocusReticle(x: Float, y: Float) {
        removeCallbacks(clearFocusRunnable)
        focusX = x
        focusY = y
        invalidate()
        postDelayed(clearFocusRunnable, 1400L)
    }

    fun updateDetectionBox(boxNormalized: RectF?, label: String) {
        detectedBoxNormalized = boxNormalized
        detectedLabel = label
        invalidate()
    }

    fun updateFocusPeaking(bitmap: Bitmap?) {
        val old = focusPeakingBitmap
        focusPeakingBitmap = bitmap
        if (old != null && old != bitmap && !old.isRecycled) {
            old.recycle()
        }
        invalidate()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(clearFocusRunnable)
        focusPeakingBitmap?.let { if (!it.isRecycled) it.recycle() }
        focusPeakingBitmap = null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Focus peaking edge mask
        focusPeakingBitmap?.let { bmp ->
            if (!bmp.isRecycled) {
                peakingRect.set(0, 0, width, height)
                canvas.drawBitmap(bmp, null, peakingRect, null)
            }
        }

        // Compute framing box for selected aspect ratio (portrait orientation convention)
        val targetWOverH = when (aspectRatio) {
            AspectRatioMode.RATIO_16_9 -> 9f / 16f
            AspectRatioMode.RATIO_1_1 -> 1f
            AspectRatioMode.RATIO_3_4, AspectRatioMode.RATIO_4_3 -> 3f / 4f
        }
        val viewRatio = w / h
        var frameL = 0f
        var frameT = 0f
        var frameR = w
        var frameB = h

        if (abs(viewRatio - targetWOverH) > 0.02f) {
            if (viewRatio > targetWOverH) {
                val frameW = h * targetWOverH
                val padX = (w - frameW) / 2f
                frameL = padX
                frameR = w - padX
                canvas.drawRect(0f, 0f, frameL, h, maskPaint)
                canvas.drawRect(frameR, 0f, w, h, maskPaint)
            } else {
                val frameH = w / targetWOverH
                val padY = (h - frameH) / 2f
                frameT = padY
                frameB = h - padY
                canvas.drawRect(0f, 0f, w, frameT, maskPaint)
                canvas.drawRect(0f, frameB, w, h, maskPaint)
            }
        }

        // 3x3 Rule-of-thirds grid inside active aspect frame
        if (showGrid) {
            val fw = frameR - frameL
            val fh = frameB - frameT
            val thirdW = fw / 3f
            val thirdH = fh / 3f
            canvas.drawLine(frameL + thirdW, frameT, frameL + thirdW, frameB, gridPaint)
            canvas.drawLine(frameL + thirdW * 2f, frameT, frameL + thirdW * 2f, frameB, gridPaint)
            canvas.drawLine(frameL, frameT + thirdH, frameR, frameT + thirdH, gridPaint)
            canvas.drawLine(frameL, frameT + thirdH * 2f, frameR, frameT + thirdH * 2f, gridPaint)
        }

        // Center spirit level indicator
        if (showLevel) {
            val cx = w / 2f
            val cy = h / 2f
            val halfSpan = 56f
            levelPaint.color = if (isLevel) Color.parseColor("#22C55E") else Color.argb(180, 255, 255, 255)
            canvas.drawLine(cx - 72f, cy, cx - 60f, cy, gridPaint)
            canvas.drawLine(cx + 60f, cy, cx + 72f, cy, gridPaint)

            val rad = Math.toRadians((-rollDegrees.coerceIn(-45f, 45f)).toDouble())
            val dx = (cos(rad) * halfSpan).toFloat()
            val dy = (sin(rad) * halfSpan).toFloat()
            canvas.drawLine(cx - dx, cy - dy, cx + dx, cy + dy, levelPaint)
        }

        // Tap-to-focus square
        if (focusX >= 0f && focusY >= 0f) {
            val r = 46f
            canvas.drawRect(focusX - r, focusY - r, focusX + r, focusY + r, focusPaint)
        }

        // Moon / Face AI reticle
        detectedBoxNormalized?.let { box ->
            val left = box.left * w
            val top = box.top * h
            val right = box.right * w
            val bottom = box.bottom * h
            canvas.drawRect(left, top, right, bottom, detectionPaint)
            if (detectedLabel.isNotEmpty()) {
                canvas.drawText(detectedLabel, left, (top - 12f).coerceAtLeast(36f), detectionTextPaint)
            }
        }
    }
}
