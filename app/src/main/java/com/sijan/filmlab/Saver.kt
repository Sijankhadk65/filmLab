package com.sijan.filmlab

import android.content.ContentUris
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

/** Writes to Pictures/FilmLab via MediaStore (no storage permission needed). */
object Saver {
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

    /**
     * Every file in Pictures/FilmLab that belongs to shot [id]: its `<id>.dng` and all
     * `<id>_<stock>.jpg` (including MediaStore's " (1)" renames). With [dngOnly], just the DNG.
     */
    fun find(ctx: Context, id: String, dngOnly: Boolean = false): List<Uri> {
        val col = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val esc = id.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        val (sel, args) = if (dngOnly)
            "${MediaStore.Images.Media.DISPLAY_NAME} = ? AND ${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?" to
                arrayOf("$id.dng", "Pictures/FilmLab%")
        else
            "${MediaStore.Images.Media.DISPLAY_NAME} LIKE ? ESCAPE '\\' AND ${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?" to
                arrayOf("$esc%", "Pictures/FilmLab%")
        val out = ArrayList<Uri>()
        ctx.contentResolver.query(col, arrayOf(MediaStore.Images.Media._ID), sel, args, null)?.use { c ->
            while (c.moveToNext()) out.add(ContentUris.withAppendedId(col, c.getLong(0)))
        }
        return out
    }

    /**
     * Deletes [uris]. Returns the ones Android wouldn't let the app delete by itself: files it
     * no longer owns, e.g. after a reinstall. On Android 11+ those can be deleted with the
     * user's consent via [MediaStore.createDeleteRequest].
     */
    fun delete(ctx: Context, uris: List<Uri>): List<Uri> = uris.filter { uri ->
        try { ctx.contentResolver.delete(uri, null, null); false } catch (e: SecurityException) { true }
    }

    fun exifOrientation(deg: Int) = when (deg) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    /** The untouched sensor data, as a standard DNG (opens in Lightroom, darktable, Snapseed…). */
    fun saveDng(ctx: Context, chars: CameraCharacteristics, result: CaptureResult, image: Image, rotation: Int, name: String): Uri {
        val uri = insert(ctx, "$name.dng", "image/x-adobe-dng")
        DngCreator(chars, result).use { dng ->
            dng.setOrientation(exifOrientation(rotation))
            ctx.contentResolver.openOutputStream(uri)!!.use { dng.writeImage(it, image) }
        }
        publish(ctx, uri)
        return uri
    }

    fun saveJpeg(ctx: Context, bmp: Bitmap, name: String): Uri {
        val uri = insert(ctx, "$name.jpg", "image/jpeg")
        ctx.contentResolver.openOutputStream(uri)!!.use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        publish(ctx, uri)
        return uri
    }
}
