package com.nasahacker.convertit.nativecore

import android.os.Build
import android.system.Os
import android.util.Log
import java.util.Locale

/** Process-wide ggml Vulkan settings must be established before native device enumeration.
 * Names verified against the pinned whisper.cpp revision a8d002c. */
internal object VulkanCompatibility {
    internal fun settings(soc: String, hardware: String): Map<String,String> {
        val identity = "$soc $hardware"
        if (!identity.uppercase(Locale.ROOT).contains("SM8850")) return emptyMap()
        return linkedMapOf(
            "GGML_VK_DISABLE_COOPMAT" to "1",
            "GGML_VK_DISABLE_COOPMAT2" to "1",
            "GGML_VK_DISABLE_INTEGER_DOT_PRODUCT" to "1",
            "GGML_VK_DISABLE_BFLOAT16" to "1",
            "GGML_VK_SUBALLOCATION_BLOCK_SIZE" to "268435456"
        )
    }
    fun configure() {
        val soc = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else ""
        val values = settings(soc,Build.HARDWARE)
        for ((key,value) in values) {
            // Preserve an existing explicit override; these are experimental defaults.
            try { Os.setenv(key,value,false) }
            catch (e: Exception) { Log.w("ConvertItWhisper","Unable to set $key",e) }
        }
        Log.i("ConvertItWhisper","Vulkan profile: "+if (values.isEmpty()) "upstream defaults; SoC=$soc" else
            "SM8850 conservative; "+values.keys.joinToString { "$it="+Os.getenv(it) })
    }
}
