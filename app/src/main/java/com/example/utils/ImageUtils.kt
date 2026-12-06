package com.example.utils

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.camera.core.ImageProxy
import com.example.storage.AspectRatioMode
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object ImageUtils {

    /**
     * Converts CameraX ImageProxy (JPEG or YUV_420_888) into an upright ARGB_8888 Bitmap.
     */
    fun imageProxyToBitmap(image: ImageProxy, maxDimension: Int = 0): Bitmap {
        val rawBitmap = if (image.planes.size == 1) {
            val buffer: ByteBuffer = image.planes[0].buffer
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            val opts = BitmapFactory.Options()
            if (maxDimension > 0) {
                opts.inJustDecodeBounds = true
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                opts.inSampleSize = calculateInSampleSize(opts.outWidth, opts.outHeight, maxDimension)
                opts.inJustDecodeBounds = false
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                ?: Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
        } else {
            yuv420ToBitmap(image)
        }

        val rotation = image.imageInfo.rotationDegrees
        val rotated = if (rotation != 0) {
            val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
            val result = Bitmap.createBitmap(
                rawBitmap, 0, 0, rawBitmap.width, rawBitmap.height, matrix, true
            )
            if (result != rawBitmap) rawBitmap.recycle()
            result
        } else {
            rawBitmap
        }

        return if (maxDimension > 0 && max(rotated.width, rotated.height) > maxDimension) {
            val scale = maxDimension.toFloat() / max(rotated.width, rotated.height)
            val targetW = (rotated.width * scale).roundToInt().coerceAtLeast(1)
            val targetH = (rotated.height * scale).roundToInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(rotated, targetW, targetH, true)
            if (scaled != rotated) rotated.recycle()
            scaled
        } else {
            rotated
        }
    }

    /**
     * Fast integer YUV_420_888 -> ARGB_8888 conversion without external JNI/RenderScript dependencies.
     */
    fun yuv420ToBitmap(image: ImageProxy): Bitmap {
        val width = image.width
        val height = image.height
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val uvRowStride = uPlane.rowStride
        val uvPixelStride = uPlane.pixelStride

        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            val yRowOffset = y * yRowStride
            val uvRowOffset = (y shr 1) * uvRowStride
            for (x in 0 until width) {
                val yVal = (yBuf.get(yRowOffset + x).toInt() and 0xFF) - 16
                val uvIdx = uvRowOffset + (x shr 1) * uvPixelStride
                val uVal = (uBuf.get(uvIdx).toInt() and 0xFF) - 128
                val vVal = (vBuf.get(uvIdx).toInt() and 0xFF) - 128

                val y1192 = if (yVal < 0) 0 else 1192 * yVal
                var r = (y1192 + 1634 * vVal) shr 10
                var g = (y1192 - 833 * vVal - 400 * uVal) shr 10
                var b = (y1192 + 2066 * uVal) shr 10

                r = r.coerceIn(0, 255)
                g = g.coerceIn(0, 255)
                b = b.coerceIn(0, 255)

                pixels[y * width + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    fun cropToAspectRatio(bitmap: Bitmap, aspect: AspectRatioMode): Bitmap {
        val targetRatio = aspect.ratioW.toFloat() / aspect.ratioH.toFloat()
        val currentRatio = bitmap.width.toFloat() / bitmap.height.toFloat()
        if (kotlin.math.abs(targetRatio - currentRatio) < 0.02f) return bitmap

        val (cropW, cropH) = if (currentRatio > targetRatio) {
            (bitmap.height * targetRatio).roundToInt().coerceAtMost(bitmap.width) to bitmap.height
        } else {
            bitmap.width to (bitmap.width / targetRatio).roundToInt().coerceAtMost(bitmap.height)
        }
        val left = ((bitmap.width - cropW) / 2).coerceAtLeast(0)
        val top = ((bitmap.height - cropH) / 2).coerceAtLeast(0)
        return Bitmap.createBitmap(bitmap, left, top, cropW, cropH)
    }

    fun applyDigitalZoomCrop(bitmap: Bitmap, zoomRatio: Float): Bitmap {
        if (zoomRatio <= 1.05f) return bitmap
        val effectiveFactor = zoomRatio.coerceIn(1f, 25f)
        val cropW = (bitmap.width / effectiveFactor).roundToInt().coerceAtLeast(64)
        val cropH = (bitmap.height / effectiveFactor).roundToInt().coerceAtLeast(64)
        val left = ((bitmap.width - cropW) / 2).coerceAtLeast(0)
        val top = ((bitmap.height - cropH) / 2).coerceAtLeast(0)
        val cropped = Bitmap.createBitmap(bitmap, left, top, cropW, cropH)
        val scaled = Bitmap.createScaledBitmap(cropped, bitmap.width, bitmap.height, true)
        if (cropped != scaled) cropped.recycle()
        return scaled
    }

    /**
     * Computes Laplacian variance sharpness score for Lucky Imaging frame selection (Moon/Night).
     */
    fun computeSharpnessScore(bitmap: Bitmap): Double {
        val sampleW = min(160, bitmap.width)
        val sampleH = min(160, bitmap.height)
        val small = if (bitmap.width != sampleW || bitmap.height != sampleH) {
            Bitmap.createScaledBitmap(bitmap, sampleW, sampleH, false)
        } else {
            bitmap
        }
        val px = IntArray(sampleW * sampleH)
        small.getPixels(px, 0, sampleW, 0, 0, sampleW, sampleH)
        if (small != bitmap) small.recycle()

        var sum = 0.0
        var sumSq = 0.0
        var count = 0
        for (y in 1 until sampleH - 1) {
            for (x in 1 until sampleW - 1) {
                val c = luma(px[y * sampleW + x])
                val up = luma(px[(y - 1) * sampleW + x])
                val dn = luma(px[(y + 1) * sampleW + x])
                val lt = luma(px[y * sampleW + x - 1])
                val rt = luma(px[y * sampleW + x + 1])
                val lap = (4 * c - up - dn - lt - rt).toDouble()
                sum += lap
                sumSq += lap * lap
                count++
            }
        }
        if (count == 0) return 0.0
        val mean = sum / count
        return (sumSq / count) - (mean * mean)
    }

    private fun luma(argb: Int): Int {
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return (77 * r + 150 * g + 29 * b) shr 8
    }

    private fun calculateInSampleSize(width: Int, height: Int, maxDim: Int): Int {
        var inSampleSize = 1
        while ((width / inSampleSize) > maxDim * 2 || (height / inSampleSize) > maxDim * 2) {
            inSampleSize *= 2
        }
        return inSampleSize
    }
}
