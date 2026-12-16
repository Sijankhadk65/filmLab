package com.sijan.filmlab

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

/**
 * Gallery of every shot: undeveloped negatives and developed pictures. Tap one to open it.
 * Long-press starts selecting; selected shots are deleted completely (negative, DNG, JPEGs).
 */
class DarkroomActivity : AppCompatActivity(), Lab.Listener {
    private lateinit var grid: GridView
    private lateinit var subtitle: TextView
    private lateinit var empty: TextView
    private lateinit var jobBanner: LinearLayout
    private lateinit var jobText: TextView
    private lateinit var jobProgress: ProgressBar
    private lateinit var selectionBar: LinearLayout
    private lateinit var selectionText: TextView

    private var entries: List<Negatives.Entry> = emptyList()
    /** Ids selected for deleting. Non-empty means selection mode. */
    private val selected = LinkedHashSet<String>()

    /** Decoded tiles, keyed by file path + modification time so a new develop replaces its tile. */
    private val tiles = object : LruCache<String, Bitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    /** Android 11+: asks the user to delete files the app no longer owns (e.g. after a reinstall). */
    private val deleteConsent = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { reload() }

    private val exitSelection = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = clearSelection()
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount() = entries.size
        override fun getItem(i: Int) = entries[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, convert: View?, parent: ViewGroup): View {
            val v = convert ?: layoutInflater.inflate(R.layout.darkroom_tile, parent, false).also { it.clipToOutline = true }
            val e = entries[i]
            val img = v.findViewById<ImageView>(R.id.image)
            val colW = grid.columnWidth.takeIf { it > 0 } ?: (parent.width / 3)
            img.layoutParams = img.layoutParams.apply { height = colW * 4 / 3 }
            img.setImageBitmap(tile(e))
            val job = Lab.job
            // A tiny caption: the film it was developed with, or an orange dot for a negative.
            val label = v.findViewById<TextView>(R.id.label)
            val developing = job?.id == e.id
            label.text = when {
                developing -> "Developing %d%%".format((job!!.progress * 100).toInt())
                e.developed.isEmpty() -> "Negative"
                else -> Lab.stockShortName(e.developed.last().stock)
            }
            label.setTextColor(if (developing) 0xFFE06A3A.toInt() else 0xFFE8DCC8.toInt())
            val dot = if (e.developed.isEmpty() && !developing) getDrawable(R.drawable.dot)?.apply {
                val d = (6 * resources.displayMetrics.density).toInt(); setBounds(0, 0, d, d)
            } else null
            label.setCompoundDrawables(dot, null, null, null)
            val on = e.id in selected
            v.findViewById<View>(R.id.selected).visibility = if (on) View.VISIBLE else View.GONE
            v.findViewById<View>(R.id.check).visibility = if (on) View.VISIBLE else View.GONE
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
        selectionBar = findViewById(R.id.selectionBar)
        selectionText = findViewById(R.id.selectionText)
        onBackPressedDispatcher.addCallback(this, exitSelection)
        findViewById<View>(R.id.back).setOnClickListener { onBackPressedDispatcher.onBackPressed() }

        grid.adapter = adapter
        grid.setOnItemClickListener { _, _, i, _ ->
            if (selected.isNotEmpty()) toggle(entries[i]) else startActivity(DevelopActivity.intent(this, entries[i].id))
        }
        grid.setOnItemLongClickListener { _, _, i, _ -> toggle(entries[i]); true }
        findViewById<Button>(R.id.selectAll).setOnClickListener {
            entries.forEach { if (it.id != Lab.job?.id) selected.add(it.id) }; selectionChanged()
        }
        findViewById<Button>(R.id.cancelSelection).setOnClickListener { clearSelection() }
        findViewById<Button>(R.id.deleteSelection).setOnClickListener { confirmDelete() }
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
            val dev = list.count { it.developed.isNotEmpty() }
            val shots = "${list.size} shot" + if (list.size == 1) "" else "s"
            subtitle.text = if (list.isEmpty()) "" else if (dev == list.size) shots else "$shots · ${list.size - dev} to develop"
            empty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            selected.retainAll(list.map { it.id }.toSet())
            selectionChanged()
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

    // ---------------------------------------------------------------- selection + delete

    private fun toggle(e: Negatives.Entry) {
        if (Lab.job?.id == e.id) { jobBanner.visibility = View.VISIBLE; jobText.text = "That picture is developing. Delete it when it's done."; return }
        if (!selected.remove(e.id)) selected.add(e.id)
        selectionChanged()
    }

    private fun clearSelection() { selected.clear(); selectionChanged() }

    private fun selectionChanged() {
        val on = selected.isNotEmpty()
        selectionBar.visibility = if (on) View.VISIBLE else View.GONE
        selectionText.text = "${selected.size} selected"
        exitSelection.isEnabled = on
        adapter.notifyDataSetChanged()
    }

    private fun confirmDelete() {
        val ids = selected.toList()
        if (ids.isEmpty()) return
        val n = ids.size
        AlertDialog.Builder(this)
            .setTitle("Delete $n picture${if (n == 1) "" else "s"}?")
            .setMessage("This deletes everything for ${if (n == 1) "it" else "them"}: the negative, the DNG and every developed JPEG in Pictures/FilmLab. It can't be undone.")
            .setPositiveButton("Delete") { _, _ ->
                clearSelection()
                Lab.deleteShots(ids) { stuck -> askToDelete(stuck); reload() }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Files Android wouldn't let the app delete on its own: ask the user (Android 11+). */
    private fun askToDelete(stuck: List<Uri>) {
        if (stuck.isEmpty() || isDestroyed) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val req = MediaStore.createDeleteRequest(contentResolver, stuck)
            deleteConsent.launch(IntentSenderRequest.Builder(req.intentSender).build())
        } else {
            jobBanner.visibility = View.VISIBLE; jobProgress.progress = 0
            jobText.text = "${stuck.size} file(s) in Pictures/FilmLab belong to an earlier install and must be deleted in your gallery app."
        }
    }

    // ---------------------------------------------------------------- develop progress

    private fun showJob(job: Lab.Job?) {
        if (job == null) { jobBanner.visibility = View.GONE; return }
        jobBanner.visibility = View.VISIBLE
        jobText.text = "${Lab.shortName(job.stock.name)} · ${job.message}"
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
}
