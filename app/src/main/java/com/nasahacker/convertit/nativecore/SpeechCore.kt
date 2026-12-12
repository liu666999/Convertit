package com.nasahacker.convertit.nativecore

import java.io.File

object SpeechCore {
    enum class Engine { WHISPER, SHERPA }
    enum class Language { AUTO, CHINESE, ENGLISH }
    enum class Format { TXT, SRT, VTT }
    interface Callback {
        fun keepGoing(): Boolean
        fun onProgress(processedMs: Long)
    }
    @JvmStatic private external fun transcribeNative(
        input: String, model: String, tokens: String, engine: Int,
        language: Int, threads: Int, format: Int, callback: Callback
    ): String

    /** Blocking offline recognition; invoke on an IO worker. */
    fun transcribe(input: File, model: File, tokens: File?, engine: Engine,
        language: Language = Language.AUTO, threads: Int = 4,
        format: Format = Format.TXT, callback: Callback): String {
        require(input.isFile && model.isFile && threads in 1..64)
        require(engine != Engine.SHERPA || tokens?.isFile == true)
        System.loadLibrary("convertit_audio_core")
        return transcribeNative(input.absolutePath, model.absolutePath,
            tokens?.absolutePath.orEmpty(), engine.ordinal, language.ordinal,
            threads, format.ordinal, callback)
    }
}
