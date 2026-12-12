package com.nasahacker.convertit.view.activity

import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.nasahacker.convertit.nativecore.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.concurrent.atomic.AtomicBoolean

@Composable
internal fun ModelStoragePanel(engine: SpeechCore.Engine,id: String,enabled: Boolean,revision: Int,changed: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val info by produceState<SpeechModels.ModelInfo?>(null,id,engine,revision) {
        value = withContext(Dispatchers.IO) { runCatching { SpeechModels.info(context,id,engine) }.getOrNull() }
    }
    var status by remember { mutableStateOf("") }
    var exporting by remember { mutableStateOf(false) }
    var restoreUri by remember { mutableStateOf<Uri?>(null) }
    var restoreId by remember { mutableStateOf("") }
    var migrateTo by remember { mutableStateOf<SpeechModels.Location?>(null) }
    val stop = remember { AtomicBoolean(false) }
    DisposableEffect(Unit) { onDispose { stop.set(true) } }
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) {
            val selected = id
            val selectedEngine = engine
            exporting = true
            stop.set(false)
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { exportModel(context,selected,selectedEngine,uri) { !stop.get() } }
                    status = "模型备份已导出"
                } catch(e: Exception) { status = e.message ?: "备份失败" }
                finally { exporting = false }
            }
        }
    }
    val pickBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            restoreUri = uri
            restoreId = ""
        }
    }
    key(engine) { ModelFolderPanel(engine,enabled && !exporting,changed) }
    val current = SpeechModels.location(context)
    Text(if (current == SpeechModels.Location.INTERNAL) "模型存储：内部私有目录" else "模型存储：外部应用专属目录")
    Text("两种目录都会随卸载删除。需要跨卸载保留时，请导出 ZIP 到普通文件夹。",style = MaterialTheme.typography.bodySmall)
    OutlinedButton(enabled = enabled && !exporting,onClick = {
        migrateTo = if(current == SpeechModels.Location.INTERNAL) SpeechModels.Location.EXTERNAL else SpeechModels.Location.INTERNAL
    },modifier = Modifier.fillMaxWidth()) { Text(if(current == SpeechModels.Location.INTERNAL) "迁移至外部存储" else "迁移回内部存储") }
    OutlinedButton(enabled = enabled && !exporting,onClick = { pickBackup.launch(arrayOf("application/zip","application/octet-stream")) },modifier = Modifier.fillMaxWidth()) { Text("恢复模型备份 ZIP") }
    migrateTo?.let { target ->
        AlertDialog(onDismissRequest = { migrateTo = null },title = { Text("迁移全部模型") },
            text = { Text("先复制并验证模型，成功后才切换位置。请确保目标存储有足够空间。") },
            confirmButton = { TextButton(onClick = {
                migrateTo = null
                exporting = true; stop.set(false)
                scope.launch {
                    try {
                        status = withContext(Dispatchers.IO) { SpeechModels.migrate(context,target) { !stop.get() } }
                        changed()
                    } catch(e: Exception) { status = e.message ?: "迁移失败" }
                    finally { exporting = false }
                }
            }) { Text("开始迁移") } },dismissButton = { TextButton(onClick = { migrateTo = null }) { Text("取消") } })
    }
    restoreUri?.let { uri ->
        AlertDialog(onDismissRequest = { restoreUri = null },title = { Text("恢复 " + engine.name + " 模型") },
            text = { Column {
                Text("仅恢复可信来源的备份。已有模型不会被覆盖。")
                OutlinedTextField(restoreId,{ restoreId = it },label = { Text("新模型标识（字母、数字、-、_）") },singleLine = true)
            } },confirmButton = { TextButton(enabled = restoreId.matches(Regex("[A-Za-z0-9_-]{1,80}")),onClick = {
                val target = restoreId
                val selectedEngine = engine
                restoreUri = null
                exporting = true; stop.set(false)
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { SpeechModels.restore(context,target,uri,selectedEngine) { !stop.get() } }
                        status = "模型恢复完成"
                        changed()
                    } catch(e: Exception) { status = e.message ?: "恢复失败" }
                    finally { exporting = false }
                }
            }) { Text("恢复") } },dismissButton = { TextButton(onClick = { restoreUri = null }) { Text("取消") } })
    }
    info?.let {
        Text("模型体积：%.1f MiB".format(java.util.Locale.ROOT,it.bytes/1048576.0),style = MaterialTheme.typography.bodyMedium)
        Text(it.directory,style = MaterialTheme.typography.bodySmall,color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedButton(enabled = enabled && !exporting,onClick = { create.launch("${it.id}.zip") },modifier = Modifier.fillMaxWidth()) { Text("导出模型备份 ZIP") }
    }
    if (exporting) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        TextButton(onClick = { stop.set(true) }) { Text("取消操作") }
    }
    if (status.isNotBlank()) Text(status)
}
private fun exportModel(context: android.content.Context,id: String,engine: SpeechCore.Engine,uri: Uri,active: ()->Boolean) {
    try {
        SpeechModels.acquire(context,id,engine).use { lease ->
            val dir = requireNotNull(lease.installed.model.parentFile)
            val names = listOf("model","tokens.txt","decoder.onnx","engine","model.sha256","tokens.txt.sha256","decoder.onnx.sha256")
            val stream = context.contentResolver.openOutputStream(uri,"w") ?: throw IOException("无法打开备份文件")
            ZipOutputStream(stream).use { zip ->
                val buffer = ByteArray(65536)
                for (name in names) {
                    val file = File(dir,name)
                    if (!file.isFile) continue
                    if (!active()) throw InterruptedIOException("备份已取消")
                    zip.putNextEntry(ZipEntry(name))
                    file.inputStream().use { input ->
                        while (true) {
                            if (!active()) throw InterruptedIOException("备份已取消")
                            val n = input.read(buffer)
                            if (n < 0) break
                            zip.write(buffer,0,n)
                        }
                    }
                    zip.closeEntry()
                }
                if (!active()) throw InterruptedIOException("备份已取消")
            }
        }
    } catch(e: Exception) {
        runCatching { DocumentsContract.deleteDocument(context.contentResolver,uri) }
        throw e
    }
}
