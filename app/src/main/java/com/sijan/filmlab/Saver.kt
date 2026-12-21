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
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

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

    /**
     * The untouched sensor data, as a standard DNG (opens in Lightroom, darktable, Snapseed…).
     * Its colour profile is the shot's own colour transform ([shotProfile]), the one the
     * develop uses, not the camera's static calibration.
     */
    fun saveDng(ctx: Context, chars: CameraCharacteristics, result: CaptureResult, image: Image, rotation: Int, name: String): Uri {
        val bytes = ByteArrayOutputStream(image.width * image.height * 2 + (1 shl 20))
        DngCreator(chars, result).use { dng ->
            dng.setOrientation(exifOrientation(rotation))
            dng.writeImage(bytes, image)
        }
        val dng = bytes.toByteArray()
        shotProfile(dng, result)
        val uri = insert(ctx, "$name.dng", "image/x-adobe-dng")
        ctx.contentResolver.openOutputStream(uri)!!.use { it.write(dng) }
        publish(ctx, uri)
        return uri
    }

    /**
     * Writes the shot's colour transform (COLOR_CORRECTION_TRANSFORM: white-balanced camera RGB
     * to linear sRGB, what the develop's CCM is) into the DNG's colour profile, in place.
     * DngCreator writes the camera's static calibration, and the Pixel's is a placeholder:
     * ColorMatrix2 and the ForwardMatrices are plain sRGB/XYZ conversions, so raw readers
     * (LibRaw, and so desktop/filmsim.py) took camera RGB as sRGB and rendered flat colour.
     * Both illuminants get the same matrices: ForwardMatrix = Bradford(D65->D50) x sRGB->XYZ x
     * CCM; ColorMatrix = diag(neutral) x (sRGB->XYZ x CCM)^-1, scaled so D65 white peaks at 1;
     * CameraCalibration = identity. A result without a transform, or with the identity (the
     * S26 Ultra's RAW stills), leaves the DNG as written.
     */
    private fun shotProfile(dng: ByteArray, result: CaptureResult) {
        val t = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM) ?: return
        val g = result.get(CaptureResult.COLOR_CORRECTION_GAINS) ?: return
        val ccm = Array(3) { r -> DoubleArray(3) { c -> t.getElement(c, r).toDouble() } }
        if ((0 until 3).all { r -> (0 until 3).all { c -> kotlin.math.abs(ccm[r][c] - if (r == c) 1.0 else 0.0) < 1e-4 } }) return
        val s2x = arrayOf(doubleArrayOf(0.4124564, 0.3575761, 0.1804375), doubleArrayOf(0.2126729, 0.7151522, 0.0721750),
            doubleArrayOf(0.0193339, 0.1191920, 0.9503041))
        val d65d50 = arrayOf(doubleArrayOf(1.0478112, 0.0228866, -0.0501270), doubleArrayOf(0.0295424, 0.9904844, -0.0170491),
            doubleArrayOf(-0.0092345, 0.0150436, 0.7521316))
        val cam2xyz = mul(s2x, ccm)
        val fm = mul(d65d50, cam2xyz)
        val inv = inv3(cam2xyz) ?: return
        val neutral = doubleArrayOf(g.greenEven / g.red.toDouble(), 1.0, g.greenEven / g.blue.toDouble())
        val cm = Array(3) { r -> DoubleArray(3) { c -> neutral[r] * inv[r][c] } }
        val white = DoubleArray(3) { r -> (0 until 3).sumOf { c -> cm[r][c] * s2x[c].sum() } }
        val peak = white.max()
        if (peak <= 0) return
        for (row in cm) for (c in 0 until 3) row[c] /= peak
        val id = Array(3) { r -> DoubleArray(3) { c -> if (r == c) 1.0 else 0.0 } }
        patchMatrices(dng, mapOf(0xC621 to cm, 0xC622 to cm, 0xC714 to fm, 0xC715 to fm, 0xC623 to id, 0xC624 to id))
    }

    /** Overwrites 3x3 SRATIONAL tags of IFD 0 with [m] (denominator 10000); others are skipped. */
    private fun patchMatrices(dng: ByteArray, m: Map<Int, Array<DoubleArray>>) {
        val b = ByteBuffer.wrap(dng).order(if (dng[0] == 'I'.code.toByte()) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
        val ifd = b.getInt(4)
        val n = b.getShort(ifd).toInt() and 0xFFFF
        for (i in 0 until n) {
            val e = ifd + 2 + 12 * i
            val tag = b.getShort(e).toInt() and 0xFFFF
            val v = m[tag] ?: continue
            if (b.getShort(e + 2).toInt() != 10 || b.getInt(e + 4) != 9) continue   // SRATIONAL[9]
            val off = b.getInt(e + 8)
            for (k in 0 until 9) {
                b.putInt(off + 8 * k, Math.round(v[k / 3][k % 3] * 10000).toInt())
                b.putInt(off + 8 * k + 4, 10000)
            }
        }
    }

    private fun mul(a: Array<DoubleArray>, b: Array<DoubleArray>) =
        Array(3) { r -> DoubleArray(3) { c -> (0 until 3).sumOf { k -> a[r][k] * b[k][c] } } }

    private fun inv3(m: Array<DoubleArray>): Array<DoubleArray>? {
        val (a, b, c) = m[0].let { Triple(it[0], it[1], it[2]) }
        val (d, e, f) = m[1].let { Triple(it[0], it[1], it[2]) }
        val (g, h, i) = m[2].let { Triple(it[0], it[1], it[2]) }
        val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
        if (kotlin.math.abs(det) < 1e-12) return null
        return arrayOf(
            doubleArrayOf((e * i - f * h) / det, (c * h - b * i) / det, (b * f - c * e) / det),
            doubleArrayOf((f * g - d * i) / det, (a * i - c * g) / det, (c * d - a * f) / det),
            doubleArrayOf((d * h - e * g) / det, (b * g - a * h) / det, (a * e - b * d) / det))
    }

    fun saveJpeg(ctx: Context, bmp: Bitmap, name: String): Uri {
        val uri = insert(ctx, "$name.jpg", "image/jpeg")
        ctx.contentResolver.openOutputStream(uri)!!.use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        publish(ctx, uri)
        return uri
    }
}
