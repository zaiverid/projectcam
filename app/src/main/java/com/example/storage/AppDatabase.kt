package com.example.storage

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

@Dao
interface PhotoDao {
    @Query("SELECT * FROM photos ORDER BY createdAt DESC")
    fun getAllPhotos(): Flow<List<Photo>>

    @Query("SELECT * FROM photos WHERE id = :id LIMIT 1")
    suspend fun getPhotoById(id: Long): Photo?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPhoto(photo: Photo): Long

    @Query("DELETE FROM photos WHERE id = :id")
    suspend fun deletePhotoById(id: Long)

    @Query("DELETE FROM photos")
    suspend fun clearAll()
}

@Dao
interface PresetDao {
    @Query("SELECT * FROM presets ORDER BY isDefault DESC, name ASC")
    fun getAllPresets(): Flow<List<Preset>>

    @Query("SELECT * FROM presets WHERE id = :id LIMIT 1")
    suspend fun getPresetById(id: String): Preset?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPresets(presets: List<Preset>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPreset(preset: Preset)
}

@Database(entities = [Photo::class, Preset::class], version = 1, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun photoDao(): PhotoDao
    abstract fun presetDao(): PresetDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "project_cam_db"
                )
                    .addCallback(object : Callback() {
                        override fun onCreate(db: SupportSQLiteDatabase) {
                            super.onCreate(db)
                            CoroutineScope(Dispatchers.IO).launch {
                                INSTANCE?.presetDao()?.insertPresets(defaultPresets())
                            }
                        }
                    })
                    .build()
                INSTANCE = instance
                instance
            }
        }

        /**
         * Four built-in computational photography presets: Auto, Night, Moon, Portrait.
         */
        fun defaultPresets(): List<Preset> = listOf(
            Preset(
                id = "preset_auto",
                name = "Auto HD",
                mode = CameraMode.AUTO.name,
                aiEnhanceEnabled = true,
                aiDenoiseStrength = 0.55f,
                aiSharpenStrength = 0.45f,
                aiColorGrading = true,
                hdrBracketing = true,
                burstFrameCount = 5,
                upscaleFactor = 2,
                iso = 0,
                shutterSpeedNs = 0L,
                whiteBalanceKelvin = 5500,
                manualFocusNormalized = 0f,
                isDefault = true
            ),
            Preset(
                id = "preset_night",
                name = "Night Stack",
                mode = CameraMode.NIGHT.name,
                aiEnhanceEnabled = true,
                aiDenoiseStrength = 0.85f,
                aiSharpenStrength = 0.35f,
                aiColorGrading = true,
                hdrBracketing = false,
                burstFrameCount = 10,
                upscaleFactor = 2,
                iso = 1600,
                shutterSpeedNs = 100_000_000L, // 1/10s
                whiteBalanceKelvin = 4500,
                manualFocusNormalized = 0f,
                isDefault = true
            ),
            Preset(
                id = "preset_moon",
                name = "Moon SuperRes",
                mode = CameraMode.MOON.name,
                aiEnhanceEnabled = true,
                aiDenoiseStrength = 0.75f,
                aiSharpenStrength = 0.80f,
                aiColorGrading = false,
                hdrBracketing = false,
                burstFrameCount = 50,
                upscaleFactor = 4,
                iso = 100,
                shutterSpeedNs = 4_000_000L, // 1/250s to prevent overexposing lunar surface
                whiteBalanceKelvin = 5200,
                manualFocusNormalized = 0.02f, // Infinity focus
                isDefault = true
            ),
            Preset(
                id = "preset_portrait",
                name = "Portrait Bokeh",
                mode = CameraMode.PORTRAIT.name,
                aiEnhanceEnabled = true,
                aiDenoiseStrength = 0.50f,
                aiSharpenStrength = 0.40f,
                aiColorGrading = true,
                hdrBracketing = true,
                burstFrameCount = 5,
                upscaleFactor = 2,
                iso = 0,
                shutterSpeedNs = 0L,
                whiteBalanceKelvin = 5600,
                manualFocusNormalized = 0f,
                isDefault = true
            )
        )
    }
}
