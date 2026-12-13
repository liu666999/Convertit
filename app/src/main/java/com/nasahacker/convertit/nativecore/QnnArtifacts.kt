package com.nasahacker.convertit.nativecore

import android.content.Context
import android.os.Build
import java.io.File
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.util.UUID
import android.util.JsonReader
import android.util.JsonToken

/** Disposable artifacts separate from model storage and backups. */
object QnnArtifacts {
    // Protect all artifacts from eviction or user clearing during native use.
    private val lifecycle = Any()
    fun <T> withArtifacts(block: () -> T): T = synchronized(lifecycle) { block() }
    private fun root(context: Context) = File(context.cacheDir,"qnn-context-v1")
    private fun sha(md: MessageDigest) = md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun qnn(request: SpeechRequest) = request.acceleration in listOf(SpeechCore.Acceleration.QNN_HTP,SpeechCore.Acceleration.QNN_GPU)
    fun cacheDirectory(context: Context,model: SpeechModels.Installed,request: SpeechRequest,active: ()->Boolean): File? {
        if (!request.qnn.graphCache || request.acceleration != SpeechCore.Acceleration.QNN_HTP) return null
        val md = MessageDigest.getInstance("SHA-256")
        val packageInfo = context.packageManager.getPackageInfo(context.packageName,0)
        val appVersion = packageInfo.versionName
        val identity = listOf("ctx-v2","qnn-2.52.0","ort-1.29.0",Build.FINGERPRINT,Build.HARDWARE,appVersion,packageInfo.lastUpdateTime.toString(),
            request.engine.name,request.language.name,request.threads.toString(),request.qnn.nativeFlags(request.acceleration).toString())
        identity.forEach { md.update(it.orEmpty().toByteArray(Charsets.UTF_8)); md.update(0.toByte()) }
        val files = listOfNotNull(model.model,model.tokens,File(model.model.parentFile,"decoder.onnx").takeIf { request.engine == SpeechCore.Engine.WHISPER_ONNX })
        for(file in files) {
            md.update(file.name.toByteArray(Charsets.UTF_8)); md.update(0.toByte())
            val fileDigest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer=ByteArray(256*1024)
                while(true) {
                    if(!active()) throw InterruptedIOException("计算图缓存准备已取消")
                    val n=input.read(buffer)
                    if(n<0) break
                    fileDigest.update(buffer,0,n)
                }
            }
            md.update(fileDigest.digest())
        }
        val directory = File(root(context),sha(md))
        val expired = root(context).listFiles().orEmpty().filter { it.isDirectory && it != directory }
            .sortedByDescending { it.lastModified() }.drop(3)
        // Cached ORT sessions may still own files in an old graph directory.
        // Release the idle native session before removing any graph directories.
        if (expired.isNotEmpty()) {
            SpeechProcess.releaseSession(context)
            expired.forEach { it.deleteRecursively() }
        }
        if (!directory.isDirectory && !directory.mkdirs()) return null
        directory.setLastModified(System.currentTimeMillis())
        return directory
    }
    fun profileDirectory(context: Context,request: SpeechRequest): File? {
        if (!request.qnn.profiling || !qnn(request)) return null
        return File(context.cacheDir,"qnn-profile-"+UUID.randomUUID()).apply { check(mkdirs()) }
    }
    fun clear(context: Context) = withArtifacts {
        SpeechProcess.releaseSession(context)
        check(!root(context).exists() || root(context).deleteRecursively()) { "无法清除计算图缓存" }
    }
    fun summarize(dir: File): String {
        data class Counts(var events: Long = 0,var micros: Double = 0.0)
        val providers = linkedMapOf<String,Counts>()
        val files = dir.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".json") }
        var incomplete = false
        for(file in files) {
            if(file.length()>64L*1024*1024) { incomplete=true; continue }
            try {
                // Stream event objects rather than allocating the entire profile and JSON tree.
                val local = linkedMapOf<String,Counts>()
                JsonReader(file.reader(Charsets.UTF_8)).use { reader ->
                    fun stringValue(): String = if(reader.peek()==JsonToken.STRING) reader.nextString() else { reader.skipValue(); "" }
                    reader.beginArray()
                    while(reader.hasNext()) {
                        if(reader.peek()!=JsonToken.BEGIN_OBJECT){ reader.skipValue(); continue }
                        var category=""
                        var name=""
                        var provider=""
                        var duration=Double.NaN
                        reader.beginObject()
                        while(reader.hasNext()) when(reader.nextName()) {
                            "cat" -> category=stringValue()
                            "name" -> name=stringValue()
                            "dur" -> if(reader.peek()==JsonToken.NUMBER) duration=reader.nextDouble() else reader.skipValue()
                            "args" -> if(reader.peek()==JsonToken.BEGIN_OBJECT) {
                                reader.beginObject()
                                while(reader.hasNext()) {
                                    if(reader.nextName()=="provider") provider=stringValue() else reader.skipValue()
                                }
                                reader.endObject()
                            } else reader.skipValue()
                            else -> reader.skipValue()
                        }
                        reader.endObject()
                        if(category=="Node" && name.endsWith("_kernel_time") && provider.isNotBlank() && duration.isFinite() && duration>=0) {
                            local.getOrPut(provider){Counts()}.apply { events++; micros+=duration }
                        }
                    }
                    reader.endArray()
                    check(reader.peek()==JsonToken.END_DOCUMENT)
                }
                // Merge only completely parsed traces.
                local.forEach { (provider,count) -> providers.getOrPut(provider){Counts()}.apply { events+=count.events; micros+=count.micros } }
            } catch(_: Exception) { incomplete=true }
        }
        if(providers.isEmpty()) return "诊断：未取得可用算子执行事件，无法确认硬件执行"+if(incomplete) "（日志不完整）" else ""
        val entries = providers.entries.joinToString(" / ") { (name,value) ->
            val label = when(name) { "QNNExecutionProvider" -> "QNN"; "CPUExecutionProvider" -> "CPU"; else -> name }
            "%s %d次 %.1fms".format(java.util.Locale.ROOT,label,value.events,value.micros/1000.0)
        }
        val qnnEvents = providers["QNNExecutionProvider"]?.events ?: 0
        val cpuEvents = providers["CPUExecutionProvider"]?.events ?: 0
        val observation = when {
            qnnEvents > 0 && cpuEvents > 0 -> "观察到 QNN 与 CPU 执行事件"
            qnnEvents > 0 -> "观察到 QNN 执行事件"
            cpuEvents > 0 -> "仅观察到 CPU 事件，尚未证实硬件执行"
            else -> "未观察到 QNN 执行事件"
        }
        return "ORT 算子事件 "+entries+" · "+observation+if(incomplete) "（部分日志）" else ""
    }
}
