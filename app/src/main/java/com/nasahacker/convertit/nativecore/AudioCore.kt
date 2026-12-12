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

    fun detect(input: InputStream): Codec {
        val header = ByteArray(10)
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
            starts(byteArrayOf(2) + "#!SILK_V3".toByteArray()) -> Codec.TENCENT_SILK
            starts("#!SILK_V3".toByteArray()) -> Codec.SILK
            starts("#!AMR-WB\n".toByteArray()) -> Codec.AMR_WB
            starts("#!AMR\n".toByteArray()) -> Codec.AMR_NB
            else -> Codec.UNKNOWN
        }
    }
}
