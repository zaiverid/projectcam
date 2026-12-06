package com.project.cam.ai

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.project.cam.storage.DeviceCapability
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Offline-first TensorFlow Lite AI Enhancer wrapper with automatic UINT8/FLOAT32 tensor handling
 * and tiled inference so 2GB RAM HP Kentang devices never crash with OutOfMemoryError.
 */
class AiEnhancer(private val context: Context) {

    companion object {
        private const val TAG = "ProjectCam_AiEnhancer"
        private const val MODEL_DENOISE = "models/nafnet_denoise_int8.tflite"
        private const val MODEL_UPSCALE = "models/realesrgan_lite_int8.tflite"
        private const val MODEL_HDRNET = "models/hdrnet_tone_int8.tflite"
        private const val TILE_SIZE = 128
    }

    private var denoiseInterpreter: Interpreter? = null
    private var upscaleInterpreter: Interpreter? = null
    private var hdrNetInterpreter: Interpreter? = null
    private var gpuDelegate: GpuDelegate? = null
    private var initialized = false
    var isGpuActive: Boolean = false
        private set

    fun initialize(capability: DeviceCapability) {
        if (initialized) return
        initialized = true

        val options = Interpreter.Options().apply {
            setNumThreads(capability.cpuCores.coerceIn(2, 4))
            setUseXNNPACK(true)
        }

        if (capability.hasGpuDelegate && !capability.autoDisableHeavyAi) {
            runCatching {
                val compat = CompatibilityList()
                val delegateOpts = compat.bestOptionsForThisDevice
                gpuDelegate = GpuDelegate(delegateOpts)
                options.addDelegate(gpuDelegate)
                isGpuActive = true
            }.onFailure {
                Log.w(TAG, "GPU delegate unavailable, falling back to XNNPACK CPU", it)
                isGpuActive = false
            }
        }

        denoiseInterpreter = loadInterpreterIfAssetExists(MODEL_DENOISE, options)
        upscaleInterpreter = loadInterpreterIfAssetExists(MODEL_UPSCALE, options)
        hdrNetInterpreter = loadInterpreterIfAssetExists(MODEL_HDRNET, options)
    }

    fun hasBundledModels(): Boolean {
        return denoiseInterpreter != null || upscaleInterpreter != null || hdrNetInterpreter != null
    }

    suspend fun denoise(bitmap: Bitmap, strength: Float): Pair<Bitmap, Boolean> =
        withContext(Dispatchers.Default) {
            val interpreter = denoiseInterpreter
            if (interpreter != null) {
                val tfliteOut = runTiledImageToImageModel(interpreter, bitmap, defaultScale = 1)
                if (tfliteOut != null) {
                    return@withContext tfliteOut to true
                }
            }
            bilateralDenoise(bitmap, strength.coerceIn(0.1f, 1.0f)) to false
        }

    suspend fun upscale(bitmap: Bitmap, factor: Int): Pair<Bitmap, Boolean> =
        withContext(Dispatchers.Default) {
            if (factor <= 1) return@withContext bitmap to false
            val interpreter = upscaleInterpreter
            if (interpreter != null) {
                val tfliteOut = runTiledImageToImageModel(interpreter, bitmap, defaultScale = 2)
                if (tfliteOut != null) {
                    val finalOut = if (factor >= 4) {
                        Bitmap.createScaledBitmap(
                            tfliteOut,
                            (tfliteOut.width * 2).coerceAtMost(3200),
                            (tfliteOut.height * 2).coerceAtMost(3200),
                            true
                        ).also { if (it != tfliteOut) tfliteOut.recycle() }
                    } else {
                        tfliteOut
                    }
                    return@withContext finalOut to true
                }
            }
            val maxDim = 3200
            val targetW = (bitmap.width * factor).coerceAtMost(maxDim)
            val targetH = (bitmap.height * factor).coerceAtMost(maxDim)
            val upscaled = Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
            val sharpened = unsharpMask(upscaled, amount = 0.35f)
            if (sharpened != upscaled) upscaled.recycle()
            sharpened to false
        }

