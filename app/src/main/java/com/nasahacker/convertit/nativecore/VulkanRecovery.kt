package com.nasahacker.convertit.nativecore

import android.content.Context
import android.util.Log

/** Durable marker: a native signal, OS kill or hung-process termination bypasses finally.
 * An unfinished marker is not proof that the GPU caused the termination. */
object VulkanRecovery {
    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("vulkan-recovery",Context.MODE_PRIVATE)
    fun previous(context: Context): String? = prefs(context).getString("pending",null)
    @Synchronized fun begin(context: Context,modelId: String) {
        check(previous(context)==null) { "上次 Vulkan 任务未正常结束，请在识别界面确认重试或改用 CPU" }
        check(prefs(context).edit().putString("pending","$modelId · 初始化模型").commit()) { "无法保存 Vulkan 恢复记录" }
        Log.i("ConvertItWhisper","Vulkan task started: $modelId")
    }
    @Synchronized fun stage(context: Context,stage: String) {
        val old = previous(context) ?: return
        val model = old.substringBefore(" · ")
        if(!prefs(context).edit().putString("pending","$model · $stage").commit()) Log.w("ConvertItWhisper","Unable to update recovery marker")
        Log.i("ConvertItWhisper",stage)
    }
    @Synchronized fun finish(context: Context): Boolean = prefs(context).edit().remove("pending").commit()
}
