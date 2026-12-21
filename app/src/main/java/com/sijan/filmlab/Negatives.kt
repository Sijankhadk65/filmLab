package com.sijan.filmlab

import android.content.Context
import android.graphics.Bitmap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Undeveloped shots, kept in app-private storage so they can be developed (again) later.
 *
 * Each negative is the exact [RawFrame] the camera produced: `<id>.raw` holds the Bayer
 * buffer byte for byte, `<id>.json` holds every calibration value (floats stored as
 * doubles, so they round-trip bit-exactly), `<id>.jpg` is a small viewfinder thumbnail and
 * `<id>.dev.jpg` a screen-sized preview of the latest develop. Developing a stored negative
 * is identical to developing straight after capture. The JSON is written last: a negative
 * without it is incomplete and is not listed. After a successful develop the `.raw` is
 * deleted ([deleteNegative]); the rest stays so the developed picture is still listed.
 *
 * Not thread-safe on its own: every call goes through [Lab.io], one thread, in order.
 */
class Negatives(ctx: Context) {
    private val dir = File(ctx.filesDir, "negatives").apply { mkdirs() }

    /** One develop of a negative. The first negatives only recorded the stock: the rest is null for them. */
    class Dev(val stock: String, val ev: Float?, val grain: Float?, val uri: String?, val at: Long?)

    /**
     * A shot in the Darkroom. [hasNegative] is false once it has been developed: the raw data
     * (and its DNG) are deleted then, and only the record, thumbnail and preview stay.
     */
    class Entry(
        val id: String, val taken: Long, val thumb: File, val preview: File,
        val developed: List<Dev>, val hasNegative: Boolean, val bytes: Long,
        val format: FilmFormat = FilmFormat.SENSOR,
        /** Stock id of the film it was shot on (develops only as that), or null. */
        val film: String? = null,
    ) {
        /** Best image to show for this negative: the latest develop, else the viewfinder thumbnail. */
        val cover: File get() = if (preview.exists()) preview else thumb
    }

    private fun raw(id: String) = File(dir, "$id.raw")
    private fun meta(id: String) = File(dir, "$id.json")
    private fun thumb(id: String) = File(dir, "$id.jpg")
    private fun preview(id: String) = File(dir, "$id.dev.jpg")

    fun count() = dir.list()?.count { it.endsWith(".json") } ?: 0

    fun list(): List<Entry> = dir.list().orEmpty()
        .filter { it.endsWith(".json") }
        .mapNotNull { get(it.removeSuffix(".json")) }
        .sortedByDescending { it.taken }

    fun get(id: String): Entry? = runCatching {
        val m = JSONObject(meta(id).readText())
        val dev = m.getJSONArray("developed")
        val devs = List(dev.length()) { i ->
            val o = dev.optJSONObject(i)
            if (o == null) Dev(dev.getString(i), null, null, null, null)
            else Dev(
                o.getString("stock"), o.optFloat("ev"), o.optFloat("grain"),
                o.optString("uri").ifEmpty { null }, o.optLong("at").takeIf { it > 0 },
            )
        }
        val r = raw(id)
        Entry(id, m.getLong("taken"), thumb(id), preview(id), devs, r.exists(), r.length(),
            FilmFormat.of(m.optString("format", FilmFormat.SENSOR.id)),
            m.optString("film").ifEmpty { null })
    }.getOrNull()

