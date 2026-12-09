package com.bilivideo.plus.config

import android.content.Context
import android.content.SharedPreferences

internal object PlaybackOverlaySettings {
    const val FILE = "playback_overlay"
    const val ENABLED = "enabled"

    @Suppress("DEPRECATION")
    fun writablePreferences(context: Context): SharedPreferences? = try {
        // LSPosed exposes only this preference file to the hooked app.
        context.getSharedPreferences(FILE, Context.MODE_WORLD_READABLE)
    } catch (_: SecurityException) {
        null
    }
}
