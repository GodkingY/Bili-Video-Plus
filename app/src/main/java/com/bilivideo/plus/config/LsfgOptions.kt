package com.bilivideo.plus.config

data class LsfgOptions(
    val flowPercent: Int = 50,
    val performance: Boolean = true,
    val halfPrecision: Boolean = true,
    val hdr: Boolean = true,
    val sceneProtection: Boolean = true,
    val sceneThreshold: Int = 65,
    val queueDepth: Int = 6,
    val vsync: Boolean = true,
    val smoothPacing: Boolean = true,
    val bypass: Boolean = false,
    val pacing: LsfgPacing = LsfgPacing.BALANCED,
    val presentSlackMs: Int = 2,
) {
    fun encode() = listOf(
        0, flowPercent, performance, halfPrecision, hdr, sceneProtection,
        sceneThreshold, queueDepth, vsync, smoothPacing, bypass, pacing.name, presentSlackMs,
    ).joinToString(",")

    companion object {
        fun decode(value: String?): LsfgOptions {
            val fields = value.orEmpty().split(',')
            fun int(index: Int, default: Int) = fields.getOrNull(index)?.toIntOrNull() ?: default
            fun bool(index: Int, default: Boolean) =
                fields.getOrNull(index)?.toBooleanStrictOrNull() ?: default
            return LsfgOptions(
                flowPercent = int(1, 50).coerceIn(25, 100),
                performance = bool(2, true),
                halfPrecision = bool(3, true),
                hdr = bool(4, true),
                sceneProtection = bool(5, true),
                sceneThreshold = int(6, 65).coerceIn(10, 100),
                queueDepth = int(7, 6).coerceIn(3, 8),
                vsync = bool(8, true),
                smoothPacing = bool(9, true),
                bypass = bool(10, false),
                pacing = LsfgPacing.entries.firstOrNull { it.name == fields.getOrNull(11) }
                    ?: LsfgPacing.BALANCED,
                presentSlackMs = int(12, 2).coerceIn(1, 5),
            )
        }
    }
}

enum class LsfgPacing(val label: String, val bufferingMs: Int, val jitterWeight: Float) {
    LOW_LATENCY("低延迟", 0, 0.35f),
    BALANCED("均衡", 5, 0.20f),
    STABLE("稳帧", 13, 0.125f),
}
