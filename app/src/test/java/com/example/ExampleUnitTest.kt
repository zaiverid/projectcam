package com.example

import com.example.storage.AppDatabase
import com.example.storage.AspectRatioMode
import com.example.storage.CameraMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExampleUnitTest {

    @Test
    fun addition_isCorrect() {
        assertEquals(4, 2 + 2)
    }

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
    fun cameraModes_andAspectRatios_areConfigured() {
        assertEquals(10, CameraMode.entries.size)
        assertEquals(4, AspectRatioMode.entries.size)
        assertEquals(4, AspectRatioMode.RATIO_4_3.ratioW)
        assertEquals(3, AspectRatioMode.RATIO_4_3.ratioH)
    }
}
