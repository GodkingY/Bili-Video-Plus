package com.bilivideo.plus.lsfg

import android.os.Build
import com.bilivideo.plus.shader.ShaderAssetLoader

internal object LsfgNative {
    @Synchronized
    fun load() {
        check(Build.VERSION.SDK_INT >= 29 && Build.SUPPORTED_ABIS.contains("arm64-v8a")) {
            "LSFG 需要 Android 10 或更新版本及 arm64-v8a"
        }
        try {
            System.loadLibrary("bilianime4k_lsfg")
        } catch (error: UnsatisfiedLinkError) {
            val apk = ShaderAssetLoader.moduleApkPath ?: throw IllegalStateException("无法加载 LSFG 引擎", error)
            try {
                System.load("$apk!/lib/arm64-v8a/libbilianime4k_lsfg.so")
            } catch (fallback: UnsatisfiedLinkError) {
                throw IllegalStateException("无法从模块 APK 加载 LSFG 引擎", fallback)
            }
        }
    }

    external fun create(
        width: Int, height: Int, count: Int, hdr: Boolean, performance: Boolean,
        fp16: Boolean, flow: Float, shaders: ByteArray,
    ): Long

    external fun generate(session: Long, before: Int, after: Int, contiguous: Boolean)
    external fun texture(session: Long, index: Int): Int
    external fun destroy(session: Long)
}
