package com.sijan.filmlab

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.format.DateFormat
import java.util.Locale
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The app-wide darkroom. It owns the GPU thread, the negative store and the one develop
 * job that can run at a time. It lives as long as the process, so a develop keeps going
 * when you leave the screen that started it, and every screen shows the same job.
 *
 * Threads: [gpu] is only touched on the GPU thread (GpuFilmLab is single-threaded).
 * [negatives] is only touched on [io]. [job] and the listeners are main-thread only.
 */
object Lab {
    private lateinit var app: Context
    lateinit var negatives: Negatives; private set
    lateinit var stocks: List<FilmStock>; private set

    /** Every negative-store read and write, in order. */
    val io: ExecutorService = Executors.newSingleThreadExecutor()
    private val gpuThread = Executors.newSingleThreadExecutor()
    private var gpu: GpuFilmLab? = null
    private val main = Handler(Looper.getMainLooper())

    /** The most recently shot or developed negative, kept in memory to skip reloading it. */
    @Volatile var cached: Pair<String, RawFrame>? = null

    fun init(ctx: Context) {
        if (::app.isInitialized) return
        app = ctx.applicationContext
        negatives = Negatives(app)
        stocks = FilmStock.loadAll(app)
    }

    fun stock(id: String) = stocks.firstOrNull { it.id == id }

    /** Display name for a stock id, including stocks removed from stocks.json that old develops still record. */
    fun stockName(id: String) = stock(id)?.name ?: RETIRED_STOCKS[id] ?: id

    /**
     * Short name for dials and tiles: the film in the brackets plus its speed, e.g.
     * "Colour Neg 400 (Portra, spectral)" → "Portra 400", "Slide 50 (Velvia-style)" → "Velvia 50".
     */
    fun shortName(name: String): String {
        val m = Regex("""^(.*?)\s*\(([^,)]+)""").find(name) ?: return name
        val brand = m.groupValues[2].removeSuffix("-style").trim()
        val speed = m.groupValues[1].trim().split(" ").lastOrNull { it.any(Char::isDigit) } ?: return brand
        return "$brand $speed"
    }

    fun stockShortName(id: String) = shortName(stockName(id))

    /** Hand-tuned stocks replaced by their _spectral versions (2026-12-16). */
    private val RETIRED_STOCKS = mapOf(
        "portra160" to "Colour Neg 160 (Portra-style)",
        "portra400" to "Colour Neg 400 (Portra-style)",
        "portra800" to "Colour Neg 800 (Portra-style)",
        "gold200" to "Colour Neg 200 (Gold-style)",
        "ultramax400" to "Colour Neg 400 (UltraMax-style)",
        "ektar100" to "Colour Neg 100 (Ektar-style)",
        "cine800t" to "Cine 800T (CineStill-style)",
        "e100" to "Slide 100 (Ektachrome-style)",
    )

    /** Runs [work] on [io], then [then] with its result on the main thread. */
    fun <T> fromIo(work: (Negatives) -> T, then: (T) -> Unit) {
        io.execute { val r = work(negatives); main.post { then(r) } }
    }

    // ---------------------------------------------------------------- develop job

    class Job(val id: String, val stock: FilmStock) {
        var message = "Waiting for the darkroom…"; internal set
        var progress = 0f; internal set
    }

    interface Listener {
        fun onProgress(job: Job) {}
        /** [error] is null on success, [summary] then describes the result. */
        fun onFinished(id: String, error: String?, summary: String?) {}
    }

    var job: Job? = null; private set
    private val listeners = LinkedHashSet<Listener>()
    fun addListener(l: Listener) { listeners.add(l) }
    fun removeListener(l: Listener) { listeners.remove(l) }

