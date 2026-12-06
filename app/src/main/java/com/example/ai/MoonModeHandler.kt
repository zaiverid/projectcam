package com.example.ai

import android.graphics.Bitmap
import android.graphics.RectF
import androidx.camera.core.ImageProxy
import com.example.utils.ImageUtils
import kotlin.math.PI
import kotlin.math.abs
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
 * Handles Moon Detection & Computational Lunar Photography ("Zoom ke Bulan").
 *
 * Honest Engineering:
 * - Phone cameras do NOT have 30x/100x optical lenses on low-end devices.
 * - Moon Mode detects bright circular lunar discs against dark sky using connected bounding-box
 *   circularity & sky contrast ratio on the CameraX Y-plane.
 * - During capture, it takes a rapid multi-frame burst (up to 50 frames when tripod is stable),
 *   scores each frame's sharpness via Laplacian variance (Lucky Imaging), aligns the lunar disc
 *   centroids, stacks the sharpest frames to suppress sensor noise, and applies AI Super-Resolution
 *   + lunar crater micro-contrast enhancement.
 */
class MoonModeHandler {

    /**
     * Fast template-matching / circular luminance blob detector on live CameraX Y-plane.
     */
    fun detectMoonInYuv(image: ImageProxy, currentZoom: Float): MoonDetectionResult {
        val yPlane = image.planes[0]
        val buf = yPlane.buffer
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
                val luma = buf.get(rowOffset + x).toInt() and 0xFF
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

        // Expected bright area vs bounding box area for a disc/crescent (~0.35 to 0.88)
        val estimatedAreaSamples = (boxW / step) * (boxH / step)
        val fillRatio = brightPixels.toFloat() / estimatedAreaSamples.coerceAtLeast(1)

        // Moon signature: predominantly dark sky (>58%), isolated bright disc (<22% of frame),
        // compact near-circular/crescent aspect ratio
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
     * Lucky-imaging multi-frame lunar stacking + centroid alignment + crater contrast boost.
     */
    suspend fun processMoonBurst(
        frames: List<Bitmap>,
        aiEnhancer: AiEnhancer,
        upscaleFactor: Int
    ): Pair<Bitmap, Boolean> {
        require(frames.isNotEmpty()) { "Frames list cannot be empty" }

        // 1. Score frames by Laplacian sharpness and keep top 60% sharpest frames
        val scored = frames.map { bmp -> bmp to ImageUtils.computeSharpnessScore(bmp) }
            .sortedByDescending { it.second }
        val keepCount = max(1, (scored.size * 0.6f).roundToInt())
        val bestFrames = scored.take(keepCount).map { it.first }

        // 2. Align lunar centroids and stack via temporal average
        val ref = bestFrames.first()
        val w = ref.width
        val h = ref.height
        val refCentroid = findBrightCentroid(ref)

        val accR = IntArray(w * h)
        val accG = IntArray(w * h)
        val accB = IntArray(w * h)
        val px = IntArray(w * h)

        for (frame in bestFrames) {
            val scaled = if (frame.width != w || frame.height != h) {
                Bitmap.createScaledBitmap(frame, w, h, true)
            } else {
                frame
            }
            val c = findBrightCentroid(scaled)
            val shiftX = (refCentroid.first - c.first).roundToInt().coerceIn(-w / 8, w / 8)
            val shiftY = (refCentroid.second - c.second).roundToInt().coerceIn(-h / 8, h / 8)

            scaled.getPixels(px, 0, w, 0, 0, w, h)
            for (y in 0 until h) {
                val srcY = (y - shiftY).coerceIn(0, h - 1)
                for (x in 0 until w) {
                    val srcX = (x - shiftX).coerceIn(0, w - 1)
                    val p = px[srcY * w + srcX]
                    val idx = y * w + x
                    accR[idx] += (p shr 16) and 0xFF
                    accG[idx] += (p shr 8) and 0xFF
                    accB[idx] += p and 0xFF
                }
            }
            if (scaled != frame) scaled.recycle()
        }

        val count = bestFrames.size
        val mergedPx = IntArray(w * h)
        for (i in mergedPx.indices) {
            val r = (accR[i] / count).coerceIn(0, 255)
            val g = (accG[i] / count).coerceIn(0, 255)
            val b = (accB[i] / count).coerceIn(0, 255)
            mergedPx[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        val stacked = Bitmap.createBitmap(mergedPx, w, h, Bitmap.Config.ARGB_8888)

        // 3. Super-resolution upscale + crater micro-contrast unsharp mask
        val (upscaled, usedTflite) = aiEnhancer.upscale(stacked, upscaleFactor.coerceIn(1, 4))
        if (upscaled != stacked) stacked.recycle()

        val enhanced = aiEnhancer.unsharpMask(upscaled, amount = 0.65f)
        if (enhanced != upscaled) upscaled.recycle()

        return enhanceLunarContrast(enhanced).also {
            if (it != enhanced) enhanced.recycle()
        } to usedTflite
    }

    private fun findBrightCentroid(bmp: Bitmap): Pair<Float, Float> {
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

    /**
     * Suppresses sky haze and enhances mid-tone lunar mare & crater contrast.
     */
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
                // Clamp dark night sky noise floor cleanly
                px[i] = (0xFF shl 24) or ((r / 2) shl 16) or ((g / 2) shl 8) or (b / 2)
            } else {
                // Gentle lunar contrast S-curve around midtone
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
}
