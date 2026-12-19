package com.sijan.filmlab

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * One negative: the latest develop (or the viewfinder thumbnail) large, plus stock / EV /
 * grain and Develop. The job itself runs in [Lab], so leaving this screen doesn't stop it.
 * A shot taken with a film loaded develops only as that stock: the stock dial is fixed on it.
 */
class DevelopActivity : AppCompatActivity(), Lab.Listener {
    companion object {
        private const val EXTRA_ID = "id"
        private const val PREFS = "develop"
        fun intent(ctx: Context, id: String) = Intent(ctx, DevelopActivity::class.java).putExtra(EXTRA_ID, id)
    }

    private lateinit var id: String
    private var entry: Negatives.Entry? = null
    /** The stock the shot was taken on, if a film was loaded: the only one it develops as. */
    private var film: FilmStock? = null
    private lateinit var title: TextView
    private lateinit var preview: ImageView
    private lateinit var stockDial: DialView
    private lateinit var evBar: DialView
    private lateinit var grainBar: DialView
    private lateinit var status: TextView
    private lateinit var developBtn: DevelopButton

    private val ev get() = (evBar.value - 9) / 3f
    private val grain get() = 0.5f + grainBar.value * 0.1f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Lab.init(this)
        id = intent.getStringExtra(EXTRA_ID) ?: return finish()
        setContentView(R.layout.activity_develop)
        title = findViewById(R.id.title); preview = findViewById(R.id.preview)
        stockDial = findViewById(R.id.stock)
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        evBar = findViewById(R.id.ev); grainBar = findViewById(R.id.grain)
        status = findViewById(R.id.status)
        developBtn = findViewById(R.id.develop)

        // Film stock dial: short names on the scale, the full name under the mark.
        stockDial.setScale(Lab.stocks.size, 96f, { Lab.shortName(Lab.stocks[it].name) }, { true }, { Lab.stocks[it].name })
        // Start from the last settings used, on any negative.
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        Lab.stocks.indexOfFirst { it.id == prefs.getString("stock", null) }.takeIf { it >= 0 }?.let { stockDial.setValue(it) }
        // Exposure: -3..+3 EV in thirds. Grain: 0.5x..3.0x in tenths.
        evBar.setScale(19, 18f, { val t = it - 9; if (t % 3 == 0) (if (t > 0) "+${t / 3}" else "${t / 3}") else null },
            { (it - 9) % 3 == 0 }, { "%+.1f EV".format((it - 9) / 3f).replace("+0.0", "±0") })
        grainBar.setScale(26, 14f, { if (it % 5 == 0) "%.1f×".format(0.5f + it * 0.1f) else null },
            { it % 5 == 0 }, { "Grain %.1f×".format(0.5f + it * 0.1f) })
        evBar.setValue(prefs.getInt("ev", 9)); grainBar.setValue(prefs.getInt("grain", 5))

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

    private fun reload(keepStatus: Boolean = false) {
        Lab.fromIo({ n -> n.get(id)?.let { e -> e to BitmapFactory.decodeFile(e.cover.path) } }) { r ->
            if (isDestroyed) return@fromIo
            if (r == null) {
                // Not on disk: only developable while it's still the in-memory last shot.
                entry = null
                lockFilm(Lab.cached?.takeIf { it.first == id }?.second?.film)
                title.text = "Negative not stored"
                if (Lab.cached?.first != id) { status.text = "This picture no longer exists."; setDevelopable(false) }
                return@fromIo
            }
            val (e, bmp) = r
            entry = e
            lockFilm(e.film)
            title.text = Lab.dateText(e.taken)
            preview.setImageBitmap(bmp)
            // After a develop the negative is deleted: then this screen just shows the picture.
            setDevelopable(e.hasNegative || Lab.cached?.first == id || Lab.job?.id == id)
            if (Lab.job == null && !keepStatus) status.text = describe(e)
        }
    }

    /** Fixes the stock dial on the film the shot was taken on (none: the dial is free). */
    private fun lockFilm(id: String?) {
        film = id?.let { Lab.stock(it) }
        val f = film ?: run { stockDial.isEnabled = true; stockDial.dimmed = false; return }
        stockDial.setValue(Lab.stocks.indexOf(f))
        stockDial.isEnabled = false; stockDial.dimmed = true
        stockDial.invalidate()
    }

    private fun describe(e: Negatives.Entry): String {
        val shotOn = film?.let { "Shot on ${Lab.shortName(it.name)} · " } ?: ""
        val last = e.developed.lastOrNull()
            ?: return "Negative · " + shotOn + (if (e.format.native) "" else "${e.format.name} · ") + "not developed"
        val how = if (last.ev != null && last.grain != null) " · %+.1f EV · grain %.1f×".format(last.ev, last.grain) else ""
        return Lab.stockShortName(last.stock) + how + " · tap to open"
    }

    private fun develop() {
        val stock = film ?: Lab.stocks[stockDial.value]
        // The loaded film's stock isn't remembered as a choice for the next free negative.
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().apply { if (film == null) putString("stock", stock.id) }
            .putInt("ev", evBar.value).putInt("grain", grainBar.value).apply()
        if (!Lab.develop(id, stock, ev, grain)) status.text = "Busy with another shot"
    }

    private var developable = true

    /** Shows or hides the develop controls. Hidden once the negative is gone. */
    private fun setDevelopable(on: Boolean) {
        developable = on
        val vis = if (on) View.VISIBLE else View.GONE
        listOf(stockDial, evBar, grainBar, developBtn).forEach { it.visibility = vis }
        developBtn.isEnabled = on && Lab.job == null
    }

    private fun showJob(job: Lab.Job?) {
        val busy = job != null
        developBtn.isEnabled = developable && !busy
        developBtn.progress = if (job?.id == id) job.progress else null
        when {
            job == null -> {}
            job.id == id -> { status.text = "${Lab.shortName(job.stock.name)} · ${job.message}" }
            else -> status.text = "Developing another shot · ${(job.progress * 100).toInt()}%"
        }
    }

    override fun onProgress(job: Lab.Job) = showJob(job)

    override fun onFinished(id: String, error: String?, summary: String?) {
        if (id == this.id && error == null) {
            // Let the ring close before the screen switches to the developed picture.
            developBtn.progress = 1f
            status.text = summary
            developBtn.postDelayed({ if (!isDestroyed) { showJob(Lab.job); reload(keepStatus = true) } }, 700)
            return
        }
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
            status.text = "No app to open the photo"
        }
    }
}
