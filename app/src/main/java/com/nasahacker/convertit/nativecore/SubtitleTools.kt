package com.nasahacker.convertit.nativecore

import java.util.Locale

/** Simple generated SRT/VTT cue conversion. Reject unsupported syntax instead of guessing. */
object SubtitleTools {
    data class Cue(val start: Long,val end: Long,val text: String)
    private val timePattern = Regex("""(\d{2,6}):(\d{2}):(\d{2})[,.](\d{3})""")
    private fun parseClock(value: String): Long {
        val m = timePattern.matchEntire(value.trim()) ?: error("无效字幕时间：$value")
        val (h,min,sec,ms) = m.destructured
        require(min.toInt() < 60 && sec.toInt() < 60) { "字幕时间超出范围" }
        return h.toLong()*3600000 + min.toLong()*60000 + sec.toLong()*1000 + ms.toLong()
    }
    private fun clock(ms: Long,separator: Char): String =
        String.format(Locale.ROOT,"%02d:%02d:%02d%c%03d",ms/3600000,ms/60000%60,ms/1000%60,separator,ms%1000)
    private fun escape(text: String) = text.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;")
    private fun unescape(text: String) = text.replace("&lt;","<").replace("&gt;",">").replace("&amp;","&")
    fun parse(text: String,format: SpeechCore.Format): List<Cue> {
        require(format != SpeechCore.Format.TXT)
        val normalized = text.removePrefix("\uFEFF").replace("\r\n","\n").replace('\r','\n').trim()
        val body = if(format == SpeechCore.Format.VTT) {
            require(normalized == "WEBVTT" || normalized.startsWith("WEBVTT\n")) { "缺少 WEBVTT 文件头" }
            normalized.removePrefix("WEBVTT").trim()
        } else normalized
        if(body.isBlank()) return emptyList()
        return body.split(Regex("\n[ \t]*\n+")).map { block ->
            val lines = block.lines()
            val i = if(lines.firstOrNull()?.contains(" --> ") == true) 0 else 1
            require(i < lines.size && (i==0 || lines[0].toIntOrNull()!=null)) { "不支持的字幕段落" }
            val timing = lines[i].split(" --> ")
            require(timing.size==2) { "字幕时间轴格式不正确" }
            val start = parseClock(timing[0]); val end = parseClock(timing[1])
            val payload = lines.drop(i+1).joinToString("\n").trim()
            require(end > start && payload.isNotBlank() && '\u0000' !in payload) { "字幕内容或时间无效" }
            Cue(start,end,if(format == SpeechCore.Format.VTT) unescape(payload) else payload)
        }
    }
    fun convert(text: String,from: SpeechCore.Format,to: SpeechCore.Format,offsetMs: Long = 0): String {
        require(offsetMs in -86400000L..86400000L)
        if(from == to && (offsetMs == 0L || from == SpeechCore.Format.TXT)) return text
        require(from != SpeechCore.Format.TXT) { "纯文本没有时间戳" }
        val cues = parse(text,from)
        if(to == SpeechCore.Format.TXT) return cues.joinToString("\n") { it.text } + if(cues.isEmpty()) "" else "\n"
        val shifted = cues.mapNotNull { cue ->
            val start = maxOf(0L,cue.start+offsetMs); val end = cue.end+offsetMs
            if(end<=start) null else cue.copy(start=start,end=end)
        }
        return buildString {
            if(to==SpeechCore.Format.VTT) append("WEBVTT\n\n")
            shifted.forEachIndexed { i,cue ->
                if(to==SpeechCore.Format.SRT) append(i+1).append('\n')
                val sep = if(to==SpeechCore.Format.SRT) ',' else '.'
                append(clock(cue.start,sep)).append(" --> ").append(clock(cue.end,sep)).append('\n')
                append(if(to==SpeechCore.Format.VTT) escape(cue.text) else cue.text).append("\n\n")
            }
        }
    }
}
