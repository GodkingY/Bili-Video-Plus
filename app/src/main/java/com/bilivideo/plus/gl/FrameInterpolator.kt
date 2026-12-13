package com.bilivideo.plus.gl

import android.opengl.GLES30
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import com.bilivideo.plus.config.FrameRate
import com.bilivideo.plus.config.InterpolationMode
import com.bilivideo.plus.config.LsfgOptions
import com.bilivideo.plus.lsfg.LsfgResourceException
import com.bilivideo.plus.lsfg.LsfgResources
import io.github.ivorisnoob.smoothmotion.core.ComputeMotionEngine
import io.github.ivorisnoob.smoothmotion.core.GlFrame
import io.github.ivorisnoob.smoothmotion.core.MotionGl
import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.ceil

enum class InterpolationStatus {
    MEASURING, ACTIVE, SOURCE_AT_TARGET, UNAVAILABLE, BYPASSED
}

data class InterpolationStats(
    val target: FrameRate,
    val status: InterpolationStatus,
    val sourceFps: Float = 0f,
    val submittedFps: Float = 0f,
    val generatedFps: Float = 0f,
    val mode: InterpolationMode = InterpolationMode.REALTIME,
    val fixedMultiplier: Int = 0,
    val effectiveFps: Float = 0f,
    val detail: String? = null,
)

