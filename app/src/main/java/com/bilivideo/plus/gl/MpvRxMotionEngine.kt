package com.bilivideo.plus.gl

import android.opengl.GLES30
import android.opengl.GLES20.*
import android.opengl.GLES30.glTexStorage2D
import android.opengl.GLES31.*
import com.bilivideo.plus.shader.ShaderAssetLoader
import io.github.ivorisnoob.smoothmotion.core.GlFrame
import io.github.ivorisnoob.smoothmotion.core.MotionGl
import kotlin.math.roundToInt

/** GLES host for the FongMi/mpv optical-flow shaders. Runs on the player's EGL thread. */
internal class MpvRxMotionEngine(private val engine: Anime4KGlEngine) {
    private companion object {
        const val LEVELS = 3
        const val ANALYSIS_LONG_EDGE = 320
        const val MATCH_RADIUS = 6
        val include = Regex("""(?m)^#include "([a-z_]+\.inc)"$""")
    }

    private data class Image(val id: Int, val width: Int, val height: Int)

    private class Program(val id: Int) {
        private val locations = mutableMapOf<String, Int>()

        fun use(vararg inputs: Pair<String, Int>) {
            glUseProgram(id)
            inputs.forEachIndexed { index, (name, texture) ->
                glActiveTexture(GL_TEXTURE0 + index)
                glBindTexture(GL_TEXTURE_2D, texture)
                glUniform1i(location(name), index)
            }
        }

        fun location(name: String) = locations.getOrPut(name) { glGetUniformLocation(id, name) }
    }

    private val programs = linkedMapOf<String, Program>()
    private val images = mutableListOf<Image>()
    private var pyramid = emptyArray<Array<Image>>()
    private var vectors = emptyArray<Array<Image>>()
    private var evidence = emptyArray<Image>()
    private var reconstructed = emptyArray<Image>()
    private var warps = emptyArray<Image>()
    private lateinit var translation: Image
    private lateinit var translationCosts: Image
    private lateinit var scene: Image
    private var output: Anime4KGlEngine.FboTex? = null
    private var width = 0
    private var height = 0
    private var previousCurrent = 0L

    fun configure(width: Int, height: Int) {
        if (this.width == width && this.height == height && output != null) return
        check(MotionGl.glesVersion() >= 32) { "OpenGL ES 3.2 is required" }
        if (programs.isEmpty()) {
            for (name in listOf("pyramid", "match", "translation_cost", "translation_select", "refine",
                "evidence", "reconstruct", "scene", "warp", "synthesis")) {
                val text = include.replace(ShaderAssetLoader.loadRawShader("mpvrx/$name.glsl")) {
                    ShaderAssetLoader.loadRawShader("mpvrx/${it.groupValues[1]}")
                }
                val id = if (name == "synthesis") engine.linkFilter(text, glslVersion = 320)
                else compileCompute(name, text)
                check(id != 0) { "mpvRx $name program could not be created" }
                programs[name] = Program(id)
            }
        }
        clearImages()
        this.width = width
        this.height = height
        val scale = minOf(1f, ANALYSIS_LONG_EDGE.toFloat() / maxOf(width, height))
        var w = maxOf(8, (width * scale).roundToInt())
        var h = maxOf(8, (height * scale).roundToInt())
        pyramid = Array(LEVELS) {
            val level = Array(2) { image(w, h) }
            w = (w + 1) / 2
            h = (h + 1) / 2
            level
        }
        vectors = Array(LEVELS) { level ->
            val spacing = if (level == LEVELS - 1) 4 else 8
            val base = pyramid[level][0]
            Array(2) { image(divUp(base.width, spacing), divUp(base.height, spacing)) }
        }
        val grid = vectors[0][0]
        val base = pyramid[0][0]
        evidence = Array(2) { image(grid.width, grid.height) }
        reconstructed = Array(2) { image(grid.width, grid.height) }
        warps = Array(2) { image(base.width, base.height) }
        val radius = MATCH_RADIUS shl (LEVELS - 1)
        translationCosts = image(
            2 * minOf(radius, (base.width - 1) / 2) + 1,
            2 * minOf(radius, (base.height - 1) / 2) + 1,
        )
        translation = image(1, 1)
        scene = image(1, 1)
        output = checkNotNull(engine.createFbo(width, height, GLES30.GL_RGBA8))
        MotionGl.checkGlError()
    }

