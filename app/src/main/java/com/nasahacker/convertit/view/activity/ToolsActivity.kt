package com.nasahacker.convertit.view.activity

import android.content.Intent
import android.os.Bundle
import android.os.Build
import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.nasahacker.convertit.nativecore.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ToolsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TaskCenter.initialize(applicationContext)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED && !getPreferences(MODE_PRIVATE).getBoolean("notification_requested",false)) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("notification_requested",true).apply()
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS),4201)
        }
        setContent {
            MaterialTheme(colorScheme = when {
                android.os.Build.VERSION.SDK_INT >= 31 && isSystemInDarkTheme() -> dynamicDarkColorScheme(this@ToolsActivity)
                android.os.Build.VERSION.SDK_INT >= 31 -> dynamicLightColorScheme(this@ToolsActivity)
                isSystemInDarkTheme() -> darkColorScheme()
                else -> lightColorScheme()
            }) {
                Surface(Modifier.fillMaxSize()) { Tools() }
            }
        }
    }

    @Composable private fun Tools() {
        var page by rememberSaveable { mutableStateOf(3) }
        val holder = rememberSaveableStateHolder()
        Column(Modifier.fillMaxSize().padding(16.dp)) {
            Text("ConvertIt", style = MaterialTheme.typography.headlineMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { page = 3 }) { Text("转换") }
                TextButton(onClick = { page = 0 }) { Text("拼接") }
                TextButton(onClick = { page = 1 }) { Text("语音识别") }
                TextButton(onClick = { page = 2 }) { Text("任务") }
            }
            holder.SaveableStateProvider(page) { when(page) { 0 -> MergePanel(); 1 -> SpeechPanel(); 2 -> TaskPanel(); else -> MergePanel(true) } }
        }
    }

    @Composable private fun MergePanel(converting: Boolean = false) {
        val sources = remember { mutableStateListOf<Uri>() }
        var format by rememberSaveable { mutableStateOf(AudioCore.MergeFormat.WAV) }
        var expanded by remember { mutableStateOf(false) }
        var name by rememberSaveable { mutableStateOf(if (converting) "converted" else "merged") }
        var rate by rememberSaveable { mutableStateOf("48000") }
        var channels by rememberSaveable { mutableStateOf("2") }
        var depth by rememberSaveable { mutableStateOf("24") }
        var gap by rememberSaveable { mutableStateOf("0") }
        var bitrate by rememberSaveable { mutableStateOf("192") }
        var compression by rememberSaveable { mutableStateOf("5") }
        var quality by rememberSaveable { mutableStateOf(AudioCore.Resampling.STANDARD) }
        var mp3Mode by rememberSaveable { mutableStateOf(AudioCore.Mp3Mode.CBR) }
        var vbr by rememberSaveable { mutableStateOf("2") }
        var aacQuality by rememberSaveable { mutableStateOf(0) }
        var metadata by rememberSaveable { mutableStateOf(false) }
        var covers by rememberSaveable { mutableStateOf(false) }
        val tags = remember { mutableStateMapOf<String,String>() }
        var coverUri by remember { mutableStateOf<Uri?>(null) }
        var info by remember { mutableStateOf<String?>(null) }
        var inspecting by remember { mutableStateOf(false) }
        val coverPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                runCatching { contentResolver.takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                coverUri = uri
            }
        }
        var advanced by remember { mutableStateOf(false) }
        val valid = (format != AudioCore.MergeFormat.MP3 || mp3Mode != AudioCore.Mp3Mode.VBR || (vbr.toIntOrNull() ?: -1) in 0..9) && ((converting && rate == "0") || (rate.toIntOrNull() ?: 0) in 8000..768000) &&
            ((converting && channels == "0") || (channels.toIntOrNull() ?: 0) in 1..8) &&
            (depth.toIntOrNull() in listOf(16,24,32,132,164) || (converting && depth == "0" && format in listOf(AudioCore.MergeFormat.WAV,AudioCore.MergeFormat.FLAC))) &&
            (gap.toIntOrNull() ?: -1) in 0..60000 &&
            (bitrate.toIntOrNull() ?: 0) in 1..1000 &&
            (compression.toIntOrNull() ?: -1) in 0..8 &&
            (format != AudioCore.MergeFormat.FLAC || (depth.toIntOrNull() in listOf(16,24,32) || (converting && depth == "0"))) &&
            (format in listOf(AudioCore.MergeFormat.WAV, AudioCore.MergeFormat.FLAC) || (channels.toIntOrNull() ?: 0) <= 2)
        var status by remember { mutableStateOf("") }
        val jobs by TaskCenter.jobs.collectAsState()
        val kind = if (converting) "转换" else "拼接"
        val task = jobs.lastOrNull { it.kind == kind && !it.finished }
        var destination by remember { mutableStateOf<Uri?>(null) }
        val scope = rememberCoroutineScope()

        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> uris.forEach { uri -> runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }; if (uri !in sources) sources.add(uri) } }
        val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri -> if (uri != null) runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }; destination = uri }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (converting) TextButton(onClick = { startActivity(Intent(this@ToolsActivity, MainActivity::class.java)) }) { Text("旧版转换") }
            Button(onClick = { picker.launch(arrayOf("audio/*", "application/octet-stream")) }, enabled = task == null) { Text("添加音频") }
            LazyColumn(Modifier.weight(1f)) {
                itemsIndexed(sources) { index, uri ->
                    Row {
                        Text(uri.lastPathSegment ?: uri.toString(), Modifier.weight(1f), maxLines = 2)
                        TextButton(enabled = !inspecting, onClick = {
                            inspecting = true
                            scope.launch {
                                try { info = withContext(Dispatchers.IO) {
                                    AudioImport.importUri(applicationContext,uri).use { AudioCore.inspect(it.file) }
                                } } catch (e: Exception) { info = e.message ?: "读取失败" }
                                catch (_: LinkageError) { info = "原生库不可用" }
                                finally { inspecting = false }
                            }
                        }) { Text("属性") }
                        TextButton(enabled = task == null && index > 0, onClick = {
                            val item = sources.removeAt(index); sources.add(index - 1, item)
                        }) { Text("上移") }
                        TextButton(enabled = task == null, onClick = { sources.removeAt(index) }) { Text("删除") }
                    }
                }
            }
            if (info != null) AlertDialog(onDismissRequest = { info = null },title = { Text("音频属性") },
                text = { Text(info.orEmpty(),Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) },
                confirmButton = { TextButton(onClick = { info = null }) { Text("关闭") } })
            OutlinedTextField(name, { name = it }, label = { Text("输出文件名") }, enabled = task == null)
            Box {
                OutlinedButton(onClick = { expanded = true }, enabled = task == null) { Text(format.name) }
                DropdownMenu(expanded, { expanded = false }) {
                    AudioCore.MergeFormat.values().forEach { f ->
                        DropdownMenuItem(text = { Text(f.name) }, onClick = { format = f; expanded = false })
                    }
                }
            }
            OutlinedButton(onClick = { advanced = true }, enabled = task == null) { Text("高级参数") }
            if (advanced) AlertDialog(onDismissRequest = { advanced = false },
                title = { Text("输出参数") },
                text = {
                    Column(Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                        OutlinedTextField(rate, { rate = it }, label = { Text(if (converting) "采样率 Hz（0保留原始）" else "采样率 Hz") })
                        OutlinedTextField(channels, { channels = it }, label = { Text(if (converting) "声道数（0保留原始）" else "声道数") })
                        OutlinedTextField(depth, { depth = it }, label = { Text(if (converting) "位深：0原始/16/24/32/132(F32)/164(F64)" else "位深：16/24/32/132(F32)/164(F64)") })
                        if (!converting) OutlinedTextField(gap, { gap = it }, label = { Text("间隔 ms") })
                        OutlinedTextField(bitrate, { bitrate = it }, label = { Text("码率 kbps") })
                        OutlinedTextField(compression, { compression = it }, label = { Text("FLAC 压缩等级") })
                        Column {
                            Text("重采样质量")
                            AudioCore.Resampling.values().forEach { q ->
                                Row { RadioButton(quality == q, { quality = q }); Text(q.name) }
                            }
                            if (format == AudioCore.MergeFormat.MP3) {
                                Text("MP3 码率模式")
                                AudioCore.Mp3Mode.values().forEach { m ->
                                    Row { RadioButton(mp3Mode == m, { mp3Mode = m }); Text(m.name) }
                                }
                                if (mp3Mode == AudioCore.Mp3Mode.VBR)
                                    OutlinedTextField(vbr, { vbr = it }, label = { Text("VBR 质量 0–9（0最高）") })
                            }
                            if (format in listOf(AudioCore.MergeFormat.AAC, AudioCore.MergeFormat.M4A)) {
                                Text("AAC 码率模式")
                                Row { RadioButton(aacQuality == 0, { aacQuality = 0 }); Text("目标码率") }
                                Row { RadioButton(aacQuality != 0, { aacQuality = 3 }); Text("VBR 质量 $aacQuality") }
                                if (aacQuality != 0) Slider(aacQuality.toFloat(), { aacQuality = it.toInt().coerceIn(1,5) }, valueRange = 1f..5f, steps = 3)
                            }
                            if (converting) {
                            Row { Checkbox(metadata, { metadata = it }); Text("保留元数据") }
                            Row { Checkbox(covers, { covers = it }); Text("保留封面") }
                            Text("标签编辑（留空不修改）")
                            listOf("title" to "标题","artist" to "艺术家","album" to "专辑","album_artist" to "专辑艺术家","date" to "日期","track" to "曲序","genre" to "流派","comment" to "备注").forEach { (key,label) ->
                                OutlinedTextField(tags[key].orEmpty(),{ tags[key] = it },label = { Text(label) })
                            }
                            OutlinedButton(onClick = { coverPicker.launch(arrayOf("image/jpeg","image/png")) }) { Text(if (coverUri == null) "替换封面" else "已选择新封面") }
                            if (coverUri != null) TextButton(onClick = { coverUri = null }) { Text("取消替换") }
                            Text("新封面覆盖保留选项。批量转换应用同一组标签。部分格式不支持所有标签或封面。")
                            }
                        }
                    }
                }, confirmButton = { TextButton(onClick = { advanced = false }, enabled = valid) { Text("确定") } })
            OutlinedButton(onClick = { folder.launch(null) }, enabled = task == null) { Text(if (destination == null) "选择导出目录（可选）" else "已选择目录") }
            Text(task?.status ?: jobs.lastOrNull { it.kind == kind }?.status.orEmpty())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = task == null && sources.size >= (if (converting) 1 else 2) && name.isNotBlank() && valid, onClick = {
                    if (converting) {
                        sources.toList().forEachIndexed { index, uri ->
                            val outputName = if (sources.size == 1) name else "$name-${index+1}"
                            val job = ConvertTask(applicationContext, ConvertRequest(uri,outputName,format,rate.toInt(),channels.toInt(),depth.toInt(),0,bitrate.toInt(),compression.toInt(),destination,AudioCore.ConvertOptions(quality,mp3Mode,vbr.toIntOrNull() ?: 2,metadata,covers,if (format in listOf(AudioCore.MergeFormat.AAC,AudioCore.MergeFormat.M4A)) aacQuality else 0,tags.filterValues { it.isNotBlank() }.toMap()),coverUri))
                            TaskCenter.submit(kind,outputName,job::cancel) { report ->
                                TaskCenter.Output(job.run { p -> report(p.phase.name + (p.percent?.let { " $it%" } ?: "")) }.toString())
                            }
                        }
                    } else {
                    val job = MergeTask(this@ToolsActivity, MergeRequest(sources.toList(), name, format, rate.toInt(), channels.toInt(), depth.toInt(), gap.toInt(), bitrate.toInt(), compression.toInt(), destination, AudioCore.ConvertOptions(quality,mp3Mode,vbr.toIntOrNull() ?: 2,aacQuality = if (format in listOf(AudioCore.MergeFormat.AAC,AudioCore.MergeFormat.M4A)) aacQuality else 0)))
                    TaskCenter.submit("拼接", name, job::cancel) { report ->
                        val uri = job.run { p -> report(p.phase.name + (p.percent?.let { " $it%" } ?: "")) }
                        TaskCenter.Output(uri.toString())
                    }
                    }
                }) { Text(if (converting) "开始转换" else "开始拼接") }
                OutlinedButton(enabled = task != null, onClick = { task?.let { TaskCenter.cancel(it.id) } }) { Text("取消") }
            }
        }
    }
}
