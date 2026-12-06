package com.project.cam.storage

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "project_cam_prefs")

class CameraRepository(private val context: Context) {

    private val db = AppDatabase.getInstance(context)
    private val photoDao = db.photoDao()
    private val presetDao = db.presetDao()

    val allPhotos: Flow<List<Photo>> = photoDao.getAllPhotos()
    val allPresets: Flow<List<Preset>> = presetDao.getAllPresets()

    val settingsFlow: Flow<SettingsState> = context.dataStore.data.map { prefs ->
        SettingsState(
            aiMasterEnabled = prefs[KEY_AI_MASTER] ?: true,
            aiDenoiseEnabled = prefs[KEY_AI_DENOISE] ?: true,
            aiUpscaleEnabled = prefs[KEY_AI_UPSCALE] ?: true,
            aiHdrEnabled = prefs[KEY_AI_HDR] ?: true,
            aiColorGradingEnabled = prefs[KEY_AI_COLOR] ?: true,
            autoSceneSwitchEnabled = prefs[KEY_AUTO_SCENE] ?: true,
            autoDowngradeOnLowEnd = prefs[KEY_AUTO_LOW_END] ?: true,
            prefer4kVideo = prefs[KEY_PREFER_4K] ?: true,
            eisEnabled = prefs[KEY_EIS] ?: true,
            geotagEnabled = prefs[KEY_GEOTAG] ?: false,
            saveOriginalComparison = prefs[KEY_SAVE_ORIGINAL] ?: false,
            gridEnabled = prefs[KEY_GRID] ?: true,
            levelIndicatorEnabled = prefs[KEY_LEVEL] ?: true
        )
    }

    suspend fun ensureDefaultPresetsSeeded() {
        val current = presetDao.getAllPresets().first()
        if (current.isEmpty()) {
            presetDao.insertPresets(AppDatabase.defaultPresets())
        }
    }

    suspend fun savePhotoRecord(photo: Photo): Long = photoDao.insertPhoto(photo)

    suspend fun deletePhotoRecord(id: Long) = photoDao.deletePhotoById(id)

    suspend fun savePreset(preset: Preset) = presetDao.insertPreset(preset)

    suspend fun updateBooleanSetting(key: Preferences.Key<Boolean>, value: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[key] = value
        }
    }

    companion object {
        val KEY_AI_MASTER = booleanPreferencesKey("ai_master_enabled")
        val KEY_AI_DENOISE = booleanPreferencesKey("ai_denoise_enabled")
        val KEY_AI_UPSCALE = booleanPreferencesKey("ai_upscale_enabled")
        val KEY_AI_HDR = booleanPreferencesKey("ai_hdr_enabled")
        val KEY_AI_COLOR = booleanPreferencesKey("ai_color_grading_enabled")
        val KEY_AUTO_SCENE = booleanPreferencesKey("auto_scene_switch_enabled")
        val KEY_AUTO_LOW_END = booleanPreferencesKey("auto_downgrade_low_end")
        val KEY_PREFER_4K = booleanPreferencesKey("prefer_4k_video")
        val KEY_EIS = booleanPreferencesKey("eis_enabled")
        val KEY_GEOTAG = booleanPreferencesKey("geotag_enabled")
        val KEY_SAVE_ORIGINAL = booleanPreferencesKey("save_original_comparison")
        val KEY_GRID = booleanPreferencesKey("grid_enabled")
        val KEY_LEVEL = booleanPreferencesKey("level_indicator_enabled")
    }
}
