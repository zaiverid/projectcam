package com.project.cam.processing

import android.graphics.Bitmap
import com.project.cam.ai.AiEnhancer
import com.project.cam.ai.MoonModeHandler
import com.project.cam.storage.AiResult
import com.project.cam.storage.AspectRatioMode
import com.project.cam.storage.CameraMode
import com.project.cam.storage.DetectedScene
import com.project.cam.storage.DeviceCapability
import com.project.cam.storage.SettingsState
import com.project.cam.utils.ImageUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Orchestrates the end-to-end offline Computational Photography Pipeline.
 * Supports both pre-stacked streaming bitmaps (for 50-frame Moon & 10-frame Night captures)
 * and HDR exposure bracket lists.
 */
class ComputationalPipeline(
    private val aiEnhancer: AiEnhancer,
    private val moonModeHandler: MoonModeHandler
) {

    suspend fun processPreStackedBitmap(
        preStacked: Bitmap,
        mergedFrameCount: Int,
        hdrBrackets: List<Bitmap>,
        mode: CameraMode,
        aspectRatio: AspectRatioMode,
        digitalZoomBeyondHardware: Float,
        detectedScene: DetectedScene,
        settings: SettingsState,
        capability: DeviceCapability
    ): Pair<Bitmap, AiResult> = withContext(Dispatchers.Default) {
        val startMs = System.currentTimeMillis()
        var usedTflite = false
        var denoiseApplied = false
        var hdrApplied = false
        var upscaleApplied = 1
        var colorGraded = false
        var bokehApplied = false
        var moonEnhanced = false

        var working: Bitmap = when {
            mode == CameraMode.MOON -> {
                val maxZoomUpscale = if (settings.autoDowngradeOnLowEnd && capability.autoDisableHeavyAi) 2 else 4
                val zoomed = if (digitalZoomBeyondHardware > 1.05f) {
                    ImageUtils.applyDigitalZoomCrop(preStacked, digitalZoomBeyondHardware)
                } else {
                    preStacked.copy(Bitmap.Config.ARGB_8888, false)
                }
                val upscaleFactor = if (settings.aiMasterEnabled && settings.aiUpscaleEnabled) maxZoomUpscale else 1
                val (moonBmp, tfliteUsed) = moonModeHandler.finishMoonEnhancement(
                    stackedMoon = zoomed,
                    aiEnhancer = aiEnhancer,
                    upscaleFactor = upscaleFactor
                )
                if (tfliteUsed) usedTflite = true
                moonEnhanced = true
                upscaleApplied = upscaleFactor
                moonBmp
            }

            hdrBrackets.size >= 2 && settings.aiMasterEnabled && settings.aiHdrEnabled -> {
                hdrApplied = true
                MultiFrameStacker.fuseHdrExposureBracket(hdrBrackets)
            }

            else -> preStacked.copy(Bitmap.Config.ARGB_8888, false)
        }

        if (mode != CameraMode.MOON && digitalZoomBeyondHardware > 1.05f) {
            val zoomed = ImageUtils.applyDigitalZoomCrop(working, digitalZoomBeyondHardware)
            if (zoomed != working) working.recycle()
            working = zoomed
        }

        if (settings.aiMasterEnabled && mode != CameraMode.MOON) {
            val isLowEndThrottled = settings.autoDowngradeOnLowEnd && capability.autoDisableHeavyAi

            if (settings.aiDenoiseEnabled && (mode == CameraMode.NIGHT || mode == CameraMode.AUTO || mode == CameraMode.PORTRAIT)) {
                val strength = if (mode == CameraMode.NIGHT) 0.85f else 0.50f
                val (denoised, tflite) = aiEnhancer.denoise(working, strength)
                if (denoised != working) working.recycle()
                working = denoised
                denoiseApplied = true
                if (tflite) usedTflite = true
            }

            if (settings.aiHdrEnabled && !hdrApplied && mode != CameraMode.PRO) {
                val (toned, tflite) = aiEnhancer.applyHdrToneMapping(working)
                if (toned != working) working.recycle()
                working = toned
                hdrApplied = true
                if (tflite) usedTflite = true
            }

            if (mode == CameraMode.PORTRAIT || (settings.autoSceneSwitchEnabled && detectedScene == DetectedScene.FACE)) {
                val bokeh = aiEnhancer.applyPortraitBokeh(working)
                if (bokeh != working) working.recycle()
                working = bokeh
                bokehApplied = true
            }

            if (settings.aiUpscaleEnabled && !isLowEndThrottled) {
                val targetUpscale = when {
                    digitalZoomBeyondHardware >= 4f -> capability.maxUpscaleFactor
                    mode == CameraMode.MACRO -> 2
                    else -> 2
                }.coerceAtMost(capability.maxUpscaleFactor)

                if (targetUpscale > 1 && maxOf(working.width, working.height) <= 1800) {
                    val (upscaled, tflite) = aiEnhancer.upscale(working, targetUpscale)
                    if (upscaled != working) working.recycle()
                    working = upscaled
                    upscaleApplied = targetUpscale
                    if (tflite) usedTflite = true
                }
            }

            if (settings.aiColorGradingEnabled) {
                val graded = applySceneColorGrade(working, detectedScene, mode)
                if (graded != working) working.recycle()
                working = graded
                colorGraded = true
            }
        }

        if (mode != CameraMode.PANORAMA) {
            val cropped = ImageUtils.cropToAspectRatio(working, aspectRatio)
            if (cropped != working) working.recycle()
            working = cropped
        }

        val elapsed = System.currentTimeMillis() - startMs
        val totalMerged = maxOf(mergedFrameCount, hdrBrackets.size)
        val summary = buildString {
            append("${mode.label} • ${totalMerged}f")
            if (denoiseApplied) append(" • Denoise")
            if (hdrApplied) append(" • HDR")
            if (upscaleApplied > 1) append(" • ${upscaleApplied}x SR")
            if (bokehApplied) append(" • Bokeh")
            if (moonEnhanced) append(" • Lunar Detail")
            append(" (${elapsed}ms)")
        }

        working to AiResult(
            success = true,
            framesMerged = totalMerged,
            denoiseApplied = denoiseApplied,
            hdrApplied = hdrApplied,
            upscaleFactorApplied = upscaleApplied,
            colorGraded = colorGraded,
            bokehApplied = bokehApplied,
            moonEnhanced = moonEnhanced,
            usedTfliteModel = usedTflite,
            usedGpuDelegate = aiEnhancer.isGpuActive,
            processingTimeMs = elapsed,
            summary = summary
        )
    }

    suspend fun processCapture(
        frames: List<Bitmap>,
        hdrBrackets: List<Bitmap>,
        mode: CameraMode,
        aspectRatio: AspectRatioMode,
        digitalZoomBeyondHardware: Float,
        detectedScene: DetectedScene,
        settings: SettingsState,
        capability: DeviceCapability
    ): Pair<Bitmap, AiResult> = withContext(Dispatchers.Default) {
        require(frames.isNotEmpty() || hdrBrackets.isNotEmpty()) { "No input frames to process" }
        val base = when {
            mode == CameraMode.PANORAMA -> MultiFrameStacker.stitchPanorama(frames)
            hdrBrackets.size >= 2 && settings.aiMasterEnabled && settings.aiHdrEnabled -> hdrBrackets.first()
            frames.size > 1 -> MultiFrameStacker.stackAlignedBurst(frames)
            else -> frames.first()
        }
        val res = processPreStackedBitmap(
            preStacked = base,
            mergedFrameCount = maxOf(frames.size, hdrBrackets.size),
            hdrBrackets = hdrBrackets,
            mode = mode,
            aspectRatio = aspectRatio,
            digitalZoomBeyondHardware = digitalZoomBeyondHardware,
            detectedScene = detectedScene,
            settings = settings,
            capability = capability
        )
        if (base != frames.firstOrNull() && base != hdrBrackets.firstOrNull() && !base.isRecycled) {
            base.recycle()
        }
        res
    }

    suspend fun enhanceExistingBitmap(
        source: Bitmap,
        capability: DeviceCapability
    ): Pair<Bitmap, AiResult> = processPreStackedBitmap(
        preStacked = source,
        mergedFrameCount = 1,
        hdrBrackets = emptyList(),
        mode = CameraMode.AUTO,
        aspectRatio = AspectRatioMode.RATIO_4_3,
        digitalZoomBeyondHardware = 1f,
        detectedScene = DetectedScene.NONE,
        settings = SettingsState(
            aiMasterEnabled = true,
            aiDenoiseEnabled = true,
            aiUpscaleEnabled = true,
            aiHdrEnabled = true,
            aiColorGradingEnabled = true
        ),
        capability = capability
    )

    private fun applySceneColorGrade(
        src: Bitmap,
        scene: DetectedScene,
        mode: CameraMode
    ): Bitmap {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)

        val warmth = when (scene) {
            DetectedScene.FOOD -> 1.07f
            DetectedScene.FACE -> 1.03f
            else -> 1.0f
        }
        val satBoost = when {
            scene == DetectedScene.FOOD -> 1.20f
            scene == DetectedScene.DOCUMENT -> 0.85f
            mode == CameraMode.NIGHT -> 1.08f
            else -> 1.12f
        }
        val contrast = if (scene == DetectedScene.DOCUMENT) 1.32f else 1.06f

        for (i in px.indices) {
            val c = px[i]
            var r = ((c shr 16) and 0xFF).toFloat() * warmth
            var g = ((c shr 8) and 0xFF).toFloat()
            var b = (c and 0xFF).toFloat() / warmth

            val luma = 0.299f * r + 0.587f * g + 0.114f * b
            r = luma + (r - luma) * satBoost
            g = luma + (g - luma) * satBoost
            b = luma + (b - luma) * satBoost

            r = (r - 128f) * contrast + 128f
            g = (g - 128f) * contrast + 128f
            b = (b - 128f) * contrast + 128f

            px[i] = (0xFF shl 24) or
                (r.roundToInt().coerceIn(0, 255) shl 16) or
                (g.roundToInt().coerceIn(0, 255) shl 8) or
                b.roundToInt().coerceIn(0, 255)
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }
}
