package com.nasahacker.convertit.view.activity

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import android.os.Build
import androidx.compose.ui.text.style.TextOverflow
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
    var capabilities by remember { mutableStateOf<Map<SpeechCore.Engine,List<SpeechCore.Acceleration>>>(emptyMap()) }
    var probeStatus by remember { mutableStateOf<String?>(null) }
    var probing by remember { mutableStateOf(true) }
    var probeRevision by remember { mutableStateOf(0) }
    var acceleration by rememberSaveable { mutableStateOf(SpeechCore.Acceleration.AUTO) }
    val backends = capabilities[engine].orEmpty()
    LaunchedEffect(probeRevision) {
        probing = true
        try {
            val snapshot = withContext(Dispatchers.IO) {
                val problem = runCatching { QnnRuntime.initialize(context) }.exceptionOrNull()?.message
                SpeechCore.Engine.entries.associateWith { SpeechCore.available(it) } to problem
            }
            capabilities = snapshot.first
            probeStatus = snapshot.second
        } finally { probing = false }
    }
    LaunchedEffect(engine, capabilities, probing) {
        if (!probing && acceleration !in backends) acceleration = SpeechCore.Acceleration.AUTO
    }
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
    val selectedName by produceState(initialValue = "",key1 = source) {
        val uri = source
        value = if (uri == null) "" else withContext(Dispatchers.IO) {
            runCatching {
                context.contentResolver.query(uri,arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),null,null,null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null }
            }.getOrNull()?.substringAfterLast('/') ?: uri.lastPathSegment?.substringAfterLast('/').orEmpty()
        }
    }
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
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        FeatureSection("离线语音识别","音频转文字 · 全程本地推理") {
            Text(if (source == null) "尚未选择音频" else selectedName.ifBlank { "已选择音频" },
                style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Button(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = { picker.launch(arrayOf("audio/*", "application/octet-stream")) }) { Text(if (source == null) "选择音频" else "更换音频") }
        }
        FeatureSection("识别引擎","不同引擎支持不同的推理后端") {
            Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                EngineOption("Whisper","多语言识别 · CPU / Vulkan",engine == SpeechCore.Engine.WHISPER,!busy) {
                    engine = SpeechCore.Engine.WHISPER; acceleration = SpeechCore.Acceleration.AUTO
                }
                EngineOption("SenseVoice","Sherpa-ONNX · CPU / 高通 QNN",engine == SpeechCore.Engine.SHERPA,!busy) {
                    engine = SpeechCore.Engine.SHERPA; acceleration = SpeechCore.Acceleration.AUTO
                }
            }
        }
        HardwareAccelerationPanel(engine,acceleration,capabilities,probing,probeStatus,!busy,
            refresh = { probeRevision++ },choose = { targetEngine,backend ->
                engine = targetEngine; acceleration = backend
            })
        FeatureSection("模型管理",if (engine == SpeechCore.Engine.SHERPA) "SenseVoice · ONNX 模型及词表" else "Whisper · GGML 模型") {
            if (models.isEmpty()) Text("尚未安装此引擎的模型。可下载或导入本地模型。",color = MaterialTheme.colorScheme.onSurfaceVariant)
            else Choice("当前模型", models, modelId, !busy) { modelId = it }
            ModelImportPanel(engine, !busy) { revision++ }
            ModelDownloadPanel(engine, modelId, !busy) { revision++ }
        }
        FeatureSection("识别参数","语言、字幕格式及 CPU 线程") {
            Choice("语言", SpeechCore.Language.values().toList(), language, !busy) { language = it }
            Choice("输出格式", SpeechCore.Format.values().toList(), format, !busy) { format = it }
            OutlinedTextField(threads, { threads = it.filter(Char::isDigit).take(2) }, modifier = Modifier.fillMaxWidth(), label = { Text("推理线程（1–64）") }, enabled = !busy, singleLine = true)
        }
        FeatureSection("识别任务",if (task != null) "正在处理音频" else "准备好后即可开始识别") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(modifier = Modifier.weight(1f), enabled = !busy && !probing && acceleration in backends && source != null && modelId in models && (threads.toIntOrNull() ?: 0) in 1..64, onClick = {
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
        }
        FeatureSection("识别结果","编辑、保存并导出文本或字幕") {
        if (transcripts.isNotEmpty()) Choice("历史结果", transcripts.map { it.id }, latest?.id.orEmpty(), !busy) { selectedId = it }
        OutlinedTextField(result, { result = it }, modifier = Modifier.fillMaxWidth().heightIn(min = 180.dp), label = { Text("识别结果（可编辑）") }, enabled = !busy)
        OutlinedButton(enabled = !busy && latest != null, onClick = {
            val id = latest!!.id; val snapshot = result
            scope.launch { try { withContext(Dispatchers.IO) { TaskCenter.saveTranscript(id,snapshot) }; status = "已保存修改" } catch (e: Exception) { status = e.message ?: "保存失败" } }
        }) { Text("保存修改") }
        Button(modifier = Modifier.fillMaxWidth(), enabled = !busy && result.isNotBlank(), onClick = { folder.launch(null) }) { Text("导出 " + resultFormat.name) }
        }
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

@Composable
internal fun FeatureSection(title: String, subtitle: String = "", content: @Composable ColumnScope.() -> Unit) {
    Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.padding(16.dp),verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            if (subtitle.isNotBlank()) Text(subtitle,style = MaterialTheme.typography.bodyMedium,color = MaterialTheme.colorScheme.onSurfaceVariant)
            content()
        }
    }
}

