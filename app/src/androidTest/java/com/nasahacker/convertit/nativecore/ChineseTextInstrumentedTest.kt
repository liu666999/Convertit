package com.nasahacker.convertit.nativecore

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class ChineseTextInstrumentedTest {
    @Test fun simplifiedSubtitlesPreserveTimingAndOtherText() {
        val input = "1\r\n00:00:01,000 --> 00:00:02,000\r\n語音識別 & hello 2026\r\n\r\n"
        val expected = "1\r\n00:00:01,000 --> 00:00:02,000\r\n语音识别 & hello 2026\r\n\r\n"
        assertEquals(expected,ChineseText.convert(input,SpeechCore.ChineseScript.SIMPLIFIED))
    }
    @Test fun explicitJapaneseAndOriginalStayUnchanged() {
        val text = "日本語の音声認識"
        assertEquals(text,ChineseText.forRecognition(text,SpeechCore.Language.JAPANESE,SpeechCore.ChineseScript.SIMPLIFIED))
        assertEquals(text,ChineseText.convert(text,SpeechCore.ChineseScript.ORIGINAL))
    }
}
