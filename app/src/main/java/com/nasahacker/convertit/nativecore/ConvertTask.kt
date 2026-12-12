package com.nasahacker.convertit.nativecore

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicBoolean

/** Ordered, immutable job snapshot. UI may reorder the source list before starting. */
data class ConvertRequest(
    val source: Uri,
    val name: String,
    val format: AudioCore.MergeFormat = AudioCore.MergeFormat.WAV,
    val rate: Int = 48000,
    val channels: Int = 2,
    val depth: Int = 24,
    val gapMs: Int = 0,
    val bitrate: Int = 192,
    val compression: Int = 5,
    val destinationTree: Uri? = null,
    val options: AudioCore.ConvertOptions = AudioCore.ConvertOptions(),
    val coverUri: Uri? = null
)

class ConvertTask(context: Context, request: ConvertRequest) {
    private val context = context.applicationContext
    private val request = request
    private val cancelled = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    enum class Phase { IMPORTING, CONVERTING, EXPORTING, COMPLETED, CANCELLED, FAILED }
    data class Progress(val phase: Phase, val percent: Int? = null)
    fun cancel() { cancelled.set(true) }
    private fun active() = !cancelled.get()
    private fun checkActive() {
        if (!active()) throw InterruptedIOException("Conversion cancelled")
    }

    /** Execute on an IO worker. A task is single-use; retry with a new instance. */
    fun run(report: (Progress) -> Unit): Uri {
        check(started.compareAndSet(false, true))
        require(request.name.isNotBlank() && request.name.length <= 120 &&
            '/' !in request.name && '\\' !in request.name && '\u0000' !in request.name)
        val imported = mutableListOf<AudioImport.ImportedAudio>()
        var workspace: File? = null
        var currentPhase = Phase.IMPORTING
        fun emit(phase: Phase, percent: Int? = null) {
            currentPhase = phase
            // Observers must not interrupt storage publication or JNI callbacks.
            runCatching { report(Progress(phase, percent)) }
        }
        try {
            checkActive()
            val dir = AudioCache.newWorkspace(context)
            workspace = dir
            emit(Phase.IMPORTING)
            imported.add(AudioImport.importUri(context, request.source, ::active))
            val (extension, mime) = when (request.format) {
                AudioCore.MergeFormat.WAV -> "wav" to "audio/wav"
                AudioCore.MergeFormat.FLAC -> "flac" to "audio/flac"
                AudioCore.MergeFormat.MP3 -> "mp3" to "audio/mpeg"
                AudioCore.MergeFormat.AAC -> "aac" to "audio/aac"
                AudioCore.MergeFormat.M4A -> "m4a" to "audio/mp4"
                AudioCore.MergeFormat.OGG -> "ogg" to "audio/ogg"
                AudioCore.MergeFormat.OPUS -> "opus" to "audio/ogg"
            }
            val name = request.name.removeSuffix(".$extension") + ".$extension"
            val cover = request.coverUri?.let { uri ->
                val bytes = context.contentResolver.openInputStream(uri)?.use { stream ->
                    val buffer = ByteArray(65536)
                    val output = java.io.ByteArrayOutputStream()
                    while (true) {
                        checkActive()
                        val n = stream.read(buffer)
                        if (n < 0) break
                        require(output.size() + n <= 16 * 1024 * 1024) { "封面超过16 MiB" }
                        output.write(buffer,0,n)
                    }
                    output.toByteArray()
                } ?: error("无法读取封面")
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
                val codec = when (bounds.outMimeType) { "image/jpeg" -> "mjpeg"; "image/png" -> "png"; else -> error("仅支持JPEG或PNG封面") }
                require(bounds.outWidth > 0 && bounds.outHeight > 0)
                AudioCore.Cover(bytes,codec,bounds.outWidth,bounds.outHeight)
            }
            emit(Phase.CONVERTING)
            val result = AudioCore.convert(imported.single().file, File(dir, name),
                request.rate, request.channels, request.depth,
                request.format, request.bitrate, request.compression, request.options.copy(cover = cover ?: request.options.cover),
                object : AudioCore.ConcatenationCallback {
                    override fun keepGoing() = active()
                    override fun onProgress(percent: Int) {
                        emit(Phase.CONVERTING, percent.takeIf { it in 0..100 })
                    }
                })
            checkActive()
            emit(Phase.EXPORTING)
            val uri = request.destinationTree?.let {
                AudioExport.exportToTree(context, result, it, name, mime, ::active)
            } ?: AudioExport.exportToMediaStore(context, result, name, mime, ::active)
            emit(Phase.COMPLETED, 100)
            return uri
        } catch (e: Exception) {
            val phase = currentPhase
            emit(if (active()) Phase.FAILED else Phase.CANCELLED)
            if (!active() || e is InterruptedIOException) throw e
            val action = when (phase) {
                Phase.IMPORTING -> "导入音频"
                Phase.CONVERTING -> "音频转换（应用内部临时文件）"
                Phase.EXPORTING -> "导出音频"
                else -> "处理音频"
            }
            val hint = if (phase == Phase.EXPORTING && (e is SecurityException || e.message.orEmpty().contains("Permission denied",true)))
                "；请重新选择有写入权限的导出目录" else ""
            throw java.io.IOException("$action 失败：${e.message ?: e.javaClass.simpleName}$hint",e)
        } finally {
            imported.forEach { runCatching { it.close() } }
            workspace?.deleteRecursively()
        }
    }
}
