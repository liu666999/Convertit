package com.nasahacker.convertit.nativecore

import android.os.Build
import android.system.Os
import android.util.Log
import java.util.Locale

/** Process-wide ggml Vulkan settings must be established before native device enumeration.
 * Names verified against the pinned whisper.cpp revision a8d002c. */
enum class VulkanProfile(val label: String) {
    AUTO("自动适配"), STANDARD("标准模式"), COMPATIBLE("兼容模式"), FP32_DIAGNOSTIC("FP32 排查模式")
}

internal object VulkanCompatibility {
    // Static in the process, not the Service instance: Android may recreate a
    // bound service in an existing process with already initialized native globals.
    private var configured: VulkanProfile? = null
    @Synchronized fun ensure(profile: VulkanProfile): Boolean {
        configured?.let { return it == profile }
        configure(profile)
        configured = profile
        return true
    }
    internal fun settings(soc: String, hardware: String, profile: VulkanProfile = VulkanProfile.AUTO): Map<String,String> {
        val identity = "$soc $hardware"
        if (profile == VulkanProfile.STANDARD ||
            (profile == VulkanProfile.AUTO && !identity.uppercase(Locale.ROOT).contains("SM8850"))) return emptyMap()
        return linkedMapOf(
            "GGML_VK_DISABLE_COOPMAT" to "1",
            "GGML_VK_DISABLE_COOPMAT2" to "1",
            "GGML_VK_DISABLE_INTEGER_DOT_PRODUCT" to "1",
            "GGML_VK_DISABLE_BFLOAT16" to "1",
            "GGML_VK_SUBALLOCATION_BLOCK_SIZE" to "268435456"
        ).apply {
            if (profile == VulkanProfile.FP32_DIAGNOSTIC) put("GGML_VK_DISABLE_F16","1")
        }
    }
    private fun configure(profile: VulkanProfile) {
        val soc = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else ""
        val values = settings(soc,Build.HARDWARE,profile)
        for ((key,value) in values) {
            // Preserve an existing explicit override; these are experimental defaults.
            try { Os.setenv(key,value,false) }
            catch (e: Exception) { Log.w("ConvertItWhisper","Unable to set $key",e) }
        }
        Log.i("ConvertItWhisper","Vulkan profile: ${profile.name}; "+if (values.isEmpty()) "upstream defaults; SoC=$soc" else
            "conservative; "+values.keys.joinToString { "$it="+Os.getenv(it) })
    }
}
