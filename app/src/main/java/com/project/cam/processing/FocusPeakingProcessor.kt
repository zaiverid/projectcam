package com.project.cam.processing

import android.graphics.Bitmap
import android.graphics.Color
import androidx.camera.core.ImageProxy
import kotlin.math.abs

object FocusPeakingProcessor {

    fun computeFocusPeakingOverlay(image: ImageProxy, threshold: Int = 58): Bitmap? {
        if (image.planes.isEmpty() || image.width < 32 || image.height < 32) return null
        val yPlane = image.planes[0]
        val buf = yPlane.buffer
        val limit = buf.limit()
        val stride = yPlane.rowStride
        val srcW = image.width
        val srcH = image.height

        val step = 4
        val outW = (srcW / step).coerceAtLeast(32)
        val outH = (srcH / step).coerceAtLeast(32)
        val pixels = IntArray(outW * outH)

        for (oy in 1 until outH - 1) {
            val y = oy * step
            for (ox in 1 until outW - 1) {
                val x = ox * step
                val lIdx = (y * stride + (x - step)).coerceIn(0, limit - 1)
                val rIdx = (y * stride + (x + step)).coerceIn(0, limit - 1)
                val uIdx = ((y - step) * stride + x).coerceIn(0, limit - 1)
                val dIdx = ((y + step) * stride + x).coerceIn(0, limit - 1)

                val left = buf.get(lIdx).toInt() and 0xFF
                val right = buf.get(rIdx).toInt() and 0xFF
                val up = buf.get(uIdx).toInt() and 0xFF
                val down = buf.get(dIdx).toInt() and 0xFF

                val mag = abs(right - left) + abs(down - up)
                pixels[oy * outW + ox] = if (mag > threshold) {
                    Color.argb(210, 34, 211, 238)
                } else {
                    Color.TRANSPARENT
                }
            }
        }
        return Bitmap.createBitmap(pixels, outW, outH, Bitmap.Config.ARGB_8888)
    }
}
