package com.bilivideo.plus.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import com.bilivideo.plus.BiliClient
import com.bilivideo.plus.config.Anime4KConfig
import com.bilivideo.plus.config.Anime4KState
import com.bilivideo.plus.config.FrameRate
import com.bilivideo.plus.config.InterpolationMode
import com.bilivideo.plus.config.InterpolationMultipliers
import com.bilivideo.plus.config.SuperResolutionMode
import com.bilivideo.plus.config.SuperResolutionQuality
import com.bilivideo.plus.config.TargetResolution
import com.bilivideo.plus.gl.RenderStats
import com.bilivideo.plus.gl.InterpolationStatus
import com.bilivideo.plus.hook.PlayerLsfgImport
import java.util.Locale

internal const val VIDEO_PLUS_TITLE = "Bili Video+"

internal fun panelSwitch(context: Context): Switch {
    if (context.packageName != BiliClient.PILI_PLUS.packageName) return Switch(context)

    // PiliPlus's Flutter activity theme supplies text but no visible switch artwork.
    val themed = ContextThemeWrapper(context, android.R.style.Theme_Material)
    val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
    val density = context.resources.displayMetrics.density
    return Switch(themed).apply {
        showText = false
        switchMinWidth = (48 * density).toInt()
        switchPadding = (8 * density).toInt()
        gravity = Gravity.CENTER_VERTICAL
        thumbTintList = ColorStateList(states, intArrayOf(0xFFFF8FB6.toInt(), Color.WHITE))
        trackTintList = ColorStateList(states, intArrayOf(0xFFB54672.toInt(), 0xFF787C88.toInt()))
    }
}

