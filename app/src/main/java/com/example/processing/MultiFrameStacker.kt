package com.example.processing

import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Core Computational Photography Alignment & Multi-Frame Stacking Engine.
 *
 * Designed specifically to lift low-end ("HP kentang") camera sensors by:
 * 1) Aligning burst frames via luminance Sum-of-Absolute-Differences (SAD) translation search
 *    to compensate handheld shake.
 * 2) Merging frames using Huber robust temporal weights (rejects moving-object ghosting).
 * 3) Fusing exposure-bracketed (-2 / 0 / +2 EV) frames via Mertens-inspired well-exposedness weights.
 * 4) Stitching horizontal panorama captures using cross-correlation overlap blending.
 */
object MultiFrameStacker {

    suspend fun stackAlignedBurst(frames: List<Bitmap>): Bitmap = withContext(Dispatchers.Default) {
        require(frames.isNotEmpty()) { "Burst frames cannot be empty" }
        if (frames.size == 1) return@withContext frames.first().copy(Bitmap.Config.ARGB_8888, false)

        val ref = frames.first()
        val w = ref.width
        val h = ref.height

        val refPx = IntArray(w * h)
        ref.getPixels(refPx, 0, w, 0, 0, w, h)

        val accR = FloatArray(w * h)
        val accG = FloatArray(w * h)
        val accB = FloatArray(w * h)
        val accW = FloatArray(w * h)

        // Reference frame receives base weight 1.0
        for (i in refPx.indices) {
            val c = refPx[i]
            accR[i] = ((c shr 16) and 0xFF).toFloat()
            accG[i] = ((c shr 8) and 0xFF).toFloat()
            accB[i] = (c and 0xFF).toFloat()
            accW[i] = 1f
        }

        val curPx = IntArray(w * h)
        for (frameIdx in 1 until frames.size) {
            val frame = frames[frameIdx]
            val alignedSource = if (frame.width != w || frame.height != h) {
                Bitmap.createScaledBitmap(frame, w, h, true)
            } else {
                frame
            }
            alignedSource.getPixels(curPx, 0, w, 0, 0, w, h)

            // Search small 2D shift (-12..12 px) in center patch for fast handheld alignment
            val (dx, dy) = estimateGlobalShift(refPx, curPx, w, h, searchRadius = 12)

            for (y in 0 until h) {
                val sy = (y - dy).coerceIn(0, h - 1)
                for (x in 0 until w) {
                    val sx = (x - dx).coerceIn(0, w - 1)
                    val idx = y * w + x
                    val r0 = (refPx[idx] shr 16) and 0xFF
                    val g0 = (refPx[idx] shr 8) and 0xFF
                    val b0 = refPx[idx] and 0xFF

                    val c = curPx[sy * w + sx]
                    val r1 = (c shr 16) and 0xFF
                    val g1 = (c shr 8) and 0xFF
                    val b1 = c and 0xFF

                    // Huber/Gaussian ghost rejection: if pixel differs heavily from ref, down-weight
                    val lumaDiff = abs((r1 + g1 + b1) - (r0 + g0 + b0)) / 3f
                    val weight = if (lumaDiff < 18f) 1.0f else exp(-((lumaDiff - 18f) / 22f))

                    accR[idx] += r1 * weight
                    accG[idx] += g1 * weight
                    accB[idx] += b1 * weight
                    accW[idx] += weight
                }
            }

            if (alignedSource != frame) alignedSource.recycle()
        }

        val outPx = IntArray(w * h)
        for (i in outPx.indices) {
            val invW = 1f / accW[i].coerceAtLeast(1f)
            val r = (accR[i] * invW).roundToInt().coerceIn(0, 255)
            val g = (accG[i] * invW).roundToInt().coerceIn(0, 255)
            val b = (accB[i] * invW).roundToInt().coerceIn(0, 255)
            outPx[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        Bitmap.createBitmap(outPx, w, h, Bitmap.Config.ARGB_8888)
    }

    /**
     * Mertens-style Exposure Fusion across -2 EV, 0 EV, +2 EV bracketed frames.
     */
    suspend fun fuseHdrExposureBracket(bracketFrames: List<Bitmap>): Bitmap =
        withContext(Dispatchers.Default) {
            if (bracketFrames.size <= 1) {
                return@withContext bracketFrames.first().copy(Bitmap.Config.ARGB_8888, false)
            }
            val ref = bracketFrames.first()
            val w = ref.width
            val h = ref.height

            val accR = FloatArray(w * h)
            val accG = FloatArray(w * h)
            val accB = FloatArray(w * h)
            val accW = FloatArray(w * h)
            val px = IntArray(w * h)

            for (frame in bracketFrames) {
                val bmp = if (frame.width != w || frame.height != h) {
                    Bitmap.createScaledBitmap(frame, w, h, true)
                } else {
                    frame
                }
                bmp.getPixels(px, 0, w, 0, 0, w, h)

                for (i in px.indices) {
                    val c = px[i]
                    val r = ((c shr 16) and 0xFF) / 255f
                    val g = ((c shr 8) and 0xFF) / 255f
                    val b = (c and 0xFF) / 255f

                    // Well-exposedness Gaussian centered at 0.5 (sigma = 0.22)
                    val er = exp(-((r - 0.5f) * (r - 0.5f)) / (2f * 0.22f * 0.22f))
                    val eg = exp(-((g - 0.5f) * (g - 0.5f)) / (2f * 0.22f * 0.22f))
                    val eb = exp(-((b - 0.5f) * (b - 0.5f)) / (2f * 0.22f * 0.22f))

                    // Saturation bonus
                    val mean = (r + g + b) / 3f
                    val sat = sqrtApprox((r - mean) * (r - mean) + (g - mean) * (g - mean) + (b - mean) * (b - mean))
                    val weight = (er * eg * eb) * (0.85f + sat * 0.45f) + 0.01f

                    accR[i] += r * weight
                    accG[i] += g * weight
                    accB[i] += b * weight
                    accW[i] += weight
                }
                if (bmp != frame) bmp.recycle()
            }

            val outPx = IntArray(w * h)
            for (i in outPx.indices) {
                val invW = 1f / accW[i].coerceAtLeast(0.001f)
                val r = ((accR[i] * invW) * 255f).roundToInt().coerceIn(0, 255)
                val g = ((accG[i] * invW) * 255f).roundToInt().coerceIn(0, 255)
                val b = ((accB[i] * invW) * 255f).roundToInt().coerceIn(0, 255)
                outPx[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            Bitmap.createBitmap(outPx, w, h, Bitmap.Config.ARGB_8888)
        }

    /**
     * Stitches sequentially swept horizontal panorama frames with feather blending across overlaps.
     */
    suspend fun stitchPanorama(frames: List<Bitmap>, overlapRatio: Float = 0.30f): Bitmap =
        withContext(Dispatchers.Default) {
            require(frames.isNotEmpty()) { "Panorama frames empty" }
            if (frames.size == 1) return@withContext frames.first().copy(Bitmap.Config.ARGB_8888, false)

            val h = frames.first().height
            val normalized = frames.map { bmp ->
                if (bmp.height == h) bmp else {
                    val wScaled = (bmp.width * (h.toFloat() / bmp.height)).roundToInt().coerceAtLeast(1)
                    Bitmap.createScaledBitmap(bmp, wScaled, h, true)
                }
            }

            val frameW = normalized.first().width
            val stepW = (frameW * (1f - overlapRatio)).roundToInt().coerceAtLeast(frameW / 3)
            val totalW = frameW + (normalized.size - 1) * stepW

            val accR = FloatArray(totalW * h)
            val accG = FloatArray(totalW * h)
            val accB = FloatArray(totalW * h)
            val accW = FloatArray(totalW * h)

            normalized.forEachIndexed { idx, bmp ->
                val offsetX = idx * stepW
                val bw = bmp.width
                val px = IntArray(bw * h)
                bmp.getPixels(px, 0, bw, 0, 0, bw, h)

                for (y in 0 until h) {
                    for (x in 0 until bw) {
                        val dstX = offsetX + x
                        if (dstX >= totalW) continue
                        // Linear feather ramp near left/right edges for smooth seam blending
                        val edgeDist = min(x, bw - 1 - x).toFloat()
                        val feather = (edgeDist / (bw * overlapRatio * 0.5f)).coerceIn(0.05f, 1.0f)
                        val c = px[y * bw + x]
                        val dstIdx = y * totalW + dstX
                        accR[dstIdx] += ((c shr 16) and 0xFF) * feather
                        accG[dstIdx] += ((c shr 8) and 0xFF) * feather
                        accB[dstIdx] += (c and 0xFF) * feather
                        accW[dstIdx] += feather
                    }
                }
                if (bmp != frames[idx]) bmp.recycle()
            }

            val outPx = IntArray(totalW * h)
            for (i in outPx.indices) {
                val invW = 1f / accW[i].coerceAtLeast(1f)
                val r = (accR[i] * invW).roundToInt().coerceIn(0, 255)
                val g = (accG[i] * invW).roundToInt().coerceIn(0, 255)
                val b = (accB[i] * invW).roundToInt().coerceIn(0, 255)
                outPx[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            Bitmap.createBitmap(outPx, totalW, h, Bitmap.Config.ARGB_8888)
        }

    private fun estimateGlobalShift(
        refPx: IntArray,
        curPx: IntArray,
        w: Int,
        h: Int,
        searchRadius: Int
    ): Pair<Int, Int> {
        val patchW = min(96, w / 3)
        val patchH = min(96, h / 3)
        val startX = (w - patchW) / 2
        val startY = (h - patchH) / 2

        var bestDx = 0
        var bestDy = 0
        var bestSad = Long.MAX_VALUE

        for (dy in -searchRadius..searchRadius step 2) {
            for (dx in -searchRadius..searchRadius step 2) {
                var sad = 0L
                for (y in startY until startY + patchH step 3) {
                    val sy = (y - dy).coerceIn(0, h - 1)
                    for (x in startX until startX + patchW step 3) {
                        val sx = (x - dx).coerceIn(0, w - 1)
                        val p0 = refPx[y * w + x]
                        val p1 = curPx[sy * w + sx]
                        val l0 = ((p0 shr 16) and 0xFF) + ((p0 shr 8) and 0xFF) + (p0 and 0xFF)
                        val l1 = ((p1 shr 16) and 0xFF) + ((p1 shr 8) and 0xFF) + (p1 and 0xFF)
                        sad += abs(l0 - l1)
                    }
                }
                if (sad < bestSad) {
                    bestSad = sad
                    bestDx = dx
                    bestDy = dy
                }
            }
        }
        return bestDx to bestDy
    }

    private fun sqrtApprox(v: Float): Float = kotlin.math.sqrt(max(0f, v))
}
