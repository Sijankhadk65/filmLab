package com.sijan.filmlab

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.view.OrientationEventListener
import android.view.TextureView
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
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
    private lateinit var redevelop: Button
    private lateinit var result: ImageView

    private lateinit var stocks: List<FilmStock>
    private var camera: CameraController? = null
    private val darkroom = Executors.newSingleThreadExecutor()
    private var gpu: GpuFilmLab? = null
    @Volatile private var lastFrame: RawFrame? = null
    @Volatile private var busy = false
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
        shutter = findViewById(R.id.shutter); redevelop = findViewById(R.id.redevelop)
        result = findViewById(R.id.result)

        stocks = FilmStock.loadAll(this)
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
        redevelop.setOnClickListener { lastFrame?.let { if (!busy) develop(it, settings()) } }
        result.setOnClickListener { result.visibility = View.GONE }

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
        super.onPause()
    }

    override fun onDestroy() {
        darkroom.execute { gpu?.release(); gpu = null }
        darkroom.shutdown()
        super.onDestroy()
    }

    private fun maybeOpenCamera() {
        if (camera != null || !viewfinder.isAvailable) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        camera = CameraController(this, viewfinder) { msg -> runOnUiThread { status.text = msg; busy = false; setBusyUi(false) } }
            .also { it.open() }
    }

    private fun setBusyUi(b: Boolean) {
        shutter.isEnabled = !b; redevelop.isEnabled = !b && lastFrame != null
        progress.visibility = if (b) View.VISIBLE else View.INVISIBLE
    }

    private fun shoot() {
        val cam = camera ?: return
        if (busy) return
        busy = true; setBusyUi(true)
        val s = settings()
        val rotation = (cam.sensorOrientation + deviceDeg) % 360
        status.text = "Exposing…"
        cam.capture { image, captureResult ->
            try {
                val frame = RawFrame.from(image, captureResult, cam.chars, rotation)
                try { Saver.saveDng(this, cam.chars, captureResult, image, rotation) }
                catch (e: Exception) { runOnUiThread { status.text = "DNG not saved: ${e.message}" } }
                image.close()
                lastFrame = frame
                develop(frame, s)
            } catch (e: Exception) {
                image.close()
                runOnUiThread { status.text = "Error: ${e.message}"; busy = false; setBusyUi(false) }
            }
        }
    }

    private fun develop(frame: RawFrame, s: Settings) {
        busy = true
        runOnUiThread { setBusyUi(true); progress.progress = 0 }
        darkroom.execute {
            try {
                val lab = gpu ?: GpuFilmLab(this).also { it.init(); gpu = it }
                val res = lab.develop(frame, s.stock, s.ev, s.grain, (System.nanoTime() and 0x7fffffffL).toInt()) { msg, p ->
                    runOnUiThread { status.text = msg; progress.progress = (p * 1000).toInt() }
                }
                val bmp = rotate(res.bitmap, frame.rotation)
                Saver.saveJpeg(this, bmp, s.stock.id)
                runOnUiThread {
                    result.setImageBitmap(bmp); result.visibility = View.VISIBLE
                    status.text = "%s · %.1f billion grains · %.0f s · saved to Pictures/FilmLab"
                        .format(s.stock.name, res.grains / 1e9, res.seconds)
                }
            } catch (e: Throwable) {
                runOnUiThread { status.text = "Darkroom error: ${e.message}" }
            } finally {
                busy = false
                runOnUiThread { setBusyUi(false) }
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