/** Playback controls hosted in Bilibili's Activity context. */
class Anime4KPanelView(
    context: Context,
    private val statsProvider: (() -> RenderStats)? = null,
    private val onClose: (() -> Unit)? = null,
) : LinearLayout(context) {

    private enum class Page { UPSCALE, INTERPOLATION }

    private companion object {
        var lastPage = Page.UPSCALE
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val modeChips = LinkedHashMap<SuperResolutionMode, TextView>()
    private val qualityChips = LinkedHashMap<SuperResolutionQuality, TextView>()
    private val targetResChips = LinkedHashMap<TargetResolution, TextView>()
    private val frameRateChips = LinkedHashMap<FrameRate, TextView>()
    private val interpolationChips = LinkedHashMap<InterpolationMode, TextView>()
    private val lsfgSettings = LsfgSettingsView(context)
    private val playerImportButton = createPlayerImportButton()
    private val outputChip = createChip("") { showOutputChoices() }
    private val interpolationOffChip = createChip("关闭") { toggleInterpolation() }
    private val customRateChip = createChip("自定义 FPS") { showCustomRateDialog() }
    private val upscaleTab = createChip("超分") { showPage(Page.UPSCALE) }
    private val interpolationTab = createChip("补帧") { showPage(Page.INTERPOLATION) }
    private val upscalePage = column()
    private val interpolationPage = column()
    private val contentScroll = ScrollView(context).apply {
        isFillViewport = true
        isVerticalScrollBarEnabled = false
        clipToPadding = false
    }
    private var page = lastPage

    private lateinit var descText: TextView
    private lateinit var statsText: TextView
    private lateinit var darkenSwitch: Switch
    private lateinit var thinSwitch: Switch
    private lateinit var deblurSwitch: Switch
    private lateinit var rememberSwitch: Switch
    private lateinit var landscapeOnlySwitch: Switch

    private var updatingUi = false

    private val configListener: (Anime4KState) -> Unit = {
        mainHandler.post { refreshUi() }
    }

    private val statsPoller = object : Runnable {
        override fun run() {
            if (isAttachedToWindow) {
                refreshStats()
                mainHandler.postDelayed(this, 600)
            }
        }
    }

    init {
        orientation = VERTICAL
        background = roundedRect(Color.argb(247, 22, 24, 30), dp(18).toFloat(), Color.argb(40, 255, 255, 255), dp(1))
        val header = column().apply { setPadding(dp(16), dp(6), dp(16), dp(7)) }
        val root = column().apply { setPadding(dp(16), dp(4), dp(16), dp(16)) }

        // Title bar
        val titleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(context).apply {
            text = VIDEO_PLUS_TITLE
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = -0.02f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleRow.addView(titleTv)
        if (onClose != null) {
            val closeBtn = createChip("×") { onClose.invoke() }.apply {
                contentDescription = "关闭 $VIDEO_PLUS_TITLE 面板"
                setTextColor(Color.argb(215, 255, 255, 255))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                minWidth = dp(44)
            }
            titleRow.addView(closeBtn)
        }
        header.addView(titleRow)
        val tabs = LinearLayout(context).apply {
            setPadding(dp(3), dp(3), dp(3), dp(3))
            background = roundedRect(Color.argb(20, 255, 255, 255), dp(14).toFloat())
            addView(upscaleTab, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(interpolationTab, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(4) })
        }
        header.addView(tabs, marginTop(2))
        addView(header)

        // Live stats bar (shown when inside Bilibili player)
        statsText = TextView(context).apply {
            setTextColor(Color.rgb(125, 211, 252))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = roundedRect(Color.argb(26, 56, 189, 248), dp(10).toFloat())
            visibility = if (statsProvider != null) View.VISIBLE else View.GONE
        }
        root.addView(statsText)

        val rateCard = settingsCard()
        rateCard.addView(sectionLabel("补帧算法"))
        val algorithmRow = LinearLayout(context)
        InterpolationMode.entries.forEachIndexed { index, mode ->
            val chip = createChip(mode.label) {
                val alreadySelected = Anime4KConfig.state.interpolationMode == mode
                Anime4KConfig.setInterpolationMode(mode)
                if (mode == InterpolationMode.LSFG && alreadySelected) revealLsfgSettings()
            }.apply { setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f) }
            interpolationChips[mode] = chip
            algorithmRow.addView(chip, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                if (index > 0) marginStart = dp(6)
            })
        }
        rateCard.addView(algorithmRow, marginTop(6))
        rateCard.addView(playerImportButton, marginTop(10))

        val outputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(outputChip, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(interpolationOffChip, LayoutParams(dp(76), LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            })
        }
        rateCard.addView(outputRow, marginTop(10))
        FrameRate.presets.chunked(3).forEach { rates ->
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            rates.forEachIndexed { index, rate ->
                val chip = createChip(rate.label) { Anime4KConfig.setFrameRate(rate) }
                frameRateChips[rate] = chip
                row.addView(chip, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (index > 0) marginStart = dp(8)
                })
            }
            rateCard.addView(row, marginTop(6))
        }
        rateCard.addView(customRateChip, marginTop(6))
        interpolationPage.addView(rateCard, marginTop(10))
        interpolationPage.addView(lsfgSettings, marginTop(10))
        interpolationPage.addView(TextView(context).apply {
            text = "HDR10 可用 LSFG 或 SmoothMotion。"
            setTextColor(Color.argb(185, 255, 255, 255))
            textSize = 12f
        }, marginTop(6))

        // Section: Mode
        val modeCard = settingsCard()
        modeCard.addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(sectionLabel("超分模式"), LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            val off = createChip("关闭") { Anime4KConfig.setMode(SuperResolutionMode.OFF) }
            modeChips[SuperResolutionMode.OFF] = off
            addView(off, LayoutParams(dp(76), LayoutParams.WRAP_CONTENT))
        })
        modeCard.addView(buildModeRow(listOf(SuperResolutionMode.A, SuperResolutionMode.B, SuperResolutionMode.C)), marginTop(8))
        modeCard.addView(buildModeRow(listOf(SuperResolutionMode.A_PLUS, SuperResolutionMode.B_PLUS, SuperResolutionMode.C_PLUS)), marginTop(8))

        // Current mode description
        descText = TextView(context).apply {
            setTextColor(Color.argb(190, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedRect(Color.argb(18, 255, 255, 255), dp(12).toFloat())
        }
        modeCard.addView(descText, marginTop(10))
        upscalePage.addView(modeCard, marginTop(10))

        // Section: Quality
        val animeQualityControls = settingsCard()
        animeQualityControls.addView(sectionLabel("超分质量"))
        val qualityRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        SuperResolutionQuality.values().forEachIndexed { idx, q ->
            val chip = createChip("${q.label} (${q.suffix})") {
                Anime4KConfig.setQuality(q)
            }
            qualityChips[q] = chip
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            if (idx > 0) lp.marginStart = dp(8)
            qualityRow.addView(chip, lp)
        }
        animeQualityControls.addView(qualityRow, marginTop(8))
        animeQualityControls.addView(sectionLabel("超分目标分辨率"), marginTop(14))
        val targetRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        TargetResolution.values().forEachIndexed { idx, res ->
            val chip = createChip(res.label) {
                Anime4KConfig.setTargetResolution(res)
            }
            targetResChips[res] = chip
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            if (idx > 0) lp.marginStart = dp(8)
            targetRow.addView(chip, lp)
        }
        animeQualityControls.addView(targetRow, marginTop(8))
        upscalePage.addView(animeQualityControls, marginTop(10))

        // Section: Line filters
        val animeFilterControls = column()
        animeFilterControls.addView(sectionLabel("线条处理"), marginTop(14))
        val filterCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect(Color.argb(18, 255, 255, 255), dp(12).toFloat())
        }
        darkenSwitch = addSwitchRow(filterCard, "线条加深", "让线条更黑、更明显") { checked ->
            if (!updatingUi) Anime4KConfig.setDarken(checked)
        }
        filterCard.addView(divider())
        thinSwitch = addSwitchRow(filterCard, "线条细化", "让线条更细") { checked ->
            if (!updatingUi) Anime4KConfig.setThin(checked)
        }
        filterCard.addView(divider())
        deblurSwitch = addSwitchRow(filterCard, "去模糊", "让模糊画面更清晰") { checked ->
            if (!updatingUi) Anime4KConfig.setDeblur(checked)
        }
        animeFilterControls.addView(filterCard, marginTop(8))
        upscalePage.addView(animeFilterControls)

        root.addView(upscalePage)
        root.addView(interpolationPage)

        // Section: Preferences
        root.addView(sectionLabel("偏好设置"), marginTop(14))
        val prefCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRect(Color.argb(18, 255, 255, 255), dp(12).toFloat())
        }
        rememberSwitch = addSwitchRow(prefCard, "记忆超分与补帧", "记住超分与补帧的播放设置") { checked ->
            if (!updatingUi) Anime4KConfig.setRemember(checked)
        }
        prefCard.addView(divider())
        landscapeOnlySwitch = addSwitchRow(prefCard, "仅横屏启用超分与补帧", "竖屏暂停两项，回到横屏自动恢复") { checked ->
            if (!updatingUi) Anime4KConfig.setLandscapeOnly(checked)
        }
        root.addView(prefCard, marginTop(8))

        contentScroll.addView(root, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(contentScroll, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        showPage(page)
        refreshUi()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        Anime4KConfig.addListener(configListener)
        refreshUi()
        if (statsProvider != null) {
            mainHandler.removeCallbacks(statsPoller)
            mainHandler.post(statsPoller)
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        Anime4KConfig.removeListener(configListener)
        mainHandler.removeCallbacks(statsPoller)
    }

    private fun buildModeRow(modes: List<SuperResolutionMode>): LinearLayout {
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        modes.forEachIndexed { idx, mode ->
            val chip = createChip(mode.label) {
                Anime4KConfig.setMode(mode)
            }
            modeChips[mode] = chip
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            if (idx > 0) lp.marginStart = dp(8)
            row.addView(chip, lp)
        }
        return row
    }

    private fun createPlayerImportButton() = Button(context).apply {
        val condition = "首页导入不生效时"
        isAllCaps = false
        gravity = Gravity.CENTER
        textSize = 14f
        setTextColor(Color.argb(220, 255, 255, 255))
        text = SpannableString("${condition}在此导入dll").apply {
            val flags = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            setSpan(StyleSpan(Typeface.BOLD), condition.length, length, flags)
            setSpan(ForegroundColorSpan(Color.rgb(255, 164, 196)), condition.length, length, flags)
        }
        setPadding(dp(12), dp(8), dp(12), dp(8))
        minimumHeight = dp(48)
        backgroundTintList = null
        stateListAnimator = null
        val radius = dp(11).toFloat()
        background = RippleDrawable(
            ColorStateList.valueOf(Color.argb(45, 255, 143, 182)),
            roundedRect(Color.argb(22, 255, 143, 182), radius, Color.argb(95, 255, 143, 182), dp(1)),
            roundedRect(Color.WHITE, radius),
        )
        setOnClickListener { (this@Anime4KPanelView.context as? Activity)?.let(PlayerLsfgImport::pick) }
    }

    private fun createChip(label: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            minHeight = dp(44)
            isFocusable = true
            setPadding(dp(4), dp(6), dp(4), dp(6))
            setOnClickListener { onClick() }
        }
    }

    private fun sectionLabel(title: String): TextView = TextView(context).apply {
        text = title
        setTextColor(Color.argb(150, 255, 255, 255))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        typeface = Typeface.DEFAULT_BOLD
    }

    private fun addSwitchRow(
        container: LinearLayout,
        title: String,
        subtitle: String,
        onToggle: (Boolean) -> Unit,
    ): Switch {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(context).apply {
            text = title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        })
        textCol.addView(TextView(context).apply {
            text = subtitle
            setTextColor(Color.argb(145, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        })
        val sw = panelSwitch(context).apply {
            setOnCheckedChangeListener { _, isChecked -> onToggle(isChecked) }
        }
        row.addView(textCol)
        row.addView(sw)
        row.setOnClickListener { sw.toggle() }
        container.addView(row)
        return sw
    }

    private fun divider(): View = View(context).apply {
        setBackgroundColor(Color.argb(28, 255, 255, 255))
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
            marginStart = dp(12)
            marginEnd = dp(12)
        }
    }

    private fun revealLsfgSettings() {
        val observer = viewTreeObserver
        observer.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (observer.isAlive) observer.removeOnPreDrawListener(this)
                if (lsfgSettings.visibility == View.VISIBLE) lsfgSettings.revealPrimarySettings()
                return true
            }
        })
        postInvalidateOnAnimation()
    }

    private fun showPage(selected: Page) {
        page = selected
        lastPage = selected
        val upscaleSelected = selected == Page.UPSCALE
        upscalePage.visibility = if (upscaleSelected) View.VISIBLE else View.GONE
        interpolationPage.visibility = if (upscaleSelected) View.GONE else View.VISIBLE
        styleChip(upscaleTab, upscaleSelected, quiet = true)
        styleChip(interpolationTab, !upscaleSelected, quiet = true)
        contentScroll.scrollTo(0, 0)
        refreshStats()
    }

    private fun showOutputChoices() {
        val selected = Anime4KConfig.state.fixedMultiplier
        PopupMenu(context, outputChip).apply {
            menu.add(0, 0, 0, "按目标帧率")
            for (multiplier in InterpolationMultipliers.fixedRange) {
                menu.add(0, multiplier, multiplier, "固定 ${multiplier}×")
            }
            menu.setGroupCheckable(0, true, true)
            menu.findItem(selected)?.isChecked = true
            setOnMenuItemClickListener {
                Anime4KConfig.setInterpolationMultiplier(it.itemId)
                true
            }
        }.show()
    }

    private fun toggleInterpolation() {
        val state = Anime4KConfig.state
        if (state.frameRate == FrameRate.OFF && state.fixedMultiplier != 0) {
            Anime4KConfig.setInterpolationMultiplier(state.fixedMultiplier)
        } else {
            Anime4KConfig.setFrameRate(FrameRate.OFF)
        }
    }

    private fun showCustomRateDialog() {
        val state = Anime4KConfig.state
        val range = FrameRate.supportedFps
        val input = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            isSingleLine = true
            hint = "${range.first}–${range.last} FPS"
            contentDescription = "目标帧率"
            if (state.frameRate != FrameRate.OFF) setText(state.frameRate.fps.toString())
            selectAll()
        }
        val body = LinearLayout(context).apply {
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(input, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
        val dialog = AlertDialog.Builder(context)
            .setTitle("自定义目标帧率")
            .setView(body)
            .setNegativeButton("取消", null)
            .setPositiveButton("应用", null)
            .create()
        input.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val fps = input.text.toString().trim().toIntOrNull()
            if (fps == null || fps !in range) {
                input.error = "请输入 ${range.first}–${range.last} 之间的整数"
            } else {
                Anime4KConfig.setFrameRate(FrameRate.fromFps(fps))
                dialog.dismiss()
            }
        }
    }

    private fun refreshUi() {
        updatingUi = true
        val s = Anime4KConfig.state
        for ((mode, chip) in modeChips) {
            styleChip(chip, s.mode == mode)
        }
        for ((q, chip) in qualityChips) {
            styleChip(chip, s.quality == q)
        }
        for ((res, chip) in targetResChips) {
            styleChip(chip, s.targetResolution == res)
        }
        val showLsfgSettings = s.interpolationMode == InterpolationMode.LSFG
        val multiplier = s.fixedMultiplier
        val fixed = multiplier != 0
        outputChip.text = if (fixed) "固定倍率 · ${multiplier}×  ▾" else "按目标帧率  ▾"
        outputChip.contentDescription = "补帧输出方式，${if (fixed) "固定 ${multiplier} 倍" else "按目标帧率"}"
        styleChip(outputChip, selected = true, quiet = true)
        val interpolationOff = s.frameRate == FrameRate.OFF
        interpolationOffChip.text = when {
            interpolationOff && fixed -> "开启"
            interpolationOff -> "已关闭"
            else -> "关闭"
        }
        interpolationOffChip.contentDescription = "${interpolationOffChip.text}补帧"
        styleChip(interpolationOffChip, interpolationOff && !fixed)
        for ((rate, chip) in frameRateChips) {
            chip.isEnabled = !fixed
            chip.alpha = if (chip.isEnabled) 1f else 0.42f
            styleChip(chip, chip.isEnabled && s.frameRate == rate)
        }
        val custom = s.frameRate != FrameRate.OFF && s.frameRate !in FrameRate.presets
        customRateChip.text = if (custom) "自定义 · ${s.frameRate.label}" else "自定义 FPS"
        customRateChip.isEnabled = !fixed
        customRateChip.alpha = if (fixed) 0.42f else 1f
        styleChip(customRateChip, custom && !fixed)
        for ((mode, chip) in interpolationChips) {
            styleChip(chip, s.interpolationMode == mode)
        }
        lsfgSettings.visibility = if (showLsfgSettings) View.VISIBLE else View.GONE
        playerImportButton.visibility = if (showLsfgSettings && context is Activity) View.VISIBLE else View.GONE
        if (showLsfgSettings) lsfgSettings.bind(s.lsfg)

        descText.text = s.mode.description

        darkenSwitch.isChecked = s.darken
        thinSwitch.isChecked = s.thin
        deblurSwitch.isChecked = s.deblur
        rememberSwitch.isChecked = s.remember
        landscapeOnlySwitch.isChecked = s.landscapeOnly
        updatingUi = false
        refreshStats()
    }

    private fun refreshStats() {
        val provider = statsProvider ?: return
        val st = provider.invoke()
        val config = Anime4KConfig.state
        val rate = config.frameRate
        val useUhdSettings = st.isUhdSource && !st.isResolutionBlocked
        val description = if (useUhdSettings) {
            "4K 片源使用 Anime4K CNN 重建线条。「超分质量」切换 S / M / L 模型及细节强度。"
        } else {
            config.mode.description
        }
        if (descText.text != description) descText.text = description
        if (!config.allowsProcessing(Anime4KConfig.isLandscape) &&
            (config.mode != SuperResolutionMode.OFF || rate != FrameRate.OFF)
        ) {
            val status = "竖屏 · 超分与补帧暂停"
            if (statsText.text != status) statsText.text = status
            return
        }
        if (page == Page.INTERPOLATION) {
            if (rate == FrameRate.OFF) {
                statsText.text = "补帧已关闭"
                return
            }
            val multiplier = config.fixedMultiplier
            val interpolation = st.interpolation?.takeIf { it.target == rate && it.fixedMultiplier == multiplier }
            val status = when {
                st.isHdrBypassed -> "原生 HDR · 补帧暂停"
                interpolation == null -> "等待视频帧"
                else -> when (interpolation.status) {
                    InterpolationStatus.MEASURING -> "测量片源帧率"
                    InterpolationStatus.ACTIVE -> when (interpolation.mode) {
                        InterpolationMode.REALTIME -> "SmoothMotion GPU 补帧"
                        InterpolationMode.MPVRX -> "mpvRx GPU 补帧"
                        InterpolationMode.LSFG ->
                            if (config.lsfg.performance) "LSFG 3.1P Vulkan 补帧" else "LSFG 3.1 Vulkan 补帧"
                    }
                    InterpolationStatus.SOURCE_AT_TARGET -> "片源已达到目标"
                    InterpolationStatus.UNAVAILABLE -> interpolation.detail
                        ?.let { "补帧不可用 · $it" } ?: "补帧不可用 · 原帧率播放"
                    InterpolationStatus.BYPASSED -> "LSFG 旁路 · 原帧率播放"
                }
            }
            val source = if (st.videoWidth > 0 && st.videoHeight > 0) {
                " · ${st.videoWidth}×${st.videoHeight}"
            } else ""
            val format = if (st.isHdr10Output) " · HDR10" else ""
            val goal = when {
                multiplier == 0 -> "目标 ${rate.label}"
                interpolation == null || interpolation.effectiveFps <= 0 -> "固定 ${multiplier}×"
                else -> String.format(Locale.US, "固定 %d× · 目标 %.1f FPS", multiplier, interpolation.effectiveFps)
            }
            val timing = if (interpolation != null && interpolation.submittedFps > 0 &&
                interpolation.status != InterpolationStatus.MEASURING
            ) {
                String.format(Locale.US,
                    "%s%s%s\n%s\n片源 %.1f · 提交 %.1f · 其中补帧 %.1f FPS",
                    status, source, format, goal, interpolation.sourceFps, interpolation.submittedFps,
                    interpolation.generatedFps)
            } else "$status$source$format\n$goal"
            if (statsText.text != timing) statsText.text = timing
            return
        }
        if (st.isHdrBypassed) {
            statsText.text = "HDR 原生输出 · 超分暂停"
            return
        }
        if (st.videoWidth <= 0 || st.videoHeight <= 0) {
            statsText.text = "等待视频画面接入..."
            return
        }
        val enlarged = st.upscaledWidth > st.videoWidth && st.upscaledHeight > st.videoHeight
        val status = when {
            st.isResolutionBlocked -> "超过 4K · 直通原画"
            st.isPortraitBypassed -> "竖屏 · 超分暂停"
            st.isUhdUpscaled && st.isHdr10Output -> "HDR10 · 4K CNN (${st.activePasses} Pass)"
            st.isUhdUpscaled -> "4K CNN (${st.activePasses} Pass)"
            useUhdSettings && Anime4KConfig.state.mode != SuperResolutionMode.OFF -> "4K 超分不可用"
            st.isActive && !enlarged -> "${if (st.isHdr10Output) "HDR10 · " else ""}画质增强 (${st.activePasses} Pass)"
            st.isHdr10Output && st.isActive -> "HDR10 · 超分已生效 (${st.activePasses} Pass)"
            st.isHdr10Output -> "HDR10 · 直通"
            st.isActive -> "已生效 (${st.activePasses} Pass)"
            else -> "直通原画"
        }
        val summary = String.format(
            Locale.US,
            "源 %d×%d → %s %d×%d → 屏 %d×%d | %s | %.1fms | %.0f FPS",
            st.videoWidth, st.videoHeight,
            if (enlarged || st.isUhdUpscaled) "超分" else "处理",
            st.upscaledWidth, st.upscaledHeight,
            st.viewportWidth, st.viewportHeight,
            status, st.lastRenderMs, st.fps
        )
        if (statsText.text != summary) statsText.text = summary
    }

    private fun column() = LinearLayout(context).apply { orientation = VERTICAL }

    private fun settingsCard() = column().apply {
        setPadding(dp(10), dp(10), dp(10), dp(10))
        background = roundedRect(Color.argb(14, 255, 255, 255), dp(14).toFloat(),
            Color.argb(22, 255, 255, 255), dp(1))
    }

    private fun styleChip(chip: TextView, selected: Boolean, quiet: Boolean = false) {
        chip.isSelected = selected
        val accent = Color.rgb(255, 143, 182)
        val color = when {
            selected && quiet -> accent
            selected -> Color.rgb(43, 10, 25)
            else -> Color.argb(215, 255, 255, 255)
        }
        val fill = when {
            selected && quiet -> Color.argb(35, 255, 143, 182)
            selected -> accent
            quiet -> Color.TRANSPARENT
            else -> Color.argb(26, 255, 255, 255)
        }
        chip.setTextColor(color)
        chip.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        chip.background = RippleDrawable(
            ColorStateList.valueOf(Color.argb(32, 255, 255, 255)),
            roundedRect(fill, dp(11).toFloat()),
            roundedRect(Color.WHITE, dp(11).toFloat()),
        )
    }

    private fun roundedRect(color: Int, radius: Float, strokeColor: Int = 0, strokeWidth: Int = 0): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(color)
            if (strokeWidth > 0) setStroke(strokeWidth, strokeColor)
        }
    }

    private fun marginTop(dpVal: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(dpVal) }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
