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
    private fun root(context: Context) = File(context.filesDir, "speech-models").apply {
        if (!isDirectory && !mkdirs() && !isDirectory) throw IOException("Cannot create model directory")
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
    fun open(context: Context, id: String, engine: SpeechCore.Engine): Installed {
        validateId(id)
        val dir = File(root(context), id)
        require(File(dir, "engine").readText() == engine.name)
        val model = File(dir, "model")
        val tokens = File(dir, "tokens.txt").takeIf { it.isFile }
        require(model.isFile && (engine == SpeechCore.Engine.WHISPER || tokens != null))
        require(engine != SpeechCore.Engine.WHISPER_ONNX || File(dir,"decoder.onnx").isFile)
        return Installed(model, tokens)
    }
    data class RemoteSource(val url: String, val bytes: Long, val sha256: String)

    private fun downloadVerified(source: RemoteSource, target: File, active: () -> Boolean,
        progress: (Long, Long) -> Unit) {
        require(source.bytes > 0 && source.sha256.matches(Regex("[0-9a-fA-F]{64}")))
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
                            total += n
                            progress(total, source.bytes)
                        }
                        output.fd.sync()
                    }
                }
                val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                if (total != source.bytes || !hash.equals(source.sha256, true)) throw IOException("Model integrity mismatch")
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
        val dir = File(root(context), id)
        return dir.isDirectory && File(dir, "engine").isFile && dir.deleteRecursively()
    }

    fun info(context: Context, id: String, engine: SpeechCore.Engine): ModelInfo {
        val installed = open(context,id,engine)
        val dir = requireNotNull(installed.model.parentFile)
        val bytes = listOf("model","decoder.onnx","tokens.txt").sumOf { File(dir,it).length() }
        return ModelInfo(id,engine,bytes,dir.absolutePath)
    }

    fun list(context: Context): List<String> = root(context).listFiles().orEmpty()
        .filter { it.isDirectory && !it.name.startsWith(".") && File(it, "engine").isFile }
        .map { it.name }.sorted()
}
