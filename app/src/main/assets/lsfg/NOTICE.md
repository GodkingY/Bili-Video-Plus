# LSFG 第三方源码与资源

- `vendor/framegen` 来自 FrankBarretta/lsfg-vk-android 的 `b55b1820c81294b62c787384462eaef9bb6d6e7d`，基于 PancakeTAS 的 lsfg-vk。MIT 许可见该目录的 `LICENSE.md`。封装使用 Android 端的 AHardwareBuffer 接口。
- `vendor/volk` 来自 zeux/volk 的 `be3dbd49bf77052665e96b6c7484af855e7e5f67`，MIT 许可见该目录的 `LICENSE.md`。
- LSFG 着色器来自 THS / Lossless Scaling。开发工具 `tools/LsfgDll.kt` 生成 FP16 和 FP32 SPIR-V 资源包。使用有权使用的资源构建时，将资源包放到 `app/src/main/assets/lsfg/lsfg-resources-v1.bin`，Android 端从 APK 读取这些着色器。
- LSFG 的着色器名称与资源索引参照 `FrankBarretta/LSFG-Android-Application` 提交 `b84754199823615d32d65fe33ea59481dca88dcf` 的资源表。模块实现自己的 PE 资源读取、着色器绑定适配和播放器桥接。