    fun estimate(first: GlFrame, second: GlFrame, firstTime: Long, secondTime: Long) {
        if (previousCurrent == firstTime) {
            for (level in pyramid) {
                val previous = level[0]
                level[0] = level[1]
                level[1] = previous
            }
        } else {
            buildPyramid(first, 0)
        }
        buildPyramid(second, 1)
        previousCurrent = secondTime
        val base = pyramid[0][0]
        val grid = vectors[0][0]
        val firstInput = "first" to base.id
        val secondInput = "second" to pyramid[0][1].id
        val forward = "forward" to grid.id
        val backward = "backward" to vectors[0][1].id

        program("translation_cost").apply {
            use(firstInput, secondInput)
            glUniform2i(location("radius"), translationCosts.width / 2, translationCosts.height / 2)
            dispatch(translationCosts)
        }
        program("translation_select").apply {
            use("costs" to translationCosts.id)
            dispatch(translation, oneGroupPerPixel = true)
        }
        for (level in LEVELS - 1 downTo 0) {
            val coarse = level == LEVELS - 1
            val program = program(if (coarse) "match" else "refine")
            for (direction in 0..1) {
                val image = pyramid[level][direction]
                val target = vectors[level][direction]
                val a = "first" to image.id
                val b = "second" to pyramid[level][1 - direction].id
                if (coarse) program.use(a, b)
                else program.use(a, b, "parent" to vectors[level + 1][direction].id)
                glUniform3i(program.location("settings"), target.width, target.height, if (coarse) MATCH_RADIUS else 2)
                glUniform2f(program.location("motion_scale"),
                    base.width.toFloat() / image.width, base.height.toFloat() / image.height)
                dispatch(target, oneGroupPerPixel = coarse)
            }
        }
        program("evidence").use(firstInput, secondInput, forward, backward)
        bindImage(1, evidence[1])
        dispatch(evidence[0])
        for (direction in 0..1) {
            program("reconstruct").apply {
                use("first" to pyramid[0][direction].id, "second" to pyramid[0][1 - direction].id,
                    "forward" to vectors[0][direction].id, "backward" to vectors[0][1 - direction].id,
                    "evidence_map" to evidence[direction].id, "translation" to translation.id)
                glUniform1i(location("direction"), direction)
                glUniform2f(location("grid_scale"),
                    base.width.toFloat() / grid.width, base.height.toFloat() / grid.height)
                dispatch(reconstructed[direction])
            }
        }
        program("scene").use(firstInput, secondInput, forward, backward)
        dispatch(scene)
        MotionGl.checkGlError()
    }

    fun compose(first: GlFrame, second: GlFrame, phase: Float, area: VideoViewport) {
        val base = pyramid[0][0]
        for (direction in 0..1) {
            program("warp").apply {
                use("forward" to reconstructed[direction].id, "backward" to reconstructed[1 - direction].id)
                glUniform2f(location("output_size"), width.toFloat(), height.toFloat())
                glUniform2f(location("map_size"), base.width.toFloat(), base.height.toFloat())
                glUniform1f(location("weight"), if (direction == 0) phase else 1f - phase)
                dispatch(warps[direction])
            }
        }
        val target = checkNotNull(output)
        MotionGl.focusFramebuffer(target.fbo, width, height)
        program("synthesis").apply {
            use("first" to first.texId, "second" to second.texId, "forward" to warps[0].id,
                "backward" to warps[1].id, "scene" to scene.id)
            glUniform2f(location("output_size"), width.toFloat(), height.toFloat())
            glUniform2f(location("motion_size"), base.width.toFloat(), base.height.toFloat())
            glUniform2f(location("projection_ratio"), (1f - phase) / phase, phase / (1f - phase))
            glUniform1f(location("alpha"), phase)
            engine.drawFullscreenQuad()
        }
        engine.drawVideoTexture(target, area)
        MotionGl.checkGlError()
    }

    fun forgetHistory() {
        previousCurrent = 0L
    }

    fun release() {
        clearImages()
        programs.values.forEach { glDeleteProgram(it.id) }
        programs.clear()
    }

    private fun clearImages() {
        forgetHistory()
        output?.let(engine::deleteFbo)
        output = null
        if (images.isNotEmpty()) glDeleteTextures(images.size, images.map { it.id }.toIntArray(), 0)
        images.clear()
    }

    private fun buildPyramid(input: GlFrame, direction: Int) {
        var source = input.texId
        var w = input.width
        var h = input.height
        for (level in pyramid) {
            val target = level[direction]
            program("pyramid").apply {
                use("source" to source)
                glUniform2f(location("source_scale"), w.toFloat() / target.width, h.toFloat() / target.height)
                dispatch(target)
            }
            source = target.id
            w = target.width
            h = target.height
        }
    }

    private fun program(name: String) = programs.getValue(name)

    private fun image(width: Int, height: Int): Image {
        val ids = IntArray(1)
        glGenTextures(1, ids, 0)
        val image = Image(ids[0], width, height)
        images.add(image)
        glBindTexture(GL_TEXTURE_2D, image.id)
        glTexStorage2D(GL_TEXTURE_2D, 1, GLES30.GL_RGBA16F, width, height)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        return image
    }

    private fun bindImage(binding: Int, image: Image) {
        glBindImageTexture(binding, image.id, 0, false, 0, GL_WRITE_ONLY, GLES30.GL_RGBA16F)
    }

    private fun dispatch(target: Image, oneGroupPerPixel: Boolean = false) {
        bindImage(0, target)
        val size = if (oneGroupPerPixel) 1 else 8
        glDispatchCompute(divUp(target.width, size), divUp(target.height, size), 1)
        glMemoryBarrier(GL_TEXTURE_FETCH_BARRIER_BIT or GL_SHADER_IMAGE_ACCESS_BARRIER_BIT)
    }

    private fun divUp(value: Int, divisor: Int) = (value + divisor - 1) / divisor

    private fun compileCompute(name: String, source: String): Int {
        val shader = glCreateShader(GL_COMPUTE_SHADER)
        try {
            val status = IntArray(1)
            glShaderSource(shader, source)
            glCompileShader(shader)
            glGetShaderiv(shader, GL_COMPILE_STATUS, status, 0)
            check(status[0] != 0) { "mpvRx $name compilation failed: ${glGetShaderInfoLog(shader)}" }
            val program = glCreateProgram()
            glAttachShader(program, shader)
            glLinkProgram(program)
            glGetProgramiv(program, GL_LINK_STATUS, status, 0)
            if (status[0] == 0) {
                val log = glGetProgramInfoLog(program)
                glDeleteProgram(program)
                error("mpvRx $name link failed: $log")
            }
            return program
        } finally {
            glDeleteShader(shader)
        }
    }
}
