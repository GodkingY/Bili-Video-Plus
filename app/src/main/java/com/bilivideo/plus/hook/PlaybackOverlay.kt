package com.bilivideo.plus.hook

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.content.res.Resources
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.FrameLayout
import com.bilivideo.plus.BiliClient
import com.bilivideo.plus.config.PlaybackOverlaySettings
import kotlin.math.abs
import kotlin.math.roundToInt

internal class PlaybackOverlay private constructor(private val modulePackage: String) : Application.ActivityLifecycleCallbacks {
    companion object {
        private const val TAG = "BiliVideoPlus-Overlay"
        private const val UPDATE_INTERVAL_MS = 450L
        private const val DIM_DELAY_MS = 3_000L
        private const val DIM_DURATION_MS = 250L
        private const val IDLE_ALPHA = 0.23f

        fun install(application: Application, modulePackage: String) {
            application.registerActivityLifecycleCallbacks(PlaybackOverlay(modulePackage))
        }
    }

    private var listening = false
    private var requestId = 0
    private var enabled: Boolean? = null
    private val changed = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // The notification itself carries no trusted setting.
            if (intent.action == PlaybackOverlaySettings.CHANGED && activity != null) {
                refresh(context.applicationContext)
            }
        }
    }
    private val handler = Handler(Looper.getMainLooper())
    private var activity: Activity? = null
    private var button: Button? = null
    private var positionX = 1f
    private var positionY = 0.38f
    private val movementBounds = Rect()
    private var entryOpacity = 1f
    private var fade: ValueAnimator? = null
    private val dimEntry = Runnable {
        val entry = button ?: return@Runnable
        if (!entry.hasFocus()) {
            fade?.cancel()
            fade = ValueAnimator.ofFloat(entryOpacity, IDLE_ALPHA).apply {
                duration = DIM_DURATION_MS
                addUpdateListener { updateOpacity(entry, it.animatedValue as Float) }
                start()
            }
        }
    }
    private val update = object : Runnable {
        override fun run() {
            val owner = activity ?: return
            updateEntry(owner)
            handler.postDelayed(this, UPDATE_INTERVAL_MS)
        }
    }

    override fun onActivityStarted(activity: Activity) {
        if (listening) return
        val app = activity.applicationContext
        val filter = IntentFilter(PlaybackOverlaySettings.CHANGED)
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(changed, filter, Context.RECEIVER_EXPORTED)
            } else {
                app.registerReceiver(changed, filter)
            }
            listening = true
        } catch (error: RuntimeException) {
            Log.w(TAG, "Overlay notifications unavailable", error)
        }
    }

    private fun refresh(app: Context) {
        val id = ++requestId
        val cache = app.getSharedPreferences("bilivideo_plus_overlay", Context.MODE_PRIVATE)
        fun applySetting(value: Boolean, source: String) {
            if (id != requestId) return
            if (source != "cache" && cache.getBoolean("enabled", false) != value) {
                cache.edit().putBoolean("enabled", value).apply()
            }
            if (enabled != value) {
                enabled = value
                Log.i(TAG, "Overlay enabled=$value for ${app.packageName} via $source")
            }
            handler.removeCallbacks(update)
            if (value && activity != null) handler.post(update) else hideEntry()
        }
        val marker = PlaybackOverlaySettings.readMarker(app)
        if (marker != null) {
            applySetting(marker, "marker")
            return
        }
        applySetting(cache.getBoolean("enabled", false), "cache")
        PlaybackOverlaySettings.query(app, modulePackage) { value ->
            applySetting(value, "query")
        }
    }

    override fun onActivityStopped(activity: Activity) = Unit

    override fun onActivityResumed(activity: Activity) {
        hideEntry()
        handler.removeCallbacks(update)
        this.activity = activity
        if (activity.packageName == BiliClient.PILI_PLUS.packageName) PiliPlusMenu.resume(activity)
        refresh(activity.applicationContext)
    }

    override fun onActivityPaused(activity: Activity) {
        QualityMenuHook.dismissSettings(activity)
        if (activity.packageName == BiliClient.PILI_PLUS.packageName) PiliPlusMenu.pause(activity)
        if (this.activity !== activity) return
        this.activity = null
        handler.removeCallbacks(update)
        hideEntry()
    }

    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit

    private fun updateEntry(activity: Activity) {
        val root = activity.window.decorView as? FrameLayout ?: return hideEntry()
        if (activity.isFinishing || activity.isInPictureInPictureMode || !root.isShown) return hideEntry()
        val screen = safeBounds(root)
        val video = Rect()
        if (activity.packageName == BiliClient.PILI_PLUS.packageName) {
            if (!PiliPlusPlayer.playing || PiliPlusMenu.visible) return hideEntry()
            video.set(screen)
        } else {
            findVideoBounds(root, isVideoPage(activity), screen, video)
        }
        if (video.isEmpty) return hideEntry()

        val size = root.dp(48)
        val margin = root.dp(10)
        movementBounds.set(video.left + margin, video.top + margin,
            video.right - size - margin, video.bottom - size - margin)
        val entry = button ?: createButton(activity).also {
            root.addView(it, FrameLayout.LayoutParams(size, size))
            button = it
            scheduleDim()
            Log.i(TAG, "Showing playback entry in ${activity.javaClass.simpleName}")
        }
        placeButton(entry)
    }

    private fun hideEntry() {
        val entry = button ?: return
        button = null
        handler.removeCallbacks(dimEntry)
        fade?.cancel()
        fade = null
        entryOpacity = 1f
        (entry.parent as? ViewGroup)?.removeView(entry)
    }

    private fun revealEntry(entry: View) {
        handler.removeCallbacks(dimEntry)
        fade?.cancel()
        fade = null
        if (entry is Button && entryOpacity != 1f) updateOpacity(entry, 1f)
    }

    private fun updateOpacity(entry: Button, opacity: Float) {
        entryOpacity = opacity
        val alpha = (255 * opacity).roundToInt()
        // Fade the button's artwork without changing how Android composites the View.
        entry.background.alpha = alpha
        entry.setTextColor(Color.argb(alpha, 255, 255, 255))
    }

    private fun scheduleDim() {
        handler.removeCallbacks(dimEntry)
        if (button != null) handler.postDelayed(dimEntry, DIM_DELAY_MS)
    }

    @Suppress("DEPRECATION")
    private fun safeBounds(root: View): Rect {
        val bounds = Rect(0, 0, root.width, root.height)
        val insets = root.rootWindowInsets ?: return bounds
        if (Build.VERSION.SDK_INT >= 30) {
            val edges = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            bounds.set(edges.left, edges.top, root.width - edges.right, root.height - edges.bottom)
        } else {
            bounds.set(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                root.width - insets.systemWindowInsetRight, root.height - insets.systemWindowInsetBottom)
        }
        return bounds
    }

    private fun isVideoPage(activity: Activity): Boolean {
        val name = activity.javaClass.name.lowercase()
        return "videodetail" in name || "playeractivity" in name || "videoplayer" in name ||
            "videoplay" in name || "unitedbizdetails" in name ||
            ("bangumi" in name && ("detail" in name || "player" in name))
    }

    private fun findVideoBounds(view: View, videoPage: Boolean, visibleWindow: Rect, largest: Rect) {
        if (view.visibility != View.VISIBLE || view.alpha <= 0f) return
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findVideoBounds(view.getChildAt(index), videoPage, visibleWindow, largest)
            }
            return
        }
        val ready = when (view) {
            is SurfaceView -> view.holder.surface.isValid
            is TextureView -> view.isAvailable
            else -> false
        }
        if (!ready || (!videoPage && !isPlayerView(view))) return
        val visible = Rect()
        if (!view.getGlobalVisibleRect(visible) || !visible.intersect(visibleWindow)) return
        if (visible.width() < view.dp(145) || visible.height() < view.dp(85)) return
        if (visible.width() * visible.height() > largest.width() * largest.height()) largest.set(visible)
    }

    private fun isPlayerView(surface: View): Boolean {
        var view: View? = surface
        repeat(5) {
            val ancestor = view ?: return false
            val className = ancestor.javaClass.name.lowercase()
            val resourceName = try {
                ancestor.resources.getResourceEntryName(ancestor.id).lowercase()
            } catch (_: Resources.NotFoundException) {
                ""
            }
            if ("player" in className || "videoview" in className ||
                "player" in resourceName || resourceName in setOf("video_view", "video_render_view")) return true
            view = ancestor.parent as? View
        }
        return false
    }

    private fun createButton(activity: Activity): Button = Button(activity).apply {
        text = "Bili+"
        isAllCaps = false
        textSize = 12f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.WHITE)
        setPadding(0, 0, 0, 0)
        contentDescription = "Bili Video+，打开超分与补帧"
        backgroundTintList = null
        stateListAnimator = null
        background = RippleDrawable(ColorStateList.valueOf(0x45FFFFFF), GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xE6B42362.toInt())
            setStroke(dp(1), 0x90FFFFFF.toInt())
        }, null)
        setOnClickListener { entry ->
            revealEntry(entry)
            scheduleDim()
            QualityMenuHook.showSettings(activity)
        }
        onFocusChangeListener = View.OnFocusChangeListener { entry, focused ->
            if (focused) revealEntry(entry) else scheduleDim()
        }
        setOnTouchListener(DragEntry(this))
    }

    private fun placeButton(entry: View) {
        entry.translationX = movementBounds.left + positionX * movementBounds.width()
        entry.translationY = movementBounds.top + positionY * movementBounds.height()
    }

    private inner class DragEntry(entry: View) : View.OnTouchListener {
        private val slop = ViewConfiguration.get(entry.context).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var startX = 0f
        private var startY = 0f
        private var dragged = false

        override fun onTouch(entry: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    revealEntry(entry)
                    downX = event.rawX
                    downY = event.rawY
                    startX = entry.translationX
                    startY = entry.translationY
                    dragged = false
                    entry.isPressed = true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (abs(dx) > slop || abs(dy) > slop) dragged = true
                    if (dragged) {
                        entry.isPressed = false
                        positionX = ((startX + dx - movementBounds.left) /
                            movementBounds.width().coerceAtLeast(1)).coerceIn(0f, 1f)
                        positionY = ((startY + dy - movementBounds.top) /
                            movementBounds.height().coerceAtLeast(1)).coerceIn(0f, 1f)
                        placeButton(entry)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    entry.isPressed = false
                    if (dragged) scheduleDim() else entry.performClick()
                }
                MotionEvent.ACTION_CANCEL -> {
                    entry.isPressed = false
                    scheduleDim()
                }
            }
            return true
        }
    }

    private fun View.dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
}
