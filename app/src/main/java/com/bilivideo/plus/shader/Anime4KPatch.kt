package com.bilivideo.plus.shader

/**
 * 1:1 port of xiaomiao-player's anime4k_patch.dart (Adreno FP16 optimization + C.R.E.L.U. 3x3 prefetch).
 *
 * Plus an extra guard: passes using `fract(` (Depth-to-Space subpixel shuffle) stay `highp`
 * so coordinates above 1024px don't lose fractional precision in FP16.
 */
object Anime4KPatch {
    private val fp32Markers = listOf(
        "floatBitsToUint",
        "uintBitsToFloat",
        "floatBitsToInt",
        "intBitsToFloat",
        "bitfieldExtract",
        "bitfieldInsert",
        "FsrEasu",
        "FsrRcas",
        "APrxLoRcpF1",
        "APrxLoRsqF1",
        "APrxMedRcpF1",
        "fract(",
    )

    private val floatTypes = listOf("mat4", "mat3", "mat2", "vec4", "vec3", "vec2", "float")

    private val go0Regex = Regex(
        """#define\s+go_0\([^\)]+\)\s+\(max\(\(?\s*([A-Za-z0-9_]+)_texOff\(vec2\([^\)]+\)\)\)?\s*,\s*0\.0\)\)"""
    )
    private val go1Regex = Regex(
        """#define\s+go_1\([^\)]+\)\s+\(max\(-\(?\s*([A-Za-z0-9_]+)_texOff\(vec2\([^\)]+\)\)\)?\s*,\s*0\.0\)\)"""
    )
    private val hookStartRegex = Regex("""vec4\s+hook\(\s*\)\s*\{""")
    private val go0CallRegex = Regex("""go_0\(\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)\s*\)""")
    private val go1CallRegex = Regex("""go_1\(\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)\s*\)""")

    fun passNeedsHighp(passBody: String): Boolean =
        fp32Markers.any { passBody.contains(it) }

    /**
     * Optimize a single pass body (without //! header lines).
     * Returns pair(floatPrecision, optimizedBody).
     */
    fun optimizePassBody(body: String): Pair<String, String> {
        val needsHighp = passNeedsHighp(body)
        val precision = if (needsHighp) "highp" else "mediump"
        val crelu = optimizeCrelu(body)
        val withExplicitPrecision = crelu.lines().joinToString("\n") { line ->
            rewriteLineWithExplicitPrecision(line, precision)
        }
        return precision to withExplicitPrecision
    }

    private fun rewriteLineWithExplicitPrecision(line: String, precision: String): String {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("//") || trimmed.startsWith("#")) return line
        if (trimmed.startsWith("mediump ") || trimmed.startsWith("highp ") || trimmed.startsWith("lowp ")) {
            return line
        }
        val leading = line.length - line.trimStart().length
        val indent = line.substring(0, leading)

        for (type in floatTypes) {
            if (!trimmed.startsWith("$type ") && !trimmed.startsWith("$type(")) continue
            val afterType = trimmed.substring(type.length).trimStart()
            val parenIndex = afterType.indexOf('(')
            val isFunctionDef = parenIndex > 0 &&
                !afterType.substring(0, parenIndex).contains('=') &&
                afterType[0] != '('
            if (isFunctionDef) return line
            return "$indent$precision $trimmed"
        }
        return line
    }

    private fun optimizeCrelu(passBody: String): String {
        val go0 = go0Regex.find(passBody) ?: return passBody
        val go1 = go1Regex.find(passBody) ?: return passBody
        val texName = go0.groupValues[1]
        if (texName != go1.groupValues[1]) return passBody

        var optimized = passBody
            .replace(go0.value, "// optimized go_0 macro")
            .replace(go1.value, "// optimized go_1 macro")

        val declarations = """
vec4 hook() {
    vec4 t_m1_m1 = ${texName}_texOff(vec2(-1.0, -1.0));
    vec4 t_m1_0  = ${texName}_texOff(vec2(-1.0, 0.0));
    vec4 t_m1_1  = ${texName}_texOff(vec2(-1.0, 1.0));
    vec4 t_0_m1  = ${texName}_texOff(vec2(0.0, -1.0));
    vec4 t_0_0   = ${texName}_texOff(vec2(0.0, 0.0));
    vec4 t_0_1   = ${texName}_texOff(vec2(0.0, 1.0));
    vec4 t_1_m1  = ${texName}_texOff(vec2(1.0, -1.0));
    vec4 t_1_0   = ${texName}_texOff(vec2(1.0, 0.0));
    vec4 t_1_1   = ${texName}_texOff(vec2(1.0, 1.0));
        """.trimIndent()

        optimized = hookStartRegex.replaceFirst(optimized, declarations)
        optimized = go0CallRegex.replace(optimized) { m ->
            "max(t_${mapCoord(m.groupValues[1])}_${mapCoord(m.groupValues[2])}, 0.0)"
        }
        optimized = go1CallRegex.replace(optimized) { m ->
            "max(-t_${mapCoord(m.groupValues[1])}_${mapCoord(m.groupValues[2])}, 0.0)"
        }
        if (optimized.contains("_unknown")) return passBody
        return optimized
    }

    private fun mapCoord(c: String): String = when (c.trim()) {
        "-1.0", "-1" -> "m1"
        "0.0", "0" -> "0"
        "1.0", "1" -> "1"
        else -> "unknown"
    }
}
