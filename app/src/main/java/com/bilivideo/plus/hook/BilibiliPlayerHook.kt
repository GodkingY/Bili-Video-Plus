package com.bilivideo.plus.hook

import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import com.bilivideo.plus.config.Anime4KConfig
import com.bilivideo.plus.config.FrameRate
import com.bilivideo.plus.config.SuperResolutionMode
import com.bilivideo.plus.gl.Anime4KSurfaceProxy
import com.bilivideo.plus.gl.RenderStats
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap

object BilibiliPlayerHook {
    private const val TAG = "BiliAnime4K-PlayerHook"
    private const val IJK_PLAYER_CLASS = "tv.danmaku.ijk.media.player.IjkMediaPlayer"
    private const val MEDIA_INFO_MEDIA_SWITCH_SOURCE = 10107
    private const val MEDIA_INFO_MEDIA_START_QUALITY_CHANGED = 10111
    private const val QN_HDR = 125
    private const val QN_DOLBY_VISION = 126
    private val playbacks = Collections.synchronizedMap(WeakHashMap<Any, Playback>())
    private val internalSurfaceCall = ThreadLocal<Boolean>()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var lastPlayback: Playback? = null

    private enum class VideoFormat { SDR, HDR10, OTHER_HDR }

    private class Playback(player: Any) {
        val player = WeakReference(player)
        var output: Output? = null
        var proxy: Anime4KSurfaceProxy? = null
        var callback: SurfaceHolder.Callback? = null
        var item: WeakReference<Any>? = null
        var format = VideoFormat.SDR
        var nativeHdrRequired = false
        var entered = false
        var discardHdrUntil = 0L
    }

    private class Output(val holder: SurfaceHolder? = null, val surface: Surface? = null) {
        fun currentSurface(): Surface? = if (holder != null) holder.surface else surface

        fun bind(player: Any) {
            if (holder != null) XposedHelpers.callMethod(player, "setDisplay", holder)
            else XposedHelpers.callMethod(player, "setSurface", surface)
        }
    }

    fun getLatestStats(): RenderStats {
        val playback = lastPlayback ?: return RenderStats()
        return synchronized(playback) {
            playback.proxy?.latestStats
                ?: RenderStats(isHdrBypassed = playback.format != VideoFormat.SDR)
        }
    }

