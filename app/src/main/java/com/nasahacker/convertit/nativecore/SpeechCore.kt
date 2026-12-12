package com.nasahacker.convertit.nativecore

import java.io.File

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
    data class RecognitionOptions(val chunkSeconds: Int = 30, val skipQuietChunks: Boolean = false) {
        init { require(chunkSeconds in 5..30) }
    }
    enum class Format { TXT, SRT, VTT }
    enum class QnnStrategy { MIXED, STRICT }
    enum class HtpPrecision { AUTO, FP16, QUANTIZED }
    enum class HtpPerformance { DEFAULT, BALANCED, BURST, SUSTAINED, POWER_SAVER }
    data class QnnOptions(val strategy: QnnStrategy = QnnStrategy.MIXED, val precision: HtpPrecision = HtpPrecision.AUTO, val performance: HtpPerformance = HtpPerformance.DEFAULT) {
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
    interface Callback {
        fun keepGoing(): Boolean
        fun onProgress(processedMs: Long)
        fun onBackend(backend: Int) {}
    }
    @JvmStatic private external fun transcribeNative(
        input: String, model: String, tokens: String, engine: Int,
        language: Int, threads: Int, format: Int, preference: Int, policy: Int, chunkSeconds: Int, skipQuietChunks: Boolean, callback: Callback
    ): String

    /** Blocking offline recognition; invoke on an IO worker. */
    fun transcribe(input: File, model: File, tokens: File?, engine: Engine,
        language: Language = Language.AUTO, threads: Int = 4,
        format: Format = Format.TXT, acceleration: Acceleration = Acceleration.AUTO, qnn: QnnOptions = QnnOptions(), options: RecognitionOptions = RecognitionOptions(), callback: Callback): String {
        require(input.isFile && model.isFile && threads in 1..64)
        require(language in languages(engine))
        require(engine == Engine.WHISPER || tokens?.isFile == true)
        require(engine != Engine.WHISPER_ONNX || File(model.parentFile, "decoder.onnx").isFile)
        require(acceleration !in listOf(Acceleration.QNN_HTP,Acceleration.QNN_GPU) || engine != Engine.WHISPER) { "QNN requires an ONNX engine" }
        require(acceleration != Acceleration.VULKAN || engine == Engine.WHISPER) { "Vulkan requires Whisper" }
        System.loadLibrary("convertit_audio_core")
        return transcribeNative(input.absolutePath, model.absolutePath,
            tokens?.absolutePath.orEmpty(), engine.ordinal, language.ordinal,
            threads, format.ordinal, acceleration.ordinal, qnn.nativeFlags(acceleration), options.chunkSeconds, options.skipQuietChunks, callback)
    }
}
