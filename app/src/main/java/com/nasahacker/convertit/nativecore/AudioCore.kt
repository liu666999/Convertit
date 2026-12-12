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

    enum class MergeFormat(val nativeId: Int) { WAV(0), FLAC(1), MP3(2), AAC(3), M4A(4), OGG(5), OPUS(6) }

    @JvmStatic private external fun concatenateNative(
        inputs: Array<String>, output: String, rate: Int, channels: Int,
        depth: Int, gapMs: Int, format: Int, bitrate: Int, compression: Int, quality: Int, mp3Mode: Int, vbr: Int, aacQuality: Int, callback: ConcatenationCallback
    ): String

    enum class Resampling { FAST, STANDARD, HIGH, ULTRA }
    enum class Mp3Mode { CBR, VBR, ABR }
    data class ConvertOptions(val quality: Resampling = Resampling.STANDARD,
        val mp3Mode: Mp3Mode = Mp3Mode.CBR, val vbr: Int = 2,
        val metadata: Boolean = false, val covers: Boolean = false, val aacQuality: Int = 0,
        val tags: Map<String,String> = emptyMap(), val cover: Cover? = null)
    data class Cover(val bytes: ByteArray, val codec: String, val width: Int, val height: Int)
    @JvmStatic private external fun inspectNative(input: String): String
    fun inspect(input: java.io.File): String { check(loaded); return inspectNative(input.absolutePath) }

    @JvmStatic private external fun convertNative(
        inputs: Array<String>, output: String, rate: Int, channels: Int,
        depth: Int, gapMs: Int, format: Int, bitrate: Int, compression: Int, quality: Int, mp3Mode: Int, vbr: Int, metadata: Boolean, covers: Boolean, aacQuality: Int, tags: Array<String>, cover: ByteArray, coverCodec: String, coverWidth: Int, coverHeight: Int, callback: ConcatenationCallback
    ): String

    fun convert(input: java.io.File, output: java.io.File, rate: Int, channels: Int,
        depth: Int, format: MergeFormat, bitrate: Int, compression: Int, options: ConvertOptions = ConvertOptions(), callback: ConcatenationCallback): java.io.File {
        require(options.vbr in 0..9 && options.aacQuality in 0..5)
        require(options.aacQuality == 0 || format in setOf(MergeFormat.AAC, MergeFormat.M4A))
        check(loaded) { "Native audio core unavailable" }
        require(input.isFile && (rate == 0 || rate in 8000..768000) && channels in 0..8)
        require(depth in setOf(0,16,24,32,132,164) && bitrate in 1..1000 && compression in 0..8)
        require(format != MergeFormat.FLAC || depth in setOf(0,16,24,32))
        require(format in setOf(MergeFormat.WAV,MergeFormat.FLAC) || channels <= 2)
        return java.io.File(convertNative(arrayOf(input.absolutePath),output.absolutePath,rate,channels,depth,0,format.nativeId,bitrate,compression,options.quality.ordinal,options.mp3Mode.ordinal,options.vbr,options.metadata,options.covers,options.aacQuality,options.tags.flatMap { listOf(it.key,it.value) }.toTypedArray(),options.cover?.bytes ?: ByteArray(0),options.cover?.codec.orEmpty(),options.cover?.width ?: 0,options.cover?.height ?: 0,callback))
    }

    /** Blocking operation: invoke on a worker thread. Returns the actual unique output path. */
    fun concatenate(
        inputs: List<java.io.File>, output: java.io.File, rate: Int = 48000,
        channels: Int = 2, depth: Int = 24, gapMs: Int = 0,
        format: MergeFormat = MergeFormat.WAV, bitrate: Int = 192, compression: Int = 5,
        options: ConvertOptions = ConvertOptions(), callback: ConcatenationCallback
    ): java.io.File {
        check(loaded) { "Native audio core unavailable" }
        require(inputs.size in 2..1000)
        require(options.vbr in 0..9 && options.aacQuality in 0..5)
        require(options.aacQuality == 0 || format in setOf(MergeFormat.AAC,MergeFormat.M4A))
        require(rate in 8000..768000 && channels in 1..8 && gapMs in 0..60000)
        require(depth in setOf(16, 24, 32, 132, 164))
        require(bitrate in 1..1000 && compression in 0..8)
        require(format != MergeFormat.FLAC || depth in setOf(16, 24, 32))
        require(format in setOf(MergeFormat.WAV, MergeFormat.FLAC) || channels <= 2)
        return java.io.File(concatenateNative(inputs.map { it.absolutePath }.toTypedArray(),
            output.absolutePath, rate, channels, depth, gapMs, format.nativeId, bitrate, compression, options.quality.ordinal, options.mp3Mode.ordinal, options.vbr, options.aacQuality, callback))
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
