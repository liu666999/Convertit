package com.nasahacker.convertit.nativecore

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Process-scoped sequential worker; independent of Activity and Compose lifecycle. */
object TaskCenter {
    data class Output(val value: String, val format: SpeechCore.Format? = null)
    data class Job(val id: String, val kind: String, val title: String,
        val status: String = "等待", val finished: Boolean = false, val output: Output? = null)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = kotlinx.coroutines.sync.Mutex()
    private val state = MutableStateFlow<List<Job>>(emptyList())
    val jobs = state.asStateFlow()
    private var appContext: android.content.Context? = null
    private var store: android.content.SharedPreferences? = null
    private val controls = mutableMapOf<String, () -> Unit>()
    @Synchronized fun initialize(context: android.content.Context) {
        if (store != null) return
        appContext = context.applicationContext
        store = context.applicationContext.getSharedPreferences("task-history", android.content.Context.MODE_PRIVATE)
        val saved = store?.getString("jobs", "[]") ?: "[]"
        val restored = runCatching {
            val array = org.json.JSONArray(saved)
            (0 until array.length()).map { i ->
                val item = array.getJSONObject(i)
                val output = if (item.has("value")) Output(item.getString("value"),
                    item.optString("format").takeIf { it.isNotEmpty() }?.let { SpeechCore.Format.valueOf(it) }) else null
                Job(item.getString("id"), item.getString("kind"), item.getString("title"),
                    if (item.optBoolean("finished")) item.getString("status") else "进程终止，任务中断",
                    true, output)
            }
        }.getOrDefault(emptyList())
        state.value = restored + state.value
        persist()
    }
    private fun persist() {
        val array = org.json.JSONArray()
        state.value.takeLast(100).forEach { job ->
            val item = org.json.JSONObject().put("id",job.id).put("kind",job.kind)
                .put("title",job.title).put("status",job.status).put("finished",job.finished)
            job.output?.let {
                // Bound preference size; large transcripts remain available in the current process.
                if (it.value.length <= 65536) {
                    item.put("value",it.value)
                    it.format?.let { f -> item.put("format",f.name) }
                }
            }
            array.put(item)
        }
        store?.edit()?.putString("jobs",array.toString())?.apply()
    }
    @Synchronized private fun update(id: String, transform: (Job) -> Job) {
        state.value = state.value.map { if (it.id == id) transform(it) else it }
        if (state.value.any { it.id == id && it.finished }) persist()
    }
    @Synchronized fun submit(kind: String, title: String, cancel: () -> Unit,
        work: ((String) -> Unit) -> Output): String {
        val id = UUID.randomUUID().toString()
        val stopped = AtomicBoolean(false)
        controls[id] = { stopped.set(true); cancel() }
        state.value = state.value + Job(id,kind,title)
        persist()
        appContext?.let { com.nasahacker.convertit.service.AudioTaskService.ensureRunning(it) }
        scope.launch {
            mutex.lock()
            try {
                if (stopped.get()) {
                    update(id) { it.copy(status = "已取消", finished = true) }
                } else {
                    update(id) { it.copy(status = "运行中") }
                    val output = work { message -> update(id) { it.copy(status = message) } }
                    update(id) { it.copy(status = "已完成", finished = true, output = output) }
                }
            } catch (e: Exception) {
                update(id) { it.copy(status = if (stopped.get()) "已取消" else e.message ?: "失败", finished = true) }
            } catch (e: LinkageError) {
                update(id) { it.copy(status = "原生库不可用", finished = true) }
            } finally {
                synchronized(this@TaskCenter) { controls.remove(id) }
                mutex.unlock()
            }
        }
        return id
    }
    @Synchronized fun cancel(id: String) { controls[id]?.invoke() }
    @Synchronized fun clearFinished() { state.value = state.value.filterNot { it.finished }; persist() }
}
