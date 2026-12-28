package dev.freehands.control

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.IBinder
import android.util.Log
import dev.freehands.R
import dev.freehands.shell.ShellGrant
import dev.freehands.shell.ShellLink
import dev.freehands.ui.MainActivity

/** Says that the enhanced tier is on, with a button to stop and one to turn it off. */
class StatusService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            STOP -> Hands.stop("通知里的停止按钮")
            OFF -> {
                Hands.stop("关闭增强权限")
                ShellLink.shutdown()
            }
        }
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "运行状态", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        if (ShellLink.service.value == null) stopSelf()
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        val icon = Icon.createWithResource(this, R.drawable.ic_hand)
        fun action(title: String, name: String, id: Int) = Notification.Action.Builder(
            icon, title,
            PendingIntent.getService(
                this, id, Intent(this, StatusService::class.java).setAction(name),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ),
        ).build()
        return Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_hand).setOngoing(true)
            .setContentTitle("Freehands 增强权限已开启").setContentText("连按三次音量下键可立即停止")
            .setContentIntent(PendingIntent.getActivity(this, 9, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .addAction(action("停止操作", STOP, 1)).addAction(action("关闭增强权限", OFF, 2)).build()
    }

    companion object {
        internal const val CHANNEL = "status"
        private const val STOP = "stop"
        private const val OFF = "off"
        private const val BASIC_ID = 4

        fun channelBlocked(context: Context) = context.getSystemService(NotificationManager::class.java)
            .getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE

        fun basic(context: Context, show: Boolean) {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (!show) return manager.cancel(BASIC_ID)
            if (!Granted.has(context, ShellGrant.NOTIFICATIONS) || channelBlocked(context)) return
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "运行状态", NotificationManager.IMPORTANCE_LOW))
            val stop = PendingIntent.getBroadcast(context, 0, Intent(context, StopReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)
            val icon = Icon.createWithResource(context, R.drawable.ic_hand)
            manager.notify(BASIC_ID, Notification.Builder(context, CHANNEL).setSmallIcon(icon).setOngoing(true)
                .setContentTitle("Freehands 正在执行命令").setOnlyAlertOnce(true)
                .addAction(Notification.Action.Builder(icon, "停止操作", stop).build()).build())
        }

        fun start(context: Context) {
            // From the background the system may refuse; the helper works without the notification.
            runCatching { context.startForegroundService(Intent(context, StatusService::class.java)) }
                .onFailure { Log.w("Freehands", "status notification", it) }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, StatusService::class.java))
        }
    }
}

class StopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Hands.stop("通知里的停止按钮")
}
