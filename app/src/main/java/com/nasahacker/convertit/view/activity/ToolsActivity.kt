package com.nasahacker.convertit.view.activity

import android.content.Intent
import android.os.Bundle
import android.os.Build
import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.Alignment
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.nasahacker.convertit.nativecore.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)
class ToolsActivity : ComponentActivity() {
    private var sharedUris by mutableStateOf(emptyList<Uri>())
    private fun acceptShared(intent: Intent?) {
        if (intent?.action !in listOf(Intent.ACTION_SEND,Intent.ACTION_SEND_MULTIPLE)) return
        val incoming = mutableListOf<Uri>()
        @Suppress("DEPRECATION")
        if (intent?.action == Intent.ACTION_SEND) intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { incoming.add(it) }
        else intent?.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { incoming.addAll(it) }
        intent?.clipData?.let { clip -> for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { incoming.add(it) } }
        sharedUris = incoming.filter { it.scheme == "content" }.distinct().take(1000)
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); acceptShared(intent) }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) acceptShared(intent)
        TaskCenter.initialize(applicationContext)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED && !getPreferences(MODE_PRIVATE).getBoolean("notification_requested",false)) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("notification_requested",true).apply()
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS),4201)
        }
        setContent {
            val preferences = remember { getSharedPreferences("ui-settings",MODE_PRIVATE) }
            var theme by rememberSaveable { mutableStateOf(preferences.getString("theme","system") ?: "system") }
            var dynamic by rememberSaveable { mutableStateOf(preferences.getBoolean("dynamic",true)) }
            val dark = theme == "dark" || (theme == "system" && isSystemInDarkTheme())
            val colors = when {
                dynamic && Build.VERSION.SDK_INT >= 31 && dark -> dynamicDarkColorScheme(this@ToolsActivity)
                dynamic && Build.VERSION.SDK_INT >= 31 -> dynamicLightColorScheme(this@ToolsActivity)
                dark -> darkColorScheme()
                else -> lightColorScheme()
            }
            MaterialExpressiveTheme(colorScheme = colors) {
                Tools(theme,dynamic,{ theme = it; preferences.edit().putString("theme",it).apply() },
                    { dynamic = it; preferences.edit().putBoolean("dynamic",it).apply() })
            }
        }
    }

    private data class Destination(val page: Int, val label: String, val icon: ImageVector)
    @Composable private fun Tools(theme: String, dynamic: Boolean, changeTheme: (String)->Unit, changeDynamic: (Boolean)->Unit) {
        var page by rememberSaveable { mutableStateOf(3) }
        var settings by rememberSaveable { mutableStateOf(false) }
        val holder = rememberSaveableStateHolder()
        LaunchedEffect(sharedUris) { if (sharedUris.isNotEmpty()) page = 3 }
        val jobs by TaskCenter.jobs.collectAsState()
        val pending = jobs.count { !it.finished }
        val tabs = listOf(Destination(3,"转换",Icons.Default.Refresh),Destination(0,"拼接",Icons.Default.List),
            Destination(1,"识别",Icons.Default.Edit),Destination(2,"任务",Icons.Default.Info))
        BackHandler(page != 3) { page = 3 }
        Scaffold(
            topBar = { TopAppBar(title = { Text("ConvertIt · " + tabs.first { it.page == page }.label) },
                actions = { IconButton(onClick = { settings = true }) { Icon(Icons.Default.Settings,"设置") } }) },
            bottomBar = {
                NavigationBar {
                    tabs.forEach { tab ->
                        NavigationBarItem(selected = page == tab.page,onClick = { page = tab.page },
                            icon = { if (tab.page == 2 && pending > 0) BadgedBox(badge = { Badge { Text(pending.toString()) } }) { Icon(tab.icon,null) } else Icon(tab.icon,null) },
                            label = { Text(tab.label) })
                    }
                }
            }
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp,vertical = 8.dp).imePadding()) {
                holder.SaveableStateProvider(page) { when(page) { 0 -> MergePanel(); 1 -> SpeechPanel(); 2 -> TaskPanel(); else -> MergePanel(true) } }
            }
        }
        if (settings) AlertDialog(onDismissRequest = { settings = false }, title = { Text("外观设置") },
            text = { Column {
                listOf("system" to "跟随系统","light" to "浅色","dark" to "深色").forEach { (value,label) ->
                    Row(verticalAlignment = Alignment.CenterVertically) { RadioButton(theme == value,{changeTheme(value)}); Text(label) }
                }
                Row(verticalAlignment = Alignment.CenterVertically) { Text("动态取色",Modifier.weight(1f)); Switch(dynamic,changeDynamic,enabled = Build.VERSION.SDK_INT >= 31) }
            } },confirmButton = { TextButton(onClick = { settings = false }) { Text("完成") } })
    }

    @Composable private fun MergePanel(converting: Boolean = false) {
        val sources = rememberSaveable(saver = listSaver<SnapshotStateList<Uri>,String>(
            save = { list -> list.take(1000).map { it.toString() } },
            restore = { list -> list.map { Uri.parse(it) }.toMutableStateList() })) { mutableStateListOf<Uri>() }
        LaunchedEffect(sharedUris) {
            if (converting && sharedUris.isNotEmpty()) {
                sharedUris.forEach { if (sources.size < 1000 && it !in sources) sources.add(it) }
                sharedUris = emptyList()
            }
        }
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
        val tags = rememberSaveable(saver = listSaver<SnapshotStateMap<String,String>,String>(
            save = { it.entries.flatMap { entry -> listOf(entry.key,entry.value) } },
            restore = { values -> mutableStateMapOf<String,String>().apply { values.chunked(2).filter { it.size == 2 }.forEach { put(it[0],it[1]) } } })) { mutableStateMapOf<String,String>() }
        var coverUri by rememberSaveable { mutableStateOf<Uri?>(null) }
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
        var destination by rememberSaveable { mutableStateOf<Uri?>(null) }
        val scope = rememberCoroutineScope()

        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> uris.forEach { uri -> runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }; if (sources.size < 1000 && uri !in sources) sources.add(uri) } }
        val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri -> if (uri != null) runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }; destination = uri }
        Column(Modifier.fillMaxSize().verticalScroll(androidx.compose.foundation.rememberScrollState()),verticalArrangement = Arrangement.spacedBy(12.dp)) {
            FeatureSection(if (converting) "音频转换" else "音频拼接",if (converting) "本地批量处理 · 高精度输出" else "按照列表顺序合并音频") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("已选择 ${sources.size} 个音频",Modifier.weight(1f),style = MaterialTheme.typography.titleMedium)
                Button(onClick = { picker.launch(arrayOf("audio/*","application/octet-stream")) }, enabled = task == null) { Text("添加") }
            }
            if (sources.isEmpty()) Text("请选择需要处理的音频文件", color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (sources.isNotEmpty()) LazyColumn(Modifier.heightIn(max = 320.dp),verticalArrangement = Arrangement.spacedBy(8.dp)) {
                itemsIndexed(sources,key = { _, uri -> uri.toString() }) { index, uri ->
                    Surface(shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                    Column(Modifier.fillMaxWidth().padding(10.dp),verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val displayName by produceState(initialValue = "音频 ${index+1}", key1 = uri) {
                            value = withContext(Dispatchers.IO) {
                                runCatching {
                                    contentResolver.query(uri,arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),null,null,null)
                                        ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                                }.getOrNull()?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                                    ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                                    ?: "音频 ${index+1}"
                            }
                        }
                        Text("${index+1}. $displayName", style = MaterialTheme.typography.titleMedium, maxLines = 2)
                        Row(horizontalArrangement = Arrangement.spacedBy(0.dp)) {
                        TextButton(onClick = { runCatching { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri,"audio/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }.onFailure { info = "没有可用的音频播放器" } }) { Text("播放") }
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
                }
            }
            }
            if (info != null) AlertDialog(onDismissRequest = { info = null },title = { Text("音频属性") },
                text = { Text(info.orEmpty(),Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) },
                confirmButton = { TextButton(onClick = { info = null }) { Text("关闭") } })
            FeatureSection("输出配置","设置音频格式、质量与保存位置") {
            OutlinedTextField(name, { name = it.take(120) }, modifier = Modifier.fillMaxWidth(),label = { Text("输出文件名") }, enabled = task == null,singleLine = true)
            Box(Modifier.fillMaxWidth()) {
                OutlinedButton(modifier = Modifier.fillMaxWidth(),onClick = { expanded = true }, enabled = task == null) { Text("输出格式 · " + format.name) }
                DropdownMenu(expanded, { expanded = false }) {
                    AudioCore.MergeFormat.values().forEach { f ->
                        DropdownMenuItem(text = { Text(f.name) }, onClick = { format = f; expanded = false })
                    }
                }
            }
            Text("${if (rate == "0") "原始采样率" else "$rate Hz"} · ${if (channels == "0") "原始声道" else "$channels 声道"} · ${if (format in listOf(AudioCore.MergeFormat.WAV,AudioCore.MergeFormat.FLAC)) "位深 $depth" else "$bitrate kbps"}",style = MaterialTheme.typography.bodyMedium,color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedButton(modifier = Modifier.fillMaxWidth(),onClick = { advanced = true }, enabled = task == null) { Text("高级参数与元数据") }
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
                                OutlinedTextField(tags[key].orEmpty(),{ tags[key] = it.take(2000) },label = { Text(label) })
                            }
                            OutlinedButton(onClick = { coverPicker.launch(arrayOf("image/jpeg","image/png")) }) { Text(if (coverUri == null) "替换封面" else "已选择新封面") }
                            if (coverUri != null) TextButton(onClick = { coverUri = null }) { Text("取消替换") }
                            Text("新封面覆盖保留选项。批量转换应用同一组标签。部分格式不支持所有标签或封面。")
                            }
                        }
                    }
                }, confirmButton = { TextButton(onClick = { advanced = false }, enabled = valid) { Text("确定") } })
            OutlinedButton(modifier = Modifier.fillMaxWidth(),onClick = { folder.launch(null) }, enabled = task == null) { Text(if (destination == null) "选择导出目录" else "更改导出目录") }
            Text(destination?.lastPathSegment?.substringAfterLast(':') ?: "默认保存至 Music/ConvertIt",style = MaterialTheme.typography.bodySmall)
            if (destination != null && Build.VERSION.SDK_INT >= 29) TextButton(enabled = task == null,onClick = { destination = null }) { Text("恢复默认目录") }
            if (Build.VERSION.SDK_INT < 29 && destination == null) Text("当前系统需要先选择导出目录")
            }
            FeatureSection("执行任务") {
            if (task != null) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Text(task?.status ?: jobs.lastOrNull { it.kind == kind }?.status.orEmpty())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(modifier = Modifier.weight(1f),enabled = task == null && sources.size >= (if (converting) 1 else 2) && name.isNotBlank() && valid && (Build.VERSION.SDK_INT >= 29 || destination != null), onClick = {
                    if (converting) {
                        sources.toList().forEachIndexed { index, uri ->
                            val outputName = if (sources.size == 1) name else "$name-${index+1}"
                            val job = ConvertTask(applicationContext, ConvertRequest(uri,outputName,format,rate.toInt(),channels.toInt(),depth.toInt(),0,bitrate.toInt(),compression.toInt(),destination,AudioCore.ConvertOptions(quality,if (format == AudioCore.MergeFormat.MP3) mp3Mode else AudioCore.Mp3Mode.CBR,if (format == AudioCore.MergeFormat.MP3 && mp3Mode == AudioCore.Mp3Mode.VBR) vbr.toIntOrNull() ?: 2 else 2,metadata,covers,if (format in listOf(AudioCore.MergeFormat.AAC,AudioCore.MergeFormat.M4A)) aacQuality else 0,tags.filterValues { it.isNotBlank() }.toMap()),coverUri))
                            TaskCenter.submit(kind,outputName,job::cancel) { report ->
                                TaskCenter.Output(job.run { p -> report(p.phase.name + (p.percent?.let { " $it%" } ?: "")) }.toString())
                            }
                        }
                    } else {
                    val job = MergeTask(this@ToolsActivity, MergeRequest(sources.toList(), name, format, rate.toInt(), channels.toInt(), depth.toInt(), gap.toInt(), bitrate.toInt(), compression.toInt(), destination, AudioCore.ConvertOptions(quality,if (format == AudioCore.MergeFormat.MP3) mp3Mode else AudioCore.Mp3Mode.CBR,if (format == AudioCore.MergeFormat.MP3 && mp3Mode == AudioCore.Mp3Mode.VBR) vbr.toIntOrNull() ?: 2 else 2,aacQuality = if (format in listOf(AudioCore.MergeFormat.AAC,AudioCore.MergeFormat.M4A)) aacQuality else 0)))
                    TaskCenter.submit("拼接", name, job::cancel) { report ->
                        val uri = job.run { p -> report(p.phase.name + (p.percent?.let { " $it%" } ?: "")) }
                        TaskCenter.Output(uri.toString())
                    }
                    }
                }) { Text(if (converting) "开始转换" else "开始拼接") }
                OutlinedButton(enabled = task != null, onClick = { task?.let { TaskCenter.cancel(it.id) } }) { Text("取消") }
            }
            }
            if (converting) TextButton(onClick = { startActivity(Intent(this@ToolsActivity, AboutActivity::class.java)) }) { Text("关于 / 开源信息") }
        }
    }
}
