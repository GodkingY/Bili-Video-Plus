package com.bilivideo.plus.hook

import android.content.Context
import android.util.Log
import android.view.View
import com.bilivideo.plus.BiliClient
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

    fun install(context: Context, viewFactory: (Context) -> View) {
        val classLoader = context.classLoader
        val panelClass = XposedHelpers.findClassIfExists(PANEL_CLASS, classLoader) ?: return
        val hooks = mutableListOf<XC_MethodHook.Unhook>()
        try {
            val composerClass = classLoader.loadClass("androidx.compose.runtime.Composer")
            // International 6.10.0 minifies Compose, including Modifier and AndroidView.
            val international = context.packageName == BiliClient.INTERNATIONAL.packageName &&
                panelClass.declaredMethods.any { it.parameterTypes.firstOrNull()?.name == "auo0" }
            val modifierClass = classLoader.loadClass(if (international) "auo0" else "androidx.compose.ui.Modifier")
            // HD 2.5.0 keeps a second Int mask for default arguments after Composer.
            val composables = panelClass.declaredMethods.filter { method ->
                val types = method.parameterTypes
                val composerIndex = types.indexOf(composerClass)
                !Modifier.isStatic(method.modifiers) && method.returnType == Void.TYPE &&
                    composerIndex >= 1 && modifierClass in types &&
                    types.lastIndex - composerIndex in 1..2 &&
                    (composerIndex + 1..types.lastIndex).all { types[it] == Int::class.javaPrimitiveType }
            }
            val rootMethod = composables.single { method ->
                method.parameterTypes[0] == modifierClass && method.parameterTypes[1] == composerClass
            }
            // Includes automatic quality, quality groups and individual qualities. The
            // latter two also supply the entry when the host hides automatic quality.
            val rowMethods = composables.filter { it.parameterTypes.indexOf(composerClass) >= 3 }
            check(rowMethods.isNotEmpty()) { "No Compose quality rows found" }
            val bridge = AndroidViewBridge(classLoader, composerClass, modifierClass, international, viewFactory)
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
                val composerIndex = method.parameterTypes.indexOf(composerClass)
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
        private val international: Boolean,
        viewFactory: (Context) -> View,
    ) {
        private val functionClass = classLoader.loadClass("kotlin.jvm.functions.Function1")
        private val unit = classLoader.loadClass("kotlin.Unit")
            .getField(if (international) "a" else "INSTANCE").get(null)
        private val startGroup: Method = composerClass.getMethod(
            if (international) "B" else "startReplaceableGroup", Int::class.javaPrimitiveType
        )
        private val endGroup: Method = composerClass.getMethod(if (international) "M" else "endReplaceableGroup")
        private val androidView = if (international) {
            // The optimized overload takes the changed/default masks first.
            classLoader.loadClass("oo2").getDeclaredMethod(
                "a", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                modifierClass, composerClass, functionClass, functionClass,
            )
        } else {
            classLoader.loadClass("androidx.compose.ui.viewinterop.AndroidView_androidKt").getDeclaredMethod(
                "AndroidView", functionClass, modifierClass, functionClass, composerClass,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            )
        }
        private val modifier = if (international) {
            val companion = classLoader.loadClass("auo0\$a").getField("b").get(null)
            classLoader.loadClass("ora1").getMethod("f", modifierClass, Float::class.javaPrimitiveType)
                .invoke(null, companion, 1f)
        } else {
            classLoader.loadClass("androidx.compose.foundation.layout.SizeKt")
                .getMethod("fillMaxWidth", modifierClass, Float::class.javaPrimitiveType)
                .invoke(null, modifierClass.getField("Companion").get(null), 1f)
        }
        private val factory = hostFunction { argument ->
            viewFactory(argument as Context).also {
                Log.i(TAG, "Added Anime4K to the Compose quality menu")
            }
        }
        private val update = hostFunction { unit }

        fun compose(composer: Any) {
            startGroup.invoke(composer, OPTION_GROUP)
            try {
                if (international) {
                    androidView.invoke(null, 0, 0, modifier, composer, factory, update)
                } else {
                    androidView.invoke(null, factory, modifier, update, composer, 0, 0)
                }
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
