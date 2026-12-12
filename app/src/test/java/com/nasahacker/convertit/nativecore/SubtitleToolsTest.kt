package com.nasahacker.convertit.nativecore

import org.junit.Assert.*
import org.junit.Test

class SubtitleToolsTest {
    private val srt = "1\n00:00:01,000 --> 00:00:02,000\n你好 & hello\n\n"
    @Test fun convertWithOffset() {
        val vtt = SubtitleTools.convert(srt,SpeechCore.Format.SRT,SpeechCore.Format.VTT,500)
        assertEquals("WEBVTT\n\n00:00:01.500 --> 00:00:02.500\n你好 &amp; hello\n\n",vtt)
        assertEquals("你好 & hello\n",SubtitleTools.convert(vtt,SpeechCore.Format.VTT,SpeechCore.Format.TXT))
    }
    @Test fun clipNegative() {
        val vtt = SubtitleTools.convert(srt,SpeechCore.Format.SRT,SpeechCore.Format.VTT,-1500)
        assertTrue(vtt.contains("00:00:00.000 --> 00:00:00.500"))
        assertEquals("WEBVTT\n\n",SubtitleTools.convert(srt,SpeechCore.Format.SRT,SpeechCore.Format.VTT,-2000))
    }
    @Test(expected = IllegalArgumentException::class)
    fun noInventedTimestamps() {
        SubtitleTools.convert("hello",SpeechCore.Format.TXT,SpeechCore.Format.SRT)
    }
}
