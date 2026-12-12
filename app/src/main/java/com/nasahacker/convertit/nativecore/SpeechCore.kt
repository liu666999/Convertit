package com.nasahacker.convertit.nativecore

import java.io.File

object SpeechCore {
    enum class Engine { WHISPER, SHERPA, WHISPER_ONNX }
    enum class Acceleration { AUTO, QNN_HTP, QNN_GPU, VULKAN, CPU }
    enum class Language { AUTO, CHINESE, ENGLISH }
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
        language: Int, threads: Int, format: Int, preference: Int, policy: Int, callback: Callback
    ): String

    /** Blocking offline recognition; invoke on an IO worker. */
    fun transcribe(input: File, model: File, tokens: File?, engine: Engine,
        language: Language = Language.AUTO, threads: Int = 4,
        format: Format = Format.TXT, acceleration: Acceleration = Acceleration.AUTO, qnn: QnnOptions = QnnOptions(), callback: Callback): String {
        require(input.isFile && model.isFile && threads in 1..64)
        require(engine == Engine.WHISPER || tokens?.isFile == true)
        require(engine != Engine.WHISPER_ONNX || File(model.parentFile, "decoder.onnx").isFile)
        require(acceleration !in listOf(Acceleration.QNN_HTP,Acceleration.QNN_GPU) || engine != Engine.WHISPER) { "QNN requires an ONNX engine" }
        require(acceleration != Acceleration.VULKAN || engine == Engine.WHISPER) { "Vulkan requires Whisper" }
        System.loadLibrary("convertit_audio_core")
        return transcribeNative(input.absolutePath, model.absolutePath,
            tokens?.absolutePath.orEmpty(), engine.ordinal, language.ordinal,
            threads, format.ordinal, acceleration.ordinal, qnn.nativeFlags(acceleration), callback)
    }
}
