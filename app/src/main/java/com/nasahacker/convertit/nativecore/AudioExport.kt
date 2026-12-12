package com.nasahacker.convertit.nativecore

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.DocumentsContract
import java.io.File
import java.io.IOException

/** Blocking storage operations; invoke on Dispatchers.IO. */
object AudioExport {
    private fun copy(context: Context, source: File, uri: Uri, keepGoing: () -> Boolean) {
        source.inputStream().use { input ->
            val stream = context.contentResolver.openOutputStream(uri, "w")
                ?: throw IOException("Cannot open output document")
            stream.use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    if (!keepGoing()) throw java.io.InterruptedIOException("Export cancelled")
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                }
                output.flush()
                if (!keepGoing()) throw java.io.InterruptedIOException("Export cancelled")
            }
        }
    }

    /** Create a new document under a user-authorized SAF tree. Never open an existing document. */
    fun exportToTree(context: Context, source: File, tree: Uri, name: String,
                     mime: String, keepGoing: () -> Boolean = { true }): Uri {
        require(source.isFile && name.isNotBlank() && '/' !in name && '\\' !in name)
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val uri = DocumentsContract.createDocument(context.contentResolver, parent, mime, name)
            ?: throw IOException("Cannot create output document")
        try {
            copy(context, source, uri, keepGoing)
            return uri
        } catch (e: Exception) {
            runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
            throw e
        }
    }

    /** Android 10+: publish a new audio item only after copying completes. */
    fun exportToMediaStore(context: Context, source: File, name: String,
                           mime: String, keepGoing: () -> Boolean = { true }): Uri {
        require(Build.VERSION.SDK_INT >= 29)
        require(source.isFile && name.isNotBlank() && '/' !in name && '\\' !in name)
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, name)
            put(MediaStore.Audio.Media.MIME_TYPE, mime)
            put(MediaStore.Audio.Media.RELATIVE_PATH, "Music/ConvertIt")
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: throw IOException("Cannot create media item")
        try {
            copy(context, source, uri, keepGoing)
            val published = ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }
            if (resolver.update(uri, published, null, null) != 1) throw IOException("Cannot publish media item")
            return uri
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }
}
