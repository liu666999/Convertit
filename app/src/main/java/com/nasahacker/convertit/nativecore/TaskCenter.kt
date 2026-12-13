package com.nasahacker.convertit.nativecore

import android.content.Context
import android.content.SharedPreferences
import android.util.AtomicFile
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Process-scoped FIFO worker. Transcript payloads live in private files, not preferences. */
object TaskCenter {
    data class Output(val value: String, val format: SpeechCore.Format? = null, val stored: Boolean = false, val summary: String = "", val performance: SpeechPerformance? = null)
    data class Job(val id: String, val kind: String, val title: String,
        val status: String = "等待", val finished: Boolean = false, val output: Output? = null)
    private data class Pending(val id: String, val stopped: AtomicBoolean, val work: ((String) -> Unit) -> Output)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Channel<Pending>(Channel.UNLIMITED)
    private val state = MutableStateFlow<List<Job>>(emptyList())
    val jobs = state.asStateFlow()
    private var appContext: Context? = null
    private var store: SharedPreferences? = null
    private val controls = mutableMapOf<String, () -> Unit>()
    init { scope.launch { for (pending in queue) execute(pending) } }

    private fun directory(): File = File(checkNotNull(appContext).filesDir, "task-transcripts").apply {
        check(isDirectory || mkdirs() || isDirectory)
    }
    private fun transcript(id: String): File {
        require(runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false))
        return File(directory(), "$id.txt")
    }
    private fun write(id: String, text: String) {
        val atomic = AtomicFile(transcript(id))
        val stream = atomic.startWrite()
        try { stream.write(text.toByteArray(Charsets.UTF_8)); atomic.finishWrite(stream) }
        catch (e: Exception) { atomic.failWrite(stream); throw e }
    }
    private fun stored(id: String, kind: String, output: Output): Output {
        if ((output.format == null && kind != "性能测试") || output.stored) return output
        write(id, output.value)
        return output.copy(value = "", stored = true)
    }
    @Synchronized fun initialize(context: Context) {
        if (store != null) return
        appContext = context.applicationContext
        store = context.applicationContext.getSharedPreferences("task-history", Context.MODE_PRIVATE)
        val array = runCatching { JSONArray(store?.getString("jobs", "[]") ?: "[]") }.getOrDefault(JSONArray())
        val restored = (0 until array.length()).mapNotNull { i ->
            runCatching {
                val item = array.getJSONObject(i)
                val id = item.getString("id")
                val kind = item.getString("kind")
                val format = item.optString("format").takeIf { it.isNotEmpty() }?.let { SpeechCore.Format.valueOf(it) }
                val performance = item.optJSONObject("performance")?.let { runCatching { SpeechPerformance.fromJson(it) }.getOrNull() }
                val output = if (item.optBoolean("stored") && (format != null || kind == "性能测试") &&
                    runCatching { AtomicFile(transcript(id)).openRead().use { true } }.getOrDefault(false))
                    Output("",format,true,item.optString("summary"),performance)
                    else if (item.has("value") && !item.optBoolean("stored"))
                        stored(id,kind,Output(item.getString("value"),format,summary = item.optString("summary"),performance = performance))
                    else null
                Job(id,kind,item.getString("title"),
                    if (item.optBoolean("finished")) item.getString("status") else "进程终止，任务中断",true,output)
            }.getOrNull()
        }
        state.value = restored
        persist()
    }
    private fun persist() {
        // Keep every pending task and the newest 100 finished tasks.
        val all = state.value
        val keep = all.filter { it.finished }.takeLast(100).map { it.id }.toSet()
        val retained = all.filter { !it.finished || it.id in keep }
        val array = JSONArray()
        retained.forEach { job ->
            val item = JSONObject().put("id",job.id).put("kind",job.kind)
                .put("title",job.title).put("status",job.status).put("finished",job.finished)
            job.output?.let {
                if (it.stored) item.put("stored",true) else item.put("value",it.value)
                it.format?.let { f -> item.put("format",f.name) }
                if (it.summary.isNotBlank()) item.put("summary",it.summary.take(512))
                it.performance?.let { performance -> item.put("performance",performance.toJson()) }
            }
            array.put(item)
        }
        store?.edit()?.putString("jobs",array.toString())?.apply()
        state.value = retained
        all.filter { it.finished && it.id !in keep && it.output?.stored == true }.forEach {
            runCatching { AtomicFile(transcript(it.id)).delete() }
        }
    }
    @Synchronized private fun update(id: String, transform: (Job) -> Job) {
        state.value = state.value.map { if (it.id == id) transform(it) else it }
        if (state.value.any { it.id == id && it.finished }) persist()
    }
    @Synchronized fun submit(kind: String, title: String, cancel: () -> Unit,
        work: ((String) -> Unit) -> Output): String {
        checkNotNull(appContext)
        val id = UUID.randomUUID().toString()
        val stopped = AtomicBoolean(false)
        controls[id] = { stopped.set(true); cancel() }
        state.value = state.value + Job(id,kind,title)
        persist()
        val foreground = com.nasahacker.convertit.service.AudioTaskService.ensureRunning(checkNotNull(appContext))
        if (!foreground) update(id) { it.copy(status = "等待（前台服务未启动）") }
        check(queue.trySend(Pending(id,stopped,work)).isSuccess)
        return id
    }
    private fun execute(p: Pending) {
        try {
            if (p.stopped.get()) update(p.id) { it.copy(status = "已取消", finished = true) }
            else {
                update(p.id) { it.copy(status = "运行中") }
                val result = p.work { message -> update(p.id) { if (it.finished) it else it.copy(status = message) } }
                val kind = state.value.firstOrNull { it.id == p.id }?.kind ?: error("任务记录不存在")
                val output = stored(p.id,kind,result)
                complete(p,output)
            }
        } catch (e: Exception) {
            update(p.id) { it.copy(status = if (p.stopped.get()) "已取消" else e.message ?: "失败", finished = true) }
        } catch (e: LinkageError) {
            update(p.id) { it.copy(status = "原生库不可用", finished = true) }
        } catch (e: AssertionError) {
            // A single assertion failure must not silently stop the FIFO consumer.
            android.util.Log.e("ConvertItTasks","Task assertion failed",e)
            update(p.id) { it.copy(status = "任务内部检查失败", finished = true) }
        } finally { synchronized(this) { controls.remove(p.id) } }
    }
    @Synchronized private fun complete(p: Pending,output: Output) {
        // A transcript has no external side effect: if cancelled before the
        // completion transition, discard the private result. Installed models and
        // exported audio may already have been published and must not be rolled back.
        if (p.stopped.get() && output.format != null) {
            if(output.stored) runCatching { AtomicFile(transcript(p.id)).delete() }
            update(p.id) { it.copy(status = "已取消",finished = true,output = null) }
        } else {
            update(p.id) {
                val prefix = if (p.stopped.get() && it.kind == "性能测试") "已取消（保留已测结果）" else "已完成"
                it.copy(status = if (output.summary.isBlank()) prefix else "$prefix · " + output.summary, finished = true, output = output)
            }
        }
    }
    @Synchronized fun readBenchmark(id: String): String {
        val job = state.value.firstOrNull { it.id == id && it.kind == "性能测试" } ?: error("性能报告已删除")
        val output = job.output ?: error("性能报告不可用")
        return if (output.stored) AtomicFile(transcript(id)).readFully().toString(Charsets.UTF_8) else output.value
    }
    @Synchronized fun readTranscript(id: String): String {
        val output = state.value.firstOrNull { it.id == id }?.output ?: error("结果已删除")
        require(output.format != null)
        return if (output.stored) AtomicFile(transcript(id)).readFully().toString(Charsets.UTF_8) else output.value
    }
    @Synchronized fun saveTranscript(id: String, text: String) {
        val output = state.value.firstOrNull { it.id == id }?.output ?: error("结果已删除")
        require(output.format != null)
        write(id,text)
        update(id) { it.copy(output = output.copy(value = "",stored = true)) }
    }
    @Synchronized fun cancel(id: String) { if(state.value.any { it.id == id && !it.finished }) controls[id]?.invoke() }
    @Synchronized fun cancelAll() { state.value.filter { !it.finished }.forEach { controls[it.id]?.invoke() } }
    @Synchronized fun remove(id: String) {
        val job = state.value.firstOrNull { it.id == id && it.finished } ?: return
        state.value = state.value.filterNot { it.id == id }
        persist()
        if (job.output?.stored == true) runCatching { AtomicFile(transcript(id)).delete() }
    }
    @Synchronized fun clearFinished() {
        val finished = state.value.filter { it.finished }
        state.value = state.value.filterNot { it.finished }
        persist()
        finished.filter { it.output?.stored == true }.forEach { runCatching { AtomicFile(transcript(it.id)).delete() } }
    }
}
