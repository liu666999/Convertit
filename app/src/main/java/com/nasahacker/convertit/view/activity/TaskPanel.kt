package com.nasahacker.convertit.view.activity

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.unit.dp
import com.nasahacker.convertit.nativecore.TaskCenter

@Composable internal fun TaskPanel() {
    val jobs by TaskCenter.jobs.collectAsState()
    val context = LocalContext.current
    var error by remember { mutableStateOf<String?>(null) }
    if (error != null) AlertDialog(onDismissRequest = { error = null },title = { Text("提示") },text = { Text(error.orEmpty()) },confirmButton = { TextButton(onClick = { error = null }) { Text("关闭") } })
    Column(Modifier.fillMaxSize()) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("任务中心", style = MaterialTheme.typography.titleLarge)
            TextButton(onClick = { TaskCenter.cancelAll() }, enabled = jobs.any { !it.finished }) { Text("全部取消") }
            TextButton(onClick = { TaskCenter.clearFinished() }) { Text("清除已结束") }
        }
        Text("运行及等待：${jobs.count { !it.finished }} · 已结束：${jobs.count { it.finished }}")
        LazyColumn(Modifier.weight(1f),verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(jobs.reversed(), key = { it.id }) { job ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(job.kind + " · " + job.title)
                        Text(job.status)
                        if (!job.finished) TextButton(onClick = { TaskCenter.cancel(job.id) }) { Text("取消") }
                        if (job.finished) TextButton(onClick = { TaskCenter.remove(job.id) }) { Text("删除记录") }
                        if (job.output?.format != null) Text("识别结果已保存，可在语音识别页面查看")
                        if (job.output?.format == null) job.output?.let { output ->
                            Text(output.value)
                            if (job.kind in listOf("转换","拼接") && output.value.startsWith("content://")) {
                                val uri = Uri.parse(output.value)
                                Row {
                                    TextButton(onClick = {
                                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri,"audio/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }.onFailure { error = "无法打开音频：${it.message}" }
                                    }) { Text("播放") }
                                    TextButton(onClick = {
                                        runCatching { context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("audio/*").putExtra(Intent.EXTRA_STREAM,uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),"分享音频")) }.onFailure { error = "分享失败：${it.message}" }
                                    }) { Text("分享") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
