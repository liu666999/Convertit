package com.nasahacker.convertit

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationManagerCompat
import com.nasahacker.convertit.util.Constants.CHANNEL_ID
import com.nasahacker.convertit.util.Constants.CHANNEL_NAME

class ConvertItApplication : Application() {
    companion object {
        lateinit var application: Application
    }
    override fun attachBaseContext(base: Context?) {
        super.attachBaseContext(base)
        application = this
    }


    override fun onCreate() {
        super.onCreate()
        // A bound inference process must never initialize the main process cache/task journal.
        val process = if (Build.VERSION.SDK_INT >= 28) Application.getProcessName() else
            runCatching { java.io.File("/proc/self/cmdline").readText().substringBefore('\u0000') }.getOrNull()
                ?: (getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager)
                    .runningAppProcesses?.firstOrNull { it.pid == android.os.Process.myPid() }?.processName
        if (process != packageName) return
        createNotificationChannel()
        com.nasahacker.convertit.nativecore.AudioCache.initialize(this)
        com.nasahacker.convertit.nativecore.TaskCenter.initialize(this)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = NotificationManagerCompat.from(this)
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_DEFAULT
            )
            manager.createNotificationChannel(channel)
        }
    }
}