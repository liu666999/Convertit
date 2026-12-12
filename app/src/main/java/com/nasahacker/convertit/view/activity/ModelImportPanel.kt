package com.nasahacker.convertit.view.activity

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.nasahacker.convertit.nativecore.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

@Composable
internal fun ModelImportPanel(engine: SpeechCore.Engine, enabled: Boolean, installed: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var verify by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var id by remember { mutableStateOf("") }
    var model by remember { mutableStateOf<Uri?>(null) }
    var tokens by remember { mutableStateOf<Uri?>(null) }
    var decoder by remember { mutableStateOf<Uri?>(null) }
    var decoderSize by remember { mutableStateOf("") }
    var decoderHash by remember { mutableStateOf("") }
    var size by remember { mutableStateOf("") }
    var hash by remember { mutableStateOf("") }
    var tokenSize by remember { mutableStateOf("") }
    var tokenHash by remember { mutableStateOf("") }
    val cancel = remember { AtomicBoolean(false) }
    DisposableEffect(Unit) { onDispose { cancel.set(true) } }
    val modelPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            model = uri
            size = ""; hash = ""
            if (id.isBlank()) {
                val fileName = runCatching { context.contentResolver.query(uri,arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),null,null,null)?.use { if(it.moveToFirst()) it.getString(0) else null } }.getOrNull()
                id = (fileName ?: "local-model").substringBeforeLast('.').replace(Regex("[^A-Za-z0-9_-]"),"_").take(80).ifBlank { "local-model" }
            }
        }
    }
    val decoderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) { decoder = it; decoderSize = ""; decoderHash = "" } }
    val tokenPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) { tokens = it; tokenSize = ""; tokenHash = "" } }
    OutlinedButton(enabled = enabled && !busy, onClick = { open = true }) { Text("导入离线模型") }
    if (status.isNotBlank()) Text(status)
    if (open) {
        val sherpa = engine != SpeechCore.Engine.WHISPER
        val whisperOnnx = engine == SpeechCore.Engine.WHISPER_ONNX
        fun validFile(uri: Uri?, bytes: String, digest: String) = uri != null &&
            (!verify || ((bytes.toLongOrNull() ?: 0L)>0 && digest.matches(Regex("[0-9a-fA-F]{64}"))))
        val ready = id.matches(Regex("[A-Za-z0-9_-]{1,80}")) && validFile(model,size,hash) &&
            (!sherpa || validFile(tokens,tokenSize,tokenHash)) && (!whisperOnnx || validFile(decoder,decoderSize,decoderHash))
        AlertDialog(onDismissRequest = { if (!busy) open = false },
            title = { Text("安装 " + engine.name + " 模型") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(id, { id = it }, label = { Text("模型标识") }, enabled = !busy)
                    OutlinedButton(enabled = !busy, onClick = { modelPicker.launch(arrayOf("*/*")) }) { Text(model?.lastPathSegment ?: if (whisperOnnx) "选择 encoder.onnx" else "选择模型文件") }
                    Row { Checkbox(verify,{verify = it},enabled = !busy); Text("核对可信来源的大小及 SHA-256") }
                    if (verify) {
                        OutlinedTextField(size, { size = it }, label = { Text("预期字节数") }, enabled = !busy)
                        OutlinedTextField(hash, { hash = it }, label = { Text("可信来源 SHA256") }, enabled = !busy)
                    } else Text("仅导入你信任的本地模型。软件自动计算指纹，但不能证明来源可信。")
                    if (sherpa) {
                        OutlinedButton(enabled = !busy, onClick = { tokenPicker.launch(arrayOf("*/*")) }) { Text(tokens?.lastPathSegment ?: "选择 tokens.txt") }
                        if (verify) {
                            OutlinedTextField(tokenSize, { tokenSize = it }, label = { Text("词表字节数") }, enabled = !busy)
                            OutlinedTextField(tokenHash, { tokenHash = it }, label = { Text("词表 SHA256") }, enabled = !busy)
                        }
                    }
                    if (whisperOnnx) {
                        Text("使用 Sherpa-ONNX 导出的同一套编码器、解码器及词表。")
                        OutlinedButton(enabled = !busy,onClick = { decoderPicker.launch(arrayOf("*/*")) }) { Text(decoder?.lastPathSegment ?: "选择 decoder.onnx") }
                        if (verify) {
                            OutlinedTextField(decoderSize,{ decoderSize = it },label = { Text("解码器字节数") },enabled = !busy)
                            OutlinedTextField(decoderHash,{ decoderHash = it },label = { Text("解码器 SHA256") },enabled = !busy)
                        }
                    }
                    if (busy) LinearProgressIndicator()
                }
            },
            confirmButton = { TextButton(enabled = ready && !busy, onClick = {
                fun source(uri: Uri,bytes: String,digest: String) = if (verify) SpeechModels.Source(uri,bytes.toLong(),digest) else SpeechModels.Source(uri)
                val modelSource = source(model!!,size,hash)
                val tokenSource = if (sherpa) source(tokens!!,tokenSize,tokenHash) else null
                val decoderSource = if (whisperOnnx) source(decoder!!,decoderSize,decoderHash) else null
                val modelId = id
                cancel.set(false)
                busy = true
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            SpeechModels.install(context, modelId, engine, modelSource, tokenSource, decoderSource) { !cancel.get() }
                        }
                        status = "模型安装完成"
                        open = false
                        installed()
                    } catch (e: Exception) { status = e.message ?: "安装失败" }
                    finally { busy = false }
                }
            }) { Text(if (verify) "校验并安装" else "导入并计算指纹") } },
            dismissButton = { TextButton(onClick = { if (busy) cancel.set(true) else open = false }) { Text("取消") } })
    }
}