    suspend fun applyHdrToneMapping(bitmap: Bitmap): Pair<Bitmap, Boolean> =
        withContext(Dispatchers.Default) {
            val interpreter = hdrNetInterpreter
            if (interpreter != null) {
                val tfliteOut = runTiledImageToImageModel(interpreter, bitmap, defaultScale = 1)
                if (tfliteOut != null) {
                    return@withContext tfliteOut to true
                }
            }
            localToneMapHdr(bitmap) to false
        }

    suspend fun applyPortraitBokeh(
        bitmap: Bitmap,
        focusCenterX: Float = 0.5f,
        focusCenterY: Float = 0.42f
    ): Bitmap = withContext(Dispatchers.Default) {
        val w = bitmap.width
        val h = bitmap.height
        val downW = (w / 4).coerceAtLeast(64)
        val downH = (h / 4).coerceAtLeast(64)
        val small = Bitmap.createScaledBitmap(bitmap, downW, downH, true)
        val blurredSmall = boxBlur(small, radius = 6)
        val blurredFull = Bitmap.createScaledBitmap(blurredSmall, w, h, true)
        small.recycle()
        blurredSmall.recycle()

        val srcPx = IntArray(w * h)
        val blurPx = IntArray(w * h)
        bitmap.getPixels(srcPx, 0, w, 0, 0, w, h)
        blurredFull.getPixels(blurPx, 0, w, 0, 0, w, h)
        blurredFull.recycle()

        val outPx = IntArray(w * h)
        val cx = focusCenterX * w
        val cy = focusCenterY * h
        val sharpRadius = min(w, h) * 0.24f
        val falloffRadius = min(w, h) * 0.52f

        for (y in 0 until h) {
            val dy = (y - cy) * 0.82f
            for (x in 0 until w) {
                val dx = x - cx
                val dist = sqrt(dx * dx + dy * dy)
                val idx = y * w + x
                val alpha = ((dist - sharpRadius) / (falloffRadius - sharpRadius)).coerceIn(0f, 1f)
                outPx[idx] = if (alpha <= 0.01f) srcPx[idx] else blendArgb(srcPx[idx], blurPx[idx], alpha)
            }
        }
        Bitmap.createBitmap(outPx, w, h, Bitmap.Config.ARGB_8888)
    }

    /**
     * Dynamically adapts to tensor shape & DataType (UINT8 quantized vs FLOAT32).
     */
    private fun runTiledImageToImageModel(
        interpreter: Interpreter,
        bitmap: Bitmap,
        defaultScale: Int
    ): Bitmap? = runCatching {
        val inTensor = interpreter.getInputTensor(0)
        val outTensor = interpreter.getOutputTensor(0)
        val inShape = inTensor.shape()
        val outShape = outTensor.shape()

        val tileSize = if (inShape.size >= 3 && inShape[1] > 0) inShape[1] else TILE_SIZE
        val scale = if (outShape.size >= 3 && inShape.size >= 3 && inShape[1] > 0) {
            (outShape[1] / inShape[1]).coerceAtLeast(1)
        } else {
            defaultScale
        }
        val inUint8 = inTensor.dataType() == DataType.UINT8
        val outUint8 = outTensor.dataType() == DataType.UINT8
        val bytesPerChannelIn = if (inUint8) 1 else 4
        val bytesPerChannelOut = if (outUint8) 1 else 4

        val inW = bitmap.width
        val inH = bitmap.height
        val outBitmap = Bitmap.createBitmap(inW * scale, inH * scale, Bitmap.Config.ARGB_8888)

        val tileInput = ByteBuffer.allocateDirect(bytesPerChannelIn * tileSize * tileSize * 3)
            .order(ByteOrder.nativeOrder())
        val outTileSize = tileSize * scale
        val tileOutput = ByteBuffer.allocateDirect(bytesPerChannelOut * outTileSize * outTileSize * 3)
            .order(ByteOrder.nativeOrder())

        val tilePx = IntArray(tileSize * tileSize)
        val outTilePx = IntArray(outTileSize * outTileSize)

        var y = 0
        while (y < inH) {
            var x = 0
            while (x < inW) {
                val copyW = min(tileSize, inW - x)
                val copyH = min(tileSize, inH - y)
                tilePx.fill(0)
                bitmap.getPixels(tilePx, 0, tileSize, x, y, copyW, copyH)

                tileInput.rewind()
                for (i in 0 until tileSize * tileSize) {
                    val c = tilePx[i]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    if (inUint8) {
                        tileInput.put(r.toByte())
                        tileInput.put(g.toByte())
                        tileInput.put(b.toByte())
                    } else {
                        tileInput.putFloat(r / 255f)
                        tileInput.putFloat(g / 255f)
                        tileInput.putFloat(b / 255f)
                    }
                }

                tileOutput.rewind()
                interpreter.run(tileInput, tileOutput)
                tileOutput.rewind()

                for (i in 0 until outTileSize * outTileSize) {
                    val r: Int
                    val g: Int
                    val b: Int
                    if (outUint8) {
                        r = tileOutput.get().toInt() and 0xFF
                        g = tileOutput.get().toInt() and 0xFF
                        b = tileOutput.get().toInt() and 0xFF
                    } else {
                        r = (tileOutput.float * 255f).roundToInt().coerceIn(0, 255)
                        g = (tileOutput.float * 255f).roundToInt().coerceIn(0, 255)
                        b = (tileOutput.float * 255f).roundToInt().coerceIn(0, 255)
                    }
                    outTilePx[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }

                outBitmap.setPixels(
                    outTilePx,
                    0,
                    outTileSize,
                    x * scale,
                    y * scale,
                    copyW * scale,
                    copyH * scale
                )
                x += tileSize
            }
            y += tileSize
        }
        outBitmap
    }.getOrNull()

    private fun loadInterpreterIfAssetExists(assetPath: String, options: Interpreter.Options): Interpreter? {
        return runCatching {
            val afd = context.assets.openFd(assetPath)
            val mapped: MappedByteBuffer = FileInputStream(afd.fileDescriptor).use { fis ->
                fis.channel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength)
            }
            Interpreter(mapped, options)
        }.getOrNull()
    }

