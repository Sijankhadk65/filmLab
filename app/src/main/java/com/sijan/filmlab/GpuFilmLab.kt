package com.sijan.filmlab

import android.content.Context
import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLES31
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.min

/**
 * The darkroom. Off-screen OpenGL ES 3.1 compute pipeline:
 *   normalize -> demosaic -> chroma denoise -> halation -> expose -> grain -> optics blur -> print
 * Spectral stocks (measured data, see [Spectral]) swap two stages:
 *   expose -> expose_spectral + DIR-coupler blur + couple;  print -> print_spectral
 * Must be created and used on a single thread.
 */
class GpuFilmLab(private val ctx: Context) {
    private lateinit var display: EGLDisplay
    private lateinit var context: EGLContext
    private lateinit var surface: EGLSurface
    private val progs = HashMap<String, Int>()
    private companion object {
        const val READ_ONLY = 0x88B8; const val WRITE_ONLY = 0x88B9
        /** Demosaicing averages and correlates the channels: measured chroma noise is ~0.55x
         *  what the per-pixel noise profile predicts (MHC 0.53, the desktop's AHD 0.56); luma
         *  matches. Same constant in desktop/filmsim.py. */
        const val CHROMA_DEMOSAIC = 0.55f
        val LUM = floatArrayOf(0.2126f, 0.7152f, 0.0722f)

        /** Inverse of a row-major 3x3, or null if it is singular. */
        fun invert3(m: FloatArray): FloatArray? {
            val a = m.map { it.toDouble() }
            val c00 = a[4] * a[8] - a[5] * a[7]; val c01 = a[5] * a[6] - a[3] * a[8]; val c02 = a[3] * a[7] - a[4] * a[6]
            val det = a[0] * c00 + a[1] * c01 + a[2] * c02
            if (kotlin.math.abs(det) < 1e-9) return null
            val r = doubleArrayOf(
                c00, a[2] * a[7] - a[1] * a[8], a[1] * a[5] - a[2] * a[4],
                c01, a[0] * a[8] - a[2] * a[6], a[2] * a[3] - a[0] * a[5],
                c02, a[1] * a[6] - a[0] * a[7], a[0] * a[4] - a[1] * a[3],
            )
            return FloatArray(9) { (r[it] / det).toFloat() }
        }

        /** For rgb = ccm * cam with independent noise per camera channel: the weights w with
         *  var(Y) = sum w_k var(cam_k), and the same for the chroma rgb - Y (r, g, b summed). */
        fun noiseWeights(ccm: FloatArray): Pair<FloatArray, FloatArray> {
            val ty = FloatArray(3) { k -> (0 until 3).sumOf { r -> (LUM[r] * ccm[r * 3 + k]).toDouble() }.toFloat() }
            val luma = FloatArray(3) { ty[it] * ty[it] }
            val chroma = FloatArray(3) { k -> (0 until 3).sumOf { r -> (ccm[r * 3 + k] - ty[k]).toDouble().let { it * it } }.toFloat() }
            return luma to chroma
        }
    }

    class Result(val bitmap: Bitmap, val grains: Double, val seconds: Double)

