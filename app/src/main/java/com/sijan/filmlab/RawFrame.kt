package com.sijan.filmlab

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.media.Image
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow

/**
 * Untouched Bayer data plus the metadata needed to interpret it.
 * Nothing from Google's image pipeline is applied: no HDR+, no tone map,
 * no denoise, no sharpening. Only the sensor's calibration (black/white
 * level, lens-shading gains) and the white-balance / colour matrix numbers.
 */
class RawFrame(
    val width: Int,
    val height: Int,
    val data: ByteBuffer,          // 16-bit little-endian samples
    val rowStride: Int,            // bytes
    val cfaShiftX: Int,
    val cfaShiftY: Int,
    val black: FloatArray,         // by 2x2 position, row-major
    val white: Float,
    val gains: FloatArray,         // [R, Geven, Godd, B]
    val ccm: FloatArray,           // row-major 3x3, camera RGB -> linear sRGB
    val shading: FloatArray?,      // rows*cols*4 gains [R, Geven, Godd, B]
    val shadingCols: Int,
    val shadingRows: Int,
    val rotation: Int,             // degrees to rotate the output for display
    /** Stops this shot was exposed away from auto exposure (EV compensation or manual ISO/shutter). */
    val captureEv: Float = 0f,
    /** [FilmFormat] id: the develop crops to it. */
    val format: String = FilmFormat.SENSOR.id,
    /** Stock id of the film loaded when it was shot: it develops only as that stock. Null: any. */
    val film: String? = null,
    /** Exposure time in ns, for the loaded film's reciprocity failure. 0: unknown (older negatives). */
    val exposureNs: Long = 0L,
) {
    /** The part of the frame that is developed: x, y, width, height (see [FilmFormat.crop]). */
    val crop: IntArray get() = FilmFormat.of(format).crop(width, height)

    private fun sample(x: Int, y: Int): Float {
        val raw = data.getShort(y * rowStride + x * 2).toInt() and 0xFFFF
        val b = black[(y and 1) * 2 + (x and 1)]
        return ((raw - b) / (white - b)).coerceIn(0f, 1f)
    }

    /**
     * Centre-weighted log-average meter over the format's crop, like a lab scanner's auto
     * exposure. The develop adds
     * [captureEv] to [ev] so a deliberately under/over-exposed shot stays that way.
     */
    fun meterScale(ev: Float): Float =
        (0.18 / maxOf(meterKey(), 1e-4) * 2.0.pow(ev.toDouble())).toFloat()

    /**
     * The centre-weighted log-average scene luminance of the crop, 0..1 of the sensor's range
     * (white balanced, camera RGB through the CCM): what [meterScale] scales to 0.18. The
     * camera's metering frames use it too ([CameraController]).
     */
    fun meterKey(): Double {
        val clip = minOf(gains[0], minOf(gains[1], gains[2]), gains[3])
        var sum = 0.0; var n = 0
        val (cx, cy, cw, ch) = crop
        var y = (cy + ch * 0.2).toInt() and 1.inv()
        while (y < cy + ch * 0.8 - 2) {
            var x = (cx + cw * 0.2).toInt() and 1.inv()
            while (x < cx + cw * 0.8 - 2) {
                val q = FloatArray(4)
                for (j in 0..1) for (i in 0..1) {
                    val c = ((y + j + cfaShiftY) and 1) * 2 + ((x + i + cfaShiftX) and 1)
                    q[c] = minOf(sample(x + i, y + j) * gains[c], clip)
                }
                val r = q[0]; val g = 0.5f * (q[1] + q[2]); val b = q[3]
                val lr = ccm[0] * r + ccm[1] * g + ccm[2] * b
                val lg = ccm[3] * r + ccm[4] * g + ccm[5] * b
                val lb = ccm[6] * r + ccm[7] * g + ccm[8] * b
                val lum = 0.2126 * lr + 0.7152 * lg + 0.0722 * lb
                sum += ln(maxOf(lum, 0.0) + 1e-4); n++
                x += 16
            }
            y += 16
        }
        return exp(sum / maxOf(n, 1))
    }

    /**
     * Stops [stock] loses to reciprocity failure on this shot's exposure time. Only for a shot
     * taken with that film loaded, whose meter lengthened the time to make up for it
     * (owner decision 2026-12-21); otherwise, and when the time is unknown, 0.
     */
    fun reciprocityLossEv(stock: FilmStock): Float {
        if (film != stock.id || exposureNs <= 0) return 0f
        return stock.reciprocity?.lossEv(exposureNs / 1e9)?.toFloat() ?: 0f
    }

    companion object {
        fun from(image: Image, result: CaptureResult, chars: CameraCharacteristics, rotation: Int, captureEv: Float = 0f,
                 format: String = FilmFormat.SENSOR.id, film: String? = null, exposureNs: Long = 0L,
                 copyData: Boolean = true): RawFrame {
            val plane = image.planes[0]
            val src = plane.buffer.duplicate()
            // copyData = false: the frame reads the Image's own buffer, and is only valid until
            // the Image is closed (a metering frame, measured and dropped at once).
            val data = if (copyData) ByteBuffer.allocateDirect(src.remaining()).order(ByteOrder.LITTLE_ENDIAN)
                .also { it.put(src); it.flip() } else src.order(ByteOrder.LITTLE_ENDIAN)

            val cfa = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0
            val (sx, sy) = when (cfa) {
                CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> 0 to 0
                CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> 1 to 0
                CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> 0 to 1
                CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> 1 to 1
                else -> throw IllegalStateException("Sensor is not a Bayer sensor (CFA=$cfa)")
            }

            val black = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.copyOf()
                ?: chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.let { p ->
                    floatArrayOf(
                        p.getOffsetForIndex(0, 0).toFloat(), p.getOffsetForIndex(1, 0).toFloat(),
                        p.getOffsetForIndex(0, 1).toFloat(), p.getOffsetForIndex(1, 1).toFloat()
                    )
                } ?: floatArrayOf(64f, 64f, 64f, 64f)
            val white = (result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
                ?: chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()

            val g = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
            val gains = if (g != null) floatArrayOf(g.red, g.greenEven, g.greenOdd, g.blue)
            else floatArrayOf(2f, 1f, 1f, 1.6f)

            val ccm = FloatArray(9).also { m ->
                val t = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
                for (r in 0 until 3) for (c in 0 until 3)
                    m[r * 3 + c] = t?.getElement(c, r)?.toFloat() ?: (if (r == c) 1f else 0f)
            }

            val lsm = result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
            val shading = lsm?.let { FloatArray(it.gainFactorCount).also { a -> it.copyGainFactors(a, 0) } }

            return RawFrame(
                image.width, image.height, data, plane.rowStride, sx, sy, black, white, gains, ccm,
                shading, lsm?.columnCount ?: 0, lsm?.rowCount ?: 0, rotation, captureEv, format, film, exposureNs
            )
        }
    }
}
