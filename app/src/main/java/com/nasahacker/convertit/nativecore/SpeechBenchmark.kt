package com.nasahacker.convertit.nativecore

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** Sequential new-session measurements, not cold OS/process cache benchmarks. */
class SpeechBenchmark(context: Context, private val base: SpeechRequest,
    private val backends: List<SpeechCore.Acceleration>, private val repetitions: Int) {
    private val app = context.applicationContext
    private val cancelled = AtomicBoolean(false)
    @Volatile private var active: SpeechTask? = null
    init {
        require(repetitions in 1..5 && backends.size in 2..3 && backends.distinct().size == backends.size)
        require(backends.all { it in supported(base.engine) })
    }
    fun cancel() { cancelled.set(true); active?.cancel() }

    fun run(report: (String) -> Unit): BenchmarkReport {
        val rows = mutableListOf<BenchmarkRun>()
        val blocked = mutableSetOf<SpeechCore.Acceleration>()
        var key: String? = null
        var audioMs: Long? = null
        var changed = false
        // Hold a model lease throughout the suite, including between repetitions.
        SpeechModels.acquire(app,base.modelId,base.engine).use {
            for ((index,backend) in order(backends,repetitions).withIndex()) {
                if (cancelled.get() || changed) break
                val round = index/backends.size+1
                if (backend in blocked) {
                    rows += BenchmarkRun(round,backend.name,null,"已跳过：该后端此前失败")
                    continue
                }
                if (backend == SpeechCore.Acceleration.VULKAN && VulkanRecovery.previous(app) != null) {
                    blocked += backend
                    rows += BenchmarkRun(round,backend.name,null,"Vulkan 上次任务未正常结束，需要手动允许重试")
                    continue
                }
                val label = "第 ${index+1}/${backends.size*repetitions} 项 · ${backend.name} · 第 $round 轮"
                report(label)
                val request = base.copy(acceleration=backend,
                    options=base.options.copy(reuseSession=false,skipQuietChunks=false),
                    qnn=base.qnn.copy(graphCache=false,profiling=false))
                val task = SpeechTask(app,request)
                active = task
                if (cancelled.get()) task.cancel()
                var metric: SpeechPerformance? = null
                try {
                    task.run { progress ->
                        metric = progress.performance ?: metric
                        report("$label · ${progress.phase.name} · 音频 ${progress.processedMs/1000}s · ${progress.diagnostics}")
                    }
                    val measured = checkNotNull(metric) { "未收到完整性能数据" }
                    check(measured.selected == backend.name) { "会话后端与请求不一致：${measured.selected}" }
                    check(!measured.reused) { "基准测试意外复用了模型会话" }
                    check(measured.audioMs > 0) { "未处理有效音频" }
                    check(measured.worker.recognitionMs > 0) { "识别耗时低于计时分辨率" }
                    if (key == null) { key = measured.comparisonKey; audioMs = measured.audioMs }
                    if (key != measured.comparisonKey || audioMs != measured.audioMs) {
                        changed = true
                        rows += BenchmarkRun(round,backend.name,null,"音频内容、模型或处理时长变化；停止本组对比")
                    } else rows += BenchmarkRun(round,backend.name,measured,null)
                } catch (e: Exception) {
                    rows += BenchmarkRun(round,backend.name,null,
                        if (cancelled.get()) "已取消" else (e.message ?: e.javaClass.simpleName).take(512))
                    // Do not repeatedly retry failed acceleration or clear Vulkan recovery markers.
                    blocked += backend
                } catch (e: LinkageError) {
                    rows += BenchmarkRun(round,backend.name,null,"原生运行库不可用")
                    blocked += backend
                } finally { active = null }
            }
        }
        return BenchmarkReport(base.engine.name,base.modelId,repetitions,backends.map { it.name },
            cancelled.get(),changed,rows)
    }

    companion object {
        fun supported(engine: SpeechCore.Engine): List<SpeechCore.Acceleration> =
            if (engine == SpeechCore.Engine.WHISPER)
                listOf(SpeechCore.Acceleration.CPU,SpeechCore.Acceleration.VULKAN)
            else listOf(SpeechCore.Acceleration.CPU,SpeechCore.Acceleration.QNN_GPU,SpeechCore.Acceleration.QNN_HTP)
        internal fun order(backends: List<SpeechCore.Acceleration>, repetitions: Int) =
            (0 until repetitions).flatMap { round ->
                val shift = round % backends.size
                backends.drop(shift) + backends.take(shift)
            }
    }
}

