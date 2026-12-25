package dev.freehands.adb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.IBinder
import dev.freehands.R
import io.github.muntashirakon.adb.android.AdbMdns
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Waits for the system's pairing dialog and takes its code in a notification:
 * the dialog closes when the user leaves Settings, so the code cannot be
 * typed in the app itself.
 */
class PairingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var mdns: AdbMdns? = null
    @Volatile private var port = -1

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CODE -> {
                val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_CODE)?.toString().orEmpty()
                submit(code.filter { it.isDigit() })
            }
            ACTION_CANCEL -> finish("已取消")
            else -> begin()
        }
        return START_NOT_STICKY
    }

    private fun begin() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "配对", NotificationManager.IMPORTANCE_HIGH),
        )
        say("在“无线调试”里点“使用配对码配对设备”或“输入配对码配对设备”", code = false)
        if (mdns != null) return
        mdns = AdbMdns(this, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { _, found ->
            port = found
            if (found > 0) say("展开这条通知，输入 6 位配对码", code = true)
        }.also { it.start() }
    }

    private fun submit(code: String) {
        val target = port
        if (code.length != 6 || target <= 0) return say("配对码是 6 位数字，请保持系统的配对窗口打开", code = target > 0)
        say("正在配对…", code = false)
        scope.launch {
            val error = runCatching { AdbLink.get(this@PairingService).pairWith(target, code) }.exceptionOrNull()
            if (error != null) return@launch say("配对失败，请核对配对码后重试", code = true)
            say("配对成功，正在启动增强权限…", code = false)
            finish(AdbLink.get(this@PairingService).startHelper() ?: DONE)
        }
    }

    private fun say(text: String, code: Boolean) {
        mutable.value = text
        val immutable = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val icon = Icon.createWithResource(this, R.drawable.ic_hand)
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_hand).setContentTitle("Freehands 配对").setContentText(text).setOngoing(true)
            .setOnlyAlertOnce(!code)  // one sound, when there is something to do
            .addAction(
                Notification.Action.Builder(
                    icon, "取消",
                    PendingIntent.getService(this, 2, Intent(this, PairingService::class.java).setAction(ACTION_CANCEL), immutable),
                ).build(),
            )
        if (code) {
            // Mutable: the system writes the typed code into it. The intent is explicit and stays ours.
            val reply = PendingIntent.getForegroundService(
                this, 1, Intent(this, PairingService::class.java).setAction(ACTION_CODE),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(
                Notification.Action.Builder(icon, "输入配对码", reply)
                    .addRemoteInput(RemoteInput.Builder(KEY_CODE).setLabel("6 位配对码").build()).build(),
            )
        }
        startForeground(ID, builder.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    }

    private fun finish(text: String) {
        mutable.value = text
        runCatching { mdns?.stop() }
        mdns = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        runCatching { mdns?.stop() }
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val DONE = "增强权限已开启"
        private const val CHANNEL = "pairing"
        private const val ID = 10
        private const val KEY_CODE = "code"
        private const val ACTION_CODE = "code"
        private const val ACTION_CANCEL = "cancel"
        private val mutable = MutableStateFlow("")
        val status: StateFlow<String> = mutable

        fun start(context: Context) = context.startForegroundService(Intent(context, PairingService::class.java))
    }
}
