package com.sijan.filmlab

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Measured film + print-paper data for a spectral stock, baked by desktop/make_spectral.py
 * from spektrafilm profiles (CC BY-SA 4.0, see assets/spectral/LICENSE-spektrafilm.txt).
 * Everything spectral is precomputed; the shaders only do per-pixel sums.
 */
class Spectral(o: JSONObject) {
    /** Row-major 3x3: layer exposure = exposure * linear sRGB, mid-grey green = 1. */
    val exposure = mat(o.getJSONArray("exposure_matrix"))
    /** Row-major 3x3, donor layer row, receiving layer column (log-exposure per unit density). */
    val dir = mat(o.getJSONArray("dir_matrix"))
    val dirDiffusionUm = o.getDouble("dir_diffusion_um").toFloat()
    val negGrid = grid(o.getJSONArray("log_exposure"))
    val paperGrid = grid(o.getJSONArray("paper_log_exposure"))
    private val negCurves = o.getJSONArray("neg_curves")
    private val negCurves0 = o.getJSONArray("neg_curves0")
    private val paperCurves = o.getJSONArray("paper_curves")
    private val spectra = o.getJSONArray("spectra")
    val samples: Int = spectra.length()
    /** Reversal (slide) film: couplers act on silver = dmax - density, and it is viewed directly (no paper). */
    val positive: Boolean = o.optBoolean("positive", false)
    /** Max density per layer of the measured curves. */
    val dmax: FloatArray = FloatArray(3) { c -> (0 until negCurves.length()).maxOf { negCurves.getJSONArray(it).getDouble(c) }.toFloat() }

    /** Curve texture rows: 0 measured negative, 1 negative before DIR couplers, 2 paper. RGBA32F. */
    val curveWidth: Int = negCurves.length()

    init {
        require(negCurves0.length() == curveWidth && paperCurves.length() == curveWidth) { "curve tables differ in length" }
        require(negGrid[2].toInt() == curveWidth && paperGrid[2].toInt() == curveWidth) { "grid/table mismatch" }
    }

    fun curveTexture(): FloatBuffer {
        val fb = direct(curveWidth * 3 * 4)
        for (table in listOf(negCurves, negCurves0, paperCurves)) for (i in 0 until curveWidth) {
            val r = table.getJSONArray(i)
            fb.put(r.getDouble(0).toFloat()).put(r.getDouble(1).toFloat()).put(r.getDouble(2).toFloat()).put(0f)
        }
        return fb.also { it.position(0) }
    }

    /** std430 array of 4 vec4 per wavelength: neg dye+base, print weight, paper dye+base, view weight. */
    fun spectraBuffer(): ByteBuffer {
        val bb = ByteBuffer.allocateDirect(samples * 16 * 4).order(ByteOrder.nativeOrder())
        for (i in 0 until samples) {
            val r = spectra.getJSONArray(i)
            require(r.length() == 16) { "spectra row $i has ${r.length()} columns" }
            for (c in 0 until 16) bb.putFloat(r.getDouble(c).toFloat())
        }
        return bb.also { it.position(0) }
    }

    companion object {
        fun load(ctx: Context, path: String) =
            Spectral(JSONObject(ctx.assets.open(path).bufferedReader().use { it.readText() }))

        private fun mat(a: JSONArray) = FloatArray(9) { a.getJSONArray(it / 3).getDouble(it % 3).toFloat() }
        /** [first, step, count] from [first, last, count]. */
        private fun grid(a: JSONArray): FloatArray {
            val x0 = a.getDouble(0); val x1 = a.getDouble(1); val n = a.getInt(2)
            return floatArrayOf(x0.toFloat(), ((x1 - x0) / (n - 1)).toFloat(), n.toFloat())
        }
        private fun direct(floats: Int) =
            ByteBuffer.allocateDirect(floats * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    }
}
