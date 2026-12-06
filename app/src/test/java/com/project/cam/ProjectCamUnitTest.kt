package com.project.cam

import com.project.cam.storage.AppDatabase
import com.project.cam.storage.AspectRatioMode
import com.project.cam.storage.CameraMode
import com.project.cam.storage.DetectedScene
import com.project.cam.storage.ProManualParams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectCamUnitTest {

    @Test
    fun defaultPresets_containAutoNightMoonAndPortrait() {
        val presets = AppDatabase.defaultPresets()
        assertEquals(4, presets.size)
        val names = presets.map { it.name }.toSet()
        assertTrue(names.contains("Auto HD"))
        assertTrue(names.contains("Night Stack"))
        assertTrue(names.contains("Moon SuperRes"))
        assertTrue(names.contains("Portrait Bokeh"))
    }

    @Test
    fun moonPreset_enforcesFastShutterAndLowIso() {
        val moon = AppDatabase.defaultPresets().first { it.id == "preset_moon" }
        assertEquals(CameraMode.MOON.name, moon.mode)
        assertEquals(50, moon.burstFrameCount)
        assertEquals(100, moon.iso)
        assertTrue(moon.shutterSpeedNs <= 10_000_000L)
    }

    @Test
    fun cameraModes_andAspectRatios_areConfigured() {
        assertEquals(10, CameraMode.entries.size)
        assertEquals(4, AspectRatioMode.entries.size)
        assertEquals(4, AspectRatioMode.RATIO_4_3.ratioW)
        assertEquals(3, AspectRatioMode.RATIO_4_3.ratioH)
    }

    @Test
    fun sceneSuggestions_routeToExpectedModes() {
        assertEquals(CameraMode.PORTRAIT, DetectedScene.FACE.suggestedMode)
        assertEquals(CameraMode.MOON, DetectedScene.MOON.suggestedMode)
        assertEquals(CameraMode.NIGHT, DetectedScene.STARS.suggestedMode)
    }

    @Test
    fun proManualDefaults_startWithSafeExposure() {
        val pro = ProManualParams()
        assertFalse(pro.manualEnabled)
        assertEquals(200, pro.iso)
        assertEquals(5500, pro.whiteBalanceKelvin)
    }
}
