package com.example.ui

import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.ai.AiEnhancer
import com.example.ai.DeviceCapabilityProfiler
import com.example.ai.MoonModeHandler
import com.example.databinding.ActivityGalleryBinding
import com.example.processing.ComputationalPipeline
import com.example.storage.CameraMode
import com.example.storage.CameraRepository
import com.example.storage.MediaStoreSaver
import com.example.storage.Photo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Displays all photos & videos captured by Project Cam from Room + MediaStore URIs,
 * plus allows zero-permission Android Photo Picker selection to AI-Enhance any existing photo.
 */
class GalleryActivity : AppCompatActivity() {

    private lateinit var binding: ActivityGalleryBinding
    private lateinit var repository: CameraRepository
    private var selectedPhoto: Photo? = null

    private val photoPickerLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) enhancePickedPhoto(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityGalleryBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootGalleryLayout) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(top = sys.top, bottom = sys.bottom)
            insets
        }

        repository = CameraRepository(this)
        val adapter = GalleryAdapter { photo -> showDetail(photo) }
        binding.rvGallery.layoutManager = GridLayoutManager(this, 3)
        binding.rvGallery.adapter = adapter

        binding.btnGalleryBack.setOnClickListener { finish() }
        binding.btnPickPhotoEnhance.setOnClickListener {
            photoPickerLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }
        binding.btnDeletePhoto.setOnClickListener {
            val target = selectedPhoto ?: return@setOnClickListener
            lifecycleScope.launch {
                runCatching { contentResolver.delete(Uri.parse(target.uriString), null, null) }
                repository.deletePhotoRecord(target.id)
                binding.detailPanel.visibility = View.GONE
                selectedPhoto = null
                Toast.makeText(this@GalleryActivity, "Foto dihapus", Toast.LENGTH_SHORT).show()
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                repository.allPhotos.collect { list ->
                    adapter.submitList(list)
                    binding.tvGalleryEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                    if (selectedPhoto == null && list.isNotEmpty()) {
                        showDetail(list.first())
                    }
                }
            }
        }
    }

    private fun showDetail(photo: Photo) {
        selectedPhoto = photo
        binding.detailPanel.visibility = View.VISIBLE
        binding.tvDetailMeta.text = buildString {
            append("${photo.displayName}\n")
            append("Mode: ${photo.modeUsed} • ${photo.width}x${photo.height} • Zoom ${photo.zoomRatio}x\n")
            append("Stack: ${photo.framesStacked}f • Upscale: ${photo.upscaleFactor}x • ${photo.processingTimeMs}ms\n")
            if (photo.notes.isNotBlank()) append(photo.notes)
        }

        if (photo.isVideo) {
            binding.ivDetailPreview.setImageResource(R.drawable.ic_gallery_placeholder)
        } else {
            lifecycleScope.launch(Dispatchers.IO) {
                val bmp = runCatching {
                    contentResolver.openInputStream(Uri.parse(photo.uriString))?.use { stream ->
                        val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                        BitmapFactory.decodeStream(stream, null, opts)
                    }
                }.getOrNull()
                withContext(Dispatchers.Main) {
                    if (bmp != null) {
                        binding.ivDetailPreview.setImageBitmap(bmp)
                    } else {
                        binding.ivDetailPreview.setImageResource(R.drawable.ic_gallery_placeholder)
                    }
                }
            }
        }
    }

    private fun enhancePickedPhoto(uri: Uri) {
        Toast.makeText(this, "Memproses AI Enhance offline...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val capability = DeviceCapabilityProfiler.profile(this@GalleryActivity)
            val enhancer = AiEnhancer(this@GalleryActivity).apply { initialize(capability) }
            val pipeline = ComputationalPipeline(enhancer, MoonModeHandler())

            try {
                val src = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)?.use { stream ->
                        val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                        BitmapFactory.decodeStream(stream, null, opts)
                    }
                } ?: error("Gagal membaca gambar")

                val (enhanced, aiResult) = pipeline.enhanceExistingBitmap(src, capability)
                src.recycle()

                val saved = MediaStoreSaver.saveJpegBitmap(
                    context = this@GalleryActivity,
                    bitmap = enhanced,
                    prefix = "PCAM_ENHANCED",
                    aiDescription = aiResult.summary
                )
                val w = enhanced.width
                val h = enhanced.height
                enhanced.recycle()

                saved.onSuccess { (outUri, name) ->
                    val photo = Photo(
                        uriString = outUri.toString(),
                        displayName = name,
                        modeUsed = CameraMode.AUTO.name,
                        width = w,
                        height = h,
                        aiEnhanced = true,
                        framesStacked = 1,
                        upscaleFactor = aiResult.upscaleFactorApplied,
                        processingTimeMs = aiResult.processingTimeMs,
                        notes = "Enhanced from Photo Picker • ${aiResult.summary}"
                    )
                    val id = repository.savePhotoRecord(photo)
                    showDetail(photo.copy(id = id))
                    Toast.makeText(this@GalleryActivity, "Foto di-enhance & disimpan!", Toast.LENGTH_SHORT).show()
                }
            } catch (t: Throwable) {
                Toast.makeText(this@GalleryActivity, "Gagal enhance: ${t.message}", Toast.LENGTH_LONG).show()
            } finally {
                enhancer.close()
            }
        }
    }

    private class GalleryAdapter(
        private val onClick: (Photo) -> Unit
    ) : ListAdapter<Photo, GalleryAdapter.PhotoViewHolder>(DIFF) {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PhotoViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_gallery_photo, parent, false)
            return PhotoViewHolder(view)
        }

        override fun onBindViewHolder(holder: PhotoViewHolder, position: Int) {
            holder.bind(getItem(position), onClick)
        }

        class PhotoViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            private val ivThumb: ImageView = itemView.findViewById(R.id.ivThumb)
            private val tvBadgeMode: TextView = itemView.findViewById(R.id.tvBadgeMode)

            fun bind(photo: Photo, onClick: (Photo) -> Unit) {
                tvBadgeMode.text = if (photo.isVideo) "${photo.modeUsed} MP4" else photo.modeUsed
                itemView.setOnClickListener { onClick(photo) }

                if (photo.isVideo) {
                    ivThumb.setImageResource(R.drawable.ic_gallery_placeholder)
                    return
                }
                val ctx = itemView.context
                runCatching {
                    ctx.contentResolver.openInputStream(Uri.parse(photo.uriString))?.use { stream ->
                        val opts = BitmapFactory.Options().apply { inSampleSize = 6 }
                        val bmp = BitmapFactory.decodeStream(stream, null, opts)
                        if (bmp != null) ivThumb.setImageBitmap(bmp)
                        else ivThumb.setImageResource(R.drawable.ic_gallery_placeholder)
                    }
                }.onFailure {
                    ivThumb.setImageResource(R.drawable.ic_gallery_placeholder)
                }
            }
        }

        companion object {
            private val DIFF = object : DiffUtil.ItemCallback<Photo>() {
                override fun areItemsTheSame(oldItem: Photo, newItem: Photo) = oldItem.id == newItem.id
                override fun areContentsTheSame(oldItem: Photo, newItem: Photo) = oldItem == newItem
            }
        }
    }
}
