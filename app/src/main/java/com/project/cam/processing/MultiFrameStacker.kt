package com.project.cam.processing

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
 * Includes StreamingBurstAccumulator so 10-50 frames can be stacked on 2GB RAM phones
 * without ever holding more than 2 Bitmaps in memory at once.
 */
object MultiFrameStacker {

    class StreamingBurstAccumulator {
        private var width = 0
        private var height = 0
        private var refPx: IntArray? = null
        private var curPx: IntArray? = null
        private var accR: FloatArray? = null
        private var accG: FloatArray? = null
        private var accB: FloatArray? = null
        private var accW: FloatArray? = null
        var frameCount: Int = 0
            private set

        fun addFrame(frame: Bitmap) {
            if (refPx == null) {
                width = frame.width
                height = frame.height
                val size = width * height
                val ref = IntArray(size)
                frame.getPixels(ref, 0, width, 0, 0, width, height)
                refPx = ref
                curPx = IntArray(size)
                accR = FloatArray(size) { ((ref[it] shr 16) and 0xFF).toFloat() }
                accG = FloatArray(size) { ((ref[it] shr 8) and 0xFF).toFloat() }
                accB = FloatArray(size) { (ref[it] and 0xFF).toFloat() }
                accW = FloatArray(size) { 1f }
                frameCount = 1
                return
            }

            val ref = refPx!!
            val cur = curPx!!
            val rArr = accR!!
            val gArr = accG!!
            val bArr = accB!!
            val wArr = accW!!

            val alignedSource = if (frame.width != width || frame.height != height) {
                Bitmap.createScaledBitmap(frame, width, height, true)
            } else {
                frame
            }
            alignedSource.getPixels(cur, 0, width, 0, 0, width, height)
            if (alignedSource != frame) alignedSource.recycle()

            val (dx, dy) = estimateGlobalShift(ref, cur, width, height, searchRadius = 12)

            for (y in 0 until height) {
                val sy = (y - dy).coerceIn(0, height - 1)
                val rowOff = y * width
                val srcRowOff = sy * width
                for (x in 0 until width) {
                    val sx = (x - dx).coerceIn(0, width - 1)
                    val idx = rowOff + x
                    val p0 = ref[idx]
                    val r0 = (p0 shr 16) and 0xFF
                    val g0 = (p0 shr 8) and 0xFF
                    val b0 = p0 and 0xFF

                    val c = cur[srcRowOff + sx]
                    val r1 = (c shr 16) and 0xFF
                    val g1 = (c shr 8) and 0xFF
                    val b1 = c and 0xFF

                    val lumaDiff = abs((r1 + g1 + b1) - (r0 + g0 + b0)) / 3f
                    val weight = if (lumaDiff < 18f) 1.0f else exp(-((lumaDiff - 18f) / 22f))

                    rArr[idx] += r1 * weight
                    gArr[idx] += g1 * weight
                    bArr[idx] += b1 * weight
                    wArr[idx] += weight
                }
            }
            frameCount++
        }

        fun buildMergedBitmap(): Bitmap {
            val rArr = accR ?: error("No burst frames added")
            val gArr = accG!!
            val bArr = accB!!
            val wArr = accW!!
            val outPx = IntArray(width * height)
            for (i in outPx.indices) {
                val invW = 1f / wArr[i].coerceAtLeast(1f)
                val r = (rArr[i] * invW).roundToInt().coerceIn(0, 255)
                val g = (gArr[i] * invW).roundToInt().coerceIn(0, 255)
                val b = (bArr[i] * invW).roundToInt().coerceIn(0, 255)
                outPx[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            return Bitmap.createBitmap(outPx, width, height, Bitmap.Config.ARGB_8888)
        }
    }

    suspend fun stackAlignedBurst(frames: List<Bitmap>): Bitmap = withContext(Dispatchers.Default) {
        require(frames.isNotEmpty()) { "Burst frames cannot be empty" }
        if (frames.size == 1) return@withContext frames.first().copy(Bitmap.Config.ARGB_8888, false)
        val acc = StreamingBurstAccumulator()
        frames.forEach { acc.addFrame(it) }
        acc.buildMergedBitmap()
    }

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

                    val er = exp(-((r - 0.5f) * (r - 0.5f)) / (2f * 0.22f * 0.22f))
                    val eg = exp(-((g - 0.5f) * (g - 0.5f)) / (2f * 0.22f * 0.22f))
                    val eb = exp(-((b - 0.5f) * (b - 0.5f)) / (2f * 0.22f * 0.22f))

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

    internal fun estimateGlobalShift(
        refPx: IntArray,
        curPx: IntArray,
        w: Int,
        h: Int,
        searchRadius: Int
    ): Pair<Int, Int> {
        val patchW = min(96, w / 3).coerceAtLeast(8)
        val patchH = min(96, h / 3).coerceAtLeast(8)
        val startX = ((w - patchW) / 2).coerceAtLeast(0)
        val startY = ((h - patchH) / 2).coerceAtLeast(0)

        var bestDx = 0
        var bestDy = 0
        var bestSad = Long.MAX_VALUE

        for (dy in -searchRadius..searchRadius step 2) {
            for (dx in -searchRadius..searchRadius step 2) {
                var sad = 0L
                for (y in startY until min(h, startY + patchH) step 3) {
                    val sy = (y - dy).coerceIn(0, h - 1)
                    for (x in startX until min(w, startX + patchW) step 3) {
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
