package com.nasahacker.convertit.nativecore

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException

/** Blocking operations; call from an IO worker. */
object AudioImport {
    class ImportedAudio internal constructor(
        val file: File,
        val displayName: String,
        val mimeType: String?,
        private val directory: File,
        val sha256: String? = null
    ) : java.io.Closeable {
        override fun close() { directory.deleteRecursively() }
    }

    fun importUri(context: Context, uri: Uri,
                  keepGoing: () -> Boolean = { true }): ImportedAudio = importInternal(context,uri,false,keepGoing)

    fun importHashed(context: Context, uri: Uri, keepGoing: () -> Boolean): ImportedAudio =
        importInternal(context,uri,true,keepGoing)

    private fun importInternal(context: Context, uri: Uri, hash: Boolean,
                               keepGoing: () -> Boolean): ImportedAudio {
        val digest = if (hash) java.security.MessageDigest.getInstance("SHA-256") else null
        require(uri.scheme == "content")
        val resolver = context.contentResolver
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            ?.takeIf { it.isNotBlank() } ?: "audio"
        val mime = resolver.getType(uri)
        val directory = AudioCache.newWorkspace(context)
        val extension = name.substringAfterLast('.', "").takeIf {
            it.matches(Regex("[A-Za-z0-9]{1,12}"))
        }
        val file = File(directory, if (extension == null) "source" else "source.$extension")
        try {
            val input = resolver.openInputStream(uri) ?: throw IOException("Cannot open source")
            input.use { stream ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (!keepGoing()) throw InterruptedIOException("Import cancelled")
                        val n = stream.read(buffer)
                        if (n < 0) break
                        if (n > 0) { output.write(buffer, 0, n); digest?.update(buffer,0,n) }
                    }
                    if (!keepGoing()) throw InterruptedIOException("Import cancelled")
                }
            }
            return ImportedAudio(file, name, mime, directory,digest?.digest()?.joinToString("") { "%02x".format(it.toInt() and 255) })
        } catch (e: Exception) {
            directory.deleteRecursively()
            throw e
        }
    }

    /** Pass flags from the actual ACTION_OPEN_DOCUMENT or OPEN_DOCUMENT_TREE result. */
    fun persistGrant(context: Context, uri: Uri, resultFlags: Int): Boolean {
        if (resultFlags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION == 0) return false
        val modes = resultFlags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        if (modes == 0) return false
        return try {
            context.contentResolver.takePersistableUriPermission(uri, modes)
            true
        } catch (_: SecurityException) { false }
    }
}
