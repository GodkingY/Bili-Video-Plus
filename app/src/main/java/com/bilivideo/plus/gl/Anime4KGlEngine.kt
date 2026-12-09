package com.bilivideo.plus.gl

import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.util.Log
import de.robv.android.xposed.XposedBridge
import com.bilivideo.plus.config.Anime4KChainBuilder
import com.bilivideo.plus.config.Anime4KState
import com.bilivideo.plus.config.SuperResolutionMode
import com.bilivideo.plus.config.SuperResolutionQuality
import com.bilivideo.plus.config.TargetResolution
import com.bilivideo.plus.shader.MpvShaderParser
import com.bilivideo.plus.shader.MpvShaderPass
import com.bilivideo.plus.shader.ShaderAssetLoader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.roundToInt

data class RenderStats(
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val upscaledWidth: Int = 0,
    val upscaledHeight: Int = 0,
    val viewportWidth: Int = 0,
    val viewportHeight: Int = 0,
    val surfaceWidth: Int = 0,
    val surfaceHeight: Int = 0,
    val activePasses: Int = 0,
    val lastRenderMs: Float = 0f,
    val fps: Float = 0f,
    val isResolutionBlocked: Boolean = false,
    val isUhdSource: Boolean = false,
    val isUhdUpscaled: Boolean = false,
    val isHdrBypassed: Boolean = false,
    val isHdr10Output: Boolean = false,
    val isPortraitBypassed: Boolean = false,
    val isActive: Boolean = false,
    val modeLabel: String = "关闭",
    val interpolation: InterpolationStats? = null,
)

/**
 * OpenGL ES 3.0 multi-pass MPV user-shader execution engine for Anime4K.
 *
 * Pipeline per frame:
 * 1. If mode == OFF, above the supported resolution, or landscapeOnly && portrait:
 *    Direct OES -> display EGLSurface blit with aspect-ratio-preserving viewport (< 0.3ms).
 * 2. For 4K sources, run the Anime4K x2 model on the video viewport and enhance local detail on output.
 * 3. Otherwise:
 *    a) OES (with SurfaceTexture transform matrix) -> NATIVE/MAIN FP16 FBO (videoW x videoH)
 *    b) Execute all //!HOOK MAIN passes in chain order (respecting //!WHEN, //!WIDTH, //!HEIGHT, //!SAVE)
 *    c) Execute all //!HOOK PREKERNEL passes (e.g. Anime4K_Clamp_Highlights de-ringing clamp)
 *    d) Final blit MAIN -> display EGLSurface with aspect-ratio-preserving viewport & black bars.
 */
class Anime4KGlEngine(private val hdr10: Boolean) {
    companion object {
        private const val TAG = "BiliAnime4K-GL"
        private val MIN_UPSCALE_RATIO_PATTERN = Regex("(?<=/ )1\\.20*(?= >)")

        private val FULLSCREEN_QUAD = floatArrayOf(
            // x, y, u, v
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f,
        )

        private const val VERTEX_SHADER_PASS = """#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aTexCoord;
out highp vec2 vTexCoord;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
    vTexCoord = aTexCoord;
}
"""

        private const val VERTEX_SHADER_OES = """attribute vec2 aPos;
attribute vec2 aTexCoord;
uniform mat4 uStMatrix;
uniform vec4 uCropRect;
varying highp vec2 vTexCoord;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
    vec2 uv = uCropRect.xy + aTexCoord * uCropRect.zw;
    vTexCoord = (uStMatrix * vec4(uv, 0.0, 1.0)).xy;
}
"""

        private const val FRAGMENT_SHADER_OES = """#extension GL_OES_EGL_image_external : require
precision highp float;
varying highp vec2 vTexCoord;
uniform highp samplerExternalOES uTex;
void main() {
    gl_FragColor = texture2D(uTex, vTexCoord);
}
"""

        private const val FRAGMENT_SHADER_BLIT = """#version 300 es
precision highp float;
in highp vec2 vTexCoord;
uniform highp sampler2D uTex;
uniform vec2 uPixel;
uniform float uDetail;
out vec4 fragColor;
void main() {
    vec3 rgb = texture(uTex, vTexCoord).rgb;
    if (uDetail > 0.0) {
        vec3 left = texture(uTex, vTexCoord - vec2(uPixel.x, 0.0)).rgb;
        vec3 right = texture(uTex, vTexCoord + vec2(uPixel.x, 0.0)).rgb;
        vec3 top = texture(uTex, vTexCoord + vec2(0.0, uPixel.y)).rgb;
        vec3 bottom = texture(uTex, vTexCoord - vec2(0.0, uPixel.y)).rgb;
        vec3 lo = min(rgb, min(min(left, right), min(top, bottom)));
        vec3 hi = max(rgb, max(max(left, right), max(top, bottom)));
        vec3 span = hi - lo;
        float contrast = max(span.r, max(span.g, span.b));
        float weight = smoothstep(0.006, 0.025, contrast) * (1.0 - 0.6 * smoothstep(0.18, 0.65, contrast));
        vec3 detail = rgb - 0.25 * (left + right + top + bottom);
        rgb = clamp(rgb + uDetail * weight * detail, lo, hi);
    }
    fragColor = vec4(clamp(rgb, 0.0, 1.0), 1.0);
}
"""
    }

