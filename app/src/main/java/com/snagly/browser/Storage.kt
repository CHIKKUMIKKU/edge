package com.snagly.browser

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File

object Storage {
    /** Copies a finished file into Movies/Snagly and returns its Uri string. */
    fun publish(ctx: Context, src: File, displayName: String, mime: String): String? {
        return if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, mime)
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Snagly")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val res = ctx.contentResolver
            val uri = res.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            try {
                res.openOutputStream(uri)!!.use { o -> src.inputStream().use { it.copyTo(o, 256 * 1024) } }
                values.clear(); values.put(MediaStore.Video.Media.IS_PENDING, 0)
                res.update(uri, values, null, null)
                uri.toString()
            } catch (e: Exception) {
                runCatching { res.delete(uri, null, null) }
                null
            }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "Snagly")
            dir.mkdirs()
            var f = File(dir, displayName)
            var n = 1
            while (f.exists()) { f = File(dir, displayName.substringBeforeLast('.') + " ($n)." + displayName.substringAfterLast('.')); n++ }
            src.copyTo(f, overwrite = false)
            MediaScannerConnection.scanFile(ctx, arrayOf(f.absolutePath), null, null)
            Uri.fromFile(f).toString()
        }
    }
}
