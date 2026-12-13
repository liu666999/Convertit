package com.nasahacker.convertit.nativecore

import java.io.File
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.ExecutionException

object SpeechCore {
    enum class Engine { WHISPER, SHERPA, WHISPER_ONNX }
    enum class Acceleration { AUTO, QNN_HTP, QNN_GPU, VULKAN, CPU }
    enum class Language(val label: String) {
        AUTO("自动识别"),
        CHINESE("中文"),
        ENGLISH("英语"),
        JAPANESE("日语"),
        KOREAN("韩语"),
        CANTONESE("粤语"),
        FRENCH("法语"),
        GERMAN("德语"),
        SPANISH("西班牙语"),
        RUSSIAN("俄语"),
        ITALIAN("意大利语"),
        PORTUGUESE("葡萄牙语"),
        THAI("泰语"),
        VIETNAMESE("越南语"),
        INDONESIAN("印尼语"),
        ARABIC("阿拉伯语"),
        HINDI("印地语"),
        TURKISH("土耳其语")
    }
    fun languages(engine: Engine): List<Language> = if (engine == Engine.SHERPA) Language.entries.take(6)
        else Language.entries.filter { it != Language.CANTONESE }
    enum class ChineseScript(val label: String) { SIMPLIFIED("简体中文"), TRADITIONAL("繁体中文"), ORIGINAL("保留模型原文") }
    data class RecognitionOptions(val chunkSeconds: Int = 30, val skipQuietChunks: Boolean = false, val reuseSession: Boolean = false, val whisperTimestamps: Boolean = false, val chineseScript: ChineseScript = ChineseText.defaultScript(), val vulkanProfile: VulkanProfile = VulkanProfile.AUTO, val stallMinutes: Int = 0,
        val rangeStartMs: Long = 0, val rangeEndMs: Long = -1) {
        init {
            require(chunkSeconds in 5..30); require(stallMinutes in listOf(0,2,5,10,20))
            require(rangeStartMs >= 0 && rangeStartMs <= Long.MAX_VALUE/16)
            require(rangeEndMs == -1L && rangeStartMs == 0L || rangeEndMs > rangeStartMs && rangeEndMs <= Long.MAX_VALUE/16)
        }
    }
    enum class Format { TXT, SRT, VTT }
    enum class QnnStrategy { MIXED, STRICT }
    enum class HtpPrecision { AUTO, FP16, QUANTIZED }
    enum class HtpPerformance { DEFAULT, BALANCED, BURST, SUSTAINED, POWER_SAVER }
    data class QnnOptions(val strategy: QnnStrategy = QnnStrategy.MIXED, val precision: HtpPrecision = HtpPrecision.AUTO, val performance: HtpPerformance = HtpPerformance.DEFAULT, val graphCache: Boolean = false, val profiling: Boolean = false) {
        fun nativeFlags(acceleration: Acceleration): Int {
            if (acceleration !in listOf(Acceleration.QNN_HTP,Acceleration.QNN_GPU)) return 0
            val mode = if (strategy == QnnStrategy.STRICT) 1 else 0
            val precisionFlags = if (acceleration == Acceleration.QNN_HTP) when(precision) {
                HtpPrecision.AUTO -> 0
                HtpPrecision.FP16 -> 2
                HtpPrecision.QUANTIZED -> 4
            } else 0
            val perfFlags = if (acceleration == Acceleration.QNN_HTP) performance.ordinal shl 3 else 0
            return mode or precisionFlags or perfFlags
        }
    }
    @JvmStatic private external fun configureQnnNative(path: String): Boolean
    fun configureQnn(path: String): Boolean = try { System.loadLibrary("convertit_audio_core"); configureQnnNative(path) } catch (_: LinkageError) { false }
    @JvmStatic private external fun capabilitiesNative(engine: Int): Int
    fun available(engine: Engine): List<Acceleration> = try {
        System.loadLibrary("convertit_audio_core")
        val flags = capabilitiesNative(engine.ordinal)
        buildList {
            if (flags and 1 != 0) { add(Acceleration.AUTO); add(Acceleration.CPU) }
            if (flags and 2 != 0) add(Acceleration.VULKAN)
            if (flags and 4 != 0) add(Acceleration.QNN_HTP)
            if (flags and 8 != 0) add(Acceleration.QNN_GPU)
        }
    } catch (_: LinkageError) { emptyList() }
    fun supportsWhisperTimestamps(): Boolean = try {
        System.loadLibrary("convertit_audio_core"); capabilitiesNative(Engine.WHISPER_ONNX.ordinal) and 16 != 0
    } catch (_: LinkageError) { false }
    // All native contexts live on one thread. The idle cleanup runs on that same thread.
    private val worker = ScheduledThreadPoolExecutor(1) { runnable -> Thread(runnable,"ConvertIt-ASR").apply { isDaemon = true } }.apply { removeOnCancelPolicy = true }
    private var idleRelease: ScheduledFuture<*>? = null
    @JvmStatic private external fun releaseSessionNative()
    private fun releaseOnWorker() { try { releaseSessionNative() } catch (_: LinkageError) {} }
    fun releaseSession() {
        // No previous native load is required for a fresh service's RELEASE command.
        try { System.loadLibrary("convertit_audio_core") } catch (_: LinkageError) { return }
        val task = worker.submit { idleRelease?.cancel(false); idleRelease = null; releaseOnWorker() }
        var interrupted = false
        try {
            while (true) {
                try { task.get(); return }
                catch (_: InterruptedException) { interrupted = true }
                catch (e: ExecutionException) { throw (e.cause ?: e) }
            }
        } finally { if (interrupted) Thread.currentThread().interrupt() }
    }
    interface Callback {
        fun keepGoing(): Boolean
        fun onProgress(processedMs: Long)
        fun onBackend(backend: Int) {}
        fun onSessionReused(reused: Boolean) {}
        fun onStage(stage: String) {}
        fun onHeartbeat(stage: String, idleMs: Long, memory: String) {}
        fun onDiagnostics(value: String) {}
        fun onNativeTimings(initMs: Long, recognitionMs: Long, renderMs: Long) {}
        fun onWorkerMetrics(metrics: WorkerMetrics) {}
    }
    @JvmStatic private external fun transcribeNative(
        input: String, model: String, tokens: String, engine: Int,
        language: Int, threads: Int, format: Int, preference: Int, policy: Int, chunkSeconds: Int, skipQuietChunks: Boolean, reuseSession: Boolean, whisperTimestamps: Boolean, rangeStartMs: Long, rangeEndMs: Long, cacheDir: String, profileDir: String, callback: Callback
    ): String

