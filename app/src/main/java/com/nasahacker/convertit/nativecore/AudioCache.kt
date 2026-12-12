package com.nasahacker.convertit.nativecore

import android.content.Context
import java.io.File
import java.io.IOException
import java.util.UUID

/** Initialize once at application startup, before any conversion workers start.
 * Assumes the application uses a single process for audio work.
 */
object AudioCache {
    private var session: File? = null

    @Synchronized
    fun initialize(context: Context): File {
        session?.let { return it }
        val root = File(context.cacheDir, "convertit-sessions")
        if (!root.isDirectory && !root.mkdirs() && !root.isDirectory)
            throw IOException("Cannot create audio cache")
        // Only remove directories named by this session allocator.
        root.listFiles()?.forEach { child ->
            if (child.name.matches(Regex("session-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
                && child.canonicalFile.parentFile == root.canonicalFile) {
                child.deleteRecursively()
            }
        }
        val current = File(root, "session-${UUID.randomUUID()}")
        if (!current.mkdir()) throw IOException("Cannot create audio session")
        session = current
        return current
    }

    @Synchronized
    fun newWorkspace(context: Context): File {
        val dir = File(initialize(context), UUID.randomUUID().toString())
        if (!dir.mkdir()) throw IOException("Cannot create audio workspace")
        return dir
    }
}
