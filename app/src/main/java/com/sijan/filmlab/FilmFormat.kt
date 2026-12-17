package com.sijan.filmlab

/**
 * A film format: the frame's real size on the film, in mm. The negative keeps the whole
 * sensor; the develop crops it to the format's aspect ratio (centred) and treats the crop as
 * that much film, so grain, halation and optics are sized for it: a 6x6 frame (56 mm) has
 * finer grain than a 35 mm one (36 mm), a half frame (24 mm) coarser.
 * Owner decision (2026-12-17): grain scales with the real film size.
 *
 * [SENSOR] is the sensor's own 4:3 frame, uncropped and treated as 36 mm wide: what every
 * shot was before formats existed, and what negatives without a format read as.
 */
class FilmFormat(
    val id: String,
    /** Short label for the dial. */
    val label: String,
    val name: String,
    /** Long and short side of the frame on the film, in mm. */
    val longMm: Double,
    val shortMm: Double,
) {
    val aspect: Double get() = longMm / shortMm
    val native: Boolean get() = id == SENSOR.id

    /** What the dial prints under the mark. */
    val readout: String get() = if (native) "Sensor · 4:3, as 36 mm wide"
        else "$name · ${mm(longMm)}×${mm(shortMm)} mm"

    private fun mm(v: Double) = if (v == Math.floor(v)) "${v.toInt()}" else "$v"

    /**
     * The crop of a [w] x [h] sensor frame, as x, y, width, height. Every value is even, so
     * the crop starts on the same colour-filter position as the frame (CFA shift unchanged).
     */
    fun crop(w: Int, h: Int): IntArray {
        if (native) return intArrayOf(0, 0, w, h)
        val landscape = w >= h
        val long = if (landscape) w else h; val short = if (landscape) h else w
        var cl = long; var cs = short
        if (long.toDouble() / short > aspect) cl = (short * aspect).toInt() else cs = (long / aspect).toInt()
        cl = cl and 1.inv(); cs = cs and 1.inv()
        val cw = if (landscape) cl else cs; val ch = if (landscape) cs else cl
        return intArrayOf(((w - cw) / 2) and 1.inv(), ((h - ch) / 2) and 1.inv(), cw, ch)
    }

    /** Film per pixel, in um, for a crop [cw] x [ch] pixels. */
    fun umPerPx(cw: Int, ch: Int): Double =
        if (native) FilmStock.FRAME_WIDTH_UM / cw else longMm * 1000.0 / maxOf(cw, ch)

    companion object {
        val SENSOR = FilmFormat("sensor", "4:3", "Sensor", 36.0, 27.0)

        val ALL = listOf(
            SENSOR,
            FilmFormat("135", "135", "35 mm", 36.0, 24.0),
            FilmFormat("half", "Half", "Half frame", 24.0, 18.0),
            FilmFormat("645", "645", "6×4.5", 56.0, 42.0),
            FilmFormat("66", "6×6", "6×6", 56.0, 56.0),
            FilmFormat("67", "6×7", "6×7", 70.0, 56.0),
            FilmFormat("69", "6×9", "6×9", 84.0, 56.0),
            FilmFormat("xpan", "XPan", "Panoramic", 65.0, 24.0),
        )

        fun of(id: String?): FilmFormat = ALL.firstOrNull { it.id == id } ?: SENSOR
    }
}
