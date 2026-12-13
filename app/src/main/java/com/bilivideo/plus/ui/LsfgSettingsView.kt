package com.bilivideo.plus.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import com.bilivideo.plus.config.Anime4KConfig
import com.bilivideo.plus.config.LsfgOptions
import com.bilivideo.plus.config.LsfgPacing
import kotlin.math.roundToInt

internal class LsfgSettingsView(context: Context) : LinearLayout(context) {
    private val accent = Color.rgb(255, 102, 153)
    private val secondary = Color.argb(170, 255, 255, 255)
    private val bindings = mutableListOf<(LsfgOptions) -> Unit>()
    private val performanceToggle: Switch
    private var binding = false

    init {
        orientation = VERTICAL
        setPadding(dp(12), dp(12), dp(12), dp(6))
        background = GradientDrawable().apply {
            setColor(Color.argb(18, 255, 255, 255))
            cornerRadius = dp(12).toFloat()
        }
        addView(text("LSFG 参数", 14f).apply { typeface = Typeface.DEFAULT_BOLD })
        addPercent("光流精度", 25, LsfgOptions::flowPercent) { copy(flowPercent = it) }
        performanceToggle = addToggle("性能模式", "开启使用 LSFG 3.1P，关闭使用 LSFG 3.1",
            LsfgOptions::performance) { copy(performance = it) }
        addToggle("半精度计算", "开启用 FP16，关闭用 FP32",
            LsfgOptions::halfPrecision) { copy(halfPrecision = it) }
        addToggle("HDR10 使用 LSFG", null, LsfgOptions::hdr) { copy(hdr = it) }
        addToggle("转场保护", "镜头切换时保留原画", LsfgOptions::sceneProtection) {
            copy(sceneProtection = it)
        }
        addPercent("转场变化阈值", 10, LsfgOptions::sceneThreshold, LsfgOptions::sceneProtection) {
            copy(sceneThreshold = it)
        }
        addChoice("源帧队列深度", (3..8).toList(), { "$it 帧" }, LsfgOptions::queueDepth) {
            copy(queueDepth = it)
        }
        addChoice("帧调度预设", LsfgPacing.entries, LsfgPacing::label, LsfgOptions::pacing) {
            copy(pacing = it)
        }
        addToggle("按目标时刻送显", null, LsfgOptions::vsync) { copy(vsync = it) }
        addChoice("送显提前余量", (1..5).toList(), { "$it ms" }, LsfgOptions::presentSlackMs,
            LsfgOptions::vsync) { copy(presentSlackMs = it) }
        addToggle("平滑帧间时间抖动", null, LsfgOptions::smoothPacing) { copy(smoothPacing = it) }
        addToggle("旁路（原帧率对比）", null, LsfgOptions::bypass) { copy(bypass = it) }
    }

    fun bind(options: LsfgOptions) {
        binding = true
        try {
            bindings.forEach { it(options) }
        } finally {
            binding = false
        }
    }

    fun revealPrimarySettings() {
        if (width > 0 && performanceToggle.bottom > 0) {
            requestRectangleOnScreen(Rect(0, 0, width, performanceToggle.bottom), false)
        }
    }

    private fun addToggle(
        title: String,
        description: String?,
        read: (LsfgOptions) -> Boolean,
        update: LsfgOptions.(Boolean) -> LsfgOptions,
    ): Switch {
        val toggle = panelSwitch(context).apply {
            text = title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            minHeight = dp(44)
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(accent, Color.LTGRAY),
            )
            setOnCheckedChangeListener { _, checked ->
                if (!binding) Anime4KConfig.setLsfgOptions { update(it, checked) }
            }
        }
        addView(toggle, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        if (description != null) {
            addView(text(description, 11.5f, secondary).apply { setPadding(0, 0, 0, dp(6)) })
        }
        bindings += { toggle.isChecked = read(it) }
        return toggle
    }

    private fun <T> addChoice(
        title: String,
        choices: List<T>,
        label: (T) -> String,
        read: (LsfgOptions) -> T,
        enabled: (LsfgOptions) -> Boolean = { true },
        update: LsfgOptions.(T) -> LsfgOptions,
    ) {
        val value = text("", 13f, accent)
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(44)
            isFocusable = true
            addView(text(title, 14f), LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(value)
            setOnClickListener {
                val popup = PopupMenu(context, value)
                choices.forEachIndexed { index, choice ->
                    popup.menu.add(0, index, index, label(choice))
                }
                popup.setOnMenuItemClickListener { item ->
                    Anime4KConfig.setLsfgOptions { update(it, choices[item.itemId]) }
                    true
                }
                popup.show()
            }
        }
        addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        bindings += { options ->
            val selected = label(read(options))
            value.text = "$selected  ▾"
            row.contentDescription = "$title，$selected"
            row.isEnabled = enabled(options)
            row.alpha = if (row.isEnabled) 1f else 0.45f
        }
    }

    private fun addPercent(
        title: String,
        minimum: Int,
        read: (LsfgOptions) -> Int,
        enabled: (LsfgOptions) -> Boolean = { true },
        update: LsfgOptions.(Int) -> LsfgOptions,
    ) {
        val label = text("", 14f).apply { setPadding(0, dp(8), 0, 0) }
        addView(label)
        fun commit(value: Int) = Anime4KConfig.setLsfgOptions { update(it, value) }
        var scrubbing = false
        val slider = SeekBar(context).apply {
            max = 100 - minimum
            minimumHeight = dp(44)
            contentDescription = title
            progressTintList = ColorStateList.valueOf(accent)
            thumbTintList = ColorStateList.valueOf(accent)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar: SeekBar) {
                    scrubbing = true
                }
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    val percent = progress + minimum
                    label.text = "$title  $percent%"
                    if (fromUser && !scrubbing) commit(percent)
                }
                override fun onStopTrackingTouch(bar: SeekBar) {
                    scrubbing = false
                    commit(bar.progress + minimum)
                }
            })
        }
        addView(slider, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        bindings += { options ->
            if (!scrubbing) {
                val percent = read(options)
                slider.progress = percent - minimum
                label.text = "$title  $percent%"
            }
            slider.isEnabled = enabled(options)
            label.alpha = if (slider.isEnabled) 1f else 0.45f
        }
    }

    private fun text(value: String, size: Float, color: Int = Color.WHITE) =
        TextView(context).apply {
            text = value
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
            setTextColor(color)
        }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
}
