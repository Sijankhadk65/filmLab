package com.sijan.filmlab

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.view.OrientationEventListener
import android.view.TextureView
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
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
    private lateinit var badge: TextView
    private lateinit var lastShot: ImageView
    private lateinit var meter: TextView
    private lateinit var meterScale: ExposureMeterView
    private lateinit var panel: LinearLayout
    private lateinit var panelLabel: TextView
    private lateinit var panelAuto: SwitchCompat
    private lateinit var dial: DialView
    private var dialFor: String? = null          // which control the dial's scale is set up for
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
        if (ok) maybeOpenCamera() else note("Camera permission is needed to shoot.", error = true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Lab.init(this)
        setContentView(R.layout.activity_main)
        viewfinder = findViewById(R.id.viewfinder)
        status = findViewById(R.id.status)
        shutter = findViewById(R.id.shutter)
        badge = findViewById(R.id.badge)
        lastShot = findViewById(R.id.lastShot)
        meter = findViewById(R.id.meter)
        meterScale = findViewById(R.id.meterScale)
        panel = findViewById(R.id.panel)
        panelLabel = findViewById(R.id.panelLabel)
        panelAuto = findViewById(R.id.panelAuto)
        dial = findViewById(R.id.panelDial)
        ctl = mapOf("focus" to R.id.ctlFocus, "wb" to R.id.ctlWb, "iso" to R.id.ctlIso,
            "shutter" to R.id.ctlShutter, "ev" to R.id.ctlEv, "flash" to R.id.ctlFlash)
            .mapValues { findViewById(it.value) }
        settings = CaptureSettings.load(this)
        for ((name, v) in ctl) v.setOnClickListener { onControl(name) }
        panelAuto.setOnCheckedChangeListener { b, checked -> if (b.isPressed) onAuto(checked) }
        dial.onChange = { onSlider(it) }
        refreshControls()

        shutter.setOnClickListener { shoot() }
        // The thumbnail is the way into the Darkroom; a long press opens the latest shot.
        lastShot.setOnClickListener { startActivity(Intent(this, DarkroomActivity::class.java)) }
        lastShot.setOnLongClickListener { lastId?.let { startActivity(DevelopActivity.intent(this, it)) }; lastId != null }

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
            runOnUiThread { note(msg, error = true); shooting = false; shutter.isEnabled = true }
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
        cam.onMeter = { runOnUiThread { showMeter(); if (open != null) syncDial() } }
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
            if (cam == null || !cam.hasFlash) { note("This camera has no flash."); return }
            change(settings.copy(flash = !settings.flash)); return
        }
        if ((name == "iso" || name == "shutter") && cam?.supportsManualSensor == false) {
            note("This camera has no manual exposure."); return
        }
        if (name == "focus" && cam != null && cam.minFocusDiopters <= 0f) {
            note("This lens has fixed focus."); return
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
            "focus" -> s.copy(focusManual = true, focusDiopters = focusAt(p))
            "wb" -> s.copy(awbMode = awbPresets[p.coerceIn(0, awbPresets.size - 1)].first)
            "iso" -> s.copy(isoManual = true, iso = isoSteps[p])
            "shutter" -> s.copy(shutterManual = true, shutterNs = shutterSteps[p])
            "ev" -> s.copy(evThirds = evRange.first + p)
            else -> s
        })
    }

    private fun focusText(d: Float) = if (d <= 0.001f) "∞" else if (1 / d >= 1) "%.1f m".format(1 / d) else "${(100 / d).roundToInt()} cm"
    private fun wbText(mode: Int) = awbPresets.firstOrNull { it.first == mode }?.second ?: "Auto"

    // Focus dial: FOCUS_STEPS even steps in diopters (how a lens's distance scale is spaced),
    // labelled at round distances.
    private val focusSteps = 80
    private fun minFocus() = (camera?.minFocusDiopters ?: 0f).coerceAtLeast(0.001f)
    private fun focusAt(i: Int) = minFocus() * i / focusSteps
    private fun focusIndex(d: Float) = (d / minFocus() * focusSteps).roundToInt().coerceIn(0, focusSteps)
    private fun focusLabels(): Map<Int, String> {
        val out = sortedMapOf(0 to "∞")
        for (m in listOf(5.0, 3.0, 2.0, 1.5, 1.0, 0.7, 0.5, 0.4, 0.3, 0.25, 0.2, 0.15, 0.12, 0.1, 0.08)) {
            val i = (1 / m / minFocus() * focusSteps).roundToInt()
            if (i > focusSteps || i - out.lastKey() < 4) continue
            out[i] = if (m >= 1) "${m.toString().removeSuffix(".0")} m" else "${(m * 100).roundToInt()}"
        }
        return out
    }

    /** True for whole stops, on a 1/3-stop scale anchored at [ref]. */
    private fun wholeStop(v: Double, ref: Double) = Math.floorMod((CaptureSettings.log2(v / ref) * 3).roundToInt(), 3) == 0

    /** Sets up the dial's scale for control [o]. */
    private fun setupDial(o: String) {
        dialFor = o
        when (o) {
            "focus" -> {
                val labels = focusLabels()
                dial.setScale(focusSteps + 1, 8f, { labels[it] }, { it in labels },
                    { focusText(focusAt(it)) })
            }
            "wb" -> dial.setScale(awbPresets.size, 84f, { awbPresets[it].second }, { true }, { awbPresets[it].second })
            "iso" -> dial.setScale(isoSteps.size, 16f,
                { if (wholeStop(isoSteps[it].toDouble(), 100.0)) "${isoSteps[it]}" else null },
                { wholeStop(isoSteps[it].toDouble(), 100.0) }, { "ISO ${isoSteps[it]}" })
            "shutter" -> dial.setScale(shutterSteps.size, 16f,
                { if (wholeStop(shutterSteps[it].toDouble(), 1e9)) CaptureSettings.shutterText(shutterSteps[it]) else null },
                { wholeStop(shutterSteps[it].toDouble(), 1e9) }, { CaptureSettings.shutterText(shutterSteps[it]) })
            "ev" -> dial.setScale(evRange.last - evRange.first + 1, 18f,
                { val t = evRange.first + it; if (t % 3 == 0) (if (t > 0) "+${t / 3}" else "${t / 3}") else null },
                { (evRange.first + it) % 3 == 0 }, { CaptureSettings.evText((evRange.first + it) / 3.0) + " EV" })
        }
    }

    /** Puts the dial on the current value; in Auto, on what the camera is choosing, greyed. */
    private fun syncDial() {
        val o = open ?: return
        if (dialFor != o) setupDial(o)
        val s = settings
        val cam = camera
        when (o) {
            "focus" -> { dial.dimmed = !s.focusManual; dial.autoShowsValue = true
                dial.setValue(focusIndex(if (s.focusManual) s.focusDiopters else cam?.liveFocusDiopters ?: 0f)) }
            "wb" -> { dial.dimmed = s.awbMode !in awbPresets.map { it.first }; dial.autoShowsValue = false
                dial.setValue(awbPresets.indexOfFirst { it.first == s.awbMode }.coerceAtLeast(0)) }
            "iso" -> { dial.dimmed = !s.isoManual; dial.autoShowsValue = true
                val iso = if (s.isoManual) s.iso else (planned()?.first ?: cam?.liveIso ?: s.iso)
                dial.setValue(isoSteps.indexOf(nearest(isoSteps, iso))) }
            "shutter" -> { dial.dimmed = !s.shutterManual; dial.autoShowsValue = true
                val ns = if (s.shutterManual) s.shutterNs else (planned()?.second ?: cam?.liveExposureNs ?: s.shutterNs)
                dial.setValue(shutterSteps.indexOf(nearestL(shutterSteps, ns))) }
            "ev" -> { dial.dimmed = s.isoManual && s.shutterManual; dial.autoShowsValue = false; dial.setValue(s.evThirds - evRange.first) }
        }
    }

    /** ISO and time the next shot will use, when ISO or shutter is manual. */
    private fun planned(): Triple<Int?, Long?, Float>? =
        if (settings.autoExposure) null else camera?.let { runCatching { it.plan(settings) }.getOrNull() }

    private fun refreshControls() {
        val s = settings
        setCtl("focus", "Focus", if (s.focusManual) focusText(s.focusDiopters) else "A", s.focusManual)
        setCtl("wb", "WB", if (s.awbMode in awbPresets.map { it.first }) wbText(s.awbMode) else "A", s.awbMode in awbPresets.map { it.first })
        setCtl("iso", "ISO", if (s.isoManual) "${s.iso}" else "A", s.isoManual)
        setCtl("shutter", "Shutter", if (s.shutterManual) CaptureSettings.shutterText(s.shutterNs) else "A", s.shutterManual)
        setCtl("ev", "EV", if (s.isoManual && s.shutterManual) "—" else CaptureSettings.evText(s.ev.toDouble()), s.evThirds != 0)
        setCtl("flash", "Flash", if (s.flash) "On" else "Off", s.flash)
        val o = open
        panel.visibility = if (o == null) View.GONE else View.VISIBLE
        if (o != null) {
            panelAuto.visibility = if (o == "ev") View.GONE else View.VISIBLE
            when (o) {
                "focus" -> { panelAuto.isChecked = !s.focusManual; panelLabel.text = "Focus distance" }
                "wb" -> { panelAuto.isChecked = s.awbMode == android.hardware.camera2.CameraMetadata.CONTROL_AWB_MODE_AUTO
                    panelLabel.text = "White balance" }
                "iso" -> { panelAuto.isChecked = !s.isoManual; panelLabel.text = "ISO" }
                "shutter" -> { panelAuto.isChecked = !s.shutterManual; panelLabel.text = "Shutter speed" }
                "ev" -> panelLabel.text = if (s.isoManual && s.shutterManual) "Exposure compensation (not used in manual)"
                    else "Exposure compensation"
            }
            syncDial()
        }
        showMeter(force = true)
    }

    /**
     * One control: a small muted caption over its value. Auto values are muted, manual ones
     * bright, and the control whose dial is open is in the accent colour.
     */
    private fun setCtl(name: String, caption: String, value: String, manual: Boolean) {
        val v = ctl[name] ?: return
        val dp = resources.displayMetrics.density
        val color = when { name == open -> 0xFFE06A3A.toInt(); manual -> 0xFFF3E9D8.toInt(); else -> 0xFF8A7F70.toInt() }
        v.text = SpannableStringBuilder().apply {
            append(caption.uppercase(), AbsoluteSizeSpan((9 * dp).toInt()), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(ForegroundColorSpan(if (name == open) 0xFFE06A3A.toInt() else 0xFF8A7F70.toInt()), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            append("\n")
            val st = length
            append(value)
            setSpan(AbsoluteSizeSpan((13 * dp).toInt()), st, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(ForegroundColorSpan(color), st, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    // ------------------------------------------------------------------ messages

    private val hideRunnable = Runnable { hideNote() }

    /**
     * A small message over the bottom of the viewfinder. Information fades out by itself;
     * errors stay until the next shot or message.
     */
    private fun note(msg: String, error: Boolean = false, sticky: Boolean = false) {
        status.removeCallbacks(hideRunnable)
        status.text = msg
        status.setTextColor(if (error) 0xFFF0A080.toInt() else 0xFFE8DCC8.toInt())
        status.animate().cancel()
        status.animate().alpha(1f).setDuration(150).start()
        if (!error && !sticky) status.postDelayed(hideRunnable, 2500)
    }

    private fun hideNote() {
        status.removeCallbacks(hideRunnable)
        status.animate().cancel()
        status.animate().alpha(0f).setDuration(300).start()
    }

    /**
     * Live exposure readout, like a viewfinder: the ISO and shutter the next shot will use, and
     * the exposure scale's marker at its offset from auto exposure.
     */
    private fun showMeter(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastMeterUi < 150) return
        lastMeterUi = now
        val cam = camera ?: return
        val s = settings
        val flash = if (s.flash) "  ⚡" else ""
        if (s.autoExposure) {
            val iso = cam.liveIso; val ns = cam.liveExposureNs
            meter.text = if (iso != null && ns != null) "ISO $iso  ${CaptureSettings.shutterText(ns)}$flash" else "Metering…"
            meterScale.ev = s.ev
            return
        }
        val p = planned() ?: run { meter.text = "Metering…"; meterScale.ev = null; return }
        meter.text = "ISO ${p.first}  ${CaptureSettings.shutterText(p.second!!)}$flash"
        meterScale.ev = p.third
    }

    /** Darkroom count and the last-shot thumbnail, from the negative store (read on Lab.io). */
    private fun refreshDarkroom() {
        Lab.fromIo({ n -> n.list().firstOrNull()?.let { it to BitmapFactory.decodeFile(it.cover.path) } to n.count() }) { (latest, count) ->
            if (isDestroyed) return@fromIo
            badge.text = if (count > 99) "99+" else "$count"
            badge.visibility = if (count == 0) View.GONE else View.VISIBLE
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
        // a quick blink of the viewfinder says the shot was taken
        viewfinder.animate().alpha(0.2f).setDuration(60).withEndAction { viewfinder.animate().alpha(1f).setDuration(220).start() }.start()
        // Only long exposures say anything while the shutter is open.
        if (settings.shutterManual && settings.shutterNs >= 500_000_000L) note("Exposing…", sticky = true)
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
                        if (err != null) note("Negative not kept ($err). You can still develop it until you shoot again.", error = true)
                        refreshDarkroom()
                    }
                }
                runOnUiThread {
                    shooting = false; shutter.isEnabled = true
                    lastId = id; lastShot.setImageBitmap(thumb)
                    if (dngError != null) note("DNG not saved: $dngError", error = true) else hideNote()
                }
            } catch (e: Exception) {
                image.close()
                runOnUiThread { note("Error: ${e.message}", error = true); shooting = false; shutter.isEnabled = true }
            }
        }
    }
}
