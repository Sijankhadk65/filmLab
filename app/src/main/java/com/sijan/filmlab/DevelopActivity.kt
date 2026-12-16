package com.sijan.filmlab

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * One negative: the latest develop (or the viewfinder thumbnail) large, plus stock / EV /
 * grain and Develop. The job itself runs in [Lab], so leaving this screen doesn't stop it.
 */
class DevelopActivity : AppCompatActivity(), Lab.Listener {
    companion object {
        private const val EXTRA_ID = "id"
        private const val PREFS = "develop"
        fun intent(ctx: Context, id: String) = Intent(ctx, DevelopActivity::class.java).putExtra(EXTRA_ID, id)
    }

    private lateinit var id: String
    private var entry: Negatives.Entry? = null
    private lateinit var title: TextView
    private lateinit var preview: ImageView
    private lateinit var stockSpinner: Spinner
    private lateinit var evBar: SeekBar
    private lateinit var grainBar: SeekBar
    private lateinit var evLabel: TextView
    private lateinit var grainLabel: TextView
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView
    private lateinit var developBtn: Button

    private val ev get() = (evBar.progress - 9) / 3f
    private val grain get() = 0.5f + grainBar.progress * 0.1f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Lab.init(this)
        id = intent.getStringExtra(EXTRA_ID) ?: return finish()
        setContentView(R.layout.activity_develop)
        title = findViewById(R.id.title); preview = findViewById(R.id.preview)
        stockSpinner = findViewById(R.id.stock)
        evBar = findViewById(R.id.ev); grainBar = findViewById(R.id.grain)
        evLabel = findViewById(R.id.evLabel); grainLabel = findViewById(R.id.grainLabel)
        progress = findViewById(R.id.progress); status = findViewById(R.id.status)
        developBtn = findViewById(R.id.develop)

        stockSpinner.adapter = ArrayAdapter(this, R.layout.spinner_item, Lab.stocks.map { it.name }).also {
            it.setDropDownViewResource(R.layout.spinner_item)
        }
        // Start from the last settings used, on any negative.
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        Lab.stocks.indexOfFirst { it.id == prefs.getString("stock", null) }.takeIf { it >= 0 }?.let { stockSpinner.setSelection(it) }
        evBar.progress = prefs.getInt("ev", 9); grainBar.progress = prefs.getInt("grain", 5)
        val labels = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) = updateLabels()
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        }
        evBar.setOnSeekBarChangeListener(labels); grainBar.setOnSeekBarChangeListener(labels)
        updateLabels()

        developBtn.setOnClickListener { develop() }
        preview.setOnClickListener { openFullSize() }
        title.text = "Negative"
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

    private fun updateLabels() {
        evLabel.text = "Exposure  %+.1f EV".format(ev)
        grainLabel.text = "Grain size  %.1f×".format(grain)
    }

    private fun reload(keepStatus: Boolean = false) {
        Lab.fromIo({ n -> n.get(id)?.let { e -> e to BitmapFactory.decodeFile(e.cover.path) } }) { r ->
            if (isDestroyed) return@fromIo
            if (r == null) {
                // Not on disk: only developable while it's still the in-memory last shot.
                entry = null
                title.text = "Negative not stored"
                if (Lab.cached?.first != id) { status.text = "This picture no longer exists."; setDevelopable(false) }
                return@fromIo
            }
            val (e, bmp) = r
            entry = e
            title.text = Lab.dateText(e.taken)
            preview.setImageBitmap(bmp)
            // After a develop the negative is deleted: then this screen just shows the picture.
            setDevelopable(e.hasNegative || Lab.cached?.first == id || Lab.job?.id == id)
            if (Lab.job == null && !keepStatus) status.text = describe(e)
        }
    }

    private fun describe(e: Negatives.Entry): String {
        val last = e.developed.lastOrNull() ?: return "Not developed yet. Pick a stock, EV and grain, then press Develop."
        val name = Lab.stock(last.stock)?.name ?: last.stock
        val how = if (last.ev != null && last.grain != null) " at %+.1f EV, grain %.1f×".format(last.ev, last.grain) else ""
        val more = if (e.developed.size > 1) " · developed ${e.developed.size} times" else ""
        if (!e.hasNegative) return "Developed with $name$how$more. Its negative and DNG were deleted after developing. Tap the photo to open it full size."
        return "Showing $name$how$more. Tap the photo to open it full size."
    }

    private fun develop() {
        val stock = Lab.stocks[stockSpinner.selectedItemPosition]
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putString("stock", stock.id).putInt("ev", evBar.progress).putInt("grain", grainBar.progress).apply()
        if (!Lab.develop(id, stock, ev, grain)) status.text = "The darkroom is busy with another negative. Wait for it to finish."
    }

    private var developable = true

    /** Shows or hides the develop controls. Hidden once the negative is gone. */
    private fun setDevelopable(on: Boolean) {
        developable = on
        val vis = if (on) View.VISIBLE else View.GONE
        listOf(stockSpinner, evLabel, evBar, grainLabel, grainBar, developBtn).forEach { it.visibility = vis }
        developBtn.isEnabled = on && Lab.job == null
    }

    private fun showJob(job: Lab.Job?) {
        val busy = job != null
        developBtn.isEnabled = developable && !busy
        progress.visibility = if (job?.id == id) View.VISIBLE else View.INVISIBLE
        when {
            job == null -> {}
            job.id == id -> { status.text = "${job.stock.name}: ${job.message}"; progress.progress = (job.progress * 1000).toInt() }
            else -> status.text = "The darkroom is busy developing another negative (${(job.progress * 100).toInt()}%)."
        }
    }

    override fun onProgress(job: Lab.Job) = showJob(job)

    override fun onFinished(id: String, error: String?, summary: String?) {
        showJob(null)
        if (id != this.id) { entry?.let { status.text = describe(it) }; return }
        status.text = error ?: summary
        reload(keepStatus = true)
    }

    private fun openFullSize() {
        val uri = entry?.developed?.lastOrNull()?.uri ?: return
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(uri), "image/jpeg")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: ActivityNotFoundException) {
            status.text = "No app to open the photo with."
        }
    }
}
