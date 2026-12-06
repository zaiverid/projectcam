package com.project.cam.ai

import android.content.Context
import android.graphics.RectF
import androidx.camera.core.ImageProxy
import com.project.cam.storage.DetectedScene
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.min

data class SceneDetectionResult(
    val scene: DetectedScene,
    val confidence: Float,
    val boundingBoxNormalized: RectF? = null
)

/**
 * Offline-first on-device Scene & Object Detector with TFLite BlazeFace/EfficientDet support
 * and safe bounds-checked YUV_420_888 real-time heuristics for Moon, Stars, Document, Food, Animal, and Face.
 */
class ObjectDetector(private val context: Context) {

    companion object {
        private const val MODEL_OBJECT = "models/efficientdet_lite0.tflite"
        private const val MODEL_FACE = "models/blazeface_short_range.tflite"
    }

    private var objectInterpreter: Interpreter? = null
    private var faceInterpreter: Interpreter? = null
    private val moonHandler = MoonModeHandler()

    fun initialize() {
        val opts = Interpreter.Options().apply {
            setNumThreads(2)
            setUseXNNPACK(true)
        }
        objectInterpreter = loadInterpreter(MODEL_OBJECT, opts)
        faceInterpreter = loadInterpreter(MODEL_FACE, opts)
    }

    fun analyzeFrame(image: ImageProxy, currentZoom: Float): SceneDetectionResult {
        if (image.planes.size < 3 || image.width < 32 || image.height < 32) {
            return SceneDetectionResult(DetectedScene.NONE, 0f)
        }

        // 1. Check Moon disc first
        val moonDetection = moonHandler.detectMoonInYuv(image, currentZoom)
        if (moonDetection.isMoonDetected) {
            return SceneDetectionResult(
                scene = DetectedScene.MOON,
                confidence = moonDetection.confidence,
                boundingBoxNormalized = moonDetection.normalizedBounds
            )
        }

        // 2. If EfficientDet-Lite0 TFLite is bundled, query top COCO label (person/cat/dog/food/book)
        val tfliteScene = runTfliteObjectClassificationIfLoaded(image)
        if (tfliteScene != null) return tfliteScene

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        val w = image.width
        val h = image.height
        val yStride = yPlane.rowStride
        val uvStride = uPlane.rowStride
        val uvPixStride = uPlane.pixelStride
        val yLimit = yBuf.limit()
        val uvLimit = min(uBuf.limit(), vBuf.limit())
        if (yLimit <= 0 || uvLimit <= 0) return SceneDetectionResult(DetectedScene.NONE, 0f)

        val step = 12
        var totalSamples = 0
        var darkSkySamples = 0
        var starPeakSamples = 0
        var paperBrightLowSatSamples = 0
        var highEdgeSamples = 0
        var skinToneCenterSamples = 0
        var centerSamples = 0
        var warmFoodSamples = 0

        for (y in step until h - step step step) {
            val yRow = y * yStride
            val uvRow = (y shr 1) * uvStride
            val inCenter = y in (h / 4)..(3 * h / 4)

            for (x in step until w - step step step) {
                val yIdx = yRow + x
                val uvIdx = uvRow + (x shr 1) * uvPixStride
                if (yIdx >= yLimit || uvIdx >= uvLimit) continue

                val luma = yBuf.get(yIdx).toInt() and 0xFF
                val u = (uBuf.get(uvIdx).toInt() and 0xFF) - 128
                val v = (vBuf.get(uvIdx).toInt() and 0xFF) - 128

                totalSamples++
                if (luma < 32) darkSkySamples++
                if (luma > 215 && abs(u) < 25 && abs(v) < 25) {
                    val leftIdx = (yRow + x - 4).coerceIn(0, yLimit - 1)
                    val rightIdx = (yRow + x + 4).coerceIn(0, yLimit - 1)
                    val left = yBuf.get(leftIdx).toInt() and 0xFF
                    val right = yBuf.get(rightIdx).toInt() and 0xFF
                    if (left < 40 && right < 40) starPeakSamples++
                }

                if (luma > 165 && abs(u) < 16 && abs(v) < 16) {
                    paperBrightLowSatSamples++
                }
                val rIdx = (yRow + x + 4).coerceIn(0, yLimit - 1)
                val dIdx = ((y + 4) * yStride + x).coerceIn(0, yLimit - 1)
                val lumaRight = yBuf.get(rIdx).toInt() and 0xFF
                val lumaDown = yBuf.get(dIdx).toInt() and 0xFF
                if (abs(luma - lumaRight) > 38 || abs(luma - lumaDown) > 38) {
                    highEdgeSamples++
                }

                if (v in 14..55 && u in -45..-6 && luma in 70..220) {
                    warmFoodSamples++
                }

                if (inCenter && x in (w / 4)..(3 * w / 4)) {
                    centerSamples++
                    if (v in 10..42 && u in -32..-4 && luma in 65..225) {
                        skinToneCenterSamples++
                    }
                }
            }
        }

        if (totalSamples == 0) return SceneDetectionResult(DetectedScene.NONE, 0f)

        val darkRatio = darkSkySamples.toFloat() / totalSamples
        val paperRatio = paperBrightLowSatSamples.toFloat() / totalSamples
        val edgeRatio = highEdgeSamples.toFloat() / totalSamples
        val warmRatio = warmFoodSamples.toFloat() / totalSamples
        val skinCenterRatio = if (centerSamples > 0) skinToneCenterSamples.toFloat() / centerSamples else 0f

        return when {
            darkRatio > 0.72f && starPeakSamples >= 4 ->
                SceneDetectionResult(DetectedScene.STARS, (darkRatio * 0.9f).coerceAtMost(0.95f))

            skinCenterRatio > 0.24f ->
                SceneDetectionResult(
                    DetectedScene.FACE,
                    (skinCenterRatio * 1.8f).coerceIn(0.60f, 0.94f),
                    RectF(0.28f, 0.20f, 0.72f, 0.75f)
                )

            paperRatio > 0.42f && edgeRatio > 0.14f ->
                SceneDetectionResult(DetectedScene.DOCUMENT, (paperRatio + edgeRatio).coerceAtMost(0.92f))

            warmRatio > 0.26f ->
                SceneDetectionResult(DetectedScene.FOOD, (warmRatio * 2.1f).coerceIn(0.55f, 0.88f))

            else -> SceneDetectionResult(DetectedScene.NONE, 0f)
        }
    }

