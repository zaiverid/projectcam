package com.example.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.RggbChannelVector
import android.util.Range
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.example.storage.CameraMode
import com.example.storage.FlashState
import com.example.storage.ProManualParams
import com.example.utils.ImageUtils
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class HardwareCameraCapabilities(
    val maxHardwareZoom: Float = 4f,
    val supportsRawDng: Boolean = false,
    val supports4kVideo: Boolean = false,
    val maxHighSpeedFps: Int = 30,
    val minFocusDistanceDiopters: Float = 0f,
    val exposureCompRange: Range<Int> = Range(-4, 4)
)

/**
 * CameraX + Camera2Interop Controller supporting:
 * - Photo Burst Capture (in-memory YUV/JPEG frames for Multi-Frame Stacking & Moon Mode)
 * - Exposure Bracketing (-2 / 0 / +2 EV) for HDR Merge
 * - Video Recording (1080p/4K + EIS stabilization + Slow-Mo FPS inspection)
 * - Pro Manual Controls (ISO, Shutter Speed, Manual Focus, White Balance Kelvin)
 * - Live ImageAnalysis callback for Object/Scene Detection, Moon Tracking & Focus Peaking
 */
@OptIn(ExperimentalCamera2Interop::class)
class CameraController(private val context: Context) {

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var preview: Preview? = null
    private var imageCapture: ImageCapture? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null

    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val captureExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    var lensFacing: Int = CameraSelector.LENS_FACING_BACK
        private set

    var hardwareCapabilities: HardwareCameraCapabilities = HardwareCameraCapabilities()
        private set

    var currentZoomRatio: Float = 1.0f
        private set

    fun bindCamera(
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView,
        mode: CameraMode,
        proParams: ProManualParams,
        prefer4k: Boolean,
        eisEnabled: Boolean,
        flashState: FlashState,
        onFrameAnalyzed: (ImageProxy) -> Unit,
        onBound: (HardwareCameraCapabilities) -> Unit,
        onError: (Throwable) -> Unit
    ) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                val provider = future.get()
                cameraProvider = provider
                provider.unbindAll()

                val selector = CameraSelector.Builder()
                    .requireLensFacing(lensFacing)
                    .build()

                hardwareCapabilities = queryHardwareCapabilities(lensFacing)

                val previewBuilder = Preview.Builder()
                val captureBuilder = ImageCapture.Builder()
                    .setCaptureMode(
                        if (mode == CameraMode.MOON || mode == CameraMode.NIGHT) {
                            ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY
                        } else {
                            ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
                        }
                    )
                    .setFlashMode(mapFlashMode(flashState))

                // Apply Camera2Interop controls for Pro Manual, EIS, or Slow-Mo FPS
                applyCamera2Extender(
                    previewBuilder = previewBuilder,
                    captureBuilder = captureBuilder,
                    mode = mode,
                    proParams = proParams,
                    eisEnabled = eisEnabled
                )

                val builtPreview = previewBuilder.build().also {
                    it.surfaceProvider = previewView.surfaceProvider
                }
                val builtCapture = captureBuilder.build()

                val builtAnalysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                    .build()
                    .also { analysis ->
                        analysis.setAnalyzer(analysisExecutor) { proxy ->
                            try {
                                onFrameAnalyzed(proxy)
                            } finally {
                                proxy.close()
                            }
                        }
                    }

                preview = builtPreview
                imageCapture = builtCapture
                imageAnalysis = builtAnalysis

                camera = if (mode == CameraMode.VIDEO || mode == CameraMode.SLOW_MO) {
                    val qualitySelector = QualitySelector.fromOrderedList(
                        if (prefer4k && mode == CameraMode.VIDEO && hardwareCapabilities.supports4kVideo) {
                            listOf(Quality.UHD, Quality.FHD, Quality.HD)
                        } else {
                            listOf(Quality.FHD, Quality.HD, Quality.SD)
                        }
                    )
                    val recorder = Recorder.Builder()
                        .setQualitySelector(qualitySelector)
                        .build()
                    val builtVideo = VideoCapture.withOutput(recorder)
                    videoCapture = builtVideo
                    provider.bindToLifecycle(
                        lifecycleOwner,
                        selector,
                        builtPreview,
                        builtVideo,
                        builtAnalysis
                    )
                } else {
                    videoCapture = null
                    provider.bindToLifecycle(
                        lifecycleOwner,
                        selector,
                        builtPreview,
                        builtCapture,
                        builtAnalysis
                    )
                }

                // Refresh live zoom limit from CameraInfo
                val zoomState = camera?.cameraInfo?.zoomState?.value
                if (zoomState != null) {
                    hardwareCapabilities = hardwareCapabilities.copy(
                        maxHardwareZoom = zoomState.maxZoomRatio.coerceAtLeast(1f),
                        exposureCompRange = camera?.cameraInfo?.exposureState?.exposureCompensationRange
                            ?: Range(-4, 4)
                    )
                }

