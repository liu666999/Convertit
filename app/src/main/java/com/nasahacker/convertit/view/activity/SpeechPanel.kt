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
    val preferences = remember(context) { SpeechSettings(context) }
    var sources by rememberSaveable { mutableStateOf(arrayListOf<Uri>()) }
    val source = sources.firstOrNull()
    var engine by rememberSaveable { mutableStateOf(preferences.enum("engine",SpeechCore.Engine.WHISPER)) }
    var capabilities by remember { mutableStateOf<Map<SpeechCore.Engine,List<SpeechCore.Acceleration>>>(emptyMap()) }
    var probeStatus by remember { mutableStateOf<String?>(null) }
    var probing by remember { mutableStateOf(true) }
    var timestampSupported by remember { mutableStateOf(false) }
    var probeRevision by remember { mutableStateOf(0) }
    var vulkanProfile by rememberSaveable { mutableStateOf(preferences.enum("vulkanProfile",VulkanProfile.AUTO)) }
    var vulkanWarning by remember { mutableStateOf(VulkanRecovery.previous(context)) }
    var acceleration by rememberSaveable { mutableStateOf(preferences.acceleration(engine)) }
    var strategy by rememberSaveable { mutableStateOf(preferences.enum("strategy",SpeechCore.QnnStrategy.MIXED)) }
    var precision by rememberSaveable { mutableStateOf(preferences.enum("precision",SpeechCore.HtpPrecision.AUTO)) }
    var performance by rememberSaveable { mutableStateOf(preferences.enum("performance",SpeechCore.HtpPerformance.DEFAULT)) }
    var graphCache by rememberSaveable { mutableStateOf(preferences.flag("graphCache")) }
    var profiling by rememberSaveable { mutableStateOf(preferences.flag("profiling")) }
    val backends = capabilities[engine].orEmpty()
    LaunchedEffect(probeRevision,vulkanProfile) {
        probing = true
        try {
            val snapshot = withContext(Dispatchers.IO) {
                SpeechProcess.probe(context,vulkanProfile)
            }
            capabilities = snapshot.capabilities
            probeStatus = snapshot.problem
            timestampSupported = snapshot.timestamps
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            capabilities = emptyMap()
            timestampSupported = false
            probeStatus = e.message ?: "推理进程检测失败"
        } finally { probing = false }
    }
    // Preserve explicit backend selection when a probe fails. Starting is disabled
    // until the user selects a usable backend or successfully re-probes.
    var language by rememberSaveable { mutableStateOf(preferences.enum("language",SpeechCore.Language.AUTO)) }
    val languages = SpeechCore.languages(engine)
    val scriptChoices = remember { ChineseText.available() }
    var chineseScript by rememberSaveable { mutableStateOf(preferences.enum("chineseScript",ChineseText.defaultScript()).takeIf { it in scriptChoices } ?: ChineseText.defaultScript()) }
    LaunchedEffect(engine) { if(language !in languages) language = SpeechCore.Language.AUTO }
    // Full input is the default; a custom interval is a per-task selection.
    val chunkSeconds = 30
    var intervalEnabled by rememberSaveable { mutableStateOf(false) }
    var rangeStart by rememberSaveable { mutableStateOf("0") }
    var rangeEnd by rememberSaveable { mutableStateOf("") }
    fun parseSeconds(text: String): Long? = runCatching {
        text.trim().toBigDecimal().movePointRight(3).longValueExact()
            .takeIf { it >= 0 && it <= Long.MAX_VALUE/16 }
    }.getOrNull()
    val rangeStartMs = if (intervalEnabled) parseSeconds(rangeStart) else 0L
    val rangeEndMs = if (intervalEnabled) parseSeconds(rangeEnd) else -1L
    val rangeValid = !intervalEnabled || (sources.size == 1 && rangeStartMs != null && rangeEndMs != null && rangeEndMs > rangeStartMs)
    var stallMinutes by rememberSaveable { mutableStateOf(preferences.number("stallMinutes",0).takeIf { it in listOf(0,2,5,10,20) } ?: 0) }
    val skipQuiet = false // Full and interval recognition do not silently omit audio.
    var reuseSession by rememberSaveable { mutableStateOf(preferences.flag("reuse")) }
    var whisperTimestamps by rememberSaveable { mutableStateOf(preferences.flag("whisperTimestamps")) }
    var advancedRecognition by rememberSaveable { mutableStateOf(false) }
    var format by rememberSaveable { mutableStateOf(preferences.enum("format",SpeechCore.Format.TXT)) }
    var modelId by rememberSaveable { mutableStateOf("") }
    var models by remember { mutableStateOf(emptyList<String>()) }
    var threads by rememberSaveable { mutableStateOf(preferences.number("threads",4).coerceIn(1,64).toString()) }
    LaunchedEffect(engine,acceleration,language,format,threads,strategy,precision,performance,graphCache,profiling,chunkSeconds,skipQuiet,reuseSession,whisperTimestamps,chineseScript,vulkanProfile,stallMinutes,probing) {
        // Persist requested options, not the current probe's effective capabilities.
        // Starting inference is still gated by successful detection.
        if (language in languages && (threads.toIntOrNull() ?: 0) in 1..64 &&
            acceleration in (SpeechBenchmark.supported(engine)+SpeechCore.Acceleration.AUTO))
            preferences.save(engine,acceleration,language,format,threads.toInt(),SpeechCore.QnnOptions(strategy,precision,performance,graphCache,profiling),SpeechCore.RecognitionOptions(chunkSeconds,skipQuiet,reuseSession,whisperTimestamps,chineseScript,vulkanProfile,stallMinutes))
    }
    var result by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    val jobs by TaskCenter.jobs.collectAsState()
    val task = jobs.firstOrNull { it.kind in listOf("识别","性能测试") && !it.finished }
    val benchmarkJobs = jobs.filter { it.kind == "性能测试" && it.output != null }
    var benchmarkId by rememberSaveable { mutableStateOf<String?>(null) }
    val benchmarkJob = benchmarkJobs.firstOrNull { it.id == benchmarkId } ?: benchmarkJobs.lastOrNull()
    val benchmarkReport by produceState<BenchmarkReport?>(initialValue = null,key1 = benchmarkJob?.id) {
        value = null
        val id = benchmarkJob?.id
        if (id != null) value = withContext(Dispatchers.IO) {
            runCatching { BenchmarkReport.parse(TaskCenter.readBenchmark(id)) }.getOrNull()
        }
    }
    val transcripts = jobs.filter { it.kind == "识别" && it.output?.format != null }
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    val latest = transcripts.firstOrNull { it.id == selectedId } ?: transcripts.lastOrNull()
    var exporting by remember { mutableStateOf(false) }
    var resultFormat by remember { mutableStateOf(SpeechCore.Format.TXT) }
    var exportDialog by rememberSaveable { mutableStateOf(false) }
    var exportFormat by remember { mutableStateOf(SpeechCore.Format.TXT) }
    var offsetText by rememberSaveable { mutableStateOf("0") }
    val busy = task != null || exporting
    LaunchedEffect(task?.id, busy) { if (!busy) vulkanWarning = VulkanRecovery.previous(context) }
    var hardwareDialog by rememberSaveable { mutableStateOf(false) }
    var modelActions by rememberSaveable { mutableStateOf(false) }
    var threadDialog by rememberSaveable { mutableStateOf(false) }
    var benchmarkDialog by rememberSaveable { mutableStateOf(false) }
    var benchmarkRepeats by rememberSaveable { mutableStateOf(3) }
    var benchmarkSelection by remember { mutableStateOf(emptySet<SpeechCore.Acceleration>()) }
    val eligibleBenchmarks = SpeechBenchmark.supported(engine).filter { it in backends &&
        (it != SpeechCore.Acceleration.VULKAN || vulkanWarning == null) }
    var pendingReport by rememberSaveable { mutableStateOf<String?>(null) }
    var reportCsv by rememberSaveable { mutableStateOf(false) }
    val benchmarkFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val snapshot = pendingReport
        val csv = reportCsv
        pendingReport = null
        if (uri != null && snapshot != null) {
            exporting = true
            scope.launch {
                try {
                    val output = withContext(Dispatchers.IO) { BenchmarkReport.parse(TaskCenter.readBenchmark(snapshot)).export(context,uri,csv) }
                    status = "性能报告已导出：$output"
                } catch (e: Exception) { status = e.message ?: "性能报告导出失败" }
                finally { exporting = false }
            }
        }
    }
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
    var modelLoadError by remember { mutableStateOf<String?>(null) }
    val modelQuery = Triple(engine,revision,downloaded)
    var loadedModelQuery by remember { mutableStateOf<Triple<SpeechCore.Engine,Int,List<String>>?>(null) }
    val modelsReady = loadedModelQuery == modelQuery
    LaunchedEffect(engine, revision, downloaded) {
        val selectedEngine = engine
        val loaded = withContext(Dispatchers.IO) {
            runCatching { SpeechModels.list(context).filter { runCatching { SpeechModels.open(context, it, selectedEngine) }.isSuccess } }
        }
        models = loaded.getOrElse { emptyList() }
        modelLoadError = loaded.exceptionOrNull()?.message
        val saved = preferences.model(selectedEngine)
        modelId = saved.takeIf { it in models } ?: models.firstOrNull().orEmpty()
        loadedModelQuery = modelQuery
    }
    var loadedResultId by remember { mutableStateOf<String?>(null) }
    val resultReady = latest != null && loadedResultId == latest.id
    LaunchedEffect(latest?.id) {
        loadedResultId = null
        result = ""
        latest?.let { job ->
            try {
                result = withContext(Dispatchers.IO) { TaskCenter.readTranscript(job.id) }
                resultFormat = job.output!!.format!!
                loadedResultId = job.id
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { status = e.message ?: "读取失败" }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { selected ->
        if (selected.isNotEmpty()) {
            selected.forEach { uri -> runCatching { context.contentResolver.takePersistableUriPermission(uri,android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
            sources = ArrayList(selected.distinct().take(100))
        }
    }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val snapshot = result
            val outputFormat = exportFormat
            val originalFormat = resultFormat
            val shift = if (outputFormat == SpeechCore.Format.TXT) 0L else offsetText.toLongOrNull() ?: 0L
            exporting = true
            scope.launch {
                try {
                    val output = withContext(Dispatchers.IO) {
                        val outputText = SubtitleTools.convert(snapshot,originalFormat,outputFormat,shift)
                        SpeechTask.export(context, outputText, uri, "transcript", outputFormat)
                    }
                    status = "已导出：$output"
                } catch (e: Exception) { status = e.message ?: "导出失败" }
                finally { exporting = false }
            }
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("离线语音识别",style = MaterialTheme.typography.headlineSmall)
        AudioPickerTile(if (source == null) "选择音频文件" else if (sources.size > 1) "已选择 ${sources.size} 个音频" else selectedName.ifBlank { "已选择音频" },
            if (source == null) "本地音频 · 支持批量识别" else "点击重新选择",!busy,speech = true) {
            picker.launch(arrayOf("audio/*","application/octet-stream"))
        }
        if (sources.size > 1) Text("批量模式：每个音频生成独立任务和识别结果。",style = MaterialTheme.typography.bodySmall,color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (sources.isNotEmpty()) TextButton(enabled = !busy,onClick = { sources = arrayListOf() }) { Text("清空音频") }
        Text("识别引擎",style = MaterialTheme.typography.labelLarge,color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.fillMaxWidth().selectableGroup(),horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            EngineTile("Whisper.cpp","多语言识别",engine == SpeechCore.Engine.WHISPER,!busy,Modifier.weight(1f)) {
                if (engine != SpeechCore.Engine.WHISPER) { engine = SpeechCore.Engine.WHISPER; acceleration = preferences.acceleration(engine) }
            }
            EngineTile("Sherpa-ONNX","SenseVoice",engine == SpeechCore.Engine.SHERPA,!busy,Modifier.weight(1f)) {
                if (engine != SpeechCore.Engine.SHERPA) { engine = SpeechCore.Engine.SHERPA; acceleration = preferences.acceleration(engine) }
            }
        }
        EngineTile("Whisper-ONNX","CPU / QNN · 实验性 GPU / NPU",engine == SpeechCore.Engine.WHISPER_ONNX,!busy,Modifier.fillMaxWidth()) {
            if (engine != SpeechCore.Engine.WHISPER_ONNX) { engine = SpeechCore.Engine.WHISPER_ONNX; acceleration = preferences.acceleration(engine) }
        }
        if (!modelsReady) Text("正在读取当前引擎的模型…",style = MaterialTheme.typography.bodySmall)
        else if (models.isEmpty()) ParameterRow("离线模型",if(modelLoadError == null) "尚未安装 · 管理模型" else "模型目录读取失败",!busy) { modelActions = true }
        else ParameterChoice("离线模型",models,modelId,!busy) { modelId = it; preferences.saveModel(engine,it) }
        modelLoadError?.let { Text(it,color = MaterialTheme.colorScheme.error,style = MaterialTheme.typography.bodySmall) }
        if (modelsReady && models.isNotEmpty()) TextButton(enabled = !busy,onClick = { modelActions = !modelActions }) { Text(if (modelActions) "收起模型管理" else "下载 / 导入 / 删除模型") }
        if (modelActions) FeatureSection("模型管理",when(engine) { SpeechCore.Engine.SHERPA -> "SenseVoice · ONNX 模型及词表"; SpeechCore.Engine.WHISPER_ONNX -> "Whisper · 编码器、解码器及词表"; else -> "Whisper · GGML 模型" }) {
            ModelStoragePanel(engine,modelId,!busy,revision) { revision++ }
            ModelImportPanel(engine,!busy) { revision++ }
            ModelDownloadPanel(engine,modelId,!busy) { revision++ }
            TextButton(onClick = { modelActions = false }) { Text("收起") }
        }
        if (acceleration == SpeechCore.Acceleration.VULKAN) {
            ParameterChoice("Vulkan 兼容配置",VulkanProfile.entries,vulkanProfile,!busy && !probing,
                display = { it.label }) {
                vulkanProfile = it
                preferences.saveVulkanProfile(it)
                probing = true
            }
            Text(when(vulkanProfile) {
                VulkanProfile.AUTO -> "SM8850 自动采用兼容配置，其他设备使用上游默认参数。"
                VulkanProfile.STANDARD -> "保留上游 Vulkan 参数，用于性能或兼容性对照测试。"
                VulkanProfile.COMPATIBLE -> "禁用部分高级计算路径，缩小内存分配块；可能降低速度。"
                VulkanProfile.FP32_DIAGNOSTIC -> "进一步禁用 Vulkan FP16 计算路径，排查 Device Lost；可能增加内存占用及耗时，不保证修复驱动问题。"
            }+" 切换配置会重新检测硬件，不会自动切换至 CPU。",style = MaterialTheme.typography.bodySmall)
        }
        if(vulkanWarning != null) {
            Text("上次 Vulkan 任务失败或未正常结束："+vulkanWarning, color = MaterialTheme.colorScheme.error)
            Text("可先选择 CPU；如需继续测试 Vulkan，请手动允许重试。",style = MaterialTheme.typography.bodySmall)
            TextButton(enabled = !busy,onClick = { if(VulkanRecovery.finish(context)) vulkanWarning = null }) { Text("允许再次测试 Vulkan") }
        }
        ParameterRow("推理后端",if (probing) "检测中…" else backendLabel(acceleration) + if(acceleration !in backends) " · 未通过检测" else "",!busy) { hardwareDialog = true }
        if (hardwareDialog) AlertDialog(onDismissRequest = { hardwareDialog = false },title = { Text("硬件与推理加速") },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                HardwareAccelerationPanel(engine,acceleration,capabilities,probing,probeStatus,!busy,
                    refresh = { probeRevision++ },choose = { backend -> acceleration = backend; preferences.saveAcceleration(engine,backend); hardwareDialog = false })
            } },confirmButton = { TextButton(onClick = { hardwareDialog = false }) { Text("完成") } })
        if (acceleration in listOf(SpeechCore.Acceleration.QNN_HTP,SpeechCore.Acceleration.QNN_GPU)) {
            ParameterChoice("推理策略",SpeechCore.QnnStrategy.entries,strategy,!busy,
                display = { if (it == SpeechCore.QnnStrategy.STRICT) "严格硬件加速" else "混合推理 · CPU协同" }) { strategy = it }
            if (acceleration == SpeechCore.Acceleration.QNN_HTP) ParameterChoice("NPU 精度",SpeechCore.HtpPrecision.entries,precision,!busy,
                display = { when(it) { SpeechCore.HtpPrecision.AUTO -> "自动匹配"; SpeechCore.HtpPrecision.FP16 -> "FP16 浮点"; SpeechCore.HtpPrecision.QUANTIZED -> "保留量化格式" } }) { precision = it }
            if (acceleration == SpeechCore.Acceleration.QNN_HTP) ParameterChoice("NPU 性能模式",SpeechCore.HtpPerformance.entries,performance,!busy,
                display = { when(it) { SpeechCore.HtpPerformance.DEFAULT -> "系统默认"; SpeechCore.HtpPerformance.BALANCED -> "均衡"; SpeechCore.HtpPerformance.BURST -> "短时爆发"; SpeechCore.HtpPerformance.SUSTAINED -> "持续高性能"; SpeechCore.HtpPerformance.POWER_SAVER -> "节能" } }) { performance = it }
            if (acceleration == SpeechCore.Acceleration.QNN_HTP) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("持久化 QNN 计算图缓存",Modifier.weight(1f)); Switch(graphCache,{graphCache = it},enabled = !busy)
                }
                Text("实验性：按模型内容和设备配置隔离，缓存不兼容时使用原模型。",style = MaterialTheme.typography.bodySmall)
                TextButton(enabled = !busy,onClick = { scope.launch {
                    runCatching { withContext(Dispatchers.IO) { QnnArtifacts.clear(context) } }.onSuccess { status = "已清除计算图缓存" }.onFailure { status = it.message ?: "清除失败" }
                } }) { Text("清除计算图缓存") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("ORT 实际执行诊断",Modifier.weight(1f)); Switch(profiling,{profiling = it},enabled = !busy)
            }
            if(profiling) Text("记录 ORT 算子执行事件与耗时，区分 QNN 与 CPU；不等于 NPU/GPU 独占耗时。本次禁用会话复用，诊断会增加开销。",style = MaterialTheme.typography.bodySmall)
            Text(if (strategy == SpeechCore.QnnStrategy.STRICT) "严格模式：不支持的模型算子将导致初始化失败。" else "混合模式：优先选定硬件，允许不支持的算子由 CPU 执行。实际分配仍需诊断。",
                style = MaterialTheme.typography.bodySmall,color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (acceleration == SpeechCore.Acceleration.QNN_HTP) Text("精度设置不会重新量化模型。INT8/INT4 取决于模型本身及运行库支持。",style = MaterialTheme.typography.bodySmall,color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        ParameterChoice("识别语言",languages,language,!busy,display = { it.label }) { language = it }
        if(ChineseText.appliesTo(language)) {
            ParameterChoice("中文字形",scriptChoices,chineseScript,!busy,display = { it.label }) { chineseScript = it }
            if(scriptChoices.size == 1) Text("当前系统没有可用的离线简繁转换组件，保留原文。",style = MaterialTheme.typography.bodySmall)
            else if(language == SpeechCore.Language.AUTO && chineseScript != SpeechCore.ChineseScript.ORIGINAL) Text("自动识别模式下，结果中的汉字会转换为所选字形；识别日语请指定日语或保留原文。",style = MaterialTheme.typography.bodySmall)
        }
        ParameterChoice("识别范围",listOf(false,true),intervalEnabled,!busy,
            display = { if(it) "指定时间区间" else "完整识别（默认）" }) { intervalEnabled = it }
        if (intervalEnabled) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(rangeStart,{ rangeStart = it.take(18) },modifier = Modifier.weight(1f),
                    label = { Text("开始（秒）") },singleLine = true,enabled = !busy)
                OutlinedTextField(rangeEnd,{ rangeEnd = it.take(18) },modifier = Modifier.weight(1f),
                    label = { Text("结束（秒）") },singleLine = true,enabled = !busy)
            }
            Text(if (rangeValid) "保留原音频时间轴，结束时间超出音频末尾时识别至实际末尾。" else
                "请选择单个音频，输入有效的起止秒数，结束必须大于开始（最多三位小数）。",
                style = MaterialTheme.typography.bodySmall)
        }
        Text(if (engine == SpeechCore.Engine.WHISPER)
            "Whisper.cpp 原生连续识别，不在外层按30秒切分；单次输入安全上限30分钟，超出请指定区间。"
            else "识别整个选定范围；ONNX 模型按内部输入限制自动处理并合并结果，不限制音频总时长。",
            style = MaterialTheme.typography.bodySmall)
        ParameterRow("识别高级设置","取消保护 / 会话复用",!busy) { advancedRecognition = true }
        if (advancedRecognition) AlertDialog(onDismissRequest = { advancedRecognition = false },title = { Text("识别高级设置") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ParameterChoice("无进度保护（实验）",listOf(0,2,5,10,20),stallMinutes,!busy,
                    display = { if (it == 0) "关闭 · 默认" else "$it 分钟" }) { stallMinutes = it }
                Text("超过设定时间没有新阶段或已完成音频进度时取消识别，10秒后仍未结束则终止独立进程。慢模型也可能触发；默认关闭。",style = MaterialTheme.typography.bodySmall)
                if(engine == SpeechCore.Engine.WHISPER_ONNX && timestampSupported) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Whisper 原生时间戳（实验）",Modifier.weight(1f)); Switch(whisperTimestamps,{whisperTimestamps = it},enabled = !busy)
                    }
                    Text("使用模型时间戳 token 生成字幕段，默认关闭。缺少完整有效时间戳时保留窗口字幕；不代表逐字对齐。",style = MaterialTheme.typography.bodySmall)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("复用模型会话",Modifier.weight(1f)); Switch(reuseSession,{reuseSession = it},enabled = !busy)
                }
                Text("成功识别后保持推理服务绑定，空闲30秒自动释放；系统仍可能回收进程。Vulkan 和诊断分析任务不复用。默认关闭。",style = MaterialTheme.typography.bodySmall)
                TextButton(enabled = !busy,onClick = { scope.launch { runCatching { withContext(Dispatchers.IO) { SpeechProcess.releaseSession(context) } }.onSuccess { status = "已释放模型会话" }.onFailure { status = it.message ?: "释放失败" } } }) { Text("立即释放模型内存") }
            } },confirmButton = { TextButton(onClick = { advancedRecognition = false }) { Text("完成") } })
        ParameterRow("推理线程",threads,!busy) { threadDialog = true }
        if (threadDialog) AlertDialog(onDismissRequest = { threadDialog = false },title = { Text("推理线程") },
            text = { Column {
                Slider(value = (threads.toIntOrNull() ?: 4).coerceIn(1,64).toFloat(),onValueChange = { threads = it.toInt().toString() },valueRange = 1f..64f,steps = 62)
                OutlinedTextField(threads,{ threads = it.filter(Char::isDigit).take(2) },label = { Text("线程数（1–64）") },singleLine = true)
            } },confirmButton = { TextButton(enabled = (threads.toIntOrNull() ?: 0) in 1..64,onClick = { threadDialog = false }) { Text("确定") } })
        ParameterChoice("输出格式",SpeechCore.Format.entries,format,!busy) { format = it }
        PrimaryAction(if(sources.size > 1) "开始批量识别（${sources.size}）" else "开始识别",!busy && !probing && rangeValid && (acceleration != SpeechCore.Acceleration.VULKAN || vulkanWarning == null) && acceleration in backends && source != null && modelsReady && modelId in models && language in languages && (threads.toIntOrNull() ?: 0) in 1..64) {
                preferences.saveModel(engine,modelId)
                val selectedSources = sources.toList()
                selectedSources.forEachIndexed { index, uri ->
                val job = SpeechTask(context, SpeechRequest(uri, modelId, engine, language, threads.toInt(), format, acceleration, SpeechCore.QnnOptions(strategy,precision,performance,graphCache,profiling), SpeechCore.RecognitionOptions(chunkSeconds,skipQuiet,reuseSession,whisperTimestamps && timestampSupported,chineseScript,vulkanProfile,stallMinutes,requireNotNull(rangeStartMs),requireNotNull(rangeEndMs))))
                val selectedFormat = format
                val taskTitle = if(selectedSources.size == 1) selectedName.ifBlank { modelId } + (if(intervalEnabled) " · ${rangeStart}–${rangeEnd}s" else "") else "${index+1}/${selectedSources.size} · " + (uri.lastPathSegment?.substringAfterLast('/') ?: modelId)
                TaskCenter.submit("识别", taskTitle, job::cancel) { report ->
                    var summary = ""
                    var performance: SpeechPerformance? = null
                    val text = job.run { p ->
                        performance = p.performance ?: performance
                        val provider = p.backend?.let { " · 会话 " + backendLabel(it) + (if(p.reused) "（复用）" else "（新建）") + " · 初始化 " + p.initMs + "ms" } ?: ""
                        val speed = if (p.processedMs > 0 && p.elapsedMs > 0) " · %.2f× 实时".format(java.util.Locale.ROOT,p.processedMs.toDouble()/p.elapsedMs) else ""
                        summary = "音频 " + p.processedMs / 1000 + "s · 耗时 " + p.elapsedMs / 1000 + "s" + provider + speed + if(p.diagnostics.isBlank()) "" else " · " + p.diagnostics
                        report(p.phase.name + " · " + summary)
                    }
                    TaskCenter.Output(text, selectedFormat, summary = summary, performance = performance)
                }
                }
        }
        OutlinedButton(modifier = Modifier.fillMaxWidth(),
            enabled = !busy && !probing && rangeValid && sources.size == 1 && modelsReady && modelId in models && language in languages &&
                (threads.toIntOrNull() ?: 0) in 1..64 && eligibleBenchmarks.size >= 2,
            onClick = { benchmarkSelection = eligibleBenchmarks.toSet(); benchmarkDialog = true }) { Text("多后端性能测试") }
        if (benchmarkDialog) AlertDialog(onDismissRequest = { benchmarkDialog = false },title = { Text("多后端性能测试") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("同一音频、引擎及模型，按轮交替测试。禁用会话复用、计算图缓存、静音过滤和 QNN 性能分析；保留其他识别参数。新建会话不等于系统冷启动。")
                eligibleBenchmarks.forEach { backend ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = backend in benchmarkSelection,onCheckedChange = { selected ->
                            benchmarkSelection = if(selected) benchmarkSelection+backend else benchmarkSelection-backend
                        })
                        Text(backendLabel(backend))
                    }
                }
                ParameterChoice("每后端重复次数",(1..5).toList(),benchmarkRepeats,true) { benchmarkRepeats = it }
                Text("预计 ${benchmarkSelection.size*benchmarkRepeats} 次完整识别，失败后端不自动重试。",style = MaterialTheme.typography.bodySmall)
            } },confirmButton = { TextButton(enabled = !busy && !probing && rangeValid && sources.size == 1 && source != null &&
                modelsReady && modelId in models && language in languages && (threads.toIntOrNull() ?: 0) in 1..64 &&
                benchmarkSelection.count { it in eligibleBenchmarks } >= 2,onClick = {
                val request = SpeechRequest(requireNotNull(source),modelId,engine,language,threads.toInt(),format,acceleration,
                    SpeechCore.QnnOptions(strategy,precision,performance,graphCache,profiling),
                    SpeechCore.RecognitionOptions(chunkSeconds,skipQuiet,reuseSession,whisperTimestamps && timestampSupported,chineseScript,vulkanProfile,stallMinutes,requireNotNull(rangeStartMs),requireNotNull(rangeEndMs)))
                val test = SpeechBenchmark(context,request,eligibleBenchmarks.filter { it in benchmarkSelection },benchmarkRepeats)
                benchmarkDialog = false
                benchmarkId = TaskCenter.submit("性能测试",selectedName.ifBlank { modelId },test::cancel) { report ->
                    val result = test.run(report)
                    TaskCenter.Output(result.json(),summary=result.summary())
                }
            }) { Text("开始测试") } },dismissButton = { TextButton(onClick = { benchmarkDialog = false }) { Text("取消") } })
        if (task != null) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            OutlinedButton(onClick = { jobs.filter { it.kind in listOf("识别","性能测试") && !it.finished }.forEach { TaskCenter.cancel(it.id) } },modifier = Modifier.fillMaxWidth()) { Text("取消识别任务") }
        }
        val visibleStatus = task?.status ?: status.ifBlank { jobs.lastOrNull { it.kind == "识别" }?.status.orEmpty() }
        if (visibleStatus.isNotBlank()) Text(visibleStatus)
        if (benchmarkJobs.isNotEmpty()) {
            FeatureSection("基准测试报告","按后端汇总重复测试结果；不比较不同引擎") {
                ParameterChoice("历史报告",benchmarkJobs,benchmarkJob ?: benchmarkJobs.last(),!busy,display = { it.title+" · "+it.output?.summary.orEmpty() }) { benchmarkId = it.id }
                benchmarkReport?.let { result ->
                    Text(result.summary())
                    result.backends.forEach { backend ->
                        val stats = result.stats(backend)
                        Text(backend,style = MaterialTheme.typography.titleSmall)
                        if (stats != null) Text("成功 ${stats.count}/${result.repetitions} · 解码与推理均值 ${"%.1f".format(java.util.Locale.ROOT,stats.meanMs)}ms · 中位数 ${stats.medianMs}ms · 标准差 ${"%.1f".format(java.util.Locale.ROOT,stats.stddevMs)}ms · 范围 ${stats.minMs}–${stats.maxMs}ms")
                        result.runs.filter { it.backend == backend && it.error != null }.forEach { Text("第 ${it.round} 轮：${it.error}",style = MaterialTheme.typography.bodySmall) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(enabled = !busy,onClick = { pendingReport=benchmarkJob?.id; reportCsv=true; benchmarkFolder.launch(null) }) { Text("导出 CSV") }
                        OutlinedButton(enabled = !busy,onClick = { pendingReport=benchmarkJob?.id; reportCsv=false; benchmarkFolder.launch(null) }) { Text("导出 JSON") }
                    }
                }
            }
        }
        latest?.output?.performance?.let { selected ->
            val comparable = transcripts.mapNotNull { it.output?.performance }
                .filter { it.comparisonKey == selected.comparisonKey && it.audioMs == selected.audioMs }
                .takeLast(8)
            FeatureSection("性能对比","相同音频内容、模型文件元数据与主要识别参数的历史结果") {
                Text("解码与推理为墙钟耗时，不等于 GPU/NPU 独占计算时间；PSS 为采样进程内存。新建会话不等于系统冷启动。",style = MaterialTheme.typography.bodySmall)
                comparable.forEach { metric ->
                    Text(metric.selected+" · "+(if(metric.reused) "复用会话" else "新建会话")+
                        (if(metric.profile.isBlank()) "" else " · "+metric.profile),style = MaterialTheme.typography.titleSmall)
                    Text("初始化 ${metric.worker.initMs}ms · 解码与推理 ${metric.worker.recognitionMs}ms · 字幕生成 ${metric.worker.renderMs}ms · 写入 ${metric.worker.writeMs}ms")
                    val speed = metric.realtime?.let { "%.2f×".format(java.util.Locale.ROOT,it) } ?: "—"
                    val totalSpeed = metric.endToEndRealtime?.let { "%.2f×".format(java.util.Locale.ROOT,it) } ?: "—"
                    Text("识别倍率 $speed · 端到端 $totalSpeed · 总耗时 ${metric.totalMs}ms · 采样峰值PSS ${metric.worker.sampledPeakPssKiB/1024}MiB")
                    if (metric.backendDiagnostics.isNotBlank()) Text(metric.backendDiagnostics,style = MaterialTheme.typography.bodySmall)
                    HorizontalDivider()
                }
                if (comparable.size == 1) Text("使用相同音频与模型、保持识别参数不变，手动选择另一个可用后端后再次识别即可对比。",style = MaterialTheme.typography.bodySmall)
            }
        }
        FeatureSection("识别结果","编辑、保存并导出文本或字幕") {
        if (transcripts.isNotEmpty()) ParameterChoice("历史结果", transcripts, latest ?: transcripts.last(), !busy,display = { it.title }) { selectedId = it.id }
        OutlinedTextField(result, { result = it }, modifier = Modifier.fillMaxWidth().heightIn(min = 180.dp), label = { Text("识别结果（可编辑）") }, enabled = !busy && resultReady)
        OutlinedButton(enabled = !busy && resultReady, onClick = {
            val id = latest!!.id; val snapshot = result
            exporting = true
            scope.launch {
                try { withContext(Dispatchers.IO) { TaskCenter.saveTranscript(id,snapshot) }; status = "已保存修改" }
                catch (e: Exception) { status = e.message ?: "保存失败" }
                finally { exporting = false }
            }
        }) { Text("保存修改") }
        if(scriptChoices.size > 1) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            scriptChoices.filter { it != SpeechCore.ChineseScript.ORIGINAL }.forEach { target ->
                OutlinedButton(enabled = !busy && resultReady && result.isNotBlank(),onClick = {
                    val snapshot = result
                    exporting = true
                    scope.launch {
                        try {
                            result = withContext(Dispatchers.IO) { ChineseText.convert(snapshot,target) }
                            status = "已转换为"+target.label+"，可保存修改或导出"
                        } catch(e: Exception) { status = e.message ?: "字形转换失败" }
                        finally { exporting = false }
                    }
                },modifier = Modifier.weight(1f)) { Text(if(target == SpeechCore.ChineseScript.SIMPLIFIED) "转简体" else "转繁体") }
            }
        }
        OutlinedButton(modifier = Modifier.fillMaxWidth(),enabled = !busy && resultReady && result.isNotBlank(),onClick = {
            val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("识别结果",result))
            status = "已复制识别结果"
        }) { Text("复制结果") }
        Button(modifier = Modifier.fillMaxWidth(), enabled = !busy && resultReady && result.isNotBlank(), onClick = {
            exportFormat = resultFormat; offsetText = "0"; exportDialog = true
        }) { Text("导出文本 / 字幕") }
        if (exportDialog) AlertDialog(onDismissRequest = { exportDialog = false },title = { Text("导出设置") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ParameterChoice("导出格式",if (resultFormat == SpeechCore.Format.TXT) listOf(SpeechCore.Format.TXT) else SpeechCore.Format.entries,exportFormat,true) { exportFormat = it }
                if (resultFormat != SpeechCore.Format.TXT && exportFormat != SpeechCore.Format.TXT) {
                    OutlinedTextField(offsetText,{offsetText = it.take(12)},label = { Text("时间偏移（毫秒，可为负）") },singleLine = true)
                    Text("负偏移会裁剪零点之前的字幕。转换与偏移只影响导出文件，不修改原结果。",style = MaterialTheme.typography.bodySmall)
                }
                if(resultFormat == SpeechCore.Format.TXT) Text("纯文本没有时间戳，不能直接生成真实字幕。",style = MaterialTheme.typography.bodySmall)
            } },confirmButton = { TextButton(enabled = exportFormat == SpeechCore.Format.TXT || (offsetText.toLongOrNull()?.let { it in -86400000L..86400000L } == true),onClick = {
                exportDialog = false; folder.launch(null)
            }) { Text("选择保存目录") } },dismissButton = { TextButton(onClick = { exportDialog = false }) { Text("取消") } })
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
    choose: (SpeechCore.Acceleration) -> Unit
) {
    val chip = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else Build.HARDWARE
    val manufacturer = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER else Build.MANUFACTURER
    val qualcomm = manufacturer.contains("qualcomm",true) || chip.startsWith("SM",true) || Build.HARDWARE.contains("qcom",true)
    val hardware = if (qualcomm) "高通平台" else manufacturer
    Column(Modifier.fillMaxWidth(),verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("${Build.MODEL} · $chip · $hardware",style = MaterialTheme.typography.bodyMedium,color = MaterialTheme.colorScheme.primary)
        Text(if (probing) "正在检测原生运行库…" else "当前引擎：${engineLabel(engine)}",
            color = MaterialTheme.colorScheme.primary,style = MaterialTheme.typography.labelLarge)
        if (probing) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (problem != null) Text("QNN 初始化提示：$problem",color = MaterialTheme.colorScheme.error)
        Column(Modifier.selectableGroup(),verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val choices = listOf(
                Triple(SpeechCore.Acceleration.QNN_HTP,"高通 NPU（Hexagon HTP）","ONNX 引擎 · 实验性 NPU 加速，需兼容模型"),
                Triple(SpeechCore.Acceleration.QNN_GPU,"高通 GPU（Adreno QNN）","ONNX 引擎 · 实验性 GPU 加速，需兼容模型"),
                Triple(SpeechCore.Acceleration.VULKAN,"Vulkan GPU","Whisper · Vulkan 计算后端（实验，需真机验证）"),
                Triple(SpeechCore.Acceleration.AUTO,"自动选择","默认 CPU 兼容路径；可手动选择 GPU / NPU"),
                Triple(SpeechCore.Acceleration.CPU,"纯 CPU（兼容模式）","本地多线程推理")
            )
            choices.forEach { (backend,title,detail) ->
                val supported = backend == SpeechCore.Acceleration.AUTO || backend in SpeechBenchmark.supported(engine)
                val available = supported && backend in capabilities[engine].orEmpty()
                val active = selected == backend && supported
                val subtitle = detail + "\n" + when {
                    !supported && backend == SpeechCore.Acceleration.VULKAN -> "当前引擎尚未支持 Vulkan；请手动选择 Whisper.cpp"
                    !supported -> "Whisper.cpp 尚未接入 QNN；请手动选择 ONNX 引擎"
                    probing -> "检测中"
                    !available -> "运行库或设备后端未通过检测"
                    active -> "当前选择 · 实际推理仍需验证"
                    else -> "可选择"
                }
                EngineOption(title,subtitle,active,enabled && !probing && available) { choose(backend) }
            }
        }
        Text("硬件选择只作用于当前引擎，不再自动切换引擎。QNN 检测通过仅代表运行库可用。严格模式禁止 CPU 算子回退；混合模式允许 CPU 协同。",
            style = MaterialTheme.typography.bodySmall,color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedButton(modifier = Modifier.fillMaxWidth(),enabled = enabled && !probing,onClick = refresh) { Text("重新检测硬件后端") }
    }
}

private fun engineLabel(engine: SpeechCore.Engine): String = when(engine) {
    SpeechCore.Engine.WHISPER -> "Whisper.cpp"
    SpeechCore.Engine.SHERPA -> "SenseVoice"
    SpeechCore.Engine.WHISPER_ONNX -> "Whisper-ONNX"
}
