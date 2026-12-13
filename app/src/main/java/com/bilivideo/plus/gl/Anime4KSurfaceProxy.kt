package com.bilivideo.plus.gl

import android.graphics.SurfaceTexture
import android.hardware.DataSpace
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.bilivideo.plus.config.Anime4KChainBuilder
import com.bilivideo.plus.config.Anime4KConfig
import com.bilivideo.plus.config.Anime4KState
import com.bilivideo.plus.config.FrameRate
import com.bilivideo.plus.config.InterpolationMode
import com.bilivideo.plus.config.SuperResolutionMode
import de.robv.android.xposed.XposedBridge
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Intercepts player frames via an internal SurfaceTexture (`inputSurface`),
 * runs Anime4K multi-pass GLES 3.0 shaders on a dedicated GL thread, and presents to Bilibili's
 * original display Surface (`outputSurface`) without touching Bilibili's View hierarchy or Danmaku.
 */
class Anime4KSurfaceProxy(
    val hdr10: Boolean,
    private val videoSizeProvider: () -> IntArray, // [width, height, sarNum, sarDen]
    private var discardHdrUntil: Long,
    private val onNativeHdrRequired: (Anime4KSurfaceProxy, String) -> Unit,
    private val flutterOutput: Surface? = null,
) {
    companion object {
        private const val TAG = "BiliAnime4K-Proxy"
        private const val EGL_GL_COLORSPACE_KHR = 0x309D
        private const val EGL_GL_COLORSPACE_BT2020_PQ_EXT = 0x3340
        private const val HDR_FORMAT_TIMEOUT_MS = 2_000L
        private const val VIEWPORT_PROBE_INTERVAL_MS = 900L
        private const val VIEWPORT_PROBE_RETRY_MS = 160L
    }

    private val glThread = HandlerThread("BiliAnime4K-GL").apply { start() }
    private val glHandler = Handler(glThread.looper)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var dummySurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var windowSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var currentOutputSurface: Surface? = null
    private var oesTexId: Int = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var stBufferW: Int = 0
    private var stBufferH: Int = 0
    private var fittedViewport: VideoViewport? = null
    private var detectedViewport: VideoViewport? = null
    private var nextViewportProbeAt = 0L
    private val stMatrix = FloatArray(16)
    private val engine = Anime4KGlEngine(hdr10)
    private var hintedFps = 0f
    private var lastHintAt = 0L
    private var lastConfig: Anime4KState? = null
    private var lastLandscape = false
    private val captureFormat = if (hdr10) GLES30.GL_RGB10_A2 else GLES30.GL_RGBA8
    private val interpolator = FrameInterpolator(engine, captureFormat, glHandler, ::presentInterpolation) { rate ->
        !released && hasFrame && currentOutputSurface?.isValid == true &&
            windowSurface != EGL14.EGL_NO_SURFACE &&
            Anime4KConfig.state.effectiveFrameRate(Anime4KConfig.isLandscape) == rate
    }

    @Volatile
    var inputSurface: Surface? = null
        private set

    // media_kit constructs its own Surface from this texture. Publish it only after
    // EGL owns the Flutter output, so a failed attachment leaves the original intact.
    @Volatile
    internal var playerTexture: SurfaceTexture? = null
        private set

    @Volatile
    private var released = false

    @Volatile
    private var hasFrame = false

    @Volatile
    private var hdrPresented = false

    private var loggedFirstFrame = false
    private var presentedUhdSize: Pair<Int, Int>? = null
    private var hdrFallbackRequested = false
    private var hdrMismatchSince: Long? = null
    private val outputRevision = AtomicInteger()

    private val configListener: (Anime4KState) -> Unit = {
        if (!released && hasFrame) {
            glHandler.post {
                val config = Anime4KConfig.state
                if (config != lastConfig || (config.landscapeOnly && Anime4KConfig.isLandscape != lastLandscape)) {
                    redrawCurrentFrame()
                }
            }
        }
    }

    val latestStats: RenderStats
        get() {
            val config = Anime4KConfig.state
            val rate = config.effectiveFrameRate(Anime4KConfig.isLandscape)
            val interpolation = interpolator.stats?.takeIf {
                it.target == rate && it.fixedMultiplier == config.fixedMultiplier
            }
            return engine.latestStats.copy(isHdr10Output = hdrPresented, interpolation = interpolation)
        }

    init {
        val ready = CountDownLatch(1)
        glHandler.post {
            try {
                initEglAndSurfaceTexture()
                if (flutterOutput != null && flutterOutput.isValid &&
                    attachOutputSurfaceOnGlThread(flutterOutput, false)
                ) {
                    playerTexture = surfaceTexture
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to initialize EGL/SurfaceTexture", t)
            } finally {
                ready.countDown()
            }
        }
        ready.await(3, TimeUnit.SECONDS)
        Anime4KConfig.addListener(configListener)
    }

    private fun initEglAndSurfaceTexture() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "eglInitialize failed" }
        if (hdr10) {
            val extensions = EGL14.eglQueryString(eglDisplay, EGL14.EGL_EXTENSIONS).orEmpty().split(' ')
            check("EGL_EXT_gl_colorspace_bt2020_pq" in extensions) { "BT.2020 PQ EGL output is unavailable" }
        }

        val rgbBits = if (hdr10) 10 else 8
        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, rgbBits,
            EGL14.EGL_GREEN_SIZE, rgbBits,
            EGL14.EGL_BLUE_SIZE, rgbBits,
            EGL14.EGL_ALPHA_SIZE, if (hdr10) 2 else 8,
            EGL14.EGL_RENDERABLE_TYPE, 0x0040, // EGL_OPENGL_ES3_BIT_KHR
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0)
        eglConfig = configs[0] ?: throw RuntimeException("No matching EGLConfig for GLES 3.0")

        val ctxAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
            EGL14.EGL_NONE
        )
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            throw RuntimeException("eglCreateContext failed: 0x${Integer.toHexString(EGL14.eglGetError())}")
        }

        val pbufAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        dummySurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbufAttribs, 0)
        check(EGL14.eglMakeCurrent(eglDisplay, dummySurface, dummySurface, eglContext)) {
            "Couldn't attach the EGL pbuffer"
        }

        val texIds = IntArray(1)
        GLES30.glGenTextures(1, texIds, 0)
        oesTexId = texIds[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        engine.init()

        surfaceTexture = SurfaceTexture(oesTexId).apply {
            setDefaultBufferSize(1920, 1080)
            stBufferW = 1920
            stBufferH = 1080
            setOnFrameAvailableListener({ onFrameAvailable() }, glHandler)
        }
        if (flutterOutput == null) inputSurface = Surface(surfaceTexture)
        Log.i(TAG, "Anime4KSurfaceProxy initialized successfully (GLES 3.0)")
    }

    fun setOutputSurface(
        surface: Surface?,
        forceRecreate: Boolean = false,
        onFailure: (() -> Unit)? = null,
    ) {
        if (released) return
        val revision = outputRevision.incrementAndGet()
        val attach = object : Runnable {
            private var retries = 10

            override fun run() {
                if (released || revision != outputRevision.get()) return
                try {
                    if (attachOutputSurfaceOnGlThread(surface, forceRecreate)) return
                    // The previous native producer can still own the Surface while IJK moves to our input.
                    if (retries-- > 0) {
                        glHandler.postDelayed(this, 50)
                        return
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "Failed to attach output surface", t)
                }
                if (revision == outputRevision.get()) onFailure?.invoke()
            }
        }
        glHandler.post(attach)
    }

    private fun attachOutputSurfaceOnGlThread(surface: Surface?, forceRecreate: Boolean): Boolean {
        if (!forceRecreate && surface === currentOutputSurface && windowSurface != EGL14.EGL_NO_SURFACE) return true
        destroyWindowSurface()
        currentOutputSurface = surface
        if (surface == null || !surface.isValid) return true

        val attribs = if (hdr10) {
            intArrayOf(EGL_GL_COLORSPACE_KHR, EGL_GL_COLORSPACE_BT2020_PQ_EXT, EGL14.EGL_NONE)
        } else {
            intArrayOf(EGL14.EGL_NONE)
        }
        windowSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attribs, 0)
        if (windowSurface == EGL14.EGL_NO_SURFACE) {
            val error = EGL14.eglGetError()
            currentOutputSurface = null
            if (error == EGL14.EGL_BAD_ALLOC || error == EGL14.EGL_BAD_ACCESS) return false
            throw IllegalStateException("eglCreateWindowSurface: 0x${Integer.toHexString(error)}")
        }
        check(EGL14.eglMakeCurrent(eglDisplay, windowSurface, windowSurface, eglContext)) {
            "Couldn't attach the EGL window"
        }
        if (hdr10) {
            val bits = IntArray(1)
            for (channel in intArrayOf(GLES30.GL_RED_BITS, GLES30.GL_GREEN_BITS, GLES30.GL_BLUE_BITS)) {
                GLES30.glGetIntegerv(channel, bits, 0)
                check(bits[0] >= 10) { "The PQ framebuffer has fewer than 10 bits per color channel" }
            }
        }
        EGL14.eglSwapInterval(eglDisplay, 0)
        val wArr = IntArray(1)
        val hArr = IntArray(1)
        EGL14.eglQuerySurface(eglDisplay, windowSurface, EGL14.EGL_WIDTH, wArr, 0)
        EGL14.eglQuerySurface(eglDisplay, windowSurface, EGL14.EGL_HEIGHT, hArr, 0)
        XposedBridge.log("BiliAnime4K: attached output EGLSurface ${wArr[0]}x${hArr[0]}")
        if (hasFrame) {
            redrawCurrentFrame()
        }
        return true
    }

    private fun onFrameAvailable() {
        val arrival = System.nanoTime()
        if (released || hdrFallbackRequested) return
        val st = surfaceTexture ?: return
        try {
            if (windowSurface != EGL14.EGL_NO_SURFACE && currentOutputSurface?.isValid == true) {
                EGL14.eglMakeCurrent(eglDisplay, windowSurface, windowSurface, eglContext)
            } else {
                EGL14.eglMakeCurrent(eglDisplay, dummySurface, dummySurface, eglContext)
            }
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            st.updateTexImage()
            // Flutter receives mpv's composited RGB texture. Only IJK can rebind
            // its native display surface when the decoder changes HDR formats.
            if (flutterOutput == null && Build.VERSION.SDK_INT >= 33) {
                val dataSpace = st.dataSpace
                val transfer = DataSpace.getTransfer(dataSpace)
                if (hdr10) {
                    if (transfer != DataSpace.TRANSFER_ST2084 ||
                        DataSpace.getStandard(dataSpace) != DataSpace.STANDARD_BT2020
                    ) {
                        deferHdrFrame("unexpected input dataspace $dataSpace")
                        return
                    }
                } else if (transfer == DataSpace.TRANSFER_ST2084 || transfer == DataSpace.TRANSFER_HLG) {
                    hasFrame = false
                    // An HDR-to-SDR switch can briefly leave old frames in the decoder queue.
                    if (SystemClock.elapsedRealtime() < discardHdrUntil) return
                    requestNativeHdr("HDR input on the SDR path")
                    return
                }
                discardHdrUntil = 0
            }
            st.getTransformMatrix(stMatrix)
            hasFrame = true
            redrawCurrentFrame(st.timestamp, arrival)
        } catch (t: Throwable) {
            Log.e(TAG, "Error in onFrameAvailable", t)
            if (hdr10) requestNativeHdr("couldn't read the PQ frame")
        }
    }

    private fun deferHdrFrame(reason: String) {
        if (hasFrame) interpolator.clearPending()
        hasFrame = false
        val now = SystemClock.elapsedRealtime()
        val since = hdrMismatchSince ?: now.also { hdrMismatchSince = it }
        if (now - since >= HDR_FORMAT_TIMEOUT_MS) requestNativeHdr(reason)
    }

    private fun requestNativeHdr(reason: String) {
        if (hdrFallbackRequested) return
        hdrFallbackRequested = true
        hasFrame = false
        onNativeHdrRequired(this, reason)
    }

    fun resetInterpolation() {
        if (!released) glHandler.post { interpolator.clearPending() }
    }

    private fun presentInterpolation(timeNs: Long): Boolean {
        if (Anime4KConfig.state.effectiveFrameRate(Anime4KConfig.isLandscape) == FrameRate.OFF) return false
        if (interpolator.stats?.mode != InterpolationMode.LSFG || Anime4KConfig.state.lsfg.vsync) {
            EGLExt.eglPresentationTimeANDROID(eglDisplay, windowSurface, timeNs)
        }
        if (EGL14.eglSwapBuffers(eglDisplay, windowSurface)) {
            markHdrPresented()
            return true
        }
        val error = EGL14.eglGetError()
        Log.w(TAG, "Interpolation swap failed: 0x${Integer.toHexString(error)}")
        if (error == EGL14.EGL_BAD_SURFACE || error == EGL14.EGL_BAD_NATIVE_WINDOW) {
            destroyWindowSurface()
            currentOutputSurface = null
        } else if (hdr10) {
            requestNativeHdr("couldn't present an interpolated PQ frame")
        }
        return false
    }

    private fun markHdrPresented() {
        if (!hdr10 || hdrPresented) return
        hdrPresented = true
        val stats = engine.latestStats
        Log.i(TAG, "HDR10 PQ frame presented: ${stats.videoWidth}×${stats.videoHeight}, " +
            "processed=${stats.upscaledWidth}×${stats.upscaledHeight}, passes=${stats.activePasses}")
    }

    private fun setRefreshHint(fps: Float) {
        if (hintedFps == fps) return
        hintedFps = fps
        lastHintAt = SystemClock.uptimeMillis()
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                val surface = currentOutputSurface ?: return
                if (fps > 0f && Build.VERSION.SDK_INT >= 31) {
                    surface.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                        Surface.CHANGE_FRAME_RATE_ALWAYS)
                } else {
                    surface.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
                }
            } catch (e: RuntimeException) {
                Log.w(TAG, "Could not set refresh rate hint", e)
            }
        }
    }

    private fun redrawCurrentFrame(timestamp: Long = 0, arrival: Long = 0) {
        if (released) return
        val outSurf = currentOutputSurface
        if (windowSurface == EGL14.EGL_NO_SURFACE || outSurf == null || !outSurf.isValid) return

        try {
            if (!EGL14.eglMakeCurrent(eglDisplay, windowSurface, windowSurface, eglContext)) {
                return
            }
            val wArr = IntArray(1)
            val hArr = IntArray(1)
            EGL14.eglQuerySurface(eglDisplay, windowSurface, EGL14.EGL_WIDTH, wArr, 0)
            EGL14.eglQuerySurface(eglDisplay, windowSurface, EGL14.EGL_HEIGHT, hArr, 0)
            val surfW = wArr[0]
            val surfH = hArr[0]
            if (surfW <= 0 || surfH <= 0) return

            val meta = videoSizeProvider()
            val videoW = meta.getOrElse(0) { 0 }
            val videoH = meta.getOrElse(1) { 0 }
            val sarNum = meta.getOrElse(2) { 1 }
            val sarDen = meta.getOrElse(3) { 1 }

            if (hdr10) {
                if (videoW <= 0 || videoH <= 0) {
                    deferHdrFrame("HDR source size unavailable")
                    return
                }
                hdrMismatchSince = null
            }

            // IJK paints at SurfaceView pixel coordinates, including the letterbox area.
            if (flutterOutput == null && (surfW != stBufferW || surfH != stBufferH)) {
                interpolator.clearPending()
                resetViewport()
                stBufferW = surfW
                stBufferH = surfH
                surfaceTexture?.setDefaultBufferSize(surfW, surfH)
                XposedBridge.log("BiliAnime4K: updated SurfaceTexture defaultBufferSize=${surfW}x${surfH} (matching SurfaceView)")
            }

            val config = Anime4KConfig.state
            val landscape = Anime4KConfig.isLandscape
            if (config != lastConfig || (config.landscapeOnly && landscape != lastLandscape)) {
                // Never estimate motion between two frames processed with different settings.
                interpolator.clearPending()
                lastConfig = config
                lastLandscape = landscape
            }
            val rate = config.effectiveFrameRate(landscape)
            val interpolationEnabled = rate != FrameRate.OFF && videoW > 0 && videoH > 0
            val upscaling = config.mode != SuperResolutionMode.OFF &&
                !Anime4KChainBuilder.isResolutionBlocked(videoW, videoH) &&
                config.allowsProcessing(landscape)
            val area = resolveViewport(videoW, videoH, sarNum, sarDen, surfW, surfH,
                interpolationEnabled || upscaling)
            val multiplier = config.fixedMultiplier
            val bypass = config.interpolationMode == InterpolationMode.LSFG && config.lsfg.bypass
            if (!interpolationEnabled || bypass) {
                setRefreshHint(0f)
            } else if (multiplier == 0) {
                setRefreshHint(rate.fps.toFloat())
            }
            if (interpolationEnabled && arrival != 0L) {
                val inputScale = if (upscaling) 1f else minOf(1f,
                    maxOf(videoW, videoH).toFloat() / maxOf(area.width, area.height))
                val inputW = (area.width * inputScale).roundToInt().coerceAtLeast(1)
                val inputH = (area.height * inputScale).roundToInt().coerceAtLeast(1)
                val buffered = interpolator.onFrame(rate, config.interpolationMode, multiplier, config.lsfg, timestamp, arrival,
                    videoW, videoH, inputW, inputH, area) { output ->
                        engine.renderFrame(oesTexId, stMatrix, videoW, videoH, area,
                            surfW, surfH, landscape, config, output)
                    }
                if (multiplier != 0 && buffered) {
                    val fps = interpolator.stats?.effectiveFps ?: 0f
                    // Ignore small cadence fluctuations when passing the output rate to Android.
                    if (fps > 0f && (hintedFps == 0f ||
                            (abs(fps - hintedFps) >= 2f && SystemClock.uptimeMillis() - lastHintAt >= 1000L))) {
                        setRefreshHint(fps)
                    }
                }
                if (buffered) return
                if (windowSurface == EGL14.EGL_NO_SURFACE || hdrFallbackRequested) return
            } else if (!interpolationEnabled && interpolator.stats != null) {
                interpolator.reset()
            }

            engine.renderFrame(
                oesTextureId = oesTexId,
                stMatrix = stMatrix,
                videoWidth = videoW,
                videoHeight = videoH,
                viewport = area,
                surfaceWidth = surfW,
                surfaceHeight = surfH,
                isLandscape = landscape,
                config = config,
            )
            if (interpolationEnabled) {
                EGLExt.eglPresentationTimeANDROID(eglDisplay, windowSurface, System.nanoTime())
            }

            if (!loggedFirstFrame) {
                loggedFirstFrame = true
                val glErr = GLES30.glGetError()
                XposedBridge.log("BiliAnime4K: first frame rendered video=${videoW}x${videoH} surf=${surfW}x${surfH} glErr=0x${Integer.toHexString(glErr)} mode=${Anime4KConfig.state.mode}")
            }

            if (EGL14.eglSwapBuffers(eglDisplay, windowSurface)) {
                if (arrival != 0L && interpolationEnabled) interpolator.recordDirectFrame()
                markHdrPresented()
                val stats = engine.latestStats
                val uhdSize = if (stats.isUhdUpscaled) stats.upscaledWidth to stats.upscaledHeight else null
                if (presentedUhdSize != uhdSize) {
                    presentedUhdSize = uhdSize
                    Log.i(TAG, "4K upscale: active=${uhdSize != null}, source=${videoW}×$videoH, " +
                        "upscaled=${stats.upscaledWidth}×${stats.upscaledHeight}, display=${stats.viewportWidth}×${stats.viewportHeight}, " +
                        "passes=${stats.activePasses}, hdr10=$hdr10")
                }
            } else {
                val err = EGL14.eglGetError()
                XposedBridge.log("BiliAnime4K: eglSwapBuffers failed: 0x${Integer.toHexString(err)}")
                if (err == EGL14.EGL_BAD_SURFACE || err == EGL14.EGL_BAD_NATIVE_WINDOW) {
                    destroyWindowSurface()
                    currentOutputSurface = null
                } else if (hdr10) {
                    requestNativeHdr("couldn't present a PQ frame")
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Error rendering frame", t)
            if (hdr10) requestNativeHdr("PQ rendering failed")
        }
    }

    private fun resolveViewport(
        videoW: Int, videoH: Int, sarNum: Int, sarDen: Int, surfaceW: Int, surfaceH: Int,
        processing: Boolean,
    ): VideoViewport {
        val canvas = VideoViewport(0, 0, surfaceW, surfaceH)
        if (flutterOutput != null) return canvas
        if (videoW <= 0 || videoH <= 0) return canvas

        val fitted = VideoViewport.fit(videoW, videoH, sarNum, sarDen, surfaceW, surfaceH)
        if (fitted != fittedViewport) {
            resetViewport()
            fittedViewport = fitted
        }
        if (fitted == canvas) return fitted
        if (!processing) {
            nextViewportProbeAt = 0L
            return detectedViewport ?: fitted
        }

        val now = SystemClock.uptimeMillis()
        if (now >= nextViewportProbeAt) {
            val result = engine.probeVideoViewport(oesTexId, stMatrix, surfaceW, surfaceH, fitted)
            nextViewportProbeAt = now + if (result == null) VIEWPORT_PROBE_RETRY_MS else VIEWPORT_PROBE_INTERVAL_MS
            if (result != null && result != detectedViewport) {
                detectedViewport = result
                interpolator.clearPending()
                Log.i(TAG, "Video viewport ${result.x},${result.y} ${result.width}x${result.height} in ${surfaceW}x${surfaceH}")
            }
        }
        // Until the probe can identify both edges, retain the entire frame as IJK drew it.
        return detectedViewport ?: canvas
    }

    private fun resetViewport() {
        fittedViewport = null
        detectedViewport = null
        nextViewportProbeAt = 0L
    }

    private fun destroyWindowSurface() {
        interpolator.clearPending()
        resetViewport()
        setRefreshHint(0f)
        if (windowSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, dummySurface, dummySurface, eglContext)
            EGL14.eglDestroySurface(eglDisplay, windowSurface)
            windowSurface = EGL14.EGL_NO_SURFACE
        }
    }

    fun release() {
        if (released) return
        released = true
        Anime4KConfig.removeListener(configListener)
        val latch = CountDownLatch(1)
        glHandler.post {
            try {
                destroyWindowSurface()
                if (eglDisplay != EGL14.EGL_NO_DISPLAY && dummySurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglMakeCurrent(eglDisplay, dummySurface, dummySurface, eglContext)
                }
                interpolator.release()
                engine.release()
                inputSurface?.release()
                inputSurface = null
                playerTexture = null
                surfaceTexture?.setOnFrameAvailableListener(null)
                surfaceTexture?.release()
                surfaceTexture = null
                if (oesTexId != 0) {
                    GLES30.glDeleteTextures(1, intArrayOf(oesTexId), 0)
                    oesTexId = 0
                }
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (dummySurface != EGL14.EGL_NO_SURFACE) {
                        EGL14.eglDestroySurface(eglDisplay, dummySurface)
                        dummySurface = EGL14.EGL_NO_SURFACE
                    }
                    if (eglContext != EGL14.EGL_NO_CONTEXT) {
                        EGL14.eglDestroyContext(eglDisplay, eglContext)
                        eglContext = EGL14.EGL_NO_CONTEXT
                    }
                    EGL14.eglTerminate(eglDisplay)
                    eglDisplay = EGL14.EGL_NO_DISPLAY
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Error releasing proxy", t)
            } finally {
                latch.countDown()
            }
        }
        latch.await(1500, TimeUnit.MILLISECONDS)
        glThread.quitSafely()
    }
}
