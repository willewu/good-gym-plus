package com.goodgym.cam

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder

/**
 * 只负责推流期间的前台通知与快捷停止；相机与 HTTP 服务由 MainActivity 持有。
 * 因此推流是"仅前台"契约：Activity 进入后台会主动停流，服务也不再粘性重启，
 * 避免系统重建服务后留下一条没有相机的假通知。
 * API 34 起 foregroundServiceType 必须在 Manifest 声明（已声明 camera）。
 */
class StreamForegroundService : Service() {

    companion object {
        // 渠道名创建后无法可靠修改，升级时换新 ID 并清理旧渠道
        private const val CHANNEL = "goodgym_stream_v2"
        private const val LEGACY_CHANNEL = "goodgym_stream"
        private const val NOTIFICATION_ID = 42
        private const val ACTION_STOP = "com.goodgym.cam.STOP"

        fun start(context: Context) {
            context.startForegroundService(Intent(context, StreamForegroundService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, StreamForegroundService::class.java))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            try {
                manager.deleteNotificationChannel(LEGACY_CHANNEL)
            } catch (_: Exception) {
                // 旧渠道可能本就不存在
            }
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "摄像头推流", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "推流期间保持此通知可见；点通知可回到 App，点停止可结束推流"
                }
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            MainActivity.stopHook?.invoke()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, StreamForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("GoodGYM Cam")
            .setContentText("正在推流给电脑（请保持 App 在前台）")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, "停止推流", stopIntent).build())
            .build()
        startForeground(NOTIFICATION_ID, notification)
        return START_NOT_STICKY
    }
}
