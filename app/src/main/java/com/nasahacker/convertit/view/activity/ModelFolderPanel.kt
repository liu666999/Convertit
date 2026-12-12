package com.nasahacker.convertit.view.activity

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
internal fun ModelFolderPanel(engine: SpeechCore.Engine,enabled: Boolean,changed: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var candidates by remember { mutableStateOf(emptyList<SpeechFolderImport.Candidate>()) }
    var selected by remember { mutableStateOf<SpeechFolderImport.Candidate?>(null) }
    var id by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val stop = remember { AtomicBoolean(false) }
    DisposableEffect(Unit) { onDispose { stop.set(true) } }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if(uri != null) {
            busy = true
            stop.set(false)
            scope.launch {
                try {
                    val found = withContext(Dispatchers.IO) { SpeechFolderImport.scan(context,uri,engine) }
                    if (!stop.get()) {
                        candidates = found
                        selected = found.firstOrNull()
                        id = selected?.label?.substringBeforeLast('.')?.replace(Regex("[^A-Za-z0-9_-]"),"_")?.take(80).orEmpty()
                        status = if(found.isEmpty()) "目录中未发现匹配当前引擎的完整模型" else "发现 ${found.size} 套模型"
                    }
                } catch(e: Exception) { status = e.message ?: "目录读取失败" }
                finally { busy = false }
            }
        }
    }
    OutlinedButton(enabled = enabled && !busy,onClick = { picker.launch(null) },modifier = Modifier.fillMaxWidth()) { Text("从公共目录导入模型") }
    if(candidates.isNotEmpty() && selected != null) AlertDialog(onDismissRequest = { candidates = emptyList(); selected = null },
        title = { Text("选择目录中的模型") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ParameterChoice("模型文件",candidates,selected!!,!busy,display = { it.label }) { selected = it; id = it.label.substringBeforeLast('.').replace(Regex("[^A-Za-z0-9_-]"),"_").take(80) }
            OutlinedTextField(id,{id = it},label = { Text("模型标识") },singleLine = true)
            Text("仅导入可信模型，自动计算 SHA-256。文件复制至应用模型目录，原公共目录不会改变。")
        } },confirmButton = { TextButton(enabled = !busy && id.matches(Regex("[A-Za-z0-9_-]{1,80}")),onClick = {
            val candidate = selected!!
            val target = id
            val selectedEngine = engine
            candidates = emptyList(); selected = null; busy = true; stop.set(false)
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        SpeechModels.install(context,target,selectedEngine,SpeechModels.Source(candidate.model),
                            candidate.tokens?.let { SpeechModels.Source(it) },candidate.decoder?.let { SpeechModels.Source(it) }) { !stop.get() }
                    }
                    status = "目录模型导入完成"
                    changed()
                } catch(e: Exception) { status = e.message ?: "导入失败" }
                finally { busy = false }
            }
        }) { Text("导入") } },dismissButton = { TextButton(onClick = { candidates = emptyList(); selected = null }) { Text("取消") } })
    if(busy) { LinearProgressIndicator(Modifier.fillMaxWidth()); TextButton(onClick = { stop.set(true) }) { Text("取消导入") } }
    if(status.isNotBlank()) Text(status)
}