    private fun bilateralDenoise(src: Bitmap, strength: Float): Bitmap {
        val w = src.width
        val h = src.height
        val inPx = IntArray(w * h)
        val outPx = IntArray(w * h)
        src.getPixels(inPx, 0, w, 0, 0, w, h)

        val sigmaRange = 18f + strength * 38f
        val invTwoSigmaSq = 1f / (2f * sigmaRange * sigmaRange)

        for (y in 0 until h) {
            for (x in 0 until w) {
                val center = inPx[y * w + x]
                val cr = (center shr 16) and 0xFF
                val cg = (center shr 8) and 0xFF
                val cb = center and 0xFF

                var sumR = 0f
                var sumG = 0f
                var sumB = 0f
                var wSum = 0f

                for (dy in -1..1) {
                    val ny = (y + dy).coerceIn(0, h - 1)
                    for (dx in -1..1) {
                        val nx = (x + dx).coerceIn(0, w - 1)
                        val nb = inPx[ny * w + nx]
                        val nr = (nb shr 16) and 0xFF
                        val ng = (nb shr 8) and 0xFF
                        val nbB = nb and 0xFF

                        val dr = nr - cr
                        val dg = ng - cg
                        val db = nbB - cb
                        val diffSq = (dr * dr + dg * dg + db * db).toFloat()
                        val spatialW = if (dx == 0 && dy == 0) 1.0f else if (dx == 0 || dy == 0) 0.75f else 0.55f
                        val weight = spatialW * exp(-diffSq * invTwoSigmaSq)
                        sumR += nr * weight
                        sumG += ng * weight
                        sumB += nbB * weight
                        wSum += weight
                    }
                }

                val r = (sumR / wSum).roundToInt().coerceIn(0, 255)
                val g = (sumG / wSum).roundToInt().coerceIn(0, 255)
                val b = (sumB / wSum).roundToInt().coerceIn(0, 255)
                outPx[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(outPx, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun localToneMapHdr(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)

        for (i in px.indices) {
            val c = px[i]
            val r = ((c shr 16) and 0xFF) / 255f
            val g = ((c shr 8) and 0xFF) / 255f
            val b = (c and 0xFF) / 255f

            val luma = 0.299f * r + 0.587f * g + 0.114f * b
            val liftedLuma = if (luma < 0.35f) {
                luma + (0.35f - luma) * 0.22f
            } else if (luma > 0.78f) {
                0.78f + (luma - 0.78f) * 0.65f
            } else {
                luma
            }
            val gain = if (luma > 0.005f) (liftedLuma / luma).coerceIn(0.75f, 1.65f) else 1f
            val nr = ((r * gain) * 255f).roundToInt().coerceIn(0, 255)
            val ng = ((g * gain) * 255f).roundToInt().coerceIn(0, 255)
            val nb = ((b * gain) * 255f).roundToInt().coerceIn(0, 255)
            px[i] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    fun unsharpMask(src: Bitmap, amount: Float): Bitmap {
        val w = src.width
        val h = src.height
        val inPx = IntArray(w * h)
        val outPx = IntArray(w * h)
        src.getPixels(inPx, 0, w, 0, 0, w, h)

        for (y in 0 until h) {
            for (x in 0 until w) {
                val c = inPx[y * w + x]
                if (x == 0 || y == 0 || x == w - 1 || y == h - 1) {
                    outPx[y * w + x] = c
                    continue
                }
                val top = inPx[(y - 1) * w + x]
                val bot = inPx[(y + 1) * w + x]
                val lft = inPx[y * w + x - 1]
                val rgt = inPx[y * w + x + 1]

                val r = sharpenChannel((c shr 16) and 0xFF, (top shr 16) and 0xFF, (bot shr 16) and 0xFF, (lft shr 16) and 0xFF, (rgt shr 16) and 0xFF, amount)
                val g = sharpenChannel((c shr 8) and 0xFF, (top shr 8) and 0xFF, (bot shr 8) and 0xFF, (lft shr 8) and 0xFF, (rgt shr 8) and 0xFF, amount)
                val b = sharpenChannel(c and 0xFF, top and 0xFF, bot and 0xFF, lft and 0xFF, rgt and 0xFF, amount)
                outPx[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(outPx, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun sharpenChannel(c: Int, t: Int, b: Int, l: Int, r: Int, amount: Float): Int {
        val blur = (t + b + l + r) * 0.25f
        val detail = c - blur
        val gated = if (abs(detail) < 4f) 0f else detail
        return (c + gated * amount).roundToInt().coerceIn(0, 255)
    }

    private fun boxBlur(src: Bitmap, radius: Int): Bitmap {
        val w = src.width
        val h = src.height
        val inPx = IntArray(w * h)
        val tmpPx = IntArray(w * h)
        val outPx = IntArray(w * h)
        src.getPixels(inPx, 0, w, 0, 0, w, h)
        val div = radius * 2 + 1

        for (y in 0 until h) {
            for (x in 0 until w) {
                var sr = 0; var sg = 0; var sb = 0
                for (dx in -radius..radius) {
                    val p = inPx[y * w + (x + dx).coerceIn(0, w - 1)]
                    sr += (p shr 16) and 0xFF
                    sg += (p shr 8) and 0xFF
                    sb += p and 0xFF
                }
                tmpPx[y * w + x] = (0xFF shl 24) or ((sr / div) shl 16) or ((sg / div) shl 8) or (sb / div)
            }
        }
        for (y in 0 until h) {
            for (x in 0 until w) {
                var sr = 0; var sg = 0; var sb = 0
                for (dy in -radius..radius) {
                    val p = tmpPx[(y + dy).coerceIn(0, h - 1) * w + x]
                    sr += (p shr 16) and 0xFF
                    sg += (p shr 8) and 0xFF
                    sb += p and 0xFF
                }
                outPx[y * w + x] = (0xFF shl 24) or ((sr / div) shl 16) or ((sg / div) shl 8) or (sb / div)
            }
        }
        return Bitmap.createBitmap(outPx, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun blendArgb(c1: Int, c2: Int, alpha: Float): Int {
        val inv = 1f - alpha
        val r = (((c1 shr 16) and 0xFF) * inv + ((c2 shr 16) and 0xFF) * alpha).roundToInt().coerceIn(0, 255)
        val g = (((c1 shr 8) and 0xFF) * inv + ((c2 shr 8) and 0xFF) * alpha).roundToInt().coerceIn(0, 255)
        val b = ((c1 and 0xFF) * inv + (c2 and 0xFF) * alpha).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    fun close() {
        denoiseInterpreter?.close()
        upscaleInterpreter?.close()
        hdrNetInterpreter?.close()
        gpuDelegate?.close()
        denoiseInterpreter = null
        upscaleInterpreter = null
        hdrNetInterpreter = null
        gpuDelegate = null
        initialized = false
    }
}
