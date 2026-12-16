package com.sijan.filmlab

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.text.format.DateFormat
import android.view.OrientationEventListener
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {
    private lateinit var viewfinder: TextureView
    private lateinit var stockSpinner: Spinner
    private lateinit var evBar: SeekBar
    private lateinit var grainBar: SeekBar
    private lateinit var evLabel: TextView
    private lateinit var grainLabel: TextView
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var shutter: Button
    private lateinit var developBtn: Button
    private lateinit var darkroomBtn: Button
    private lateinit var result: ImageView

    private lateinit var stocks: List<FilmStock>
    private lateinit var negatives: Negatives
    private var camera: CameraController? = null
    /** GPU work. GpuFilmLab must stay on this one thread. */
    private val darkroom = Executors.newSingleThreadExecutor()
    /** Negative-store writes, in order, so a develop can't be recorded before its negative exists. */
    private val io = Executors.newSingleThreadExecutor()
    private var gpu: GpuFilmLab? = null
    /** The most recently shot or developed negative, kept in memory to skip reloading it. */
    @Volatile private var cached: Pair<String, RawFrame>? = null
    private var selectedId: String? = null       // UI thread only
    private var shooting = false                 // UI thread only
    @Volatile private var developing = false
    private var deviceDeg = 0
    private lateinit var orientation: OrientationEventListener

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) maybeOpenCamera() else status.text = "Camera permission is needed to shoot."
    }

    private class Settings(val stock: FilmStock, val ev: Float, val grain: Float)
    private fun settings() = Settings(
        stocks[stockSpinner.selectedItemPosition],
        (evBar.progress - 9) / 3f,
        0.5f + grainBar.progress * 0.1f,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        viewfinder = findViewById(R.id.viewfinder)
        stockSpinner = findViewById(R.id.stock)
        evBar = findViewById(R.id.ev); grainBar = findViewById(R.id.grain)
        evLabel = findViewById(R.id.evLabel); grainLabel = findViewById(R.id.grainLabel)
        status = findViewById(R.id.status); progress = findViewById(R.id.progress)
        shutter = findViewById(R.id.shutter); developBtn = findViewById(R.id.develop)
        darkroomBtn = findViewById(R.id.darkroom)
        result = findViewById(R.id.result)

        stocks = FilmStock.loadAll(this)
        negatives = Negatives(this)
        stockSpinner.adapter = ArrayAdapter(this, R.layout.spinner_item, stocks.map { it.name }).also {
            it.setDropDownViewResource(R.layout.spinner_item)
        }
        val labels = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) = updateLabels()
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        }
        evBar.setOnSeekBarChangeListener(labels); grainBar.setOnSeekBarChangeListener(labels)
        updateLabels()

        shutter.setOnClickListener { shoot() }
        developBtn.setOnClickListener { selectedId?.let { if (!developing) develop(it, settings()) } }
        darkroomBtn.setOnClickListener { openDarkroom() }
        result.setOnClickListener { result.visibility = View.GONE }
        updateDarkroomCount()

        orientation = object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o != ORIENTATION_UNKNOWN) deviceDeg = ((o + 45) / 90 * 90) % 360
            }
        }
        viewfinder.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) = maybeOpenCamera()
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    private fun updateLabels() {
        evLabel.text = "Exposure  %+.1f EV".format((evBar.progress - 9) / 3f)
        grainLabel.text = "Grain size  %.1f×".format(0.5f + grainBar.progress * 0.1f)
    }

    override fun onResume() {
        super.onResume()
        orientation.enable()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            askCamera.launch(Manifest.permission.CAMERA)
        else maybeOpenCamera()
    }

    override fun onPause() {
        orientation.disable()
        camera?.shutdown(); camera = null
        if (shooting) { shooting = false; updateUi() }
        super.onPause()
    }

    override fun onDestroy() {
        darkroom.execute { gpu?.release(); gpu = null }
        darkroom.shutdown()
        io.shutdown()   // queued negative writes still finish
        super.onDestroy()
    }

    private fun maybeOpenCamera() {
        if (camera != null || !viewfinder.isAvailable) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        camera = CameraController(this, viewfinder) { msg -> runOnUiThread { status.text = msg; shooting = false; updateUi() } }
            .also { it.open() }
    }

    /** UI thread only. Shooting and developing are independent: you can shoot while a develop runs. */
    private fun updateUi() {
        shutter.isEnabled = !shooting
        developBtn.isEnabled = !developing && selectedId != null
        progress.visibility = if (developing) View.VISIBLE else View.INVISIBLE
    }

    private fun updateDarkroomCount() {
        val n = negatives.count()
        darkroomBtn.text = if (n == 0) "Darkroom" else "Darkroom ($n)"
    }

    /** Date and time to the second, in the user's locale: several shots often share a minute. */
    private fun dateText(taken: Long): String =
        DateFormat.format(DateFormat.getBestDateTimePattern(Locale.getDefault(), "MMMdjmmss"), taken).toString()

    private fun developedText(e: Negatives.Entry): String {
        if (e.developed.isEmpty()) return "Not developed yet"
        val names = stocks.associate { it.id to it.name }
        return "Developed: " + e.developed.distinct().joinToString(", ") { names[it] ?: it }
    }

    // ---------------------------------------------------------------- shoot

    private fun shoot() {
        val cam = camera ?: return
        if (shooting) return
        shooting = true; updateUi()
        val rotation = (cam.sensorOrientation + deviceDeg) % 360
        val id = Negatives.newId()
        val thumb = viewfinder.getBitmap(240, 320)
        status.text = "Exposing…"
        cam.capture { image, captureResult ->
            try {
                val frame = RawFrame.from(image, captureResult, cam.chars, rotation)
                val dngError = try { Saver.saveDng(this, cam.chars, captureResult, image, rotation, id); null }
                    catch (e: Exception) { e.message ?: e.toString() }
                image.close()
                cached = id to frame
                io.execute {
                    val err = try { negatives.save(id, frame, thumb); null } catch (e: Exception) { e.message ?: e.toString() }
                    runOnUiThread {
                        if (err != null) status.text = "Negative not kept ($err). You can still develop it until you shoot again."
                        updateDarkroomCount()
                    }
                }
                runOnUiThread {
                    shooting = false; selectedId = id
                    status.text = if (dngError != null) "DNG not saved: $dngError"
                        else "Shot saved as $id.dng. Press Develop now, or develop it later from the Darkroom."
                    updateUi()
                }
            } catch (e: Exception) {
                image.close()
                runOnUiThread { status.text = "Error: ${e.message}"; shooting = false; updateUi() }
            }
        }
    }

    // ---------------------------------------------------------------- darkroom (develop later)

    private fun openDarkroom() {
        val list = negatives.list()
        if (list.isEmpty()) { status.text = "The Darkroom is empty. Shoot something first."; return }
        val thumbs = HashMap<String, Bitmap?>()
        val adapter = object : ArrayAdapter<Negatives.Entry>(this, R.layout.negative_item, list) {
            override fun getView(pos: Int, convert: View?, parent: ViewGroup): View {
                val v = convert ?: layoutInflater.inflate(R.layout.negative_item, parent, false)
                val e = getItem(pos)!!
                val bmp = thumbs.getOrPut(e.id) { BitmapFactory.decodeFile(e.thumb.path) }
                v.findViewById<ImageView>(R.id.thumb).setImageBitmap(bmp)
                v.findViewById<TextView>(R.id.label).text = dateText(e.taken) + "\n" + developedText(e)
                return v
            }
        }
        val mb = list.sumOf { it.bytes } / 1e6
        val dlg = AlertDialog.Builder(this)
            .setTitle("Darkroom · ${list.size} negative${if (list.size == 1) "" else "s"} · %.0f MB".format(mb))
            .setAdapter(adapter) { _, i -> select(list[i]) }
            .setNegativeButton("Close", null)
            .create()
        dlg.show()
        dlg.listView.setOnItemLongClickListener { _, _, i, _ ->
            val e = list[i]
            AlertDialog.Builder(this)
                .setMessage("Delete the negative from ${dateText(e.taken)}? Its DNG and developed JPEGs in Pictures/FilmLab are kept.")
                .setPositiveButton("Delete") { _, _ -> deleteNegative(e.id); dlg.dismiss() }
                .setNegativeButton("Cancel", null)
                .show()
            true
        }
    }

    private fun select(e: Negatives.Entry) {
        selectedId = e.id
        BitmapFactory.decodeFile(e.thumb.path)?.let { result.setImageBitmap(it); result.visibility = View.VISIBLE }
        status.text = "Selected ${dateText(e.taken)} · ${developedText(e)}. Pick a stock, EV and grain, then press Develop."
        updateUi()
    }

    private fun deleteNegative(id: String) {
        if (selectedId == id) { selectedId = null; result.visibility = View.GONE }
        if (cached?.first == id) cached = null
        updateUi()
        io.execute { negatives.delete(id); runOnUiThread { updateDarkroomCount(); status.text = "Negative deleted." } }
    }

    // ---------------------------------------------------------------- develop

    private fun develop(id: String, s: Settings) {
        developing = true; updateUi(); progress.progress = 0
        darkroom.execute {
            try {
                val frame = cached?.takeIf { it.first == id }?.second ?: run {
                    runOnUiThread { status.text = "Loading the negative…" }
                    negatives.load(id).also { cached = id to it }
                }
                val lab = gpu ?: GpuFilmLab(this).also { it.init(); gpu = it }
                val res = lab.develop(frame, s.stock, s.ev, s.grain, (System.nanoTime() and 0x7fffffffL).toInt()) { msg, p ->
                    runOnUiThread { status.text = msg; progress.progress = (p * 1000).toInt() }
                }
                val bmp = rotate(res.bitmap, frame.rotation)
                Saver.saveJpeg(this, bmp, "${id}_${s.stock.id}")
                io.execute { runCatching { negatives.markDeveloped(id, s.stock.id) } }
                runOnUiThread {
                    result.setImageBitmap(bmp); result.visibility = View.VISIBLE
                    status.text = "%s · %.1f billion grains · %.0f s · saved to Pictures/FilmLab"
                        .format(s.stock.name, res.grains / 1e9, res.seconds)
                }
            } catch (e: Throwable) {
                runOnUiThread { status.text = "Darkroom error: ${e.message}" }
            } finally {
                developing = false
                runOnUiThread { updateUi() }
            }
        }
    }

    private fun rotate(b: Bitmap, deg: Int): Bitmap {
        if (deg == 0) return b
        val r = Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(deg.toFloat()) }, true)
        if (r != b) b.recycle()
        return r
    }
}
