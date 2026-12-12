package com.nasahacker.convertit.nativecore

/** Pinned upstream artifacts. Exact sizes cross-checked with the published mirror manifest;
 * SHA-256 checked against upstream file metadata. No implicit download. */
object SpeechModelCatalog {
    data class Preset(val id: String, val label: String, val source: SpeechModels.RemoteSource, val tokens: SpeechModels.RemoteSource? = null)
    data class OnnxPreset(val id: String,val label: String,val repository: String,val revision: String,val stem: String)
    val whisperOnnx = listOf(
        OnnxPreset("whisper-onnx-tiny-int8","Tiny INT8 · 多语言 · 约 104 MB","csukuangfj/sherpa-onnx-whisper-tiny","65176e2deb88badc814a94058666cadccc29b61c","tiny")
    )
    data class OnnxFiles(val encoder: SpeechModels.RemoteSource,val decoder: SpeechModels.RemoteSource,val tokens: SpeechModels.RemoteSource)
    /** Use the official, immutable HF tree revision. LFS SHA-256 for ONNX, Git blob ID for the ordinary token file. */
    fun resolve(preset: OnnxPreset): OnnxFiles {
        val root = "https://huggingface.co"
        val connection = java.net.URL("$root/api/models/${preset.repository}/tree/${preset.revision}").openConnection() as javax.net.ssl.HttpsURLConnection
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 15000
        connection.readTimeout = 15000
        try {
            check(connection.responseCode == 200) { "Model metadata HTTP " + connection.responseCode }
            val json = connection.inputStream.use { input ->
                val bytes = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while(true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    check(bytes.size() + n <= 1024*1024) { "Metadata too large" }
                    bytes.write(buffer,0,n)
                }
                org.json.JSONArray(bytes.toString("UTF-8"))
            }
            fun file(name: String, lfsRequired: Boolean): SpeechModels.RemoteSource {
                val entry = (0 until json.length()).map { json.getJSONObject(it) }.firstOrNull { it.optString("path")==name && it.optString("type")=="file" }
                    ?: error("Missing upstream file: $name")
                val bytes = entry.getLong("size")
                val lfs = entry.optJSONObject("lfs")
                val url = "$root/${preset.repository}/resolve/${preset.revision}/$name"
                if (lfs != null) {
                    val hash = lfs.getString("oid")
                    require(hash.matches(Regex("[a-fA-F0-9]{64}")) && bytes == lfs.getLong("size") && bytes > 0)
                    return SpeechModels.RemoteSource(url,bytes,hash)
                }
                require(!lfsRequired && bytes in 1L..(64L*1024*1024))
                val git = entry.getString("oid")
                require(git.matches(Regex("[a-fA-F0-9]{40}")))
                return SpeechModels.RemoteSource(url,bytes,"",git)
            }
            return OnnxFiles(file("${preset.stem}-encoder.int8.onnx",true),file("${preset.stem}-decoder.int8.onnx",true),file("${preset.stem}-tokens.txt",false))
        } finally { connection.disconnect() }
    }
    private const val ROOT = "https://huggingface.co/ggerganov/whisper.cpp/resolve/fb5ed9369c26eaf08392504d8446da431e0fffb9/"
    private fun preset(id: String, label: String, bytes: Long, sha: String) =
        Preset("whisper-$id", label, SpeechModels.RemoteSource(ROOT + "ggml-$id.bin",bytes,sha))
    val whisper = listOf(
        preset("tiny","Tiny · 77.7 MB · 轻量",77691713L,"be07e048e1e599ad46341c8d2a135645097a538221678b7acdd1b1919c6e1b21"),
        preset("base","Base · 148 MB · 均衡",147951465L,"60ed5bc3dd14eea856493d334349b405782ddcaf0028d4b5df4088345fba2efe"),
        preset("small","Small · 488 MB · 较高精度",487601967L,"1be3a9b2063867b937e64e2ec7483364a79917e157fa98c5d94b5c1fffea987b")
    )
    private const val SENSE = "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/6a65851692da9706cbddfac66ea9b96ebb1dee21/"
    // Model digest from upstream pointer; exact sizes and token digest from praxis-app/praxis-models manifest.
    val sherpa = listOf(Preset("sensevoice-int8", "SenseVoice INT8 · 239 MB · 中英日韩粤",
        SpeechModels.RemoteSource(SENSE+"model.int8.onnx",239233841L,"c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51"),
        SpeechModels.RemoteSource(SENSE+"tokens.txt",315894L,"f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc")))
}
