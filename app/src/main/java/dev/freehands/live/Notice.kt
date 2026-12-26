package dev.freehands.live

import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import dev.freehands.access.HandsService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Says over whatever app is in front what is about to be done, and goes on by
 * itself unless the user cancels. The session runs nothing while this is up,
 * so the model cannot press the button itself.
 */
object Notice {
    const val SECONDS = 3
    private const val NAME = "Freehands 提示"
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var cancel: (() -> Unit)? = null

    /** False when it was cancelled, or could not be shown: then nobody had the chance to. */
    fun passes(why: String, line: String): Boolean {
        val service = HandsService.service.value ?: return false
        val over = CountDownLatch(1)
        var cancelled = false
        val windows = service.getSystemService(WindowManager::class.java)
        val dp = service.resources.displayMetrics.density
        fun px(n: Int) = (n * dp).toInt()
        val time = TextView(service).apply { textSize = 14f; setTextColor(0xFF0B6E5F.toInt()) }
        val box = LinearLayout(service).apply {
            contentDescription = NAME
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(20), px(14), px(12), px(14))
            background = GradientDrawable().apply { cornerRadius = 20 * dp; setColor(0xFFFFFFFF.toInt()); setStroke(px(2), 0xFF0B6E5F.toInt()) }
            addView(LinearLayout(service).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(service).apply { text = why; textSize = 17f; maxLines = 2; setTextColor(0xFF111111.toInt()) })
                addView(TextView(service).apply { text = line; textSize = 13f; maxLines = 1; setTextColor(0xFF666666.toInt()) })
                addView(time)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(Button(service).apply { text = "取消"; textSize = 17f; setOnClickListener { cancelled = true; over.countDown() } })
        }
        val tick = object : Runnable {
            var left = SECONDS
            override fun run() {
                time.text = "$left 秒后自动继续"
                if (left-- > 0) main.postDelayed(this, 1000)
            }
        }
        cancel = { cancelled = true; over.countDown() }
        val shown = CountDownLatch(1)
        var up = false
        main.post {
            up = runCatching {
                tick.run()
                windows.addView(box, WindowManager.LayoutParams(
                    px(340), WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT,
                ).apply { gravity = Gravity.BOTTOM; y = px(48); title = NAME })
            }.isSuccess
            shown.countDown()
        }
        shown.await(3, TimeUnit.SECONDS)
        if (up) over.await(SECONDS * 1000L, TimeUnit.MILLISECONDS)
        val go = up && !cancelled
        cancel = null
        main.post { main.removeCallbacks(tick); runCatching { windows.removeViewImmediate(box) } }
        // The touch that comes next must not land on it.
        val until = SystemClock.uptimeMillis() + 1000
        do SystemClock.sleep(30) while (service.sees(NAME) && SystemClock.uptimeMillis() < until)
        return go
    }

    fun dismiss() {
        cancel?.invoke()
    }
}
