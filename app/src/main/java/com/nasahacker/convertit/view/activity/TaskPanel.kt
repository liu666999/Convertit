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
    Column(Modifier.fillMaxSize(),verticalArrangement = Arrangement.spacedBy(12.dp)) {
        FeatureSection("任务中心","本地转换、拼接、识别与模型下载") {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(jobs.count { !it.finished }.toString(),style = MaterialTheme.typography.headlineMedium,color = MaterialTheme.colorScheme.primary)
                    Text("运行及等待",style = MaterialTheme.typography.labelMedium)
                }
                Column(Modifier.weight(1f)) {
                    Text(jobs.count { it.finished }.toString(),style = MaterialTheme.typography.headlineMedium)
                    Text("已结束",style = MaterialTheme.typography.labelMedium)
                }
            }
            Row {
                TextButton(onClick = { TaskCenter.cancelAll() }, enabled = jobs.any { !it.finished }) { Text("全部取消") }
                TextButton(onClick = { TaskCenter.clearFinished() },enabled = jobs.any { it.finished }) { Text("清除已结束") }
            }
        }
        if (jobs.isEmpty()) Text("暂无任务，处理音频后将在这里显示进度及结果。",color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyColumn(Modifier.weight(1f),verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(jobs.reversed(), key = { it.id }) { job ->
                Card(Modifier.fillMaxWidth(),shape = androidx.compose.foundation.shape.RoundedCornerShape(20.dp)) {
                    Column(Modifier.padding(16.dp),verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(job.kind + " · " + job.title,style = MaterialTheme.typography.titleMedium)
                        Text(job.status,style = MaterialTheme.typography.bodyMedium)
                        if (!job.finished) LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (!job.finished) TextButton(onClick = { TaskCenter.cancel(job.id) }) { Text("取消") }
                        if (job.finished) TextButton(onClick = { TaskCenter.remove(job.id) }) { Text("删除记录") }
                        if (job.output?.format != null) Text("识别结果已保存，可在语音识别页面查看")
                        if (job.output?.format == null) job.output?.let { output ->
                            if (job.kind == "性能测试") Text("性能报告已保存，可在语音识别页面查看和导出")
                            else Text(output.value)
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
