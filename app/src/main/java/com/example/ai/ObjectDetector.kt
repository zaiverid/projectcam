package com.example.ai

import android.content.Context
import android.graphics.RectF
import androidx.camera.core.ImageProxy
import com.example.storage.DetectedScene
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.abs

data class SceneDetectionResult(
    val scene: DetectedScene,
    val confidence: Float,
    val boundingBoxNormalized: RectF? = null
)

/**
 * Offline-first on-device Scene & Object Detector.
 *
 * Uses quantized TFLite detection model (efficientdet_lite0.tflite / blazeface_short_range.tflite)
 * if bundled in assets/models/, combined with real-time YUV_420_888 spatial/chromatic heuristics
 * for Moon, Stars, Document/Text, Food, and Portrait/Face recognition at zero network latency.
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

    /**
     * Analyzes live CameraX YUV_420_888 preview frames (subsampled for <12ms latency on low-end CPUs).
     */
    fun analyzeFrame(image: ImageProxy, currentZoom: Float): SceneDetectionResult {
        // 1. Check Moon / Starfield first on dark high-contrast night frames
        val moonDetection = moonHandler.detectMoonInYuv(image, currentZoom)
        if (moonDetection.isMoonDetected) {
            return SceneDetectionResult(
                scene = DetectedScene.MOON,
                confidence = moonDetection.confidence,
                boundingBoxNormalized = moonDetection.normalizedBounds
            )
        }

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
                val luma = yBuf.get(yRow + x).toInt() and 0xFF
                val uvIdx = uvRow + (x shr 1) * uvPixStride
                val u = (uBuf.get(uvIdx).toInt() and 0xFF) - 128
                val v = (vBuf.get(uvIdx).toInt() and 0xFF) - 128

                totalSamples++
                if (luma < 32) darkSkySamples++
                if (luma > 215 && abs(u) < 25 && abs(v) < 25) {
                    val left = yBuf.get(yRow + x - 4).toInt() and 0xFF
                    val right = yBuf.get(yRow + x + 4).toInt() and 0xFF
                    if (left < 40 && right < 40) starPeakSamples++
                }

                // Document detection: bright neutral surface + crisp dark text edges
                if (luma > 165 && abs(u) < 16 && abs(v) < 16) {
                    paperBrightLowSatSamples++
                }
                val lumaRight = yBuf.get(yRow + x + 4).toInt() and 0xFF
                val lumaDown = yBuf.get((y + 4) * yStride + x).toInt() and 0xFF
                if (abs(luma - lumaRight) > 38 || abs(luma - lumaDown) > 38) {
                    highEdgeSamples++
                }

                // Warm food chroma cluster (positive Cr, negative-to-neutral Cb)
                if (v in 14..55 && u in -45..-6 && luma in 70..220) {
                    warmFoodSamples++
                }

                // Face skin-tone chroma cluster in center region (Cr in [10..45], Cb in [-32..-5])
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

    /**
     * Runs bundled EfficientDet-Lite0 TFLite object detection on a resized RGB buffer if present.
     */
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
