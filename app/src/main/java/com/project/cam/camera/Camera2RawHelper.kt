package com.project.cam.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import com.project.cam.storage.ProManualParams
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.io.FileOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Captures genuine uncompressed 16-bit Bayer RAW (.dng) files via Camera2 DngCreator
 * when the device hardware exposes REQUEST_AVAILABLE_CAPABILITIES_RAW in Pro Mode.
 */
object Camera2RawHelper {

    @SuppressLint("MissingPermission")
    suspend fun captureRawDng(
        context: Context,
        lensFacing: Int,
        proParams: ProManualParams,
        outputFile: File
    ): Result<File> = runCatching {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = manager.cameraIdList.firstOrNull { id ->
            val chars = manager.getCameraCharacteristics(id)
            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            chars.get(CameraCharacteristics.LENS_FACING) == lensFacing &&
                caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
        } ?: error("Sensor kamera ini tidak mendukung RAW/DNG hardware")

        val chars = manager.getCameraCharacteristics(cameraId)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: error("StreamConfigurationMap unavailable")
        val rawSize = map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width * it.height }
            ?: error("RAW_SENSOR output size tidak tersedia")

        val thread = HandlerThread("ProjectCamRaw").apply { start() }
        val handler = Handler(thread.looper)

        try {
            suspendCancellableCoroutine { cont ->
                val reader = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 2)
                var openedDevice: CameraDevice? = null
                var latestResult: TotalCaptureResult? = null
                var latestImage: android.media.Image? = null

                fun tryWriteDng() {
                    val img = latestImage ?: return
                    val res = latestResult ?: return
                    try {
                        DngCreator(chars, res).use { dng ->
                            FileOutputStream(outputFile).use { fos ->
                                dng.writeImage(fos, img)
                            }
                        }
                        img.close()
                        openedDevice?.close()
                        reader.close()
                        if (cont.isActive) cont.resume(outputFile)
                    } catch (t: Throwable) {
                        img.close()
                        openedDevice?.close()
                        reader.close()
                        if (cont.isActive) cont.resumeWithException(t)
                    }
                }

                reader.setOnImageAvailableListener({ r ->
                    latestImage = r.acquireLatestImage()
                    tryWriteDng()
                }, handler)

                manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        openedDevice = device
                        @Suppress("DEPRECATION")
                        device.createCaptureSession(
                            listOf(reader.surface),
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(session: CameraCaptureSession) {
                                    val req = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                                        addTarget(reader.surface)
                                        if (proParams.manualEnabled) {
                                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                                            set(CaptureRequest.SENSOR_SENSITIVITY, proParams.iso.coerceIn(50, 6400))
                                            set(CaptureRequest.SENSOR_EXPOSURE_TIME, proParams.shutterSpeedNs)
                                        }
                                    }
                                    session.capture(req.build(), object : CameraCaptureSession.CaptureCallback() {
                                        override fun onCaptureCompleted(
                                            s: CameraCaptureSession,
                                            r: CaptureRequest,
                                            result: TotalCaptureResult
                                        ) {
                                            latestResult = result
                                            tryWriteDng()
                                        }
                                    }, handler)
                                }

                                override fun onConfigureFailed(session: CameraCaptureSession) {
                                    device.close()
                                    reader.close()
                                    if (cont.isActive) cont.resumeWithException(IllegalStateException("RAW session configure failed"))
                                }
                            },
                            handler
                        )
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        device.close()
                        reader.close()
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        device.close()
                        reader.close()
                        if (cont.isActive) cont.resumeWithException(IllegalStateException("Camera2 RAW error $error"))
                    }
                }, handler)
            }
        } finally {
            thread.quitSafely()
        }
    }
}
