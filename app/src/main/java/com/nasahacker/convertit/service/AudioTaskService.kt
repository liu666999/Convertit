package com.nasahacker.convertit.service

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.nasahacker.convertit.nativecore.TaskCenter
import com.nasahacker.convertit.view.activity.ToolsActivity
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect

class AudioTaskService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observer: Job? = null
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "音频处理任务", NotificationManager.IMPORTANCE_LOW))
        }
        TaskCenter.initialize(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(ID, notification("准备任务", null, 0))
        intent?.getStringExtra("cancel")?.let { TaskCenter.cancel(it) }
        observer?.cancel()
        observer = scope.launch {
            TaskCenter.jobs.collect { jobs ->
                val pending = jobs.filterNot { it.finished }
                if (pending.isEmpty()) {
                    if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
                    else @Suppress("DEPRECATION") stopForeground(true)
                    stopSelf(startId)
                } else {
                    val current = pending.first()
                    getSystemService(Context.NOTIFICATION_SERVICE).let { it as NotificationManager }
                        .notify(ID, notification(current.kind + " · " + current.status, current.id, pending.size))
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun notification(message: String, jobId: String?, count: Int): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, ToolsActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("ConvertIt" + if (count > 0) " · $count 个任务" else "")
            .setContentText(message).setContentIntent(open).setOngoing(true)
            .setOnlyAlertOnce(true).setProgress(0,0,true)
        if (jobId != null) {
            val cancel = PendingIntent.getService(this, 1, Intent(this, AudioTaskService::class.java)
                .putExtra("cancel",jobId), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            builder.addAction(android.R.drawable.ic_menu_close_clear_cancel,"取消任务",cancel)
        }
        return builder.build()
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    companion object {
        private const val CHANNEL = "audio-tasks"
        private const val ID = 4201
        fun ensureRunning(context: Context): Boolean = runCatching {
            ContextCompat.startForegroundService(context, Intent(context, AudioTaskService::class.java))
            true
        }.getOrDefault(false)
    }
}
