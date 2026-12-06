package com.project.cam.ai

import android.graphics.Bitmap
import android.graphics.RectF
import androidx.camera.core.ImageProxy
import com.project.cam.utils.ImageUtils
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class MoonDetectionResult(
    val isMoonDetected: Boolean,
    val confidence: Float,
    val normalizedBounds: RectF? = null,
    val centerXNormalized: Float = 0.5f,
    val centerYNormalized: Float = 0.5f
)

/**
 * Handles Moon Detection, Streaming 50-Frame Lucky-Imaging Accumulation (zero OOM on HP Kentang),
 * centroid alignment, and lunar crater detail enhancement.
 */
class MoonModeHandler {

    fun detectMoonInYuv(image: ImageProxy, currentZoom: Float): MoonDetectionResult {
        if (image.planes.isEmpty() || image.width < 32 || image.height < 32) {
            return MoonDetectionResult(isMoonDetected = false, confidence = 0f)
        }
        val yPlane = image.planes[0]
        val buf = yPlane.buffer
        val limit = buf.limit()
        val stride = yPlane.rowStride
        val w = image.width
        val h = image.height

        val step = 8
        var darkPixels = 0
        var brightPixels = 0
        var totalSamples = 0

        var minX = w
        var maxX = 0
        var minY = h
        var maxY = 0
        var sumX = 0L
        var sumY = 0L

        for (y in step until h - step step step) {
            val rowOffset = y * stride
            for (x in step until w - step step step) {
                val idx = rowOffset + x
                if (idx >= limit) continue
                val luma = buf.get(idx).toInt() and 0xFF
                totalSamples++
                if (luma < 38) {
                    darkPixels++
                } else if (luma > 188) {
                    brightPixels++
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                    sumX += x
                    sumY += y
                }
            }
        }

        if (totalSamples == 0 || brightPixels < 6) {
            return MoonDetectionResult(isMoonDetected = false, confidence = 0f)
        }

        val darkRatio = darkPixels.toFloat() / totalSamples
        val brightRatio = brightPixels.toFloat() / totalSamples
        val boxW = (maxX - minX + step).coerceAtLeast(step)
        val boxH = (maxY - minY + step).coerceAtLeast(step)
        val aspect = min(boxW, boxH).toFloat() / max(boxW, boxH).toFloat()

        val estimatedAreaSamples = (boxW / step) * (boxH / step)
        val fillRatio = brightPixels.toFloat() / estimatedAreaSamples.coerceAtLeast(1)

        val zoomBonus = if (currentZoom >= 4f) 0.1f else 0f
        val isMoon = darkRatio > 0.58f &&
            brightRatio in 0.002f..0.22f &&
            aspect > 0.45f &&
            fillRatio in 0.25f..0.95f

        if (!isMoon) {
            return MoonDetectionResult(isMoonDetected = false, confidence = 0f)
        }

        val cx = (sumX.toFloat() / brightPixels) / w
        val cy = (sumY.toFloat() / brightPixels) / h
        val confidence = (0.55f + darkRatio * 0.25f + aspect * 0.15f + zoomBonus).coerceIn(0f, 0.98f)

        return MoonDetectionResult(
            isMoonDetected = true,
            confidence = confidence,
            normalizedBounds = RectF(
                (minX.toFloat() / w).coerceIn(0f, 1f),
                (minY.toFloat() / h).coerceIn(0f, 1f),
                (maxX.toFloat() / w).coerceIn(0f, 1f),
                (maxY.toFloat() / h).coerceIn(0f, 1f)
            ),
            centerXNormalized = cx.coerceIn(0f, 1f),
            centerYNormalized = cy.coerceIn(0f, 1f)
        )
    }

    /**
     * Streaming Lucky-Imaging Accumulator for 50-100 frame Moon Mode without holding all Bitmaps in RAM.
     */
    class StreamingMoonAccumulator {
        private var width = 0
        private var height = 0
        private var refCentroidX = 0f
        private var refCentroidY = 0f
        private var baselineSharpness = 0.0
        private var accR: IntArray? = null
        private var accG: IntArray? = null
        private var accB: IntArray? = null
        private var scratchPx: IntArray? = null
        var acceptedFrames: Int = 0
            private set

        fun addFrame(frame: Bitmap) {
            val sharpness = ImageUtils.computeSharpnessScore(frame)
            if (accR == null) {
                width = frame.width
                height = frame.height
                val size = width * height
                accR = IntArray(size)
                accG = IntArray(size)
                accB = IntArray(size)
                scratchPx = IntArray(size)
                baselineSharpness = sharpness
                val c = findBrightCentroidStatic(frame)
                refCentroidX = c.first
                refCentroidY = c.second
                accumulateAligned(frame, 0, 0)
                acceptedFrames = 1
                return
            }

            // Lucky-imaging gate: reject severely motion-blurred frames (< 65% of baseline sharpness)
            if (baselineSharpness > 10.0 && sharpness < baselineSharpness * 0.65 && acceptedFrames >= 3) {
                return
            }

            val scaled = if (frame.width != width || frame.height != height) {
                Bitmap.createScaledBitmap(frame, width, height, true)
            } else {
                frame
            }
            val c = findBrightCentroidStatic(scaled)
            val shiftX = (refCentroidX - c.first).roundToInt().coerceIn(-width / 8, width / 8)
            val shiftY = (refCentroidY - c.second).roundToInt().coerceIn(-height / 8, height / 8)
            accumulateAligned(scaled, shiftX, shiftY)
            if (scaled != frame) scaled.recycle()
            acceptedFrames++
        }

