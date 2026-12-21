package com.sijan.filmlab

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * One film stock, loaded from assets/stocks.json (same file the desktop tool uses).
 * A stock with a "spectral" asset uses measured data ([Spectral]) for exposure, curves and
 * print; the parametric fields below (sens, neg_*, fog, print_*, tint, saturation) are then
 * not read and may be left out of its JSON entry.
 */
class FilmStock(o: JSONObject, val spectral: Spectral? = null) {
    val id: String = o.getString("id")
    val name: String = o.getString("name")
    /** Box speed: what the camera meters for when this film is loaded. Not part of the model. 0 = unknown. */
    val iso: Int = o.optInt("iso", 0)
    val bw: Boolean = o.getString("type") == "bw"
    val layers: Int = if (bw) 1 else 3
    /** Long-exposure reciprocity failure, or null for none ("reciprocity" in stocks.json). */
    val reciprocity: Reciprocity? = o.optJSONObject("reciprocity")?.let {
        Reciprocity(it.getDouble("tc_s"), it.getDouble("p"))
    }

    init { require(spectral == null || !bw) { "$id: spectral stocks are colour only" } }

    private fun <T> parametric(placeholder: T, read: () -> T): T = if (spectral == null) read() else placeholder

    /** Row-major 3x3: layer exposure = sens * linear sRGB. */
    val sens: FloatArray = spectral?.exposure ?: FloatArray(9).also { m ->
        val a = o.getJSONArray("sens")
        for (r in 0 until 3) for (c in 0 until 3) m[r * 3 + c] = a.getJSONArray(r).getDouble(c).toFloat()
    }
    val negDmax = parametric(FloatArray(3)) { vec3(o.getJSONArray("neg_dmax")) }
    val negGamma = parametric(FloatArray(3)) { vec3(o.getJSONArray("neg_gamma")) }
    val fog = parametric(0f) { o.getDouble("fog").toFloat() }
    val rmsGranularity = o.getDouble("rms_granularity").toFloat()
    val layerGrain = vec3(o.getJSONArray("layer_grain"))
    val grainSpread = o.getDouble("grain_spread").toFloat()
    val opticsUm = o.getDouble("optics_um").toFloat()
    val printDmax = parametric(0f) { o.getDouble("print_dmax").toFloat() }
    val printGamma = parametric(0f) { o.getDouble("print_gamma").toFloat() }
    val tint = parametric(FloatArray(3)) { vec3(o.getJSONArray("tint")) }
    val saturation = parametric(1f) { o.getDouble("saturation").toFloat() }
    private val hal = o.getJSONObject("halation")
    val halStrength = hal.getDouble("strength").toFloat()
    val halRadiusUm = hal.getDouble("radius_um").toFloat()
    val halThreshold = hal.getDouble("threshold").toFloat()
    val halTint = vec3(hal.getJSONArray("tint"))

    val negSlope: FloatArray get() = FloatArray(3) { 4f * negGamma[it] / negDmax[it] }

    /**
     * Mean grain radius (um) that reproduces the stock's published RMS granularity.
     * Boolean model: sigma_D = log10(e) * sqrt(D ln10 E[a^2] / (E[a] A)), D = 1, A = 48 um aperture.
     */
    fun grainMuUm(): Double {
        val s2 = ln(1.0 + grainSpread * grainSpread)
        val a = PI * 24.0 * 24.0
        val k = 0.4342945 * sqrt(LN10 * PI * exp(5 * s2) / a)
        return rmsGranularity / 1000.0 / k
    }

    class GrainParams(val mlog: FloatArray, val slog: FloatArray, val rmax: FloatArray, val lamScale: FloatArray)

    fun grainParams(umPerPx: Double, grainScale: Float): GrainParams {
        val mlog = FloatArray(3); val slog = FloatArray(3); val rmax = FloatArray(3); val lam = FloatArray(3)
        val s2 = ln(1.0 + grainSpread * grainSpread)
        for (l in 0 until 3) {
            val mu = grainMuUm() * layerGrain[l] * grainScale / umPerPx
            slog[l] = sqrt(s2).toFloat()
            mlog[l] = (ln(mu) - 0.5 * s2).toFloat()
            rmax[l] = exp(mlog[l] + 3.0 * slog[l]).toFloat()
            lam[l] = (LN10 / (PI * mu * mu * (1.0 + grainSpread * grainSpread))).toFloat()
        }
        return GrainParams(mlog, slog, rmax, lam)
    }

    class PrintFit(val slope: Float, val c: FloatArray, val black: FloatArray, val white: FloatArray)

    /** Colour-timing: per layer, find the paper offset that prints 18% grey as 18% grey x tint. */
    fun printFit(): PrintFit {
        val ps = 4.0 * printGamma / printDmax
        val c = FloatArray(3); val blk = FloatArray(3); val wht = FloatArray(3)
        for (l in 0 until 3) {
            val dmax = negDmax[l].toDouble()
            val slope = 4.0 * negGamma[l] / dmax
            val eMid = 0.18 * (sens[l * 3] + sens[l * 3 + 1] + sens[l * 3 + 2])
            val dMid = fog + dmax * logistic(slope * (log10(eMid) - LOG_MID))
            fun out(d: Double, cc: Double) = 10.0.pow(-printDmax * logistic(ps * (-d - cc)))
            val target = 0.18 * 2.0.pow(tint[l].toDouble())
            var lo = -1.5; var hi = 0.5
            repeat(80) {
                val cc = 0.5 * (lo + hi)
                val b = out(fog.toDouble(), cc); val w = out(fog + dmax, cc)
                if ((out(dMid, cc) - b) / (w - b) > target) hi = cc else lo = cc
            }
            val cc = 0.5 * (lo + hi)
            c[l] = cc.toFloat(); blk[l] = out(fog.toDouble(), cc).toFloat(); wht[l] = out(fog + dmax, cc).toFloat()
        }
        return PrintFit(ps.toFloat(), c, blk, wht)
    }

    companion object {
        const val LN10 = 2.302585092994046
        val LOG_MID = log10(0.18)
        const val FRAME_WIDTH_UM = 36000.0

        private fun vec3(a: JSONArray) = FloatArray(3) { a.getDouble(it).toFloat() }
        private fun logistic(x: Double) = 1.0 / (1.0 + exp(-x))

        fun loadAll(ctx: Context): List<FilmStock> {
            val text = ctx.assets.open("stocks.json").bufferedReader().use { it.readText() }
            val arr = JSONObject(text).getJSONArray("stocks")
            return List(arr.length()) {
                val o = arr.getJSONObject(it)
                FilmStock(o, o.optString("spectral").takeIf { p -> p.isNotEmpty() }?.let { p -> Spectral.load(ctx, p) })
            }
        }
    }
}

/**
 * Schwarzschild reciprocity failure: beyond [tcS] seconds an exposure of t seconds acts on
 * the film like tcS * (t / tcS)^p seconds at the same light (p < 1).
 */
class Reciprocity(val tcS: Double, val p: Double) {
    init { require(tcS > 0 && p > 0 && p <= 1) { "reciprocity needs tc_s > 0 and 0 < p <= 1" } }

    /** Stops of exposure the film loses at an exposure of [sec] seconds (0 up to [tcS]). */
    fun lossEv(sec: Double): Double = if (sec <= tcS) 0.0 else (1 - p) * CaptureSettings.log2(sec / tcS)

    /** The time that gives the film the exposure of [sec] seconds by the reciprocity law: the meter's correction. */
    fun corrected(sec: Double): Double = if (sec <= tcS) sec else tcS * (sec / tcS).pow(1 / p)
}
