package com.project.cam.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Bundle
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.project.cam.R
import com.project.cam.ai.MoonModeHandler
import com.project.cam.camera.Camera2RawHelper
import com.project.cam.camera.CameraController
import com.project.cam.databinding.ActivityMainBinding
import com.project.cam.processing.FocusPeakingProcessor
import com.project.cam.processing.MultiFrameStacker
import com.project.cam.storage.CameraMode
import com.project.cam.storage.DetectedScene
import com.project.cam.storage.TimerOption
import com.project.cam.utils.TripodSensorMonitor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: CameraViewModel by viewModels()
    private lateinit var cameraController: CameraController
    private lateinit var sensorMonitor: TripodSensorMonitor

    private var lastSceneCheckMs = 0L
    private var lastPeakingMs = 0L
    private var timerJob: Job? = null
    private var timelapseJob: Job? = null
    private val timelapseFrames = mutableListOf<Bitmap>()
    private val panoramaFrames = mutableListOf<Bitmap>()
    private var isPanoramaSweeping = false

    private val modeViews = mutableMapOf<CameraMode, TextView>()
    private lateinit var zoomQuickButtons: List<Pair<TextView, Float>>

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val camGranted = grants[Manifest.permission.CAMERA] == true
        if (camGranted) {
            binding.permissionOverlay.visibility = View.GONE
            bindCameraToViewfinder()
        } else {
            binding.permissionOverlay.visibility = View.VISIBLE
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applySafeWindowInsets()

        cameraController = CameraController(this)
        sensorMonitor = TripodSensorMonitor(this)

        buildModeSelectorStrip()
        wireControls()
        observeViewModel()
        ensureCameraPermissionAndStart()
    }

    private fun applySafeWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootCameraLayout) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.topBar.updatePadding(top = sysBars.top + 8)
            binding.bottomDeck.updatePadding(bottom = sysBars.bottom + 16)
            insets
        }
    }

    private fun ensureCameraPermissionAndStart() {
        val hasCam = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (hasCam) {
            binding.permissionOverlay.visibility = View.GONE
            bindCameraToViewfinder()
        } else {
            binding.permissionOverlay.visibility = View.VISIBLE
            cameraPermissionLauncher.launch(
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            )
        }
    }

    private fun buildModeSelectorStrip() {
        binding.modeContainer.removeAllViews()
        modeViews.clear()
        CameraMode.entries.forEach { mode ->
            val tv = TextView(this).apply {
                text = mode.label
                textSize = 12f
                setPadding(28, 12, 28, 12)
                setTextColor(ContextCompat.getColor(context, R.color.cam_text_secondary))
                setOnClickListener {
                    if (viewModel.uiState.value.isCapturing || viewModel.uiState.value.isRecording) return@setOnClickListener
                    viewModel.setMode(mode)
                    if (mode != CameraMode.PRO && mode != CameraMode.MACRO) {
                        binding.cameraOverlay.updateFocusPeaking(null)
                    }
                    bindCameraToViewfinder()
                }
            }
            modeViews[mode] = tv
            binding.modeContainer.addView(tv)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun wireControls() {
        binding.btnGrantPermission.setOnClickListener {
            cameraPermissionLauncher.launch(
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            )
        }

        binding.btnFlash.setOnClickListener {
            viewModel.cycleFlash()
            cameraController.setFlashMode(viewModel.uiState.value.flashState, viewModel.uiState.value.mode)
        }

        binding.btnTimer.setOnClickListener { viewModel.cycleTimer() }
        binding.btnGrid.setOnClickListener { viewModel.toggleGrid() }
        binding.btnAspect.setOnClickListener { viewModel.cycleAspectRatio() }
        binding.btnAiToggle.setOnClickListener { viewModel.toggleAiMaster() }

        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        binding.btnGallery.setOnClickListener {
            startActivity(Intent(this, GalleryActivity::class.java))
        }

        binding.btnSwitchCamera.setOnClickListener {
            if (viewModel.uiState.value.isCapturing || viewModel.uiState.value.isRecording) return@setOnClickListener
            cameraController.switchLens()
            bindCameraToViewfinder()
        }

        binding.btnShutterContainer.setOnClickListener { onShutterPressed() }

        binding.tvActivePreset.setOnClickListener {
            val presets = viewModel.presets.value
            if (presets.isNotEmpty()) {
                val curName = viewModel.uiState.value.activePresetName
                val idx = presets.indexOfFirst { it.name == curName }
                val next = presets[(idx + 1) % presets.size]
                viewModel.applyPreset(next)
                bindCameraToViewfinder()
                Toast.makeText(this, "Preset: ${next.name}", Toast.LENGTH_SHORT).show()
            }
        }

        zoomQuickButtons = listOf(
            binding.btnZoom1x to 1f,
            binding.btnZoom2x to 2f,
            binding.btnZoom5x to 5f,
            binding.btnZoom10x to 10f,
            binding.btnZoom30x to 30f,
            binding.btnZoom100x to 100f
        )
        zoomQuickButtons.forEach { (btn, z) ->
            btn.setOnClickListener { applyZoom(z) }
        }

        binding.seekZoom.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val zoom = 1.0f + (progress / 10.0f)
                    applyZoom(zoom)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        // Pinch-to-Zoom + Tap-to-Focus gesture detectors on PreviewView
        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val nextZoom = (cameraController.currentZoomRatio * detector.scaleFactor).coerceIn(1f, 100f)
                    applyZoom(nextZoom)
                    return true
                }
            }
        )
        val tapDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapUp(e: MotionEvent): Boolean {
                    cameraController.tapToFocus(binding.previewView, e.x, e.y)
                    binding.cameraOverlay.showFocusReticle(e.x, e.y)
                    return true
                }
            }
        )

        binding.previewView.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            if (!scaleDetector.isInProgress) {
                tapDetector.onTouchEvent(event)
            }
            true
        }

        // Pro manual controls (ISO, Shutter, Focus, White Balance, Focus Peaking, RAW DNG)
        binding.seekIso.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                val iso = 100 + p * 31
                viewModel.updateProParams { it.copy(manualEnabled = true, iso = iso) }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) {
                bindCameraToViewfinder()
            }
        })

        binding.seekShutter.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                val denom = (2000 - p * 19.8f).toInt().coerceAtLeast(2)
                val ns = 1_000_000_000L / denom
                viewModel.updateProParams { it.copy(manualEnabled = true, shutterSpeedNs = ns) }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) {
                bindCameraToViewfinder()
            }
        })

        binding.seekFocus.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                val norm = p / 100f
                viewModel.updateProParams { it.copy(manualEnabled = true, focusDistanceNormalized = norm) }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) {
                bindCameraToViewfinder()
            }
        })

        binding.seekWb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                val kelvin = 2800 + (p * 47) // 2800K .. 7500K
                viewModel.updateProParams { it.copy(manualEnabled = true, whiteBalanceKelvin = kelvin) }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) {
                bindCameraToViewfinder()
            }
        })

        binding.btnFocusPeaking.setOnClickListener {
            val next = !viewModel.uiState.value.proParams.focusPeaking
            viewModel.updateProParams { it.copy(focusPeaking = next) }
            if (!next) binding.cameraOverlay.updateFocusPeaking(null)
        }

        binding.btnProRaw.setOnClickListener {
            if (!viewModel.uiState.value.supportsRawDng) {
                Toast.makeText(this, "Sensor HP ini tidak mendukung output RAW DNG.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            viewModel.updateProParams { it.copy(saveRawDng = !it.saveRawDng) }
        }

        binding.tvDetectedScene.setOnClickListener {
            val suggested = viewModel.uiState.value.detectedScene.scene.suggestedMode
            if (suggested != null && suggested != viewModel.uiState.value.mode) {
                viewModel.setMode(suggested)
                bindCameraToViewfinder()
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            onShutterPressed()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun applyZoom(zoom: Float) {
        val clamped = zoom.coerceIn(1f, 100f)
        cameraController.setZoomRatio(clamped)
        viewModel.updateZoom(clamped, cameraController.hardwareCapabilities.maxHardwareZoom)
        binding.seekZoom.progress = ((clamped - 1.0f) * 10f).toInt().coerceIn(0, 990)
    }

    private fun triggerShutterPulse() {
        binding.viewShutterFlashPulse.apply {
            visibility = View.VISIBLE
            alpha = 0.7f
            animate()
                .alpha(0f)
                .setDuration(130L)
                .withEndAction { visibility = View.GONE }
                .start()
        }
    }

    private fun bindCameraToViewfinder() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) return

        val state = viewModel.uiState.value
        val curSettings = viewModel.settings.value

        cameraController.bindCamera(
            lifecycleOwner = this,
            previewView = binding.previewView,
            mode = state.mode,
            proParams = state.proParams,
            prefer4k = curSettings.prefer4kVideo,
            eisEnabled = curSettings.eisEnabled,
            flashState = state.flashState,
            onFrameAnalyzed = { imageProxy ->
                val now = System.currentTimeMillis()
                val liveState = viewModel.uiState.value

                // Live Focus Peaking (reads liveState dynamically so toggling PEAK works instantaneously)
                if ((liveState.mode == CameraMode.PRO || liveState.mode == CameraMode.MACRO) &&
                    liveState.proParams.focusPeaking &&
                    now - lastPeakingMs > 110L
                ) {
                    lastPeakingMs = now
                    val peakingBmp = FocusPeakingProcessor.computeFocusPeakingOverlay(imageProxy)
                    if (peakingBmp != null) {
                        runOnUiThread { binding.cameraOverlay.updateFocusPeaking(peakingBmp) }
                    }
                }

                // Offline Scene & Moon detection every 400ms
                if (now - lastSceneCheckMs > 400L) {
                    lastSceneCheckMs = now
                    val res = viewModel.objectDetector.analyzeFrame(
                        imageProxy,
                        cameraController.currentZoomRatio
                    )
                    runOnUiThread {
                        viewModel.updateDetectedScene(res)
                        val box = res.boundingBoxNormalized
                        if (box != null) {
                            binding.cameraOverlay.updateDetectionBox(box, res.scene.label)
                        } else {
                            binding.cameraOverlay.updateDetectionBox(null, "")
                        }
                    }
                }
            },
            onBound = { caps ->
                viewModel.updateHardwareInfo(
                    cameraController.currentZoomRatio,
                    caps.maxHardwareZoom,
                    caps.supportsRawDng
                )
                if (state.mode == CameraMode.SLOW_MO && caps.maxHighSpeedFps <= 30) {
                    Toast.makeText(
                        this,
                        "Hardware ini mendukung max ${caps.maxHighSpeedFps}fps (Slow-Mo 120fps tidak tersedia).",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            },
            onError = { err ->
                Toast.makeText(this, "Kamera error: ${err.message}", Toast.LENGTH_LONG).show()
            }
        )
    }

    private fun onShutterPressed() {
        val state = viewModel.uiState.value
        if (state.isCapturing) return

        when (state.mode) {
            CameraMode.VIDEO, CameraMode.SLOW_MO -> handleVideoToggle()
            CameraMode.TIMELAPSE -> handleTimelapseToggle()
            CameraMode.PANORAMA -> handlePanoramaToggle()
            else -> {
                val timerSec = TimerOption.entries[state.timerOptionIndex].seconds
                if (timerSec > 0 && timerJob == null) {
                    startTimerAndCapture(timerSec)
                } else {
                    executePhotoCapture()
                }
            }
        }
    }

    private fun startTimerAndCapture(seconds: Int) {
        timerJob = lifecycleScope.launch {
            binding.tvCountdown.visibility = View.VISIBLE
            for (s in seconds downTo 1) {
                binding.tvCountdown.text = s.toString()
                delay(1000L)
            }
            binding.tvCountdown.visibility = View.GONE
            timerJob = null
            executePhotoCapture()
        }
    }

    private fun executePhotoCapture() {
        val state = viewModel.uiState.value
        val curSettings = viewModel.settings.value
        val cap = viewModel.capability

        triggerShutterPulse()

        // Pro Mode real RAW DNG capture path when enabled & supported
        if (state.mode == CameraMode.PRO && state.proParams.saveRawDng && state.supportsRawDng) {
            executeRawDngCapture(state.proParams)
            return
        }

        val digitalZoomFactor =
            (state.zoomRatio / cameraController.hardwareCapabilities.maxHardwareZoom)
                .coerceAtLeast(1.0f)

        val maxCaptureDim = if (cap.autoDisableHeavyAi && curSettings.autoDowngradeOnLowEnd) 1440 else 2200

        val burstCount = when (state.mode) {
            CameraMode.MOON -> if (sensorMonitor.telemetry.value.isTripodStable) 50 else 16
            CameraMode.NIGHT -> cap.maxBurstFrames.coerceAtMost(10)
            CameraMode.AUTO, CameraMode.PORTRAIT -> if (curSettings.aiMasterEnabled) cap.maxBurstFrames.coerceAtMost(5) else 1
            else -> 1
        }

        lifecycleScope.launch {
            viewModel.setCapturing(true, "Menyiapkan shutter...")
            val brackets = mutableListOf<Bitmap>()
            var preStacked: Bitmap? = null

            try {
                if (state.mode == CameraMode.AUTO &&
                    curSettings.aiMasterEnabled &&
                    curSettings.aiHdrEnabled &&
                    !cap.autoDisableHeavyAi
                ) {
                    brackets.addAll(
                        cameraController.captureHdrBracket(maxCaptureDim) { cur, tot ->
                            viewModel.setProcessingMessage("HDR Bracket $cur/$tot...")
                        }
                    )
                    viewModel.setProcessingMessage("Menggabungkan HDR & AI...")
                    val location = if (curSettings.geotagEnabled) getLastCoarseLocation() else null
                    val result = viewModel.processAndSavePhoto(
                        frames = emptyList(),
                        hdrBrackets = brackets,
                        digitalZoomBeyondHw = digitalZoomFactor,
                        location = location
                    )
                    handleCaptureResult(result)
                } else if (state.mode == CameraMode.MOON) {
                    val moonAcc = MoonModeHandler.StreamingMoonAccumulator()
                    cameraController.captureStreamingBurst(burstCount, maxCaptureDim) { cur, tot, bmp ->
                        viewModel.setProcessingMessage("Moon Lucky Stack $cur/$tot...")
                        withContext(Dispatchers.Default) {
                            moonAcc.addFrame(bmp)
                        }
                    }
                    viewModel.setProcessingMessage("Lunar Super-Res & Crater Detail...")
                    preStacked = moonAcc.buildMergedBitmap()
                    val location = if (curSettings.geotagEnabled) getLastCoarseLocation() else null
                    val result = viewModel.processAndSavePreStacked(
                        preStacked = preStacked,
                        mergedFrameCount = moonAcc.acceptedFrames,
                        hdrBrackets = emptyList(),
                        digitalZoomBeyondHw = digitalZoomFactor,
                        location = location
                    )
                    handleCaptureResult(result)
                } else {
                    val burstAcc = MultiFrameStacker.StreamingBurstAccumulator()
                    cameraController.captureStreamingBurst(burstCount, maxCaptureDim) { cur, tot, bmp ->
                        viewModel.setProcessingMessage(
                            if (tot > 1) "Stacking frame $cur/$tot..." else "Menangkap foto..."
                        )
                        withContext(Dispatchers.Default) {
                            burstAcc.addFrame(bmp)
                        }
                    }
                    viewModel.setProcessingMessage("AI Enhancement offline...")
                    preStacked = burstAcc.buildMergedBitmap()
                    val location = if (curSettings.geotagEnabled) getLastCoarseLocation() else null
                    val result = viewModel.processAndSavePreStacked(
                        preStacked = preStacked,
                        mergedFrameCount = burstAcc.frameCount,
                        hdrBrackets = emptyList(),
                        digitalZoomBeyondHw = digitalZoomFactor,
                        location = location
                    )
                    handleCaptureResult(result)
                }
            } catch (t: Throwable) {
                Toast.makeText(this@MainActivity, "Capture gagal: ${t.message}", Toast.LENGTH_LONG).show()
            } finally {
                preStacked?.let { if (!it.isRecycled) it.recycle() }
                brackets.forEach { if (!it.isRecycled) it.recycle() }
                viewModel.setCapturing(false, null)
            }
        }
    }

    private fun executeRawDngCapture(proParams: com.project.cam.storage.ProManualParams) {
        lifecycleScope.launch {
            viewModel.setCapturing(true, "Menangkap RAW Bayer (.dng)...")
            val tempDng = File(cacheDir, "raw_${System.currentTimeMillis()}.dng")
            try {
                cameraController.unbindAll()
                val lens = if (cameraController.lensFacing == CameraSelector.LENS_FACING_FRONT) {
                    android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT
                } else {
                    android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK
                }
                val rawRes = Camera2RawHelper.captureRawDng(this@MainActivity, lens, proParams, tempDng)
                if (rawRes.isSuccess) {
                    val saved = viewModel.saveDngFileRecord(tempDng)
                    saved.onSuccess {
                        Toast.makeText(this@MainActivity, "RAW DNG tersimpan: ${it.displayName}", Toast.LENGTH_SHORT).show()
                    }.onFailure {
                        Toast.makeText(this@MainActivity, "Gagal simpan DNG: ${it.message}", Toast.LENGTH_LONG).show()
                    }
                } else {
                    Toast.makeText(this@MainActivity, "RAW gagal: ${rawRes.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                }
            } finally {
                tempDng.delete()
                viewModel.setCapturing(false, null)
                bindCameraToViewfinder()
            }
        }
    }

    private fun handleCaptureResult(result: Result<Pair<com.project.cam.storage.Photo, com.project.cam.storage.AiResult>>) {
        result.onSuccess { (_, aiRes) ->
            Toast.makeText(this, "Tersimpan: ${aiRes.summary}", Toast.LENGTH_SHORT).show()
        }.onFailure { err ->
            Toast.makeText(this, "Gagal simpan: ${err.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun handleVideoToggle() {
        if (cameraController.isRecordingVideo()) {
            cameraController.stopVideoRecording()
            viewModel.setRecording(false, null)
            return
        }
        val hasAudio = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val mode = viewModel.uiState.value.mode
        val started = cameraController.startVideoRecording(includeAudio = hasAudio) { event ->
            when (event) {
                is VideoRecordEvent.Start -> viewModel.setRecording(true, "Merekam ${mode.label}...")
                is VideoRecordEvent.Finalize -> {
                    viewModel.setRecording(false, null)
                    if (!event.hasError()) {
                        val uri = event.outputResults.outputUri.toString()
                        lifecycleScope.launch {
                            viewModel.recordSavedVideo(uri, mode, "EIS=${viewModel.settings.value.eisEnabled}")
                        }
                        Toast.makeText(this, "Video tersimpan ke Galeri", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, "Video error: ${event.error}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        if (!started) {
            Toast.makeText(this, "Video belum siap, coba lagi.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun handleTimelapseToggle() {
        if (viewModel.uiState.value.isRecording) {
            timelapseJob?.cancel()
            timelapseJob = null
            viewModel.setRecording(false, "Mengencode MP4 Timelapse...")
            lifecycleScope.launch {
                val snapshot = timelapseFrames.toList()
                timelapseFrames.clear()
                val res = viewModel.saveTimelapseVideo(snapshot)
                viewModel.setProcessingMessage(null)
                res.onSuccess {
                    Toast.makeText(this@MainActivity, "Timelapse MP4 tersimpan!", Toast.LENGTH_SHORT).show()
                }.onFailure {
                    Toast.makeText(this@MainActivity, "Timelapse gagal: ${it.message}", Toast.LENGTH_LONG).show()
                }
            }
        } else {
            timelapseFrames.clear()
            viewModel.setRecording(true, "Timelapse: 0 frame")
            timelapseJob = lifecycleScope.launch {
                while (true) {
                    runCatching {
                        val bmp = cameraController.captureSingleBitmap(maxDimension = 1280)
                        timelapseFrames.add(bmp)
                        viewModel.setProcessingMessage("Timelapse: ${timelapseFrames.size} frame")
                    }
                    delay(1200L)
                }
            }
        }
    }

    private fun handlePanoramaToggle() {
        if (isPanoramaSweeping) {
            isPanoramaSweeping = false
            viewModel.setRecording(false, "Menjahit Panorama...")
            lifecycleScope.launch {
                val digitalZoom = (viewModel.uiState.value.zoomRatio /
                    cameraController.hardwareCapabilities.maxHardwareZoom).coerceAtLeast(1f)
                val snapshot = panoramaFrames.toList()
                panoramaFrames.clear()
                val res = viewModel.processAndSavePhoto(
                    frames = snapshot,
                    hdrBrackets = emptyList(),
                    digitalZoomBeyondHw = digitalZoom,
                    location = null
                )
                snapshot.forEach { if (!it.isRecycled) it.recycle() }
                viewModel.setProcessingMessage(null)
                handleCaptureResult(res)
            }
        } else {
            isPanoramaSweeping = true
            panoramaFrames.clear()
            sensorMonitor.resetPanoramaYaw()
            viewModel.setRecording(true, "Geser HP perlahan ke kanan...")
            lifecycleScope.launch {
                var nextYawTrigger = 0f
                while (isPanoramaSweeping && panoramaFrames.size < 6) {
                    val yaw = abs(sensorMonitor.telemetry.value.accumulatedYawDegrees)
                    if (panoramaFrames.isEmpty() || yaw >= nextYawTrigger) {
                        runCatching {
                            val bmp = cameraController.captureSingleBitmap(maxDimension = 1400)
                            panoramaFrames.add(bmp)
                            nextYawTrigger = yaw + 14f
                            viewModel.setProcessingMessage("Panorama: ${panoramaFrames.size}/6 frame (tap shutter untuk selesai)")
                        }
                    }
                    delay(350L)
                }
                if (isPanoramaSweeping) handlePanoramaToggle()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun getLastCoarseLocation(): Location? {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) return null
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        return runCatching { lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) }.getOrNull()
    }

    private fun observeViewModel() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state ->
                        modeViews.forEach { (mode, tv) ->
                            val active = mode == state.mode
                            tv.setTextColor(
                                ContextCompat.getColor(
                                    this@MainActivity,
                                    if (active) R.color.cam_accent_amber else R.color.cam_text_secondary
                                )
                            )
                            tv.setTypeface(null, if (active) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                        }

                        binding.cameraOverlay.aspectRatio = state.aspectRatio
                        binding.btnAspect.text = state.aspectRatio.label
                        binding.btnTimer.text = TimerOption.entries[state.timerOptionIndex].label
                        binding.btnFlash.setImageResource(
                            if (state.flashState.name == "OFF") R.drawable.ic_flash_off else R.drawable.ic_flash_auto
                        )
                        binding.tvZoomReadout.text = String.format(Locale.US, "%.1fx", state.zoomRatio)
                        binding.tvActivePreset.text = state.activePresetName

                        // Highlight nearest zoom quick pill
                        val nearestPill = zoomQuickButtons.minByOrNull { abs(it.second - state.zoomRatio) }?.first
                        zoomQuickButtons.forEach { (btn, _) ->
                            val selected = btn == nearestPill
                            btn.setTextColor(
                                ContextCompat.getColor(
                                    this@MainActivity,
                                    if (selected) R.color.cam_accent_amber else R.color.cam_white
                                )
                            )
                            btn.setTypeface(null, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                        }

                        val isDigitalZoom = state.zoomRatio > state.maxHardwareZoom + 0.1f
                        binding.tvHonestZoomNotice.visibility =
                            if (isDigitalZoom || state.mode == CameraMode.MOON) View.VISIBLE else View.GONE

                        val isMoon = state.mode == CameraMode.MOON
                        binding.tvMoonBanner.visibility = if (isMoon) View.VISIBLE else View.GONE
                        binding.tvTripodStatus.visibility = if (isMoon) View.VISIBLE else View.GONE

                        binding.proControlPanel.visibility =
                            if (state.mode == CameraMode.PRO || state.mode == CameraMode.MACRO) View.VISIBLE else View.GONE
                        binding.tvProIso.text = "ISO ${state.proParams.iso}"
                        val denom = (1_000_000_000L / state.proParams.shutterSpeedNs.coerceAtLeast(1L)).coerceAtLeast(1L)
                        binding.tvProShutter.text = "1/${denom}s"
                        binding.tvProWb.text = "WB ${state.proParams.whiteBalanceKelvin}K"
                        binding.tvProFocus.text = if (state.proParams.focusDistanceNormalized <= 0.01f) "FOCUS AF" else "MF ${(state.proParams.focusDistanceNormalized * 100).toInt()}%"
                        binding.btnFocusPeaking.setTextColor(
                            ContextCompat.getColor(
                                this@MainActivity,
                                if (state.proParams.focusPeaking) R.color.cam_accent_cyan else R.color.cam_text_secondary
                            )
                        )
                        binding.btnProRaw.text = if (state.proParams.saveRawDng) "DNG" else "JPG"
                        binding.btnProRaw.setTextColor(
                            ContextCompat.getColor(
                                this@MainActivity,
                                if (state.proParams.saveRawDng) R.color.cam_accent_amber else R.color.cam_text_secondary
                            )
                        )

                        val scene = state.detectedScene.scene
                        if (scene != DetectedScene.NONE) {
                            binding.tvDetectedScene.visibility = View.VISIBLE
                            binding.tvDetectedScene.text = if (scene.suggestedMode != null && scene.suggestedMode != state.mode) {
                                "${scene.label} • Tap -> ${scene.suggestedMode.label}"
                            } else {
                                scene.label
                            }
                        } else {
                            binding.tvDetectedScene.visibility = View.GONE
                        }

                        binding.shutterInner.setBackgroundResource(
                            if (state.isRecording) R.drawable.bg_shutter_recording else R.drawable.bg_shutter_inner
                        )
                        if (state.processingMessage != null) {
                            binding.processingPill.visibility = View.VISIBLE
                            binding.tvProcessingStatus.text = state.processingMessage
                        } else {
                            binding.processingPill.visibility = View.GONE
                        }
                    }
                }

                launch {
                    viewModel.settings.collect { s ->
                        binding.cameraOverlay.showGrid = s.gridEnabled
                        binding.cameraOverlay.showLevel = s.levelIndicatorEnabled
                        binding.btnAiToggle.text = if (s.aiMasterEnabled) "AI ON" else "RAW"
                        binding.btnAiToggle.setTextColor(
                            ContextCompat.getColor(
                                this@MainActivity,
                                if (s.aiMasterEnabled) R.color.cam_accent_amber else R.color.cam_text_muted
                            )
                        )
                    }
                }

                launch {
                    sensorMonitor.telemetry.collect { t ->
                        binding.cameraOverlay.updateLevel(t.rollDegrees, t.isLevel)
                        if (viewModel.uiState.value.mode == CameraMode.MOON) {
                            binding.tvTripodStatus.text = if (t.isTripodStable) {
                                getString(R.string.moon_tripod_ready)
                            } else {
                                getString(R.string.moon_tripod_warning)
                            }
                            binding.tvTripodStatus.setTextColor(
                                ContextCompat.getColor(
                                    this@MainActivity,
                                    if (t.isTripodStable) R.color.cam_accent_green else R.color.cam_accent_amber
                                )
                            )
                        }
                    }
                }

                launch {
                    viewModel.photos.collect { list ->
                        val latest = list.firstOrNull { !it.isVideo && !it.isRawDng }
                        if (latest != null) {
                            val thumb = withContext(Dispatchers.IO) {
                                runCatching {
                                    contentResolver.openInputStream(Uri.parse(latest.uriString))?.use { stream ->
                                        val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
                                        BitmapFactory.decodeStream(stream, null, opts)
                                    }
                                }.getOrNull()
                            }
                            if (thumb != null) binding.btnGallery.setImageBitmap(thumb)
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        sensorMonitor.start()
    }

    override fun onPause() {
        super.onPause()
        sensorMonitor.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        timerJob?.cancel()
        timelapseJob?.cancel()
        timelapseFrames.forEach { if (!it.isRecycled) it.recycle() }
        panoramaFrames.forEach { if (!it.isRecycled) it.recycle() }
        cameraController.release()
    }
}
