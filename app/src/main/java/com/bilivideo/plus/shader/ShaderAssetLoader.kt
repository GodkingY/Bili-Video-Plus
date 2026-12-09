package com.bilivideo.plus.shader

import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

/**
 * Loads raw .glsl files directly from the LSPosed module APK zip (assets/shaders/<name>)
 * so target app SELinux / resource namespace never blocks shader loading.
 */
object ShaderAssetLoader {
    @Volatile
    var moduleApkPath: String? = null

    private val rawCache = ConcurrentHashMap<String, String>()
    private val parsedCache = ConcurrentHashMap<String, List<MpvShaderPass>>()

    fun loadParsedShader(fileName: String): List<MpvShaderPass> {
        return parsedCache.getOrPut(fileName) {
            val raw = loadRawShader(fileName)
            MpvShaderParser.parse(fileName, raw)
        }
    }

    internal fun loadRawShader(fileName: String): String {
        return rawCache.getOrPut(fileName) { String(loadAsset("shaders/$fileName"), Charsets.UTF_8) }
    }

    internal fun loadAsset(fileName: String): ByteArray {
        val path = moduleApkPath ?: error("moduleApkPath not initialized")
        ZipFile(path).use { zip ->
            val entry = zip.getEntry("assets/$fileName")
                ?: throw IllegalArgumentException("Asset not found in module APK: $fileName")
            return zip.getInputStream(entry).use { it.readBytes() }
        }
    }
}
