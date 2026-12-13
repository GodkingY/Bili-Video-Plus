package com.bilivideo.plus.config

import android.app.BroadcastOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Process
import android.util.Log
import com.bilivideo.plus.BiliClient

internal object PlaybackOverlaySettings {
    private const val FILE = "playback_overlay"
    private const val TAG = "BiliVideoPlus-Overlay"
    private const val READ = Intent.FLAG_GRANT_READ_URI_PERMISSION
    private val onUri = Uri.parse("content://com.bilivideo.plus.lsfg/overlay/on")
    private val offUri = Uri.parse("content://com.bilivideo.plus.lsfg/overlay/off")
    const val CHANGED = "com.bilivideo.plus.PLAYBACK_OVERLAY_CHANGED"
    const val ENABLED = "enabled"
    const val QUERY = "com.bilivideo.plus.QUERY_PLAYBACK_OVERLAY"
    const val ON = 1
    const val OFF = 2

    fun preferences(context: Context): SharedPreferences =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    // These two paths carry no files. Android tracks the grants independently of /shaders.
    // A missing pair means "unknown", which can happen after force-stop or reboot.
    fun publish(context: Context) {
        val enabled = preferences(context).getBoolean(ENABLED, false)
        val current = if (enabled) onUri else offUri
        val previous = if (enabled) offUri else onUri
        for (client in BiliClient.entries) {
            val name = client.packageName
            try {
                val uid = context.packageManager.getPackageUid(name, 0)
                if (hasGrant(context, current, uid) && !hasGrant(context, previous, uid)) continue
                context.grantUriPermission(name, current, READ)
                if (!hasGrant(context, current, uid)) {
                    Log.w(TAG, "Could not publish overlay=$enabled for $name")
                    continue
                }
                if (Build.VERSION.SDK_INT >= 26) {
                    context.revokeUriPermission(name, previous, READ)
                } else {
                    context.revokeUriPermission(previous, READ)
                }
                Log.i(TAG, "Published overlay=$enabled for $name")
                context.sendBroadcast(Intent(CHANGED).setPackage(name)
                    .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY))
            } catch (_: PackageManager.NameNotFoundException) {
                continue
            } catch (error: RuntimeException) {
                Log.w(TAG, "Could not sync overlay for $name", error)
            }
        }
    }

    private fun hasGrant(context: Context, uri: Uri, uid: Int): Boolean =
        context.checkUriPermission(uri, -1, uid, READ) == PackageManager.PERMISSION_GRANTED

    fun readMarker(context: Context): Boolean? = try {
        val on = hasGrant(context, onUri, Process.myUid())
        val off = hasGrant(context, offUri, Process.myUid())
        if (on == off) null else on
    } catch (error: RuntimeException) {
        Log.w(TAG, "Could not read overlay marker", error)
        null
    }

    // Only used when no unambiguous system marker is available.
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
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            PlaybackOverlaySettings.publish(context)
            return
        }
        if (intent.action != PlaybackOverlaySettings.QUERY || !isOrderedBroadcast) return
        if (Build.VERSION.SDK_INT >= 34 && BiliClient.entries.none { it.packageName == sentFromPackage }) return
        val enabled = PlaybackOverlaySettings.preferences(context)
            .getBoolean(PlaybackOverlaySettings.ENABLED, false)
        resultCode = if (enabled) PlaybackOverlaySettings.ON else PlaybackOverlaySettings.OFF
    }
}
