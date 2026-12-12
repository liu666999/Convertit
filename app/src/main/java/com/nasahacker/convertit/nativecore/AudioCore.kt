package com.nasahacker.convertit.nativecore

import java.io.InputStream

object AudioCore {
    enum class Codec { UNKNOWN, TENCENT_SILK, SILK, AMR_NB, AMR_WB }

    private val loaded by lazy {
        try {
            System.loadLibrary("convertit_audio_core")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    @JvmStatic private external fun detectHeader(header: ByteArray): Int

    @JvmStatic private external fun decodeSilkNative(input: String, output: String): Int

    fun decodeSilk(input: java.io.File, output: java.io.File): Int {
        if (!loaded) return -5
        return try { decodeSilkNative(input.absolutePath, output.absolutePath) }
        catch (_: UnsatisfiedLinkError) { -5 }
    }

    interface ConcatenationCallback {
        fun keepGoing(): Boolean
        fun onProgress(percent: Int)
    }

    @JvmStatic private external fun concatenateWavNative(
        inputs: Array<String>, output: String, rate: Int, channels: Int,
        depth: Int, gapMs: Int, callback: ConcatenationCallback
    ): String

    /** Blocking operation: invoke on a worker thread. Returns the actual unique output path. */
    fun concatenateWav(
        inputs: List<java.io.File>, output: java.io.File, rate: Int = 48000,
        channels: Int = 2, depth: Int = 24, gapMs: Int = 0,
        callback: ConcatenationCallback
    ): java.io.File {
        check(loaded) { "Native audio core unavailable" }
        require(inputs.size in 2..1000)
        require(rate in 8000..768000 && channels in 1..8 && gapMs in 0..60000)
        require(depth in setOf(16, 24, 32, 132, 164))
        return java.io.File(concatenateWavNative(inputs.map { it.absolutePath }.toTypedArray(),
            output.absolutePath, rate, channels, depth, gapMs, callback))
    }

    fun detect(input: InputStream): Codec {
        val header = ByteArray(16)
        var count = 0
        while (count < header.size) {
            val n = input.read(header, count, header.size - count)
            if (n <= 0) break
            count += n
        }
        val bytes = header.copyOf(count)
        if (loaded) {
            try {
                return Codec.values().getOrNull(detectHeader(bytes)) ?: Codec.UNKNOWN
            } catch (_: UnsatisfiedLinkError) {
                // Keep existing application usable without the native library.
            }
        }
        fun starts(prefix: ByteArray) = bytes.size >= prefix.size &&
            prefix.indices.all { bytes[it] == prefix[it] }
        return when {
            starts("#!AMR\n".toByteArray() + byteArrayOf(2) + "#!SILK_V3".toByteArray()) || starts(byteArrayOf(2) + "#!SILK_V3".toByteArray()) -> Codec.TENCENT_SILK
            starts("#!SILK_V3".toByteArray()) -> Codec.SILK
            starts("#!AMR-WB\n".toByteArray()) -> Codec.AMR_WB
            starts("#!AMR\n".toByteArray()) -> Codec.AMR_NB
            else -> Codec.UNKNOWN
        }
    }
}
