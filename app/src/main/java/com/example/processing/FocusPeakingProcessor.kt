package com.example.processing

import android.graphics.Bitmap
import android.graphics.Color
import androidx.camera.core.ImageProxy
import kotlin.math.abs

/**
 * Computes real-time Sobel edge focus-peaking mask from CameraX ImageAnalysis Y-plane
 * for Manual / Pro / Macro focusing.
 */
object FocusPeakingProcessor {

    fun computeFocusPeakingOverlay(image: ImageProxy, threshold: Int = 58): Bitmap {
        val yPlane = image.planes[0]
        val buf = yPlane.buffer
        val stride = yPlane.rowStride
        val srcW = image.width
        val srcH = image.height

        // Subsample 4x for smooth 30fps live overlay without lagging low-end devices
        val step = 4
        val outW = (srcW / step).coerceAtLeast(32)
        val outH = (srcH / step).coerceAtLeast(32)
        val pixels = IntArray(outW * outH)

        for (oy in 1 until outH - 1) {
            val y = oy * step
            for (ox in 1 until outW - 1) {
                val x = ox * step
                val left = buf.get(y * stride + (x - step)).toInt() and 0xFF
                val right = buf.get(y * stride + (x + step)).toInt() and 0xFF
                val up = buf.get((y - step) * stride + x).toInt() and 0xFF
                val down = buf.get((y + step) * stride + x).toInt() and 0xFF

                val gx = abs(right - left)
                val gy = abs(down - up)
                val mag = gx + gy
                if (mag > threshold) {
                    pixels[oy * outW + ox] = Color.argb(210, 34, 211, 238) // High-contrast cyan
                } else {
                    pixels[oy * outW + ox] = Color.TRANSPARENT
                }
            }
        }
        return Bitmap.createBitmap(pixels, outW, outH, Bitmap.Config.ARGB_8888)
    }
}
