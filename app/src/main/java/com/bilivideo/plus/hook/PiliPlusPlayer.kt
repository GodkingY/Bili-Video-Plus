package com.bilivideo.plus.hook

import android.app.Application
import android.graphics.SurfaceTexture
import android.util.Log
import android.view.Surface
import com.bilivideo.plus.config.Anime4KConfig
import com.bilivideo.plus.gl.Anime4KSurfaceProxy
import com.bilivideo.plus.gl.RenderStats
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.reflect.Modifier
import kotlin.math.roundToInt

/** media_kit creates the Flutter texture first, then asks for an mpv Surface by handle. */
internal object PiliPlusPlayer {
    private const val TAG = "BiliVideoPlus-Pili"
    private val outputs = linkedMapOf<String, Output>()
    private val creating = ThreadLocal<Output>()
    private val plugins = mutableSetOf<Class<*>>()
    private var screenLong = 0
    private var screenShort = 0

    val playing get() = outputs.values.any { it.size[0] > 1 && it.proxy != null }
    fun getLatestStats() = outputs.values.lastOrNull { it.proxy != null }?.proxy?.latestStats ?: RenderStats()

    fun install(app: Application) {
        val metrics = app.resources.displayMetrics
        screenLong = maxOf(metrics.widthPixels, metrics.heightPixels)
        screenShort = minOf(metrics.widthPixels, metrics.heightPixels)
        try {
            val loader = app.classLoader
            val jni = loader.loadClass("io.flutter.embedding.engine.FlutterJNI")
            val wrapper = loader.loadClass("io.flutter.embedding.engine.renderer.SurfaceTextureWrapper")
            XposedHelpers.findAndHookMethod(wrapper, "surfaceTexture", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val output = creating.get() ?: return
                    val texture = param.result as? SurfaceTexture ?: return
                    creating.remove()
                    output.connect(texture)?.let { param.result = it }
                }
            })
            // R8 renames the plugin each build. Discover its MethodChannel handler
            // during VideoOutputManager.Create, before the separate CreateSurface call.
            XposedHelpers.findAndHookMethod(jni, "registerTexture", Long::class.javaPrimitiveType, wrapper,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val caller = Throwable().stackTrace.firstOrNull { it.methodName == "onMethodCall" } ?: return
                        val plugin = loader.loadClass(caller.className)
                        if (plugins.add(plugin)) hookChannel(plugin)
                    }
                })
            PiliPlusMenu.install(jni)
            Log.i(TAG, "Installed Flutter video hooks")
        } catch (error: Throwable) {
            Log.w(TAG, "Cannot attach to this Flutter build", error)
        }
    }

    private fun hookChannel(plugin: Class<*>) {
        val method = plugin.declaredMethods.singleOrNull { it.name == "onMethodCall" && it.parameterCount == 2 } ?: return
        val fields = method.parameterTypes[0].declaredFields.filterNot { Modifier.isStatic(it.modifiers) }
        val name = fields.singleOrNull { it.type == String::class.java } ?: return
        val arguments = fields.singleOrNull { it.type == Any::class.java } ?: return
        name.isAccessible = true
        arguments.isAccessible = true
        XposedBridge.hookMethod(method, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val call = param.args[0]
                val action = name.get(call) as? String ?: return
                if (!action.startsWith("VideoOutputManager.")) return
                val args = arguments.get(call) as? Map<*, *> ?: return
                val handle = args["handle"]?.toString() ?: return
                when (action) {
                    "VideoOutputManager.CreateSurface" -> {
                        val output = outputs.getOrPut(handle) { Output() }
                        if (output.proxy == null) Anime4KConfig.onEnterPlayer()
                        creating.set(output)
                    }
                    "VideoOutputManager.SetSurfaceTextureSize" -> {
                        val width = args["width"]?.toString()?.toIntOrNull() ?: return
                        val height = args["height"]?.toString()?.toIntOrNull() ?: return
                        val output = outputs.getOrPut(handle) { Output() }
                        output.size = intArrayOf(width, height, 1, 1)
                        param.setObjectExtra("resize", output)
                    }
                    "VideoOutputManager.Dispose" -> {
                        outputs.remove(handle)?.disconnect()
                        PiliPlusMenu.playbackChanged()
                    }
                }
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                creating.remove()
                val output = param.getObjectExtra("resize") as? Output ?: return
                // media_kit has just resized its own texture. Apply the source size
                // to mpv, and give the processed texture at least the display size.
                output.resize()
                PiliPlusMenu.playbackChanged()
            }
        })
        Log.i(TAG, "Watching Flutter texture channel ${plugin.name}")
    }

    private class Output {
        @Volatile var size = intArrayOf(0, 0, 1, 1)
        var proxy: Anime4KSurfaceProxy? = null
        private var texture: SurfaceTexture? = null
        private var window: Surface? = null

        fun connect(original: SurfaceTexture): SurfaceTexture? {
            // CreateSurface clears the old mpv Surface with lockCanvas before
            // requesting the replacement texture. Keep its consumer alive until here.
            disconnect()
            try {
                texture = original
                val surface = Surface(original)
                window = surface
                val pipeline = Anime4KSurfaceProxy(
                    hdr10 = false,
                    videoSizeProvider = { size },
                    discardHdrUntil = 0,
                    onNativeHdrRequired = { _, reason -> Log.w(TAG, reason) },
                    flutterOutput = surface,
                )
                proxy = pipeline
                val input = checkNotNull(pipeline.playerTexture)
                resize()
                PiliPlusMenu.playbackChanged()
                Log.i(TAG, "Connected mpv to Flutter video texture")
                return input
            } catch (error: Throwable) {
                disconnect()
                Log.w(TAG, "Keeping original mpv texture", error)
                return null
            }
        }

        fun resize() {
            val (width, height) = size
            if (width <= 1 || height <= 1) return
            val input = proxy?.playerTexture ?: return
            input.setDefaultBufferSize(width, height)
            val scale = minOf(screenLong.toFloat() / maxOf(width, height),
                screenShort.toFloat() / minOf(width, height)).coerceAtLeast(1f)
            val outWidth = (width * scale).roundToInt()
            val outHeight = (height * scale).roundToInt()
            texture?.setDefaultBufferSize(outWidth, outHeight)
            proxy?.resetInterpolation()
            Log.i(TAG, "mpv ${width}x$height -> Flutter ${outWidth}x$outHeight")
        }

        fun disconnect() {
            proxy?.release()
            proxy = null
            window?.release()
            window = null
            texture = null
        }
    }
}
