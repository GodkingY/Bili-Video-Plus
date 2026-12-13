package com.bilivideo.plus.hook

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import com.bilivideo.plus.BiliClient
import com.bilivideo.plus.config.Anime4KConfig
import com.bilivideo.plus.config.Anime4KState
import com.bilivideo.plus.config.FrameRate
import com.bilivideo.plus.config.SuperResolutionMode
import com.bilivideo.plus.ui.Anime4KPanelView
import com.bilivideo.plus.ui.VIDEO_PLUS_TITLE
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import kotlin.math.roundToInt

object QualityMenuHook {
    private const val TAG = "BiliAnime4K-QualityMenu"
    private const val OPTION_TAG = "bilianime4k_quality_option"
    private var currentDialog: Dialog? = null

    fun install(context: Context) {
        installLegacyMenu(context)
        ComposeQualityMenuHook.install(context) { hostContext ->
            QualityOptionView(hostContext, compact = true) {
                hostContext.findActivity()?.let(::showSettings)
            }
        }

    }

    internal fun dismissSettings(activity: Activity) {
        currentDialog?.takeIf { it.ownerActivity === activity }?.dismiss()
    }

    private fun installLegacyMenu(context: Context) {
        val resources = context.resources
        val host = context.packageName
        val listId = resources.getIdentifier("recycler", "id", host)
        val menuIds = setOf(
            "bili_unite_player_quality_list",
            "bili_player_new_quality_list",
            "bangumi_player_quality_list",
        ).mapNotNull { layout ->
            resources.getIdentifier(layout, "layout", host).takeIf { it != 0 }
        }.toSet()
        if (listId == 0 || menuIds.isEmpty()) {
            Log.i(TAG, "Legacy quality menu resources are unavailable")
            return
        }

        XposedHelpers.findAndHookMethod(
            LayoutInflater::class.java,
            "inflate",
            Int::class.javaPrimitiveType,
            ViewGroup::class.java,
            Boolean::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.args[0] !in menuIds) return
                    val inflated = param.result as? View ?: return
                    // When attached, inflate returns the parent and appends the XML root to it.
                    val parent = param.args[1] as? ViewGroup
                    val menu = if (param.args[2] == true && parent != null) {
                        parent.getChildAt(parent.childCount - 1) ?: return
                    } else {
                        inflated
                    }
                    val activity = menu.context.findActivity() ?: return
                    addOption(menu, listId, activity)
                }
            }
        )

        Log.i(TAG, "Installed legacy quality menu hooks (${menuIds.size} layouts)")
    }

    private fun addOption(menu: View, listId: Int, activity: Activity) {
        val list = menu.findViewById<View>(listId) ?: return
        // Put the row beside the host's list container so both scroll with the same menu.
        val anchor = (list.parent as? RelativeLayout) ?: list
        val column = anchor.parent as? LinearLayout ?: return
        if (column.orientation != LinearLayout.VERTICAL ||
            column.findViewWithTag<View>(OPTION_TAG) != null
        ) return

        val option = QualityOptionView(menu.context) { showSettings(activity) }
        column.addView(
            option,
            column.indexOfChild(anchor),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        Log.i(TAG, "Added $VIDEO_PLUS_TITLE to the Bilibili quality menu")
    }

    internal fun showSettings(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed || currentDialog?.isShowing == true) return
        val root = activity.window.decorView
        val landscape = root.width > root.height
        val width = if (landscape) {
            (root.width * 0.48f).roundToInt().coerceAtMost(activity.dp(460))
        } else {
            (root.width * 0.90f).roundToInt()
        }
        val height = (root.height * 0.88f).roundToInt()
        val dialog = Dialog(activity)
        dialog.setOwnerActivity(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val stats = if (activity.packageName == BiliClient.PILI_PLUS.packageName) {
            PiliPlusPlayer::getLatestStats
        } else BilibiliPlayerHook::getLatestStats
        dialog.setContentView(Anime4KPanelView(activity, stats, dialog::dismiss))
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnDismissListener {
            if (currentDialog === dialog) currentDialog = null
        }
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(if (landscape) Gravity.END or Gravity.CENTER_VERTICAL else Gravity.CENTER)
            decorView.setPadding(0, 0, 0, 0)
            setLayout(width, height)
        }
        try {
            dialog.show()
            currentDialog = dialog
        } catch (e: WindowManager.BadTokenException) {
            Log.w(TAG, "The player window closed before Anime4K settings could open", e)
        }
    }

    private class QualityOptionView(
        context: Context,
        compact: Boolean = false,
        onOpen: () -> Unit,
    ) : LinearLayout(context) {
        private val status = TextView(context).apply {
            textSize = 12f
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val mainHandler = Handler(Looper.getMainLooper())
        private val configListener: (Anime4KState) -> Unit = {
            if (Looper.myLooper() == Looper.getMainLooper()) refreshStatus()
            else mainHandler.post { if (isAttachedToWindow) refreshStatus() }
        }

        init {
            tag = OPTION_TAG
            orientation = if (compact) VERTICAL else HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.dp(57)
            setPaddingRelative(
                context.dp(if (compact) 16 else 38),
                context.dp(8),
                context.dp(if (compact) 16 else 20),
                context.dp(8),
            )
            isFocusable = true
            foreground = RippleDrawable(
                ColorStateList.valueOf(0x28FFFFFF), null, ColorDrawable(Color.WHITE)
            )
            addView(TextView(context).apply {
                text = VIDEO_PLUS_TITLE
                textSize = 14f
                setTextColor(Color.WHITE)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, if (compact) {
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            } else {
                LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(status)
            setOnClickListener { onOpen() }
            refreshStatus()
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            Anime4KConfig.addListener(configListener)
            refreshStatus()
        }

        override fun onDetachedFromWindow() {
            Anime4KConfig.removeListener(configListener)
            super.onDetachedFromWindow()
        }

        private fun refreshStatus() {
            val state = Anime4KConfig.state
            val off = state.mode == SuperResolutionMode.OFF && state.frameRate == FrameRate.OFF
            val paused = !off && !state.allowsProcessing(Anime4KConfig.isLandscape)
            val multiplier = state.fixedMultiplier
            val output = if (multiplier == 0) state.frameRate.label else "${state.interpolationMode.label} ${multiplier}×"
            val summary = when {
                paused -> "竖屏暂停"
                state.mode != SuperResolutionMode.OFF && state.frameRate != FrameRate.OFF ->
                    "${state.mode.shortLabel} + $output"
                state.frameRate != FrameRate.OFF -> "补帧 $output"
                off -> "关闭"
                else -> "模式 ${state.mode.shortLabel}"
            }
            status.text = "$summary  ›"
            status.setTextColor(if (off || paused) 0xBFFFFFFF.toInt() else 0xFFFF6699.toInt())
            contentDescription = "$VIDEO_PLUS_TITLE，超分与补帧，$summary"
        }
    }

    private fun Context.findActivity(): Activity? {
        var context = this
        while (context is ContextWrapper) {
            if (context is Activity) return context
            val base = context.baseContext ?: return null
            if (base === context) return null
            context = base
        }
        return null
    }

    private fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()
}
