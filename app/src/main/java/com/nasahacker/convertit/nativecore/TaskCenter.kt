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
    private val controls = mutableMapOf<String, () -> Unit>()
    @Synchronized private fun update(id: String, transform: (Job) -> Job) {
        state.value = state.value.map { if (it.id == id) transform(it) else it }
    }
    @Synchronized fun submit(kind: String, title: String, cancel: () -> Unit,
        work: ((String) -> Unit) -> Output): String {
        val id = UUID.randomUUID().toString()
        val stopped = AtomicBoolean(false)
        controls[id] = { stopped.set(true); cancel() }
        state.value = state.value + Job(id,kind,title)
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
    @Synchronized fun clearFinished() { state.value = state.value.filterNot { it.finished } }
}
