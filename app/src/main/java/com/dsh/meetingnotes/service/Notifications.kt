package com.dsh.meetingnotes.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.dsh.meetingnotes.MainActivity
import com.dsh.meetingnotes.R

/**
 * 常驻通知。
 *
 * 前台服务必须有通知，否则 Android 会在 5 秒内杀掉服务。
 * 通知里放一个"停止"按钮，这样用户息屏后不解锁也能结束会议。
 */
object Notifications {

    const val CHANNEL_ID = "meeting_recording"
    const val NOTIFICATION_ID = 1001

    const val ACTION_STOP = "com.dsh.meetingnotes.action.STOP"
    const val ACTION_EXTRA_STOP = "com.dsh.meetingnotes.extra.STOP_RECORDING"

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return

        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notification_channel_name),
            // 会议记录属于"用户正在进行的操作"，用 LOW：不出声、不震动，但常驻可见
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "会议转写进行中的常驻提示"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    fun build(
        context: Context,
        title: String,
        text: String,
        elapsed: String
    ): Notification {
        ensureChannel(context)

        val openIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            pendingFlags()
        )

        val stopIntent = PendingIntent.getService(
            context,
            1,
            Intent(context, RecorderService::class.java).apply {
                action = ACTION_STOP
            },
            pendingFlags()
        )

        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(title)
            .setContentText(text)
            .setSubText(elapsed)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setContentIntent(openIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, context.getString(R.string.btn_stop_listen), stopIntent)
            .build()
    }

    private fun pendingFlags(): Int {
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags = flags or PendingIntent.FLAG_IMMUTABLE
        }
        return flags
    }
}
