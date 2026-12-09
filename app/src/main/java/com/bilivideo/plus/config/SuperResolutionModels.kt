package com.bilivideo.plus.config

/**
 * 1:1 port of xiaomiao-player's super_resolution_mode.dart.
 *
 * - SuperResolutionMode: OFF and six Anime4K modes
 * - SuperResolutionQuality: 3 tiers (FAST/S, BALANCED/M, HIGH/L)
 * - Optional line filters: deblur (DoG), darken (Fast/HQ), thin (Fast/HQ)
 */
enum class SuperResolutionQuality(
    val suffix: String,
    val label: String,
    val description: String,
) {
    FAST("S", "流畅", "低 GPU 占用，速度优先"),
    BALANCED("M", "均衡", "速度与画质平衡，推荐"),
    HIGH("L", "高清", "高 GPU 占用，画质最佳");

    companion object {
        fun fromIndex(index: Int): SuperResolutionQuality =
            values().getOrElse(index) { BALANCED }
    }
}

enum class TargetResolution(
    val id: String,
    val label: String,
    val maxWidth: Int,
    val maxHeight: Int,
) {
    SCREEN("screen", "屏幕原生", 0, 0),
    QHD_2K("2k", "2K", 2560, 1440),
    UHD_4K("4k", "4K", 3840, 2160);

    companion object {
        fun byId(id: String?): TargetResolution =
            values().firstOrNull { it.id == id } ?: SCREEN
    }
}

enum class SuperResolutionMode(
    val id: String,
    val label: String,
    val shortLabel: String,
    val description: String,
) {
    OFF("off", "关闭", "关", "不启用超分辨率，输出原始画面"),
    A("a", "模式A", "A", "优化 1080p 动画\n高模糊度、重采样伪影"),
    B("b", "模式B", "B", "优化 720p 动画\n低模糊度、下采样振铃"),
    C("c", "模式C", "C", "优化 480p 动画\n最高 PSNR、低感知质量"),
    A_PLUS("a_plus", "模式A+", "A+", "A+A 双段放大\n最高感知质量，更强的线条重建（较慢）"),
    B_PLUS("b_plus", "模式B+", "B+", "B+B 双段放大\n高感知质量，更好的 720p 效果（较慢）"),
    C_PLUS("c_plus", "模式C+", "C+", "C+A 双段放大\n略高感知质量，改进的 480p 效果（较慢）");

    companion object {
        fun byId(id: String?): SuperResolutionMode =
            entries.firstOrNull { it.id == id } ?: OFF
    }
}

object Anime4KChainBuilder {
    fun isUhdSource(width: Int, height: Int): Boolean =
        maxOf(width, height) >= TargetResolution.UHD_4K.maxWidth ||
            minOf(width, height) >= TargetResolution.UHD_4K.maxHeight

    // Allow UHD and DCI 4K, including vertically oriented and cropped sources.
    fun isResolutionBlocked(width: Int, height: Int): Boolean =
        maxOf(width, height) > 4096 || minOf(width, height) > TargetResolution.UHD_4K.maxHeight

    /**
     * Build ordered Anime4K shader filename chain (exact match to xiaomiao-player buildAnime4KChain).
     */
    fun buildChain(
        mode: SuperResolutionMode,
        quality: SuperResolutionQuality,
        darken: Boolean = false,
        thin: Boolean = false,
        deblur: Boolean = false,
    ): List<String> {
        if (mode == SuperResolutionMode.OFF) return emptyList()

        val q = quality.suffix
        val lowerQ = when (quality) {
            SuperResolutionQuality.HIGH -> "M"
            SuperResolutionQuality.BALANCED -> "S"
            SuperResolutionQuality.FAST -> "S"
        }

        val shaders = mutableListOf("Anime4K_Clamp_Highlights.glsl")
        when (mode) {
            SuperResolutionMode.A -> {
                shaders += "Anime4K_Restore_CNN_$q.glsl"
                shaders += "Anime4K_Upscale_CNN_x2_$q.glsl"
                shaders += "Anime4K_AutoDownscalePre_x2.glsl"
                shaders += "Anime4K_AutoDownscalePre_x4.glsl"
                shaders += "Anime4K_Upscale_CNN_x2_$lowerQ.glsl"
            }
            SuperResolutionMode.B -> {
                shaders += "Anime4K_Restore_CNN_Soft_$q.glsl"
                shaders += "Anime4K_Upscale_CNN_x2_$q.glsl"
                shaders += "Anime4K_AutoDownscalePre_x2.glsl"
                shaders += "Anime4K_AutoDownscalePre_x4.glsl"
                shaders += "Anime4K_Upscale_CNN_x2_$lowerQ.glsl"
            }
            SuperResolutionMode.C -> {
                shaders += "Anime4K_Upscale_Denoise_CNN_x2_$q.glsl"
                shaders += "Anime4K_AutoDownscalePre_x2.glsl"
                shaders += "Anime4K_AutoDownscalePre_x4.glsl"
                shaders += "Anime4K_Upscale_CNN_x2_$lowerQ.glsl"
            }
            SuperResolutionMode.A_PLUS -> {
                shaders += "Anime4K_Restore_CNN_$q.glsl"
                shaders += "Anime4K_Upscale_CNN_x2_$q.glsl"
                shaders += "Anime4K_AutoDownscalePre_x2.glsl"
                shaders += "Anime4K_AutoDownscalePre_x4.glsl"
                shaders += "Anime4K_Restore_CNN_$lowerQ.glsl"
                shaders += "Anime4K_Upscale_CNN_x2_$lowerQ.glsl"
            }
            SuperResolutionMode.B_PLUS -> {
                shaders += "Anime4K_Restore_CNN_Soft_$q.glsl"
                shaders += "Anime4K_Upscale_CNN_x2_$q.glsl"
                shaders += "Anime4K_AutoDownscalePre_x2.glsl"
                shaders += "Anime4K_AutoDownscalePre_x4.glsl"
                shaders += "Anime4K_Restore_CNN_Soft_$lowerQ.glsl"
                shaders += "Anime4K_Upscale_CNN_x2_$lowerQ.glsl"
            }
            SuperResolutionMode.C_PLUS -> {
                shaders += "Anime4K_Upscale_Denoise_CNN_x2_$q.glsl"
                shaders += "Anime4K_AutoDownscalePre_x2.glsl"
                shaders += "Anime4K_AutoDownscalePre_x4.glsl"
                shaders += "Anime4K_Restore_CNN_$lowerQ.glsl"
                shaders += "Anime4K_Upscale_CNN_x2_$lowerQ.glsl"
            }
            SuperResolutionMode.OFF -> Unit
        }

        if (deblur) shaders += "Anime4K_Deblur_DoG.glsl"
        if (darken) {
            shaders += if (quality == SuperResolutionQuality.FAST) {
                "Anime4K_Darken_Fast.glsl"
            } else {
                "Anime4K_Darken_HQ.glsl"
            }
        }
        if (thin) {
            shaders += if (quality == SuperResolutionQuality.FAST) {
                "Anime4K_Thin_Fast.glsl"
            } else {
                "Anime4K_Thin_HQ.glsl"
            }
        }
        return shaders
    }
}
