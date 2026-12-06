package com.example.ai

import android.app.ActivityManager
import android.content.Context
import com.example.storage.DeviceCapability
import com.example.storage.DeviceTier
import org.tensorflow.lite.gpu.CompatibilityList

/**
 * Profiles hardware capabilities so Project Cam adapts gracefully on "HP Kentang" (low-end phones)
 * without crashing with OutOfMemoryError or freezing the UI for 30 seconds.
 */
object DeviceCapabilityProfiler {

    @Volatile
    private var cached: DeviceCapability? = null

    fun profile(context: Context): DeviceCapability {
        cached?.let { return it }

        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)

        val totalRamMb = memInfo.totalMem / (1024L * 1024L)
        val cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val hasGpu = runCatching {
            CompatibilityList().isDelegateSupportedOnThisDevice
        }.getOrDefault(false)

        val tier = when {
            totalRamMb <= 3200L || cpuCores <= 4 -> DeviceTier.LOW_END
            totalRamMb <= 6200L -> DeviceTier.MID_RANGE
            else -> DeviceTier.HIGH_END
        }

        val capability = when (tier) {
            DeviceTier.LOW_END -> DeviceCapability(
                tier = tier,
                totalRamMb = totalRamMb,
                cpuCores = cpuCores,
                hasGpuDelegate = hasGpu,
                maxBurstFrames = 4,
                maxUpscaleFactor = 2,
                autoDisableHeavyAi = true
            )
            DeviceTier.MID_RANGE -> DeviceCapability(
                tier = tier,
                totalRamMb = totalRamMb,
                cpuCores = cpuCores,
                hasGpuDelegate = hasGpu,
                maxBurstFrames = 8,
                maxUpscaleFactor = 2,
                autoDisableHeavyAi = false
            )
            DeviceTier.HIGH_END -> DeviceCapability(
                tier = tier,
                totalRamMb = totalRamMb,
                cpuCores = cpuCores,
                hasGpuDelegate = hasGpu,
                maxBurstFrames = 12,
                maxUpscaleFactor = 4,
                autoDisableHeavyAi = false
            )
        }

        cached = capability
        return capability
    }
}