data class BenchmarkRun(val round: Int,val backend: String,val metric: SpeechPerformance?,val error: String?)
data class BenchmarkStats(val count: Int,val minMs: Long,val maxMs: Long,val medianMs: Double,val meanMs: Double,val stddevMs: Double) {
    companion object {
        fun of(values: List<Long>): BenchmarkStats? {
            if (values.isEmpty()) return null
            val ordered = values.sorted()
            val mean = values.average()
            val mid = ordered.size/2
            val median = if (ordered.size%2 == 0) (ordered[mid-1].toDouble()+ordered[mid])/2 else ordered[mid].toDouble()
            return BenchmarkStats(values.size,ordered.first(),ordered.last(),median,mean,
                kotlin.math.sqrt(values.map { (it-mean)*(it-mean) }.average()))
        }
    }
}

data class BenchmarkReport(val engine: String,val model: String,val repetitions: Int,val backends: List<String>,
    val cancelled: Boolean,val sourceChanged: Boolean,val runs: List<BenchmarkRun>) {
    fun stats(backend: String): BenchmarkStats? = BenchmarkStats.of(runs.filter { it.backend == backend }
        .mapNotNull { it.metric?.worker?.recognitionMs })
    fun summary(): String = "${runs.count { it.metric != null }}/${backends.size*repetitions} 项成功" +
        if (cancelled) " · 已取消" else if (sourceChanged) " · 输入变化" else ""
    fun json(): String = JSONObject().put("schema",1).put("engine",engine).put("model",model)
        .put("repetitions",repetitions).put("backends",JSONArray(backends))
        .put("cancelled",cancelled).put("sourceChanged",sourceChanged)
        .put("runs",JSONArray().apply { runs.forEach { r ->
            put(JSONObject().put("round",r.round).put("backend",r.backend)
                .put("metric",r.metric?.toJson() ?: JSONObject.NULL).put("error",r.error ?: JSONObject.NULL))
        } }).toString()
    fun csv(): String {
        fun cell(value: Any?): String {
            val raw = value?.toString().orEmpty()
            // Protect text fields opened in spreadsheet software from formula evaluation.
            val safe = if (raw.firstOrNull() in listOf('=','+','-','@','\t','\r','\n') && value is String) "'"+raw else raw
            return "\""+safe.replace("\"","\"\"")+"\""
        }
        val lines = mutableListOf(listOf("engine","model","round","requested","selected","profile","status","error",
            "audio_ms","prepare_ms","init_ms","decode_recognition_ms","render_ms","write_ms","worker_ms","total_ms",
            "recognition_realtime","end_to_end_realtime","sampled_peak_pss_kib","comparison_key","backend_diagnostics").joinToString(","))
        runs.forEach { r ->
            val m=r.metric
            lines += listOf(engine,model,r.round,r.backend,m?.selected,m?.profile,if(m!=null)"success" else "failed_or_skipped",r.error,
                m?.audioMs,m?.prepareMs,m?.worker?.initMs,m?.worker?.recognitionMs,m?.worker?.renderMs,m?.worker?.writeMs,m?.worker?.workerMs,m?.totalMs,
                m?.realtime,m?.endToEndRealtime,m?.worker?.sampledPeakPssKiB,m?.comparisonKey,m?.backendDiagnostics).joinToString(",") { cell(it) }
        }
        return lines.joinToString("\r\n")+"\r\n"
    }
    fun export(context: Context,tree: Uri,asCsv: Boolean): Uri {
        val dir=AudioCache.newWorkspace(context)
        try {
            val file=File(dir,"report")
            file.writeText(if(asCsv) "\uFEFF"+csv() else JSONObject(json()).toString(2),Charsets.UTF_8)
            val ext=if(asCsv)"csv" else "json"
            return AudioExport.exportToTree(context,file,tree,"speech-benchmark-${System.currentTimeMillis()}.$ext",
                if(asCsv)"text/csv" else "application/json")
        } finally { dir.deleteRecursively() }
    }
    companion object {
        fun parse(value: String): BenchmarkReport {
            val j=JSONObject(value)
            require(j.getInt("schema")==1)
            val b=j.getJSONArray("backends")
            val a=j.getJSONArray("runs")
            require(b.length() in 2..3 && a.length()<=15)
            return BenchmarkReport(j.getString("engine"),j.getString("model"),j.getInt("repetitions"),
                (0 until b.length()).map { b.getString(it) },j.getBoolean("cancelled"),j.getBoolean("sourceChanged"),
                (0 until a.length()).map { i ->
                    val r=a.getJSONObject(i)
                    BenchmarkRun(r.getInt("round"),r.getString("backend"),r.optJSONObject("metric")?.let { SpeechPerformance.fromJson(it) },
                        if(r.isNull("error")) null else r.getString("error"))
                })
        }
    }
}
