package com.example.ui

import android.app.Application
import android.graphics.Bitmap
import android.location.Location
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.AiEnhancer
import com.example.ai.DeviceCapabilityProfiler
import com.example.ai.MoonModeHandler
import com.example.ai.ObjectDetector
import com.example.ai.SceneDetectionResult
import com.example.processing.ComputationalPipeline
import com.example.processing.TimelapseEncoder
import com.example.storage.AiResult
import com.example.storage.AspectRatioMode
import com.example.storage.CameraMode
import com.example.storage.CameraRepository
import com.example.storage.DetectedScene
import com.example.storage.DeviceCapability
import com.example.storage.FlashState
import com.example.storage.MediaStoreSaver
import com.example.storage.Photo
import com.example.storage.Preset
import com.example.storage.ProManualParams
import com.example.storage.SettingsState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File

data class CameraUiState(
    val mode: CameraMode = CameraMode.AUTO,
    val aspectRatio: AspectRatioMode = AspectRatioMode.RATIO_4_3,
    val flashState: FlashState = FlashState.OFF,
    val timerOptionIndex: Int = 0,
    val zoomRatio: Float = 1.0f,
    val maxHardwareZoom: Float = 4.0f,
    val isCapturing: Boolean = false,
    val isRecording: Boolean = false,
    val processingMessage: String? = null,
    val detectedScene: SceneDetectionResult = SceneDetectionResult(DetectedScene.NONE, 0f),
    val proParams: ProManualParams = ProManualParams(),
    val activePresetName: String = "Auto HD",
    val lastAiSummary: String = ""
)

class CameraViewModel(application: Application) : AndroidViewModel(application) {

    val repository = CameraRepository(application)
    val capability: DeviceCapability = DeviceCapabilityProfiler.profile(application)
    val aiEnhancer = AiEnhancer(application)
    val objectDetector = ObjectDetector(application)
    val moonModeHandler = MoonModeHandler()
    val pipeline = ComputationalPipeline(aiEnhancer, moonModeHandler)

