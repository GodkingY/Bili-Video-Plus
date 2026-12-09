package com.bilivideo.plus.gl

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES30
import com.bilivideo.plus.config.LsfgOptions
import com.bilivideo.plus.lsfg.LsfgNative
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/** Owns a shared EGL context so Vulkan waits never block the video output thread. */
internal class LsfgWorker(
    private val inputs: List<Anime4KGlEngine.FboTex>,
    hdr: Boolean,
    count: Int,
    options: LsfgOptions,
    shaders: ByteArray,
) {
    private val display = EGL14.eglGetCurrentDisplay()
    private val parent = EGL14.eglGetCurrentContext()
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "BiliAnime4K-LSFG") }
    private val framebuffers = IntArray(2)
    private var context = EGL14.EGL_NO_CONTEXT
    private var surface = EGL14.EGL_NO_SURFACE
    private var session = 0L
    private var lastEnd = 0L
    private var lastEpoch = -1L
    val outputTextures: IntArray

    init {
        try {
            outputTextures = await {
                val configId = IntArray(1)
                check(EGL14.eglQueryContext(display, parent, EGL14.EGL_CONFIG_ID, configId, 0))
                val configs = arrayOfNulls<EGLConfig>(1)
                val configCount = IntArray(1)
                check(EGL14.eglChooseConfig(display, intArrayOf(EGL14.EGL_CONFIG_ID, configId[0], EGL14.EGL_NONE),
                    0, configs, 0, 1, configCount, 0) && configCount[0] > 0) { "LSFG shared EGL config unavailable" }
                context = EGL14.eglCreateContext(display, configs[0], parent,
                    intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
                surface = EGL14.eglCreatePbufferSurface(display, configs[0],
                    intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
                check(context != EGL14.EGL_NO_CONTEXT && surface != EGL14.EGL_NO_SURFACE &&
                    EGL14.eglMakeCurrent(display, surface, surface, context)) { "LSFG shared EGL context unavailable" }
                GLES30.glGenFramebuffers(framebuffers.size, framebuffers, 0)
                for ((index, input) in inputs.withIndex()) {
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffers[index])
                    GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                        GLES30.GL_TEXTURE_2D, input.tex, 0)
                    check(GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE)
                }
                session = LsfgNative.create(inputs[0].width, inputs[0].height, count, hdr, options.performance,
                    options.halfPrecision, options.flowPercent / 100f, shaders)
                check(session != 0L) { "LSFG Vulkan 初始化失败" }
                GLES30.glFlush()
                IntArray(count) { LsfgNative.texture(session, it) }
            }
        } catch (error: RuntimeException) {
            release()
            throw error
        }
    }

    fun generate(fence: Long, start: Long, end: Long, epoch: Long, completed: (RuntimeException?) -> Unit) {
        executor.execute {
            val error = try {
                val result = try {
                    GLES30.glClientWaitSync(fence, 0, 500_000_000L)
                } finally {
                    GLES30.glDeleteSync(fence)
                }
                check(result == GLES30.GL_ALREADY_SIGNALED || result == GLES30.GL_CONDITION_SATISFIED) {
                    "LSFG input fence did not signal"
                }
                LsfgNative.generate(session, framebuffers[0], framebuffers[1], start == lastEnd && epoch == lastEpoch)
                lastEnd = end
                lastEpoch = epoch
                null
            } catch (error: RuntimeException) {
                error
            }
            completed(error)
        }
    }

    fun release() {
        try {
            await {
                if (session != 0L) LsfgNative.destroy(session)
                if (framebuffers[0] != 0) GLES30.glDeleteFramebuffers(framebuffers.size, framebuffers, 0)
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                EGL14.eglReleaseThread()
            }
        } finally {
            executor.shutdown()
        }
    }

    private fun <T> await(block: () -> T): T = try {
        executor.submit(Callable { block() }).get()
    } catch (error: ExecutionException) {
        throw error.cause as? RuntimeException ?: IllegalStateException("LSFG worker failed", error.cause)
    } catch (error: InterruptedException) {
        Thread.currentThread().interrupt()
        throw IllegalStateException("LSFG worker interrupted", error)
    }
}
