package com.nasahacker.convertit.nativecore

import org.json.JSONObject

/** Wall-clock measurements. Decode and backend computation are not separated. */
data class WorkerMetrics(val initMs: Long, val recognitionMs: Long, val renderMs: Long,
    val workerMs: Long, val writeMs: Long, val sampledPeakPssKiB: Long)

data class SpeechPerformance(val comparisonKey: String, val engine: String, val model: String,
    val requested: String, val selected: String, val reused: Boolean, val profile: String,
    val audioMs: Long, val totalMs: Long, val prepareMs: Long, val worker: WorkerMetrics,
    val backendDiagnostics: String = "") {
    val realtime: Double? get() = if (audioMs > 0 && worker.recognitionMs > 0)
        audioMs.toDouble()/worker.recognitionMs else null
    val endToEndRealtime: Double? get() = if (audioMs > 0 && totalMs > 0) audioMs.toDouble()/totalMs else null
    fun toJson(): JSONObject = JSONObject()
        .put("key",comparisonKey).put("engine",engine).put("model",model)
        .put("requested",requested).put("selected",selected).put("reused",reused).put("profile",profile)
        .put("audio",audioMs).put("total",totalMs).put("prepare",prepareMs)
        .put("init",worker.initMs).put("recognition",worker.recognitionMs).put("render",worker.renderMs)
        .put("worker",worker.workerMs).put("write",worker.writeMs).put("peakPss",worker.sampledPeakPssKiB)
        .put("backendDiagnostics",backendDiagnostics.take(8192))
    companion object {
        fun fromJson(j: JSONObject): SpeechPerformance = SpeechPerformance(
            j.getString("key"),j.getString("engine"),j.getString("model"),j.getString("requested"),
            j.getString("selected"),j.getBoolean("reused"),j.getString("profile"),
            j.getLong("audio"),j.getLong("total"),j.getLong("prepare"),
            WorkerMetrics(j.getLong("init"),j.getLong("recognition"),j.getLong("render"),
                j.getLong("worker"),j.getLong("write"),j.getLong("peakPss")),j.optString("backendDiagnostics"))
    }
}