    fun save(id: String, f: RawFrame, thumbnail: Bitmap?) {
        val tmp = File(dir, "$id.raw.tmp")
        FileOutputStream(tmp).channel.use { ch ->
            val b = f.data.duplicate(); b.position(0)
            while (b.hasRemaining()) ch.write(b)
        }
        check(tmp.renameTo(raw(id))) { "could not store raw data" }
        thumbnail?.let { writeJpeg(thumb(id), it, 85) }
        val m = JSONObject().apply {
            put("taken", System.currentTimeMillis())
            put("width", f.width); put("height", f.height); put("rowStride", f.rowStride)
            put("cfaShiftX", f.cfaShiftX); put("cfaShiftY", f.cfaShiftY)
            put("black", floats(f.black)); put("white", f.white.toDouble())
            put("gains", floats(f.gains)); put("ccm", floats(f.ccm))
            if (f.shading != null) put("shading", floats(f.shading))
            put("shadingCols", f.shadingCols); put("shadingRows", f.shadingRows)
            put("rotation", f.rotation)
            put("captureEv", f.captureEv.toDouble())
            put("format", f.format)
            if (f.film != null) put("film", f.film)
            if (f.exposureNs > 0) put("exposureNs", f.exposureNs)
            put("developed", JSONArray())
        }
        writeMeta(id, m)
    }

    fun load(id: String): RawFrame {
        val m = JSONObject(meta(id).readText())
        val file = raw(id)
        check(file.exists()) { "the negative was deleted after developing" }
        val data = ByteBuffer.allocateDirect(file.length().toInt()).order(ByteOrder.LITTLE_ENDIAN)
        FileInputStream(file).channel.use { ch -> while (data.hasRemaining()) if (ch.read(data) < 0) break }
        check(!data.hasRemaining()) { "negative $id is truncated" }
        data.flip()
        return RawFrame(
            m.getInt("width"), m.getInt("height"), data, m.getInt("rowStride"),
            m.getInt("cfaShiftX"), m.getInt("cfaShiftY"),
            floats(m.getJSONArray("black")), m.getDouble("white").toFloat(),
            floats(m.getJSONArray("gains")), floats(m.getJSONArray("ccm")),
            m.optJSONArray("shading")?.let { floats(it) }, m.getInt("shadingCols"), m.getInt("shadingRows"),
            m.getInt("rotation"),
            m.optDouble("captureEv", 0.0).toFloat(),   // older negatives: auto exposure
            m.optString("format", FilmFormat.SENSOR.id),  // older negatives: the whole sensor
            m.optString("film").ifEmpty { null },          // no film loaded: any stock
            m.optLong("exposureNs", 0L),                   // older negatives: unknown, no reciprocity failure
        )
    }

    /** Records a develop of [id] and stores its [preview]. No-op if the negative was deleted. */
    fun markDeveloped(id: String, d: Dev, preview: Bitmap?) {
        if (!meta(id).exists()) return
        preview?.let { writeJpeg(preview(id), it, 90) }
        val m = JSONObject(meta(id).readText())
        m.getJSONArray("developed").put(JSONObject().apply {
            put("stock", d.stock); put("ev", d.ev?.toDouble()); put("grain", d.grain?.toDouble())
            put("uri", d.uri); put("at", d.at)
        })
        writeMeta(id, m)
    }

    /** Drops the raw data only (after developing). The entry stays, with its preview. */
    fun deleteNegative(id: String) { raw(id).delete() }

    /** Removes the shot from the Darkroom entirely. */
    fun delete(id: String) {
        meta(id).delete(); raw(id).delete(); thumb(id).delete(); preview(id).delete()
    }

    private fun writeJpeg(f: File, b: Bitmap, q: Int) {
        val tmp = File(f.path + ".tmp")
        FileOutputStream(tmp).use { b.compress(Bitmap.CompressFormat.JPEG, q, it) }
        check(tmp.renameTo(f)) { "could not store ${f.name}" }
    }

    private fun writeMeta(id: String, m: JSONObject) {
        val tmp = File(dir, "$id.json.tmp")
        tmp.writeText(m.toString())
        check(tmp.renameTo(meta(id))) { "could not store metadata" }
    }

    companion object {
        fun newId(): String = SimpleDateFormat("'FILM_'yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        private fun JSONObject.optFloat(k: String) = optDouble(k).takeIf { !it.isNaN() }?.toFloat()
        private fun floats(a: FloatArray) = JSONArray().also { j -> a.forEach { j.put(it.toDouble()) } }
        private fun floats(j: JSONArray) = FloatArray(j.length()) { j.getDouble(it).toFloat() }
    }
}
