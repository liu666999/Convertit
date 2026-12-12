package com.nasahacker.convertit

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.nasahacker.convertit.nativecore.AudioCache
import com.nasahacker.convertit.nativecore.AudioCore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(AndroidJUnit4::class)
class NativeConversionInstrumentedTest {
    @Test fun privateWorkspaceMp3ConversionDoesNotOverwrite() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = AudioCache.newWorkspace(context)
        try {
            val samples = 1600
            val wav = ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN)
            wav.put("RIFF".toByteArray()).putInt(36 + samples * 2).put("WAVEfmt ".toByteArray())
            wav.putInt(16).putShort(1.toShort()).putShort(1.toShort()).putInt(16000).putInt(32000)
                .putShort(2.toShort()).putShort(16.toShort()).put("data".toByteArray()).putInt(samples * 2)
            repeat(samples) { wav.putShort((kotlin.math.sin(it * 0.1) * 1000).toInt().toShort()) }
            val source = File(dir,"source.wav").apply { writeBytes(wav.array()) }
            val output = File(dir,"result.mp3").apply { writeText("existing") }
            val actual = AudioCore.convert(source,output,44100,2,24,AudioCore.MergeFormat.MP3,192,5,
                callback = object : AudioCore.ConcatenationCallback {
                    override fun keepGoing() = true
                    override fun onProgress(percent: Int) = Unit
                })
            assertEquals("existing",output.readText())
            assertNotEquals(output,actual)
            assertTrue(actual.isFile && actual.length() > 0)
        } finally { dir.deleteRecursively() }
    }
}
