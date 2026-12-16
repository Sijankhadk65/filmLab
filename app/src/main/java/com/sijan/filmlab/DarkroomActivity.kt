package com.sijan.filmlab

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/** Gallery of every kept negative. Tap one to develop it, long-press to delete it. */
class DarkroomActivity : AppCompatActivity(), Lab.Listener {
    private lateinit var grid: GridView
    private lateinit var subtitle: TextView
    private lateinit var empty: TextView
    private lateinit var jobBanner: LinearLayout
    private lateinit var jobText: TextView
    private lateinit var jobProgress: ProgressBar

    private var entries: List<Negatives.Entry> = emptyList()
    /** Decoded tiles, keyed by file path + modification time so a new develop replaces its tile. */
    private val tiles = object : LruCache<String, Bitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount() = entries.size
        override fun getItem(i: Int) = entries[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, convert: View?, parent: ViewGroup): View {
            val v = convert ?: layoutInflater.inflate(R.layout.darkroom_tile, parent, false)
            val e = entries[i]
            val img = v.findViewById<ImageView>(R.id.image)
            val colW = grid.columnWidth.takeIf { it > 0 } ?: (parent.width / 3)
            img.layoutParams = img.layoutParams.apply { height = colW * 4 / 3 }
            img.setImageBitmap(tile(e))
            val job = Lab.job
            v.findViewById<TextView>(R.id.label).text = when {
                job?.id == e.id -> "Developing %s… %d%%".format(job.stock.name, (job.progress * 100).toInt())
                e.developed.isEmpty() -> Lab.dateText(e.taken) + "\nNot developed"
                else -> Lab.dateText(e.taken) + "\n" + (Lab.stock(e.developed.last().stock)?.name ?: e.developed.last().stock)
            }
            return v
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Lab.init(this)
        setContentView(R.layout.activity_darkroom)
        grid = findViewById(R.id.grid)
        subtitle = findViewById(R.id.subtitle)
        empty = findViewById(R.id.empty)
        jobBanner = findViewById(R.id.jobBanner)
        jobText = findViewById(R.id.jobText)
        jobProgress = findViewById(R.id.jobProgress)

        grid.adapter = adapter
        grid.setOnItemClickListener { _, _, i, _ -> startActivity(DevelopActivity.intent(this, entries[i].id)) }
        grid.setOnItemLongClickListener { _, _, i, _ -> confirmDelete(entries[i]); true }
    }

    override fun onResume() {
        super.onResume()
        Lab.addListener(this)
        showJob(Lab.job)
        reload()
    }

    override fun onPause() {
        Lab.removeListener(this)
        super.onPause()
    }

    private fun reload() {
        Lab.fromIo({ it.list() }) { list ->
            if (isDestroyed) return@fromIo
            entries = list
            val mb = list.sumOf { it.bytes } / 1e6
            subtitle.text = "%d negative%s · %.0f MB".format(list.size, if (list.size == 1) "" else "s", mb)
            empty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            adapter.notifyDataSetChanged()
        }
    }

    private fun tile(e: Negatives.Entry): Bitmap? {
        val f = e.cover
        val key = f.path + "@" + f.lastModified()
        tiles.get(key)?.let { return it }
        // Tiles are about a third of the screen wide: the 1080 px preview decodes at 1/4.
        val opts = BitmapFactory.Options().apply { inSampleSize = if (f == e.preview) 4 else 1 }
        return BitmapFactory.decodeFile(f.path, opts)?.also { tiles.put(key, it) }
    }

    private fun showJob(job: Lab.Job?) {
        if (job == null) { jobBanner.visibility = View.GONE; return }
        jobBanner.visibility = View.VISIBLE
        jobText.text = "${job.stock.name}: ${job.message}"
        jobProgress.progress = (job.progress * 1000).toInt()
    }

    private var lastTilePercent = -1
    override fun onProgress(job: Lab.Job) {
        showJob(job)
        val pct = (job.progress * 100).toInt()
        if (pct != lastTilePercent) { lastTilePercent = pct; adapter.notifyDataSetChanged() }
    }

    override fun onFinished(id: String, error: String?, summary: String?) {
        showJob(null)
        lastTilePercent = -1
        if (error != null) { jobBanner.visibility = View.VISIBLE; jobProgress.progress = 0; jobText.text = error }
        reload()
    }

    private fun confirmDelete(e: Negatives.Entry) {
        if (Lab.job?.id == e.id) return
        AlertDialog.Builder(this)
            .setMessage("Delete the negative from ${Lab.dateText(e.taken)}? Its DNG and developed JPEGs in Pictures/FilmLab are kept.")
            .setPositiveButton("Delete") { _, _ ->
                if (Lab.cached?.first == e.id) Lab.cached = null
                Lab.fromIo({ it.delete(e.id) }) { reload() }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
