package com.bilivideo.plus.lsfg

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.util.AtomicFile
import android.util.Log
import com.bilivideo.plus.BiliClient
import com.bilivideo.plus.shader.ShaderAssetLoader
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

internal class LsfgResourceException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

internal object LsfgResources {
    val uri: Uri = Uri.parse("content://com.bilivideo.plus.lsfg/shaders")
    private const val ASSET = "lsfg/lsfg-resources-v1.bin"
    private const val TAG = "BiliAnime4K-LSFG"
    private const val READ = Intent.FLAG_GRANT_READ_URI_PERMISSION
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

    private fun playerUid(context: Context, client: BiliClient): Int? = try {
        context.packageManager.getPackageUid(client.packageName, 0)
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    fun requirePlayerCaller(context: Context) {
        val caller = Binder.getCallingUid()
        if (BiliClient.entries.none { playerUid(context, it) == caller }) {
            throw SecurityException("LSFG resources are restricted to the Bilibili player")
        }
    }

    private fun cache(context: Context) = AtomicFile(File(context.noBackupFilesDir, "lsfg-resources-v1.bin"))

    @Synchronized
    fun openImported(context: Context): ParcelFileDescriptor =
        cache(context).openRead().use { ParcelFileDescriptor.dup(it.fd) }

    fun isImported(context: Context): Boolean = cache(context).baseFile.length() > 0

    fun playerImportVersion(): Long = host?.let { cache(it).baseFile.lastModified() } ?: 0L

    fun hasBundledResources(context: Context): Boolean =
        context.assets.list("lsfg")?.contains("lsfg-resources-v1.bin") == true

    fun importDll(context: Context, document: Uri): List<BiliClient> {
        saveShaders(context, document)
        return grantPlayerAccess(context)
    }

    @Synchronized
    fun saveShaders(context: Context, document: Uri) {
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
        check(isImported(context)) { "LSFG 着色器未能写入存储" }
    }

    fun grantPlayerAccess(context: Context): List<BiliClient> {
        if (!isImported(context)) return emptyList()
        return BiliClient.entries.filter { grantPlayerAccess(context, it) }
    }

    private fun grantPlayerAccess(context: Context, client: BiliClient): Boolean {
        return try {
            val uid = playerUid(context, client) ?: return false
            // A private provider requires a URI grant, which also makes it visible to the player.
            context.grantUriPermission(client.packageName, uri, READ)
            (context.checkUriPermission(uri, -1, uid, READ) == PackageManager.PERMISSION_GRANTED)
                .also { granted ->
                    if (!granted) Log.w(TAG, "LSFG shader URI grant did not reach ${client.packageName}")
                }
        } catch (error: RuntimeException) {
            Log.w(TAG, "Could not grant LSFG shader access to ${client.packageName}", error)
            false
        }
    }

    fun load(): ByteArray {
        bundled?.let { return it }
        val context = checkNotNull(host)
        val importPrompt = "请在播放器的 Bili Video+ 补帧页导入 Lossless.dll"
        try {
            val file = if (isImported(context)) {
                openImported(context)
            } else {
                val provider = context.contentResolver.acquireUnstableContentProviderClient(uri)
                    ?: throw LsfgResourceException("播放器找不到模块着色器。$importPrompt")
                provider.use { it.openFile(uri, "r") }
                    ?: throw FileNotFoundException("Empty LSFG file descriptor")
            }
            val shaders = ParcelFileDescriptor.AutoCloseInputStream(file).use(LsfgDll::readBounded)
            if (shaders.isEmpty()) throw FileNotFoundException("Empty LSFG shader cache")
            Log.i(TAG, "Loaded ${shaders.size} bytes of imported LSFG shaders")
            return shaders
        } catch (error: FileNotFoundException) {
            throw LsfgResourceException("LSFG 着色器文件缺失。$importPrompt", error)
        } catch (error: SecurityException) {
            throw LsfgResourceException("播放器没有模块着色器的读取权限。$importPrompt", error)
        } catch (error: IOException) {
            throw LsfgResourceException("LSFG 着色器读取失败。$importPrompt", error)
        } catch (error: RemoteException) {
            throw LsfgResourceException("模块着色器服务暂时不可用。$importPrompt", error)
        }
    }
}