        fun buildMergedBitmap(): Bitmap {
            val rArr = accR ?: error("No moon frames accumulated")
            val gArr = accG!!
            val bArr = accB!!
            val count = acceptedFrames.coerceAtLeast(1)
            val outPx = IntArray(width * height)
            for (i in outPx.indices) {
                val r = (rArr[i] / count).coerceIn(0, 255)
                val g = (gArr[i] / count).coerceIn(0, 255)
                val b = (bArr[i] / count).coerceIn(0, 255)
                outPx[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            return Bitmap.createBitmap(outPx, width, height, Bitmap.Config.ARGB_8888)
        }

        private fun accumulateAligned(bmp: Bitmap, shiftX: Int, shiftY: Int) {
            val px = scratchPx!!
            val rArr = accR!!
            val gArr = accG!!
            val bArr = accB!!
            bmp.getPixels(px, 0, width, 0, 0, width, height)
            for (y in 0 until height) {
                val srcY = (y - shiftY).coerceIn(0, height - 1)
                val dstRow = y * width
                val srcRow = srcY * width
                for (x in 0 until width) {
                    val srcX = (x - shiftX).coerceIn(0, width - 1)
                    val p = px[srcRow + srcX]
                    val idx = dstRow + x
                    rArr[idx] += (p shr 16) and 0xFF
                    gArr[idx] += (p shr 8) and 0xFF
                    bArr[idx] += p and 0xFF
                }
            }
        }
    }

    suspend fun finishMoonEnhancement(
        stackedMoon: Bitmap,
        aiEnhancer: AiEnhancer,
        upscaleFactor: Int
    ): Pair<Bitmap, Boolean> {
        val (upscaled, usedTflite) = aiEnhancer.upscale(stackedMoon, upscaleFactor.coerceIn(1, 4))
        if (upscaled != stackedMoon) stackedMoon.recycle()

        val enhanced = aiEnhancer.unsharpMask(upscaled, amount = 0.65f)
        if (enhanced != upscaled) upscaled.recycle()

        return enhanceLunarContrast(enhanced).also {
            if (it != enhanced) enhanced.recycle()
        } to usedTflite
    }

    suspend fun processMoonBurst(
        frames: List<Bitmap>,
        aiEnhancer: AiEnhancer,
        upscaleFactor: Int
    ): Pair<Bitmap, Boolean> {
        require(frames.isNotEmpty()) { "Frames list cannot be empty" }
        val acc = StreamingMoonAccumulator()
        frames.forEach { acc.addFrame(it) }
        val stacked = acc.buildMergedBitmap()
        return finishMoonEnhancement(stacked, aiEnhancer, upscaleFactor)
    }

    private fun enhanceLunarContrast(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        for (i in px.indices) {
            val c = px[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val luma = (77 * r + 150 * g + 29 * b) shr 8
            if (luma < 24) {
                px[i] = (0xFF shl 24) or ((r / 2) shl 16) or ((g / 2) shl 8) or (b / 2)
            } else {
                val nr = applyContrast(r, 1.18f)
                val ng = applyContrast(g, 1.18f)
                val nb = applyContrast(b, 1.16f)
                px[i] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun applyContrast(v: Int, factor: Float): Int {
        val norm = v / 255f
        val adj = ((norm - 0.5f) * factor + 0.5f).coerceIn(0f, 1f)
        return (adj * 255f).roundToInt()
    }

    companion object {
        internal fun findBrightCentroidStatic(bmp: Bitmap): Pair<Float, Float> {
            val w = bmp.width
            val h = bmp.height
            val step = 6
            var sumX = 0.0
            var sumY = 0.0
            var weightSum = 0.0
            for (y in 0 until h step step) {
                for (x in 0 until w step step) {
                    val p = bmp.getPixel(x, y)
                    val luma = (77 * ((p shr 16) and 0xFF) + 150 * ((p shr 8) and 0xFF) + 29 * (p and 0xFF)) shr 8
                    if (luma > 140) {
                        val wgt = (luma - 140).toDouble()
                        sumX += x * wgt
                        sumY += y * wgt
                        weightSum += wgt
                    }
                }
            }
            return if (weightSum > 0.0) {
                (sumX / weightSum).toFloat() to (sumY / weightSum).toFloat()
            } else {
                (w / 2f) to (h / 2f)
            }
        }
    }
}
