package com.bilivideo.plus.shader

import kotlin.math.roundToInt

data class MpvShaderPass(
    val sourceFile: String,
    val desc: String,
    val hook: String, // "MAIN", "PREKERNEL", or "LUMA"
    val binds: List<String>,
    val save: String?, // null means overwrite the hooked texture
    val widthExpr: String?,
    val heightExpr: String?,
    val components: Int,
    val whenExpr: String?,
    val fragmentShaderSource: String,
    val boundUniformNames: List<String>, // actual texture slots needed by fragment shader
)

object MpvShaderParser {
    private val texRefRegex = Regex("""\b([A-Za-z0-9_]+)_(?:tex|texOff|pos|size|pt)\b""")

    fun parse(fileName: String, rawContent: String): List<MpvShaderPass> {
        val lines = rawContent.replace("\r\n", "\n").split("\n")
        val passes = mutableListOf<MpvShaderPass>()

        var desc = fileName
        var hook: String? = null
        val binds = mutableListOf<String>()
        var save: String? = null
        var widthExpr: String? = null
        var heightExpr: String? = null
        var components = 4
        var whenExpr: String? = null
        val bodyLines = mutableListOf<String>()
        var inHeader = false
        var hasStartedPass = false

        fun flushPass() {
            if (!hasStartedPass || hook == null) return
            val body = bodyLines.joinToString("\n").trim()
            if (body.isNotEmpty()) {
                val (fragSrc, uniformNames) = buildFragmentShader(
                    hook = hook!!,
                    binds = binds.toList(),
                    rawBody = body,
                )
                passes += MpvShaderPass(
                    sourceFile = fileName,
                    desc = desc,
                    hook = hook!!,
                    binds = binds.toList(),
                    save = save,
                    widthExpr = widthExpr,
                    heightExpr = heightExpr,
                    components = components.coerceIn(1, 4),
                    whenExpr = whenExpr,
                    fragmentShaderSource = fragSrc,
                    boundUniformNames = uniformNames,
                )
            }
            desc = fileName
            hook = null
            binds.clear()
            save = null
            widthExpr = null
            heightExpr = null
            components = 4
            whenExpr = null
            bodyLines.clear()
        }

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.startsWith("//!")) {
                if (!inHeader && hasStartedPass) {
                    flushPass()
                }
                inHeader = true
                hasStartedPass = true
                val spaceIdx = trimmed.indexOf(' ')
                val directive = if (spaceIdx > 0) trimmed.substring(0, spaceIdx) else trimmed
                val value = if (spaceIdx > 0) trimmed.substring(spaceIdx + 1).trim() else ""
                when (directive) {
                    "//!DESC" -> desc = value
                    "//!HOOK" -> hook = value
                    "//!BIND" -> if (value.isNotEmpty() && !binds.contains(value)) binds += value
                    "//!SAVE" -> save = value.ifEmpty { null }
                    "//!WIDTH" -> widthExpr = value.ifEmpty { null }
                    "//!HEIGHT" -> heightExpr = value.ifEmpty { null }
                    "//!COMPONENTS" -> components = value.toIntOrNull() ?: 4
                    "//!WHEN" -> whenExpr = value.ifEmpty { null }
                }
            } else {
                if (inHeader) {
                    if (trimmed.isEmpty()) continue
                    inHeader = false
                }
                if (hasStartedPass) {
                    bodyLines += line
                }
            }
        }
        flushPass()
        return passes
    }

    private fun buildFragmentShader(
        hook: String,
        binds: List<String>,
        rawBody: String,
    ): Pair<String, List<String>> {
        val (precision, optimizedBody) = Anime4KPatch.optimizePassBody(rawBody)

        // Collect all referenced texture names in body
        val referenced = texRefRegex.findAll(optimizedBody).map { it.groupValues[1] }.toSet()

        // Actual sampler uniforms to bind (avoiding duplicates)
        val uniformNames = LinkedHashSet<String>()
        for (b in binds) {
            uniformNames += b
        }

        // Handle MPV aliasing: on HOOK MAIN or PREKERNEL, HOOKED == MAIN if only one is in //!BIND
        val sb = StringBuilder(optimizedBody.length + 1024)
        sb.append("#version 300 es\n")
        sb.append("precision ").append(precision).append(" float;\n")
        sb.append("precision highp int;\n")
        sb.append("in highp vec2 vTexCoord;\n")
        sb.append("out vec4 fragColor;\n")

        for (name in uniformNames) {
            sb.append("uniform ").append(precision).append(" sampler2D u_").append(name).append(";\n")
            sb.append("uniform highp vec2 u_").append(name).append("_size;\n")
            sb.append("uniform highp vec2 u_").append(name).append("_pt;\n")
            sb.append("#define ").append(name).append("_pos vTexCoord\n")
            sb.append("#define ").append(name).append("_size u_").append(name).append("_size\n")
            sb.append("#define ").append(name).append("_pt u_").append(name).append("_pt\n")
            sb.append("#define ").append(name).append("_tex(p) texture(u_").append(name).append(", p)\n")
            sb.append("#define ").append(name).append("_texOff(o) texture(u_").append(name)
                .append(", vTexCoord + vec2(o) * u_").append(name).append("_pt)\n")
        }

        // Alias MAIN <-> HOOKED if one is bound and the other is referenced in body
        if ("MAIN" in referenced && "MAIN" !in uniformNames && "HOOKED" in uniformNames) {
            sb.append("#define MAIN_pos HOOKED_pos\n")
            sb.append("#define MAIN_size HOOKED_size\n")
            sb.append("#define MAIN_pt HOOKED_pt\n")
            sb.append("#define MAIN_tex(p) HOOKED_tex(p)\n")
            sb.append("#define MAIN_texOff(o) HOOKED_texOff(o)\n")
        }
        if ("HOOKED" in referenced && "HOOKED" !in uniformNames && "MAIN" in uniformNames) {
            sb.append("#define HOOKED_pos MAIN_pos\n")
            sb.append("#define HOOKED_size MAIN_size\n")
            sb.append("#define HOOKED_pt MAIN_pt\n")
            sb.append("#define HOOKED_tex(p) MAIN_tex(p)\n")
            sb.append("#define HOOKED_texOff(o) MAIN_texOff(o)\n")
        }

        sb.append('\n')
        sb.append(optimizedBody)
        sb.append("\nvoid main() {\n    fragColor = hook();\n}\n")

        return sb.toString() to uniformNames.toList()
    }

    /**
     * Evaluates an MPV RPN expression (used by //!WIDTH, //!HEIGHT, //!WHEN).
     */
    fun evalRpn(expr: String, sizes: Map<String, Pair<Int, Int>>): Float {
        val stack = FloatArray(32)
        var sp = 0
        for (tok in expr.trim().split(Regex("\\s+"))) {
            if (tok.isEmpty()) continue
            when (tok) {
                "+" -> { val b = stack[--sp]; val a = stack[--sp]; stack[sp++] = a + b }
                "-" -> { val b = stack[--sp]; val a = stack[--sp]; stack[sp++] = a - b }
                "*" -> { val b = stack[--sp]; val a = stack[--sp]; stack[sp++] = a * b }
                "/" -> { val b = stack[--sp]; val a = stack[--sp]; stack[sp++] = if (b != 0f) a / b else 0f }
                ">" -> { val b = stack[--sp]; val a = stack[--sp]; stack[sp++] = if (a > b) 1f else 0f }
                "<" -> { val b = stack[--sp]; val a = stack[--sp]; stack[sp++] = if (a < b) 1f else 0f }
                ">=" -> { val b = stack[--sp]; val a = stack[--sp]; stack[sp++] = if (a >= b) 1f else 0f }
                "<=" -> { val b = stack[--sp]; val a = stack[--sp]; stack[sp++] = if (a <= b) 1f else 0f }
                "=" -> { val b = stack[--sp]; val a = stack[--sp]; stack[sp++] = if (a == b) 1f else 0f }
                "!" -> { val a = stack[--sp]; stack[sp++] = if (a == 0f) 1f else 0f }
                else -> {
                    val v = tok.toFloatOrNull()
                    if (v != null) {
                        stack[sp++] = v
                    } else if (tok.endsWith(".w")) {
                        val name = tok.substring(0, tok.length - 2)
                        stack[sp++] = (sizes[name]?.first ?: 1).toFloat()
                    } else if (tok.endsWith(".h")) {
                        val name = tok.substring(0, tok.length - 2)
                        stack[sp++] = (sizes[name]?.second ?: 1).toFloat()
                    } else {
                        stack[sp++] = 0f
                    }
                }
            }
        }
        return if (sp > 0) stack[sp - 1] else 0f
    }

    fun evalDimension(expr: String?, fallback: Int, sizes: Map<String, Pair<Int, Int>>): Int {
        if (expr.isNullOrBlank()) return fallback
        return evalRpn(expr, sizes).roundToInt().coerceAtLeast(1)
    }

    fun evalCondition(expr: String?, sizes: Map<String, Pair<Int, Int>>): Boolean {
        if (expr.isNullOrBlank()) return true
        return evalRpn(expr, sizes) > 0f
    }
}
