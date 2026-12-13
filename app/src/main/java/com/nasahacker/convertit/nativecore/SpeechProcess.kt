package com.nasahacker.convertit.nativecore

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.*
import com.nasahacker.convertit.service.SpeechInferenceService
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Small Binder control messages; audio/model paths and transcript file stay on disk.
 * All public calls block and must run off the main thread. */
object SpeechProcess {
    internal const val RUN = 1
    internal const val PROBE = 2
    internal const val RELEASE = 3
    internal const val CANCEL = 4
    internal const val TERMINATE = 5
    internal const val RESET = 6
    internal const val DONE = 10
    internal const val ERROR = 11
    internal const val PROGRESS = 12
    internal const val BACKEND = 13
    internal const val REUSED = 14
    internal const val STAGE = 15
    internal const val HEARTBEAT = 16
    internal const val DIAGNOSTICS = 17
    private const val CONNECTED = 20
    private const val LOST = 21
    private const val DISCONNECTED = 22
    private val serial = Any()
    // Keep a successful reusable worker bound through the idle window, without
    // keeping a task's reply thread, callback or imported audio alive.
    private val idleExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r,"ConvertIt-ASR-idle").apply { isDaemon = true }
    }
    private var held: Pair<Context,ServiceConnection>? = null
    private var idleExpiry: ScheduledFuture<*>? = null
    private var idleGeneration = 0L
    private fun cancelIdleExpiry() {
        idleGeneration++
        idleExpiry?.cancel(false)
        idleExpiry = null
    }
    private fun dropHeld() {
        cancelIdleExpiry()
        held?.let { (app,connection) -> runCatching { app.unbindService(connection) } }
        held = null
    }
    private fun retainWorker(app: Context) {
        if (held == null) {
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, service: IBinder) {}
                override fun onServiceDisconnected(name: ComponentName) {}
                override fun onBindingDied(name: ComponentName) {}
                override fun onNullBinding(name: ComponentName) {}
            }
            if (!app.bindService(Intent(app,SpeechInferenceService::class.java),connection,Context.BIND_AUTO_CREATE)) {
                runCatching { app.unbindService(connection) }
                return
            }
            held = app to connection
        }
        cancelIdleExpiry()
        val generation = idleGeneration
        idleExpiry = idleExecutor.schedule({
            synchronized(serial) { if (generation == idleGeneration) dropHeld() }
        },30,TimeUnit.SECONDS)
    }

    class WorkerLost(message: String) : IOException(message)
    class VulkanFailed(message: String) : IOException(message)
    data class Probe(val capabilities: Map<SpeechCore.Engine,List<SpeechCore.Acceleration>>,
                     val problem: String?, val timestamps: Boolean)

    private class ProfileChanged : IOException("Vulkan 配置已切换，需重新连接推理进程")

    private fun call(context: Context, command: Int, request: Bundle = Bundle(),
                     callback: SpeechCore.Callback? = null,
                     profile: VulkanProfile = VulkanProfile.AUTO): Bundle = synchronized(serial) {
        cancelIdleExpiry()
        if (command != RELEASE) request.putInt("vulkanProfile",profile.ordinal)
        try {
            try { callOnce(context,command,request,callback) }
            catch (_: ProfileChanged) {
                // The service rejected the command before native work began.
                // Retry only the handshake mismatch, never a failed inference.
                dropHeld()
                callOnce(context,command,request,callback)
            }
        } catch (e: Throwable) {
            dropHeld()
            throw e
        }
    }

    private fun callOnce(context: Context, command: Int, request: Bundle,
                     callback: SpeechCore.Callback?): Bundle = synchronized(serial) {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Speech IPC must run on an IO thread" }
        val app = context.applicationContext
        val events = LinkedBlockingQueue<Message>()
        val repliesThread = HandlerThread("ConvertIt-ASR-replies").apply { start() }
        val reply = Messenger(Handler(repliesThread.looper) { msg ->
            events.offer(Message.obtain(msg))
            true
        })
        fun event(code: Int, obj: Any? = null) {
            events.offer(Message.obtain().apply { what = code; this.obj = obj })
        }
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) = event(CONNECTED, service)
            override fun onServiceDisconnected(name: ComponentName) = event(DISCONNECTED)
            override fun onBindingDied(name: ComponentName) = event(DISCONNECTED)
            override fun onNullBinding(name: ComponentName) = event(DISCONNECTED)
        }
        val death = IBinder.DeathRecipient { event(LOST) }
        var binder: IBinder? = null
        var bound = false
        var interrupted = false
        fun next(): Message? = try { events.poll(200,TimeUnit.MILLISECONDS) }
            catch (_: InterruptedException) { interrupted = true; null }
        try {
            bound = app.bindService(Intent(app, SpeechInferenceService::class.java),connection,Context.BIND_AUTO_CREATE)
            if (!bound) throw IOException("无法绑定独立语音推理进程")
            val deadline = SystemClock.elapsedRealtime() + 15000
            while (binder == null) {
                if (interrupted || callback?.keepGoing() == false) throw InterruptedIOException("识别已取消")
                if (SystemClock.elapsedRealtime() >= deadline) throw IOException("语音推理进程启动超时")
                val msg = next() ?: continue
                if (msg.what == LOST || msg.what == DISCONNECTED) throw WorkerLost("语音推理进程启动时退出")
                if (msg.what == CONNECTED) binder = msg.obj as IBinder
            }
            val remote = checkNotNull(binder)
            check(remote.queryLocalInterface("android.os.IMessenger") == null) { "推理服务未运行在独立进程" }
            remote.linkToDeath(death,0)
            val target = Messenger(remote)
            fun send(code: Int, data: Bundle = Bundle()) {
                try { target.send(Message.obtain(null,code).apply { this.data = data; replyTo = reply }) }
                catch (e: RemoteException) { throw WorkerLost("语音推理进程已退出：" + (e.message ?: "Binder 断开")) }
            }
            send(command,request)
            var cancelAt = 0L
            var terminateSent = false
            val start = SystemClock.elapsedRealtime()
            val stallLimit = request.getInt("stallMinutes").toLong() * 60000L
            val watchdog = SpeechWatchdog(start, stallLimit)
            var timeoutReason: String? = null
            var lastStage = "连接推理进程"
            var disconnected = false
            while (true) {
                val now = SystemClock.elapsedRealtime()
                if (!remote.isBinderAlive && events.isEmpty()) throw WorkerLost(timeoutReason ?: "独立语音推理进程已退出")
                if (cancelAt == 0L && remote.isBinderAlive) {
                    timeoutReason = when {
                        disconnected -> "语音推理服务连接已断开"
                        interrupted || callback?.keepGoing() == false -> null
                        command != RUN && now - start > 30000 -> "推理服务操作超时"
                        command == RUN && watchdog.expired(now) -> "识别长时间无阶段或音频进度：$lastStage"
                        else -> null
                    }
                    if (interrupted || callback?.keepGoing() == false || timeoutReason != null) {
                        cancelAt = now
                        callback?.onStage(timeoutReason ?: "正在取消识别")
                        send(CANCEL)
                    }
                }
                if (cancelAt != 0L && !terminateSent && now - cancelAt > 10000 && remote.isBinderAlive) {
                    terminateSent = true
                    send(TERMINATE)
                }
                val msg = next() ?: continue
                when (msg.what) {
                    DISCONNECTED -> { disconnected = true }
                    LOST -> throw WorkerLost(timeoutReason?.let { "$it；独立进程已终止" }
                        ?: "独立语音推理进程异常退出或已终止，请检查日志后重试")
                    DONE -> {
                        if (cancelAt != 0L) throw InterruptedIOException(timeoutReason ?: "语音操作已取消")
                        val reuse = command == RUN && request.getBoolean("reuse") &&
                            request.getString("profile").isNullOrEmpty() &&
                            request.getInt("acceleration") != SpeechCore.Acceleration.VULKAN.ordinal
                        // Acquire the idle binding before dropping this request's binding.
                        if (reuse) {
                            runCatching { retainWorker(app) }.onFailure { dropHeld() }
                        } else dropHeld()
                        return@synchronized msg.data
                    }
                    ERROR -> {
                        val error = msg.data.getString("error") ?: "独立语音推理失败"
                        if (msg.data.getBoolean("reset")) {
                            // The worker finished touching files before ERROR; discard its global Vulkan state.
                            try { send(RESET) } catch (_: WorkerLost) { /* Already exited. */ }
                            val resetDeadline = SystemClock.elapsedRealtime() + 10000
                            while (remote.isBinderAlive && SystemClock.elapsedRealtime() < resetDeadline) {
                                if (next()?.what == LOST) break
                            }
                            if (remote.isBinderAlive) throw WorkerLost("$error；推理进程重置未确认")
                        }
                        if (cancelAt != 0L) throw InterruptedIOException(timeoutReason ?: "语音操作已取消")
                        if (msg.data.getBoolean("profileMismatch")) throw ProfileChanged()
                        if (command == RUN && msg.data.getBoolean("reset")) throw VulkanFailed(error)
                        throw IOException(error)
                    }
                    PROGRESS -> {
                        val ms = msg.data.getLong("ms")
                        watchdog.progress(ms, now)
                        if (cancelAt == 0L) callback?.onProgress(ms)
                    }
                    STAGE -> {
                        val stage = msg.data.getString("stage").orEmpty()
                        if (stage != lastStage) { lastStage = stage; watchdog.stage(now) }
                        if (cancelAt == 0L) callback?.onStage(stage)
                    }
                    HEARTBEAT -> if (cancelAt == 0L) callback?.onHeartbeat(lastStage,
                        watchdog.idle(now),msg.data.getString("memory").orEmpty())
                    BACKEND -> if (cancelAt == 0L) {
                        watchdog.stage(now)
                        callback?.onBackend(msg.data.getInt("backend"))
                    }
                    REUSED -> if (cancelAt == 0L) callback?.onSessionReused(msg.data.getBoolean("reused"))
                    DIAGNOSTICS -> if (cancelAt == 0L) callback?.onDiagnostics(msg.data.getString("diagnostics").orEmpty())
                }
            }
            @Suppress("UNREACHABLE_CODE")
            error("Unreachable")
        } catch (e: RemoteException) {
            throw WorkerLost("独立语音推理进程连接断开")
        } finally {
            runCatching { binder?.unlinkToDeath(death,0) }
            if (bound) runCatching { app.unbindService(connection) }
            repliesThread.quitSafely()
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    fun probe(context: Context, profile: VulkanProfile = VulkanProfile.AUTO): Probe {
        val data = call(context,PROBE,profile=profile)
        val capabilities = SpeechCore.Engine.entries.associateWith { engine ->
            val flags = data.getInt("engine_"+engine.ordinal)
            SpeechCore.Acceleration.entries.filter { flags and (1 shl it.ordinal) != 0 }
        }
        return Probe(capabilities,data.getString("problem"),data.getBoolean("timestamps"))
    }

    fun releaseSession(context: Context) { call(context,RELEASE) }

    internal fun releaseAndGetWorkerPid(context: Context): Int = call(context,RELEASE).getInt("pid")

    fun transcribe(context: Context, input: File, model: File, tokens: File?, engine: SpeechCore.Engine,
        language: SpeechCore.Language, threads: Int, format: SpeechCore.Format, acceleration: SpeechCore.Acceleration,
        qnn: SpeechCore.QnnOptions, options: SpeechCore.RecognitionOptions, cacheDir: File?, profileDir: File?,
        callback: SpeechCore.Callback): String {
        val output = File.createTempFile("speech-result-", ".txt", input.parentFile)
        try {
            val data = Bundle().apply {
                putString("input",input.absolutePath); putString("model",model.absolutePath)
                putString("tokens",tokens?.absolutePath); putString("output",output.absolutePath)
                putString("cache",cacheDir?.absolutePath); putString("profile",profileDir?.absolutePath)
                putInt("engine",engine.ordinal); putInt("language",language.ordinal); putInt("threads",threads)
                putInt("format",format.ordinal); putInt("acceleration",acceleration.ordinal)
                putInt("strategy",qnn.strategy.ordinal); putInt("precision",qnn.precision.ordinal)
                putInt("performance",qnn.performance.ordinal); putBoolean("graphCache",qnn.graphCache)
                putBoolean("profiling",qnn.profiling); putInt("chunk",options.chunkSeconds); putLong("rangeStart",options.rangeStartMs); putLong("rangeEnd",options.rangeEndMs)
                putBoolean("quiet",options.skipQuietChunks); putBoolean("reuse",options.reuseSession)
                putBoolean("timestamps",options.whisperTimestamps); putInt("script",options.chineseScript.ordinal)
                putInt("stallMinutes",options.stallMinutes)
            }
            val metrics = call(context,RUN,data,callback,options.vulkanProfile)
            callback.onWorkerMetrics(WorkerMetrics(metrics.getLong("initMs",-1),metrics.getLong("recognitionMs",-1),
                metrics.getLong("renderMs",-1),metrics.getLong("workerMs",-1),metrics.getLong("writeMs",-1),
                metrics.getLong("peakPssKiB",0)))
            return output.readText(Charsets.UTF_8)
        } finally { output.delete() }
    }
}
