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
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import android.view.TextureView
import java.util.concurrent.Executor
import kotlin.math.abs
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
    private val view: TextureView,
    private val onError: (String) -> Unit,
) {
    private val manager = ctx.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    lateinit var chars: CameraCharacteristics; private set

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
    val isoRange get() = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)!!
    val exposureRange get() = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)!!
    /** Closest focus in diopters; 0 means fixed focus. */
    val minFocusDiopters: Float get() = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    val hasFlash: Boolean get() = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
    val awbModes: IntArray get() = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf()
    val supportsManualSensor: Boolean get() = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
        ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
    private val compStep: Double get() = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toDouble() ?: (1 / 3.0)

    /** AE compensation index for [s] (clamped to the camera's range). */
    private fun compIndex(s: CaptureSettings): Int {
        if (s.isoManual && s.shutterManual) return 0
        val r = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: return 0
        return (s.ev / compStep).roundToInt().coerceIn(r.lower, r.upper)
    }

    fun isInitialized() = ::chars.isInitialized

    /** EV compensation range in 1/3 stops (the camera's AE compensation range, at most +-3). */
    fun evThirdsRange(): IntRange {
        val r = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: return 0..0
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
     * Exposure for a shot with [s]: null ISO/time means auto exposure. Throws if a manual mode
     * needs the meter and no viewfinder frame has arrived yet.
     */
    fun plan(s: CaptureSettings): Triple<Int?, Long?, Float> {
        if (s.autoExposure) return Triple(null, null, (compIndex(s) * compStep).toFloat())
        val ref = meterRef ?: throw IllegalStateException("The meter has no reading yet")
        val target = ref * 2.0.pow(if (s.isoManual && s.shutterManual) 0.0 else s.ev.toDouble())
        val iso: Int; val ns: Long
        when {
            s.isoManual && s.shutterManual -> { iso = s.iso; ns = s.shutterNs }
            s.isoManual -> { iso = s.iso; ns = (target / iso * 1e9).roundToLong() }
            else -> { ns = s.shutterNs; iso = (target / (ns / 1e9)).roundToInt() }
        }
        val isoC = iso.coerceIn(isoRange.lower, isoRange.upper)
        val nsC = ns.coerceIn(exposureRange.lower, exposureRange.upper)
        val offset = CaptureSettings.log2(isoC * (nsC / 1e9) / ref)
        return Triple(isoC, nsC, offset.toFloat())
    }

    /** Focus, white balance and AE compensation shared by the viewfinder and the shot. */
    private fun CaptureRequest.Builder.common(s: CaptureSettings) {
        if (s.focusManual && minFocusDiopters > 0f) {
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            set(CaptureRequest.LENS_FOCUS_DISTANCE, s.focusDiopters.coerceIn(0f, minFocusDiopters))
        } else set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        set(CaptureRequest.CONTROL_AWB_MODE, if (s.awbMode in awbModes) s.awbMode else CaptureRequest.CONTROL_AWB_MODE_AUTO)
        set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, compIndex(s))
    }

    private var meterAt = 0L          // camera thread: when meterRef was last read
    private var previewComp = 0       // camera thread: AE compensation the viewfinder runs with
    private var previewCompAt = 0L

    /**
     * AE compensation for the viewfinder, so it shows the shot's brightness: the EV
     * compensation in auto exposure, otherwise the manual shot's offset from auto (clamped to
     * the camera's compensation range; the meter scale shows the rest).
     */
    private fun viewfinderComp(s: CaptureSettings): Int {
        if (s.autoExposure) return compIndex(s)
        val off = try { plan(s).third } catch (e: Exception) { return previewComp }
        val r = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: return 0
        return (off / compStep).roundToInt().coerceIn(r.lower, r.upper)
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
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            val ns = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val comp = result.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION) ?: 0
            val ae = result.get(CaptureResult.CONTROL_AE_STATE)
            if (iso != null && ns != null && ns > 0) {
                liveIso = iso; liveExposureNs = ns
                liveFocusDiopters = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
                // The meter reads only settled AE (or at least once a second): while AE is
                // still moving after a compensation change, ISO x time doesn't match it yet.
                val now = System.nanoTime()
                val settled = ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                    ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED || ae == CaptureResult.CONTROL_AE_STATE_LOCKED
                if (meterRef == null || settled || now - meterAt > 1_000_000_000L) {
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
    val sensorOrientation: Int get() = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    var rawSize: Size = Size(4, 3); private set

    /**
     * Set by [close] on the UI thread. Camera callbacks can still arrive afterwards (a camera
     * that finishes opening, a session that finishes configuring): they check this and
     * close what they get instead of using it.
     */
    @Volatile private var closed = false
    /** openCamera() was called and neither onOpened nor onError has arrived yet. */
    @Volatile private var opening = false
    private var quitWhenClosed = false   // camera thread

    @Volatile private var device: CameraDevice? = null
    @Volatile private var session: CameraCaptureSession? = null
    @Volatile private var rawReader: ImageReader? = null
    @Volatile private var previewSurface: Surface? = null

    private val lock = Any()
    private var callback: ((Image, TotalCaptureResult) -> Unit)? = null
    private var pendingImage: Image? = null
    private var pendingResult: TotalCaptureResult? = null

    private fun pickCamera(): String? {
        var best: String? = null; var bestArea = 0L
        for (id in manager.cameraIdList) {
            val c = manager.getCameraCharacteristics(id)
            if (c.get(CameraCharacteristics.LENS_FACING) != CameraMetadata.LENS_FACING_BACK) continue
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: continue
            if (!caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)) continue
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
            val area = map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxOfOrNull { it.width.toLong() * it.height } ?: continue
            // the main (wide) camera is listed first; take it unless something is much bigger
            if (best == null || area > bestArea * 2) { best = id; bestArea = area; chars = c }
        }
        return best
    }

    @SuppressLint("MissingPermission")
    fun open() {
        val id = pickCamera() ?: return onError("No back camera with RAW support found")
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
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
        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) {
                opening = false
                if (closed) { d.close(); maybeQuit(); return }
                device = d; startSession()
            }
            override fun onDisconnected(d: CameraDevice) { opening = false; d.close(); device = null; maybeQuit() }
            override fun onError(d: CameraDevice, error: Int) {
                opening = false; d.close(); device = null
                if (!closed) onError("Camera error $error")
                maybeQuit()
            }
        }, handler)
    }

    /** Camera thread. */
    private fun startSession() {
        val d = device ?: return
        val preview = previewSurface; val raw = rawReader
        if (closed || preview == null || raw == null) return
        val outputs = listOf(OutputConfiguration(preview), OutputConfiguration(raw.surface))
        val cfg = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (closed) { s.close(); return }
                    session = s; startPreview()
                }
                override fun onConfigureFailed(s: CameraCaptureSession) { if (!closed) onError("Could not configure RAW session") }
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
        d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(preview)
            val s = settings
            common(s)
            previewComp = viewfinderComp(s); previewCompAt = System.nanoTime()
            set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, previewComp)
            set(CaptureRequest.CONTROL_AE_MODE,
                if (s.flash && s.autoExposure && hasFlash) CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                else CaptureRequest.CONTROL_AE_MODE_ON)
        }

    /** Shoots one RAW frame. The callback runs on the camera thread and must close the Image. */
    fun capture(cb: (Image, TotalCaptureResult, Shot) -> Unit) {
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
                val shotIso = planned.first; val shotNs = planned.second
                synchronized(lock) {
                    callback = { img, res ->
                        val iso = res.get(CaptureResult.SENSOR_SENSITIVITY) ?: shotIso ?: 0
                        val ns = res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: shotNs ?: 0L
                        cb(img, res, Shot(iso, ns, planned.third, flash))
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
                        set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START)
                    }.build(), null, handler)
                    val mine = precapture
                    handler.postDelayed({ if (precapture === mine) { precapture = null; mine?.invoke() } }, 2000)
                } catch (e: Exception) { precapture = null; onError("Flash metering failed: ${e.message}") }
            } else go()
        }
    }

    private fun submitCapture(
        d: CameraDevice, s: CameraCaptureSession, raw: ImageReader,
        cs: CaptureSettings, planned: Triple<Int?, Long?, Float>, flash: Boolean,
    ) {
        val req = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(raw.surface)
            common(cs)
            val iso = planned.first; val ns = planned.second
            if (iso == null || ns == null) {
                set(CaptureRequest.CONTROL_AE_MODE,
                    if (flash) CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH else CaptureRequest.CONTROL_AE_MODE_ON)
            } else {
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                set(CaptureRequest.SENSOR_EXPOSURE_TIME, ns)
                set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(ns, 33_333_333L))
                set(CaptureRequest.FLASH_MODE, if (flash) CaptureRequest.FLASH_MODE_SINGLE else CaptureRequest.FLASH_MODE_OFF)
            }
            val lsm = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES)
            if (lsm?.contains(CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON) == true)
                set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
            val nr = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
            if (nr?.contains(CameraMetadata.NOISE_REDUCTION_MODE_OFF) == true)
                set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
        }
        s.capture(req.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                synchronized(lock) { pendingResult = result; deliver() }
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
     */
    fun shutdown() {
        close()
        handler.post { quitWhenClosed = true; maybeQuit() }
    }

    private fun maybeQuit() { if (quitWhenClosed && !opening) thread.quitSafely() }
}
