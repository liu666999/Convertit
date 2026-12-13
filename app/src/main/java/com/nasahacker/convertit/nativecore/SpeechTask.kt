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
    data class Progress(val phase: Phase, val processedMs: Long = 0, val backend: SpeechCore.Acceleration? = null, val elapsedMs: Long = 0, val reused: Boolean = false, val initMs: Long = 0, val diagnostics: String = "", val performance: SpeechPerformance? = null)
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
        var performance: SpeechPerformance? = null
        var metrics: WorkerMetrics? = null
        var comparisonKey = ""
        var prepareMs = 0L
        fun emit(phase: Phase, ms: Long = processed) { processed = maxOf(processed,ms); runCatching { report(Progress(phase, processed, backend, android.os.SystemClock.elapsedRealtime() - start,reused,initMs,listOf(stage,runtime,diagnostics).filter { it.isNotBlank() }.joinToString(" · "),performance)) } }
        try {
            checkActive()
            val lease = SpeechModels.acquire(context, request.modelId, request.engine)
            val model = lease.installed
            emit(Phase.IMPORTING)
            val text = lease.use { AudioImport.importHashed(context, request.source, ::active).use { input ->
                // Match imported audio bytes and the same installed model revision/settings.
                // Model metadata identity is not a cryptographic verification of model bytes.
                val modelFiles = listOfNotNull(model.model, model.tokens,
                    File(model.model.parentFile,"decoder.onnx").takeIf { request.engine == SpeechCore.Engine.WHISPER_ONNX })
                val packageInfo = context.packageManager.getPackageInfo(context.packageName,0)
                val identity = listOf(input.sha256.orEmpty(),request.engine.name,request.modelId,
                    request.language.name,request.threads.toString(),request.format.name,
                    request.options.chunkSeconds.toString(),request.options.skipQuietChunks.toString(),
                    request.options.rangeStartMs.toString(),request.options.rangeEndMs.toString(),"native-full-v1",
                    request.options.whisperTimestamps.toString(),request.options.chineseScript.name,
                    packageInfo.versionName.orEmpty(),packageInfo.lastUpdateTime.toString(),
                    android.os.Build.FINGERPRINT) + modelFiles.map { it.name+":"+it.length()+":"+it.lastModified() }
                comparisonKey = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(identity.joinToString("\u0000").toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it.toInt() and 255) }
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
                prepareMs = initStart-start
                val vulkan = request.acceleration == SpeechCore.Acceleration.VULKAN
                var workerLost = false
                var markerOwned = false
                try {
                if(vulkan) {
                    VulkanRecovery.begin(context,request.modelId+" ["+request.options.vulkanProfile.name+"]")
                    markerOwned = true
                }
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
                        override fun onWorkerMetrics(value: WorkerMetrics) { metrics = value }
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
                else if (request.acceleration in listOf(SpeechCore.Acceleration.QNN_HTP,SpeechCore.Acceleration.QNN_GPU))
                    diagnostics = listOf(diagnostics,"QNN 会话已选择；未启用 ORT 算子诊断，实际硬件执行尚未验证").filter { it.isNotBlank() }.joinToString(" · ")
                transcript
                } catch (e: SpeechProcess.VulkanFailed) {
                    workerLost = true
                    if (markerOwned) VulkanRecovery.stage(context,"Vulkan 执行失败："+e.message.orEmpty().take(400))
                    throw e
                } catch (e: SpeechProcess.WorkerLost) {
                    workerLost = true
                    throw e
                } finally { if(markerOwned && !workerLost) VulkanRecovery.finish(context); profile?.deleteRecursively() }
                }
            }
            }
            checkActive()
            val normalized = ChineseText.forRecognition(text,request.language,request.options.chineseScript)
            checkActive()
            val total = android.os.SystemClock.elapsedRealtime()-start
            metrics?.takeIf { it.initMs >= 0 && it.recognitionMs >= 0 && it.renderMs >= 0 }?.let {
                performance = SpeechPerformance(comparisonKey,request.engine.name,request.modelId,request.acceleration.name,
                    backend?.name ?: "UNKNOWN",reused,if(request.acceleration == SpeechCore.Acceleration.VULKAN)
                        request.options.vulkanProfile.name else if(request.acceleration in listOf(SpeechCore.Acceleration.QNN_GPU,SpeechCore.Acceleration.QNN_HTP))
                        request.qnn.toString() else "",processed,total,prepareMs,it,diagnostics)
                diagnostics = listOf(diagnostics,"原生初始化 "+it.initMs+"ms","解码与推理 "+it.recognitionMs+"ms",
                    "字幕生成 "+it.renderMs+"ms","写入 "+it.writeMs+"ms","采样峰值PSS "+it.sampledPeakPssKiB/1024+"MiB")
                    .filter { it.isNotBlank() }.joinToString(" · ")
            }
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
