<img src="docs/logo.png" alt="Bili Video+ 应用图标" width="96" height="96">

# Bili Video+

Bili Video+ 是一款 Android LSPosed 模块，为哔哩哔哩国内版、国际版、HD 版和 PiliPlus 提供 GPU 实时超分和运动补帧。横屏播放时打开「清晰度 → Bili Video+」即可设置，也可以在模块首页开启悬浮入口。

[下载 1.2.0 APK](https://github.com/GodkingY/Bili-Video-Plus/releases/download/v1.2.0/Bili-Video-Plus-1.2.0.apk) · [版本说明与源码](https://github.com/GodkingY/Bili-Video-Plus/releases/tag/v1.2.0) · 作者：[酷安@孤风浅飘](http://www.coolapk.com/u/3988231)

## 功能亮点

- **Anime4K 超分**。提供 A、B、C 及其增强模式，支持线条加深、细化和去模糊。4K 片源也可以用专用 CNN 重建细节。
- **可调运动补帧**。支持 mpvRx、SmoothMotion 和 LSFG，可选 24–165 FPS 目标帧率或 2×–8× 固定倍率。实际呈现帧率取决于片源、设备性能和屏幕刷新率。
- **超分与补帧联动**。两项可以独立开启，同时使用时先超分，再用增强后的画面生成中间帧。
- **HDR10 播放**。官方客户端在兼容设备上可保留 10 位 BT.2020 PQ 输出。PiliPlus 使用 8 位 RGB 视频纹理。
- **悬浮入口**。在模块首页开启后，播放画面上会出现可拖动的 Bili+ 按钮。闲置 3 秒后自动淡化，点按可打开超分与补帧面板。
- **启用方式可控**。首次使用时超分、补帧、记忆和仅横屏均为关闭，按需要在播放器里开启。

安装后可直接使用 Anime4K、SmoothMotion 和 mpvRx。需要使用 LSFG 时，在模块首页或播放器内导入自己持有的兼容 `Lossless.dll`。

| 项目 | 规格 |
| --- | --- |
| 当前源码版本 | `1.2.0`，`versionCode` 为 `3` |
| 模块包名 | `com.bilivideo.plus` |
| 哔哩哔哩国内版作用域 | `tv.danmaku.bili` |
| 哔哩哔哩国际版作用域 | `com.bilibili.app.in` |
| 哔哩哔哩 HD 版作用域 | `tv.danmaku.bilibilihd` |
| [PiliPlus](https://github.com/bggRGjQaUbCoE/PiliPlus/releases) 作用域 | `com.example.piliplus` |
| 平台 | Android 7.0（API 24）或以上，ARM64 |
| GPU | Anime4K 使用 OpenGL ES 3.0，SmoothMotion 和 mpvRx 补帧使用 OpenGL ES 3.2 |
| LSFG | Android 10（API 29）或以上，需兼容 Vulkan 与 EGL / AHardwareBuffer 互操作 |
| HDR10 增强 | Android 13（API 33）或以上，需支持 10 位 BT.2020 PQ EGL 输出 |

## 安装与使用

1. 在已配置 LSPosed 的设备上安装 Bili Video+ 1.2.0。适配目标包括国内版、国际版 `6.10.0`、HD 版 `2.5.0` 和 PiliPlus `2.2.1-217fb54f5`。
2. 在 LSPosed 中启用包名为 `com.bilivideo.plus` 的模块，按上表勾选要使用的客户端，可同时勾选多个版本。升级后请检查新增客户端的作用域。如果设备上有另一个包名的开发版，请在 LSPosed 里关闭它对同一个客户端的作用域，避免两套 Hook 同时接管视频。
3. 强行停止对应客户端并重新打开。横屏全屏时可从「清晰度 → Bili Video+」进入设置。也可以在模块首页开启「播放时显示悬浮入口」，在视频上点 Bili+ 进入。
4. 使用面板顶部的「超分」和「补帧」标签切换。首次使用时，超分、补帧、「记忆超分与补帧」和「仅横屏启用超分与补帧」均为关闭。可在对应页手动启用所需功能。

模块首页显示 LSPosed 激活状态，固定提供「国内版」「国际版」「HD 版」「PiliPlus」四个启动按钮。点击已安装的版本可直接打开对应客户端，点击未安装的版本会提示「未安装该版本」。各客户端分别保存超分和补帧偏好，共用模块首页的悬浮入口开关。「模块背景」可选跟随系统、纯白或纯黑，初始为跟随系统。首页底部的「参考项目与致谢」可查看项目贡献、许可证和源码链接。

悬浮入口默认关闭。按钮绘制在哔哩哔哩的播放窗口内，退出视频后自动隐藏，无需申请「显示在其他应用上层」权限。

### 1.2.0 兼容性更新（2026 年 12 月 13 日）

修复了 LSPosed 2.2.2（7954）在模块列表中显示的黄色「已废弃且即将移除的功能」提示。悬浮入口开关改由模块私有存储保存，客户端进入前台时通过显式广播查询开关状态。蓝色 `legacy` 标签表示模块沿用兼容旧版框架的 Xposed 入口。

如果此前已安装 1.2.0，请重新下载本页的 APK 并覆盖安装。版本号仍为 `1.2.0`（`versionCode 3`）。需要悬浮按钮的用户请先打开模块首页，确认「播放时显示悬浮入口」已开启，再强行停止并重新打开所用客户端。

### PiliPlus

在横屏播放器中点当前分辨率，Bili Video+ 入口随清晰度列表显示。模块通过 Flutter 的菜单布局信息定位入口，无需手动开启系统无障碍服务。若其他构建使用不同的菜单布局，可使用模块首页的悬浮入口。

PiliPlus 使用 media_kit 和 mpv。模块处理 mpv 输出的视频纹理，再交给 Flutter 合成弹幕和控件。此路径使用 8 位 RGB 输出，原生 10 位 PQ 增强仅适用于下文所述的官方播放器路径。面板中的提交帧率统计到视频纹理为止，屏幕呈现还受 Flutter 合成和屏幕刷新率影响。

## 超分

| 设置 | 行为 |
| --- | --- |
| 超分模式 | 关闭、A、B、C、A+、B+、C+。A 偏重恢复模糊画面，B 使用软恢复模型，C 结合去噪与放大。增强模式增加后续恢复或放大阶段。 |
| 超分质量 | 流畅 S、均衡 M、高清 L，决定着色器链选用的模型档位。 |
| 超分目标分辨率 | 屏幕原生、2K（2560×1440）或 4K（3840×2160）。普通片源按比例选择处理尺寸，最终画面适配播放器的实际显示区域。 |
| 线条处理 | 可独立开启线条加深、线条细化和去模糊。 |

UHD 或 DCI 4K 片源走专用 CNN 细节重建路径。根据画质档位选择 CNN 模型，先对适配后的输入重建细节，再按正确宽高比采样到显示区。Anime4K 处理上限为片源长边 4096、短边 2160 像素。超出上限时，兼容的片源仍可单独补帧。

播放器状态中的「源」是解码分辨率，「超分」是着色器链处理尺寸，「屏」是视频在播放器中的实际显示区域。片源分辨率、渲染中间尺寸和屏幕尺寸可以各不相同。

超分和补帧共用实际画面区域。播放器调整竖屏详情页和全屏的布局时，模块会重新识别画面位置，避免从黑边取样或裁掉边缘。

## 补帧

| 算法 | 计算路径与格式 |
| --- | --- |
| mpvRx | 默认算法。把 FongMi/mpv `gpu-next` 的运动估计与帧合成改编为 GLES 3.2 着色器，含全局平移估计、双向匹配、重建、转场判定和中间帧合成。用于 SDR，HDR10 下自动使用 SmoothMotion 并沿用所选输出设置。 |
| SmoothMotion | GPU 上以亮度金字塔进行双向匹配，结合遮挡、置信度和转场处理合成中间帧。支持 SDR 和符合输出条件的 HDR10。 |
| LSFG | 使用 LSFG 3.1 或 3.1P 以及 Android Vulkan 后端。在共享 EGL 上下文的独立线程预生成中间帧。请先在模块首页导入兼容的 `Lossless.dll`。 |

- **按目标帧率**可选 48、60、90、120、144、165 FPS，也可在播放器里输入 24–165 的整数。选择「关闭」可停止补帧。源帧率达到目标时，模块按原帧率播放。
- **固定倍率**可选 2×–8×，输出目标由当前测得的源帧率乘以倍率得到。例如 24 FPS 选 2× 的目标约为 48 FPS。三种算法分别保存输出方式。选固定倍率时，上方目标帧率选项会变灰。
- **实际帧率**受片源、屏幕刷新率、GPU 性能和系统合成影响。面板的「目标」是设定值，「源」是估计的片源帧率，「提交」统计模块送往视频 Surface 的帧，「补帧」统计提交帧里由模块生成的中间帧。
- **高分辨率片源**由哔哩哔哩负责解码。模块可按适配后的显示区域合成 4K 及以上片源的中间帧，具体取决于算法和设备。

### 导入 LSFG 着色器

1. 把自己持有的 `Lossless.dll` 复制到手机。
2. 打开 Bili Video+ 首页，点「导入 Lossless.dll」，在系统文件选择器中选中它。
3. 从模块首页打开需要的客户端，再到视频里的 Bili Video+「补帧」页选择 LSFG。首页会分别向已安装的国内版、国际版、HD 版和 PiliPlus 授予读取权限。
4. 在播放器的「补帧」页选择 LSFG 后，可点击算法下方的「首页导入不生效时在此导入dll」按钮，通过系统文件选择器选取同一份 `Lossless.dll`。播放器内导入的着色器保存在当前客户端的私有目录。每个无法读取首页资源的客户端都需要单独导入一次。

导入需要包含 LSFG 3.1 和 3.1P Vulkan 着色器的兼容文件。模块在手机上提取着色器并保存到私有目录。导入失败时可检查 DLL 版本，或继续使用 SmoothMotion 和 mpvRx。

### LSFG 参数

在「补帧」页选中 LSFG 后会展开下列设置。

| 参数 | 行为 |
| --- | --- |
| 光流精度 | 25%–100%，初始 50%。调整运动分析相对于补帧输入的尺寸比例。 |
| 性能模式 | 开启使用 LSFG 3.1P，关闭使用 LSFG 3.1。 |
| 半精度计算 | 在 FP16 与 FP32 着色器之间切换。 |
| HDR10 使用 LSFG | 控制 HDR10 上是否运行 LSFG。 |
| 转场保护与转场变化阈值 | 转场时保留原画，阈值可调范围为 10%–100%。 |
| 源帧队列深度 | 3–8 帧，控制暂存的源帧数量。 |
| 帧调度预设 | 低延迟、均衡、稳帧。 |
| 按目标时刻送显、送显提前余量 | 控制 EGL 呈现时间戳和 1–5 ms 的送显提前量。 |
| 平滑帧间时间抖动 | 平滑片源帧间隔估计。 |
| 旁路（原帧率对比） | 以原帧率输出，便于对比。 |

## HDR10 与播放偏好

- 支持增强的 HDR10 视频通过 BT.2020 PQ 输入检查，以 `RGB10_A2` 纹理缓存并通过 10 位 EGL 窗口输出。HDR 处理不可用时交由哔哩哔哩原生路径播放，其他 HDR 格式也走原生路径。
- 普通 SDR 的 EGL 输出每个 RGB 通道为 8 位，着色器的中间纹理可使用更高精度。增强发生在播放时，视频文件和码流保持原样。
- 10 位缓冲和 BT.2020 PQ 描述的是输出格式。超分、线条滤镜和重采样会改变邻近像素。模块当前未转发 HDR10 静态元数据，亮度和色调还会受到系统显示映射的影响。
- 「记忆超分与补帧」控制是否沿用播放器模式、画质和补帧选择。关闭记忆时，进入播放会话时按关闭状态开始。帧率和倍率都在播放器的「补帧」页配置。
- 「仅横屏启用超分与补帧」开启后，竖屏暂停两项处理，切回横屏恢复。切换片源、播放格式、模式或画布尺寸，以及暂停、拖动进度时，渲染管线会按事件重建或清理帧队列。

## 源码结构

| 路径 | 职责 |
| --- | --- |
| `app/src/main/assets/xposed_init` 与 `java/com/bilivideo/plus/MainHook.kt` | 声明 LSPosed 入口，从框架获取模块 APK 路径，在哔哩哔哩主进程和播放器进程注册 Hook。 |
| `app/src/main/java/com/bilivideo/plus/hook/` | `QualityMenuHook.kt` 和 `ComposeQualityMenuHook.kt` 接入传统 View 列表与 Compose 清晰度菜单。`BilibiliPlayerHook.kt` 跟踪 IjkMediaPlayer 输出 Surface、视频尺寸与播放格式。`PiliPlusMenu.kt` 定位 Flutter 菜单，`PiliPlusPlayer.kt` 接入 media_kit 视频纹理。`PlayerLsfgImport.kt` 处理播放器内的文件选择。 |
| `app/src/main/java/com/bilivideo/plus/config/` | 定义超分着色器链、帧率、倍率与 LSFG 参数。播放器偏好保存在哔哩哔哩自身的数据目录，进程间通过包内广播同步。 |
| `app/src/main/java/com/bilivideo/plus/shader/` | 从模块 APK 读取 GLSL，解析 mpv 用户着色器和各 Pass 的输入、输出与运行条件。 |
| `app/src/main/java/com/bilivideo/plus/gl/` | `Anime4KSurfaceProxy.kt` 接收解码帧与管理 EGL 窗口。`Anime4KGlEngine.kt` 执行超分着色器并按画布采样。`FrameInterpolator.kt` 缓存相邻源帧，按目标时间线准备并呈现画面。`MpvRxMotionEngine.kt`、`LsfgMotionEngine.kt` 与 `LsfgWorker.kt` 实现各自的处理和调度。 |
| `app/src/main/java/io/github/ivorisnoob/smoothmotion/` | SmoothMotion 的 GLES 计算和运动合成引擎。 |
| `app/src/main/java/com/bilivideo/plus/lsfg/` 与 `app/src/main/cpp/` | Kotlin 加载资源与 JNI 库，C++ 桥接 Vulkan、AHardwareBuffer 和 EGL 纹理。`vendor/` 含 LSFG 开源后端与 volk。 |
| `app/src/main/java/com/bilivideo/plus/ui/` | 模块首页、主题设置、致谢、播放器超分与补帧面板，以及 LSFG 参数控件。 |
| `app/src/main/assets/` | Anime4K 和 mpvRx 着色器，以及第三方许可与声明。 |
| `app/src/main/java/com/bilivideo/plus/lsfg/LsfgDll.kt` | 读取 DLL 中的 PE 资源并提取 Vulkan 着色器。 |

### 视频处理流程

```text
官方客户端 IjkMediaPlayer 或 PiliPlus 的 mpv 输出视频
  → 模块的 SurfaceTexture
  → EGL / OpenGL ES 读取源帧
  → Anime4K 超分（按当前设置，可选）
  → 在视频显示区域生成中间帧（按当前设置，可选）
  → 官方客户端交给视频 Surface，PiliPlus 交给 Flutter 视频纹理
  → 由系统或 Flutter 合成视频、弹幕与播放器界面
```

SDR 和支持的 HDR10 选择各自的输出配置。启用补帧时，渲染端保留相邻帧及时间戳，按目标时间轴提交原帧或中间帧。LSFG 将 GPU 计算安排在共享 EGL 上下文的后台线程，送显线程读取已完成的结果。过了呈现时刻的帧不会连串补交。

## 从源码构建

- JDK 17 和 Gradle 8.7。Android Gradle Plugin 为 8.5.2，Kotlin 为 1.9.24。
- 安装 Android SDK Platform 34、Build-Tools 34.0.0、NDK `27.0.12077973` 和 CMake `3.22.1`。
- 项目按 `compileOnly` 引用 Xposed API 82。首次构建需访问 Google Maven、Maven Central、Gradle Plugin Portal 和 Xposed API 仓库。Gradle 代理可在开发机自己的 Gradle 用户配置中设置。

进入解压后的项目根目录。在 Windows PowerShell 中，把下面两条路径换成自己的安装位置。Gradle 已加入 `PATH` 时可直接运行最后一行。

```powershell
$env:JAVA_HOME = 'D:\tools\jdk-17'
$env:ANDROID_HOME = 'D:\Android\Sdk'
gradle :app:assembleDebug
```

调试 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。已有完整依赖缓存时可在命令后加 `--offline`。运行 `gradle :app:assembleRelease` 可生成 release APK，安装或分发前须使用自己的发布证书签名。以后同包名覆盖升级须使用相同签名并提高 `versionCode`。

LSFG 着色器可在安装后从模块首页导入。资源格式与来源见 [LSFG 资源声明](app/src/main/assets/lsfg/NOTICE.md)。

## 许可证与致谢

项目以 [GNU GPL v3](LICENSE) 发布。第三方源码和资源的许可见各自目录。

感谢 Anime4K、小喵播放器、smoothmotion-android、open-svpflow、FongMi/mpv、lsfg-vk、lsfg-vk-android、LSFG-Android-Application、volk 的作者与贡献者。完整项目地址可从模块首页底部的「参考项目与致谢」打开。源码中 `ProjectCredits.kt` 也维护这份清单。

依赖的源码、着色器和声明随各自目录提供。采用 GPL-3.0 许可的 xiaomiao-player 是 Anime4K 模式组合和着色器优化的上游。LSFG 资源包中的 SPIR-V 着色器来自 THS / Lossless Scaling，属于闭源资源，开源 Vulkan 后端的许可不涵盖这些着色器。
