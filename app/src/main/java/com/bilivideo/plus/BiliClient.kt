package com.bilivideo.plus

internal enum class BiliClient(val packageName: String, val label: String) {
    DOMESTIC("tv.danmaku.bili", "国内版"),
    INTERNATIONAL("com.bilibili.app.in", "国际版"),
    HD("tv.danmaku.bilibilihd", "HD 版"),
    PILI_PLUS("com.example.piliplus", "PiliPlus"),
}