                setZoomRatio(currentZoomRatio)
                onBound(hardwareCapabilities)
            } catch (t: Throwable) {
                onError(t)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    fun switchLens() {
        lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
            CameraSelector.LENS_FACING_FRONT
        } else {
            CameraSelector.LENS_FACING_BACK
        }
        currentZoomRatio = 1.0f
    }

    /**
     * Applies requested zoom 1x..100x:
     * Hardware zoom is applied up to maxHardwareZoom; anything beyond is tracked for
     * Digital Zoom + AI Super Resolution crop during capture.
     */
    fun setZoomRatio(requestedZoom: Float): Float {
        currentZoomRatio = requestedZoom.coerceIn(1.0f, 100.0f)
        val hwZoom = currentZoomRatio.coerceAtMost(hardwareCapabilities.maxHardwareZoom)
        camera?.cameraControl?.setZoomRatio(hwZoom)
        return (currentZoomRatio / hardwareCapabilities.maxHardwareZoom).coerceAtLeast(1.0f)
    }

    fun setFlashMode(flashState: FlashState) {
        imageCapture?.flashMode = mapFlashMode(flashState)
        if (flashState == FlashState.ON) {
            // Leave torch off for photo flash; only use torch in Macro/Video if needed
            camera?.cameraControl?.enableTorch(false)
        }
    }

    fun tapToFocus(previewView: PreviewView, x: Float, y: Float) {
        val factory = previewView.meteringPointFactory
        val point = factory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(3, TimeUnit.SECONDS)
            .build()
        camera?.cameraControl?.startFocusAndMetering(action)
    }

    suspend fun setExposureCompensationIndex(index: Int) {
        val range = hardwareCapabilities.exposureCompRange
        val clamped = index.coerceIn(range.lower, range.upper)
        val ctrl = camera?.cameraControl ?: return
        suspendCancellableCoroutine<Unit> { cont ->
            val future = ctrl.setExposureCompensationIndex(clamped)
            future.addListener({
                if (cont.isActive) cont.resume(Unit)
            }, ContextCompat.getMainExecutor(context))
        }
    }

    /**
     * Captures a single in-memory Bitmap via CameraX ImageCapture.
     */
    suspend fun captureSingleBitmap(maxDimension: Int = 2400): Bitmap {
        val cap = imageCapture ?: error("ImageCapture belum siap")
        return suspendCancellableCoroutine { cont ->
            cap.takePicture(captureExecutor, object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    try {
                        val bmp = ImageUtils.imageProxyToBitmap(image, maxDimension = maxDimension)
                        if (cont.isActive) cont.resume(bmp)
                    } catch (t: Throwable) {
                        if (cont.isActive) cont.resumeWithException(t)
                    } finally {
                        image.close()
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    if (cont.isActive) cont.resumeWithException(exception)
                }
            })
        }
    }

    /**
     * Captures a burst of frames for Computational Stacking / Moon Lucky-Imaging.
     */
    suspend fun captureBurst(
        frameCount: Int,
        maxDimension: Int,
        onProgress: (Int, Int) -> Unit
    ): List<Bitmap> {
        val result = ArrayList<Bitmap>(frameCount)
        for (i in 0 until frameCount) {
            onProgress(i + 1, frameCount)
            val bmp = captureSingleBitmap(maxDimension = maxDimension)
            result.add(bmp)
        }
        return result
    }

    /**
     * Captures 3-frame HDR Exposure Bracket (-2 EV, 0 EV, +2 EV).
     */
    suspend fun captureHdrBracket(
        maxDimension: Int,
        onProgress: (Int, Int) -> Unit
    ): List<Bitmap> {
        val evSteps = listOf(-2, 0, 2)
        val frames = ArrayList<Bitmap>(3)
        try {
            evSteps.forEachIndexed { idx, ev ->
                onProgress(idx + 1, evSteps.size)
                setExposureCompensationIndex(ev)
                frames.add(captureSingleBitmap(maxDimension = maxDimension))
            }
        } finally {
            setExposureCompensationIndex(0)
        }
        return frames
    }

    @SuppressLint("MissingPermission")
    fun startVideoRecording(
        includeAudio: Boolean,
        onStatus: (VideoRecordEvent) -> Unit
    ): Boolean {
        val vc = videoCapture ?: return false
        if (activeRecording != null) return false

        val displayName = "PCAM_VID_${System.currentTimeMillis()}.mp4"
        val contentValues = android.content.ContentValues().apply {
            put(android.provider.MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(android.provider.MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                put(android.provider.MediaStore.Video.Media.RELATIVE_PATH, "Movies/ProjectCam")
            }
        }
        val outputOpts = MediaStoreOutputOptions.Builder(
            context.contentResolver,
            android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        ).setContentValues(contentValues).build()

        var pending = vc.output.prepareRecording(context, outputOpts)
        if (includeAudio) {
            pending = pending.withAudioEnabled()
        }
        activeRecording = pending.start(ContextCompat.getMainExecutor(context)) { event ->
            onStatus(event)
            if (event is VideoRecordEvent.Finalize) {
                activeRecording = null
            }
        }
        return true
    }

    fun stopVideoRecording() {
        activeRecording?.stop()
        activeRecording = null
    }

    fun isRecordingVideo(): Boolean = activeRecording != null

    private fun applyCamera2Extender(
        previewBuilder: Preview.Builder,
        captureBuilder: ImageCapture.Builder,
        mode: CameraMode,
        proParams: ProManualParams,
        eisEnabled: Boolean
    ) {
        val previewExt = Camera2Interop.Extender(previewBuilder)
        val captureExt = Camera2Interop.Extender(captureBuilder)

        if (eisEnabled && (mode == CameraMode.VIDEO || mode == CameraMode.SLOW_MO)) {
            previewExt.setCaptureRequestOption(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
            )
        }

        if (mode == CameraMode.MOON) {
            // Lock infinity focus & reduce exposure slightly to keep moon craters crisp instead of blown-out white
            captureExt.setCaptureRequestOption(
                CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                -3
            )
        }

        if (mode == CameraMode.PRO && proParams.manualEnabled) {
            val applyManual: (Camera2Interop.Extender<*>) -> Unit = { ext ->
                ext.setCaptureRequestOption(
                    CaptureRequest.CONTROL_AE_MODE,
                    CaptureRequest.CONTROL_AE_MODE_OFF
                )
                ext.setCaptureRequestOption(
                    CaptureRequest.SENSOR_SENSITIVITY,
                    proParams.iso.coerceIn(50, 6400)
                )
                ext.setCaptureRequestOption(
                    CaptureRequest.SENSOR_EXPOSURE_TIME,
                    proParams.shutterSpeedNs.coerceIn(100_000L, 1_000_000_000L)
                )
                if (proParams.focusDistanceNormalized > 0f && hardwareCapabilities.minFocusDistanceDiopters > 0f) {
                    ext.setCaptureRequestOption(
                        CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_OFF
                    )
                    ext.setCaptureRequestOption(
                        CaptureRequest.LENS_FOCUS_DISTANCE,
                        proParams.focusDistanceNormalized * hardwareCapabilities.minFocusDistanceDiopters
                    )
                }
                // Map Kelvin (2800K..7500K) to RGGB gains
                val wbNorm = ((proParams.whiteBalanceKelvin - 2800f) / 4700f).coerceIn(0f, 1f)
                val redGain = 1.2f + wbNorm * 1.1f
                val blueGain = 2.3f - wbNorm * 1.1f
                ext.setCaptureRequestOption(
                    CaptureRequest.CONTROL_AWB_MODE,
                    CaptureRequest.CONTROL_AWB_MODE_OFF
                )
                ext.setCaptureRequestOption(
                    CaptureRequest.COLOR_CORRECTION_MODE,
                    CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX
                )
                ext.setCaptureRequestOption(
                    CaptureRequest.COLOR_CORRECTION_GAINS,
                    RggbChannelVector(redGain, 1.0f, 1.0f, blueGain)
                )
            }
            applyManual(previewExt)
            applyManual(captureExt)
        }
    }

    private fun mapFlashMode(flashState: FlashState): Int = when (flashState) {
        FlashState.OFF -> ImageCapture.FLASH_MODE_OFF
        FlashState.AUTO -> ImageCapture.FLASH_MODE_AUTO
        FlashState.ON -> ImageCapture.FLASH_MODE_ON
    }

    private fun queryHardwareCapabilities(targetFacing: Int): HardwareCameraCapabilities {
        return runCatching {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val desiredLens = if (targetFacing == CameraSelector.LENS_FACING_FRONT) {
                CameraCharacteristics.LENS_FACING_FRONT
            } else {
                CameraCharacteristics.LENS_FACING_BACK
            }
            for (id in manager.cameraIdList) {
                val chars = manager.getCameraCharacteristics(id)
                if (chars.get(CameraCharacteristics.LENS_FACING) != desiredLens) continue

                val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
                val supportsRaw = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
                val maxZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4f
                val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val highSpeedMax = map?.highSpeedVideoFpsRanges?.maxOfOrNull { it.upper } ?: 30
                val videoSizes = map?.getOutputSizes(android.media.MediaRecorder::class.java)
                val has4k = videoSizes?.any { it.width >= 3840 && it.height >= 2160 } ?: false

                return HardwareCameraCapabilities(
                    maxHardwareZoom = maxZoom.coerceAtLeast(1f),
                    supportsRawDng = supportsRaw,
                    supports4kVideo = has4k,
                    maxHighSpeedFps = highSpeedMax,
                    minFocusDistanceDiopters = minFocus
                )
            }
            HardwareCameraCapabilities()
        }.getOrDefault(HardwareCameraCapabilities())
    }

    fun release() {
        stopVideoRecording()
        cameraProvider?.unbindAll()
        analysisExecutor.shutdownNow()
        captureExecutor.shutdownNow()
    }
}
