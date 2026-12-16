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

/**
 * Camera2 with a RAW_SENSOR stream. The RAW frame is a single, untouched sensor
 * readout; the viewfinder preview is the only thing the Pixel pipeline processes.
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
            val req = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(preview)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            s.setRepeatingRequest(req.build(), null, handler)
        } catch (e: Exception) {
            // Closed underneath us (e.g. the screen was left while the session configured).
            if (!closed) onError("Viewfinder failed: ${e.message}")
        }
    }

    /** Shoots one RAW frame. The callback runs on the camera thread and must close the Image. */
    fun capture(cb: (Image, TotalCaptureResult) -> Unit) {
        if (closed) return onError("Camera closed")
        val d = device ?: return onError("Camera not open")
        val s = session ?: return onError("Camera not ready")
        val raw = rawReader ?: return onError("Camera not ready")
        synchronized(lock) { callback = cb }
        try { submitCapture(d, s, raw) } catch (e: Exception) {
            synchronized(lock) { callback = null }
            onError("Capture failed: ${e.message}")
        }
    }

    private fun submitCapture(d: CameraDevice, s: CameraCaptureSession, raw: ImageReader) {
        val req = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(raw.surface)
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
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