    fun init() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2)
        check(EGL14.eglInitialize(display, v, 0, v, 1)) { "eglInitialize failed" }
        val attribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, 0x40 /* EGL_OPENGL_ES3_BIT_KHR */,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        check(EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, n, 0) && n[0] > 0) { "No ES3 EGL config" }
        context = EGL14.eglCreateContext(
            display, configs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0
        )
        surface = EGL14.eglCreatePbufferSurface(display, configs[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "eglMakeCurrent failed" }
        for (name in listOf("normalize", "demosaic", "halation", "blur", "expose", "grain", "print",
                "expose_spectral", "couple", "print_spectral",
                "chroma_sigma", "chroma_guide", "chroma_denoise", "chroma_merge")) progs[name] = compile(name)
    }

    fun release() {
        progs.values.forEach { GLES30.glDeleteProgram(it) }
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, surface)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglTerminate(display)
    }

    private fun compile(name: String): Int {
        val src = ctx.assets.open("shaders/$name.comp").bufferedReader().use { it.readText() }
        val sh = GLES30.glCreateShader(GLES31.GL_COMPUTE_SHADER)
        GLES30.glShaderSource(sh, src); GLES30.glCompileShader(sh)
        val ok = IntArray(1); GLES30.glGetShaderiv(sh, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) throw RuntimeException("$name.comp: " + GLES30.glGetShaderInfoLog(sh))
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, sh); GLES30.glLinkProgram(p); GLES30.glDeleteShader(sh)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw RuntimeException("$name link: " + GLES30.glGetProgramInfoLog(p))
        return p
    }

    // ---------------------------------------------------------------- helpers
    private var cur = 0
    private fun use(name: String) { cur = progs.getValue(name); GLES30.glUseProgram(cur) }
    private fun loc(n: String) = GLES30.glGetUniformLocation(cur, n)
    private fun u1i(n: String, a: Int) = GLES30.glUniform1i(loc(n), a)
    private fun u1f(n: String, a: Float) = GLES30.glUniform1f(loc(n), a)
    private fun u2i(n: String, a: Int, b: Int) = GLES30.glUniform2i(loc(n), a, b)
    private fun u2f(n: String, a: Float, b: Float) = GLES30.glUniform2f(loc(n), a, b)
    private fun u3f(n: String, v: FloatArray) = GLES30.glUniform3f(loc(n), v[0], v[1], v[2])
    private fun u4f(n: String, v: FloatArray) = GLES30.glUniform4f(loc(n), v[0], v[1], v[2], v[3])
    private fun mat3(n: String, rowMajor: FloatArray) = GLES30.glUniformMatrix3fv(loc(n), 1, true, rowMajor, 0)

    private fun tex(fmt: Int, w: Int, h: Int, linear: Boolean = false): Int {
        val t = IntArray(1); GLES30.glGenTextures(1, t, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t[0])
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, fmt, w, h)
        val f = if (linear) GLES30.GL_LINEAR else GLES30.GL_NEAREST
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, f)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, f)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        return t[0]
    }
    private fun bindTex(unit: Int, t: Int) { GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t) }
    private fun img(unit: Int, t: Int, access: Int, fmt: Int) = GLES31.glBindImageTexture(unit, t, 0, false, 0, access, fmt)
    private fun dispatch(w: Int, h: Int) {
        GLES31.glDispatchCompute((w + 15) / 16, (h + 15) / 16, 1)
        GLES31.glMemoryBarrier(GLES31.GL_ALL_BARRIER_BITS)
    }
    private fun checkGl(stage: String) {
        val e = GLES30.glGetError(); if (e != GLES30.GL_NO_ERROR) throw RuntimeException("GL error 0x${Integer.toHexString(e)} in $stage")
    }

    private fun blur(src: Int, dst: Int, w: Int, h: Int, sigma: Float) {
        val radius = min(64, ceil(3 * sigma).toInt()).coerceAtLeast(1)
        use("blur")
        u2i("uSize", w, h); u1f("uSigma", sigma.coerceAtLeast(0.05f)); u1i("uRadius", radius)
        img(0, src, READ_ONLY, GLES30.GL_RGBA16F); img(1, dst, WRITE_ONLY, GLES30.GL_RGBA16F)
        u2i("uDir", 1, 0); dispatch(w, h)
        img(0, dst, READ_ONLY, GLES30.GL_RGBA16F); img(1, src, WRITE_ONLY, GLES30.GL_RGBA16F)
        u2i("uDir", 0, 1); dispatch(w, h)
        // result is back in src
    }

    /** chroma_guide.comp: 5x5 binomial of src, or with [halve] its 2x2 block means. */
    private fun chromaGuide(src: Int, dst: Int, w: Int, h: Int, dw: Int, dh: Int, halve: Boolean) {
        use("chroma_guide")
        img(0, src, READ_ONLY, GLES30.GL_RGBA16F); img(1, dst, WRITE_ONLY, GLES30.GL_RGBA16F)
        u2i("uSize", w, h); u2i("uDstSize", dw, dh); u1i("uHalve", if (halve) 1 else 0)
        dispatch(dw, dh)
    }

    /** chroma_denoise.comp, tiled so no single dispatch trips the GPU watchdog. */
    private fun chromaDenoise(src: Int, guide: Int, sigma: Int, dst: Int, w: Int, h: Int,
                              sigmaUvX: Float, sigmaUvY: Float, lumaScale: Float, chromaScale: Float) {
        use("chroma_denoise")
        img(0, src, READ_ONLY, GLES30.GL_RGBA16F); img(1, guide, READ_ONLY, GLES30.GL_RGBA16F)
        bindTex(2, sigma); img(3, dst, WRITE_ONLY, GLES30.GL_RGBA16F)
        u2i("uSize", w, h); u2f("uSigmaUv", sigmaUvX, sigmaUvY); u2f("uSigScale", lumaScale, chromaScale)
        val tile = 512
        for (ty in 0 until (h + tile - 1) / tile) for (tx in 0 until (w + tile - 1) / tile) {
            u2i("uOffset", tx * tile, ty * tile)
            GLES31.glDispatchCompute(tile / 16, tile / 16, 1)
            GLES30.glFinish()
        }
        GLES31.glMemoryBarrier(GLES31.GL_ALL_BARRIER_BITS)
    }

    // ---------------------------------------------------------------- develop
    fun develop(
        f: RawFrame, stock: FilmStock, ev: Float, grainScale: Float, seed: Int,
        progress: (String, Float) -> Unit
    ): Result {
        val t0 = System.nanoTime()
        // Only the format's crop is developed, as that much film.
        val (cropX, cropY, w, h) = f.crop
        val umPerPx = FilmFormat.of(f.format).umPerPx(w, h)
        val expScale = f.meterScale(ev + f.captureEv)
        val textures = ArrayList<Int>()
        fun keep(t: Int) = t.also { textures.add(it) }

        // --- upload raw
        progress("Loading the film…", 0f)
        val texRaw = keep(tex(GLES30.GL_R16UI, w, h))
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 2)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, f.rowStride / 2)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_SKIP_PIXELS, cropX)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_SKIP_ROWS, cropY)
        f.data.position(0)
        GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, w, h, GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_SHORT, f.data)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_SKIP_PIXELS, 0)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_SKIP_ROWS, 0)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)

        val hasShading = f.shading != null && f.shadingCols > 1 && f.shadingRows > 1
        val sc = if (hasShading) f.shadingCols else 1; val sr = if (hasShading) f.shadingRows else 1
        val texShade = keep(tex(GLES30.GL_RGBA16F, sc, sr, linear = true))
        val shadeData = if (hasShading) f.shading!! else floatArrayOf(1f, 1f, 1f, 1f)
        val fb = ByteBuffer.allocateDirect(shadeData.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(shadeData)
        fb.position(0)
        GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, sc, sr, GLES30.GL_RGBA, GLES30.GL_FLOAT, fb)
        checkGl("upload")

        val texMosaic = keep(tex(GLES30.GL_R32F, w, h))
        val texA = keep(tex(GLES30.GL_RGBA16F, w, h))
        val texB = keep(tex(GLES30.GL_RGBA16F, w, h))
        val qw = (w + 3) / 4; val qh = (h + 3) / 4
        val texQ1 = keep(tex(GLES30.GL_RGBA16F, qw, qh, linear = true))
        val texQ2 = keep(tex(GLES30.GL_RGBA16F, qw, qh, linear = true))
        val texOut = keep(tex(GLES30.GL_RGBA8, w, h))

        // --- 1. normalise mosaic
        use("normalize")
        bindTex(0, texRaw); bindTex(1, texShade)
        img(0, texMosaic, WRITE_ONLY, GLES30.GL_R32F)
        u2i("uSize", w, h); u2i("uCfaShift", f.cfaShiftX, f.cfaShiftY)
        u4f("uBlack", f.black); u1f("uWhite", f.white); u4f("uGains", f.gains)
        u1f("uClip", minOf(f.gains[0], minOf(f.gains[1], f.gains[2]), f.gains[3]))
        u1i("uHasShading", if (hasShading) 1 else 0)
        // The shading map spans the whole sensor frame; the crop starts cropX, cropY into it.
        val shX = (sc - 1f) / (sc * (f.width - 1f)); val shY = (sr - 1f) / (sr * (f.height - 1f))
        u2f("uShadingScale", shX, shY)
        u2f("uShadingBias", 0.5f / sc + cropX * shX, 0.5f / sr + cropY * shY)
        dispatch(w, h); checkGl("normalize")

        // --- 2. demosaic + colour matrix (unclamped when the chroma denoise follows)
        val noise = f.noiseRgb()
        val ccmInv = invert3(f.ccm)
        val denoise = noise != null && ccmInv != null
        use("demosaic")
        img(0, texMosaic, READ_ONLY, GLES30.GL_R32F); img(1, texA, WRITE_ONLY, GLES30.GL_RGBA16F)
        u2i("uSize", w, h); u2i("uCfaShift", f.cfaShiftX, f.cfaShiftY); mat3("uCcm", f.ccm)
        u1i("uClamp", if (denoise) 0 else 1)
        dispatch(w, h); checkGl("demosaic")

        // --- 2b. sensor colour noise. A film photo's only noise is its grain, so the sensor's
        // chroma noise is removed before the film sees the scene; luma is left alone. Strength
        // comes from the frame's noise profile (older negatives have none and skip this).
        // Full-res pass, then the same filter at half res for reach; result back in texA,
        // clamped to >= 0 only now (the demosaic left the noise unclipped).
        var texC = 0   // a third full-size texture; the spectral path reuses it
        if (denoise) {
            progress("Removing sensor colour noise…", 0.01f)
            texC = keep(tex(GLES30.GL_RGBA16F, w, h))
            // expected noise on the quarter grid, in texQ2 (free until halation)
            use("chroma_sigma")
            img(0, texA, READ_ONLY, GLES30.GL_RGBA16F); bindTex(1, texShade)
            img(2, texQ2, WRITE_ONLY, GLES30.GL_RGBA16F)
            u2i("uSize", w, h); u2i("uQSize", qw, qh); mat3("uCcmInv", ccmInv!!); u4f("uGains", f.gains)
            u3f("uNoiseS", noise!!.first); u3f("uNoiseO", noise.second)
            val (lumaW2, chromaW2) = noiseWeights(f.ccm)
            u3f("uLumaW2", lumaW2); u3f("uChromaW2", chromaW2)
            u1i("uHasShading", if (hasShading) 1 else 0)
            u2f("uShadingScale", shX, shY)
            u2f("uShadingBias", 0.5f / sc + cropX * shX, 0.5f / sr + cropY * shY)
            dispatch(qw, qh)
            val qu = 1f / (4 * qw); val qv = 1f / (4 * qh)
            chromaGuide(texA, texC, w, h, w, h, halve = false)
            chromaDenoise(texA, texC, texQ2, texB, w, h, qu, qv, 1f, CHROMA_DEMOSAIC)
            // half res: 2x2 means leave about 1/2 the luma noise, and the first pass and the
            // means together about 1/4 of the chroma noise
            val hw = (w + 1) / 2; val hh = (h + 1) / 2
            val texH1 = keep(tex(GLES30.GL_RGBA16F, hw, hh, linear = true))
            val texH2 = keep(tex(GLES30.GL_RGBA16F, hw, hh))
            val texH3 = keep(tex(GLES30.GL_RGBA16F, hw, hh, linear = true))
            chromaGuide(texB, texH1, w, h, hw, hh, halve = true)
            chromaGuide(texH1, texH2, hw, hh, hw, hh, halve = false)
            chromaDenoise(texH1, texH2, texQ2, texH3, hw, hh, 2 * qu, 2 * qv, 0.5f, CHROMA_DEMOSAIC / 4)
            use("chroma_merge")
            img(0, texB, READ_ONLY, GLES30.GL_RGBA16F); bindTex(1, texH1); bindTex(2, texH3)
            img(3, texA, WRITE_ONLY, GLES30.GL_RGBA16F)
            u2i("uSize", w, h); u2f("uHalfUv", 1f / (2 * hw), 1f / (2 * hh))
            dispatch(w, h); checkGl("chroma denoise")
        }

        // --- 3. halation
        use("halation")
        img(0, texA, READ_ONLY, GLES30.GL_RGBA16F); img(1, texQ1, WRITE_ONLY, GLES30.GL_RGBA16F)
        u2i("uSize", w, h); u2i("uQSize", qw, qh); u1f("uExpScale", expScale); u1f("uThreshold", stock.halThreshold)
        dispatch(qw, qh)
        blur(texQ1, texQ2, qw, qh, (stock.halRadiusUm / umPerPx / 4.0).toFloat())
        checkGl("halation")

        // --- 4. expose onto the emulsion
        progress("Exposing the emulsion…", 0.02f)
        val sp = stock.spectral
        val gp = stock.grainParams(umPerPx, grainScale)
        val gx = (w + 15) / 16; val gy = (h + 15) / 16
        val ssbo = IntArray(1); GLES30.glGenBuffers(1, ssbo, 0)
        GLES30.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, ssbo[0])
        GLES30.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, gx * gy * 4, null, GLES30.GL_DYNAMIC_READ)
        GLES30.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 3, ssbo[0])
        // density goes into `density`; grain writes transmittance into `trans`
        var density = texB; var trans = texA
        var texCurves = 0
        if (sp == null) {
            use("expose")
            img(0, texA, READ_ONLY, GLES30.GL_RGBA16F); bindTex(1, texQ1)
            img(2, texB, WRITE_ONLY, GLES30.GL_RGBA16F)
            u2i("uSize", w, h); u1f("uExpScale", expScale); mat3("uSens", stock.sens)
            u3f("uDmax", stock.negDmax); u3f("uSlope", stock.negSlope)
            u1f("uFog", stock.fog); u1f("uLogMid", FilmStock.LOG_MID.toFloat())
            u3f("uHaloTint", stock.halTint); u1f("uHaloStrength", stock.halStrength)
            u3f("uLamScale", gp.lamScale); u1i("uLayers", stock.layers)
            dispatch(w, h); checkGl("expose")
        } else {
            texCurves = keep(tex(GLES30.GL_RGBA32F, sp.curveWidth, 3))
            GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, sp.curveWidth, 3, GLES30.GL_RGBA, GLES30.GL_FLOAT, sp.curveTexture())
            if (texC == 0) texC = keep(tex(GLES30.GL_RGBA16F, w, h))
            use("expose_spectral")
            img(0, texA, READ_ONLY, GLES30.GL_RGBA16F); bindTex(1, texQ1)
            img(2, texB, WRITE_ONLY, GLES30.GL_RGBA16F); img(3, texC, WRITE_ONLY, GLES30.GL_RGBA16F)
            bindTex(4, texCurves)
            u2i("uSize", w, h); u1f("uExpScale", expScale); mat3("uSens", stock.sens); mat3("uDir", sp.dir)
            u3f("uGrid", sp.negGrid); u3f("uHaloTint", stock.halTint); u1f("uHaloStrength", stock.halStrength)
            u1i("uPositive", if (sp.positive) 1 else 0); u3f("uDmax", sp.dmax)
            dispatch(w, h); checkGl("expose")
            // DIR inhibitors diffuse a few tens of um before they act (texA is free now)
            blur(texC, texA, w, h, (sp.dirDiffusionUm / umPerPx).toFloat())
            use("couple")
            img(0, texB, READ_ONLY, GLES30.GL_RGBA16F); img(1, texC, READ_ONLY, GLES30.GL_RGBA16F)
            img(2, texA, WRITE_ONLY, GLES30.GL_RGBA16F); bindTex(4, texCurves)
            u2i("uSize", w, h); u3f("uGrid", sp.negGrid); u3f("uLamScale", gp.lamScale)
            dispatch(w, h); checkGl("couple")
            density = texA; trans = texB
        }
        var grains = 0.0
        val mapped = GLES30.glMapBufferRange(GLES31.GL_SHADER_STORAGE_BUFFER, 0, gx * gy * 4, GLES30.GL_MAP_READ_BIT) as ByteBuffer
        val sums = mapped.order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (i in 0 until gx * gy) grains += sums.get(i)
        GLES30.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER)
        GLES30.glDeleteBuffers(1, ssbo, 0)

        // --- 5. grain: tiled so no single dispatch trips the GPU watchdog
        use("grain")
        bindTex(0, density); img(1, trans, WRITE_ONLY, GLES30.GL_RGBA16F)
        u2i("uSize", w, h); u1i("uLayers", stock.layers)
        u3f("uMlog", gp.mlog); u3f("uSlog", gp.slog); u3f("uRmax", gp.rmax); u3f("uLamScale", gp.lamScale)
        GLES30.glUniform3ui(loc("uSeed"), seed, seed + 7919, seed + 15838)
        // Larger formats put more grains in each pixel: smaller tiles keep each dispatch as
        // short as a 35 mm one (the watchdog). Only the scheduling changes, not the grain.
        val tile = if (umPerPx > 12.0) 64 else 128
        val tilesX = (w + tile - 1) / tile; val tilesY = (h + tile - 1) / tile
        val total = tilesX * tilesY
        var done = 0
        val label = "Developing %.1f billion silver grains…".format(grains / 1e9)
        for (ty in 0 until tilesY) for (tx in 0 until tilesX) {
            u2i("uOffset", tx * tile, ty * tile)
            GLES31.glDispatchCompute(tile / 16, tile / 16, 1)
            GLES30.glFinish()
            done++
            if (done % 8 == 0 || done == total) progress(label, 0.05f + 0.9f * done / total)
        }
        GLES31.glMemoryBarrier(GLES31.GL_ALL_BARRIER_BITS)
        checkGl("grain")

        // --- 6. enlarger / scanner optics
        progress("Printing…", 0.96f)
        blur(trans, density, w, h, (stock.opticsUm / umPerPx).toFloat())

        // --- 7. print + scan
        if (sp == null) {
            val pf = stock.printFit()
            use("print")
            img(0, trans, READ_ONLY, GLES30.GL_RGBA16F); img(1, texOut, WRITE_ONLY, GLES30.GL_RGBA8)
            u2i("uSize", w, h); u1i("uLayers", stock.layers)
            u1f("uPDmax", stock.printDmax); u1f("uPSlope", pf.slope); u1f("uSaturation", stock.saturation)
            u3f("uC", pf.c); u3f("uBlackLvl", pf.black); u3f("uWhiteLvl", pf.white)
            dispatch(w, h); checkGl("print")
        } else {
            val spectra = sp.spectraBuffer()
            val buf = IntArray(1); GLES30.glGenBuffers(1, buf, 0)
            GLES30.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, buf[0])
            GLES30.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, spectra.capacity(), spectra, GLES30.GL_STATIC_DRAW)
            GLES30.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 4, buf[0])
            use("print_spectral")
            img(0, trans, READ_ONLY, GLES30.GL_RGBA16F); img(1, texOut, WRITE_ONLY, GLES30.GL_RGBA8)
            bindTex(4, texCurves)
            u2i("uSize", w, h); u1i("uSamples", sp.samples); u3f("uGrid", sp.paperGrid)
            u1i("uDirect", if (sp.positive) 1 else 0)
            dispatch(w, h); checkGl("print")
            GLES30.glDeleteBuffers(1, buf, 0)
        }

        // --- read back
        val fbo = IntArray(1); GLES30.glGenFramebuffers(1, fbo, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[0])
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texOut, 0)
        val pixels = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDeleteFramebuffers(1, fbo, 0)
        checkGl("readback")
        GLES30.glDeleteTextures(textures.size, textures.toIntArray(), 0)

        pixels.position(0)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(pixels)
        progress("Done", 1f)
        return Result(bmp, grains, (System.nanoTime() - t0) / 1e9)
    }
}
