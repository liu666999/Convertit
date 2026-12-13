package com.nasahacker.convertit.nativecore

import android.os.Build
import androidx.annotation.RequiresApi
import com.nasahacker.convertit.nativecore.SpeechCore.ChineseScript
import com.nasahacker.convertit.nativecore.SpeechCore.Language

/** Offline system ICU. Do not normalize explicit non-Chinese recognition languages. */
object ChineseText {
    private val supported: List<ChineseScript> by lazy {
        if(Build.VERSION.SDK_INT >= 29) Api29.available() else listOf(ChineseScript.ORIGINAL)
    }
    fun available(): List<ChineseScript> = supported
    fun defaultScript(): ChineseScript = ChineseScript.SIMPLIFIED.takeIf { it in available() } ?: ChineseScript.ORIGINAL
    fun appliesTo(language: Language): Boolean =
        language in listOf(Language.AUTO,Language.CHINESE,Language.CANTONESE)
    fun forRecognition(text: String,language: Language,script: ChineseScript): String =
        if(appliesTo(language)) convert(text,script) else text
    fun convert(text: String,script: ChineseScript): String {
        if(script==ChineseScript.ORIGINAL || text.isEmpty()) return text
        require(script in available() && Build.VERSION.SDK_INT >= 29) { "当前系统不支持所选简繁转换" }
        return Api29.convert(text,script)
    }
    @RequiresApi(29)
    private object Api29 {
        private fun id(script: ChineseScript): String = when(script) {
            ChineseScript.SIMPLIFIED -> "Traditional-Simplified"
            ChineseScript.TRADITIONAL -> "Simplified-Traditional"
            ChineseScript.ORIGINAL -> error("No conversion required")
        }
        fun available(): List<ChineseScript> = ChineseScript.entries.filter {
            it == ChineseScript.ORIGINAL || runCatching { android.icu.text.Transliterator.getInstance(id(it)) }.isSuccess
        }
        private val han = Regex("\\p{IsHan}")
        private val lines = Regex("[^\\r\\n]+")
        fun convert(text: String,script: ChineseScript): String {
            val transliterator = android.icu.text.Transliterator.getInstance(id(script))
            // Generated subtitle headers, indexes, timing lines and line endings are
            // unchanged. Convert each Han-containing text line in its own context.
            return lines.replace(text) { match ->
                if(han.containsMatchIn(match.value)) transliterator.transliterate(match.value) else match.value
            }
        }
    }
}
