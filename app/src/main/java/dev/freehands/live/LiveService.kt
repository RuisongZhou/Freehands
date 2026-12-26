package dev.freehands.live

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
import dev.freehands.control.Hands
import dev.freehands.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** Keeps the live session and its microphone going over other apps, and says so the whole time. */
class LiveService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watching = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            STOP -> Hands.stop("通知里的停止按钮")
            TALK -> LiveSession.listen(!LiveSession.microphone.value)
            TELL -> RemoteInput.getResultsFromIntent(intent)?.getCharSequence(TEXT)?.toString()?.trim()
                ?.takeIf { it.isNotEmpty() }?.let(LiveSession::send)
        }
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "实时模式", NotificationManager.IMPORTANCE_LOW))
        /* RETIRED-VIDEO
        val consent = intent?.getParcelableExtra(SCREEN, Intent::class.java)
        // The type has to be there before the recording begins, and for as long as it lasts.
        val recording = if (consent != null || Recording.on) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        */
        startForeground(ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE /* RETIRED-VIDEO or recording */)
        when (intent?.action) {
            START -> {
                LiveSession.onEnd = { stopSelf() }
                // RETIRED-VIDEO if (consent != null && LiveSession.state.value == LiveState.OFF) Recording.begin(this, consent, ::recordingEnded)
                LiveSession.start(this, intent.getBooleanExtra(SPEAK, false))
            }
            else -> if (LiveSession.state.value == LiveState.OFF) stopSelf()
        }
        if (!watching) {
            watching = true
            scope.launch {
                combine(LiveSession.state, LiveSession.microphone, LiveSession.lines) { _, _, _ -> }.collect {
                    getSystemService(NotificationManager::class.java).notify(ID, notification())
                }
            }
        }
        return START_NOT_STICKY
    }

    /* RETIRED-VIDEO
    /** Ended by the system, or by the user in the status bar: that is a stop as well. */
    private fun recordingEnded() {
        val locked = getSystemService(KeyguardManager::class.java).isKeyguardLocked || !getSystemService(PowerManager::class.java).isInteractive
        if (locked) LiveSession.stop("手机锁屏，系统结束了录屏。解锁后请再点“开始”") else Hands.stop("录屏已停止")
    }
    */

    override fun onDestroy() {
        scope.cancel()
        LiveSession.stop("实时模式已关闭")
        super.onDestroy()
    }

    private fun notification(): Notification {
        val icon = Icon.createWithResource(this, R.drawable.ic_hand)
        fun intent(name: String, id: Int, flag: Int) = PendingIntent.getService(
            this, id, Intent(this, LiveService::class.java).setAction(name), flag or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val talking = LiveSession.microphone.value
        return Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_hand).setOngoing(true).setOnlyAlertOnce(true)
            .setContentTitle("实时模式：${LiveSession.state.value.title}${if (talking) "，麦克风已开" else ""}")
            .setContentText(LiveSession.lines.value.lastOrNull() ?: "处理时，屏幕内容会发给 Qwen")
            .setContentIntent(PendingIntent.getActivity(this, 19, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .addAction(
                Notification.Action.Builder(icon, "输入指令", intent(TELL, 11, PendingIntent.FLAG_MUTABLE))
                    .addRemoteInput(RemoteInput.Builder(TEXT).setLabel("要做什么").build()).build(),
            )
            .addAction(Notification.Action.Builder(icon, if (talking) "关麦克风" else "开麦克风", intent(TALK, 12, PendingIntent.FLAG_IMMUTABLE)).build())
            .addAction(Notification.Action.Builder(icon, "停止", intent(STOP, 13, PendingIntent.FLAG_IMMUTABLE)).build())
            .build()
    }

    companion object {
        private const val CHANNEL = "live"
        private const val ID = 3
        private const val START = "start"
        private const val STOP = "stop"
        private const val TALK = "talk"
        private const val TELL = "tell"
        private const val TEXT = "text"
        private const val SPEAK = "speak"
        // RETIRED-VIDEO private const val SCREEN = "screen"

        /**
         * Needs the microphone permission, and Freehands on the screen: Android lets no app start this unseen.
         * RETIRED-VIDEO Without the shell helper also `consent: Intent?`, the answer to [Recording.ask], as the extra SCREEN.
         */
        fun start(context: Context, speak: Boolean = false) {
            context.startForegroundService(Intent(context, LiveService::class.java).setAction(START).putExtra(SPEAK, speak))
        }
    }
}
