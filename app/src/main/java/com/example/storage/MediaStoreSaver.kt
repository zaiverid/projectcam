package com.example.storage

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.location.Location
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persists captured JPEG photos, DNG RAW files, and MP4 videos to the standard Android MediaStore
 * so photos appear natively in the system Gallery without requiring broad READ_MEDIA_IMAGES permissions.
 */
object MediaStoreSaver {

    private const val ALBUM_FOLDER = "ProjectCam"

    suspend fun saveJpegBitmap(
        context: Context,
        bitmap: Bitmap,
        prefix: String = "PCAM",
        quality: Int = 95,
        location: Location? = null,
        aiDescription: String = ""
    ): Result<Pair<Uri, String>> = withContext(Dispatchers.IO) {
        runCatching {
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
            val displayName = "${prefix}_${timestamp}.jpg"

            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(
                        MediaStore.Images.Media.RELATIVE_PATH,
                        "${Environment.DIRECTORY_PICTURES}/$ALBUM_FOLDER"
                    )
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }

            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("Gagal membuat entri MediaStore untuk $displayName")

            try {
                // Compress to byte array first so we can write EXIF cleanly into a temp file or stream
                val jpegBytes = ByteArrayOutputStream().use { baos ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, quality, baos)
                    baos.toByteArray()
                }

                resolver.openOutputStream(uri)?.use { out ->
                    out.write(jpegBytes)
                    out.flush()
                } ?: error("OutputStream null untuk $uri")

                // Write EXIF metadata (UserComment + optional coarse Location)
                resolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                    val exif = ExifInterface(pfd.fileDescriptor)
                    exif.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
                    exif.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
                    exif.setAttribute(ExifInterface.TAG_SOFTWARE, "Project Cam 1.0 Beta")
                    if (aiDescription.isNotBlank()) {
                        exif.setAttribute(ExifInterface.TAG_USER_COMMENT, aiDescription)
                    }
                    if (location != null) {
                        exif.setLatLong(location.latitude, location.longitude)
                    }
                    exif.saveAttributes()
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    values.clear()
                    values.put(MediaStore.Images.Media.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                }
            } catch (t: Throwable) {
                resolver.delete(uri, null, null)
                throw t
            }

            uri to displayName
        }
    }

    suspend fun saveFileToMediaStoreVideo(
        context: Context,
        tempMp4File: File,
        prefix: String = "PCAM_TL"
    ): Result<Pair<Uri, String>> = withContext(Dispatchers.IO) {
        runCatching {
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val displayName = "${prefix}_${timestamp}.mp4"
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(
                        MediaStore.Video.Media.RELATIVE_PATH,
                        "${Environment.DIRECTORY_MOVIES}/$ALBUM_FOLDER"
                    )
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("Gagal membuat entri MediaStore Video")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    tempMp4File.inputStream().use { input -> input.copyTo(out) }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    values.clear()
                    values.put(MediaStore.Video.Media.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                }
            } catch (t: Throwable) {
                resolver.delete(uri, null, null)
                throw t
            } finally {
                tempMp4File.delete()
            }
            uri to displayName
        }
    }
}
