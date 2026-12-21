package com.sijan.filmlab

import android.content.Context
import android.hardware.camera2.CameraMetadata
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * What the shutter does: focus, white balance, ISO, shutter speed, exposure compensation and
 * flash. Immutable; the camera screen makes a new one on every change and hands it to
 * [CameraController.apply]. Persisted in SharedPreferences "camera".
 */
data class CaptureSettings(
    val focusManual: Boolean = false,
    /** Lens focus distance in diopters (0 = infinity). */
    val focusDiopters: Float = 0f,
    /** CONTROL_AWB_MODE: AUTO, or one of the camera's presets. */
    val awbMode: Int = CameraMetadata.CONTROL_AWB_MODE_AUTO,
    val isoManual: Boolean = false,
    val iso: Int = 100,
    val shutterManual: Boolean = false,
    val shutterNs: Long = 8_000_000L,
    /** Exposure compensation in 1/3 stops; used while ISO or shutter is auto. */
    val evThirds: Int = 0,
    val flash: Boolean = false,
    /** [FilmFormat] id: the frame the shot is cropped to when developed. */
    val format: String = FilmFormat.SENSOR.id,
    /**
     * Stock id of the loaded film, or null for none. A loaded film fixes the ISO at its box
     * speed (the camera screen keeps [isoManual]/[iso] in step), and its shots develop only
     * as that stock.
     */
    val film: String? = null,
    /**
     * ND filter on the loaded film, in whole stops (0 = none, up to [ND_MAX]): the film gets
     * that much less light, so the meter asks for a longer time. Only with a film loaded and
     * no flash; the sensor gets the unfiltered light at a lower ISO ([CameraController.plan]).
     */
    val ndStops: Int = 0,
) {
    val autoExposure: Boolean get() = !isoManual && !shutterManual
    val ev: Float get() = evThirds / 3f

    fun save(ctx: Context) {
        ctx.getSharedPreferences("camera", Context.MODE_PRIVATE).edit()
            .putBoolean("focusManual", focusManual).putFloat("focusDiopters", focusDiopters)
            .putInt("awbMode", awbMode)
            .putBoolean("isoManual", isoManual).putInt("iso", iso)
            .putBoolean("shutterManual", shutterManual).putLong("shutterNs", shutterNs)
            .putInt("evThirds", evThirds).putBoolean("flash", flash)
            .putString("format", format).putString("film", film).putInt("ndStops", ndStops)
            .apply()
    }

    companion object {
        fun load(ctx: Context): CaptureSettings {
            val p = ctx.getSharedPreferences("camera", Context.MODE_PRIVATE)
            val d = CaptureSettings()
            return CaptureSettings(
                p.getBoolean("focusManual", d.focusManual), p.getFloat("focusDiopters", d.focusDiopters),
                p.getInt("awbMode", d.awbMode),
                p.getBoolean("isoManual", d.isoManual), p.getInt("iso", d.iso),
                p.getBoolean("shutterManual", d.shutterManual), p.getLong("shutterNs", d.shutterNs),
                p.getInt("evThirds", d.evThirds), p.getBoolean("flash", d.flash),
                FilmFormat.of(p.getString("format", d.format)).id,
                p.getString("film", null),
                p.getInt("ndStops", d.ndStops).coerceIn(0, ND_MAX),
            )
        }

        /** The strongest ND filter, in stops (ND1000 is 10 stops). */
        const val ND_MAX = 10

        /** 1/3-stop ISO scale. */
        val ISO_STEPS = intArrayOf(25, 32, 40, 50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800,
            1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800, 16000, 20000, 25600)

        /** 1/3-stop shutter scale, in seconds. */
        val SHUTTER_STEPS = doubleArrayOf(1 / 8000.0, 1 / 6400.0, 1 / 5000.0, 1 / 4000.0, 1 / 3200.0, 1 / 2500.0,
            1 / 2000.0, 1 / 1600.0, 1 / 1250.0, 1 / 1000.0, 1 / 800.0, 1 / 640.0, 1 / 500.0, 1 / 400.0, 1 / 320.0,
            1 / 250.0, 1 / 200.0, 1 / 160.0, 1 / 125.0, 1 / 100.0, 1 / 80.0, 1 / 60.0, 1 / 50.0, 1 / 40.0, 1 / 30.0,
            1 / 25.0, 1 / 20.0, 1 / 15.0, 1 / 13.0, 1 / 10.0, 1 / 8.0, 1 / 6.0, 1 / 5.0, 1 / 4.0, 0.3, 0.4, 0.5,
            0.6, 0.8, 1.0, 1.3, 1.6, 2.0, 2.5, 3.2, 4.0, 5.0, 6.0, 8.0, 10.0, 13.0, 15.0, 20.0, 25.0, 30.0)

        val AWB_PRESETS = listOf(
            CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT to "Daylight",
            CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to "Cloudy",
            CameraMetadata.CONTROL_AWB_MODE_SHADE to "Shade",
            CameraMetadata.CONTROL_AWB_MODE_TWILIGHT to "Twilight",
            CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT to "Tungsten",
            CameraMetadata.CONTROL_AWB_MODE_WARM_FLUORESCENT to "Warm fluor.",
            CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT to "Fluorescent",
        )

        fun shutterText(ns: Long): String {
            val s = ns / 1e9
            return if (s >= 0.3) (if (s >= 1 && abs(s - s.roundToInt()) < 0.05) "${s.roundToInt()}\"" else "%.1f\"".format(s))
            else "1/${(1 / s).roundToInt()}"
        }

        fun evText(ev: Double): String = when {
            abs(ev) < 0.05 -> "±0"
            else -> "%+.1f".format(ev)
        }

        fun log2(x: Double) = ln(x) / ln(2.0)
    }
}
