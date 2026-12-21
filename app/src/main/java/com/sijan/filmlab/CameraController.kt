package com.sijan.filmlab

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import android.view.TextureView
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Camera2 with a RAW_SENSOR stream. The RAW frame is a single, untouched sensor
 * readout; the viewfinder preview is the only thing the Pixel pipeline processes.
 *
 * Exposure: the viewfinder always runs auto exposure, with AE compensation set so it shows
 * the shot's brightness: the EV compensation, or a manual shot's offset from auto. Its ISO x exposure time, with the compensation taken out, is the meter
 * reference ([meterRef]). A shot with manual ISO and/or shutter computes the other value
 * from it (priority modes) and reports how far it is from auto ([Shot.offsetEv]), which the
 * darkroom applies so the developed picture keeps that exposure choice.
 */
class CameraController(
    ctx: Context,
    val lens: Lens,
    private val view: TextureView,
    private val onError: (String) -> Unit,
) {
    private val manager = ctx.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    /** The sensor's characteristics: for a physical camera, its own (calibration, sizes, ranges). */
    val chars: CameraCharacteristics = lens.chars
    private val physicalId = lens.physicalId
    /** Request keys the logical camera lets a physical camera have its own value for. */
    private val physicalKeys: Set<CaptureRequest.Key<*>> =
        if (physicalId != null) lens.logical.availablePhysicalCameraRequestKeys.toSet() else emptySet()

    /** A characteristic of the sensor, else of the logical camera it belongs to. */
    private fun <T> char(key: CameraCharacteristics.Key<T>): T? = chars.get(key) ?: lens.logical.get(key)

    /** Sets [key] for the logical camera and, if it can have its own, for the physical one. */
    private fun <T> CaptureRequest.Builder.put(key: CaptureRequest.Key<T>, v: T) {
        set(key, v)
        if (physicalId != null && key in physicalKeys) setPhysicalCameraKey(key, v, physicalId)
    }

    /** The physical camera's own result when shooting through one, else [r]. */
    private fun sensorResult(r: TotalCaptureResult): CaptureResult =
        physicalId?.let { r.physicalCameraResults[it] } ?: r

    private fun newRequest(d: CameraDevice, template: Int) =
        if (physicalId != null) d.createCaptureRequest(template, setOf(physicalId)) else d.createCaptureRequest(template)

    /** What a capture did: the exposure it used and its offset from auto exposure, in stops. */
    class Shot(val iso: Int, val exposureNs: Long, val offsetEv: Float, val flash: Boolean)

    @Volatile var settings = CaptureSettings(); private set
    /** ISO x seconds the auto exposure would use at 0 EV, from the latest viewfinder frame. */
    @Volatile var meterRef: Double? = null; private set
    /** The viewfinder's current auto-exposure ISO and exposure time. */
    @Volatile var liveIso: Int? = null; private set
    @Volatile var liveExposureNs: Long? = null; private set
    /** Where autofocus has the lens, in diopters. */
    @Volatile var liveFocusDiopters: Float? = null; private set
    /** Called on the camera thread with each new meter reference. */
    @Volatile var onMeter: ((Double) -> Unit)? = null
    private var precapture: (() -> Unit)? = null      // camera thread: runs when the AE precapture ends
    private var precaptureSeen = false                // camera thread

    // capabilities, valid after open()
    val isoRange get() = char(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)!!
    val exposureRange get() = char(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)!!
    /** Closest focus in diopters; 0 means fixed focus. */
    val minFocusDiopters: Float get() = char(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    val hasFlash: Boolean get() = char(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
    val awbModes: IntArray get() = char(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf()
    val supportsManualSensor: Boolean get() = char(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
        ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
    private val compStep: Double get() = char(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toDouble() ?: (1 / 3.0)

    /** AE compensation index for [s] (clamped to the camera's range). */
    private fun compIndex(s: CaptureSettings): Int {
        if (s.isoManual && s.shutterManual) return 0
        val r = char(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: return 0
        return (s.ev / compStep).roundToInt().coerceIn(r.lower, r.upper)
    }

    /** EV compensation range in 1/3 stops (the camera's AE compensation range, at most +-3). */
    fun evThirdsRange(): IntRange {
        val r = char(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: return 0..0
        val lo = maxOf(-9, kotlin.math.ceil(r.lower * compStep * 3 - 1e-6).toInt())
        val hi = minOf(9, kotlin.math.floor(r.upper * compStep * 3 + 1e-6).toInt())
        return lo..hi
    }

    /** UI thread: new settings take effect in the viewfinder now and in the next shot. */
    fun apply(s: CaptureSettings) {
        settings = s
        handler.post { startPreview() }
    }

    /**
     * A shot's exposure: [iso] and [ns] (null in auto exposure), [offsetEv], the stops the
     * sensor gets away from auto exposure (it becomes the negative's captureEv), and [filmEv],
     * the stops the loaded film gets: [offsetEv] less its reciprocity failure at [ns]. Without
     * a film, or within the film's reciprocity range, the two are equal.
     */
    class Plan(val iso: Int?, val ns: Long?, val offsetEv: Float, val filmEv: Float)

    /**
     * Exposure for a shot with [s]. With a film loaded and the shutter on auto, the metered
     * time is lengthened for the film's reciprocity failure, then snapped to the shutter
     * scale; a manual time is used as set, and [Plan.filmEv] shows what the film loses.
     * Throws if a manual mode needs the meter and no viewfinder frame has arrived yet.
     */
    fun plan(s: CaptureSettings): Plan {
        if (s.autoExposure) return (compIndex(s) * compStep).toFloat().let { Plan(null, null, it, it) }
        val ref = meterRef ?: throw IllegalStateException("The meter has no reading yet")
        val target = ref * 2.0.pow(if (s.isoManual && s.shutterManual) 0.0 else s.ev.toDouble())
        val rec = s.film?.let { id -> Lab.stocks.firstOrNull { it.id == id } }?.reciprocity
        val iso: Int; val ns: Long
        when {
            s.isoManual && s.shutterManual -> { iso = s.iso; ns = s.shutterNs }
            s.isoManual -> { iso = s.iso; ns = snapShutter((target / iso).let { rec?.corrected(it) ?: it }) }
            else -> { ns = s.shutterNs; iso = (target / (ns / 1e9)).roundToInt() }
        }
        val isoC = iso.coerceIn(isoRange.lower, isoRange.upper)
        val nsC = ns.coerceIn(exposureRange.lower, exposureRange.upper)
        val offset = CaptureSettings.log2(isoC * (nsC / 1e9) / ref)
        val loss = rec?.lossEv(nsC / 1e9) ?: 0.0
        return Plan(isoC, nsC, offset.toFloat(), (offset - loss).toFloat())
    }

    /**
     * The metered time [sec] rounded, in stops, to the nearest speed on the 1/3-stop shutter
     * scale ([CaptureSettings.SHUTTER_STEPS]) that this sensor can do, as a meter's needle is
     * read against a shutter dial. The rounding (at most 1/6 stop) shows in [plan]'s offset,
     * so the develop keeps the exposure actually taken.
     */
    private fun snapShutter(sec: Double): Long {
        val r = exposureRange
        val steps = CaptureSettings.SHUTTER_STEPS.map { (it * 1e9).toLong() }.filter { it in r.lower..r.upper }
        if (steps.isEmpty() || sec <= 0) return (sec * 1e9).roundToLong()
        val l = CaptureSettings.log2(sec * 1e9)
        return steps.minBy { abs(CaptureSettings.log2(it.toDouble()) - l) }
    }

    /** Focus, white balance and AE compensation shared by the viewfinder and the shot. */
    private fun CaptureRequest.Builder.common(s: CaptureSettings) {
        if (s.focusManual && minFocusDiopters > 0f) {
            put(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            put(CaptureRequest.LENS_FOCUS_DISTANCE, s.focusDiopters.coerceIn(0f, minFocusDiopters))
        } else put(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        put(CaptureRequest.CONTROL_AWB_MODE, if (s.awbMode in awbModes) s.awbMode else CaptureRequest.CONTROL_AWB_MODE_AUTO)
        put(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, compIndex(s))
    }

    private var meterAt = 0L          // camera thread: when meterRef was last read
    private var previewComp = 0       // camera thread: AE compensation the viewfinder runs with
    private var previewCompAt = 0L

    /**
     * AE compensation for the viewfinder, so it shows the shot's brightness: the EV
     * compensation in auto exposure, otherwise the manual shot's offset from auto as the film
     * sees it, after reciprocity failure. In manual it is never above 0: the Pixel applies
     * positive compensation after the sensor (measured 2026-12-21: +3 EV moved the preview's
     * ISO x time by +0.3 stop, -2 EV by -2.1), so frames brighter than auto would make the
     * meter read the scene that much darker. A shot brighter than auto shows on the meter
     * scale only, as does an offset past the camera's compensation range.
     */
    private fun viewfinderComp(s: CaptureSettings): Int {
        if (s.autoExposure) return compIndex(s)
        val off = try { plan(s).filmEv } catch (e: Exception) { return previewComp }
        val r = char(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: return 0
        return (off / compStep).roundToInt().coerceIn(r.lower, 0)
    }

    /** Camera thread: in manual exposure, re-aim the viewfinder when the scene's light changes. */
    private fun followExposure() {
        val s = settings
        if (s.autoExposure || closed) return
        val now = System.nanoTime()
        if (now - previewCompAt < 500_000_000L) return
        if (abs(viewfinderComp(s) - previewComp) * compStep >= 0.3) startPreview()
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
            val sr = sensorResult(result)
            val iso = sr.get(CaptureResult.SENSOR_SENSITIVITY) ?: result.get(CaptureResult.SENSOR_SENSITIVITY)
            val ns = sr.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val comp = result.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION) ?: 0
            val ae = result.get(CaptureResult.CONTROL_AE_STATE)
            if (iso != null && ns != null && ns > 0) {
                liveIso = iso; liveExposureNs = ns
                liveFocusDiopters = sr.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: result.get(CaptureResult.LENS_FOCUS_DISTANCE)
                // The meter reads only settled AE (or at least once a second): while AE is
                // still moving after a compensation change, ISO x time doesn't match it yet.
                val now = System.nanoTime()
                val settled = ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                    ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED || ae == CaptureResult.CONTROL_AE_STATE_LOCKED
                // Only frames at or below auto: positive compensation doesn't reach the sensor
                // (see viewfinderComp), so their ISO x time says nothing about the light.
                if (comp <= 0 && (meterRef == null || settled || now - meterAt > 1_000_000_000L)) {
                    val ref = iso * (ns / 1e9) / 2.0.pow(comp * compStep)
                    meterRef = ref; meterAt = now; onMeter?.invoke(ref)
                    if (settled) followExposure()
                }
            }
            val p = precapture ?: return
            if (ae == CaptureResult.CONTROL_AE_STATE_PRECAPTURE) precaptureSeen = true
            else if (precaptureSeen && (ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                        ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED || ae == CaptureResult.CONTROL_AE_STATE_LOCKED)) {
                precapture = null; p()
            }
        }
    }
    val sensorOrientation: Int get() = char(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    var rawSize: Size = Size(4, 3); private set

    /**
     * Set by [close] on the UI thread. Camera callbacks can still arrive afterwards (a camera
     * that finishes opening, a session that finishes configuring): they check this and
     * close what they get instead of using it.
     */
    @Volatile private var closed = false
    /** openCamera() was called and neither onOpened nor onError has arrived yet. */
    @Volatile private var opening = false
    /** A device was opened and its onClosed hasn't arrived yet. Camera thread. */
    private var deviceAlive = false
    private var quitWhenClosed = false   // camera thread
    private var afterShutdown: (() -> Unit)? = null   // camera thread

    @Volatile private var device: CameraDevice? = null
    @Volatile private var session: CameraCaptureSession? = null
    @Volatile private var rawReader: ImageReader? = null
    @Volatile private var previewSurface: Surface? = null

    private val lock = Any()
    private var callback: ((Image, CaptureResult) -> Unit)? = null
    private var pendingImage: Image? = null
    private var pendingResult: CaptureResult? = null

    @SuppressLint("MissingPermission")
    fun open() {
        val map = char(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        rawSize = map.getOutputSizes(ImageFormat.RAW_SENSOR).maxBy { it.width.toLong() * it.height }
        rawReader = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 2).apply {
            setOnImageAvailableListener({ r ->
                val img = r.acquireNextImage() ?: return@setOnImageAvailableListener
                synchronized(lock) { pendingImage = img; deliver() }
            }, handler)
        }
        val aspect = rawSize.width.toFloat() / rawSize.height
        val prev = map.getOutputSizes(SurfaceTexture::class.java)
            .filter { abs(it.width.toFloat() / it.height - aspect) < 0.02f && it.width <= 1920 }
            .maxByOrNull { it.width * it.height } ?: Size(1440, 1080)
        val st = view.surfaceTexture ?: return onError("Viewfinder not ready")
        st.setDefaultBufferSize(prev.width, prev.height)
        previewSurface = Surface(st)

        opening = true
        try {
            manager.openCamera(lens.cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    opening = false; deviceAlive = true
                    if (closed) { d.close(); return }
                    device = d; startSession()
                }
                override fun onClosed(d: CameraDevice) { deviceAlive = false; maybeQuit() }
                override fun onDisconnected(d: CameraDevice) { opening = false; deviceAlive = true; d.close(); device = null }
                override fun onError(d: CameraDevice, error: Int) {
                    opening = false; deviceAlive = true; d.close(); device = null
                    if (!closed) onError("Camera error $error")
                }
            }, handler)
        } catch (e: Exception) {
            opening = false
            onError("Could not open the camera: ${e.message}")
        }
    }

    /** Camera thread. */
    private fun startSession() {
        val d = device ?: return
        val preview = previewSurface; val raw = rawReader
        if (closed || preview == null || raw == null) return
        val outputs = listOf(OutputConfiguration(preview), OutputConfiguration(raw.surface))
        if (physicalId != null) outputs.forEach { it.setPhysicalCameraId(physicalId) }
        val cfg = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (closed) { s.close(); return }
                    session = s; startPreview()
                }
                override fun onConfigureFailed(s: CameraCaptureSession) { if (!closed) onError("This lens can't stream RAW") }
            })
        try { d.createCaptureSession(cfg) } catch (e: Exception) { if (!closed) onError("Could not start the camera: ${e.message}") }
    }

    /** Camera thread. */
    private fun startPreview() {
        val d = device ?: return; val s = session ?: return; val preview = previewSurface ?: return
        if (closed) return
        try {
            s.setRepeatingRequest(previewRequest(d, preview).build(), previewCallback, handler)
        } catch (e: Exception) {
            // Closed underneath us (e.g. the screen was left while the session configured).
            if (!closed) onError("Viewfinder failed: ${e.message}")
        }
    }

    /** Auto exposure always; with flash on in auto exposure it meters for the flash. */
    private fun previewRequest(d: CameraDevice, preview: Surface) =
        newRequest(d, CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(preview)
            val s = settings
            common(s)
            previewComp = viewfinderComp(s); previewCompAt = System.nanoTime()
            put(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, previewComp)
            put(CaptureRequest.CONTROL_AE_MODE,
                if (s.flash && s.autoExposure && hasFlash) CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                else CaptureRequest.CONTROL_AE_MODE_ON)
        }

    /** Shoots one RAW frame. The callback runs on the camera thread and must close the Image. */
    fun capture(cb: (Image, CaptureResult, Shot) -> Unit) {
        if (closed) return onError("Camera closed")
        val s = settings
        val planned = try { plan(s) } catch (e: Exception) { return onError("${e.message}. Wait a moment and try again.") }
        handler.post {
            val d = device ?: return@post onError("Camera not open")
            val ses = session ?: return@post onError("Camera not ready")
            val raw = rawReader ?: return@post onError("Camera not ready")
            val preview = previewSurface ?: return@post onError("Camera not ready")
            val flash = s.flash && hasFlash
            fun go() {
                if (closed) return
                val shotIso = planned.iso; val shotNs = planned.ns
                synchronized(lock) {
                    callback = { img, res ->
                        val iso = res.get(CaptureResult.SENSOR_SENSITIVITY) ?: shotIso ?: 0
                        val ns = res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: shotNs ?: 0L
                        cb(img, res, Shot(iso, ns, planned.offsetEv, flash))
                    }
                }
                try { submitCapture(d, ses, raw, s, planned, flash) } catch (e: Exception) {
                    synchronized(lock) { callback = null }
                    onError("Capture failed: ${e.message}")
                }
            }
            if (flash && s.autoExposure) {
                // Pre-flash metering: trigger the AE precapture and shoot when it settles.
                try {
                    precaptureSeen = false
                    precapture = { go() }
                    ses.capture(previewRequest(d, preview).apply {
                        put(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START)
                    }.build(), null, handler)
                    val mine = precapture
                    handler.postDelayed({ if (precapture === mine) { precapture = null; mine?.invoke() } }, 2000)
                } catch (e: Exception) { precapture = null; onError("Flash metering failed: ${e.message}") }
            } else go()
        }
    }

    private fun submitCapture(
        d: CameraDevice, s: CameraCaptureSession, raw: ImageReader,
        cs: CaptureSettings, planned: Plan, flash: Boolean,
    ) {
        val req = newRequest(d, CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(raw.surface)
            common(cs)
            val iso = planned.iso; val ns = planned.ns
            if (iso == null || ns == null) {
                put(CaptureRequest.CONTROL_AE_MODE,
                    if (flash) CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH else CaptureRequest.CONTROL_AE_MODE_ON)
            } else {
                put(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                put(CaptureRequest.SENSOR_SENSITIVITY, iso)
                put(CaptureRequest.SENSOR_EXPOSURE_TIME, ns)
                put(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(ns, 33_333_333L))
                put(CaptureRequest.FLASH_MODE, if (flash) CaptureRequest.FLASH_MODE_SINGLE else CaptureRequest.FLASH_MODE_OFF)
            }
            val lsm = char(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES)
            if (lsm?.contains(CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON) == true)
                put(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
            val nr = char(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
            if (nr?.contains(CameraMetadata.NOISE_REDUCTION_MODE_OFF) == true)
                put(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
        }
        s.capture(req.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                synchronized(lock) { pendingResult = sensorResult(result); deliver() }
                if (flash) startPreview()   // leave the flash metering state
            }
            override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
                synchronized(lock) { callback = null }
                onError("Capture failed (${f.reason})")
            }
        }, handler)
    }

    private fun deliver() {
        val img = pendingImage ?: return
        val res = pendingResult ?: return
        pendingImage = null; pendingResult = null
        val cb = callback; callback = null
        if (cb != null) cb(img, res) else img.close()
    }

    /** Closes the camera. Safe to call at any point, even while it is still opening. */
    fun close() {
        closed = true
        handler.post {
            session?.close(); session = null
            device?.close(); device = null
            rawReader?.close(); rawReader = null
            previewSurface?.release(); previewSurface = null
        }
    }

    /**
     * Closes the camera and stops its thread. If the camera is still opening, the thread waits
     * for onOpened/onError so the late device gets closed instead of leaking (and staying on).
     * [then] runs on the camera thread once the device is fully closed, so another camera
     * can be opened on the same viewfinder.
     */
    fun shutdown(then: (() -> Unit)? = null) {
        close()
        handler.post { quitWhenClosed = true; afterShutdown = then; maybeQuit() }
        // A device that dies without an onClosed must not keep the next camera from opening.
        handler.postDelayed({ if (deviceAlive) { deviceAlive = false; maybeQuit() } }, 3000)
    }

    private fun maybeQuit() {
        if (!quitWhenClosed || opening || deviceAlive) return
        afterShutdown?.invoke(); afterShutdown = null
        thread.quitSafely()
    }
}

/**
 * A camera the app can shoot RAW with: a camera id, or one physical camera of a logical
 * multi-camera (on a Pixel the back cameras are all physical cameras of logical camera 0, and
 * only reachable that way). [chars] are the sensor's own; [logical] the camera that is opened.
 */
class Lens(
    val cameraId: String,
    val physicalId: String?,
    val chars: CameraCharacteristics,
    val logical: CameraCharacteristics,
) {
    /** Stable id, saved in the "camera" preferences. */
    val key: String get() = if (physicalId == null) cameraId else "$cameraId/$physicalId"
    val front: Boolean get() = (chars.get(CameraCharacteristics.LENS_FACING)
        ?: logical.get(CameraCharacteristics.LENS_FACING)) == CameraMetadata.LENS_FACING_FRONT
    val focalMm: Float = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
    /** Sensor diagonal in mm (0 if unknown). */
    val sensorMm: Float = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.let { hypot(it.width, it.height) } ?: 0f
    /** 35 mm-equivalent focal length, by the diagonal (43.27 mm). */
    val equivMm: Int = if (sensorMm > 0f) (focalMm * 43.27f / sensorMm).roundToInt() else 0
    /** Same lens as another, read from the middle of its sensor (e.g. the 2x mode of the main camera). */
    var crop = false; private set

    /** Short label for the dial. */
    val label: String get() = if (front) "Front" else "$equivMm"
    /** What the dial prints under the mark. */
    val readout: String get() = (if (front) "Front · " else "") + "$equivMm mm" + (if (crop) " · crop" else "")

    companion object {
        private fun rawCapable(c: CameraCharacteristics): Boolean {
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return false
            if (!caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)) return false
            val cfa = c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: return false
            if (cfa !in 0..3) return false   // RGGB, GRBG, GBRG, BGGR only
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return false
            return !map.getOutputSizes(ImageFormat.RAW_SENSOR).isNullOrEmpty()
        }

        /**
         * Every RAW lens: back lenses from widest to longest, then front. Crops of the same
         * lens are kept only when they are a real step longer (at least 1.5x); the small
         * crops some front cameras list are left out.
         */
        fun list(manager: CameraManager): List<Lens> {
            val out = ArrayList<Lens>()
            val seen = HashSet<String>()
            for (id in manager.cameraIdList) {
                val c = try { manager.getCameraCharacteristics(id) } catch (e: Exception) { continue }
                if (c.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_EXTERNAL) continue
                if (id in seen) continue
                val logicalMulti = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                    ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) == true
                val phys = if (logicalMulti) c.physicalCameraIds.mapNotNull { p ->
                    if (p in seen) return@mapNotNull null
                    val pc = try { manager.getCameraCharacteristics(p) } catch (e: Exception) { return@mapNotNull null }
                    if (rawCapable(pc)) Lens(id, p, pc, c) else null
                } else emptyList()
                if (phys.isNotEmpty()) { out += phys; phys.forEach { seen += it.physicalId!! } }
                else if (rawCapable(c)) out += Lens(id, null, c, c)
                seen += id
            }
            // Same focal length on the same side: the largest sensor is the lens, the others crops of it.
            val keep = out.filter { l ->
                val base = out.filter { it.front == l.front && abs(it.focalMm - l.focalMm) < 0.05f }.maxBy { it.sensorMm }
                if (base === l) true else { l.crop = true; l.equivMm >= base.equivMm * 1.5f }
            }
            return keep.sortedWith(compareBy({ it.front }, { it.equivMm }))
        }

        /** The main camera: the back lens with the largest sensor. */
        fun default(lenses: List<Lens>): Lens? =
            lenses.filter { !it.front && !it.crop }.maxByOrNull { it.sensorMm } ?: lenses.firstOrNull()
    }
}
