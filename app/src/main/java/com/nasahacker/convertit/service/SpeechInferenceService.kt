package com.nasahacker.convertit.service

import android.app.Service
import android.content.Intent
import android.os.*
import android.os.Process
import android.util.Log
import com.nasahacker.convertit.nativecore.QnnRuntime
import com.nasahacker.convertit.nativecore.SpeechCore
import com.nasahacker.convertit.nativecore.SpeechProcess
import com.nasahacker.convertit.nativecore.VulkanCompatibility
import com.nasahacker.convertit.nativecore.VulkanProfile
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Same UID, private process. No TaskCenter, URI imports or cache initialization here. */
class SpeechInferenceService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    private val monitor = Executors.newSingleThreadScheduledExecutor()
    private val terminator = Executors.newSingleThreadScheduledExecutor()
    private class Active(val reply: Messenger, val cancelled: AtomicBoolean = AtomicBoolean()) {
        val death = IBinder.DeathRecipient { terminateIfRunning() }
        @Volatile var finished = false
        val peakPss = AtomicLong(0)
        fun samplePss(): Long {
            val value = runCatching { Debug.getPss() }.getOrDefault(0L)
            while (true) {
                val old = peakPss.get()
                if (value <= old || peakPss.compareAndSet(old,value)) return value
            }
        }
        var heartbeat: ScheduledFuture<*>? = null
        private var cancellationDeadline: ScheduledFuture<*>? = null
        @Synchronized fun scheduleTermination(executor: java.util.concurrent.ScheduledExecutorService) {
            if (!finished) cancellationDeadline = executor.schedule({ terminateIfRunning() },10,TimeUnit.SECONDS)
        }
        @Synchronized fun finish() {
            finished = true
            heartbeat?.cancel(false)
            cancellationDeadline?.cancel(false)
        }
        @Synchronized fun terminateIfRunning() {
            if (!finished) Process.killProcess(Process.myPid())
        }
    }
    private var active: Active? = null
    private var resetOwner: IBinder? = null
    private var poisoned = false
    private val handler = Handler(Looper.getMainLooper()) { msg ->
        handle(msg)
        true
    }
    private val messenger = Messenger(handler)
    override fun onBind(intent: Intent?): IBinder = messenger.binder

    private fun respond(reply: Messenger, code: Int, payload: Bundle = Bundle()) {
        try { reply.send(Message.obtain(null,code).apply { data = payload }) }
        catch (_: RemoteException) {
            // A late informational heartbeat must not kill a subsequently reused worker.
            if (code != SpeechProcess.HEARTBEAT) Process.killProcess(Process.myPid())
        }
    }

    private fun handle(msg: Message) {
        val reply = msg.replyTo ?: return
        if (msg.what == SpeechProcess.RESET) {
            if (active == null && resetOwner == reply.binder) Process.killProcess(Process.myPid())
            return
        }
        if (poisoned) {
            Process.killProcess(Process.myPid())
            return
        }
        if (msg.what == SpeechProcess.CANCEL || msg.what == SpeechProcess.TERMINATE) {
            val running = active ?: return
            if (running.reply.binder != reply.binder) return
            if (running.cancelled.compareAndSet(false,true)) {
                // Independent of native worker and main handler after cancellation is accepted.
                running.scheduleTermination(terminator)
            }
            if (msg.what == SpeechProcess.TERMINATE) {
                Log.w("ConvertItSpeech","Terminating unresponsive inference process on client request")
                running.terminateIfRunning()
            }
            return
        }
        if (msg.what !in listOf(SpeechProcess.RUN,SpeechProcess.PROBE,SpeechProcess.RELEASE)) return
        if (active != null) {
            respond(reply,SpeechProcess.ERROR,Bundle().apply { putString("error","推理进程正忙") })
            return
        }
        if (msg.what != SpeechProcess.RELEASE) {
            val profile = VulkanProfile.entries.getOrNull(msg.data.getInt("vulkanProfile")) ?: VulkanProfile.AUTO
            if (!VulkanCompatibility.ensure(profile)) {
                poisoned = true
                resetOwner = reply.binder
                handler.postDelayed({ Process.killProcess(Process.myPid()) },5000)
                respond(reply,SpeechProcess.ERROR,Bundle().apply {
                    putString("error","Vulkan 配置变更，需要重新启动推理进程")
                    putBoolean("reset",true)
                    putBoolean("profileMismatch",true)
                })
                return
            }
        }
        val running = Active(reply)
        try { reply.binder.linkToDeath(running.death,0) }
        catch (_: RemoteException) { return }
        active = running
        val request = Bundle(msg.data)
        val command = msg.what
        if (command == SpeechProcess.RUN) {
            running.heartbeat = monitor.scheduleWithFixedDelay({
                if (!running.finished) {
                    // PSS includes shared allocations proportionally; this is not GPU VRAM.
                    val memory = runCatching {
                        "推理进程 PSS " + (running.samplePss()/1024) + " MiB"
                    }.getOrDefault("")
                    if (!running.finished) respond(reply,SpeechProcess.HEARTBEAT,Bundle().apply { putString("memory",memory) })
                }
            },2,2,TimeUnit.SECONDS)
        }
        worker.execute {
            var code = SpeechProcess.DONE
            val result = try {
                when(command) {
                    SpeechProcess.RUN -> runInference(request,running)
                    SpeechProcess.PROBE -> probe()
                    else -> { SpeechCore.releaseSession(); Bundle().apply { putInt("pid",Process.myPid()) } }
                }
            } catch (e: Exception) {
                Log.e("ConvertItSpeech","Inference operation failed",e)
                code = SpeechProcess.ERROR
                Bundle().apply { putString("error",(e.message ?: e.javaClass.simpleName).take(8192)) }
            } catch (e: LinkageError) {
                Log.e("ConvertItSpeech","Native runtime unavailable",e)
                code = SpeechProcess.ERROR
                Bundle().apply { putString("error",(e.message ?: "原生运行库加载失败").take(8192)) }
            } catch (fatal: Throwable) {
                // Unexpected VM/native-wrapper failure: do not leave a live Binder with no task result.
                Log.e("ConvertItSpeech","Fatal inference worker failure",fatal)
                Process.killProcess(Process.myPid())
                throw fatal
            }
            running.finish()
            val reset = code == SpeechProcess.ERROR && command == SpeechProcess.RUN &&
                request.getInt("acceleration") == SpeechCore.Acceleration.VULKAN.ordinal
            if (reset) result.putBoolean("reset",true)
            handler.post {
                if (reset) {
                    poisoned = true
                    resetOwner = reply.binder
                    // Also retire the worker if the client disappears before acknowledging.
                    handler.postDelayed({ Process.killProcess(Process.myPid()) },5000)
                }
                active = null
                runCatching { reply.binder.unlinkToDeath(running.death,0) }
                respond(reply,code,result)
            }
        }
    }

    private fun probe(): Bundle {
        val readiness = runCatching { QnnRuntime.initialize(this) }
        val htpReady = readiness.getOrDefault(false)
        val detected = SpeechCore.Engine.entries.associateWith { SpeechCore.available(it) }
        val htpDetected = detected.values.any { SpeechCore.Acceleration.QNN_HTP in it }
        return Bundle().apply {
            putString("problem",readiness.exceptionOrNull()?.message?.take(8192)
                ?: if (htpDetected && !htpReady) "HTP DSP 运行环境未准备成功" else null)
            for ((engine,items) in detected) {
                val available = if (htpReady) items else items.filterNot { it == SpeechCore.Acceleration.QNN_HTP }
                putInt("engine_"+engine.ordinal,available.fold(0) { flags,item -> flags or (1 shl item.ordinal) })
            }
            putBoolean("timestamps",SpeechCore.supportsWhisperTimestamps())
        }
    }

    private fun runInference(data: Bundle, running: Active): Bundle {
        val workerStart = SystemClock.elapsedRealtime()
        running.samplePss()
        var nativeInit = -1L
        var nativeRecognition = -1L
        var nativeRender = -1L
        fun path(key: String): File = File(requireNotNull(data.getString(key)))
        fun optional(key: String): File? = data.getString(key)?.let { File(it) }
        fun stage(value: String) = respond(running.reply,SpeechProcess.STAGE,Bundle().apply { putString("stage",value) })
        stage("检查运行库与模型")
        val engine = SpeechCore.Engine.entries[data.getInt("engine")]
        val acceleration = SpeechCore.Acceleration.entries[data.getInt("acceleration")]
        if (acceleration == SpeechCore.Acceleration.QNN_HTP) {
            check(QnnRuntime.initialize(this)) { "HTP DSP 运行环境未准备成功" }
        }
        if (acceleration in listOf(SpeechCore.Acceleration.QNN_HTP,SpeechCore.Acceleration.QNN_GPU)) {
            check(acceleration in SpeechCore.available(engine)) { "QNN 后端未通过运行库检测，请重新检测或选择 CPU" }
        }
        val qnn = SpeechCore.QnnOptions(SpeechCore.QnnStrategy.entries[data.getInt("strategy")],
            SpeechCore.HtpPrecision.entries[data.getInt("precision")],
            SpeechCore.HtpPerformance.entries[data.getInt("performance")],
            data.getBoolean("graphCache"),data.getBoolean("profiling"))
        val options = SpeechCore.RecognitionOptions(data.getInt("chunk"),data.getBoolean("quiet"),
            data.getBoolean("reuse"),data.getBoolean("timestamps"),SpeechCore.ChineseScript.entries[data.getInt("script")],
            VulkanProfile.entries[data.getInt("vulkanProfile")],data.getInt("stallMinutes"),
            data.getLong("rangeStart",0),data.getLong("rangeEnd",-1))
        var lastProgress = 0L
        var lastProcessed = 0L
        var sentProcessed = 0L
        stage("加载模型与初始化后端")
        val text = SpeechCore.transcribe(path("input"),path("model"),optional("tokens"),engine,
            SpeechCore.Language.entries[data.getInt("language")],data.getInt("threads"),
            SpeechCore.Format.entries[data.getInt("format")],acceleration,qnn,options,optional("cache"),optional("profile"),
            object : SpeechCore.Callback {
                override fun keepGoing() = !running.cancelled.get()
                override fun onProgress(processedMs: Long) {
                    lastProcessed = maxOf(lastProcessed,processedMs)
                    val now = SystemClock.elapsedRealtime()
                    if (now-lastProgress < 200) return
                    lastProgress = now
                    sentProcessed = lastProcessed
                    respond(running.reply,SpeechProcess.PROGRESS,Bundle().apply { putLong("ms",sentProcessed) })
                }
                override fun onBackend(backend: Int) {
                    respond(running.reply,SpeechProcess.BACKEND,Bundle().apply { putInt("backend",backend) })
                    stage("音频解码与推理")
                }
                override fun onSessionReused(reused: Boolean) = respond(running.reply,SpeechProcess.REUSED,
                    Bundle().apply { putBoolean("reused",reused) })
                override fun onNativeTimings(initMs: Long, recognitionMs: Long, renderMs: Long) {
                    nativeInit = initMs; nativeRecognition = recognitionMs; nativeRender = renderMs
                }
                override fun onDiagnostics(value: String) = respond(running.reply,SpeechProcess.DIAGNOSTICS,
                    Bundle().apply { putString("diagnostics",value.take(8192)) })
            })
        check(!running.cancelled.get()) { "识别已取消" }
        if (lastProcessed > sentProcessed) respond(running.reply,SpeechProcess.PROGRESS,
            Bundle().apply { putLong("ms",lastProcessed) })
        stage("写入识别结果")
        val writeStart = SystemClock.elapsedRealtime()
        path("output").writeText(text,Charsets.UTF_8)
        val writeMs = SystemClock.elapsedRealtime()-writeStart
        running.samplePss()
        return Bundle().apply {
            putLong("initMs",nativeInit); putLong("recognitionMs",nativeRecognition); putLong("renderMs",nativeRender)
            putLong("workerMs",SystemClock.elapsedRealtime()-workerStart); putLong("writeMs",writeMs)
            putLong("peakPssKiB",running.peakPss.get())
        }
    }

    override fun onDestroy() {
        // A client should remain bound until completion or process death.
        // If Android destroys this service during work, terminate rather than
        // let native code continue accessing files after the client unbinds.
        if (active != null) Process.killProcess(Process.myPid())
        monitor.shutdownNow()
        terminator.shutdownNow()
        worker.shutdown()
        super.onDestroy()
        // Normal idle unbind must not kill a process that may be rebound immediately.
        // SpeechCore owns its bounded idle native-session cleanup. Failed Vulkan
        // sessions and changed profiles use the explicit retirement handshake.
    }
}
