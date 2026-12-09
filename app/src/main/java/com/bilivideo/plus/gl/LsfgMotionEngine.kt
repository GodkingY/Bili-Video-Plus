package com.bilivideo.plus.gl

import android.opengl.GLES30
import android.os.Handler
import android.util.Log
import com.bilivideo.plus.config.LsfgOptions
import com.bilivideo.plus.lsfg.LsfgNative
import com.bilivideo.plus.lsfg.LsfgResources
import io.github.ivorisnoob.smoothmotion.core.GlFrame
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.roundToInt

internal class LsfgMotionEngine(private val engine: Anime4KGlEngine, private val handler: Handler) {
    private companion object {
        const val TAG = "BiliAnime4K-LSFG"
        const val SCENE_GRID = 16
    }

    private class OutputBank {
        val textures = mutableListOf<Anime4KGlEngine.FboTex>()
        var start = 0L
        var end = 0L
    }

    private var worker: LsfgWorker? = null
    private val inputs = mutableListOf<Anime4KGlEngine.FboTex>()
    private val outputs = List(2) { OutputBank() }
    private var busy = false
    private var epoch = 0L
    private var failure: RuntimeException? = null
    private var sceneBuffer: Anime4KGlEngine.FboTex? = null
    private val pixels = ByteBuffer.allocateDirect(SCENE_GRID * SCENE_GRID * 4)
    private val sceneBefore = IntArray(SCENE_GRID * SCENE_GRID)
    private val sceneAfter = IntArray(SCENE_GRID * SCENE_GRID)

    fun configure(width: Int, height: Int, hdr: Boolean, options: LsfgOptions, generated: Int) {
        check(worker == null)
        val shaders = LsfgResources.bundledShaders
        LsfgNative.load()
        val format = if (hdr) GLES30.GL_RGB10_A2 else GLES30.GL_RGBA8
        repeat(2) { inputs += checkNotNull(engine.createFbo(width, height, format)) }
        for (bank in outputs) {
            repeat(generated) { bank.textures += checkNotNull(engine.createFbo(width, height, format)) }
        }
        GLES30.glFlush()
        worker = LsfgWorker(inputs, hdr, generated, options, shaders)
        if (options.sceneProtection) {
            sceneBuffer = checkNotNull(engine.createFbo(SCENE_GRID, SCENE_GRID, GLES30.GL_RGBA8))
        }
        Log.i(TAG, "Configured ${width}x$height hdr=$hdr generated=$generated " +
            "engine=${if (options.performance) "3.1P" else "3.1"} fp16=${options.halfPrecision} flow=${options.flowPercent}%")
    }

    fun enqueue(
        before: GlFrame, after: GlFrame, start: Long, end: Long, nextSample: Long,
        threshold: Int, onReady: () -> Unit,
    ): Boolean {
        failure?.let { throw it }
        val active = worker ?: return false
        if (busy) return false
        val bank = outputs.firstOrNull { it.end == 0L || it.end <= nextSample } ?: return false
        if (isSceneCut(before, after, threshold)) return true

        engine.copyVideoTexture(before.texId, inputs[0])
        engine.copyVideoTexture(after.texId, inputs[1])
        val fence = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
        check(fence != 0L) { "LSFG could not fence input textures" }
        GLES30.glFlush()
        val inputEpoch = epoch
        bank.end = 0L
        busy = true
        active.generate(fence, start, end, inputEpoch) { error ->
            handler.post {
                if (worker === active) {
                    busy = false
                    if (error != null) {
                        failure = error
                    } else if (epoch == inputEpoch) {
                        for ((index, texture) in active.outputTextures.withIndex()) {
                            engine.copyVideoTexture(texture, bank.textures[index])
                        }
                        bank.start = start
                        bank.end = end
                    }
                    onReady()
                }
            }
        }
        return true
    }

    /** Quantize to the LSFG output phases, preserving source frames at the two endpoints. */
    fun compose(start: Long, end: Long, phase: Float, area: VideoViewport): Boolean {
        failure?.let { throw it }
        val bank = outputs.firstOrNull { it.start == start && it.end == end } ?: return false
        val count = bank.textures.size
        val frame = (phase * (count + 1)).roundToInt()
        if (frame !in 1..count) return false
        engine.drawVideoTexture(bank.textures[frame - 1], area)
        return true
    }

    private fun isSceneCut(before: GlFrame, after: GlFrame, threshold: Int): Boolean {
        val small = sceneBuffer ?: return false
        sample(before, small, sceneBefore)
        sample(after, small, sceneAfter)
        var changed = 0
        for (i in sceneBefore.indices) {
            if (abs(sceneBefore[i] - sceneAfter[i]) >= 32) changed++
        }
        return changed * 100 >= threshold * sceneBefore.size
    }

    private fun sample(frame: GlFrame, small: Anime4KGlEngine.FboTex, result: IntArray) {
        // Sample the same 16×16 grid in both images. A shader conversion keeps
        // RGB10_A2 input valid with RGBA8 readback on GLES implementations.
        engine.copyVideoTexture(frame.texId, small)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, small.fbo)
        GLES30.glReadPixels(0, 0, SCENE_GRID, SCENE_GRID, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
        for (index in result.indices) {
            val offset = index * 4
            val red = pixels[offset].toInt() and 255
            val green = pixels[offset + 1].toInt() and 255
            val blue = pixels[offset + 2].toInt() and 255
            result[index] = (54 * red + 183 * green + 19 * blue) ushr 8
        }
    }

    fun forgetHistory() {
        epoch++
        outputs.forEach { it.end = 0L }
    }

    fun release() {
        if (worker != null) GLES30.glFinish()
        worker?.release()
        worker = null
        busy = false
        failure = null
        inputs.forEach(engine::deleteFbo)
        inputs.clear()
        for (bank in outputs) {
            bank.textures.forEach(engine::deleteFbo)
            bank.textures.clear()
        }
        sceneBuffer?.let(engine::deleteFbo)
        sceneBuffer = null
        forgetHistory()
    }
}
