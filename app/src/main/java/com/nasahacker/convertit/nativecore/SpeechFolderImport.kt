package com.nasahacker.convertit.nativecore

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.IOException

/** SAF documents are copied to managed storage for native file access. */
object SpeechFolderImport {
    data class Candidate(val label: String,val model: Uri,val tokens: Uri? = null,val decoder: Uri? = null)
    fun scan(context: Context,tree: Uri,engine: SpeechCore.Engine): List<Candidate> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree,DocumentsContract.getTreeDocumentId(tree))
        val files = linkedMapOf<String,Uri>()
        val projection = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID,DocumentsContract.Document.COLUMN_DISPLAY_NAME,DocumentsContract.Document.COLUMN_MIME_TYPE)
        context.contentResolver.query(children,projection,null,null,null)?.use { c ->
            var count = 0
            while(c.moveToNext()) {
                require(++count <= 4096) { "目录文件过多，请选择具体模型子目录" }
                if(c.getString(2)==DocumentsContract.Document.MIME_TYPE_DIR) continue
                val name = c.getString(1) ?: continue
                if(files.containsKey(name)) throw IOException("存在重名文件：$name")
                files[name] = DocumentsContract.buildDocumentUriUsingTree(tree,c.getString(0))
            }
        } ?: throw IOException("无法读取目录")
        return when(engine) {
            SpeechCore.Engine.WHISPER -> files.filterKeys { it.endsWith(".bin",true) || it=="model" }.map { Candidate(it.key,it.value) }
            SpeechCore.Engine.SHERPA -> {
                val tokens = files["tokens.txt"] ?: return emptyList()
                files.filterKeys { it == "model" || (it.startsWith("model") && it.endsWith(".onnx")) }.map { Candidate(it.key,it.value,tokens) }
            }
            SpeechCore.Engine.WHISPER_ONNX -> {
                val candidates = mutableListOf<Candidate>()
                for((name,uri) in files) {
                    val match = Regex("""(.+)-encoder(\.int8)?\.onnx""").matchEntire(name) ?: continue
                    val stem = match.groupValues[1]
                    val suffix = match.groupValues[2]
                    val decoder = files["$stem-decoder$suffix.onnx"] ?: continue
                    val tokens = files["$stem-tokens.txt"] ?: files["tokens.txt"] ?: continue
                    candidates.add(Candidate(name,uri,tokens,decoder))
                }
                val encoder = files["model"] ?: files["encoder.onnx"]
                if(encoder != null && files["decoder.onnx"] != null && files["tokens.txt"] != null)
                    candidates.add(Candidate("encoder / decoder",encoder,files["tokens.txt"],files["decoder.onnx"]))
                candidates
            }
        }
    }
}
