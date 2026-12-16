package com.sijan.filmlab

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.view.OrientationEventListener
import android.view.TextureView
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * The camera. It only captures: each shot saves a DNG and keeps the negative. Developing
 * happens in [DarkroomActivity] / [DevelopActivity]. The camera is closed whenever this
 * screen is not in front (onPause), so it is never running behind the darkroom.
 */
class MainActivity : AppCompatActivity() {
    private lateinit var viewfinder: TextureView
    private lateinit var status: TextView
    private lateinit var shutter: Button
    private lateinit var darkroomBtn: Button
    private lateinit var lastShot: ImageView

    private var camera: CameraController? = null
    private var shooting = false                 // UI thread only
    private var lastId: String? = null           // UI thread only
    private var deviceDeg = 0
    private lateinit var orientation: OrientationEventListener

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) maybeOpenCamera() else status.text = "Camera permission is needed to shoot."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Lab.init(this)
        setContentView(R.layout.activity_main)
        viewfinder = findViewById(R.id.viewfinder)
        status = findViewById(R.id.status)
        shutter = findViewById(R.id.shutter)
        darkroomBtn = findViewById(R.id.darkroom)
        lastShot = findViewById(R.id.lastShot)

        shutter.setOnClickListener { shoot() }
        darkroomBtn.setOnClickListener { startActivity(Intent(this, DarkroomActivity::class.java)) }
        lastShot.setOnClickListener { lastId?.let { startActivity(DevelopActivity.intent(this, it)) } }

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

    override fun onResume() {
        super.onResume()
        orientation.enable()
        refreshDarkroom()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            askCamera.launch(Manifest.permission.CAMERA)
        else maybeOpenCamera()
    }

    override fun onPause() {
        orientation.disable()
        camera?.shutdown(); camera = null
        if (shooting) { shooting = false; shutter.isEnabled = true }
        super.onPause()
    }

    private fun maybeOpenCamera() {
        if (camera != null || !viewfinder.isAvailable) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        camera = CameraController(this, viewfinder) { msg ->
            runOnUiThread { status.text = msg; shooting = false; shutter.isEnabled = true }
        }.also { it.open() }
    }

    /** Darkroom count and the last-shot thumbnail, from the negative store (read on Lab.io). */
    private fun refreshDarkroom() {
        Lab.fromIo({ n -> n.list().firstOrNull()?.let { it to BitmapFactory.decodeFile(it.cover.path) } to n.count() }) { (latest, count) ->
            if (isDestroyed) return@fromIo
            darkroomBtn.text = if (count == 0) "Darkroom" else "Darkroom ($count)"
            // Don't replace a fresher thumbnail from a shot whose negative is still being written.
            if (latest != null && (lastId == null || latest.first.id >= lastId!!)) {
                lastId = latest.first.id; lastShot.setImageBitmap(latest.second)
            } else if (latest == null && lastId == null) lastShot.setImageDrawable(null)
        }
    }

    private fun shoot() {
        val cam = camera ?: return
        if (shooting) return
        shooting = true; shutter.isEnabled = false
        val rotation = (cam.sensorOrientation + deviceDeg) % 360
        val id = Negatives.newId()
        val thumb: Bitmap? = viewfinder.getBitmap(240, 320)
        status.text = "Exposing…"
        cam.capture { image, captureResult ->
            try {
                val frame = RawFrame.from(image, captureResult, cam.chars, rotation)
                val dngError = try { Saver.saveDng(this, cam.chars, captureResult, image, rotation, id); null }
                    catch (e: Exception) { e.message ?: e.toString() }
                image.close()
                Lab.cached = id to frame
                Lab.io.execute {
                    val err = try { Lab.negatives.save(id, frame, thumb); null } catch (e: Exception) { e.message ?: e.toString() }
                    runOnUiThread {
                        if (err != null) status.text = "Negative not kept ($err). You can still develop it until you shoot again."
                        refreshDarkroom()
                    }
                }
                runOnUiThread {
                    shooting = false; shutter.isEnabled = true
                    lastId = id; lastShot.setImageBitmap(thumb)
                    status.text = if (dngError != null) "DNG not saved: $dngError"
                        else "Shot saved. Tap the thumbnail to develop it, or open the Darkroom."
                }
            } catch (e: Exception) {
                image.close()
                runOnUiThread { status.text = "Error: ${e.message}"; shooting = false; shutter.isEnabled = true }
            }
        }
    }
}
