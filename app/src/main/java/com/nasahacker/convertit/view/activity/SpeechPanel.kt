package com.nasahacker.convertit.view.activity

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.nasahacker.convertit.nativecore.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SpeechPanel() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var source by rememberSaveable { mutableStateOf<Uri?>(null) }
    var engine by rememberSaveable { mutableStateOf(SpeechCore.Engine.WHISPER) }
    var backends by remember { mutableStateOf(emptyList<SpeechCore.Acceleration>()) }
    var acceleration by rememberSaveable { mutableStateOf(SpeechCore.Acceleration.AUTO) }
    LaunchedEffect(engine) { backends = withContext(Dispatchers.IO) { if (engine == SpeechCore.Engine.SHERPA) runCatching { QnnRuntime.initialize(context) }; SpeechCore.available(engine) }; if (acceleration !in backends) acceleration = SpeechCore.Acceleration.AUTO }
    var language by rememberSaveable { mutableStateOf(SpeechCore.Language.AUTO) }
    var format by rememberSaveable { mutableStateOf(SpeechCore.Format.TXT) }
    var modelId by rememberSaveable { mutableStateOf("") }
    var models by remember { mutableStateOf(emptyList<String>()) }
    var threads by rememberSaveable { mutableStateOf("4") }
    var result by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    val jobs by TaskCenter.jobs.collectAsState()
    val task = jobs.lastOrNull { it.kind == "识别" && !it.finished }
    val transcripts = jobs.filter { it.kind == "识别" && it.output?.format != null }
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    val latest = transcripts.firstOrNull { it.id == selectedId } ?: transcripts.lastOrNull()
    var exporting by remember { mutableStateOf(false) }
    var resultFormat by remember { mutableStateOf(SpeechCore.Format.TXT) }
    val busy = task != null || exporting
    var revision by remember { mutableStateOf(0) }
    val downloaded = jobs.filter { it.kind == "模型下载" && it.finished }.map { it.id }
    LaunchedEffect(engine, revision, downloaded) {
        models = withContext(Dispatchers.IO) {
            SpeechModels.list(context).filter { runCatching { SpeechModels.open(context, it, engine) }.isSuccess }
        }
        if (modelId !in models) modelId = models.firstOrNull().orEmpty()
    }
    LaunchedEffect(latest?.id) {
        result = ""
        latest?.let { job ->
            try {
                result = withContext(Dispatchers.IO) { TaskCenter.readTranscript(job.id) }
                resultFormat = job.output!!.format!!
            } catch (e: Exception) { status = e.message ?: "读取失败" }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) { runCatching { context.contentResolver.takePersistableUriPermission(it, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }; source = it } }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val snapshot = result
            val outputFormat = resultFormat
            exporting = true
            scope.launch {
                try {
                    val output = withContext(Dispatchers.IO) {
                        SpeechTask.export(context, snapshot, uri, "transcript", outputFormat)
                    }
                    status = "已导出：$output"
                } catch (e: Exception) { status = e.message ?: "导出失败" }
                finally { exporting = false }
            }
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(enabled = !busy, onClick = { picker.launch(arrayOf("audio/*", "application/octet-stream")) }) { Text("选择音频") }
        Text(source?.lastPathSegment ?: "尚未选择音频")
        Choice("识别引擎", SpeechCore.Engine.values().toList(), engine, !busy) { engine = it; acceleration = SpeechCore.Acceleration.AUTO }
        ModelImportPanel(engine, !busy) { revision++ }
        ModelDownloadPanel(engine, modelId, !busy) { revision++ }
        if (models.isEmpty()) Text("当前引擎没有已安装模型，请先导入模型")
        else Choice("模型", models, modelId, !busy) { modelId = it }
        Choice("推理后端", backends, acceleration, !busy) { acceleration = it }
        Text(if (backends.isEmpty()) "当前原生识别引擎不可用" else "检测到的后端：${backends.joinToString()}")
        if (acceleration in listOf(SpeechCore.Acceleration.QNN_HTP,SpeechCore.Acceleration.QNN_GPU)) Text("实验 QNN：模型须兼容所选执行提供程序，不会自动回退 CPU。")
        Choice("语言", SpeechCore.Language.values().toList(), language, !busy) { language = it }
        Choice("输出格式", SpeechCore.Format.values().toList(), format, !busy) { format = it }
        OutlinedTextField(threads, { threads = it }, label = { Text("推理线程（1–64）") }, enabled = !busy)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = !busy && acceleration in backends && source != null && modelId.isNotBlank() && (threads.toIntOrNull() ?: 0) in 1..64, onClick = {
                val job = SpeechTask(context, SpeechRequest(source!!, modelId, engine, language, threads.toInt(), format, acceleration))
                val selectedFormat = format
                TaskCenter.submit("识别", modelId, job::cancel) { report ->
                    val text = job.run { p -> report(p.phase.name + " " + p.processedMs / 1000 + "s" + (p.backend?.let { " · 初始化路径 $it" } ?: "")) }
                    TaskCenter.Output(text, selectedFormat)
                }
            }) { Text("开始识别") }
            OutlinedButton(enabled = task != null, onClick = { task?.let { TaskCenter.cancel(it.id) } }) { Text("取消") }
        }
        if (task != null) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        Text(task?.status ?: status.ifBlank { jobs.lastOrNull { it.kind == "识别" }?.status.orEmpty() })
        if (transcripts.isNotEmpty()) Choice("历史结果", transcripts.map { it.id }, latest?.id.orEmpty(), !busy) { selectedId = it }
        OutlinedTextField(result, { result = it }, modifier = Modifier.fillMaxWidth().heightIn(min = 180.dp), label = { Text("识别结果（可编辑）") }, enabled = !busy)
        OutlinedButton(enabled = !busy && latest != null, onClick = {
            val id = latest!!.id; val snapshot = result
            scope.launch { try { withContext(Dispatchers.IO) { TaskCenter.saveTranscript(id,snapshot) }; status = "已保存修改" } catch (e: Exception) { status = e.message ?: "保存失败" } }
        }) { Text("保存修改") }
        Button(enabled = !busy && result.isNotBlank(), onClick = { folder.launch(null) }) { Text("导出 " + resultFormat.name) }
    }
}

@Composable
private fun <T> Choice(label: String, options: List<T>, selected: T, enabled: Boolean, change: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(enabled = enabled, onClick = { expanded = true }) { Text("$label：$selected") }
        DropdownMenu(expanded, { expanded = false }) {
            options.forEach { value -> DropdownMenuItem(text = { Text(value.toString()) }, onClick = { change(value); expanded = false }) }
        }
    }
}
