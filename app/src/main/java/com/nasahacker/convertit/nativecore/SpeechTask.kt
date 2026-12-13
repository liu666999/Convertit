package com.nasahacker.convertit.nativecore

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicBoolean

data class SpeechRequest(val source: Uri, val modelId: String, val engine: SpeechCore.Engine,
    val language: SpeechCore.Language = SpeechCore.Language.AUTO, val threads: Int = 4,
    val format: SpeechCore.Format = SpeechCore.Format.TXT,
    val acceleration: SpeechCore.Acceleration = SpeechCore.Acceleration.AUTO,
    val qnn: SpeechCore.QnnOptions = SpeechCore.QnnOptions(),
    val options: SpeechCore.RecognitionOptions = SpeechCore.RecognitionOptions())

class SpeechTask(context: Context, private val request: SpeechRequest) {
    private val context = context.applicationContext
    private val cancelled = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    enum class Phase { IMPORTING, DECODING, RECOGNIZING, COMPLETED, CANCELLED, FAILED }
    data class Progress(val phase: Phase, val processedMs: Long = 0, val backend: SpeechCore.Acceleration? = null, val elapsedMs: Long = 0, val reused: Boolean = false, val initMs: Long = 0, val diagnostics: String = "")
    fun cancel() { cancelled.set(true) }
    private fun active() = !cancelled.get()
    private fun checkActive() { if (!active()) throw InterruptedIOException("Recognition cancelled") }

    fun run(report: (Progress) -> Unit): String {
        check(started.compareAndSet(false, true))
        var backend: SpeechCore.Acceleration? = null
        val start = android.os.SystemClock.elapsedRealtime()
        var processed = 0L
        var reused = false
        var initMs = 0L
        var diagnostics = ""
        var stage = ""
        var runtime = ""
        fun emit(phase: Phase, ms: Long = processed) { processed = maxOf(processed,ms); runCatching { report(Progress(phase, processed, backend, android.os.SystemClock.elapsedRealtime() - start,reused,initMs,listOf(stage,runtime,diagnostics).filter { it.isNotBlank() }.joinToString(" · "))) } }
        try {
            checkActive()
            val lease = SpeechModels.acquire(context, request.modelId, request.engine)
            val model = lease.installed
            emit(Phase.IMPORTING)
            val text = lease.use { AudioImport.importUri(context, request.source, ::active).use { input ->
                val codec = input.file.inputStream().use { AudioCore.detect(it) }
                val source = if (codec in setOf(AudioCore.Codec.SILK, AudioCore.Codec.TENCENT_SILK)) {
                    emit(Phase.DECODING)
                    AudioCore.convert(input.file, File(input.file.parentFile, "speech-decoded.wav"),
                        16000, 1, 16, AudioCore.MergeFormat.WAV, 128, 5,
                        callback = object : AudioCore.ConcatenationCallback {
                            override fun keepGoing() = active()
                            override fun onProgress(percent: Int) { emit(Phase.DECODING) }
                        })
                } else input.file
                checkActive()
                emit(Phase.RECOGNIZING)
                QnnArtifacts.withArtifacts {
                checkActive()
                val cache = QnnArtifacts.cacheDirectory(context,model,request,::active)
                val profile = QnnArtifacts.profileDirectory(context,request)
                val initStart = android.os.SystemClock.elapsedRealtime()
                val vulkan = request.acceleration == SpeechCore.Acceleration.VULKAN
                if(vulkan) VulkanRecovery.begin(context,request.modelId+" ["+request.options.vulkanProfile.name+"]")
                var workerLost = false
                try {
                val transcript = SpeechProcess.transcribe(context, source, model.model, model.tokens, request.engine,
                    request.language, request.threads, request.format, request.acceleration, request.qnn, if(vulkan) request.options.copy(reuseSession=false) else request.options, cache, profile, object : SpeechCore.Callback {
                        override fun keepGoing() = active()
                        override fun onSessionReused(value: Boolean) { reused = value }
                        override fun onBackend(id: Int) { if(vulkan) VulkanRecovery.stage(context,"模型已加载，进入识别"); backend = SpeechCore.Acceleration.values().getOrNull(id); initMs = android.os.SystemClock.elapsedRealtime() - initStart; emit(Phase.RECOGNIZING) }
                        override fun onProgress(processedMs: Long) { emit(Phase.RECOGNIZING, processedMs) }
                        override fun onStage(value: String) {
                            stage = value
                            if(vulkan) VulkanRecovery.stage(context,value)
                            emit(Phase.RECOGNIZING)
                        }
                        override fun onDiagnostics(value: String) {
                            diagnostics = value
                            emit(Phase.RECOGNIZING)
                        }
                        override fun onHeartbeat(value: String, idleMs: Long, memory: String) {
                            runtime = listOf("本阶段/进度已等待 "+idleMs/1000+"s",memory).filter { it.isNotBlank() }.joinToString(" · ")
                            emit(Phase.RECOGNIZING)
                        }
                    })
                stage = ""; runtime = ""
                if (profile != null) diagnostics = listOf(diagnostics,QnnArtifacts.summarize(profile)).filter { it.isNotBlank() }.joinToString(" · ")
                transcript
                } catch (e: SpeechProcess.WorkerLost) {
                    workerLost = true
                    throw e
                } finally { if(vulkan && !workerLost) VulkanRecovery.finish(context); profile?.deleteRecursively() }
                }
            }
            }
            checkActive()
            val normalized = ChineseText.forRecognition(text,request.language,request.options.chineseScript)
            checkActive()
            emit(Phase.COMPLETED)
            return normalized
        } catch (e: Exception) {
            emit(if (active()) Phase.FAILED else Phase.CANCELLED)
            throw e
        }
    }

    companion object {
        /** Export editable text to a new document in a user-selected SAF directory. */
        fun export(context: Context, text: String, tree: Uri, name: String, format: SpeechCore.Format): Uri {
            require(name.isNotBlank() && '/' !in name && '\\' !in name)
            val dir = AudioCache.newWorkspace(context)
            try {
                val ext = format.name.lowercase(java.util.Locale.ROOT)
                val file = File(dir, "transcript")
                file.writeText(text, Charsets.UTF_8)
                val mime = when (format) {
                    SpeechCore.Format.TXT -> "text/plain"
                    SpeechCore.Format.SRT -> "application/x-subrip"
                    SpeechCore.Format.VTT -> "text/vtt"
                }
                return AudioExport.exportToTree(context, file, tree, name.removeSuffix(".$ext") + ".$ext", mime)
            } finally { dir.deleteRecursively() }
        }
    }
}
