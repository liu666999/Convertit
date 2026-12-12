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

@Composable
internal fun SpeechPanel() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var source by remember { mutableStateOf<Uri?>(null) }
    var engine by remember { mutableStateOf(SpeechCore.Engine.WHISPER) }
    var language by remember { mutableStateOf(SpeechCore.Language.AUTO) }
    var format by remember { mutableStateOf(SpeechCore.Format.TXT) }
    var modelId by remember { mutableStateOf("") }
    var models by remember { mutableStateOf(emptyList<String>()) }
    var threads by remember { mutableStateOf("4") }
    var result by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var task by remember { mutableStateOf<SpeechTask?>(null) }
    var exporting by remember { mutableStateOf(false) }
    var resultFormat by remember { mutableStateOf(SpeechCore.Format.TXT) }
    val busy = task != null || exporting
    var revision by remember { mutableStateOf(0) }
    LaunchedEffect(engine, revision) {
        models = withContext(Dispatchers.IO) {
            SpeechModels.list(context).filter { runCatching { SpeechModels.open(context, it, engine) }.isSuccess }
        }
        modelId = models.firstOrNull().orEmpty()
    }
    DisposableEffect(Unit) { onDispose { task?.cancel() } }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) source = it }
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
        Choice("识别引擎", SpeechCore.Engine.values().toList(), engine, !busy) { engine = it }
        ModelImportPanel(engine, !busy) { revision++ }
        ModelDownloadPanel(engine, modelId, !busy) { revision++ }
        if (models.isEmpty()) Text("当前引擎没有已安装模型，请先导入模型")
        else Choice("模型", models, modelId, !busy) { modelId = it }
        Choice("语言", SpeechCore.Language.values().toList(), language, !busy) { language = it }
        Choice("输出格式", SpeechCore.Format.values().toList(), format, !busy) { format = it }
        OutlinedTextField(threads, { threads = it }, label = { Text("推理线程（1–64）") }, enabled = !busy)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = !busy && source != null && modelId.isNotBlank() && (threads.toIntOrNull() ?: 0) in 1..64, onClick = {
                val job = SpeechTask(context, SpeechRequest(source!!, modelId, engine, language, threads.toInt(), format))
                val selectedFormat = format
                task = job
                scope.launch {
                    try {
                        result = withContext(Dispatchers.IO) {
                            job.run { p -> scope.launch { status = p.phase.name + " " + p.processedMs / 1000 + "s" } }
                        }
                        resultFormat = selectedFormat
                        status = "识别完成"
                    } catch (e: Exception) { status = e.message ?: "识别失败" }
                    catch (e: UnsatisfiedLinkError) { status = "语音识别原生库尚未打包" }
                    finally { task = null }
                }
            }) { Text("开始识别") }
            OutlinedButton(enabled = task != null, onClick = { task?.cancel() }) { Text("取消") }
        }
        Text(status)
        OutlinedTextField(result, { result = it }, modifier = Modifier.fillMaxWidth().heightIn(min = 180.dp), label = { Text("识别结果（可编辑）") }, enabled = !busy)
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
