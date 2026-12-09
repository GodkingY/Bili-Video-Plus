package com.bilivideo.plus.lsfg

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.AtomicFile
import android.util.Log
import com.bilivideo.plus.shader.ShaderAssetLoader
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

internal object LsfgResources {
    const val PLAYER_PACKAGE = "tv.danmaku.bili"
    val uri: Uri = Uri.parse("content://com.bilivideo.plus.lsfg/shaders")
    private const val ASSET = "lsfg/lsfg-resources-v1.bin"
    private const val TAG = "BiliAnime4K-LSFG"
    @Volatile private var host: Context? = null
    private val bundled by lazy {
        try {
            ShaderAssetLoader.loadAsset(ASSET)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun initializeHost(context: Context) {
        host = context
    }

    private fun cache(context: Context) = AtomicFile(File(context.noBackupFilesDir, "lsfg-resources-v1.bin"))

    @Synchronized
    fun openImported(context: Context): ParcelFileDescriptor =
        cache(context).openRead().use { ParcelFileDescriptor.dup(it.fd) }

    fun isImported(context: Context): Boolean = cache(context).baseFile.isFile

    fun hasBundledResources(context: Context): Boolean =
        context.assets.list("lsfg")?.contains("lsfg-resources-v1.bin") == true

    @Synchronized
    fun importDll(context: Context, document: Uri) {
        val dll = context.contentResolver.openInputStream(document)?.use(LsfgDll::readBounded)
            ?: throw IOException("系统文件选择器无法读取该文件")
        val resource = cache(context)
        val stream = resource.startWrite()
        try {
            LsfgDll.extract(dll, stream)
            resource.finishWrite(stream)
        } catch (error: Exception) {
            resource.failWrite(stream)
            throw error
        }
        grantPlayerAccess(context)
    }

    fun grantPlayerAccess(context: Context) {
        if (!isImported(context)) return
        try {
            context.grantUriPermission(PLAYER_PACKAGE, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (error: RuntimeException) {
            Log.w(TAG, "Could not make the resource provider visible to Bilibili", error)
        }
    }

    fun load(): ByteArray {
        bundled?.let { return it }
        val context = checkNotNull(host)
        try {
            val shaders = context.contentResolver.openInputStream(uri)?.use(LsfgDll::readBounded)
                ?: throw FileNotFoundException()
            Log.i(TAG, "Loaded ${shaders.size} bytes of imported LSFG shaders")
            return shaders
        } catch (error: IOException) {
            throw IllegalStateException("请在 Bili Video+ 首页导入 Lossless.dll，再重开哔哩哔哩", error)
        } catch (error: SecurityException) {
            throw IllegalStateException("请打开 Bili Video+ 首页，再重开哔哩哔哩", error)
        }
    }
}
