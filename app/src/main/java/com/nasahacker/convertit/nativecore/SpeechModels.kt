package com.nasahacker.convertit.nativecore

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.util.UUID

object SpeechModels {
    data class Source(val uri: Uri, val bytes: Long = 0, val sha256: String = "")
    data class ModelInfo(val id: String, val engine: SpeechCore.Engine, val bytes: Long, val directory: String)
    data class Installed(val model: File, val tokens: File?)
    enum class Location { INTERNAL, EXTERNAL }
    private fun prefs(context: Context) = context.getSharedPreferences("speech-storage",Context.MODE_PRIVATE)
    fun location(context: Context): Location = if (prefs(context).getBoolean("external",false)) Location.EXTERNAL else Location.INTERNAL
    private fun path(context: Context, location: Location): File {
        val parent = if (location == Location.INTERNAL) context.filesDir else
            context.getExternalFilesDir(null) ?: throw IOException("External app storage unavailable")
        return File(parent,"speech-models")
    }
    private fun root(context: Context) = path(context,location(context)).apply {
        if (!isDirectory && !mkdirs() && !isDirectory) throw IOException("Cannot create model directory")
    }
    fun storagePath(context: Context): String = root(context).absolutePath
    private fun digest(file: File, active: () -> Boolean): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                if (!active()) throw InterruptedIOException("Cancelled")
                val n = input.read(buffer)
                if (n < 0) break
                md.update(buffer,0,n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private val modelFiles = setOf("model","decoder.onnx","tokens.txt","engine","model.sha256","decoder.onnx.sha256","tokens.txt.sha256")
    private fun verifyDirectory(dir: File, active: () -> Boolean): SpeechCore.Engine {
        val marker = File(dir,"engine")
        require(marker.isFile && marker.length() in 1L..64L) { "Missing or invalid engine marker" }
        val engine = SpeechCore.Engine.valueOf(marker.readText().trim())
        val required = when(engine) {
            SpeechCore.Engine.WHISPER -> listOf("model")
            SpeechCore.Engine.SHERPA -> listOf("model","tokens.txt")
            SpeechCore.Engine.WHISPER_ONNX -> listOf("model","decoder.onnx","tokens.txt")
        }
        for (name in required) {
            val file = File(dir,name)
            require(file.isFile && file.length()>0) { "Missing file: $name" }
            val fingerprint = File(dir,"$name.sha256")
            val actual = digest(file,active)
            if (fingerprint.isFile) {
                require(fingerprint.length() in 64L..66L && actual.equals(fingerprint.readText().trim(),true)) { "SHA-256 mismatch: $name" }
            } else fingerprint.writeText(actual + "\n")
        }
        require(dir.listFiles().orEmpty().all { it.isFile && it.name in modelFiles }) { "Unsupported model files" }
        return engine
    }
    /** Copy and verify the entire store before committing the location. Never replace a nonempty target. */
    @Synchronized fun migrate(context: Context, target: Location, active: () -> Boolean = { true }): String {
        if (location(context) == target) return "存储位置未改变"
        require(leases.isEmpty()) { "Models are in use" }
        SpeechProcess.releaseSession(context)
        val old = root(context)
        val dest = path(context,target)
        require(old.canonicalFile != dest.canonicalFile)
        require(!dest.exists() || (dest.isDirectory && dest.listFiles()?.isEmpty() == true)) { "Target contains files; export or remove them before migration" }
        val parent = requireNotNull(dest.parentFile)
        check(parent.isDirectory || parent.mkdirs())
        val stage = File(parent,".speech-migrate-" + UUID.randomUUID())
        check(stage.mkdir())
        var published = false
        val originalLocation = location(context)
        try {
            val ids = list(context)
            for (id in ids) {
                validateId(id)
                val source = File(old,id)
                val out = File(stage,id)
                check(out.mkdir())
                val sourceFiles = source.listFiles() ?: throw IOException("Cannot enumerate source model: $id")
                for (file in sourceFiles) {
                    if (!active()) throw InterruptedIOException("Migration cancelled")
                    require(file.isFile && file.name in modelFiles) { "Unsupported model file: " + file.name }
                    val targetFile = File(out,file.name)
                    file.inputStream().use { input -> targetFile.outputStream().use { output ->
                        val buffer = ByteArray(65536)
                        while (true) {
                            if (!active()) throw InterruptedIOException("Migration cancelled")
                            val n = input.read(buffer)
                            if(n < 0) break
                            output.write(buffer,0,n)
                        }
                        output.fd.sync()
                    } }
                    require(file.length() == targetFile.length() && digest(file,active) == digest(targetFile,active)) { "Migration verification failed" }
                }
                verifyDirectory(out,active)
            }
            if (!active()) throw InterruptedIOException("Migration cancelled")
            if (dest.exists()) check(dest.delete())
            check(stage.renameTo(dest)) { "Cannot publish migrated models" }
            published = true
            if (!prefs(context).edit().putBoolean("external",target == Location.EXTERNAL).commit()) {
                // SharedPreferences may already have changed its in-memory value even
                // when the disk write fails. Retain both verified copies regardless.
                val rolledBack = prefs(context).edit().putBoolean("external",originalLocation == Location.EXTERNAL).commit()
                throw IOException(if (rolledBack) "存储配置保存失败，已恢复原设置，两份模型均保留" else "存储配置写入失败，两个目录的模型均保留，请检查存储")
            }
            // Never enumerate a possibly inaccessible destination to determine what to remove.
            val removed = ids.map { File(old,it).deleteRecursively() }.all { it }
            return if (removed) "模型迁移完成" else "已切换存储，旧目录部分文件未能删除"
        } finally {
            if (!published) stage.deleteRecursively()
        }
    }
    /** Restore a model-only ZIP; no arbitrary paths, duplicate entries or overwrite. */
    @Synchronized fun restore(context: Context,id: String,uri: Uri,expected: SpeechCore.Engine,active: () -> Boolean = { true }): Installed {
        validateId(id)
        val root = root(context)
        val dest = File(root,id)
        require(!dest.exists()) { "Model already installed" }
        val stage = File(root,".stage-" + UUID.randomUUID())
        check(stage.mkdir())
        try {
            val seen = mutableSetOf<String>()
            val stream = context.contentResolver.openInputStream(uri) ?: throw IOException("Cannot read backup")
            java.util.zip.ZipInputStream(stream).use { zip ->
                val buffer = ByteArray(65536)
                var total = 0L
                while (true) {
                    val entry = zip.nextEntry ?: break
                    require(!entry.isDirectory && entry.name in modelFiles && seen.add(entry.name)) { "Invalid or duplicate ZIP entry" }
                    val limit = when {
                        entry.name == "engine" || entry.name.endsWith(".sha256") -> 128L
                        entry.name == "tokens.txt" -> 64L*1024*1024
                        else -> 16L*1024*1024*1024
                    }
                    var count = 0L
                    File(stage,entry.name).outputStream().use { output ->
                        while (true) {
                            if (!active()) throw InterruptedIOException("Restore cancelled")
                            val n = zip.read(buffer)
                            if (n < 0) break
                            count += n; total += n
                            require(count <= limit && total <= 32L*1024*1024*1024) { "Backup size limit exceeded" }
                            output.write(buffer,0,n)
                        }
                        output.fd.sync()
                    }
                    zip.closeEntry()
                }
            }
            require(verifyDirectory(stage,active) == expected) { "Backup engine does not match selected engine" }
            if (!active()) throw InterruptedIOException("Restore cancelled")
            check(stage.renameTo(dest)) { "Cannot publish restored model" }
            return open(context,id,expected)
        } finally { stage.deleteRecursively() }
    }
    private fun validateId(id: String) {
        require(id.matches(Regex("[A-Za-z0-9_-]{1,80}")))
    }
    private fun copyVerified(context: Context, source: Source, target: File, active: () -> Boolean) {
        require(source.bytes >= 0 && (source.sha256.isBlank() || source.sha256.matches(Regex("[0-9a-fA-F]{64}"))))
        if (source.bytes > 0 && target.parentFile!!.usableSpace < source.bytes) throw IOException("Insufficient model storage")
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        val input = context.contentResolver.openInputStream(source.uri) ?: throw IOException("Cannot open model")
        input.use { stream ->
            target.outputStream().use { output ->
                val buffer = ByteArray(65536)
                while (true) {
                    if (!active()) throw InterruptedIOException("Model import cancelled")
                    val n = stream.read(buffer)
                    if (n < 0) break
                    if (n == 0) continue
                    if (source.bytes > 0 && n.toLong() > source.bytes - total) throw IOException("Model size mismatch")
                    if (n.toLong() > 16L * 1024 * 1024 * 1024 - total) throw IOException("Model exceeds 16 GiB local file limit")
                    output.write(buffer, 0, n)
                    digest.update(buffer, 0, n)
                    total += n
                }
                output.fd.sync()
            }
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        if (total == 0L || (source.bytes > 0 && total != source.bytes) || (source.sha256.isNotBlank() && !hash.equals(source.sha256, true))) throw IOException("Model integrity mismatch")
        File(target.parentFile,target.name + ".sha256").writeText(hash + "\n")
    }
    @Synchronized
    fun install(context: Context, id: String, engine: SpeechCore.Engine, model: Source,
        tokens: Source? = null, decoder: Source? = null, active: () -> Boolean = { true }): Installed {
        validateId(id)
        require((engine != SpeechCore.Engine.WHISPER) == (tokens != null))
        require((engine == SpeechCore.Engine.WHISPER_ONNX) == (decoder != null))
        val root = root(context)
        val dest = File(root, id)
        require(!dest.exists()) { "Model already installed" }
        val stage = File(root, ".stage-" + UUID.randomUUID())
        if (!stage.mkdir()) throw IOException("Cannot create model staging directory")
        try {
            copyVerified(context, model, File(stage, "model"), active)
            tokens?.let { copyVerified(context, it, File(stage, "tokens.txt"), active) }
            decoder?.let { copyVerified(context, it, File(stage, "decoder.onnx"), active) }
            File(stage, "engine").writeText(engine.name)
            if (!active()) throw InterruptedIOException("Model import cancelled")
            if (!stage.renameTo(dest)) throw IOException("Cannot publish model")
            return open(context, id, engine)
        } finally { stage.deleteRecursively() }
    }
    @Synchronized fun open(context: Context, id: String, engine: SpeechCore.Engine): Installed {
        validateId(id)
        val dir = File(root(context), id)
        val marker = File(dir,"engine")
        require(marker.isFile && marker.length() in 1L..64L && marker.readText().trim() == engine.name) { "Invalid model engine marker" }
        val model = File(dir, "model")
        val tokens = File(dir, "tokens.txt").takeIf { it.isFile && it.length()>0 }
        require(model.isFile && model.length()>0 && (engine == SpeechCore.Engine.WHISPER || tokens != null)) { "Missing or empty model files" }
        val decoder = File(dir,"decoder.onnx")
        require(engine != SpeechCore.Engine.WHISPER_ONNX || (decoder.isFile && decoder.length()>0)) { "Missing or empty decoder" }
        return Installed(model, tokens)
    }
    data class RemoteSource(val url: String, val bytes: Long, val sha256: String, val gitBlobSha1: String? = null)

    private fun downloadVerified(source: RemoteSource, target: File, active: () -> Boolean,
        progress: (Long, Long) -> Unit) {
        require(source.bytes > 0 && (source.sha256.matches(Regex("[0-9a-fA-F]{64}")) ||
            (source.sha256.isEmpty() && source.gitBlobSha1?.matches(Regex("[0-9a-fA-F]{40}")) == true)))
        if (target.parentFile!!.usableSpace < source.bytes) throw IOException("Insufficient model storage")
        var url = java.net.URL(source.url)
        var redirects = 0
        while (true) {
            require(url.protocol == "https" && url.userInfo == null)
            if (!active()) throw InterruptedIOException("Download cancelled")
            val connection = url.openConnection() as javax.net.ssl.HttpsURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 15000
            connection.readTimeout = 15000
            connection.setRequestProperty("Accept-Encoding", "identity")
            try {
                val code = connection.responseCode
                if (code in listOf(301,302,303,307,308)) {
                    if (++redirects > 5) throw IOException("Too many redirects")
                    url = java.net.URL(url, connection.getHeaderField("Location") ?: throw IOException("Missing redirect"))
                    continue
                }
                if (code != 200) throw IOException("HTTP $code")
                val digest = MessageDigest.getInstance("SHA-256")
                val gitDigest = source.gitBlobSha1?.let { MessageDigest.getInstance("SHA-1").apply { update("blob ${source.bytes}\u0000".toByteArray(Charsets.UTF_8)) } }
                var total = 0L
                connection.inputStream.use { input ->
                    target.outputStream().use { output ->
                        val buffer = ByteArray(65536)
                        while (true) {
                            if (!active()) throw InterruptedIOException("Download cancelled")
                            val n = input.read(buffer)
                            if (n < 0) break
                            if (n == 0) continue
                            if (n.toLong() > source.bytes - total) throw IOException("Model size mismatch")
                            output.write(buffer, 0, n)
                            digest.update(buffer, 0, n)
                            gitDigest?.update(buffer,0,n)
                            total += n
                            progress(total, source.bytes)
                        }
                        output.fd.sync()
                    }
                }
                val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                val gitHash = gitDigest?.digest()?.joinToString("") { "%02x".format(it.toInt() and 255) }
                if (total != source.bytes || (source.sha256.isNotEmpty() && !hash.equals(source.sha256, true)) ||
                    (source.gitBlobSha1 != null && !source.gitBlobSha1.equals(gitHash,true))) throw IOException("Model integrity mismatch")
                File(target.parentFile,target.name + ".sha256").writeText(hash + "\n")
                return
            } finally { connection.disconnect() }
        }
    }

    @Synchronized
    fun download(context: Context, id: String, engine: SpeechCore.Engine, model: RemoteSource,
        tokens: RemoteSource? = null, active: () -> Boolean = { true },
        decoder: RemoteSource? = null, progress: (String, Long, Long) -> Unit = { _, _, _ -> }): Installed {
        validateId(id)
        require((engine != SpeechCore.Engine.WHISPER) == (tokens != null))
        require((engine == SpeechCore.Engine.WHISPER_ONNX) == (decoder != null))
        val root = root(context)
        val dest = File(root, id)
        require(!dest.exists()) { "Model already installed" }
        val stage = File(root, ".stage-" + UUID.randomUUID())
        if (!stage.mkdir()) throw IOException("Cannot create model staging directory")
        try {
            downloadVerified(model, File(stage, "model"), active) { n, total -> progress("model", n, total) }
            tokens?.let { downloadVerified(it, File(stage, "tokens.txt"), active) { n, total -> progress("tokens", n, total) } }
            decoder?.let { downloadVerified(it, File(stage, "decoder.onnx"), active) { n, total -> progress("decoder", n, total) } }
            File(stage, "engine").writeText(engine.name)
            if (!active()) throw InterruptedIOException("Download cancelled")
            if (!stage.renameTo(dest)) throw IOException("Cannot publish model")
            return open(context, id, engine)
        } finally { stage.deleteRecursively() }
    }

    private val leases = mutableMapOf<String, Int>()
    @Synchronized fun acquire(context: Context, id: String, engine: SpeechCore.Engine): Lease {
        val installed = open(context,id,engine)
        leases[id] = (leases[id] ?: 0) + 1
        return Lease(installed,id)
    }
    class Lease internal constructor(val installed: Installed, private val id: String) : java.io.Closeable {
        private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
        override fun close() { if (closed.compareAndSet(false,true)) release(id) }
    }
    @Synchronized private fun release(id: String) {
        val count = leases[id] ?: return
        if (count <= 1) leases.remove(id) else leases[id] = count - 1
    }
    /** Reject deletion while an inference worker holds a lease. */
    @Synchronized
    fun delete(context: Context, id: String): Boolean {
        validateId(id)
        if ((leases[id] ?: 0) > 0) return false
        if (leases.isEmpty()) SpeechProcess.releaseSession(context)
        val dir = File(root(context), id)
        return dir.isDirectory && File(dir, "engine").isFile && dir.deleteRecursively()
    }

    @Synchronized fun info(context: Context, id: String, engine: SpeechCore.Engine): ModelInfo {
        val installed = open(context,id,engine)
        val dir = requireNotNull(installed.model.parentFile)
        val bytes = listOf("model","decoder.onnx","tokens.txt").sumOf { File(dir,it).length() }
        return ModelInfo(id,engine,bytes,dir.absolutePath)
    }

    @Synchronized fun list(context: Context): List<String> = (root(context).listFiles() ?: throw IOException("Cannot read model store"))
        .filter { it.isDirectory && it.name.matches(Regex("[A-Za-z0-9_-]{1,80}")) && File(it, "engine").isFile }
        .map { it.name }.sorted()
}
