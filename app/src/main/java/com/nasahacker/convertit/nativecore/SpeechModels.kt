package com.nasahacker.convertit.nativecore

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.util.UUID

object SpeechModels {
    data class Source(val uri: Uri, val bytes: Long, val sha256: String)
    data class Installed(val model: File, val tokens: File?)
    private fun root(context: Context) = File(context.filesDir, "speech-models").apply {
        if (!isDirectory && !mkdirs() && !isDirectory) throw IOException("Cannot create model directory")
    }
    private fun validateId(id: String) {
        require(id.matches(Regex("[A-Za-z0-9_-]{1,80}")))
    }
    private fun copyVerified(context: Context, source: Source, target: File, active: () -> Boolean) {
        require(source.bytes > 0 && source.sha256.matches(Regex("[0-9a-fA-F]{64}")))
        if (target.parentFile!!.usableSpace < source.bytes) throw IOException("Insufficient model storage")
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
                    if (n.toLong() > source.bytes - total) throw IOException("Model size mismatch")
                    output.write(buffer, 0, n)
                    digest.update(buffer, 0, n)
                    total += n
                }
                output.fd.sync()
            }
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        if (total != source.bytes || !hash.equals(source.sha256, true)) throw IOException("Model integrity mismatch")
    }
    @Synchronized
    fun install(context: Context, id: String, engine: SpeechCore.Engine, model: Source,
        tokens: Source? = null, active: () -> Boolean = { true }): Installed {
        validateId(id)
        require((engine == SpeechCore.Engine.SHERPA) == (tokens != null))
        val root = root(context)
        val dest = File(root, id)
        require(!dest.exists()) { "Model already installed" }
        val stage = File(root, ".stage-" + UUID.randomUUID())
        if (!stage.mkdir()) throw IOException("Cannot create model staging directory")
        try {
            copyVerified(context, model, File(stage, "model"), active)
            tokens?.let { copyVerified(context, it, File(stage, "tokens.txt"), active) }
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
        require(model.isFile && (engine != SpeechCore.Engine.SHERPA || tokens != null))
        return Installed(model, tokens)
    }
    fun list(context: Context): List<String> = root(context).listFiles().orEmpty()
        .filter { it.isDirectory && !it.name.startsWith(".") && File(it, "engine").isFile }
        .map { it.name }.sorted()
}
