package com.nasahacker.convertit.nativecore

import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SpeechProcessInstrumentedTest {
    @Test fun workerIsRemoteAndPreservesMainWorkspace() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = AudioCache.newWorkspace(context)
        val marker = File(directory,"marker").apply { writeText("main process") }
        try {
            val pid = SpeechProcess.releaseAndGetWorkerPid(context)
            assertTrue(pid > 0)
            assertNotEquals(Process.myPid(),pid)
            assertEquals("main process",marker.readText())
        } finally { directory.deleteRecursively() }
    }
}
