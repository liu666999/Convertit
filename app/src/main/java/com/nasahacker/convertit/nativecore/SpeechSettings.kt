package com.nasahacker.convertit.nativecore

import android.content.Context

class SpeechSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("speech-settings",Context.MODE_PRIVATE)
    inline fun <reified T: Enum<T>> enum(key: String, fallback: T): T =
        runCatching { enumValueOf<T>(string(key,fallback.name)) }.getOrDefault(fallback)
    fun string(key: String, fallback: String = "") = runCatching { prefs.getString(key,fallback) ?: fallback }.getOrDefault(fallback)
    fun number(key: String, fallback: Int) = runCatching { prefs.getInt(key,fallback) }.getOrDefault(fallback)
    fun flag(key: String, fallback: Boolean = false) = runCatching { prefs.getBoolean(key,fallback) }.getOrDefault(fallback)
    fun model(engine: SpeechCore.Engine) = string("model-"+engine.name)
    fun saveVulkanProfile(profile: VulkanProfile) {
        prefs.edit().putString("vulkanProfile",profile.name).apply()
    }
    fun saveModel(engine: SpeechCore.Engine,id: String) {
        prefs.edit().putString("model-"+engine.name,id).apply()
    }
    fun save(engine: SpeechCore.Engine,acceleration: SpeechCore.Acceleration,language: SpeechCore.Language,
             format: SpeechCore.Format,threads: Int,qnn: SpeechCore.QnnOptions,options: SpeechCore.RecognitionOptions) {
        prefs.edit().putString("engine",engine.name).putString("acceleration",acceleration.name)
            .putString("language",language.name).putString("format",format.name).putInt("threads",threads)
            .putString("strategy",qnn.strategy.name).putString("precision",qnn.precision.name)
            .putString("performance",qnn.performance.name).putBoolean("graphCache",qnn.graphCache).putBoolean("profiling",qnn.profiling).putInt("chunk",options.chunkSeconds)
            .putBoolean("quiet",options.skipQuietChunks).putBoolean("reuse",options.reuseSession).putBoolean("whisperTimestamps",options.whisperTimestamps).putString("chineseScript",options.chineseScript.name).putString("vulkanProfile",options.vulkanProfile.name).putInt("stallMinutes",options.stallMinutes).apply()
    }
}