@Composable
private fun EngineOption(title: String, subtitle: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Surface(modifier = Modifier.fillMaxWidth().selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick),
        shape = RoundedCornerShape(20.dp),
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            RadioButton(selected = selected, onClick = null, enabled = enabled)
            Column(Modifier.weight(1f),verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title,style = MaterialTheme.typography.titleMedium)
                Text(subtitle,style = MaterialTheme.typography.bodySmall,color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun HardwareAccelerationPanel(
    engine: SpeechCore.Engine, selected: SpeechCore.Acceleration,
    capabilities: Map<SpeechCore.Engine,List<SpeechCore.Acceleration>>,
    probing: Boolean, problem: String?, enabled: Boolean, refresh: () -> Unit,
    choose: (SpeechCore.Engine,SpeechCore.Acceleration) -> Unit
) {
    val chip = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else Build.HARDWARE
    val manufacturer = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER else Build.MANUFACTURER
    val qualcomm = manufacturer.contains("qualcomm",true) || chip.startsWith("SM",true) || Build.HARDWARE.contains("qcom",true)
    val hardware = if (qualcomm) "高通平台" else manufacturer
    FeatureSection("硬件与推理加速","${Build.MODEL} · $chip · $hardware") {
        Text(if (probing) "正在检测原生运行库…" else "当前引擎：${if (engine == SpeechCore.Engine.SHERPA) "SenseVoice" else "Whisper"}",
            color = MaterialTheme.colorScheme.primary,style = MaterialTheme.typography.labelLarge)
        if (probing) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (problem != null) Text("QNN 初始化提示：$problem",color = MaterialTheme.colorScheme.error)
        Column(Modifier.selectableGroup(),verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val choices = listOf(
                Triple(SpeechCore.Acceleration.QNN_HTP,"高通 NPU（Hexagon HTP）","SenseVoice · 实验性 NPU 加速，需兼容模型"),
                Triple(SpeechCore.Acceleration.QNN_GPU,"高通 GPU（Adreno QNN）","SenseVoice · 实验性 GPU 加速，需兼容模型"),
                Triple(SpeechCore.Acceleration.VULKAN,"Vulkan GPU","Whisper · Vulkan 计算后端"),
                Triple(SpeechCore.Acceleration.AUTO,"自动选择","Whisper 优先 Vulkan；SenseVoice 当前默认 CPU"),
                Triple(SpeechCore.Acceleration.CPU,"纯 CPU（兼容模式）","本地多线程推理")
            )
            choices.forEach { (backend,title,detail) ->
                val target = when (backend) {
                    SpeechCore.Acceleration.QNN_HTP,SpeechCore.Acceleration.QNN_GPU -> SpeechCore.Engine.SHERPA
                    SpeechCore.Acceleration.VULKAN -> SpeechCore.Engine.WHISPER
                    else -> engine
                }
                val available = backend in capabilities[target].orEmpty()
                val active = engine == target && selected == backend && available
                val switch = engine != target
                val subtitle = detail + "\n" + when {
                    probing -> "检测中"
                    !available -> "运行库或设备后端未通过检测"
                    switch -> "已检测到 · 点击切换至${if (target == SpeechCore.Engine.SHERPA) " SenseVoice" else " Whisper"}"
                    active -> "当前选择 · 实际推理仍需验证"
                    else -> "可选择"
                }
                EngineOption(title,subtitle,active,enabled && !probing && available) { choose(target,backend) }
            }
        }
        Text("QNN 检测通过仅代表运行库可用，不代表当前模型一定能在 NPU/GPU 执行。显式 QNN 不静默回退 CPU。",
            style = MaterialTheme.typography.bodySmall,color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedButton(modifier = Modifier.fillMaxWidth(),enabled = enabled && !probing,onClick = refresh) { Text("重新检测硬件后端") }
    }
}