/** Captures decoder frames and presents them on a separate, fixed output clock on the EGL thread. */
internal class FrameInterpolator(
    private val engine: Anime4KGlEngine,
    private val captureFormat: Int,
    private val handler: Handler,
    private val present: (Long) -> Boolean,
    private val canPresent: (FrameRate) -> Boolean,
) {
    companion object {
        private const val TAG = "BiliAnime4K-Interp"
        private const val SECOND = 1_000_000_000L
        private const val MS = 1_000_000L
        private const val RENDER_LEAD = 10 * MS
        private const val SOURCE_BUFFERS = 6
    }

    private data class Geometry(val width: Int, val height: Int, val area: VideoViewport)

    private class Captured(val texture: Anime4KGlEngine.FboTex) {
        val frame = GlFrame(texture.tex, texture.fbo, texture.width, texture.height)
        var time = 0L
    }

    private val motion = ComputeMotionEngine()
    private val mpvRx = MpvRxMotionEngine(engine)
    private val lsfg = LsfgMotionEngine(engine, handler)
    private var mode = InterpolationMode.REALTIME
    private var lsfgOptions = LsfgOptions()
    private var lsfgMultiplier = 0
    private var fixedMultiplier = 0
    private val available = ArrayDeque<Captured>()
    private val queued = ArrayDeque<Captured>()
    private var geometry: Geometry? = null
    private var sourceWidth = 0
    private var sourceHeight = 0
    private var outputFrame: GlFrame? = null
    private var target = FrameRate.OFF
    private var built = false
    private var failed = false
    private var failureDetail: String? = null
    private var failedImportVersion = 0L
    private var nextImportCheck = 0L
    private var motionReference = 0L
    private var motionBefore = 0L
    private var motionAfter = 0L
    private var lastLsfgInput = 0L

    private var nextOutput = 0L
    private var outputDelay = 0L
    private var lastPresentedSource = 0L
    private var previousTimestamp = 0L
    private var previousArrival = 0L
    private var previousCapture = 0L
    private var period = 0L
    private val recentIntervals = LongArray(12)
    private var cadenceSamples = 0
    private var intervalCursor = 0
    private var totalIntervalTime = 0L
    private var sourceAtTarget = false
    private var windowStart = 0L
    private var submitted = 0
    private var generated = 0
    private var expired = 0L

    @Volatile var stats: InterpolationStats? = null
        private set

    private val tick = Runnable { renderTick() }

    /** Returns false for an immediate original-frame redraw using the ordinary proxy path. */
    fun onFrame(
        rate: FrameRate,
        requestedMode: InterpolationMode,
        multiplier: Int,
        options: LsfgOptions,
        timestamp: Long,
        arrival: Long,
        videoWidth: Int,
        videoHeight: Int,
        inputWidth: Int,
        inputHeight: Int,
        area: VideoViewport,
        captureFrame: (Anime4KGlEngine.FboTex) -> Unit,
    ): Boolean {
        val hdr = captureFormat == GLES30.GL_RGB10_A2
        val activeMode = if (hdr && (requestedMode != InterpolationMode.LSFG ||
            (!options.hdr && !options.bypass))
        ) {
            InterpolationMode.REALTIME
        } else requestedMode
        if (activeMode == InterpolationMode.LSFG && nextImportCheck != 0L && arrival >= nextImportCheck) {
            nextImportCheck = arrival + SECOND
            if (LsfgResources.playerImportVersion() != failedImportVersion) reset()
        }
        val engineChanged = mode != activeMode
        val optionsChanged = activeMode == InterpolationMode.LSFG && lsfgOptions != options
        if (target != rate || fixedMultiplier != multiplier || engineChanged || optionsChanged) {
            reset()
            target = rate
            fixedMultiplier = multiplier
            if (engineChanged) {
                releaseMotion()
                built = false
            }
            mode = activeMode
            lsfgOptions = options
        }
        if (mode == InterpolationMode.LSFG && options.bypass) {
            publish(InterpolationStatus.BYPASSED)
            return false
        }
        val key = Geometry(inputWidth, inputHeight, area)
        if (key != geometry) {
            clearPending()
            clearBuffers()
            geometry = key
        }
        if (sourceWidth != videoWidth || sourceHeight != videoHeight) {
            clearPending()
            sourceWidth = videoWidth
            sourceHeight = videoHeight
        }
        if (failed) {
            publish(InterpolationStatus.UNAVAILABLE)
            return false
        }
        val delta = timestamp - previousTimestamp
        val gap = previousArrival != 0L && arrival - previousArrival > 150 * MS
        if (gap || (timestamp > 0 && previousTimestamp > 0 && (delta < 0 || delta > 240 * MS))) {
            clearPending()
        }
        if (timestamp > 0 && timestamp == previousTimestamp) return true
        updateCadence(timestamp, arrival)
        if (fixedMultiplier == 0 && cadenceSamples >= 4) {
            val threshold = if (sourceAtTarget) rate.fps - 3f else rate.fps - 1f
            sourceAtTarget = sourceFps() >= threshold
        }
        val minimumSamples = if (mode == InterpolationMode.LSFG) 4 else 2
        if (cadenceSamples < minimumSamples || sourceAtTarget) {
            if (queued.isNotEmpty()) clearOutput()
            publish(if (sourceAtTarget) InterpolationStatus.SOURCE_AT_TARGET else InterpolationStatus.MEASURING)
            return false
        }

        try {
            if (mode == InterpolationMode.LSFG && nextOutput == 0L) {
                // The Vulkan engine produces integer phases. Only fixed-multiplier mode
                // uses that phase count to set the output clock.
                val multiplier = if (fixedMultiplier != 0) fixedMultiplier else
                    ceil(rate.fps / sourceFps()).toInt().coerceIn(2, 8)
                if (lsfgMultiplier != 0 && lsfgMultiplier != multiplier) {
                    clearBuffers()
                    geometry = key
                }
                lsfgMultiplier = multiplier
            }
            prepare(key)
            val capture = available.pollFirst() ?: queued.removeFirst()
            try {
                captureFrame(capture.texture)
                MotionGl.checkGlError()
            } catch (error: RuntimeException) {
                available.addLast(capture)
                throw error
            }
            capture.time = captureTime(arrival)
            queued.addLast(capture)
            if (nextOutput == 0L) {
                outputDelay = if (mode == InterpolationMode.LSFG) {
                    // Keep a pair ready on either side of the asynchronous Vulkan job.
                    (period * 2 + renderLead() + lsfgOptions.pacing.bufferingMs * MS).coerceIn(50 * MS, 170 * MS)
                } else {
                    (period + renderLead() + 5 * MS).coerceIn(40 * MS, 110 * MS)
                }
                // Leave the last directly shown frame on screen until the first buffered frame is due.
                nextOutput = capture.time + outputDelay
                Log.i(TAG, "target=${scheduledFps()} fixedMultiplier=$fixedMultiplier " +
                    "lsfgPhases=$lsfgMultiplier buffering=${outputDelay / MS}ms")
            }
            prepareLsfgOutput()
            scheduleTick()
            publish(InterpolationStatus.ACTIVE)
        } catch (error: RuntimeException) {
            disable(error)
            return false
        }
        return true
    }

    private fun captureTime(arrival: Long): Long {
        if (previousCapture == 0L) {
            previousCapture = arrival
        } else {
            val expected = previousCapture + period
            // Follow the decoder without turning callback jitter into uneven animation phases.
            previousCapture = if (mode == InterpolationMode.LSFG && !lsfgOptions.smoothPacing) {
                arrival.coerceAtLeast(previousCapture + period / 2)
            } else if (abs(arrival - expected) > period / 2) {
                arrival.coerceAtLeast(previousCapture + period / 2)
            } else {
                val weight = if (mode == InterpolationMode.LSFG) lsfgOptions.pacing.jitterWeight else 0.2f
                expected + ((arrival - expected) * weight).toLong()
            }
        }
        return previousCapture
    }

    private fun scheduleTick() {
        handler.removeCallbacks(tick)
        val latest = queued.peekLast() ?: return
        if (!canPresent(target) || (queued.size == 1 && latest.time == lastPresentedSource)) return
        val delay = (nextOutput - renderLead() - System.nanoTime()).coerceAtLeast(0L)
        handler.postAtTime(tick, SystemClock.uptimeMillis() + (delay + MS - 1) / MS)
    }

    private fun prepareLsfgOutput() {
        if (mode != InterpolationMode.LSFG || nextOutput == 0L || queued.size < 2 || failed) return
        val nextSample = nextOutput - outputDelay
        val frames = queued.iterator()
        var before = frames.next()
        while (frames.hasNext()) {
            val after = frames.next()
            if (after.time > lastLsfgInput && after.time > nextSample) {
                if (lsfg.enqueue(before.frame, after.frame, before.time, after.time, nextSample,
                        lsfgOptions.sceneThreshold, ::onLsfgOutputReady)) {
                    lastLsfgInput = after.time
                }
                return
            }
            before = after
        }
    }

    private fun onLsfgOutputReady() {
        try {
            prepareLsfgOutput()
        } catch (error: RuntimeException) {
            disable(error)
        }
    }

    private fun renderTick() {
        val area = geometry?.area ?: return
        val targetFrame = outputFrame ?: return
        if (!canPresent(target) || queued.isEmpty()) return
        val step = outputInterval()
        val now = System.nanoTime()
        if (now > nextOutput + step / 2) {
            val passed = (now - nextOutput + step / 2) / step
            expired += passed
            nextOutput += passed * step
        }
        val due = nextOutput
        val sample = due - outputDelay
        nextOutput += step
        while (queued.size > 1) {
            val frames = queued.iterator()
            frames.next()
            if (frames.next().time > sample) break
            available.addLast(queued.removeFirst())
        }
        val frames = queued.iterator()
        val before = frames.next()
        val after = if (frames.hasNext()) frames.next() else null
        try {
            val snap = minOf(2 * MS, step / 8)
            val synthetic = if (after != null && sample - before.time > snap &&
                after.time - sample > snap && after.time - before.time <= period * 2
            ) {
                if (mode != InterpolationMode.LSFG) estimate(before, after)
                val span = (after.time - before.time).toFloat()
                val phase = (sample - before.time) / span
                when (mode) {
                    InterpolationMode.REALTIME -> {
                        engine.beginVideoOutput(area)
                        motion.compose(before.frame, after.frame, targetFrame, phase, step / span, area.x, area.y)
                        true
                    }
                    InterpolationMode.LSFG -> lsfg.compose(before.time, after.time, phase, area)
                    else -> {
                        mpvRx.compose(before.frame, after.frame, phase, area)
                        true
                    }
                }
            } else false
            if (!synthetic) {
                val source = if (after != null && abs(after.time - sample) < abs(before.time - sample)) after else before
                engine.drawVideoTexture(source.texture, area)
                lastPresentedSource = source.time
            }
            if (present(maxOf(due, System.nanoTime()))) record(synthetic)
            prepareLsfgOutput()
        } catch (error: RuntimeException) {
            queued.peekLast()?.let {
                engine.drawVideoTexture(it.texture, area)
                present(System.nanoTime())
            }
            disable(error)
        }
        scheduleTick()
    }

    private fun estimate(before: Captured, after: Captured) {
        if (motionBefore == before.time && motionAfter == after.time) return
        if (mode == InterpolationMode.REALTIME) {
            if (motionReference != before.time) {
                motion.forgetHistory()
                motion.prepareReference(before.frame)
            }
            motion.estimate(after.frame)
            motion.promoteCurrent()
        } else {
            mpvRx.estimate(before.frame, after.frame, before.time, after.time)
        }
        motionBefore = before.time
        motionAfter = after.time
        motionReference = after.time
    }

    private fun prepare(key: Geometry) {
        if (available.isNotEmpty() || queued.isNotEmpty()) return
        if (mode == InterpolationMode.REALTIME) {
            if (!built) {
                check(MotionGl.glesVersion() >= 32) { "OpenGL ES 3.2 is required" }
                motion.build()
                built = true
            }
            motion.configure(key.width, key.height)
        } else if (mode == InterpolationMode.LSFG) {
            lsfg.configure(key.width, key.height, captureFormat == GLES30.GL_RGB10_A2,
                lsfgOptions, lsfgMultiplier - 1)
        } else {
            mpvRx.configure(key.width, key.height)
        }
        outputFrame = GlFrame(0, 0, key.area.width, key.area.height)
        repeat(if (mode == InterpolationMode.LSFG) lsfgOptions.queueDepth else SOURCE_BUFFERS) {
            val texture = checkNotNull(engine.createFbo(key.width, key.height, captureFormat))
            available.addLast(Captured(texture))
        }
        Log.i(TAG, "$mode GLES capture ${key.width}x${key.height} " +
            "format=0x${captureFormat.toString(16)}")
    }

    private fun disable(error: RuntimeException) {
        Log.e(TAG, "$mode motion rendering failed, falling back to original frames", error)
        failed = true
        failureDetail = error.message?.take(140)
        if (error is LsfgResourceException) {
            failedImportVersion = LsfgResources.playerImportVersion()
            nextImportCheck = System.nanoTime() + SECOND
        }
        clearOutput()
        clearBuffers()
        releaseMotion()
        built = false
        publish(InterpolationStatus.UNAVAILABLE)
    }

    private fun updateCadence(timestamp: Long, arrival: Long) {
        val wall = arrival - previousArrival
        val input = timestamp - previousTimestamp
        val delta = if (previousTimestamp > 0 && input in 5 * MS..130 * MS &&
            abs(input - wall) < maxOf(12 * MS, wall / 3)
        ) input else wall
        if (previousArrival != 0L && delta in 5 * MS..130 * MS) {
            val sample = if (cadenceSamples < 4) delta else delta.coerceIn(period / 2, period * 2)
            totalIntervalTime += sample - recentIntervals[intervalCursor]
            recentIntervals[intervalCursor] = sample
            intervalCursor = (intervalCursor + 1) % recentIntervals.size
            cadenceSamples = (cadenceSamples + 1).coerceAtMost(recentIntervals.size)
            period = (totalIntervalTime / cadenceSamples).coerceAtLeast(5 * MS)
        }
        previousTimestamp = timestamp
        previousArrival = arrival
    }

    fun clearPending() {
        clearOutput()
        previousTimestamp = 0
        previousArrival = 0
        period = 0
        cadenceSamples = 0
        intervalCursor = 0
        totalIntervalTime = 0
        recentIntervals.fill(0)
        sourceAtTarget = false
        if (target != FrameRate.OFF) publish(InterpolationStatus.MEASURING)
    }

    private fun clearOutput() {
        handler.removeCallbacks(tick)
        available.addAll(queued)
        queued.clear()
        when (mode) {
            InterpolationMode.REALTIME -> motion.forgetHistory()
            InterpolationMode.LSFG -> lsfg.forgetHistory()
            else -> mpvRx.forgetHistory()
        }
        motionReference = 0L
        motionBefore = 0L
        motionAfter = 0L
        lastLsfgInput = 0L
        nextOutput = 0L
        previousCapture = 0L
        lastPresentedSource = 0L
    }

    fun reset() {
        target = FrameRate.OFF
        fixedMultiplier = 0
        clearPending()
        clearBuffers()
        failed = false
        failureDetail = null
        nextImportCheck = 0L
        windowStart = 0L
        submitted = 0
        generated = 0
        expired = 0
        stats = null
    }

    fun release() {
        reset()
        motion.release()
        mpvRx.release()
        lsfg.release()
    }

    private fun releaseMotion() {
        when (mode) {
            InterpolationMode.REALTIME -> motion.release()
            InterpolationMode.LSFG -> lsfg.release()
            else -> mpvRx.release()
        }
    }

    private fun clearBuffers() {
        if (mode == InterpolationMode.LSFG) lsfg.release()
        lsfgMultiplier = 0
        available.forEach { engine.deleteFbo(it.texture) }
        available.clear()
        outputFrame = null
        geometry = null
    }

    fun recordDirectFrame() {
        if (stats != null) record(synthetic = false)
    }

    private fun sourceFps() = if (cadenceSamples > 0) SECOND.toFloat() / period else 0f

    private fun renderLead(): Long = if (mode == InterpolationMode.LSFG && lsfgOptions.vsync) {
        RENDER_LEAD + (lsfgOptions.presentSlackMs - 2) * MS
    } else RENDER_LEAD

    private fun outputInterval(): Long {
        return if (fixedMultiplier != 0 && period > 0) period / fixedMultiplier else SECOND / target.fps
    }

    private fun scheduledFps(): Float =
        if (fixedMultiplier != 0 && period == 0L) 0f else SECOND.toFloat() / outputInterval()

    private fun publish(status: InterpolationStatus) {
        val current = stats ?: InterpolationStats(target, status, mode = mode, fixedMultiplier = fixedMultiplier)
        if (current.status != status) Log.i(TAG, "target=${target.fps} status=$status")
        stats = current.copy(
            status = status,
            sourceFps = sourceFps(),
            effectiveFps = scheduledFps(),
            detail = failureDetail,
        )
    }

    private fun record(synthetic: Boolean) {
        val now = System.nanoTime()
        if (windowStart == 0L) windowStart = now
        submitted++
        if (synthetic) generated++
        val elapsed = now - windowStart
        if (elapsed >= SECOND) {
            val output = submitted * SECOND.toFloat() / elapsed
            val added = generated * SECOND.toFloat() / elapsed
            val current = stats ?: InterpolationStats(target, InterpolationStatus.MEASURING,
                mode = mode, fixedMultiplier = fixedMultiplier)
            stats = current.copy(submittedFps = output, generatedFps = added)
            val upscale = engine.latestStats.takeIf { it.isActive }
            val processing = upscale?.let { "${it.upscaledWidth}x${it.upscaledHeight}/${it.activePasses}p" } ?: "off"
            Log.i(TAG, "target=${current.effectiveFps} fixedMultiplier=$fixedMultiplier " +
                "resolution=${sourceWidth}x$sourceHeight source=${sourceFps()} " +
                "submitted=$output synthetic=$added expired=$expired upscale=$processing state=${current.status} mode=$mode")
            submitted = 0
            generated = 0
            expired = 0
            windowStart = now
        }
    }
}
