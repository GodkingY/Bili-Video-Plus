package com.bilivideo.plus.lsfg

import android.util.Log
import com.bilivideo.plus.shader.ShaderAssetLoader

internal object LsfgResources {
    val bundledShaders: ByteArray by lazy {
        val shaders = try {
            ShaderAssetLoader.loadAsset("lsfg/lsfg-resources-v1.bin")
        } catch (error: Exception) {
            throw IllegalStateException("无法读取模块内置的 LSFG 着色器", error)
        }
        Log.i("BiliAnime4K-LSFG", "Loaded ${shaders.size} bytes of bundled shaders from the module APK")
        shaders
    }
}
