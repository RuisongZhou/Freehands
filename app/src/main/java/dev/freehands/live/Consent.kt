package dev.freehands.live

import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import dev.freehands.access.HandsService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Asks the user over whatever app is in front. The session runs nothing while
 * this is up, so the model cannot press the button itself.
 */
object Consent {
    private const val WAIT_S = 30L
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var cancel: (() -> Unit)? = null

    /** True only for a pressed "yes". No answer, no service and a stop are all "no". */
    fun ask(why: String, line: String): Boolean {
        val service = HandsService.service.value ?: return false
        val answered = CountDownLatch(1)
        var yes = false
        val windows = service.getSystemService(WindowManager::class.java)
        val dp = service.resources.displayMetrics.density
        fun px(n: Int) = (n * dp).toInt()
        val box = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(18), px(20), px(12))
            background = GradientDrawable().apply { cornerRadius = 20 * dp; setColor(0xFFFFFFFF.toInt()); setStroke(px(2), 0xFF0B6E5F.toInt()) }
            addView(TextView(service).apply { text = "Freehands 要继续吗？"; textSize = 18f; setTextColor(0xFF111111.toInt()) })
            addView(TextView(service).apply { text = "$why\n$line"; textSize = 15f; setTextColor(0xFF444444.toInt()); setPadding(0, px(8), 0, px(8)) })
            addView(LinearLayout(service).apply {
                gravity = Gravity.END
                addView(Button(service).apply { text = "不同意"; setOnClickListener { answered.countDown() } })
                addView(Button(service).apply { text = "同意"; setOnClickListener { yes = true; answered.countDown() } })
            })
        }
        cancel = { answered.countDown() }
        val shown = CountDownLatch(1)
        var up = false
        main.post {
            up = runCatching {
                windows.addView(box, WindowManager.LayoutParams(
                    px(320), WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT,
                ).apply { gravity = Gravity.CENTER; title = "Freehands question" })
            }.isSuccess
            shown.countDown()
        }
        shown.await(3, TimeUnit.SECONDS)
        if (up) answered.await(WAIT_S, TimeUnit.SECONDS)
        cancel = null
        main.post { runCatching { windows.removeViewImmediate(box) } }
        return yes
    }

    fun dismiss() {
        cancel?.invoke()
    }
}