    /** Starts developing [id]. Returns false if another develop is still running. Main thread. */
    fun develop(id: String, stock: FilmStock, ev: Float, grain: Float): Boolean {
        if (job != null) return false
        val j = Job(id, stock)
        job = j
        listeners.toList().forEach { it.onProgress(j) }
        gpuThread.execute {
            fun report(msg: String, p: Float) {
                main.post {
                    j.message = msg; j.progress = p
                    listeners.toList().forEach { it.onProgress(j) }
                }
            }
            try {
                val frame = cached?.takeIf { it.first == id }?.second ?: run {
                    report("Loading the negative…", 0f)
                    // Read on io so it can't race a pending save of the same negative.
                    io.submit<RawFrame> { negatives.load(id) }.get().also { cached = id to it }
                }
                val lab = gpu ?: GpuFilmLab(app).also { it.init(); gpu = it }
                val res = lab.develop(frame, stock, ev, grain, (System.nanoTime() and 0x7fffffffL).toInt(), ::report)
                val bmp = rotate(res.bitmap, frame.rotation)
                val uri = Saver.saveJpeg(app, bmp, "${id}_${stock.id}")
                val preview = scaleToWidth(bmp, 1080)
                if (preview !== bmp) bmp.recycle()
                val summary = "%s · %.1f billion grains · %.0f s · saved to Pictures/FilmLab"
                    .format(stock.name, res.grains / 1e9, res.seconds)
                io.execute {
                    val err = runCatching {
                        negatives.markDeveloped(id, Negatives.Dev(stock.id, ev, grain, uri.toString(), System.currentTimeMillis()), preview)
                    }.exceptionOrNull()
                    preview.recycle()
                    // The JPEG is saved and recorded: the source (negative + DNG) is no longer kept.
                    // If recording failed, keep the source so nothing is lost.
                    val note = if (err != null) " (not recorded: ${err.message}; source kept)" else {
                        if (cached?.first == id) cached = null
                        negatives.deleteNegative(id)
                        val stuck = runCatching { Saver.delete(app, Saver.find(app, id, dngOnly = true)) }.getOrNull()
                        if (stuck?.isEmpty() == true) "" else " (the DNG could not be deleted)"
                    }
                    main.post { finish(id, null, summary + note) }
                }
            } catch (t: Throwable) {
                val e = (t as? ExecutionException)?.cause ?: t
                main.post { finish(id, "Darkroom error: ${e.message ?: e.toString()}", null) }
            }
        }
        return true
    }

    /**
     * Removes shots from the Darkroom entirely: negative, DNG and every developed JPEG.
     * Skips the one being developed. Calls [then] on the main thread with the MediaStore
     * files the app wasn't allowed to delete by itself (to ask the user about).
     */
    fun deleteShots(ids: Collection<String>, then: (List<Uri>) -> Unit) {
        val busy = job?.id
        val todo = ids.filter { it != busy }
        if (cached?.first in todo) cached = null
        fromIo({ n ->
            todo.flatMap { id ->
                val stuck = runCatching { Saver.delete(app, Saver.find(app, id)) }.getOrDefault(emptyList())
                n.delete(id)
                stuck
            }
        }, then)
    }

    private fun finish(id: String, error: String?, summary: String?) {
        job = null
        listeners.toList().forEach { it.onFinished(id, error, summary) }
    }

    private fun rotate(b: Bitmap, deg: Int): Bitmap {
        if (deg == 0) return b
        val r = Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(deg.toFloat()) }, true)
        if (r != b) b.recycle()
        return r
    }

    private fun scaleToWidth(b: Bitmap, w: Int): Bitmap =
        if (b.width <= w) b else Bitmap.createScaledBitmap(b, w, (b.height.toLong() * w / b.width).toInt(), true)

    // ---------------------------------------------------------------- shared text

    /** Date and time to the second, in the user's locale: several shots often share a minute. */
    fun dateText(taken: Long): String =
        DateFormat.format(DateFormat.getBestDateTimePattern(Locale.getDefault(), "MMMdjmmss"), taken).toString()

    fun developedText(e: Negatives.Entry): String {
        if (e.developed.isEmpty()) return "Not developed yet"
        return "Developed: " + e.developed.map { stock(it.stock)?.name ?: it.stock }.distinct().joinToString(", ")
    }
}
