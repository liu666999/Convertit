package com.nasahacker.convertit.nativecore

import android.content.Context
import android.util.AtomicFile
import java.io.File

/** QNN DSP libraries are assets, never mistaken for ARM64 ELF libraries. */
object QnnRuntime {
    @Volatile private var prepared = false
    @Synchronized fun initialize(context: Context) {
        if (prepared) return
        val assets = context.assets
        val names = assets.list("qnn").orEmpty().filter { it.matches(Regex("libQnn[A-Za-z0-9_]*Skel\\.so")) }
        if (names.isEmpty()) { prepared = true; return }
        val directory = File(context.filesDir,"qnn-dsp-2.37.1")
        check(directory.isDirectory || directory.mkdirs())
        for (name in names) {
            val atomic = AtomicFile(File(directory,name))
            val stream = atomic.startWrite()
            try {
                assets.open("qnn/$name").use { it.copyTo(stream) }
                atomic.finishWrite(stream)
            } catch (e: Exception) { atomic.failWrite(stream); throw e }
        }
        val path = directory.absolutePath + ";" + context.applicationInfo.nativeLibraryDir + ";/vendor/lib/rfsa/adsp;/vendor/dsp;/system/lib/rfsa/adsp"
        prepared = SpeechCore.configureQnn(path)
    }
}
