package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.example.ai.AiEnhancer
import com.example.ai.MoonModeHandler
import com.example.processing.MultiFrameStacker
import com.example.storage.AppDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @Test
    fun `read string from context matches Project Cam`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("Project Cam", appName)
    }

    @Test
    fun `default presets contain Auto Night Moon and Portrait`() {
        val presets = AppDatabase.defaultPresets()
        assertEquals(4, presets.size)
        val names = presets.map { it.name }.toSet()
        assertTrue(names.contains("Auto HD"))
        assertTrue(names.contains("Night Stack"))
        assertTrue(names.contains("Moon SuperRes"))
        assertTrue(names.contains("Portrait Bokeh"))
    }

    @Test
    fun `multi frame stacker merges burst frames cleanly`() = runBlocking {
        val frame1 = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(100, 120, 140))
        }
        val frame2 = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(110, 130, 150))
        }
        val merged = MultiFrameStacker.stackAlignedBurst(listOf(frame1, frame2))
        assertEquals(32, merged.width)
        assertEquals(32, merged.height)
        val pixel = merged.getPixel(16, 16)
        assertTrue(Color.red(pixel) in 100..110)
    }

    @Test
    fun `moon mode handler processes burst without bundled tflite`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val enhancer = AiEnhancer(context)
        val moonHandler = MoonModeHandler()
        val f1 = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(10, 10, 12))
            setPixel(24, 24, Color.rgb(240, 240, 235))
        }
        val (out, _) = moonHandler.processMoonBurst(listOf(f1), enhancer, upscaleFactor = 2)
        assertEquals(96, out.width)
        assertEquals(96, out.height)
    }
}
