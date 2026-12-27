package com.transferquick

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/** Saves incoming files to Download/Transfer Quick without ever overwriting existing ones. */
object TransferStore {
    private const val DIR_NAME = "Transfer Quick"

    class Sink internal constructor(
        val stream: OutputStream,
        private val onCommit: (() -> Unit)?,
        private val onAbort: () -> Unit,
    ) {
        fun commit() {
            closeStream()
            onCommit?.invoke()
        }

        fun abort() {
            closeStream()
            onAbort()
        }

        private fun closeStream() {
            try {
                stream.close()
            } catch (ignored: Exception) {
            }
        }
    }

    fun openSink(ctx: Context, rawName: String): Sink {
        val name = sanitize(rawName)
        return if (Build.VERSION.SDK_INT >= 29) openMediaSink(ctx, name) else openLegacySink(name)
    }

    private fun sanitize(raw: String): String {
        var n = raw.substringAfterLast('/').substringAfterLast('\\')
        n = n.replace(Regex("[\\x00-\\x1F\"*?<>|:]"), "_").trim().trim('.')
        if (n.isBlank()) n = "file_${System.currentTimeMillis()}"
        if (n.length > 180) {
            val dot = n.lastIndexOf('.')
            n = if (dot > 0 && n.length - dot <= 12) {
                n.take(180 - (n.length - dot)) + n.substring(dot)
            } else {
                n.take(180)
            }
        }
        return n
    }

    private fun splitExt(name: String): Pair<String, String> {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(0, dot) to name.substring(dot) else name to ""
    }

    private fun openMediaSink(ctx: Context, name: String): Sink {
        val relDir = "${Environment.DIRECTORY_DOWNLOADS}/$DIR_NAME/"
        val finalName = uniqueMediaName(ctx, relDir, name)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, finalName)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = ctx.contentResolver
        val uri: Uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Tidak bisa membuat file di Download")
        val stream = resolver.openOutputStream(uri) ?: run {
            resolver.delete(uri, null, null)
            throw IOException("Tidak bisa menulis file di Download")
        }
        return Sink(
            stream = stream,
            onCommit = {
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                try {
                    resolver.update(uri, done, null, null)
                } catch (ignored: Exception) {
                }
            },
            onAbort = {
                try {
                    resolver.delete(uri, null, null)
                } catch (ignored: Exception) {
                }
            },
        )
    }

    private fun uniqueMediaName(ctx: Context, relDir: String, name: String): String {
        val (stem, ext) = splitExt(name)
        var candidate = name
        var i = 1
        while (mediaExists(ctx, relDir, candidate)) {
            candidate = "$stem ($i)$ext"
            i++
        }
        return candidate
    }

    private fun mediaExists(ctx: Context, relDir: String, name: String): Boolean {
        val selection =
            "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?"
        return try {
            ctx.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns._ID),
                selection,
                arrayOf(relDir, name),
                null,
            )?.use { it.moveToFirst() } ?: false
        } catch (ignored: Exception) {
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun openLegacySink(name: String): Sink {
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            DIR_NAME,
        )
        if (!dir.exists() && !dir.mkdirs()) throw IOException("Tidak bisa membuat folder Download/$DIR_NAME")
        val (stem, ext) = splitExt(name)
        var file = File(dir, name)
        var i = 1
        while (file.exists()) {
            file = File(dir, "$stem ($i)$ext")
            i++
        }
        val stream = FileOutputStream(file)
        return Sink(
            stream = stream,
            onCommit = null,
            onAbort = {
                try {
                    file.delete()
                } catch (ignored: Exception) {
                }
            },
        )
    }
}
