package com.sijan.filmlab

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.media.ExifInterface
import android.media.Image
import android.net.Uri
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Writes to Pictures/FilmLab via MediaStore (no storage permission needed). */
object Saver {
    private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    private fun insert(ctx: Context, name: String, mime: String): Uri {
        val v = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/FilmLab")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        return ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v)
            ?: throw IllegalStateException("MediaStore insert failed")
    }

    private fun publish(ctx: Context, uri: Uri) {
        ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
    }

    fun exifOrientation(deg: Int) = when (deg) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    /** The untouched sensor data, as a standard DNG (opens in Lightroom, darktable, Snapseed…). */
    fun saveDng(ctx: Context, chars: CameraCharacteristics, result: CaptureResult, image: Image, rotation: Int): Uri {
        val uri = insert(ctx, "FILM_${stamp()}.dng", "image/x-adobe-dng")
        DngCreator(chars, result).use { dng ->
            dng.setOrientation(exifOrientation(rotation))
            ctx.contentResolver.openOutputStream(uri)!!.use { dng.writeImage(it, image) }
        }
        publish(ctx, uri)
        return uri
    }

    fun saveJpeg(ctx: Context, bmp: Bitmap, stockId: String): Uri {
        val uri = insert(ctx, "FILM_${stamp()}_$stockId.jpg", "image/jpeg")
        ctx.contentResolver.openOutputStream(uri)!!.use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        publish(ctx, uri)
        return uri
    }
}
