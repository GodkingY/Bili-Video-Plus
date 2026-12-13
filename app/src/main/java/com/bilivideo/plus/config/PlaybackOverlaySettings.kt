package com.bilivideo.plus.config

import android.app.BroadcastOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import com.bilivideo.plus.BiliClient

internal object PlaybackOverlaySettings {
    private const val FILE = "playback_overlay"
    const val ENABLED = "enabled"
    const val QUERY = "com.bilivideo.plus.QUERY_PLAYBACK_OVERLAY"
    const val ON = 1
    const val OFF = 2

    fun preferences(context: Context): SharedPreferences =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    // Address the module explicitly. The player has its own Context and package visibility.
    fun query(context: Context, modulePackage: String, onResult: (Boolean) -> Unit) {
        val intent = Intent(QUERY).setClassName(modulePackage, OverlaySettingsReceiver::class.java.name)
        val result = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (resultCode) {
                    ON -> onResult(true)
                    OFF -> onResult(false)
                    else -> Log.w("BiliVideoPlus-Overlay", "No response from overlay settings")
                }
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
                context.sendOrderedBroadcast(intent, null, options, result, null, 0, null, null)
            } else {
                context.sendOrderedBroadcast(intent, null, result, null, 0, null, null)
            }
        } catch (error: RuntimeException) {
            Log.w("BiliVideoPlus-Overlay", "Could not query overlay settings", error)
        }
    }
}

/** Read-only reply. Older Android versions do not provide the sender identity. */
class OverlaySettingsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != PlaybackOverlaySettings.QUERY || !isOrderedBroadcast) return
        if (Build.VERSION.SDK_INT >= 34 && BiliClient.entries.none { it.packageName == sentFromPackage }) return
        val enabled = PlaybackOverlaySettings.preferences(context)
            .getBoolean(PlaybackOverlaySettings.ENABLED, false)
        resultCode = if (enabled) PlaybackOverlaySettings.ON else PlaybackOverlaySettings.OFF
    }
}