    fun install(classLoader: ClassLoader) {
        val ijkClass = XposedHelpers.findClassIfExists(IJK_PLAYER_CLASS, classLoader)
        if (ijkClass == null) {
            Log.w(TAG, "IjkMediaPlayer not found")
            return
        }

        XposedHelpers.findAndHookMethod(ijkClass, "setDisplay", SurfaceHolder::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (internalSurfaceCall.get() == true) return
                    val player = param.thisObject
                    val holder = param.args[0] as? SurfaceHolder
                    val playback = playbackFor(player)
                    synchronized(playback) {
                        val output = holder?.let { Output(holder = it) }
                        val proxy = prepareOutput(player, playback, output) ?: return
                        try {
                            callWithOriginalSurfaceHandling {
                                XposedHelpers.callMethod(player, "setSurface", proxy.inputSurface)
                            }
                        } catch (e: Exception) {
                            releaseProxy(playback)
                            Log.w(TAG, "Could not hand the holder to Anime4K", e)
                            return
                        }
                        connectOutput(player, playback, proxy, checkNotNull(output))
                        param.result = null
                    }
                }
            }
        )

        XposedHelpers.findAndHookMethod(ijkClass, "setSurface", Surface::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (internalSurfaceCall.get() == true) return
                    val player = param.thisObject
                    val surface = param.args[0] as? Surface
                    val playback = playbackFor(player)
                    synchronized(playback) {
                        if (surface != null && surface === playback.proxy?.inputSurface) return
                        val output = surface?.let { Output(surface = it) }
                        val proxy = prepareOutput(player, playback, output) ?: return
                        param.setObjectExtra("anime4kOutput", output)
                        param.args[0] = proxy.inputSurface
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    val output = param.getObjectExtra("anime4kOutput") as? Output ?: return
                    val player = param.thisObject
                    val playback = playbacks[player] ?: return
                    synchronized(playback) {
                        if (playback.output !== output) return
                        if (param.hasThrowable()) {
                            releaseProxy(playback)
                            return
                        }
                        val proxy = playback.proxy ?: return
                        connectOutput(player, playback, proxy, output)
                    }
                }
            }
        )

        installItemHooks(ijkClass, classLoader)
        installQualityHook(ijkClass, classLoader)
        Anime4KConfig.addListener {
            mainHandler.post {
                val playback = lastPlayback ?: return@post
                val player = playback.player.get() ?: return@post
                if (playbacks[player] !== playback) return@post
                synchronized(playback) {
                    if (playback.format == VideoFormat.HDR10) rebindOutput(player, playback)
                }
            }
        }
        for (name in listOf("pause", "seekTo", "stop")) {
            XposedBridge.hookAllMethods(ijkClass, name, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val playback = playbacks[param.thisObject] ?: return
                    synchronized(playback) { playback.proxy?.resetInterpolation() }
                }

            })
        }
        for (name in listOf("release", "syncRelease", "reset", "syncReset")) {
            XposedBridge.hookAllMethods(ijkClass, name, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val playback = playbacks.remove(param.thisObject) ?: return
                    synchronized(playback) {
                        releaseProxy(playback)
                        if (lastPlayback === playback) lastPlayback = null
                    }
                }
            })
        }
    }

    private fun installQualityHook(ijkClass: Class<*>, classLoader: ClassLoader) {
        val abstractPlayer = XposedHelpers.findClassIfExists(
            "tv.danmaku.ijk.media.player.AbstractMediaPlayer", classLoader
        ) ?: return
        XposedHelpers.findAndHookMethod(
            abstractPlayer, "notifyOnInfo", Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Bundle::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val player = param.thisObject
                    if (param.hasThrowable() || !ijkClass.isInstance(player)) return
                    val quality = when (param.args[0]) {
                        MEDIA_INFO_MEDIA_START_QUALITY_CHANGED -> param.args[1] as Int
                        MEDIA_INFO_MEDIA_SWITCH_SOURCE -> {
                            val event = param.args[2] as? Bundle ?: return
                            if (event.getInt("type") != 0 || event.getInt("error") != 0) return
                            event.getInt("next_id")
                        }
                        else -> return
                    }
                    val format = when (quality) {
                        QN_HDR -> VideoFormat.HDR10
                        QN_DOLBY_VISION -> VideoFormat.OTHER_HDR
                        6, 16, 32, 64, 74, 80, 112, 116, 120, 127 -> VideoFormat.SDR
                        else -> return
                    }
                    val playback = playbacks[player] ?: return
                    synchronized(playback) {
                        setVideoFormat(player, playback, format)
                    }
                }
            },
        )
    }

    private fun installItemHooks(ijkClass: Class<*>, classLoader: ClassLoader) {
        val itemClass = XposedHelpers.findClassIfExists(
            "tv.danmaku.ijk.media.player.IjkMediaPlayerItem", classLoader
        ) ?: return
        for (name in listOf("setIjkMediaPlayerItem", "replaceCurrentItem")) {
            XposedBridge.hookAllMethods(ijkClass, name, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val item = param.args.firstOrNull() ?: return
                    if (param.hasThrowable() || !itemClass.isInstance(item)) return
                    val player = param.thisObject
                    if (XposedHelpers.callMethod(player, "getIjkMediaPlayerItem") === item) {
                        syncItemFormat(player, item)
                    }
                }
            })
        }
        XposedBridge.hookAllMethods(ijkClass, "willReplaceItem", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val item = param.args.firstOrNull() ?: return
                if (itemClass.isInstance(item)) syncItemFormat(param.thisObject, item)
            }
        })
    }

    private fun playbackFor(player: Any): Playback =
        synchronized(playbacks) { playbacks.getOrPut(player) { Playback(player) } }

    private fun syncItemFormat(player: Any, item: Any) {
        val type = XposedHelpers.callMethod(item, "getHDRVideoType") as? Int ?: return
        val playback = playbackFor(player)
        synchronized(playback) {
            // In-place quality switches can change the active stream without replacing this item.
            if (playback.item?.get() === item) return
            playback.item = WeakReference(item)
            val format = when (type) {
                0 -> VideoFormat.SDR
                1 -> VideoFormat.HDR10
                else -> VideoFormat.OTHER_HDR
            }
            if (playback.format == format && playback.nativeHdrRequired) {
                playback.nativeHdrRequired = false
                rebindOutput(player, playback)
            } else {
                setVideoFormat(player, playback, format)
            }
        }
    }

    private fun setVideoFormat(player: Any, playback: Playback, format: VideoFormat) {
        if (playback.format == format) return
        playback.format = format
        playback.proxy?.resetInterpolation()
        playback.nativeHdrRequired = false
        playback.discardHdrUntil = if (format == VideoFormat.SDR) {
            SystemClock.elapsedRealtime() + 1_200L
        } else 0L
        Log.i(TAG, "Video format: $format")
        rebindOutput(player, playback)
    }

    /** Null selects the original player, false selects the SDR proxy, true selects the PQ proxy. */
    private fun desiredProxy(playback: Playback): Boolean? = when (playback.format) {
        VideoFormat.SDR -> false
        VideoFormat.OTHER_HDR -> null
        VideoFormat.HDR10 -> {
            val state = Anime4KConfig.state
            val landscape = Anime4KConfig.isLandscape
            val upscale = state.mode != SuperResolutionMode.OFF &&
                state.allowsProcessing(landscape)
            true.takeIf {
                Build.VERSION.SDK_INT >= 33 && !playback.nativeHdrRequired &&
                    (upscale || state.effectiveFrameRate(landscape) != FrameRate.OFF)
            }
        }
    }

    private fun rebindOutput(player: Any, playback: Playback) {
        val output = playback.output ?: return
        if (playback.proxy?.hdr10 == desiredProxy(playback)) return
        if (output.currentSurface()?.isValid != true) return
        // Re-run the host's handoff so both its external renderer and IJK see the target.
        output.bind(player)
    }

    private fun prepareOutput(player: Any, playback: Playback, output: Output?): Anime4KSurfaceProxy? {
        removeHolderCallback(playback)
        playback.output = output
        if (output == null) {
            playback.proxy?.setOutputSurface(null)
            return null
        }
        lastPlayback = playback
        if (!playback.entered) {
            playback.entered = true
            Anime4KConfig.onEnterPlayer()
        }
        val hdr10 = desiredProxy(playback)
        if (playback.proxy?.hdr10 != hdr10) {
            // Release EGL before connecting a different producer to the original Surface.
            releaseProxy(playback)
        }
        if (hdr10 == null) return null
        if (output.currentSurface()?.isValid != true) return null
        playback.proxy?.let { return it }

        val playerRef = WeakReference(player)
        val proxy = Anime4KSurfaceProxy(
            hdr10 = hdr10,
            videoSizeProvider = { playerRef.get()?.let(::queryVideoMeta) ?: intArrayOf(0, 0, 1, 1) },
            discardHdrUntil = playback.discardHdrUntil,
            onNativeHdrRequired = { source, reason ->
                mainHandler.post {
                    val activePlayer = playerRef.get() ?: return@post
                    if (playbacks[activePlayer] !== playback) return@post
                    synchronized(playback) {
                        if (playback.proxy !== source) return@synchronized
                        Log.w(TAG, "Restoring native HDR: $reason")
                        if (playback.format == VideoFormat.SDR) {
                            setVideoFormat(activePlayer, playback, VideoFormat.OTHER_HDR)
                        } else {
                            playback.nativeHdrRequired = true
                            rebindOutput(activePlayer, playback)
                        }
                    }
                }
            },
        )
        if (proxy.inputSurface == null) {
            proxy.release()
            if (hdr10) playback.nativeHdrRequired = true
            return null
        }
        playback.proxy = proxy
        return proxy
    }

    private fun connectOutput(player: Any, playback: Playback, proxy: Anime4KSurfaceProxy, output: Output) {
        val playerRef = WeakReference(player)
        val onFailure: () -> Unit = {
            mainHandler.post {
                val activePlayer = playerRef.get() ?: return@post
                if (playbacks[activePlayer] !== playback) return@post
                synchronized(playback) {
                    if (playback.proxy !== proxy || playback.output !== output) return@synchronized
                    if (proxy.hdr10) playback.nativeHdrRequired = true
                    releaseProxy(playback)
                    callWithOriginalSurfaceHandling { output.bind(activePlayer) }
                    Log.w(TAG, "Restored native output after Anime4K could not attach the surface")
                }
            }
        }
        proxy.setOutputSurface(output.currentSurface(), onFailure = onFailure)
        val holder = output.holder ?: return
        val callback = object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {
                synchronized(playback) {
                    if (playback.callback === this) proxy.setOutputSurface(h.surface, onFailure = onFailure)
                }
            }

            override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) {
                synchronized(playback) {
                    if (playback.callback === this) {
                        proxy.setOutputSurface(h.surface, forceRecreate = true, onFailure = onFailure)
                    }
                }
            }

            override fun surfaceDestroyed(h: SurfaceHolder) {
                synchronized(playback) {
                    if (playback.callback === this) proxy.setOutputSurface(null)
                }
            }
        }
        playback.callback = callback
        holder.addCallback(callback)
    }

    private fun callWithOriginalSurfaceHandling(block: () -> Unit) {
        val previous = internalSurfaceCall.get()
        internalSurfaceCall.set(true)
        try {
            block()
        } finally {
            internalSurfaceCall.set(previous)
        }
    }

    private fun removeHolderCallback(playback: Playback) {
        val callback = playback.callback ?: return
        playback.callback = null
        playback.output?.holder?.removeCallback(callback)
    }

    private fun releaseProxy(playback: Playback) {
        removeHolderCallback(playback)
        val proxy = playback.proxy ?: return
        playback.proxy = null
        proxy.release()
    }

    private fun queryVideoMeta(player: Any): IntArray = try {
        val w = XposedHelpers.callMethod(player, "getVideoWidth") as? Int ?: 0
        val h = XposedHelpers.callMethod(player, "getVideoHeight") as? Int ?: 0
        val sarNum = XposedHelpers.callMethod(player, "getVideoSarNum") as? Int ?: 1
        val sarDen = XposedHelpers.callMethod(player, "getVideoSarDen") as? Int ?: 1
        intArrayOf(w, h, sarNum, sarDen)
    } catch (_: Throwable) {
        intArrayOf(0, 0, 1, 1)
    }
}
