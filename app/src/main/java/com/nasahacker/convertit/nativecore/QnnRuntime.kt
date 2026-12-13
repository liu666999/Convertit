package com.nasahacker.convertit.nativecore

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import java.io.File

/** QNN DSP libraries are assets, never mistaken for ARM64 ELF libraries. */
object QnnRuntime {
    @Volatile private var prepared = false
    @Synchronized fun initialize(context: Context): Boolean {
        if (prepared) return true
        val assets = context.assets
        val names = assets.list("qnn").orEmpty().filter { it.matches(Regex("libQnn[A-Za-z0-9_]*Skel\\.so")) }
        if (names.isEmpty()) {
            Log.w("ConvertItQnn","No packaged Hexagon skeletons")
            return false
        }
        val directory = File(context.filesDir,"qnn-dsp-2.52.0")
        check(directory.isDirectory || directory.mkdirs())
        for (name in names) {
            val atomic = AtomicFile(File(directory,name))
            val stream = atomic.startWrite()
            try {
                assets.open("qnn/$name").use { it.copyTo(stream) }
                atomic.finishWrite(stream)
            } catch (e: Exception) { atomic.failWrite(stream); throw e }
        }
        // Match the reference GPT-SoVITS Android FastRPC search paths while retaining
        // our extracted Hexagon payload. Do not reuse the reference V73 model binaries.
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val path = listOf(directory.absolutePath,nativeDir,"/vendor/lib/rfsa/adsp","/vendor/dsp/cdsp",
            "/vendor/dsp","/system/lib/rfsa/adsp","/system/vendor/lib/rfsa/adsp","/dsp").joinToString(";")
        android.system.Os.setenv("ADSP_LIBRARY_PATH",path,true)
        android.system.Os.setenv("LD_LIBRARY_PATH","$nativeDir:/vendor/lib64:/system/lib64",false)
        prepared = SpeechCore.configureQnn(path)
        Log.i("ConvertItQnn","QNN 2.52 DSP configuration: prepared=$prepared; assets="+names.sorted().joinToString())
        return prepared
    }
}
