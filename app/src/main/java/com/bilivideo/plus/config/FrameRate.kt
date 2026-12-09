package com.bilivideo.plus.config

data class FrameRate private constructor(val fps: Int) {
    val label get() = if (fps == 0) "关闭" else "$fps FPS"

    companion object {
        val supportedFps = 24..165
        val OFF = FrameRate(0)
        val FPS_60 = FrameRate(60)
        val presets = listOf(FrameRate(48), FPS_60, FrameRate(90), FrameRate(120), FrameRate(144), FrameRate(165))

        fun fromFps(fps: Int): FrameRate = if (fps in supportedFps) FrameRate(fps) else OFF
    }
}