    val settings: StateFlow<SettingsState> = repository.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, SettingsState())

    val photos: StateFlow<List<Photo>> = repository.allPhotos
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val presets: StateFlow<List<Preset>> = repository.allPresets
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _uiState = MutableStateFlow(CameraUiState())
    val uiState: StateFlow<CameraUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            repository.ensureDefaultPresetsSeeded()
            aiEnhancer.initialize(capability)
            objectDetector.initialize()
        }
    }

    fun setMode(mode: CameraMode) {
        val currentPro = _uiState.value.proParams
        val nextPro = currentPro.copy(manualEnabled = (mode == CameraMode.PRO))
        _uiState.value = _uiState.value.copy(
            mode = mode,
            proParams = nextPro,
            activePresetName = when (mode) {
                CameraMode.NIGHT -> "Night Stack"
                CameraMode.MOON -> "Moon SuperRes"
                CameraMode.PORTRAIT -> "Portrait Bokeh"
                else -> "Auto HD"
            }
        )
    }

    fun cycleAspectRatio() {
        val all = AspectRatioMode.entries
        val next = all[(_uiState.value.aspectRatio.ordinal + 1) % all.size]
        _uiState.value = _uiState.value.copy(aspectRatio = next)
    }

    fun cycleFlash() {
        val all = FlashState.entries
        val next = all[(_uiState.value.flashState.ordinal + 1) % all.size]
        _uiState.value = _uiState.value.copy(flashState = next)
    }

    fun cycleTimer() {
        _uiState.value = _uiState.value.copy(
            timerOptionIndex = (_uiState.value.timerOptionIndex + 1) % 3
        )
    }

    fun updateZoom(zoomRatio: Float, maxHardwareZoom: Float) {
        _uiState.value = _uiState.value.copy(
            zoomRatio = zoomRatio.coerceIn(1f, 100f),
            maxHardwareZoom = maxHardwareZoom.coerceAtLeast(1f)
        )
    }

    fun updateDetectedScene(result: SceneDetectionResult) {
        _uiState.value = _uiState.value.copy(detectedScene = result)
    }

    fun updateProParams(transform: (ProManualParams) -> ProManualParams) {
        _uiState.value = _uiState.value.copy(proParams = transform(_uiState.value.proParams))
    }

    fun applyPreset(preset: Preset) {
        val parsedMode = runCatching { CameraMode.valueOf(preset.mode) }.getOrDefault(CameraMode.AUTO)
        _uiState.value = _uiState.value.copy(
            mode = parsedMode,
            activePresetName = preset.name,
            proParams = _uiState.value.proParams.copy(
                manualEnabled = parsedMode == CameraMode.PRO,
                iso = if (preset.iso > 0) preset.iso else 200,
                shutterSpeedNs = if (preset.shutterSpeedNs > 0L) preset.shutterSpeedNs else 16_666_666L,
                whiteBalanceKelvin = preset.whiteBalanceKelvin,
                focusDistanceNormalized = preset.manualFocusNormalized
            )
        )
    }

    fun toggleAiMaster() {
        viewModelScope.launch {
            repository.updateBooleanSetting(
                CameraRepository.KEY_AI_MASTER,
                !settings.value.aiMasterEnabled
            )
        }
    }

    fun toggleGrid() {
        viewModelScope.launch {
            repository.updateBooleanSetting(
                CameraRepository.KEY_GRID,
                !settings.value.gridEnabled
            )
        }
    }

    fun setCapturing(capturing: Boolean, message: String? = null) {
        _uiState.value = _uiState.value.copy(isCapturing = capturing, processingMessage = message)
    }

    fun setRecording(recording: Boolean, message: String? = null) {
        _uiState.value = _uiState.value.copy(isRecording = recording, processingMessage = message)
    }

    fun setProcessingMessage(message: String?) {
        _uiState.value = _uiState.value.copy(processingMessage = message)
    }

    suspend fun processAndSavePhoto(
        frames: List<Bitmap>,
        hdrBrackets: List<Bitmap>,
        digitalZoomBeyondHw: Float,
        location: Location?
    ): Result<Pair<Photo, AiResult>> {
        val state = _uiState.value
        val curSettings = settings.value

        // Optionally save original unenhanced frame for A/B comparison
        if (curSettings.saveOriginalComparison && frames.isNotEmpty()) {
            MediaStoreSaver.saveJpegBitmap(
                context = getApplication(),
                bitmap = frames.first(),
                prefix = "PCAM_RAW_ORIG",
                location = location,
                aiDescription = "Original unenhanced frame"
            )
        }

        val (finalBitmap, aiResult) = pipeline.processCapture(
            frames = frames,
            hdrBrackets = hdrBrackets,
            mode = state.mode,
            aspectRatio = state.aspectRatio,
            digitalZoomBeyondHardware = digitalZoomBeyondHw,
            detectedScene = state.detectedScene.scene,
            settings = curSettings,
            capability = capability
        )

        val saveRes = MediaStoreSaver.saveJpegBitmap(
            context = getApplication(),
            bitmap = finalBitmap,
            prefix = "PCAM_${state.mode.name}",
            location = location,
            aiDescription = aiResult.summary
        )

        val w = finalBitmap.width
        val h = finalBitmap.height
        finalBitmap.recycle()

        return saveRes.map { (uri, displayName) ->
            val photo = Photo(
                uriString = uri.toString(),
                displayName = displayName,
                modeUsed = state.mode.name,
                width = w,
                height = h,
                zoomRatio = state.zoomRatio,
                aiEnhanced = curSettings.aiMasterEnabled,
                framesStacked = aiResult.framesMerged,
                upscaleFactor = aiResult.upscaleFactorApplied,
                processingTimeMs = aiResult.processingTimeMs,
                detectedScene = state.detectedScene.scene.name,
                notes = aiResult.summary
            )
            val id = repository.savePhotoRecord(photo)
            _uiState.value = _uiState.value.copy(lastAiSummary = aiResult.summary)
            photo.copy(id = id) to aiResult
        }
    }

    suspend fun saveTimelapseVideo(frames: List<Bitmap>): Result<Photo> {
        val tempFile = File(getApplication<Application>().cacheDir, "tl_${System.currentTimeMillis()}.mp4")
        val encoded = TimelapseEncoder.encodeFramesToMp4(frames, tempFile, fps = 24)
        frames.forEach { it.recycle() }
        if (encoded.isFailure) return Result.failure(encoded.exceptionOrNull()!!)

        return MediaStoreSaver.saveFileToMediaStoreVideo(getApplication(), tempFile, "PCAM_TIMELAPSE")
            .map { (uri, displayName) ->
                val photo = Photo(
                    uriString = uri.toString(),
                    displayName = displayName,
                    modeUsed = CameraMode.TIMELAPSE.name,
                    isVideo = true,
                    notes = "Timelapse ${frames.size} frame @ 24fps"
                )
                val id = repository.savePhotoRecord(photo)
                photo.copy(id = id)
            }
    }

    suspend fun recordSavedVideo(uriString: String, mode: CameraMode, info: String) {
        val photo = Photo(
            uriString = uriString,
            displayName = "PCAM_${mode.name}_${System.currentTimeMillis()}.mp4",
            modeUsed = mode.name,
            isVideo = true,
            notes = info
        )
        repository.savePhotoRecord(photo)
    }

    override fun onCleared() {
        super.onCleared()
        aiEnhancer.close()
        objectDetector.close()
    }
}
