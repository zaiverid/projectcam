package com.example.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.cos
import kotlin.math.sin

/**
 * Lightweight Canvas overlay drawn over CameraX PreviewView:
 * - 3x3 Rule-of-Thirds Grid
 * - Horizon Spirit Level indicator (turns green when level)
 * - Tap-to-Focus reticle
 * - Moon / Face bounding box reticle
 * - Real-time Focus Peaking cyan edge overlay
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

    private var rollDegrees: Float = 0f
    private var isLevel: Boolean = true
    private var focusX: Float = -1f
    private var focusY: Float = -1f
    private var detectedBoxNormalized: RectF? = null
    private var detectedLabel: String = ""
    private var focusPeakingBitmap: Bitmap? = null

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

    fun updateLevel(rollDeg: Float, level: Boolean) {
        rollDegrees = rollDeg
        isLevel = level
        if (showLevel) invalidate()
    }

    fun showFocusReticle(x: Float, y: Float) {
        focusX = x
        focusY = y
        invalidate()
        postDelayed({
            focusX = -1f
            focusY = -1f
            invalidate()
        }, 1400L)
    }

    fun updateDetectionBox(boxNormalized: RectF?, label: String) {
        detectedBoxNormalized = boxNormalized
        detectedLabel = label
        invalidate()
    }

    fun updateFocusPeaking(bitmap: Bitmap?) {
        focusPeakingBitmap = bitmap
        invalidate()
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

        // 3x3 Rule-of-thirds grid
        if (showGrid) {
            val thirdW = w / 3f
            val thirdH = h / 3f
            canvas.drawLine(thirdW, 0f, thirdW, h, gridPaint)
            canvas.drawLine(thirdW * 2f, 0f, thirdW * 2f, h, gridPaint)
            canvas.drawLine(0f, thirdH, w, thirdH, gridPaint)
            canvas.drawLine(0f, thirdH * 2f, w, thirdH * 2f, gridPaint)
        }

        // Center spirit level indicator
        if (showLevel) {
            val cx = w / 2f
            val cy = h / 2f
            val halfSpan = 56f
            levelPaint.color = if (isLevel) Color.parseColor("#22C55E") else Color.argb(180, 255, 255, 255)
            // Static reference tick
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
