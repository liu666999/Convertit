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
    var status by remember { mutableStateOf("") }
    var id by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var size by remember { mutableStateOf("") }
    var hash by remember { mutableStateOf("") }
    var tokenUrl by remember { mutableStateOf("") }
    var tokenSize by remember { mutableStateOf("") }
    var tokenHash by remember { mutableStateOf("") }
    var fraction by remember { mutableStateOf(0f) }
    val cancelled = remember { AtomicBoolean(false) }
    DisposableEffect(Unit) { onDispose { cancelled.set(true) } }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(enabled = enabled && !busy, onClick = { dialog = true }) { Text("下载模型") }
        OutlinedButton(enabled = enabled && !busy && selected.isNotBlank(), onClick = { confirmDelete = true }) { Text("删除模型") }
    }
    if (status.isNotBlank()) Text(status)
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
        val sherpa = engine == SpeechCore.Engine.SHERPA
        fun valid(u: String, n: String, h: String) = u.startsWith("https://") &&
            (n.toLongOrNull() ?: 0L) > 0 && h.matches(Regex("[0-9a-fA-F]{64}"))
        val ready = id.matches(Regex("[A-Za-z0-9_-]{1,80}")) && valid(url,size,hash) &&
            (!sherpa || valid(tokenUrl,tokenSize,tokenHash))
        AlertDialog(onDismissRequest = { if (!busy) dialog = false },
            title = { Text("下载 " + engine.name + " 模型") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(id, { id = it }, label = { Text("模型标识") }, enabled = !busy)
                    OutlinedTextField(url, { url = it }, label = { Text("HTTPS 模型地址") }, enabled = !busy)
                    OutlinedTextField(size, { size = it }, label = { Text("预期字节数") }, enabled = !busy)
                    OutlinedTextField(hash, { hash = it }, label = { Text("可信 SHA256") }, enabled = !busy)
                    if (sherpa) {
                        OutlinedTextField(tokenUrl, { tokenUrl = it }, label = { Text("词表 HTTPS 地址") }, enabled = !busy)
                        OutlinedTextField(tokenSize, { tokenSize = it }, label = { Text("词表字节数") }, enabled = !busy)
                        OutlinedTextField(tokenHash, { tokenHash = it }, label = { Text("词表 SHA256") }, enabled = !busy)
                    }
                    if (busy) { LinearProgressIndicator(progress = { fraction }); Text(status) }
                }
            }, confirmButton = { TextButton(enabled = ready && !busy, onClick = {
                val model = SpeechModels.RemoteSource(url,size.toLong(),hash)
                val tokens = if (sherpa) SpeechModels.RemoteSource(tokenUrl,tokenSize.toLong(),tokenHash) else null
                val target = id
                cancelled.set(false)
                busy = true
                fraction = 0f
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            var last = 0L
                            SpeechModels.download(context,target,engine,model,tokens,{ !cancelled.get() }) { part,n,total ->
                                val now = android.os.SystemClock.elapsedRealtime()
                                if (now-last >= 200 || n == total) {
                                    last = now
                                    scope.launch {
                                        fraction = (n.toDouble()/total).toFloat().coerceIn(0f,1f)
                                        status = "$part: ${(fraction*100).toInt()}%"
                                    }
                                }
                            }
                        }
                        status = "下载并校验完成"
                        dialog = false
                        changed()
                    } catch (e: Exception) { status = e.message ?: "下载失败" }
                    finally { busy = false }
                }
            }) { Text("下载并安装") } }, dismissButton = {
                TextButton(onClick = { if (busy) cancelled.set(true) else dialog = false }) { Text("取消") }
            })
    }
}
