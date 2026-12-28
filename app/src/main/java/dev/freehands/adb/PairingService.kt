package dev.freehands.adb

import android.app.AlertDialog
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
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager.LayoutParams
import android.widget.EditText
import dev.freehands.R
import dev.freehands.access.HandsService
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
    private var prompt: AlertDialog? = null
    @Volatile private var port = -1
    private var generation = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CODE, ACTION_PROMPT -> {
                if (intent.getIntExtra(SESSION, -1) != generation || port <= 0) return START_NOT_STICKY
                val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_CODE)
                if (code == null && port > 0) askHere() else submit(code?.filter { it.isDigit() }?.toString().orEmpty())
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
            scope.launch(Dispatchers.Main) {
                if (mdns == null || found == port) return@launch
                generation++
                port = found
                prompt?.dismiss()
                if (found > 0) say("展开这条通知，输入 6 位配对码", code = true)
            }
        }.also { it.start() }
    }

    private fun askHere() {
        val service = HandsService.service.value ?: return say("通知不支持回复，请先开启基础权限后重试", code = true)
        if (prompt?.isShowing == true) return
        val session = generation
        val input = EditText(service).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(6))
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            isSaveEnabled = false
        }
        val dialog = AlertDialog.Builder(service, android.R.style.Theme_Material_Light_Dialog_Alert)
            .setTitle("Freehands · 输入 6 位无线调试配对码")
            .setView(input)
            .setPositiveButton("配对") { _, _ -> if (session == generation) submit(input.text.toString()) }
            .setNegativeButton("取消", null)
            .setOnDismissListener { input.text.clear(); if (prompt === it) prompt = null }
            .create()
        dialog.window?.apply {
            setType(LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
            addFlags(LayoutParams.FLAG_SECURE)
            setGravity(Gravity.BOTTOM)
        }
        runCatching { dialog.show(); prompt = dialog; input.requestFocus() }
            .onFailure { say("系统不支持通知回复，无法输入配对码", code = true) }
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
                this, generation, Intent(this, PairingService::class.java).setAction(ACTION_CODE).putExtra(SESSION, generation),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_CANCEL_CURRENT,
            )
            builder.addAction(
                Notification.Action.Builder(icon, "输入配对码", reply)
                    .addRemoteInput(RemoteInput.Builder(KEY_CODE).setLabel("6 位配对码").build()).build(),
            )
            if (HandsService.service.value != null) builder.addAction(
                Notification.Action.Builder(icon, "悬浮输入", PendingIntent.getForegroundService(
                    this, generation, Intent(this, PairingService::class.java).setAction(ACTION_PROMPT).putExtra(SESSION, generation), immutable,
                )).build(),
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
        prompt?.dismiss()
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
        private const val ACTION_PROMPT = "prompt"
        private const val SESSION = "session"
        private const val ACTION_CANCEL = "cancel"
        private val mutable = MutableStateFlow("")
        val status: StateFlow<String> = mutable

        fun start(context: Context) = context.startForegroundService(Intent(context, PairingService::class.java))
    }
}
