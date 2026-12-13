package com.bilivideo.plus.hook

import android.app.Activity
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.accessibility.AccessibilityNodeProvider
import android.widget.FrameLayout
import android.widget.TextView
import com.bilivideo.plus.ui.VIDEO_PLUS_TITLE
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import kotlin.math.roundToInt

/** Flutter draws the popup inside its canvas. Anchor a native row to its semantic bounds. */
internal object PiliPlusMenu {
    private const val TAG = "BiliVideoPlus-Pili"
    private val quality = Regex("""^(?:\d{3,4}\s*P|[48]K|HDR|杜比视界|Dolby Vision)""", RegexOption.IGNORE_CASE)
    private val handler = Handler(Looper.getMainLooper())
    private var activity: Activity? = null
    private var engine = WeakReference<Any>(null)
    private var bridge = WeakReference<AccessibilityNodeProvider>(null)
    private var requested = false
    private var forced = false
    private var entry: TextView? = null
    private var pending = false
    private var nodeFields: NodeFields? = null
    val visible get() = entry != null

    fun install(jni: Class<*>) {
        XposedBridge.hookAllMethods(jni, "setAccessibilityDelegate", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val delegate = param.args[0]
                if (delegate == null && engine.get() !== param.thisObject) return
                val provider = delegate?.javaClass?.declaredFields?.firstOrNull {
                    AccessibilityNodeProvider::class.java.isAssignableFrom(it.type)
                }?.read(delegate) as? AccessibilityNodeProvider
                engine = WeakReference(if (provider != null) param.thisObject else null)
                bridge = WeakReference(provider)
                requested = false
                hide()
                if (provider != null) handler.post { playbackChanged() }
            }
        })
        XposedBridge.hookAllMethods(jni, "setSemanticsEnabled", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (param.thisObject !== engine.get() || forced) return
                requested = param.args[0] == true
                if (active()) param.args[0] = true
            }
        })
        XposedBridge.hookAllMethods(jni, "updateSemantics", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.thisObject !== engine.get() || !active() || pending) return
                // Skip updates for the playback clock and scrolling comments.
                val changed = param.args.getOrNull(1) as? Array<*>
                if (visible || changed == null || changed.any { it is String && isQuality(it) }) scheduleScan()
            }
        })
    }

    fun resume(owner: Activity) {
        activity = owner
        playbackChanged()
    }

    fun pause(owner: Activity) {
        if (activity !== owner) return
        activity = null
        playbackChanged()
    }

    private fun active() = activity != null && PiliPlusPlayer.playing

    fun playbackChanged() {
        val enabled = active()
        if (!enabled) hide()
        val jni = engine.get() ?: return
        try {
            // Ask only this engine for semantics during playback. Preserve the
            // value Flutter requested on behalf of Android accessibility services.
            forced = true
            XposedHelpers.callMethod(jni, "setSemanticsEnabled", enabled || requested)
            if (enabled) scheduleScan()
        } catch (error: Throwable) {
            Log.w(TAG, "Flutter semantics unavailable", error)
        } finally {
            forced = false
        }
    }

    private fun scheduleScan() {
        if (pending) return
        pending = true
        handler.postDelayed({
            pending = false
            val owner = activity ?: return@postDelayed
            if (!active() || owner.isFinishing || owner.isInPictureInPictureMode) return@postDelayed hide()
            val provider = bridge.get() ?: return@postDelayed hide()
            try {
                val bounds = findMenu(provider) ?: return@postDelayed hide()
                place(owner, bounds)
            } catch (error: Exception) {
                hide()
                Log.w(TAG, "Could not read the quality popup", error)
            }
        }, 90)
    }

    private fun Field.read(owner: Any): Any? {
        isAccessible = true
        return get(owner)
    }

    private class NodeFields(val type: Class<*>) {
        val rect = type.declaredFields.singleOrNull { it.type == Rect::class.java }
        val labels = type.declaredFields.filter { it.type == String::class.java }
    }

    private fun isQuality(label: String) = label.length <= 40 && quality.containsMatchIn(label.trim())

    private fun findMenu(provider: AccessibilityNodeProvider): Rect? {
        // The root semantic node has ID 0. Flutter stores custom actions in
        // another map, whose entries have no global rectangle.
        for (field in provider.javaClass.declaredFields) {
            if (!Map::class.java.isAssignableFrom(field.type)) continue
            val nodes = field.read(provider) as? Map<*, *> ?: continue
            val root = nodes[0] ?: continue
            val fields = nodeFields?.takeIf { it.type == root.javaClass }
                ?: NodeFields(root.javaClass).also { nodeFields = it }
            val rect = fields.rect ?: continue
            val rows = mutableListOf<Rect>()
            for (node in nodes.values) {
                if (node == null) continue
                val box = rect.read(node) as? Rect ?: continue
                if (box.isEmpty || box.width() < box.height()) continue
                if (fields.labels.any { label ->
                        val text = label.read(node) as? String
                        text != null && isQuality(text)
                    }) rows.add(box)
            }
            val group = rows.groupBy { it.left }.values.maxByOrNull { it.size } ?: continue
            if (group.distinctBy { it.top }.size < 2) continue
            val bounds = Rect()
            group.forEach(bounds::union)
            return bounds
        }
        return null
    }

    private fun place(owner: Activity, menu: Rect) {
        val root = owner.window.decorView as? FrameLayout ?: return
        val density = root.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).roundToInt()
        val height = dp(42)
        val width = maxOf(menu.width(), dp(112))
        val gap = dp(11)
        if (root.width < width || root.height < height || !menu.intersect(0, 0, root.width, root.height)) return hide()
        val above = menu.top >= height + gap
        val below = menu.bottom + gap + height <= root.height
        val left = when {
            above || below -> menu.left
            menu.left > width + gap -> menu.left - width - gap
            menu.right + gap + width <= root.width -> menu.right + gap
            else -> return hide()
        }.coerceIn(0, root.width - width)
        val top = when {
            above -> menu.top - height - gap
            below -> menu.bottom + gap
            else -> menu.top.coerceAtMost(root.height - height)
        }
        val button = entry ?: TextView(owner).apply {
            text = VIDEO_PLUS_TITLE
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(0xED30222A.toInt())
                setStroke(dp(1), 0xDCFF76A3.toInt())
            }
            isFocusable = true
            setOnClickListener { QualityMenuHook.showSettings(owner) }
            root.addView(this, FrameLayout.LayoutParams(width, height, Gravity.TOP or Gravity.LEFT))
            entry = this
            Log.i(TAG, "Attached quality entry at $menu")
        }
        if (button.layoutParams.width != width) button.layoutParams = button.layoutParams.apply { this.width = width }
        button.translationX = left.toFloat()
        button.translationY = top.toFloat()
    }

    private fun hide() {
        val button = entry ?: return
        (button.parent as? FrameLayout)?.removeView(button)
        entry = null
    }
}
