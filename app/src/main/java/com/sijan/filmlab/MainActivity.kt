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
 * Capture controls (lens, focus, white balance, ISO, shutter, EV, flash) live under the
 * viewfinder; see [CaptureSettings] and [CameraController] for what they do. The lens is
 * saved apart from the settings ("lens" in the "camera" preferences): changing it reopens
 * the camera, and each lens limits the saved settings to its own ranges.
 *
 * Over the viewfinder: the film format (masked frame; see [FilmFormat]), the loaded film, an
 * ND filter on it (whole stops, [CaptureSettings.ndStops]; shown on the meter line, in red
 * when the sensor can't take that much at its lowest ISO) and a composition grid ("grid" in
 * the "camera" preferences; view only).
 *
 * Loading a film works like a film camera's film-speed dial: the ISO is fixed at the
 * stock's box speed ("iso" in stocks.json), so the meter picks the shutter for that film,
 * and its shots develop only as that stock. Shutter times longer than [SLOW_NS] show in red.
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
    private lateinit var dial: DialView
    private lateinit var overlay: FrameOverlayView
    private var dialFor: String? = null          // which control the dial's scale is set up for
    private lateinit var ctl: Map<String, TextView>

    private var settings = CaptureSettings()
    private var open: String? = null             // control whose panel is showing
    private var isoSteps = CaptureSettings.ISO_STEPS.toList()
    private var shutterSteps = CaptureSettings.SHUTTER_STEPS.map { (it * 1e9).toLong() }
    private var awbPresets = CaptureSettings.AWB_PRESETS
    private var evRange = -9..9                  // thirds
    private var lastMeterUi = 0L
    /** Stocks that can be loaded: those with a box speed. */
    private val films by lazy { Lab.stocks.filter { it.iso > 0 } }
    private fun filmStock(s: CaptureSettings) = s.film?.let { id -> films.firstOrNull { it.id == id } }

    private var camera: CameraController? = null
    private var lenses: List<Lens> = emptyList()
    private var lens: Lens? = null
    /** The previous camera is still closing; the next one opens when it has (UI thread). */
    private var closing = false
    private val reopen = object : Runnable {
        override fun run() {
            if (shooting) viewfinder.postDelayed(this, 300)   // let the shot finish first
            else if (camera?.lens !== lens) closeCamera()
        }
    }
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
        dial = findViewById(R.id.panelDial)
        overlay = findViewById(R.id.frameOverlay)
        overlay.grid = FrameOverlayView.Grid.entries.firstOrNull {
            it.name == getSharedPreferences("camera", MODE_PRIVATE).getString("grid", null)
        } ?: FrameOverlayView.Grid.OFF
        ctl = mapOf("format" to R.id.ctlFormat, "film" to R.id.ctlFilm, "nd" to R.id.ctlNd, "grid" to R.id.ctlGrid, "lens" to R.id.ctlLens, "focus" to R.id.ctlFocus, "wb" to R.id.ctlWb, "iso" to R.id.ctlIso,
            "shutter" to R.id.ctlShutter, "ev" to R.id.ctlEv, "flash" to R.id.ctlFlash)
            .mapValues { findViewById(it.value) }
        settings = CaptureSettings.load(this)
        lenses = try { Lens.list(getSystemService(android.hardware.camera2.CameraManager::class.java)) }
            catch (e: Exception) { emptyList() }
        val saved = getSharedPreferences("camera", MODE_PRIVATE).getString("lens", null)
        lens = lenses.firstOrNull { it.key == saved } ?: Lens.default(lenses)
        for ((name, v) in ctl) v.setOnClickListener { onControl(name) }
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
        viewfinder.removeCallbacks(reopen)
        closeCamera()
        if (shooting) { shooting = false; shutter.isEnabled = true }
        super.onPause()
    }

    /**
     * Shuts the camera down; once it is fully closed (so the viewfinder is free), opens the
     * current [lens] again if this screen is still in front.
     */
    private fun closeCamera() {
        val old = camera ?: return
        camera = null; closing = true
        old.shutdown {
            runOnUiThread {
                closing = false
                if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) maybeOpenCamera()
            }
        }
    }

    private fun maybeOpenCamera() {
        if (camera != null || closing || !viewfinder.isAvailable) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val l = lens ?: return note("No camera with RAW support found", error = true)
        val cam = CameraController(this, l, viewfinder) { msg ->
            runOnUiThread { note(msg, error = true); shooting = false; shutter.isEnabled = true }
        }
        camera = cam
        cam.open()
        // What this camera can do
        isoSteps = CaptureSettings.ISO_STEPS.filter { it in cam.isoRange.lower..cam.isoRange.upper }
        shutterSteps = CaptureSettings.SHUTTER_STEPS.map { (it * 1e9).toLong() }
            .filter { it in cam.exposureRange.lower..cam.exposureRange.upper }
        awbPresets = CaptureSettings.AWB_PRESETS.filter { it.first in cam.awbModes }
        evRange = cam.evThirdsRange()
        settings = sanitize(CaptureSettings.load(this))   // from the saved values, not the last lens's limits
        dialFor = null
        cam.onMeter = { runOnUiThread { showMeter(); if (open != null) syncDial() } }
        cam.apply(settings)
        refreshControls()
    }

    // ------------------------------------------------------------------ capture controls

    /** Keeps restored settings inside what this camera supports. */
    private fun sanitize(s: CaptureSettings): CaptureSettings {
        val cam = camera ?: return s
        val manual = cam.supportsManualSensor
        // A loaded film fixes the ISO at its box speed (or the nearest the sensor can do).
        val film = filmStock(s)
        if (film != null && manual) return sanitize(s.copy(film = null)).copy(film = film.id, isoManual = true,
            iso = nearest(isoSteps, film.iso))
        return s.copy(film = film?.id,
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
        if (name == "lens" && lenses.size < 2) { note("This phone has one RAW camera."); return }
        if (name == "flash") {
            if (cam == null || !cam.hasFlash) { note("This camera has no flash."); return }
            change(settings.copy(flash = !settings.flash)); return
        }
        if (name == "nd" && settings.film == null) { note("The ND filter goes on a loaded film. Load one first."); return }
        if (name == "nd" && settings.flash) { note("No ND with flash: the flash is metered at the shot."); return }
        if (name == "iso" && settings.film != null) {
            note("ISO is set by the film (${filmStock(settings)?.let { Lab.shortName(it.name) }}). Unload it to change the ISO."); return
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

    /**
     * The dial turned to step [p]. Focus, WB, ISO and shutter dials start with an Auto slot
     * (step 0), so their manual values are at p - 1.
     */
    private fun onSlider(p: Int) {
        val s = settings
        val m = p - 1
        if (open == "grid") {
            val g = FrameOverlayView.Grid.entries[p.coerceIn(0, FrameOverlayView.Grid.entries.size - 1)]
            overlay.grid = g
            getSharedPreferences("camera", MODE_PRIVATE).edit().putString("grid", g.name).apply()
            refreshControls(); return
        }
        if (open == "film") {
            val f = if (p == 0) null else films.getOrNull(p - 1)
            if (f?.id == s.film) return
            // Loading fixes the ISO; unloading gives it back to auto.
            change(if (f == null) s.copy(film = null, isoManual = false, ndStops = 0) else sanitize(s.copy(film = f.id)))
            if (f != null && camera?.supportsManualSensor == false) note("This camera can't fix the ISO; it stays on auto.")
            return
        }
        if (open == "lens") {
            val l = lenses.getOrNull(p) ?: return
            lens = l
            getSharedPreferences("camera", MODE_PRIVATE).edit().putString("lens", l.key).apply()
            refreshControls()
            // Reopen once the dial has settled, not on every step it passes.
            viewfinder.removeCallbacks(reopen)
            viewfinder.postDelayed(reopen, 350)
            return
        }
        change(when (open) {
            "focus" -> if (p == 0) s.copy(focusManual = false) else s.copy(focusManual = true, focusDiopters = focusAt(m))
            "wb" -> s.copy(awbMode = if (p == 0) android.hardware.camera2.CameraMetadata.CONTROL_AWB_MODE_AUTO
                else awbPresets[m.coerceIn(0, awbPresets.size - 1)].first)
            "iso" -> if (p == 0) s.copy(isoManual = false) else s.copy(isoManual = true, iso = isoSteps[m])
            "shutter" -> if (p == 0) s.copy(shutterManual = false) else s.copy(shutterManual = true, shutterNs = shutterSteps[m])
            "ev" -> s.copy(evThirds = evRange.first + p)
            "format" -> s.copy(format = FilmFormat.ALL[p.coerceIn(0, FilmFormat.ALL.size - 1)].id)
            "nd" -> s.copy(ndStops = p.coerceIn(0, CaptureSettings.ND_MAX))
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

    /** What auto is choosing now, for the readout of a dial on its Auto slot. */
    private fun autoReadout(o: String): String {
        val cam = camera
        val v = when (o) {
            "focus" -> cam?.liveFocusDiopters?.let { focusText(it) }
            "iso" -> (planned()?.iso ?: cam?.liveIso)?.let { "ISO $it" }
            "shutter" -> (planned()?.ns ?: cam?.liveExposureNs)?.let { CaptureSettings.shutterText(it) }
            else -> null
        }
        return if (v == null) "Auto" else "Auto · $v"
    }

    /** Sets up the dial's scale for control [o]: an Auto slot, then the manual values. */
    private fun setupDial(o: String) {
        dialFor = o
        val auto = { _: Int -> autoReadout(o) }
        when (o) {
            "format" -> dial.setScale(FilmFormat.ALL.size, 56f, { FilmFormat.ALL[it].label }, { true },
                { FilmFormat.ALL[it].readout })
            "film" -> dial.setScale(films.size + 1, 96f,
                { if (it == 0) "None" else Lab.shortName(films[it - 1].name) }, { true },
                { if (it == 0) "No film · choose the stock when developing" else "${films[it - 1].name} · ISO ${films[it - 1].iso}" })
            "nd" -> dial.setScale(CaptureSettings.ND_MAX + 1, 40f, { if (it == 0) "Off" else "$it" }, { true },
                { if (it == 0) "No ND filter" else "$it stop${if (it > 1) "s" else ""} · ND${1 shl it}" })
            "grid" -> dial.setScale(FrameOverlayView.Grid.entries.size, 72f, { FrameOverlayView.Grid.entries[it].label },
                { true }, { FrameOverlayView.Grid.entries[it].label })
            "lens" -> dial.setScale(lenses.size, 64f, { lenses[it].label }, { !lenses[it].crop }, { lenses[it].readout })
            "focus" -> {
                val labels = focusLabels()
                dial.setScale(focusSteps + 2, 8f, { labels[it - 1] }, { it == 0 || (it - 1) in labels },
                    { if (it == 0) auto(it) else focusText(focusAt(it - 1)) }, autoSlot = true)
            }
            "wb" -> dial.setScale(awbPresets.size + 1, 84f, { if (it == 0) null else awbPresets[it - 1].second }, { true },
                { if (it == 0) "Auto" else awbPresets[it - 1].second }, autoSlot = true)
            "iso" -> dial.setScale(isoSteps.size + 1, 16f,
                { if (it > 0 && wholeStop(isoSteps[it - 1].toDouble(), 100.0)) "${isoSteps[it - 1]}" else null },
                { it == 0 || wholeStop(isoSteps[it - 1].toDouble(), 100.0) },
                { if (it == 0) auto(it) else "ISO ${isoSteps[it - 1]}" }, autoSlot = true)
            "shutter" -> dial.setScale(shutterSteps.size + 1, 16f,
                { if (it > 0 && wholeStop(shutterSteps[it - 1].toDouble(), 1e9)) CaptureSettings.shutterText(shutterSteps[it - 1]) else null },
                { it == 0 || wholeStop(shutterSteps[it - 1].toDouble(), 1e9) },
                { if (it == 0) auto(it) else CaptureSettings.shutterText(shutterSteps[it - 1]) }, autoSlot = true)
            "ev" -> dial.setScale(evRange.last - evRange.first + 1, 18f,
                { val t = evRange.first + it; if (t % 3 == 0) (if (t > 0) "+${t / 3}" else "${t / 3}") else null },
                { (evRange.first + it) % 3 == 0 },
                { if (settings.isoManual && settings.shutterManual) "Not used in manual"
                  else CaptureSettings.evText((evRange.first + it) / 3.0) + " EV" })
        }
    }

    /** Puts the dial on the current setting (step 0 = Auto). */
    private fun syncDial() {
        val o = open ?: return
        if (dialFor != o) setupDial(o)
        val s = settings
        dial.dimmed = o == "ev" && s.isoManual && s.shutterManual
        dial.setValue(when (o) {
            "lens" -> lenses.indexOf(lens).coerceAtLeast(0)
            "format" -> FilmFormat.ALL.indexOf(FilmFormat.of(s.format))
            "film" -> 1 + films.indexOfFirst { it.id == s.film }   // -1 (none) -> 0
            "nd" -> s.ndStops
            "grid" -> overlay.grid.ordinal
            "focus" -> if (s.focusManual) 1 + focusIndex(s.focusDiopters) else 0
            "wb" -> 1 + awbPresets.indexOfFirst { it.first == s.awbMode }   // -1 (auto) -> 0
            "iso" -> if (s.isoManual) 1 + isoSteps.indexOf(s.iso).coerceAtLeast(0) else 0
            "shutter" -> if (s.shutterManual) 1 + shutterSteps.indexOf(s.shutterNs).coerceAtLeast(0) else 0
            else -> s.evThirds - evRange.first
        })
        dial.invalidate()   // live auto readouts
    }

    /** ISO and time the next shot will use, when ISO or shutter is manual. */
    private fun planned(): CameraController.Plan? =
        if (settings.autoExposure) null else camera?.let { runCatching { it.plan(settings) }.getOrNull() }

    private fun refreshControls() {
        val s = settings
        val fmt = FilmFormat.of(s.format)
        overlay.format = fmt
        setCtl("format", "Format", fmt.label, !fmt.native)
        val film = filmStock(s)
        setCtl("film", "Film", film?.let { Lab.shortName(it.name) } ?: "None", film != null)
        setCtl("nd", "ND", if (film == null || s.ndStops == 0) "Off" else "${s.ndStops}", film != null && s.ndStops > 0)
        setCtl("grid", "Grid", overlay.grid.label, overlay.grid != FrameOverlayView.Grid.OFF)
        lens.let { l -> setCtl("lens", "Lens", if (l == null) "—" else if (l.front) "Front" else "${l.equivMm}mm",
            l != null && l !== Lens.default(lenses)) }
        setCtl("focus", "Focus", if (s.focusManual) focusText(s.focusDiopters) else "A", s.focusManual)
        setCtl("wb", "WB", if (s.awbMode in awbPresets.map { it.first }) wbText(s.awbMode) else "A", s.awbMode in awbPresets.map { it.first })
        setCtl("iso", "ISO", if (s.isoManual) "${s.iso}" else "A", s.isoManual)
        setCtl("shutter", "Shutter", if (s.shutterManual) CaptureSettings.shutterText(s.shutterNs) else "A", s.shutterManual)
        setCtl("ev", "EV", if (s.isoManual && s.shutterManual) "—" else CaptureSettings.evText(s.ev.toDouble()), s.evThirds != 0)
        setCtl("flash", "Flash", if (s.flash) "On" else "Off", s.flash)
        val o = open
        panel.visibility = if (o == null) View.GONE else View.VISIBLE
        if (o != null) {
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
            meter.text = if (iso != null && ns != null) meterText(iso, ns, flash) else "Metering…"
            meterScale.ev = s.ev
            return
        }
        val p = planned() ?: run { meter.text = "Metering…"; meterScale.ev = null; return }
        meter.text = meterText(p.iso!!, p.ns!!, flash, low = cam.meterSource == CameraController.MeterSource.LOW,
            nd = p.ndEv.roundToInt(), ndClips = p.sensorOverEv > 0.2f)
        meterScale.ev = p.filmEv   // what the film gets, through the ND and after reciprocity failure
    }

    /**
     * "ISO 400  1/60" (plus "ND 3" with an ND filter on the film), with a shutter time too long to hand-hold in red. [low]: too dark for
     * the meter, which then shows the time for the most light it can't rule out, plus "LO",
     * like a meter's needle stuck at the bottom of its scale: the scene needs at least that.
     */
    private fun meterText(iso: Int, ns: Long, flash: String, low: Boolean = false, nd: Int = 0, ndClips: Boolean = false): CharSequence = SpannableStringBuilder().apply {
        append("ISO $iso  ")
        val st = length
        append(CaptureSettings.shutterText(ns))
        if (ns > SLOW_NS) setSpan(ForegroundColorSpan(0xFFE85A4A.toInt()), st, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        // The ND filter in stops; red when it is more than the sensor can take at its lowest
        // ISO (the ND is virtual: the sensor gets the unfiltered light), so the RAW may clip.
        if (nd > 0) {
            val n = length
            append("  ND $nd")
            if (ndClips) setSpan(ForegroundColorSpan(0xFFE85A4A.toInt()), n, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (low) {
            val lo = length
            append("  LO")
            setSpan(ForegroundColorSpan(0xFFE85A4A.toInt()), lo, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        append(flash)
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
        // A front camera faces the other way, so the phone's turn counts backwards.
        val rotation = if (cam.lens.front) (cam.sensorOrientation - deviceDeg + 360) % 360
            else (cam.sensorOrientation + deviceDeg) % 360
        val id = Negatives.newId()
        val format = settings.format
        val film = settings.film
        // The thumbnail shows the frame the format will develop.
        val thumb: Bitmap? = viewfinder.getBitmap(240, 320)?.let { b ->
            val r = overlay.frameRect(b.width.toFloat(), b.height.toFloat())
            if (FilmFormat.of(format).native) b
            else Bitmap.createBitmap(b, r.left.toInt(), r.top.toInt(),
                r.width().toInt().coerceIn(1, b.width), r.height().toInt().coerceIn(1, b.height))
        }
        // a quick blink of the viewfinder says the shot was taken
        viewfinder.animate().alpha(0.2f).setDuration(60).withEndAction { viewfinder.animate().alpha(1f).setDuration(220).start() }.start()
        // Only long exposures say anything while the shutter is open.
        if ((planned()?.ns ?: 0L) >= 500_000_000L) note("Exposing…", sticky = true)
        cam.capture { image, captureResult, shot ->
            try {
                val frame = RawFrame.from(image, captureResult, cam.chars, rotation, shot.offsetEv, format, film, shot.exposureNs)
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

    companion object {
        /** Slower than 1/30 s: hard to hand-hold, shown in red. */
        private const val SLOW_NS = 34_000_000L
    }
}
