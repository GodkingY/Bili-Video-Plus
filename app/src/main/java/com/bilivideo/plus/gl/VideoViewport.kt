package com.bilivideo.plus.gl

import kotlin.math.abs
import kotlin.math.roundToInt

internal data class VideoViewport(val x: Int, val y: Int, val width: Int, val height: Int) {
    companion object {
        fun fit(videoW: Int, videoH: Int, sarNum: Int, sarDen: Int, surfaceW: Int, surfaceH: Int): VideoViewport {
            val sar = if (sarNum > 0 && sarDen > 0) sarNum.toFloat() / sarDen else 1f
            val aspect = videoW * sar / videoH
            val surfaceAspect = surfaceW.toFloat() / surfaceH
            val width = if (aspect < surfaceAspect - 0.01f) {
                (surfaceH * aspect).roundToInt().coerceIn(1, surfaceW)
            } else surfaceW
            val height = if (aspect > surfaceAspect + 0.01f) {
                (surfaceW / aspect).roundToInt().coerceIn(1, surfaceH)
            } else surfaceH
            return VideoViewport((surfaceW - width) / 2, (surfaceH - height) / 2, width, height)
        }
    }

    /**
     * Find the host's offset on the padded axis. A shorter or dark image may have black
     * baked into the video. Only use its position if both edges agree with the fitted size.
     * A wider span means the host filled the canvas, so retain its entire composition.
     */
    fun locateInCanvas(surfaceW: Int, surfaceH: Int, lineCount: Int, litPixels: (Int) -> Int): VideoViewport? {
        val vertical = height != surfaceH
        val extent = if (vertical) surfaceH else surfaceW
        val fittedSize = if (vertical) height else width
        val first = (0 until lineCount).firstOrNull { litPixels(it) >= 2 } ?: return null
        val last = (lineCount - 1 downTo first).first { litPixels(it) >= 2 }
        val pxPerLine = extent.toFloat() / lineCount
        val span = (last - first + 1) * pxPerLine
        val tolerance = 2 * pxPerLine
        if (span > fittedSize + tolerance) return VideoViewport(0, 0, surfaceW, surfaceH)
        if (abs(span - fittedSize) > tolerance) return null
        val measured = first * pxPerLine
        val remaining = extent - fittedSize
        val offset = listOf(0, remaining / 2, remaining).minBy { abs(it - measured) }
        // Prefer exact alignment when the probe is close, but also allow an offset set by IJK.
        val position = if (abs(offset - measured) <= pxPerLine) offset else measured.roundToInt().coerceIn(0, remaining)
        return if (vertical) copy(y = position) else copy(x = position)
    }
}