    private fun runTfliteObjectClassificationIfLoaded(image: ImageProxy): SceneDetectionResult? {
        val interpreter = objectInterpreter ?: return null
        return runCatching {
            val inShape = interpreter.getInputTensor(0).shape()
            val inputSize = if (inShape.size >= 3 && inShape[1] > 0) inShape[1] else 320
            val inputBuf = ByteBuffer.allocateDirect(inputSize * inputSize * 3).order(ByteOrder.nativeOrder())

            val yPlane = image.planes[0]
            val uPlane = image.planes[1]
            val vPlane = image.planes[2]
            val yBuf = yPlane.buffer
            val uBuf = uPlane.buffer
            val vBuf = vPlane.buffer
            val yLimit = yBuf.limit()
            val uvLimit = min(uBuf.limit(), vBuf.limit())

            for (sy in 0 until inputSize) {
                val y = (sy * image.height) / inputSize
                val yRow = y * yPlane.rowStride
                val uvRow = (y shr 1) * uPlane.rowStride
                for (sx in 0 until inputSize) {
                    val x = (sx * image.width) / inputSize
                    val yIdx = (yRow + x).coerceIn(0, yLimit - 1)
                    val uvIdx = (uvRow + (x shr 1) * uPlane.pixelStride).coerceIn(0, uvLimit - 1)
                    val yVal = (yBuf.get(yIdx).toInt() and 0xFF) - 16
                    val uVal = (uBuf.get(uvIdx).toInt() and 0xFF) - 128
                    val vVal = (vBuf.get(uvIdx).toInt() and 0xFF) - 128
                    val y1192 = if (yVal < 0) 0 else 1192 * yVal
                    val r = ((y1192 + 1634 * vVal) shr 10).coerceIn(0, 255)
                    val g = ((y1192 - 833 * vVal - 400 * uVal) shr 10).coerceIn(0, 255)
                    val b = ((y1192 + 2066 * uVal) shr 10).coerceIn(0, 255)
                    inputBuf.put(r.toByte())
                    inputBuf.put(g.toByte())
                    inputBuf.put(b.toByte())
                }
            }
            inputBuf.rewind()

            // Standard SSD EfficientDet-Lite0 outputs: [boxes, classes, scores, count]
            val boxes = Array(1) { Array(10) { FloatArray(4) } }
            val classes = Array(1) { FloatArray(10) }
            val scores = Array(1) { FloatArray(10) }
            val count = FloatArray(1)
            val outputs = mapOf(0 to boxes, 1 to classes, 2 to scores, 3 to count)
            interpreter.runForMultipleInputsOutputs(arrayOf(inputBuf), outputs)

            val n = count[0].toInt().coerceIn(0, 10)
            for (i in 0 until n) {
                val score = scores[0][i]
                if (score < 0.45f) continue
                val cls = classes[0][i].toInt()
                val box = RectF(boxes[0][i][1], boxes[0][i][0], boxes[0][i][3], boxes[0][i][2])
                val scene = when (cls) {
                    0 -> DetectedScene.FACE // person
                    15, 16, 17 -> DetectedScene.ANIMAL // bird/cat/dog
                    in 46..55 -> DetectedScene.FOOD // fruit/sandwich/pizza/cake
                    72, 73 -> DetectedScene.DOCUMENT // book/laptop
                    else -> null
                }
                if (scene != null) return SceneDetectionResult(scene, score, box)
            }
            null
        }.getOrNull()
    }

    fun hasBundledObjectModel(): Boolean = objectInterpreter != null || faceInterpreter != null

    private fun loadInterpreter(assetPath: String, options: Interpreter.Options): Interpreter? {
        return runCatching {
            val afd = context.assets.openFd(assetPath)
            val mapped = FileInputStream(afd.fileDescriptor).use { fis ->
                fis.channel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength)
            }
            Interpreter(mapped, options)
        }.getOrNull()
    }

    fun close() {
        objectInterpreter?.close()
        faceInterpreter?.close()
        objectInterpreter = null
        faceInterpreter = null
    }
}
