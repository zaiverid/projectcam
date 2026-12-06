package com.project.cam.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.project.cam.ai.DeviceCapabilityProfiler
import com.project.cam.databinding.ActivitySettingsBinding
import com.project.cam.storage.CameraRepository
import kotlinx.coroutines.launch

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var repository: CameraRepository
    private var suppressListeners = false

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        lifecycleScope.launch {
            repository.updateBooleanSetting(CameraRepository.KEY_GEOTAG, granted)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootSettingsLayout) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(top = sys.top, bottom = sys.bottom)
            insets
        }

        repository = CameraRepository(this)
        val cap = DeviceCapabilityProfiler.profile(this)
        binding.tvDeviceProfile.text = buildString {
            append("Kelas: ${cap.tier.label}\n")
            append("RAM: ${cap.totalRamMb} MB • CPU Cores: ${cap.cpuCores}\n")
            append("GPU TFLite Delegate: ${if (cap.hasGpuDelegate) "Didukung" else "Fallback CPU XNNPACK"}\n")
            append("Batas Burst Aman: ${cap.maxBurstFrames} frame • Max Upscale: ${cap.maxUpscaleFactor}x")
        }

        binding.btnSettingsBack.setOnClickListener { finish() }

        binding.tvLinkWebsite.setOnClickListener {
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://projectcam.web.id")))
            }
        }
        binding.tvLinkTelegram.setOnClickListener {
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/zaiverid")))
            }
        }

        wireSwitch(binding.swAiMaster, CameraRepository.KEY_AI_MASTER)
        wireSwitch(binding.swAiDenoise, CameraRepository.KEY_AI_DENOISE)
        wireSwitch(binding.swAiUpscale, CameraRepository.KEY_AI_UPSCALE)
        wireSwitch(binding.swAiHdr, CameraRepository.KEY_AI_HDR)
        wireSwitch(binding.swAiColor, CameraRepository.KEY_AI_COLOR)
        wireSwitch(binding.swAutoScene, CameraRepository.KEY_AUTO_SCENE)
        wireSwitch(binding.swLowEndFallback, CameraRepository.KEY_AUTO_LOW_END)
        wireSwitch(binding.swSaveOriginal, CameraRepository.KEY_SAVE_ORIGINAL)
        wireSwitch(binding.swPrefer4k, CameraRepository.KEY_PREFER_4K)
        wireSwitch(binding.swEis, CameraRepository.KEY_EIS)
        wireSwitch(binding.swLevel, CameraRepository.KEY_LEVEL)

        binding.swGeotag.setOnCheckedChangeListener { _, checked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            if (checked && ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                locationPermissionLauncher.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
            } else {
                lifecycleScope.launch {
                    repository.updateBooleanSetting(CameraRepository.KEY_GEOTAG, checked)
                }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                repository.settingsFlow.collect { s ->
                    suppressListeners = true
                    binding.swAiMaster.isChecked = s.aiMasterEnabled
                    binding.swAiDenoise.isChecked = s.aiDenoiseEnabled
                    binding.swAiUpscale.isChecked = s.aiUpscaleEnabled
                    binding.swAiHdr.isChecked = s.aiHdrEnabled
                    binding.swAiColor.isChecked = s.aiColorGradingEnabled
                    binding.swAutoScene.isChecked = s.autoSceneSwitchEnabled
                    binding.swLowEndFallback.isChecked = s.autoDowngradeOnLowEnd
                    binding.swSaveOriginal.isChecked = s.saveOriginalComparison
                    binding.swPrefer4k.isChecked = s.prefer4kVideo
                    binding.swEis.isChecked = s.eisEnabled
                    binding.swLevel.isChecked = s.levelIndicatorEnabled
                    binding.swGeotag.isChecked = s.geotagEnabled
                    suppressListeners = false
                }
            }
        }
    }

    private fun wireSwitch(
        sw: androidx.appcompat.widget.SwitchCompat,
        key: androidx.datastore.preferences.core.Preferences.Key<Boolean>
    ) {
        sw.setOnCheckedChangeListener { _, isChecked ->
            if (suppressListeners) return@setOnCheckedChangeListener
            lifecycleScope.launch {
                repository.updateBooleanSetting(key, isChecked)
            }
        }
    }
}
