package com.bilivideo.plus.ui

import android.app.Activity
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.bilivideo.plus.BiliClient
import com.bilivideo.plus.R
import com.bilivideo.plus.config.PlaybackOverlaySettings
import com.bilivideo.plus.lsfg.LsfgResources

class MainActivity : Activity() {
    private companion object {
        const val PICK_LSFG_DLL = 206
    }

    // Invoked through the LSPosed activation hook.
    private fun checkModuleActivated(): Boolean = false

    private enum class Appearance(val key: String, val label: String) {
        SYSTEM("system", "跟随系统"),
        WHITE("white", "纯白"),
        BLACK("black", "纯黑"),
    }

    private data class Palette(
        val page: Int,
        val text: Int,
        val secondary: Int,
        val card: Int,
        val border: Int,
        val chip: Int,
        val accent: Int,
        val accentText: Int,
        val success: Int,
        val attention: Int,
        val hero: IntArray,
        val cool: Int,
        val violet: Int,
    )

    private val appearancePrefs by lazy { getSharedPreferences("appearance", MODE_PRIVATE) }
    private lateinit var scroll: ScrollView
    private lateinit var palette: Palette
    private lateinit var lsfgStatus: TextView
    private lateinit var lsfgImportButton: Button
    private var importingLsfg = false
    private var authorizedClients = emptyList<BiliClient>()
    private var creditsDialog: Dialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showSettings(savedInstanceState?.getInt("scroll_y") ?: 0)
        if (savedInstanceState?.getBoolean("show_credits") == true) {
            scroll.post {
                if (!isFinishing && !isDestroyed) showProjectCredits()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("scroll_y", scroll.scrollY)
        outState.putBoolean("show_credits", creditsDialog?.isShowing == true)
    }

    override fun onResume() {
        super.onResume()
        authorizedClients = LsfgResources.grantPlayerAccess(this)
        refreshLsfgImport()
    }

    override fun onDestroy() {
        creditsDialog?.dismiss()
        super.onDestroy()
    }

    private fun showSettings(scrollY: Int) {
        val saved = appearancePrefs.getString("background", Appearance.SYSTEM.key)
        val appearance = Appearance.entries.firstOrNull { it.key == saved } ?: Appearance.SYSTEM
        val systemDark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
        val dark = appearance == Appearance.BLACK || (appearance == Appearance.SYSTEM && systemDark)
        palette = if (dark) Palette(
            Color.BLACK, 0xFFF6F2F5.toInt(), 0xFFB8B0B8.toInt(), 0xFF151316.toInt(),
            0xFF352F36.toInt(), 0xFF252127.toInt(), 0xFFFF8FB6.toInt(), 0xFF3D0922.toInt(),
            0xFF86DFB0.toInt(), 0xFFFFB9A8.toInt(),
            intArrayOf(0xFF1C1928.toInt(), 0xFF311827.toInt()),
            0xFF8DD9FC.toInt(), 0xFFD5B5FF.toInt(),
        ) else Palette(
            Color.WHITE, 0xFF211A22.toInt(), 0xFF625963.toInt(), 0xFFF9F6F8.toInt(),
            0xFFE6DDE4.toInt(), 0xFFF0E9EE.toInt(), 0xFFB42362.toInt(), Color.WHITE,
            0xFF176D44.toInt(), 0xFF9A3922.toInt(),
            intArrayOf(0xFFF6F0FF.toInt(), 0xFFFFE9F0.toInt()),
            0xFF186685.toInt(), 0xFF674291.toInt(),
        )
        scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(palette.page)
            if (Build.VERSION.SDK_INT >= 29) isForceDarkAllowed = false
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(20), dp(18), dp(28))
        }
        root.addView(playbackCard())
        root.addView(floatingEntryCard(), block(14))
        root.addView(lsfgImportCard(), block(14))
        root.addView(appearanceCard(appearance), block(14))
        root.addView(text("播放功能", 20f, palette.text, bold = true), block(22))
        root.addView(functionCard(
            "Anime4K 超分", palette.violet,
            "A / B / C 及增强模式，画质可选流畅、均衡或高清。按屏幕原生、2K 或 4K 设定目标，线条加深、细化和去模糊可独立开启。",
            "4K 片源可用 CNN 重建细节。渲染路径支持 Adreno FP16 优化与 3×3 纹理预取。",
        ), block(10))
        root.addView(functionCard(
            "运动补帧", palette.cool,
            "支持 SmoothMotion、mpvRx 和 LSFG。可指定目标帧率，也可按片源帧率设定固定倍率。",
            "可在首页或播放器内导入 Lossless.dll，使用 LSFG 3.1 和 3.1P。选中 LSFG 后，可调整光流精度、性能模式和帧调度。",
        ), block(10))
        root.addView(functionCard(
            "HDR10 与播放器", palette.accent,
            "设备支持时使用 10 位 BT.2020 PQ 输出。超分与补帧同时开启时，画面先超分再补帧。",
            "增强应用在原有视频层，保留弹幕与播放控件，画面按片源比例显示。",
        ), block(10))
        @Suppress("DEPRECATION")
        val version = packageManager.getPackageInfo(packageName, 0).versionName
        root.addView(text("v$version", 12f, palette.secondary).apply {
            gravity = Gravity.CENTER
        }, block(24))
        root.addView(button("参考项目与致谢", action = ::showProjectCredits), block(8))
        val author = "酷安@孤风浅飘"
        root.addView(text("", 14f, palette.secondary).apply {
            text = SpannableString("作者：$author").apply {
                val start = length - author.length
                setSpan(ForegroundColorSpan(palette.accent), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(StyleSpan(Typeface.BOLD), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            gravity = Gravity.CENTER
            minimumHeight = dp(48)
            isFocusable = true
            background = RippleDrawable(
                ColorStateList.valueOf(tinted(palette.accent)), null, rounded(Color.WHITE, 12),
            )
            setOnClickListener { openLink("http://www.coolapk.com/u/3988231", "com.coolapk.market") }
        }, block(8))
        val width = minOf(resources.displayMetrics.widthPixels, dp(620))
        scroll.addView(root, FrameLayout.LayoutParams(
            width, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL,
        ))
        setContentView(scroll)
        styleSystemBars(dark)
        val currentScroll = scroll
        currentScroll.post { currentScroll.scrollTo(0, scrollY) }
    }

    @Suppress("DEPRECATION")
    private fun styleSystemBars(dark: Boolean) {
        window.setBackgroundDrawableResource(if (dark) android.R.color.black else android.R.color.white)
        window.statusBarColor = palette.page
        window.navigationBarColor = if (dark || Build.VERSION.SDK_INT >= 26) palette.page else Color.BLACK
        if (Build.VERSION.SDK_INT >= 29) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        if (Build.VERSION.SDK_INT >= 30) {
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (dark) 0 else mask, mask)
        } else {
            val navigation = if (Build.VERSION.SDK_INT >= 26) View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0
            window.decorView.systemUiVisibility = if (dark) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or navigation
        }
    }

    private fun playbackCard(): View = card().apply {
        setPadding(dp(18), dp(19), dp(18), dp(17))
        background = GradientDrawable(GradientDrawable.Orientation.TL_BR, palette.hero).apply {
            cornerRadius = dp(26).toFloat()
            setStroke(dp(1), palette.border)
        }
        addView(horizontal().apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(ImageView(context).apply {
                setImageResource(R.mipmap.ic_launcher)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(54), dp(54)))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(text(getString(R.string.app_name), 29f, palette.text, bold = true).apply {
                    letterSpacing = -0.035f
                })
                addView(paragraph(getString(R.string.app_subtitle), 12f))
            }, cell(12))
        })
        val activated = checkModuleActivated()
        val statusColor = if (activated) palette.success else palette.attention
        val message = if (activated) "LSPosed 模块已激活" else "LSPosed 模块未激活"
        addView(horizontal().apply {
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(tinted(statusColor), 14)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            addView(View(context).apply { background = rounded(statusColor, 8) },
                LinearLayout.LayoutParams(dp(7), dp(7)))
            addView(text(message, 13f, statusColor, bold = true), cell(9))
        }, block(16))
        if (!activated) {
            addView(paragraph(
                "在 LSPosed 启用「${getString(R.string.app_name)}」，勾选下方要使用的客户端，然后强行停止并重开对应客户端。",
            ), block(8))
        }
        BiliClient.entries.chunked(2).forEachIndexed { row, clients ->
            addView(horizontal().apply {
                clients.forEachIndexed { index, client ->
                    val launchButton = button(client.label, emphasized = true) { launchBilibili(client) }
                    launchButton.contentDescription = "打开${client.label}"
                    addView(launchButton, cell(if (index == 0) 0 else 8))
                }
            }, block(if (row == 0) 14 else 8))
        }
        addView(paragraph(
            "横屏播放时，打开「清晰度 → ${getString(R.string.app_name)}」，在「超分」和「补帧」两页分别设置。",
            12f,
        ), block(10))
    }

    private fun functionCard(title: String, color: Int, detail: String, note: String): View = card().apply {
        addView(horizontal().apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(View(context).apply { background = rounded(color, 2) },
                LinearLayout.LayoutParams(dp(3), dp(16)))
            addView(text(title, 16f, palette.text, bold = true), cell(9))
        })
        addView(paragraph(detail), block(8))
        addView(paragraph(note, 12f).apply {
            background = rounded(tinted(color), 10)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }, block(9))
    }

    private fun floatingEntryCard(): View = card().apply {
        val prefs = PlaybackOverlaySettings.writablePreferences(context)
        addView(Switch(context).apply {
            text = "播放时显示悬浮入口"
            setTextColor(palette.text)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            minHeight = dp(48)
            switchPadding = dp(12)
            isEnabled = prefs != null
            isChecked = prefs?.getBoolean(PlaybackOverlaySettings.ENABLED, false) == true
            setOnCheckedChangeListener { _, enabled ->
                prefs?.edit()?.putBoolean(PlaybackOverlaySettings.ENABLED, enabled)?.apply()
            }
        }, block(0))
        val description = if (prefs != null) {
            "播放时显示可拖动的 Bili+ 按钮，闲置时自动淡化。点按打开超分与补帧。"
        } else {
            "在 LSPosed 启用模块后，重新打开 Bili Video+ 即可设置。"
        }
        addView(paragraph(description, 12f), block(2))
    }

    private fun lsfgImportCard(): View = card().apply {
        addView(text("LSFG 着色器", 17f, palette.text, bold = true))
        lsfgStatus = paragraph("")
        addView(lsfgStatus, block(5))
        lsfgImportButton = button("导入 Lossless.dll", action = ::pickLsfgDll)
        addView(lsfgImportButton, block(8))
        refreshLsfgImport()
    }

    private fun refreshLsfgImport() {
        val imported = LsfgResources.isImported(this)
        lsfgStatus.text = when {
            importingLsfg -> "正在读取着色器…"
            imported && authorizedClients.isNotEmpty() -> {
                val labels = authorizedClients.joinToString("、") { it.label }
                "已授予${labels}读取权限。若仍提示缺少着色器，请在对应播放器的「补帧 → LSFG」中导入。"
            }
            imported -> "已保存着色器。打开对应客户端可重试授权，也可在播放器的「补帧 → LSFG」中导入。"
            LsfgResources.hasBundledResources(this) -> "已内置 LSFG 着色器。"
            else -> "请选择自己持有的兼容 Lossless.dll，在手机上启用 LSFG。"
        }
        lsfgImportButton.text = when {
            importingLsfg -> "正在导入…"
            imported -> "重新导入 Lossless.dll"
            else -> "导入 Lossless.dll"
        }
        lsfgImportButton.isEnabled = !importingLsfg
    }

    @Suppress("DEPRECATION")
    private fun pickLsfgDll() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivityForResult(intent, PICK_LSFG_DLL)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "未找到系统文件选择器", Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("Activity result callback for the system file picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK_LSFG_DLL || resultCode != RESULT_OK) return
        val document = data?.data ?: return
        importingLsfg = true
        refreshLsfgImport()
        val app = applicationContext
        Thread({
            val result = runCatching { LsfgResources.importDll(app, document) }
            result.exceptionOrNull()?.let { Log.w("BiliVideoPlus", "Could not import the LSFG DLL", it) }
            runOnUiThread {
                importingLsfg = false
                result.onSuccess { authorizedClients = it }
                if (!isDestroyed) refreshLsfgImport()
                val message = when {
                    result.isFailure -> "导入失败。请选择包含 Vulkan 着色器的兼容 Lossless.dll。"
                    authorizedClients.isEmpty() -> "着色器已保存。请从首页打开客户端以重新授权。"
                    else -> "着色器已导入，已授权${authorizedClients.joinToString("、") { it.label }}"
                }
                Toast.makeText(app, message, Toast.LENGTH_LONG).show()
            }
        }, "BiliVideoPlus-LSFG-Import").start()
    }

    private fun appearanceCard(appearance: Appearance): View = card().apply {
        addView(text("模块背景", 17f, palette.text, bold = true))
        addView(horizontal().apply {
            background = rounded(palette.page, 14, palette.border)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            Appearance.entries.forEachIndexed { index, option ->
                val chip = button(option.label, appearance == option) {
                    if (option != appearance) {
                        appearancePrefs.edit().putString("background", option.key).apply()
                        showSettings(scroll.scrollY)
                    }
                }
                addView(chip, cell(if (index == 0) 0 else 6))
            }
        }, block(10))
        addView(paragraph("跟随系统会随 Android 深色模式自动切换。", 12f), block(7))
    }

    private fun showProjectCredits() {
        if (creditsDialog?.isShowing == true) return
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(palette.page, 20, palette.border)
            clipToOutline = true
        }
        content.addView(horizontal().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(12), dp(8))
            addView(text("参考项目与致谢", 19f, palette.text, bold = true), cell(0))
            addView(button("关闭", action = dialog::dismiss),
                LinearLayout.LayoutParams(dp(64), LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { marginStart = dp(8) })
        }, block(0))

        val projects = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), dp(16))
            addView(card().apply {
                addView(paragraph("感谢以下项目的作者、维护者和贡献者。你们公开的源码和技术资料让 Bili Video+ 的超分、补帧与播放器集成得以实现。"))
            }, block(0))
            addView(text("超分与补帧", 16f, palette.text, bold = true), block(18))
            videoProjectCredits.forEach { addView(projectCard(it), block(8)) }
            addView(text("运行与构建", 16f, palette.text, bold = true), block(18))
            dependencyCredits.forEach { addView(projectCard(it), block(8)) }
            addView(text("着色器来源", 16f, palette.text, bold = true), block(18))
            addView(projectCard(losslessScalingCredit), block(8))
        }
        content.addView(ScrollView(this).apply {
            addView(projects, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            ))
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        dialog.setContentView(content)
        dialog.setOnDismissListener { creditsDialog = null }
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
        val bounds = window.decorView
        dialog.window?.apply {
            decorView.setPadding(0, 0, 0, 0)
            setLayout(minOf(bounds.width - dp(24), dp(580)), minOf(bounds.height - dp(36), dp(720)))
        }
        creditsDialog = dialog
    }

    private fun projectCard(project: ProjectCredit): View = card().apply {
        addView(text(project.name, 15f, palette.text, bold = true))
        addView(paragraph(project.contribution), block(4))
        addView(button(project.address.removePrefix("https://").trimEnd('/')) {
            openLink(project.address)
        }.apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setTextColor(palette.accent)
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }, block(8))
    }

    private fun openLink(address: String, preferredPackage: String? = null) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(address))
        if (preferredPackage != null) {
            try {
                startActivity(Intent(intent).setPackage(preferredPackage))
                return
            } catch (_: ActivityNotFoundException) {
                // Let Android open the web URL when the client is unavailable.
            }
        }
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "未找到可打开链接的浏览器", Toast.LENGTH_SHORT).show()
        }
    }

    private fun launchBilibili(client: BiliClient) {
        val intent = packageManager.getLaunchIntentForPackage(client.packageName)
        if (intent != null) {
            try {
                authorizedClients = LsfgResources.grantPlayerAccess(this)
                refreshLsfgImport()
                startActivity(intent)
                return
            } catch (_: ActivityNotFoundException) {
                // The client can be disabled or removed between the query and launch.
            }
        }
        Toast.makeText(this, "未安装该版本", Toast.LENGTH_SHORT).show()
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = rounded(palette.card, 16, palette.border)
    }

    private fun horizontal() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

    private fun text(label: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = label
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun paragraph(label: String, size: Float = 13f) = text(label, size, palette.secondary).apply {
        setLineSpacing(dp(3).toFloat(), 1f)
    }

    private fun tinted(color: Int): Int {
        fun mix(base: Int, accent: Int) = (base * 7 + accent) / 8
        return Color.rgb(
            mix(Color.red(palette.card), Color.red(color)),
            mix(Color.green(palette.card), Color.green(color)),
            mix(Color.blue(palette.card), Color.blue(color)),
        )
    }

    private fun button(label: String, selected: Boolean = false, emphasized: Boolean = false, action: () -> Unit) =
        Button(this).apply {
            text = label
            textSize = if (emphasized) 15f else 13f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(if (emphasized) 52 else 48)
            minimumHeight = minHeight
            setPadding(dp(4), dp(6), dp(4), dp(6))
            setOnClickListener { action() }
            styleButton(this, selected, emphasized)
        }

    private fun styleButton(button: Button, selected: Boolean, emphasized: Boolean = false) {
        val accent = selected || emphasized
        button.isSelected = selected
        button.setTextColor(if (accent) palette.accentText else palette.text)
        button.typeface = if (accent) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        val fill = if (accent) palette.accent else palette.chip
        val surface = if (emphasized) {
            val end = if (palette.page == Color.BLACK) 0xFFF27BB1.toInt() else 0xFF8F205B.toInt()
            GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(fill, end)).apply {
                cornerRadius = dp(14).toFloat()
            }
        } else rounded(fill, 10)
        button.backgroundTintList = null
        button.stateListAnimator = null
        button.background = RippleDrawable(
            ColorStateList.valueOf(if (accent) 0x24FFFFFF else 0x24808080),
            surface, null,
        )
    }

    private fun rounded(fill: Int, radius: Int, border: Int? = null) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        if (border != null) setStroke(dp(1), border)
    }

    private fun cell(gap: Int) = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
        marginStart = dp(gap)
    }

    private fun block(gap: Int) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = dp(gap) }

    private fun dp(value: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics,
    ).toInt()
}
