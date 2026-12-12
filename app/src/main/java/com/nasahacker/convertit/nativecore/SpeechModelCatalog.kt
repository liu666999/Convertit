package com.nasahacker.convertit.nativecore

/** Pinned upstream artifacts. Exact sizes cross-checked with the published mirror manifest;
 * SHA-256 checked against upstream file metadata. No implicit download. */
object SpeechModelCatalog {
    data class Preset(val id: String, val label: String, val source: SpeechModels.RemoteSource)
    private const val ROOT = "https://huggingface.co/ggerganov/whisper.cpp/resolve/fb5ed9369c26eaf08392504d8446da431e0fffb9/"
    private fun preset(id: String, label: String, bytes: Long, sha: String) =
        Preset("whisper-$id", label, SpeechModels.RemoteSource(ROOT + "ggml-$id.bin",bytes,sha))
    val whisper = listOf(
        preset("tiny","Tiny · 77.7 MB · 轻量",77691713L,"be07e048e1e599ad46341c8d2a135645097a538221678b7acdd1b1919c6e1b21"),
        preset("base","Base · 148 MB · 均衡",147951465L,"60ed5bc3dd14eea856493d334349b405782ddcaf0028d4b5df4088345fba2efe"),
        preset("small","Small · 488 MB · 较高精度",487601967L,"1be3a9b2063867b937e64e2ec7483364a79917e157fa98c5d94b5c1fffea987b")
    )
}