    /** Blocking offline recognition; invoke on an IO worker. */
    fun transcribe(input: File, model: File, tokens: File?, engine: Engine,
        language: Language = Language.AUTO, threads: Int = 4,
        format: Format = Format.TXT, acceleration: Acceleration = Acceleration.AUTO, qnn: QnnOptions = QnnOptions(), options: RecognitionOptions = RecognitionOptions(), cacheDir: File? = null, profileDir: File? = null, callback: Callback): String {
        require(input.isFile && model.isFile && threads in 1..64)
        require(language in languages(engine))
        require(engine == Engine.WHISPER || tokens?.isFile == true)
        require(engine != Engine.WHISPER_ONNX || File(model.parentFile, "decoder.onnx").isFile)
        require(acceleration !in listOf(Acceleration.QNN_HTP,Acceleration.QNN_GPU) || engine != Engine.WHISPER) { "QNN requires an ONNX engine" }
        require(acceleration != Acceleration.VULKAN || engine == Engine.WHISPER) { "Vulkan requires Whisper" }
        System.loadLibrary("convertit_audio_core")
        val task = worker.submit<String> {
            idleRelease?.cancel(false)
            idleRelease = null
            val reusable = options.reuseSession && profileDir == null && acceleration != Acceleration.VULKAN
            var succeeded = false
            try {
                check(callback.keepGoing()) { "Recognition cancelled" }
                val text = transcribeNative(input.absolutePath, model.absolutePath,
                    tokens?.absolutePath.orEmpty(), engine.ordinal, language.ordinal,
                    threads, format.ordinal, acceleration.ordinal, qnn.nativeFlags(acceleration), options.chunkSeconds, options.skipQuietChunks, reusable, options.whisperTimestamps && engine == Engine.WHISPER_ONNX, options.rangeStartMs, options.rangeEndMs, cacheDir?.absolutePath.orEmpty(), profileDir?.absolutePath.orEmpty(), callback)
                succeeded = true
                text
            } finally {
                if (succeeded && reusable) idleRelease = worker.schedule({ releaseOnWorker(); idleRelease = null },30,TimeUnit.SECONDS)
                else releaseOnWorker()
            }
        }
        // Never allow cancellation of the caller to release the model lease while native work is active.
        var interrupted = false
        try {
            while (true) {
                try { return task.get() }
                catch (_: InterruptedException) { interrupted = true }
                catch (e: ExecutionException) { throw (e.cause ?: e) }
            }
        } finally { if (interrupted) Thread.currentThread().interrupt() }
    }
}
