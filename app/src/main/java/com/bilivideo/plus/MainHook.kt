package com.bilivideo.plus

import android.app.Application
import android.content.Context
import android.util.Log
import com.bilivideo.plus.config.Anime4KConfig
import com.bilivideo.plus.hook.BilibiliPlayerHook
import com.bilivideo.plus.hook.PiliPlusPlayer
import com.bilivideo.plus.hook.PlaybackOverlay
import com.bilivideo.plus.hook.QualityMenuHook
import com.bilivideo.plus.lsfg.LsfgResources
import com.bilivideo.plus.shader.ShaderAssetLoader
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.IXposedHookZygoteInit
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

class MainHook : IXposedHookZygoteInit, IXposedHookLoadPackage {
    companion object {
        private const val TAG = "BiliAnime4K"
        private const val SELF_PACKAGE = "com.bilivideo.plus"
    }

    override fun initZygote(startupParam: IXposedHookZygoteInit.StartupParam) {
        ShaderAssetLoader.moduleApkPath = startupParam.modulePath
        Log.i(TAG, "initZygote: modulePath=${startupParam.modulePath}")
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        when {
            lpparam.packageName == SELF_PACKAGE -> {
                XposedHelpers.findAndHookMethod(
                    "com.bilivideo.plus.ui.MainActivity",
                    lpparam.classLoader,
                    "checkModuleActivated",
                    XC_MethodReplacement.returnConstant(true)
                )
            }
            BiliClient.entries.any { it.packageName == lpparam.packageName } -> {
                Log.i(TAG, "Injecting into ${lpparam.packageName} (process=${lpparam.processName})")
                val piliPlus = lpparam.packageName == BiliClient.PILI_PLUS.packageName
                if (piliPlus && lpparam.processName != lpparam.packageName) return

                // Use the host's resources once its application context is available.
                XposedHelpers.findAndHookMethod(
                    Application::class.java,
                    "attach",
                    Context::class.java,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val app = param.thisObject as? Application ?: return
                            val isMainProcess = lpparam.processName == lpparam.packageName
                            Anime4KConfig.init(app)
                            LsfgResources.initializeHost(app)
                            PlaybackOverlay.install(app, SELF_PACKAGE)
                            if (piliPlus) {
                                PiliPlusPlayer.install(app)
                            } else if (isMainProcess) {
                                QualityMenuHook.install(app)
                            }
                        }
                    }
                )

                // Hook IjkMediaPlayer in both main process and :ijkservice
                if (!piliPlus) BilibiliPlayerHook.install(lpparam.classLoader)
            }
        }
    }
}
