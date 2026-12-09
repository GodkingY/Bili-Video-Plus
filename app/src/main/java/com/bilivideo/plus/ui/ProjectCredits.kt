package com.bilivideo.plus.ui

internal data class ProjectCredit(val name: String, val contribution: String, val address: String)

internal val videoProjectCredits = listOf(
    ProjectCredit("Anime4K", "超分、CNN 细节重建和线条处理 · MIT",
        "https://github.com/bloc97/Anime4K"),
    ProjectCredit("xiaomiao-player", "Anime4K 模式组合和移动 GPU 着色器优化 · GPL-3.0",
        "https://github.com/azxcvn/xiaomiao-player"),
    ProjectCredit("smoothmotion-android", "SmoothMotion 实时 GPU 补帧引擎 · Apache-2.0",
        "https://github.com/Ivorisnoob/smoothmotion-android"),
    ProjectCredit("open-svpflow", "SmoothMotion 的帧合成、遮挡处理和转场检测 · Apache-2.0",
        "https://github.com/Z1xus/open-svpflow"),
    ProjectCredit("FongMi/mpv", "mpvRx 所用的 gpu-next 光流与帧合成代码 · LGPL-2.1-or-later",
        "https://github.com/FongMi/mpv"),
    ProjectCredit("lsfg-vk", "lsfg-vk-framegen 补帧后端的上游项目",
        "https://github.com/PancakeTAS/lsfg-vk"),
    ProjectCredit("lsfg-vk-android", "LSFG 3.1 和 3.1P 的 Android Vulkan 后端 · 所用后端为 MIT",
        "https://github.com/FrankBarretta/lsfg-vk-android"),
    ProjectCredit("LSFG-Android-Application", "参考着色器名称与 DLL 资源编号的对应表 · GPL-3.0",
        "https://github.com/FrankBarretta/LSFG-Android-Application"),
    ProjectCredit("volk", "LSFG 后端使用的 Vulkan 函数加载库 · MIT",
        "https://github.com/zeux/volk"),
)

internal val dependencyCredits = listOf(
    ProjectCredit("XposedBridge", "模块编译使用的 Xposed API",
        "https://github.com/rovo89/XposedBridge"),
    ProjectCredit("LSPosed", "模块运行框架 · GPL-3.0",
        "https://github.com/LSPosed/LSPosed"),
    ProjectCredit("ijkplayer", "模块接入的哔哩哔哩播放器接口的上游项目",
        "https://github.com/bilibili/ijkplayer"),
    ProjectCredit("Kotlin", "模块使用的编译器和标准库 · Apache-2.0",
        "https://github.com/JetBrains/kotlin"),
    ProjectCredit("JetBrains Java Annotations", "Kotlin 标准库的注解依赖 · Apache-2.0",
        "https://github.com/JetBrains/java-annotations"),
    ProjectCredit("LLVM", "Android NDK 的 C++ 标准库和运行时 · Apache-2.0 with LLVM Exceptions",
        "https://github.com/llvm/llvm-project"),
    ProjectCredit("Vulkan-Headers", "构建 LSFG 后端使用的 Vulkan 头文件",
        "https://github.com/KhronosGroup/Vulkan-Headers"),
    ProjectCredit("Gradle", "模块的构建工具 · Apache-2.0",
        "https://github.com/gradle/gradle"),
    ProjectCredit("Android Gradle Plugin", "Android 资源编译和 APK 打包",
        "https://android.googlesource.com/platform/tools/base/"),
    ProjectCredit("CMake", "构建 LSFG 后端的原生构建工具",
        "https://github.com/Kitware/CMake"),
)

internal val losslessScalingCredit = ProjectCredit(
    "Lossless Scaling · THS",
    "LSFG 的 FP16 和 FP32 Vulkan 着色器来自 Lossless.dll，为闭源资源。",
    "https://store.steampowered.com/app/993090/Lossless_Scaling/",
)
