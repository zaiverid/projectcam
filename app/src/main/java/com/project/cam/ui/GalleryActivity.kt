package com.project.cam.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.util.LruCache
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
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.project.cam.R
import com.project.cam.ai.AiEnhancer
import com.project.cam.ai.DeviceCapabilityProfiler
import com.project.cam.ai.MoonModeHandler
import com.project.cam.databinding.ActivityGalleryBinding
import com.project.cam.processing.ComputationalPipeline
import com.project.cam.storage.CameraMode
import com.project.cam.storage.CameraRepository
import com.project.cam.storage.MediaStoreSaver
import com.project.cam.storage.Photo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Displays all photos, RAW DNGs, and videos captured by Project Cam with async LRU-cached
 * thumbnail loading, Share sheet integration, and zero-permission Photo Picker AI Enhance.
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
        val adapter = GalleryAdapter(lifecycleScope) { photo -> showDetail(photo) }
        binding.rvGallery.layoutManager = GridLayoutManager(this, 3)
        binding.rvGallery.adapter = adapter

        binding.btnGalleryBack.setOnClickListener { finish() }
        binding.btnPickPhotoEnhance.setOnClickListener {
            photoPickerLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }

        binding.btnSharePhoto.setOnClickListener {
            val target = selectedPhoto ?: return@setOnClickListener
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = when {
                    target.isVideo -> "video/mp4"
                    target.isRawDng -> "image/x-adobe-dng"
                    else -> "image/jpeg"
                }
                putExtra(Intent.EXTRA_STREAM, Uri.parse(target.uriString))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, "Bagikan via"))
        }

        binding.btnDeletePhoto.setOnClickListener {
            val target = selectedPhoto ?: return@setOnClickListener
            lifecycleScope.launch {
                val mediaDeleted = withContext(Dispatchers.IO) {
                    runCatching { contentResolver.delete(Uri.parse(target.uriString), null, null) > 0 }
                        .getOrDefault(false)
                }
                repository.deletePhotoRecord(target.id)
                binding.detailPanel.visibility = View.GONE
                selectedPhoto = null
                val msg = if (mediaDeleted) "Foto dihapus dari galeri" else "Entri galeri dihapus"
                Toast.makeText(this@GalleryActivity, msg, Toast.LENGTH_SHORT).show()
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

        if (photo.isVideo || photo.isRawDng) {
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
        private val scope: LifecycleCoroutineScope,
        private val onClick: (Photo) -> Unit
    ) : ListAdapter<Photo, GalleryAdapter.PhotoViewHolder>(DIFF) {

        private val thumbCache = object : LruCache<Long, Bitmap>(64) {}

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PhotoViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_gallery_photo, parent, false)
            return PhotoViewHolder(view)
        }

        override fun onBindViewHolder(holder: PhotoViewHolder, position: Int) {
            holder.bind(getItem(position), scope, thumbCache, onClick)
        }

        class PhotoViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            private val ivThumb: ImageView = itemView.findViewById(R.id.ivThumb)
            private val tvBadgeMode: TextView = itemView.findViewById(R.id.tvBadgeMode)
            private var loadJob: Job? = null

            fun bind(
                photo: Photo,
                scope: LifecycleCoroutineScope,
                cache: LruCache<Long, Bitmap>,
                onClick: (Photo) -> Unit
            ) {
                loadJob?.cancel()
                tvBadgeMode.text = when {
                    photo.isVideo -> "${photo.modeUsed} MP4"
                    photo.isRawDng -> "RAW DNG"
                    else -> photo.modeUsed
                }
                itemView.setOnClickListener { onClick(photo) }

                if (photo.isVideo || photo.isRawDng) {
                    ivThumb.setImageResource(R.drawable.ic_gallery_placeholder)
                    return
                }

                val cached = cache.get(photo.id)
                if (cached != null && !cached.isRecycled) {
                    ivThumb.setImageBitmap(cached)
                    return
                }

                ivThumb.setImageResource(R.drawable.ic_gallery_placeholder)
                ivThumb.tag = photo.id
                val ctx = itemView.context.applicationContext
                loadJob = scope.launch(Dispatchers.IO) {
                    val bmp = runCatching {
                        ctx.contentResolver.openInputStream(Uri.parse(photo.uriString))?.use { stream ->
                            val opts = BitmapFactory.Options().apply { inSampleSize = 6 }
                            BitmapFactory.decodeStream(stream, null, opts)
                        }
                    }.getOrNull()
                    if (bmp != null) {
                        cache.put(photo.id, bmp)
                    }
                    withContext(Dispatchers.Main) {
                        if (ivThumb.tag == photo.id && bmp != null) {
                            ivThumb.setImageBitmap(bmp)
                        }
                    }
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
