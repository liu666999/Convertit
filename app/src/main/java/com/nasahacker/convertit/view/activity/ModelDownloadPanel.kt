package com.nasahacker.convertit.view.activity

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
internal fun ModelDownloadPanel(engine: SpeechCore.Engine, selected: String, enabled: Boolean, changed: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var dialog by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val jobs by TaskCenter.jobs.collectAsState()
    val pending = jobs.lastOrNull { it.kind == "模型下载" && !it.finished }
    var status by remember { mutableStateOf("") }
    var id by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var size by remember { mutableStateOf("") }
    var hash by remember { mutableStateOf("") }
    var tokenUrl by remember { mutableStateOf("") }
    var tokenSize by remember { mutableStateOf("") }
    var tokenHash by remember { mutableStateOf("") }
    var decoderUrl by remember { mutableStateOf("") }
    var decoderSize by remember { mutableStateOf("") }
    var decoderHash by remember { mutableStateOf("") }
    var fraction by remember { mutableStateOf(0f) }
    val cancelled = remember { AtomicBoolean(false) }
    DisposableEffect(Unit) { onDispose { cancelled.set(true) } }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(enabled = enabled && !busy && pending == null, onClick = { dialog = true }) { Text("下载模型") }
        OutlinedButton(enabled = enabled && !busy && selected.isNotBlank(), onClick = { confirmDelete = true }) { Text("删除模型") }
    }
    if (status.isNotBlank()) Text(status)
    jobs.lastOrNull { it.kind == "模型下载" && it.finished }?.let { Text(it.title + " · " + it.status,style = MaterialTheme.typography.bodySmall) }
    pending?.let { job -> Row { Text(job.title + " · " + job.status,Modifier.weight(1f)); TextButton(onClick = { TaskCenter.cancel(job.id) }) { Text("取消") } } }
    if (confirmDelete) AlertDialog(onDismissRequest = { confirmDelete = false },
        title = { Text("删除模型") }, text = { Text("确定删除 $selected？") },
        confirmButton = { TextButton(onClick = {
            val target = selected
            confirmDelete = false
            busy = true
            scope.launch {
                try {
                    val ok = withContext(Dispatchers.IO) { SpeechModels.delete(context, target) }
                    status = if (ok) "模型已删除" else "删除失败"
                    changed()
                } catch (e: Exception) { status = e.message ?: "删除失败" }
                finally { busy = false }
            }
        }) { Text("删除") } }, dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("取消") } })
    if (dialog) {
        val sherpa = engine != SpeechCore.Engine.WHISPER
        val whisperOnnx = engine == SpeechCore.Engine.WHISPER_ONNX
        fun valid(u: String, n: String, h: String) = u.startsWith("https://") &&
            (n.toLongOrNull() ?: 0L) > 0 && h.matches(Regex("[0-9a-fA-F]{64}"))
        val ready = id.matches(Regex("[A-Za-z0-9_-]{1,80}")) && valid(url,size,hash) &&
            (!sherpa || valid(tokenUrl,tokenSize,tokenHash)) && (!whisperOnnx || valid(decoderUrl,decoderSize,decoderHash))
        AlertDialog(onDismissRequest = { if (!busy) dialog = false },
            title = { Text("下载 " + engine.name + " 模型") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    run {
                        Text(if (whisperOnnx) "Whisper-ONNX：一键下载或填写自定义模型的三个文件及可信校验值" else if (sherpa) "SenseVoice 多语言模型预设" else "Whisper 多语言模型预设")
                        if (whisperOnnx) SpeechModelCatalog.whisperOnnx.forEach { preset ->
                            Button(enabled = !busy && pending == null,onClick = {
                                val stop = AtomicBoolean(false)
                                val app = context.applicationContext
                                TaskCenter.submit("模型下载",preset.id,{stop.set(true)}) { report ->
                                    report("读取固定版本元数据")
                                    val files = SpeechModelCatalog.resolve(preset)
                                    var last = 0L
                                    SpeechModels.download(app,preset.id,SpeechCore.Engine.WHISPER_ONNX,files.encoder,files.tokens,{ !stop.get() },files.decoder) { part,n,total ->
                                        val now = android.os.SystemClock.elapsedRealtime()
                                        if (now-last >= 250 || n == total) {
                                            last = now
                                            report("$part: ${(n.toDouble()/total*100).toInt()}%")
                                        }
                                    }
                                    TaskCenter.Output("模型已安装：" + preset.id)
                                }
                                dialog = false
                                status = "已加入任务队列"
                            }) { Text("一键下载 " + preset.label) }
                        }
                        (if (whisperOnnx) emptyList() else if (sherpa) SpeechModelCatalog.sherpa else SpeechModelCatalog.whisper).forEach { preset ->
                            OutlinedButton(enabled = !busy, onClick = {
                                id = preset.id
                                url = preset.source.url
                                size = preset.source.bytes.toString()
                                hash = preset.source.sha256
                                tokenUrl = preset.tokens?.url.orEmpty()
                                tokenSize = preset.tokens?.bytes?.toString().orEmpty()
                                tokenHash = preset.tokens?.sha256.orEmpty()
                            }) { Text(preset.label) }
                        }
                        Text("固定上游模型版本，下载后验证字节数与 SHA-256。")
                    }
                    OutlinedTextField(id, { id = it }, label = { Text("模型标识") }, enabled = !busy)
                    OutlinedTextField(url, { url = it }, label = { Text("HTTPS 模型地址") }, enabled = !busy)
                    OutlinedTextField(size, { size = it }, label = { Text("预期字节数") }, enabled = !busy)
                    OutlinedTextField(hash, { hash = it }, label = { Text("可信 SHA256") }, enabled = !busy)
                    if (sherpa) {
                        OutlinedTextField(tokenUrl, { tokenUrl = it }, label = { Text("词表 HTTPS 地址") }, enabled = !busy)
                        OutlinedTextField(tokenSize, { tokenSize = it }, label = { Text("词表字节数") }, enabled = !busy)
                        OutlinedTextField(tokenHash, { tokenHash = it }, label = { Text("词表 SHA256") }, enabled = !busy)
                    }
                    if (whisperOnnx) {
                        OutlinedTextField(decoderUrl,{ decoderUrl = it },label = { Text("解码器 HTTPS 地址") },enabled = !busy)
                        OutlinedTextField(decoderSize,{ decoderSize = it },label = { Text("解码器字节数") },enabled = !busy)
                        OutlinedTextField(decoderHash,{ decoderHash = it },label = { Text("解码器 SHA256") },enabled = !busy)
                    }
                    if (busy) { LinearProgressIndicator(progress = { fraction }); Text(status) }
                }
            }, confirmButton = { TextButton(enabled = ready && !busy, onClick = {
                val model = SpeechModels.RemoteSource(url,size.toLong(),hash)
                val tokens = if (sherpa) SpeechModels.RemoteSource(tokenUrl,tokenSize.toLong(),tokenHash) else null
                val decoder = if (whisperOnnx) SpeechModels.RemoteSource(decoderUrl,decoderSize.toLong(),decoderHash) else null
                val target = id
                val stop = AtomicBoolean(false)
                val app = context.applicationContext
                TaskCenter.submit("模型下载",target,{ stop.set(true) }) { report ->
                    var last = 0L
                    SpeechModels.download(app,target,engine,model,tokens,{ !stop.get() },decoder) { part,n,total ->
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now-last >= 250 || n == total) {
                            last = now
                            report("$part: ${(n.toDouble()/total*100).toInt()}%")
                        }
                    }
                    TaskCenter.Output("模型已安装：$target")
                }
                dialog = false
                status = "已加入任务队列"
            }) { Text("下载并安装") } }, dismissButton = {
                TextButton(onClick = { if (busy) cancelled.set(true) else dialog = false }) { Text("取消") }
            })
    }
}
