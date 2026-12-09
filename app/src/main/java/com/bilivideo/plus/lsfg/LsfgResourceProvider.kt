package com.bilivideo.plus.lsfg

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.FileNotFoundException

class LsfgResourceProvider : ContentProvider() {
    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (callingPackage != LsfgResources.PLAYER_PACKAGE) {
            throw SecurityException("LSFG resources are restricted to the Bilibili player")
        }
        if (uri != LsfgResources.uri || mode != "r") throw FileNotFoundException()
        return LsfgResources.openImported(checkNotNull(context))
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?,
                        selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?,
                        selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
}
