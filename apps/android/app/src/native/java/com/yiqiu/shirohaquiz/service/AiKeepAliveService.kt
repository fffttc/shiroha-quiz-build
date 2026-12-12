package com.yiqiu.shirohaquiz.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

private const val NOTIF_ID = 1001
private const val CHANNEL_ID = "ai_keepalive"
private const val CHANNEL_NAME = "AI 补解析"
private const val ACTION_STOP = "com.yiqiu.shirohaquiz.action.STOP_KEEP_ALIVE"

class AiKeepAliveService : Service() {

    private fun buildNotification(): android.app.Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW).apply {
                    description = "补解析进行中，切到后台仍会继续"
                }
            )
        }
        val stopIntent = Intent(this, AiKeepAliveService::class.java).apply { action = ACTION_STOP }
        val stopPending =
            PendingIntent.getService(this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("AI 补解析进行中")
            .setContentText("切到其它应用或锁屏也会继续")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消", stopPending)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, buildNotification())
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}

object AiKeepAlive {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun start(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
                return false
            }
        }
        val intent = Intent(context, AiKeepAliveService::class.java)
        ContextCompat.startForegroundService(context, intent)
        return true
    }

    fun stop(context: Context) {
        context.stopService(Intent(context, AiKeepAliveService::class.java))
    }
}
