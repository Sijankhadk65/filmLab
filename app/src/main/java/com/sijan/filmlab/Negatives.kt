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
 * doubles, so they round-trip bit-exactly), `<id>.jpg` is a small viewfinder thumbnail.
 * Developing a stored negative is therefore identical to developing straight after capture.
 * The JSON is written last: a negative without it is incomplete and is not listed.
 *
 * Not thread-safe on its own: MainActivity calls every write from one IO thread.
 */
class Negatives(ctx: Context) {
    private val dir = File(ctx.filesDir, "negatives").apply { mkdirs() }

    class Entry(val id: String, val taken: Long, val thumb: File, val developed: List<String>, val bytes: Long)

    private fun raw(id: String) = File(dir, "$id.raw")
    private fun meta(id: String) = File(dir, "$id.json")
    private fun thumb(id: String) = File(dir, "$id.jpg")

    fun count() = dir.list()?.count { it.endsWith(".json") } ?: 0

    fun list(): List<Entry> = dir.listFiles { f -> f.name.endsWith(".json") }.orEmpty().mapNotNull { f ->
        val id = f.name.removeSuffix(".json")
        runCatching {
            val m = JSONObject(f.readText())
            val dev = m.getJSONArray("developed")
            Entry(id, m.getLong("taken"), thumb(id), List(dev.length()) { dev.getString(it) }, raw(id).length())
        }.getOrNull()?.takeIf { raw(id).exists() }
    }.sortedByDescending { it.taken }

    fun save(id: String, f: RawFrame, thumbnail: Bitmap?) {
        val tmp = File(dir, "$id.raw.tmp")
        FileOutputStream(tmp).channel.use { ch ->
            val b = f.data.duplicate(); b.position(0)
            while (b.hasRemaining()) ch.write(b)
        }
        check(tmp.renameTo(raw(id))) { "could not store raw data" }
        thumbnail?.let { t -> FileOutputStream(thumb(id)).use { t.compress(Bitmap.CompressFormat.JPEG, 85, it) } }
        val m = JSONObject().apply {
            put("taken", System.currentTimeMillis())
            put("width", f.width); put("height", f.height); put("rowStride", f.rowStride)
            put("cfaShiftX", f.cfaShiftX); put("cfaShiftY", f.cfaShiftY)
            put("black", floats(f.black)); put("white", f.white.toDouble())
            put("gains", floats(f.gains)); put("ccm", floats(f.ccm))
            if (f.shading != null) put("shading", floats(f.shading))
            put("shadingCols", f.shadingCols); put("shadingRows", f.shadingRows)
            put("rotation", f.rotation)
            put("developed", JSONArray())
        }
        writeMeta(id, m)
    }

    fun load(id: String): RawFrame {
        val m = JSONObject(meta(id).readText())
        val file = raw(id)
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
        )
    }

    /** Records that [id] was developed with [stockId]. No-op if the negative was deleted. */
    fun markDeveloped(id: String, stockId: String) {
        if (!meta(id).exists()) return
        val m = JSONObject(meta(id).readText())
        m.getJSONArray("developed").put(stockId)
        writeMeta(id, m)
    }

    fun delete(id: String) {
        meta(id).delete(); raw(id).delete(); thumb(id).delete()
    }

    private fun writeMeta(id: String, m: JSONObject) {
        val tmp = File(dir, "$id.json.tmp")
        tmp.writeText(m.toString())
        check(tmp.renameTo(meta(id))) { "could not store metadata" }
    }

    companion object {
        fun newId(): String = SimpleDateFormat("'FILM_'yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        private fun floats(a: FloatArray) = JSONArray().also { j -> a.forEach { j.put(it.toDouble()) } }
        private fun floats(j: JSONArray) = FloatArray(j.length()) { j.getDouble(it).toFloat() }
    }
}