    private class CompiledPass(
        val pass: MpvShaderPass,
        val nearScreenCondition: String?,
        val program: Int,
        val samplerLocs: IntArray,
        val sizeLocs: IntArray,
        val ptLocs: IntArray,
    )

    internal class FboTex(
        val fbo: Int,
        val tex: Int,
        val width: Int,
        val height: Int,
        val internalFormat: Int,
    )

    private var quadBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(FULLSCREEN_QUAD.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply { put(FULLSCREEN_QUAD); position(0) }

    private var quadVbo = 0
    private var quadVao = 0

    private var oesProgram = 0
    private var oesMatrixLoc = -1
    private var oesTexLoc = -1
    private var oesCropLoc = -1

    private var blitProgram = 0
    private var blitTexLoc = -1
    private var blitPixelLoc = -1
    private var blitDetailLoc = -1

    private var currentChainKey: List<String> = emptyList()
    private val mainPasses = mutableListOf<CompiledPass>()
    private val prekernelPasses = mutableListOf<CompiledPass>()

    // Reusable FBO pool keyed by (width, height, internalFormat)
    private val fboPool = mutableListOf<FboTex>()
    private var previousUhdInputSize: Pair<Int, Int>? = null

    private var fpsFrameCount = 0
    private var fpsLastTimeNs = System.nanoTime()
    private var measuredFps = 0f
    private var totalFrames = 0

    @Volatile
    var latestStats: RenderStats = RenderStats()
        private set

    fun init() {
        val vaoIds = IntArray(1)
        val vboIds = IntArray(1)
        GLES30.glGenVertexArrays(1, vaoIds, 0)
        GLES30.glGenBuffers(1, vboIds, 0)
        quadVao = vaoIds[0]
        quadVbo = vboIds[0]

        GLES30.glBindVertexArray(quadVao)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quadVbo)
        quadBuffer.position(0)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, FULLSCREEN_QUAD.size * 4, quadBuffer, GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, 8)
        GLES30.glBindVertexArray(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)

        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)

        oesProgram = linkProgram(VERTEX_SHADER_OES, FRAGMENT_SHADER_OES, bindDefaultAttribs = true)
        oesMatrixLoc = GLES30.glGetUniformLocation(oesProgram, "uStMatrix")
        oesTexLoc = GLES30.glGetUniformLocation(oesProgram, "uTex")
        oesCropLoc = GLES30.glGetUniformLocation(oesProgram, "uCropRect")

        blitProgram = linkProgram(VERTEX_SHADER_PASS, FRAGMENT_SHADER_BLIT)
        blitTexLoc = GLES30.glGetUniformLocation(blitProgram, "uTex")
        blitPixelLoc = GLES30.glGetUniformLocation(blitProgram, "uPixel")
        blitDetailLoc = GLES30.glGetUniformLocation(blitProgram, "uDetail")

        val renderer = GLES30.glGetString(GLES30.GL_RENDERER)
        val version = GLES30.glGetString(GLES30.GL_VERSION)
        XposedBridge.log("BiliAnime4K-GL: init gpu=[$renderer / $version] oesProg=$oesProgram(mat=$oesMatrixLoc,tex=$oesTexLoc) blitProg=$blitProgram vao=$quadVao vbo=$quadVbo err=0x${Integer.toHexString(GLES30.glGetError())}")
    }

    internal fun renderFrame(
        oesTextureId: Int,
        stMatrix: FloatArray,
        videoWidth: Int,
        videoHeight: Int,
        viewport: VideoViewport,
        surfaceWidth: Int,
        surfaceHeight: Int,
        isLandscape: Boolean,
        config: Anime4KState,
        output: FboTex? = null,
    ) {
        if (surfaceWidth <= 0 || surfaceHeight <= 0) return
        val startNs = System.nanoTime()

        val effVideoW = if (videoWidth > 0) videoWidth else surfaceWidth
        val effVideoH = if (videoHeight > 0) videoHeight else surfaceHeight
        val (vpX, vpY, vpW, vpH) = viewport
        val videoAspect = vpW.toFloat() / vpH

        val blocked = Anime4KChainBuilder.isResolutionBlocked(effVideoW, effVideoH)
        val uhdSource = Anime4KChainBuilder.isUhdSource(effVideoW, effVideoH)
        val modeEnabled = config.mode != SuperResolutionMode.OFF
        val portraitBypassed = modeEnabled && !config.allowsProcessing(isLandscape)

        // IJK gives the proxy a frame already drawn at SurfaceView size. Use the video
        // viewport as the CNN input and cap the 2x intermediate at 5120x2880 (or rotated).
        val uhdScale = if (uhdSource) minOf(1f, 2560f / maxOf(vpW, vpH), 1440f / minOf(vpW, vpH)) else 1f
        val inputW = if (uhdSource) (vpW * uhdScale).roundToInt().coerceAtLeast(1) else effVideoW
        val inputH = if (uhdSource) (vpH * uhdScale).roundToInt().coerceAtLeast(1) else effVideoH
        val uhdInputSize = if (uhdSource) inputW to inputH else null
        if (previousUhdInputSize != uhdInputSize) {
            previousUhdInputSize = uhdInputSize
            fboPool.forEach(::deleteFbo)
            fboPool.clear()
        }

        // Compute target OUTPUT size for Anime4K (SCREEN / 2K / 4K), strictly preserving videoAspect
        val outTargetW: Int
        val outTargetH: Int
        if (uhdSource) {
            outTargetW = inputW * 2
            outTargetH = inputH * 2
        } else if (config.targetResolution == TargetResolution.SCREEN) {
            outTargetW = vpW
            outTargetH = vpH
        } else {
            val maxW = config.targetResolution.maxWidth
            val maxH = config.targetResolution.maxHeight
            val targetBoxAspect = maxW.toFloat() / maxH.toFloat()
            if (videoAspect >= targetBoxAspect) {
                outTargetW = maxW
                outTargetH = (maxW / videoAspect).roundToInt().coerceAtLeast(1)
            } else {
                outTargetH = maxH
                outTargetW = (maxH * videoAspect).roundToInt().coerceAtLeast(1)
            }
        }

        val chain = when {
            !modeEnabled || blocked || portraitBypassed -> emptyList()
            uhdSource -> listOf("Anime4K_Upscale_CNN_x2_${config.quality.suffix}.glsl")
            else -> config.shaderChain()
        }
        ensureChainCompiled(chain)

        if (mainPasses.isEmpty() && prekernelPasses.isEmpty()) {
            if (output != null) {
                captureVideo(output, oesTextureId, stMatrix, viewport, surfaceWidth, surfaceHeight)
            } else {
                clearWindow(surfaceWidth, surfaceHeight)
                drawOes(oesTextureId, stMatrix, 0f, 0f, 1f, 1f)
            }
            logDiagnosticPixelIfNeeded(vpX, vpY, vpW, vpH, effVideoW, effVideoH, surfaceWidth, surfaceHeight, "PASSTHROUGH")
            updateStats(
                effVideoW, effVideoH, effVideoW, effVideoH,
                vpW, vpH, surfaceWidth, surfaceHeight,
                passes = 0, startNs = startNs, active = false, config = config,
                portraitBypassed = portraitBypassed, blocked = blocked, uhdSource = uhdSource,
            )
            return
        }

        // Allow one CNN resize when the fitted screen is only slightly larger than the source.
        // The matching AutoDownscale pass still uses the actual viewport for its output dimensions.
        val nearScreenUpscale = !uhdSource && config.targetResolution == TargetResolution.SCREEN &&
            outTargetW > inputW && outTargetH > inputH &&
            (outTargetW <= inputW * 1.2f || outTargetH <= inputH * 1.2f)

        // Multi-pass Anime4K execution
        val inUse = HashSet<FboTex>()
        val named = HashMap<String, FboTex>()
        val sizes = HashMap<String, Pair<Int, Int>>()

        // Step A: Extract clean video region from SurfaceTexture (which matches SurfaceView size) -> NATIVE/MAIN
        val cropU0 = vpX.toFloat() / surfaceWidth.toFloat()
        val cropV0 = vpY.toFloat() / surfaceHeight.toFloat()
        val cropUScale = vpW.toFloat() / surfaceWidth.toFloat()
        val cropVScale = vpH.toFloat() / surfaceHeight.toFloat()

        val nativeFbo = acquireFbo(inputW, inputH, GLES30.GL_RGBA16F, inUse)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, nativeFbo.fbo)
        GLES30.glViewport(0, 0, nativeFbo.width, nativeFbo.height)
        drawOes(oesTextureId, stMatrix, cropU0, cropV0, cropUScale, cropVScale)

        named["NATIVE"] = nativeFbo
        named["MAIN"] = nativeFbo
        sizes["NATIVE"] = inputW to inputH
        sizes["MAIN"] = inputW to inputH
        sizes["OUTPUT"] = outTargetW to outTargetH

        var executedPasses = 0

        // Step B: Run //!HOOK MAIN passes in chain order.
        for (cp in mainPasses) {
            val hookTex = named.getValue(cp.pass.hook)
            named["HOOKED"] = hookTex
            sizes["HOOKED"] = hookTex.width to hookTex.height

            val condition = if (nearScreenUpscale) cp.nearScreenCondition else cp.pass.whenExpr
            if (!MpvShaderParser.evalCondition(condition, sizes)) continue

            val outW = MpvShaderParser.evalDimension(cp.pass.widthExpr, hookTex.width, sizes)
            val outH = MpvShaderParser.evalDimension(cp.pass.heightExpr, hookTex.height, sizes)
            val saveName = cp.pass.save ?: cp.pass.hook
            val fmt = if (uhdSource && (outW > inputW || outH > inputH)) {
                if (hdr10) GLES30.GL_RGB10_A2 else GLES30.GL_RGBA8
            } else {
                componentsToFormat(cp.pass.components)
            }
            val targetFbo = acquireFbo(outW, outH, fmt, inUse)

            executePass(cp, named, targetFbo)
            executedPasses++

            val old = named.put(saveName, targetFbo)
            sizes[saveName] = outW to outH
            if (old != null && old !== nativeFbo && !named.values.contains(old)) {
                inUse.remove(old)
            }
        }

        // Step C: Run //!HOOK PREKERNEL passes (e.g. Anime4K_Clamp_Highlights)
        for (cp in prekernelPasses) {
            val mainTex = named["MAIN"]!!
            named["HOOKED"] = mainTex
            sizes["HOOKED"] = mainTex.width to mainTex.height
            sizes["MAIN"] = mainTex.width to mainTex.height

            if (!MpvShaderParser.evalCondition(cp.pass.whenExpr, sizes)) continue

            val outW = MpvShaderParser.evalDimension(cp.pass.widthExpr, mainTex.width, sizes)
            val outH = MpvShaderParser.evalDimension(cp.pass.heightExpr, mainTex.height, sizes)
            val fmt = componentsToFormat(cp.pass.components)
            val targetFbo = acquireFbo(outW, outH, fmt, inUse)

            executePass(cp, named, targetFbo)
            executedPasses++

            val saveName = cp.pass.save ?: "MAIN"
            val old = named.put(saveName, targetFbo)
            sizes[saveName] = outW to outH
            if (old != null && old !== nativeFbo && !named.values.contains(old)) {
                inUse.remove(old)
            }
        }

        // Step D: Deliver the processed frame to the display or the interpolation input.
        val finalTex = named["MAIN"]!!
        if (output != null) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, output.fbo)
            GLES30.glViewport(0, 0, output.width, output.height)
        } else {
            clearWindow(surfaceWidth, surfaceHeight)
            GLES30.glViewport(vpX, vpY, vpW, vpH)
        }
        drawBlit(finalTex.tex, if (uhdSource) vpW else 0, if (uhdSource) vpH else 0, config.quality)
        logDiagnosticPixelIfNeeded(vpX, vpY, vpW, vpH, effVideoW, effVideoH, surfaceWidth, surfaceHeight, "ANIME4K(${executedPasses}p)")

        // Trim FBO pool if resolution changed and unused FBOs accumulated
        trimFboPool(inUse)

        updateStats(
            effVideoW, effVideoH, finalTex.width, finalTex.height, vpW, vpH, surfaceWidth, surfaceHeight,
            executedPasses, startNs, executedPasses > 0, config,
            uhdSource = uhdSource, uhdUpscaled = uhdSource && finalTex.width > inputW && finalTex.height > inputH,
        )
    }

    private fun executePass(cp: CompiledPass, named: Map<String, FboTex>, target: FboTex) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, target.fbo)
        GLES30.glViewport(0, 0, target.width, target.height)
        GLES30.glUseProgram(cp.program)

        val names = cp.pass.boundUniformNames
        for (i in names.indices) {
            val texObj = named[names[i]] ?: named["MAIN"] ?: continue
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + i)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texObj.tex)
            if (cp.samplerLocs[i] >= 0) GLES30.glUniform1i(cp.samplerLocs[i], i)
            if (cp.sizeLocs[i] >= 0) GLES30.glUniform2f(cp.sizeLocs[i], texObj.width.toFloat(), texObj.height.toFloat())
            if (cp.ptLocs[i] >= 0) GLES30.glUniform2f(cp.ptLocs[i], 1f / texObj.width.toFloat(), 1f / texObj.height.toFloat())
        }
        drawFullscreenQuad()
    }

    private fun drawOes(
        oesTextureId: Int,
        stMatrix: FloatArray,
        cropU0: Float,
        cropV0: Float,
        cropUScale: Float,
        cropVScale: Float,
    ) {
        GLES30.glUseProgram(oesProgram)
        drawOesTexture(oesTextureId, stMatrix, oesTexLoc, oesMatrixLoc, oesCropLoc, cropU0, cropV0, cropUScale, cropVScale)
    }

    private val viewportProbe = ByteBuffer.allocateDirect(48 * 48 * 4)

    internal fun probeVideoViewport(
        oesTextureId: Int,
        stMatrix: FloatArray,
        surfaceW: Int,
        surfaceH: Int,
        fitted: VideoViewport,
    ): VideoViewport? {
        val size = 48
        val probe = createFbo(size, size, GLES30.GL_RGBA8) ?: return null
        try {
            captureVideo(probe, oesTextureId, stMatrix, VideoViewport(0, 0, surfaceW, surfaceH), surfaceW, surfaceH)
            viewportProbe.clear()
            GLES30.glReadPixels(0, 0, size, size, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, viewportProbe)
            val vertical = fitted.height != surfaceH
            return fitted.locateInCanvas(surfaceW, surfaceH, size) { line ->
                (0 until size).count { column ->
                    val pixel = (if (vertical) line * size + column else column * size + line) * 4
                    (viewportProbe.get(pixel).toInt() and 255) > 10 ||
                        (viewportProbe.get(pixel + 1).toInt() and 255) > 10 ||
                        (viewportProbe.get(pixel + 2).toInt() and 255) > 10
                }
            }
        } finally {
            deleteFbo(probe)
        }
    }

    private fun captureVideo(
        target: FboTex,
        oesTex: Int,
        matrix: FloatArray,
        viewport: VideoViewport,
        surfaceW: Int,
        surfaceH: Int,
    ) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, target.fbo)
        GLES30.glViewport(0, 0, target.width, target.height)
        drawOes(oesTex, matrix, viewport.x.toFloat() / surfaceW, viewport.y.toFloat() / surfaceH,
            viewport.width.toFloat() / surfaceW, viewport.height.toFloat() / surfaceH)
    }

    internal fun drawVideoTexture(texture: FboTex, viewport: VideoViewport) {
        drawVideoTexture(texture.tex, viewport)
    }

    internal fun drawVideoTexture(texture: Int, viewport: VideoViewport) {
        beginVideoOutput(viewport)
        drawBlit(texture, 0, 0, SuperResolutionQuality.BALANCED)
    }

    internal fun copyVideoTexture(texture: Int, target: FboTex) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, target.fbo)
        GLES30.glViewport(0, 0, target.width, target.height)
        drawBlit(texture, 0, 0, SuperResolutionQuality.BALANCED)
    }

    internal fun beginVideoOutput(viewport: VideoViewport) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glViewport(viewport.x, viewport.y, viewport.width, viewport.height)
    }

    private fun clearWindow(width: Int, height: Int) = beginVideoOutput(VideoViewport(0, 0, width, height))

    internal fun linkFilter(fragmentSource: String, glslVersion: Int = 300): Int =
        linkProgram(VERTEX_SHADER_PASS.replaceFirst("#version 300", "#version $glslVersion"), fragmentSource)

    private fun drawOesTexture(
        oesTextureId: Int,
        stMatrix: FloatArray,
        texLoc: Int,
        matrixLoc: Int,
        cropLoc: Int,
        cropU0: Float,
        cropV0: Float,
        cropUScale: Float,
        cropVScale: Float,
    ) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glUniform1i(texLoc, 0)
        GLES30.glUniformMatrix4fv(matrixLoc, 1, false, stMatrix, 0)
        GLES30.glUniform4f(cropLoc, cropU0, cropV0, cropUScale, cropVScale)
        drawFullscreenQuad()
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }

    private fun drawBlit(texId: Int, detailW: Int, detailH: Int, quality: SuperResolutionQuality) {
        GLES30.glUseProgram(blitProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glUniform1i(blitTexLoc, 0)
        val detail = if (detailW > 0 && detailH > 0) {
            GLES30.glUniform2f(blitPixelLoc, 1f / detailW, 1f / detailH)
            when (quality) {
                SuperResolutionQuality.FAST -> 0.3f
                SuperResolutionQuality.BALANCED -> 0.55f
                SuperResolutionQuality.HIGH -> 0.85f
            }
        } else 0f
        GLES30.glUniform1f(blitDetailLoc, detail)
        drawFullscreenQuad()
    }

    private fun logDiagnosticPixelIfNeeded(
        vpX: Int, vpY: Int, vpW: Int, vpH: Int,
        videoW: Int, videoH: Int, surfW: Int, surfH: Int,
        tag: String
    ) {
        totalFrames++
        if (totalFrames == 30) {
            val err = GLES30.glGetError()
            XposedBridge.log(
                "BiliAnime4K-GL: frame#$totalFrames $tag video=${videoW}x${videoH} surf=${surfW}x${surfH} vp=($vpX,$vpY,${vpW}x${vpH}) glErr=0x${Integer.toHexString(err)}"
            )
        }
    }

    internal fun drawFullscreenQuad() {
        GLES30.glBindVertexArray(quadVao)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)
    }

    private fun ensureChainCompiled(chain: List<String>) {
        if (chain == currentChainKey) return
        releaseCompiledPasses()
        currentChainKey = chain.toList()
        if (chain.isEmpty()) return
        for (fileName in chain) {
            try {
                val parsed = ShaderAssetLoader.loadParsedShader(fileName)
                for (pass in parsed) {
                    val prog = linkProgram(VERTEX_SHADER_PASS, pass.fragmentShaderSource)
                    if (prog == 0) {
                        Log.e(TAG, "Failed to compile pass: ${pass.desc} in $fileName")
                        continue
                    }
                    val names = pass.boundUniformNames
                    val samplerLocs = IntArray(names.size) { GLES30.glGetUniformLocation(prog, "u_${names[it]}") }
                    val sizeLocs = IntArray(names.size) { GLES30.glGetUniformLocation(prog, "u_${names[it]}_size") }
                    val ptLocs = IntArray(names.size) { GLES30.glGetUniformLocation(prog, "u_${names[it]}_pt") }
                    val nearScreenCondition = pass.whenExpr?.replace(MIN_UPSCALE_RATIO_PATTERN, "1.0")
                    val compiled = CompiledPass(pass, nearScreenCondition, prog, samplerLocs, sizeLocs, ptLocs)
                    if (pass.hook == "PREKERNEL") {
                        prekernelPasses += compiled
                    } else {
                        mainPasses += compiled
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Error loading shader $fileName", t)
            }
        }
        Log.i(TAG, "Compiled Anime4K chain (${chain.size} files -> ${mainPasses.size} MAIN + ${prekernelPasses.size} PREKERNEL passes)")
    }

    private fun componentsToFormat(components: Int): Int = when (components) {
        1 -> GLES30.GL_R16F
        2 -> GLES30.GL_RG16F
        else -> GLES30.GL_RGBA16F // RGB16F is not color-renderable in GLES 3.0
    }

    private fun acquireFbo(width: Int, height: Int, internalFormat: Int, inUse: MutableSet<FboTex>): FboTex {
        for (f in fboPool) {
            if (f !in inUse && f.width == width && f.height == height && f.internalFormat == internalFormat) {
                inUse += f
                return f
            }
        }
        val created = checkNotNull(createFbo(width, height, internalFormat))
        fboPool += created
        inUse += created
        return created
    }

    internal fun deleteFbo(fbo: FboTex) {
        GLES30.glDeleteFramebuffers(1, intArrayOf(fbo.fbo), 0)
        GLES30.glDeleteTextures(1, intArrayOf(fbo.tex), 0)
    }

    internal fun createFbo(width: Int, height: Int, internalFormat: Int): FboTex? {
        val texIds = IntArray(1)
        val fboIds = IntArray(1)
        GLES30.glGenTextures(1, texIds, 0)
        GLES30.glGenFramebuffers(1, fboIds, 0)

        val format = when (internalFormat) {
            GLES30.GL_R8, GLES30.GL_R16F -> GLES30.GL_RED
            GLES30.GL_RG16F -> GLES30.GL_RG
            else -> GLES30.GL_RGBA
        }

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texIds[0])
        val type = when (internalFormat) {
            GLES30.GL_R8, GLES30.GL_RGBA8 -> GLES30.GL_UNSIGNED_BYTE
            GLES30.GL_RGB10_A2 -> GLES30.GL_UNSIGNED_INT_2_10_10_10_REV
            else -> GLES30.GL_HALF_FLOAT
        }
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, internalFormat, width, height, 0, format, type, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboIds[0])
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texIds[0], 0
        )
        val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        val fbo = FboTex(fboIds[0], texIds[0], width, height, internalFormat)
        if (status != GLES30.GL_FRAMEBUFFER_COMPLETE || fbo.fbo == 0 || fbo.tex == 0) {
            val msg = "FBO incomplete: 0x${Integer.toHexString(status)} (${width}x${height} fmt=0x${Integer.toHexString(internalFormat)})"
            Log.e(TAG, msg)
            XposedBridge.log("BiliAnime4K-GL: $msg")
            deleteFbo(fbo)
            return null
        }
        return fbo
    }

    private fun trimFboPool(inUse: Set<FboTex>) {
        if (fboPool.size <= 24) return
        val iter = fboPool.iterator()
        while (iter.hasNext() && fboPool.size > 16) {
            val f = iter.next()
            if (f !in inUse) {
                deleteFbo(f)
                iter.remove()
            }
        }
    }

    private fun updateStats(
        videoW: Int,
        videoH: Int,
        upscaledW: Int,
        upscaledH: Int,
        vpW: Int,
        vpH: Int,
        surfW: Int,
        surfH: Int,
        passes: Int,
        startNs: Long,
        active: Boolean,
        config: Anime4KState,
        portraitBypassed: Boolean = false,
        blocked: Boolean = false,
        uhdSource: Boolean = false,
        uhdUpscaled: Boolean = false,
    ) {
        val nowNs = System.nanoTime()
        val renderMs = (nowNs - startNs) / 1_000_000f
        fpsFrameCount++
        val elapsedNs = nowNs - fpsLastTimeNs
        if (elapsedNs >= 500_000_000L) {
            measuredFps = fpsFrameCount * 1_000_000_000f / elapsedNs
            fpsFrameCount = 0
            fpsLastTimeNs = nowNs
        }
        if (latestStats.isPortraitBypassed != portraitBypassed ||
            (config.landscapeOnly && latestStats.isActive != active)
        ) {
            Log.i(TAG, "Orientation policy: portraitBypassed=$portraitBypassed, shaderPasses=$passes")
        }
        latestStats = RenderStats(
            videoWidth = videoW,
            videoHeight = videoH,
            upscaledWidth = upscaledW,
            upscaledHeight = upscaledH,
            viewportWidth = vpW,
            viewportHeight = vpH,
            surfaceWidth = surfW,
            surfaceHeight = surfH,
            activePasses = passes,
            lastRenderMs = renderMs,
            fps = measuredFps,
            isResolutionBlocked = blocked,
            isUhdSource = uhdSource,
            isUhdUpscaled = uhdUpscaled,
            isPortraitBypassed = portraitBypassed,
            isActive = active,
            modeLabel = if (active) {
                "${config.mode.label}·${config.quality.label}"
            } else {
                config.mode.label
            },
        )
    }

    private fun linkProgram(vertexSrc: String, fragmentSrc: String, bindDefaultAttribs: Boolean = false): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertexSrc)
        if (vs == 0) return 0
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSrc)
        if (fs == 0) {
            GLES30.glDeleteShader(vs)
            return 0
        }
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        if (bindDefaultAttribs) {
            GLES30.glBindAttribLocation(prog, 0, "aPos")
            GLES30.glBindAttribLocation(prog, 1, "aTexCoord")
        }
        GLES30.glLinkProgram(prog)
        val status = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, status, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (status[0] == 0) {
            val info = GLES30.glGetProgramInfoLog(prog)
            Log.e(TAG, "Program link error: $info")
            XposedBridge.log("BiliAnime4K-GL: Program link error: $info")
            GLES30.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val info = GLES30.glGetShaderInfoLog(shader)
            Log.e(TAG, "Shader compile error: $info")
            XposedBridge.log("BiliAnime4K-GL: Shader compile error: $info")
            GLES30.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private fun releaseCompiledPasses() {
        for (cp in mainPasses) GLES30.glDeleteProgram(cp.program)
        for (cp in prekernelPasses) GLES30.glDeleteProgram(cp.program)
        mainPasses.clear()
        prekernelPasses.clear()
        currentChainKey = emptyList()
    }

    fun release() {
        releaseCompiledPasses()
        fboPool.forEach(::deleteFbo)
        fboPool.clear()
        if (oesProgram != 0) { GLES30.glDeleteProgram(oesProgram); oesProgram = 0 }
        if (blitProgram != 0) { GLES30.glDeleteProgram(blitProgram); blitProgram = 0 }
        if (quadVao != 0) { GLES30.glDeleteVertexArrays(1, intArrayOf(quadVao), 0); quadVao = 0 }
        if (quadVbo != 0) { GLES30.glDeleteBuffers(1, intArrayOf(quadVbo), 0); quadVbo = 0 }
    }
}
