package com.bilivideo.plus.hook

import android.content.Context
import android.util.Log
import android.view.View
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy

/** Uses the host's Compose runtime so XML-based clients need no Compose dependencies. */
internal object ComposeQualityMenuHook {
    private const val TAG = "BiliAnime4K-QualityMenu"
    private const val PANEL_CLASS =
        "com.bilibili.ship.theseus.united.page.videoquality.QualityListPanel"
    private const val PREVIOUS_FRAME = "bilianime4k_previous_quality_composition"
    private const val OPTION_GROUP = 0x414B5155

    private class CompositionFrame(val panel: Any) {
        var inserted = false
    }

    fun install(classLoader: ClassLoader, viewFactory: (Context) -> View) {
        val panelClass = XposedHelpers.findClassIfExists(PANEL_CLASS, classLoader) ?: return
        val hooks = mutableListOf<XC_MethodHook.Unhook>()
        try {
            val composerClass = classLoader.loadClass("androidx.compose.runtime.Composer")
            val modifierClass = classLoader.loadClass("androidx.compose.ui.Modifier")
            val rootMethod = panelClass.declaredMethods.single { method ->
                method.returnType == Void.TYPE &&
                    method.parameterTypes.contentEquals(
                        arrayOf(modifierClass, composerClass, Int::class.javaPrimitiveType)
                    )
            }
            // Includes automatic quality, quality groups and individual qualities. The
            // latter two also supply the entry when the host hides automatic quality.
            val rowMethods = panelClass.declaredMethods.filter { method ->
                val types = method.parameterTypes
                !Modifier.isStatic(method.modifiers) && method.returnType == Void.TYPE &&
                    types.size >= 5 && types[types.size - 2] == composerClass &&
                    types.last() == Int::class.javaPrimitiveType && modifierClass in types
            }
            check(rowMethods.isNotEmpty()) { "No Compose quality rows found" }
            val bridge = AndroidViewBridge(classLoader, composerClass, modifierClass, viewFactory)
            val currentFrame = ThreadLocal<CompositionFrame>()
            hooks += XposedBridge.hookMethod(rootMethod, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    param.setObjectExtra(PREVIOUS_FRAME, currentFrame.get())
                    currentFrame.set(CompositionFrame(param.thisObject))
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    val previous = param.getObjectExtra(PREVIOUS_FRAME) as? CompositionFrame
                    if (previous == null) currentFrame.remove() else currentFrame.set(previous)
                }
            })
            rowMethods.forEach { method ->
                val composerIndex = method.parameterTypes.size - 2
                hooks += XposedBridge.hookMethod(method, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val frame = currentFrame.get() ?: return
                        if (frame.panel !== param.thisObject || frame.inserted) return
                        // Insert a sibling only while the parent menu composes. A row's
                        // independent recomposition must retain its original slot boundary.
                        frame.inserted = true
                        bridge.compose(param.args[composerIndex])
                    }
                })
            }
            Log.i(TAG, "Installed Compose quality menu hooks (${rowMethods.size} row types)")
        } catch (error: Throwable) {
            hooks.forEach { it.unhook() }
            Log.e(TAG, "Could not install Compose quality menu hooks", error)
        }
    }

    private class AndroidViewBridge(
        classLoader: ClassLoader,
        composerClass: Class<*>,
        modifierClass: Class<*>,
        viewFactory: (Context) -> View,
    ) {
        private val functionClass = classLoader.loadClass("kotlin.jvm.functions.Function1")
        private val unit = classLoader.loadClass("kotlin.Unit").getField("INSTANCE").get(null)
        private val startGroup: Method = composerClass.getMethod(
            "startReplaceableGroup", Int::class.javaPrimitiveType
        )
        private val endGroup: Method = composerClass.getMethod("endReplaceableGroup")
        private val androidView = classLoader.loadClass(
            "androidx.compose.ui.viewinterop.AndroidView_androidKt"
        ).getDeclaredMethod(
            "AndroidView", functionClass, modifierClass, functionClass, composerClass,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
        )
        private val modifier = classLoader.loadClass(
            "androidx.compose.foundation.layout.SizeKt"
        ).getMethod("fillMaxWidth", modifierClass, Float::class.javaPrimitiveType).invoke(
            null, modifierClass.getField("Companion").get(null), 1f
        )
        private val factory = hostFunction { argument ->
            viewFactory(argument as Context).also {
                Log.i(TAG, "Added Anime4K to the Compose quality menu")
            }
        }
        private val update = hostFunction { unit }

        fun compose(composer: Any) {
            startGroup.invoke(composer, OPTION_GROUP)
            try {
                androidView.invoke(null, factory, modifier, update, composer, 0, 0)
            } finally {
                endGroup.invoke(composer)
            }
        }

        private fun hostFunction(invoke: (Any?) -> Any?): Any = Proxy.newProxyInstance(
            functionClass.classLoader, arrayOf(functionClass)
        ) { proxy, method, arguments ->
            when (method.name) {
                "invoke" -> invoke(arguments?.firstOrNull())
                "equals" -> proxy === arguments?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "BiliAnime4K quality menu callback"
                else -> throw UnsupportedOperationException(method.toString())
            }
        }
    }
}
