package com.project.cam.ui

import android.app.Application
import android.graphics.Bitmap
import android.location.Location
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.project.cam.ai.AiEnhancer
import com.project.cam.ai.DeviceCapabilityProfiler
import com.project.cam.ai.MoonModeHandler
import com.project.cam.ai.ObjectDetector
import com.project.cam.ai.SceneDetectionResult
import com.project.cam.processing.ComputationalPipeline
import com.project.cam.processing.TimelapseEncoder
import com.project.cam.storage.AiResult
import com.project.cam.storage.AspectRatioMode
import com.project.cam.storage.CameraMode
import com.project.cam.storage.CameraRepository
import com.project.cam.storage.DetectedScene
import com.project.cam.storage.DeviceCapability
import com.project.cam.storage.FlashState
import com.project.cam.storage.MediaStoreSaver
import com.project.cam.storage.Photo
import com.project.cam.storage.Preset
import com.project.cam.storage.ProManualParams
import com.project.cam.storage.SettingsState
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
    val supportsRawDng: Boolean = false,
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
        val nextPro = currentPro.copy(
            manualEnabled = (mode == CameraMode.PRO),
            focusPeaking = if (mode == CameraMode.PRO || mode == CameraMode.MACRO) currentPro.focusPeaking else false
        )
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

    fun updateHardwareInfo(zoomRatio: Float, maxHardwareZoom: Float, supportsRawDng: Boolean) {
        _uiState.value = _uiState.value.copy(
            zoomRatio = zoomRatio.coerceIn(1f, 100f),
            maxHardwareZoom = maxHardwareZoom.coerceAtLeast(1f),
            supportsRawDng = supportsRawDng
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

    suspend fun processAndSavePreStacked(
        preStacked: Bitmap,
        mergedFrameCount: Int,
        hdrBrackets: List<Bitmap>,
        digitalZoomBeyondHw: Float,
        location: Location?
    ): Result<Pair<Photo, AiResult>> {
        val state = _uiState.value
        val curSettings = settings.value

        if (curSettings.saveOriginalComparison) {
            MediaStoreSaver.saveJpegBitmap(
                context = getApplication(),
                bitmap = preStacked,
                prefix = "PCAM_RAW_ORIG",
                location = location,
                aiDescription = "Original stacked frame prior to AI enhancement"
            )
        }

        val (finalBitmap, aiResult) = pipeline.processPreStackedBitmap(
            preStacked = preStacked,
            mergedFrameCount = mergedFrameCount,
            hdrBrackets = hdrBrackets,
            mode = state.mode,
            aspectRatio = state.aspectRatio,
            digitalZoomBeyondHardware = digitalZoomBeyondHw,
            detectedScene = state.detectedScene.scene,
            settings = curSettings,
            capability = capability
        )

        return saveFinalBitmapRecord(finalBitmap, aiResult, location)
    }

    suspend fun processAndSavePhoto(
        frames: List<Bitmap>,
        hdrBrackets: List<Bitmap>,
        digitalZoomBeyondHw: Float,
        location: Location?
    ): Result<Pair<Photo, AiResult>> {
        val state = _uiState.value
        val curSettings = settings.value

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

        return saveFinalBitmapRecord(finalBitmap, aiResult, location)
    }

    private suspend fun saveFinalBitmapRecord(
        finalBitmap: Bitmap,
        aiResult: AiResult,
        location: Location?
    ): Result<Pair<Photo, AiResult>> {
        val state = _uiState.value
        val curSettings = settings.value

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

    suspend fun saveDngFileRecord(tempDngFile: File): Result<Photo> {
        return MediaStoreSaver.saveDngFile(getApplication(), tempDngFile, "PCAM_PRO_RAW")
            .map { (uri, displayName) ->
                val state = _uiState.value
                val photo = Photo(
                    uriString = uri.toString(),
                    displayName = displayName,
                    modeUsed = CameraMode.PRO.name,
                    isRawDng = true,
                    zoomRatio = state.zoomRatio,
                    aiEnhanced = false,
                    notes = "Uncompressed Bayer RAW (.dng) ISO ${state.proParams.iso}"
                )
                val id = repository.savePhotoRecord(photo)
                photo.copy(id = id)
            }
    }

    suspend fun saveTimelapseVideo(frames: List<Bitmap>): Result<Photo> {
        val tempFile = File(getApplication<Application>().cacheDir, "tl_${System.currentTimeMillis()}.mp4")
        val frameCount = frames.size
        val encoded = TimelapseEncoder.encodeFramesToMp4(frames, tempFile, fps = 24)
        frames.forEach { if (!it.isRecycled) it.recycle() }
        if (encoded.isFailure) return Result.failure(encoded.exceptionOrNull()!!)

        return MediaStoreSaver.saveFileToMediaStoreVideo(getApplication(), tempFile, "PCAM_TIMELAPSE")
            .map { (uri, displayName) ->
                val photo = Photo(
                    uriString = uri.toString(),
                    displayName = displayName,
                    modeUsed = CameraMode.TIMELAPSE.name,
                    isVideo = true,
                    notes = "Timelapse $frameCount frame @ 24fps"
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
