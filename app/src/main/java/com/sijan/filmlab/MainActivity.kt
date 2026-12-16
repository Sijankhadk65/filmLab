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
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The camera. It only captures: each shot saves a DNG and keeps the negative. Developing
 * happens in [DarkroomActivity] / [DevelopActivity]. The camera is closed whenever this
 * screen is not in front (onPause), so it is never running behind the darkroom.
 *
 * Capture controls (focus, white balance, ISO, shutter, EV, flash) live under the
 * viewfinder; see [CaptureSettings] and [CameraController] for what they do.
 */
class MainActivity : AppCompatActivity() {
    private lateinit var viewfinder: TextureView
    private lateinit var status: TextView
    private lateinit var shutter: Button
    private lateinit var darkroomBtn: Button
    private lateinit var lastShot: ImageView
    private lateinit var meter: TextView
    private lateinit var panel: LinearLayout
    private lateinit var panelLabel: TextView
    private lateinit var panelAuto: SwitchCompat
    private lateinit var panelSlider: SeekBar
    private lateinit var ctl: Map<String, TextView>

    private var settings = CaptureSettings()
    private var open: String? = null             // control whose panel is showing
    private var isoSteps = CaptureSettings.ISO_STEPS.toList()
    private var shutterSteps = CaptureSettings.SHUTTER_STEPS.map { (it * 1e9).toLong() }
    private var awbPresets = CaptureSettings.AWB_PRESETS
    private var evRange = -9..9                  // thirds
    private var lastMeterUi = 0L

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
        meter = findViewById(R.id.meter)
        panel = findViewById(R.id.panel)
        panelLabel = findViewById(R.id.panelLabel)
        panelAuto = findViewById(R.id.panelAuto)
        panelSlider = findViewById(R.id.panelSlider)
        ctl = mapOf("focus" to R.id.ctlFocus, "wb" to R.id.ctlWb, "iso" to R.id.ctlIso,
            "shutter" to R.id.ctlShutter, "ev" to R.id.ctlEv, "flash" to R.id.ctlFlash)
            .mapValues { findViewById(it.value) }
        settings = CaptureSettings.load(this)
        for ((name, v) in ctl) v.setOnClickListener { onControl(name) }
        panelAuto.setOnCheckedChangeListener { b, checked -> if (b.isPressed) onAuto(checked) }
        panelSlider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) { if (fromUser) onSlider(p) }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })
        refreshControls()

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
        val cam = CameraController(this, viewfinder) { msg ->
            runOnUiThread { status.text = msg; shooting = false; shutter.isEnabled = true }
        }
        camera = cam
        cam.open()
        if (!cam.isInitialized()) return
        // What this camera can do
        isoSteps = CaptureSettings.ISO_STEPS.filter { it in cam.isoRange.lower..cam.isoRange.upper }
        shutterSteps = CaptureSettings.SHUTTER_STEPS.map { (it * 1e9).toLong() }
            .filter { it in cam.exposureRange.lower..cam.exposureRange.upper }
        awbPresets = CaptureSettings.AWB_PRESETS.filter { it.first in cam.awbModes }
        evRange = cam.evThirdsRange()
        settings = sanitize(settings)
        cam.onMeter = { runOnUiThread { showMeter() } }
        cam.apply(settings)
        refreshControls()
    }

    // ------------------------------------------------------------------ capture controls

    /** Keeps restored settings inside what this camera supports. */
    private fun sanitize(s: CaptureSettings): CaptureSettings {
        val cam = camera ?: return s
        val manual = cam.supportsManualSensor
        return s.copy(
            focusManual = s.focusManual && cam.minFocusDiopters > 0f,
            focusDiopters = s.focusDiopters.coerceIn(0f, cam.minFocusDiopters),
            awbMode = if (awbPresets.any { it.first == s.awbMode }) s.awbMode else android.hardware.camera2.CameraMetadata.CONTROL_AWB_MODE_AUTO,
            isoManual = s.isoManual && manual, iso = nearest(isoSteps, s.iso),
            shutterManual = s.shutterManual && manual, shutterNs = nearestL(shutterSteps, s.shutterNs),
            evThirds = s.evThirds.coerceIn(evRange), flash = s.flash && cam.hasFlash,
        )
    }

    private fun nearest(list: List<Int>, v: Int) = list.minByOrNull { abs(it - v) } ?: v
    private fun nearestL(list: List<Long>, v: Long) = list.minByOrNull { abs(Math.log(it.toDouble() / v)) } ?: v

    private fun change(s: CaptureSettings) {
        settings = s
        s.save(this)
        camera?.apply(s)
        refreshControls()
    }

    private fun onControl(name: String) {
        val cam = camera
        if (name == "flash") {
            if (cam == null || !cam.hasFlash) { status.text = "This camera has no flash."; return }
            change(settings.copy(flash = !settings.flash)); return
        }
        if ((name == "iso" || name == "shutter") && cam?.supportsManualSensor == false) {
            status.text = "This camera has no manual exposure."; return
        }
        if (name == "focus" && cam != null && cam.minFocusDiopters <= 0f) {
            status.text = "This lens has fixed focus."; return
        }
        open = if (open == name) null else name
        refreshControls()
    }

    private fun onAuto(auto: Boolean) {
        val s = settings
        change(when (open) {
            "focus" -> s.copy(focusManual = !auto)
            "wb" -> s.copy(awbMode = if (auto) android.hardware.camera2.CameraMetadata.CONTROL_AWB_MODE_AUTO
                else awbPresets.firstOrNull()?.first ?: s.awbMode)
            "iso" -> s.copy(isoManual = !auto, iso = if (auto) s.iso else currentIso() ?: s.iso)
            "shutter" -> s.copy(shutterManual = !auto, shutterNs = if (auto) s.shutterNs else currentShutter() ?: s.shutterNs)
            "ev" -> s.copy(evThirds = 0)
            else -> s
        })
    }

    /** Starting points when switching to manual: what auto exposure is doing now. */
    private fun currentIso(): Int? = camera?.let { c -> runCatching { c.plan(settings.copy(isoManual = false, shutterManual = true)) }.getOrNull()?.first }?.let { nearest(isoSteps, it) }
    private fun currentShutter(): Long? = camera?.let { c -> runCatching { c.plan(settings.copy(isoManual = true, shutterManual = false)) }.getOrNull()?.second }?.let { nearestL(shutterSteps, it) }

    private fun onSlider(p: Int) {
        val s = settings
        change(when (open) {
            "focus" -> s.copy(focusManual = true, focusDiopters = (camera?.minFocusDiopters ?: 0f) * p / 100f)
            "wb" -> s.copy(awbMode = awbPresets[p.coerceIn(0, awbPresets.size - 1)].first)
            "iso" -> s.copy(isoManual = true, iso = isoSteps[p])
            "shutter" -> s.copy(shutterManual = true, shutterNs = shutterSteps[p])
            "ev" -> s.copy(evThirds = evRange.first + p)
            else -> s
        })
    }

    private fun focusText(d: Float) = if (d <= 0.001f) "∞" else if (1 / d >= 1) "%.1f m".format(1 / d) else "${(100 / d).roundToInt()} cm"
    private fun wbText(mode: Int) = awbPresets.firstOrNull { it.first == mode }?.second ?: "Auto"

    private fun refreshControls() {
        val s = settings
        ctl["focus"]?.text = "Focus\n" + if (s.focusManual) focusText(s.focusDiopters) else "Auto"
        ctl["wb"]?.text = "WB\n" + wbText(s.awbMode)
        ctl["iso"]?.text = "ISO\n" + if (s.isoManual) "${s.iso}" else "Auto"
        ctl["shutter"]?.text = "Shutter\n" + if (s.shutterManual) CaptureSettings.shutterText(s.shutterNs) else "Auto"
        ctl["ev"]?.text = "EV\n" + if (s.isoManual && s.shutterManual) "—" else CaptureSettings.evText(s.ev.toDouble())
        ctl["flash"]?.text = "Flash\n" + if (s.flash) "On" else "Off"
        for ((name, v) in ctl) v.setBackgroundColor(if (name == open) 0xFF4A3A2E.toInt() else 0xFF1D1A17.toInt())
        val o = open
        panel.visibility = if (o == null) View.GONE else View.VISIBLE
        if (o == null) { showMeter(); return }
        panelAuto.visibility = if (o == "ev") View.GONE else View.VISIBLE
        when (o) {
            "focus" -> { panelAuto.isChecked = !s.focusManual; panelSlider.max = 100
                panelSlider.progress = ((s.focusDiopters / (camera?.minFocusDiopters ?: 1f).coerceAtLeast(0.001f)) * 100).roundToInt()
                panelLabel.text = "Focus: " + (if (s.focusManual) focusText(s.focusDiopters) else "auto") + "  (left = far, right = near)" }
            "wb" -> { panelAuto.isChecked = s.awbMode == android.hardware.camera2.CameraMetadata.CONTROL_AWB_MODE_AUTO
                panelSlider.max = (awbPresets.size - 1).coerceAtLeast(0)
                panelSlider.progress = awbPresets.indexOfFirst { it.first == s.awbMode }.coerceAtLeast(0)
                panelLabel.text = "White balance: " + wbText(s.awbMode) }
            "iso" -> { panelAuto.isChecked = !s.isoManual; panelSlider.max = isoSteps.size - 1
                panelSlider.progress = isoSteps.indexOf(s.iso).coerceAtLeast(0)
                panelLabel.text = "ISO: " + if (s.isoManual) "${s.iso}" else "auto" }
            "shutter" -> { panelAuto.isChecked = !s.shutterManual; panelSlider.max = shutterSteps.size - 1
                panelSlider.progress = shutterSteps.indexOf(s.shutterNs).coerceAtLeast(0)
                panelLabel.text = "Shutter: " + if (s.shutterManual) CaptureSettings.shutterText(s.shutterNs) else "auto" }
            "ev" -> { panelSlider.max = evRange.last - evRange.first; panelSlider.progress = s.evThirds - evRange.first
                panelLabel.text = if (s.isoManual && s.shutterManual) "EV compensation: not used in full manual"
                    else "EV compensation: " + CaptureSettings.evText(s.ev.toDouble()) }
        }
        showMeter()
    }

    /** Live exposure readout: what the next shot will use, and how far that is from auto. */
    private fun showMeter() {
        val now = System.currentTimeMillis()
        if (now - lastMeterUi < 200) return
        lastMeterUi = now
        val cam = camera ?: return
        val s = settings
        if (s.autoExposure) {
            meter.text = "Auto exposure  " + CaptureSettings.evText(s.ev.toDouble()) + " EV" + if (s.flash) "  · flash" else ""
            return
        }
        val p = runCatching { cam.plan(s) }.getOrNull() ?: run { meter.text = "Metering…"; return }
        meter.text = "ISO ${p.first}  ${CaptureSettings.shutterText(p.second!!)}  " +
            CaptureSettings.evText(p.third.toDouble()) + " EV vs auto" + if (s.flash) "  · flash (full power)" else ""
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
        cam.capture { image, captureResult, shot ->
            try {
                val frame = RawFrame.from(image, captureResult, cam.chars, rotation, shot.offsetEv)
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
                    val info = "ISO ${shot.iso} · ${CaptureSettings.shutterText(shot.exposureNs)} · " +
                        CaptureSettings.evText(shot.offsetEv.toDouble()) + " EV" + if (shot.flash) " · flash" else ""
                    status.text = if (dngError != null) "DNG not saved: $dngError"
                        else "Shot saved ($info). Tap the thumbnail to develop it, or open the Darkroom."
                }
            } catch (e: Exception) {
                image.close()
                runOnUiThread { status.text = "Error: ${e.message}"; shooting = false; shutter.isEnabled = true }
            }
        }
    }
}
