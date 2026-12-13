package com.bilivideo.plus.hook

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.util.Log
import android.widget.Toast
import com.bilivideo.plus.lsfg.LsfgResources
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers

/** Opens the system file picker under the player UID when the module provider is inaccessible. */
internal object PlayerLsfgImport {
    private const val REQUEST_CODE = 0x4B56
    private const val TAG = "BiliAnime4K-LSFG"
    private var busy = false

    @Suppress("DEPRECATION")
    fun pick(activity: Activity) {
        if (busy) return
        val activityType = activity.javaClass
        val app = activity.applicationContext
        val receiver = object : XC_MethodHook() {
            lateinit var registration: Unhook

            override fun beforeHookedMethod(param: MethodHookParam) {
                if (param.thisObject.javaClass != activityType || param.args[0] != REQUEST_CODE) return
                registration.unhook()
                param.result = null
                val document = (param.args[2] as? Intent)?.data
                if (param.args[1] != Activity.RESULT_OK || document == null) {
                    busy = false
                    return
                }
                Thread({
                    val result = runCatching { LsfgResources.saveShaders(app, document) }
                    result.exceptionOrNull()?.let { Log.w(TAG, "Could not import player LSFG shaders", it) }
                    activity.runOnUiThread {
                        busy = false
                        val message = if (result.isSuccess) "LSFG 着色器已导入播放器" else
                            "导入失败，请选择包含 Vulkan 着色器的兼容 Lossless.dll"
                        Toast.makeText(app, message, Toast.LENGTH_LONG).show()
                    }
                }, "BiliVideoPlus-Player-LSFG-Import").start()
            }
        }
        try {
            val method = XposedHelpers.findMethodBestMatch(
                activityType, "onActivityResult", Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Intent::class.java,
            )
            receiver.registration = XposedBridge.hookMethod(method, receiver)
        } catch (error: ReflectiveOperationException) {
            Log.w(TAG, "Unable to register the player file picker", error)
            Toast.makeText(app, "无法打开播放器导入入口", Toast.LENGTH_SHORT).show()
            return
        } catch (error: NoSuchMethodError) {
            Log.w(TAG, "Unable to find the player file picker callback", error)
            Toast.makeText(app, "无法打开播放器导入入口", Toast.LENGTH_SHORT).show()
            return
        }
        val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        busy = true
        try {
            activity.startActivityForResult(picker, REQUEST_CODE)
        } catch (error: ActivityNotFoundException) {
            receiver.registration.unhook()
            busy = false
            Toast.makeText(app, "未找到系统文件选择器", Toast.LENGTH_SHORT).show()
        }
    }
}
