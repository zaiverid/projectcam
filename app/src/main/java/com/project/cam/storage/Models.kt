package com.project.cam.storage

import androidx.room.Entity
import androidx.room.PrimaryKey

enum class CameraMode(val label: String) {
    AUTO("AUTO"),
    NIGHT("MALAM"),
    MOON("BULAN"),
    PORTRAIT("POTRET"),
    PRO("PRO"),
    MACRO("MAKRO"),
    PANORAMA("PANO"),
    VIDEO("VIDEO"),
    SLOW_MO("SLOW-MO"),
    TIMELAPSE("TIMELAPSE")
}

enum class AspectRatioMode(val label: String, val ratioW: Int, val ratioH: Int) {
    RATIO_4_3("4:3", 4, 3),
    RATIO_16_9("16:9", 16, 9),
    RATIO_1_1("1:1", 1, 1),
    RATIO_3_4("3:4", 3, 4)
}

enum class FlashState(val label: String) {
    OFF("OFF"),
    AUTO("AUTO"),
    ON("ON")
}

enum class TimerOption(val seconds: Int, val label: String) {
    OFF(0, "OFF"),
    SEC_3(3, "3s"),
    SEC_10(10, "10s")
}

enum class DetectedScene(val label: String, val suggestedMode: CameraMode?) {
    NONE("Netral", null),
    FACE("Wajah Terdeteksi", CameraMode.PORTRAIT),
    ANIMAL("Hewan", CameraMode.AUTO),
    FOOD("Makanan", CameraMode.AUTO),
    DOCUMENT("Dokumen / Teks", CameraMode.AUTO),
    MOON("Bulan Terdeteksi", CameraMode.MOON),
    STARS("Langit Berbintang", CameraMode.NIGHT)
}

enum class DeviceTier(val label: String) {
    LOW_END("HP Kentang (<=3GB RAM / CPU Hemat)"),
    MID_RANGE("Menengah (4-6GB RAM)"),
    HIGH_END("Flagship (>=8GB RAM)")
}

data class DeviceCapability(
    val tier: DeviceTier,
    val totalRamMb: Long,
    val cpuCores: Int,
    val hasGpuDelegate: Boolean,
    val maxBurstFrames: Int,
    val maxUpscaleFactor: Int,
    val autoDisableHeavyAi: Boolean
)

/**
 * Room Entity representing a captured photo, DNG RAW, or video saved to MediaStore.
 */
@Entity(tableName = "photos")
data class Photo(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uriString: String,
    val displayName: String,
    val modeUsed: String,
    val isVideo: Boolean = false,
    val isRawDng: Boolean = false,
    val width: Int = 0,
    val height: Int = 0,
    val zoomRatio: Float = 1.0f,
    val aiEnhanced: Boolean = false,
    val framesStacked: Int = 1,
    val upscaleFactor: Int = 1,
    val processingTimeMs: Long = 0L,
    val detectedScene: String = DetectedScene.NONE.name,
    val notes: String = "",
    val createdAt: Long = System.currentTimeMillis()
)

/**
 * Room Entity representing a reusable camera & computational photography preset.
 */
@Entity(tableName = "presets")
data class Preset(
    @PrimaryKey val id: String,
    val name: String,
    val mode: String,
    val aiEnhanceEnabled: Boolean,
    val aiDenoiseStrength: Float,
    val aiSharpenStrength: Float,
    val aiColorGrading: Boolean,
    val hdrBracketing: Boolean,
    val burstFrameCount: Int,
    val upscaleFactor: Int,
    val iso: Int,
    val shutterSpeedNs: Long,
    val whiteBalanceKelvin: Int,
    val manualFocusNormalized: Float,
    val isDefault: Boolean = false
)

/**
 * Result produced by the on-device Computational Photography & TFLite pipeline.
 */
data class AiResult(
    val success: Boolean,
    val framesMerged: Int,
    val denoiseApplied: Boolean,
    val hdrApplied: Boolean,
    val upscaleFactorApplied: Int,
    val colorGraded: Boolean,
    val bokehApplied: Boolean,
    val moonEnhanced: Boolean,
    val usedTfliteModel: Boolean,
    val usedGpuDelegate: Boolean,
    val processingTimeMs: Long,
    val summary: String
)

data class ProManualParams(
    val manualEnabled: Boolean = false,
    val iso: Int = 200,
    val shutterSpeedNs: Long = 16_666_666L, // 1/60s
    val focusDistanceNormalized: Float = 0.0f, // 0 = AF/infinity, 1 = macro close
    val whiteBalanceKelvin: Int = 5500,
    val saveRawDng: Boolean = false,
    val focusPeaking: Boolean = false
)

data class SettingsState(
    val aiMasterEnabled: Boolean = true,
    val aiDenoiseEnabled: Boolean = true,
    val aiUpscaleEnabled: Boolean = true,
    val aiHdrEnabled: Boolean = true,
    val aiColorGradingEnabled: Boolean = true,
    val autoSceneSwitchEnabled: Boolean = true,
    val autoDowngradeOnLowEnd: Boolean = true,
    val prefer4kVideo: Boolean = true,
    val eisEnabled: Boolean = true,
    val geotagEnabled: Boolean = false,
    val saveOriginalComparison: Boolean = false,
    val gridEnabled: Boolean = true,
    val levelIndicatorEnabled: Boolean = true
)
