package dev.freehands.debug

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Bundle
import dev.freehands.R
import dev.freehands.live.LiveService
import dev.freehands.live.Recording

/** For tests: asks for the recording as the app does, then starts the live session, or only the recording. */
class RecordActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (state == null) startActivityForResult(Recording.ask(this), 1)
    }

    @Deprecated("the test needs no androidx activity")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        if (result == RESULT_OK && data != null) {
            if (intent.getBooleanExtra(LIVE, false)) LiveService.start(this, intent.getBooleanExtra(SPEAK, false), data)
            else startForegroundService(Intent(this, RecordService::class.java).putExtra(CONSENT, data))
        }
        finish()
    }

    companion object {
        private const val LIVE = "live"
        private const val SPEAK = "speak"
        const val CONSENT = "consent"

        fun start(from: Context, live: Boolean, speak: Boolean = false) = from.startActivity(
            Intent(from, RecordActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK).putExtra(LIVE, live).putExtra(SPEAK, speak),
        )
    }
}

/** The recording without a model. */
class RecordService : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, id: Int): Int {
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("test", "测试", NotificationManager.IMPORTANCE_LOW))
        startForeground(9, Notification.Builder(this, "test").setSmallIcon(R.drawable.ic_hand).setContentTitle("测试录屏").build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        ended = false
        Recording.begin(this, intent!!.getParcelableExtra(RecordActivity.CONSENT, Intent::class.java)!!) { ended = true; stopSelf() }
        return START_NOT_STICKY
    }

    companion object { @Volatile var ended = false }
}
