@file:Suppress("DEPRECATION")

package dev.freehands.live

import android.app.KeyguardManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.SystemClock
import android.view.Display
import android.view.Surface
import dev.freehands.control.Hands
import dev.freehands.draw.Veil
import dev.freehands.shell.ShellLink
import org.webrtc.CapturerObserver
import org.webrtc.EglBase
import org.webrtc.SurfaceTextureHelper
import org.webrtc.ThreadUtils
import org.webrtc.VideoFrame
import java.util.concurrent.atomic.AtomicInteger

/**
 * The phone's screen as video: from the shell helper, with no dialog, or from
 * the system's [Recording] the user agreed to. Sends what is on the screen at a
 * steady slow pace, moving or not: a video that only carries changes loses the
 * last one when the screen goes still, and the other side is left looking at
 * the old picture.
 *
 * A recording also shows Freehands' own light and bar. So there one picture is
 * taken with them out of the way, and that one is sent until the next is due.
 *
 * Retired: see [Recording].
 */
@Deprecated("Not used now: the model gets the list of controls and single screenshots, no video. See RETIRED-VIDEO in the code.")
class ScreenFeed(private val context: Context, egl: EglBase.Context, private val to: CapturerObserver, private val lost: (String) -> Unit) {
    private val helper = SurfaceTextureHelper.create("freehands-screen", egl)
    private val surface = Surface(helper.surfaceTexture)
    private val timer: Handler = helper.handler
    private val recorded = Recording.on
    private var link = ShellLink.service.value
    private var size: IntArray? = null
    private var wanted = false
    @Volatile private var closed = false

    // Of a recording only; all on the timer's thread.
    private var held: VideoFrame.I420Buffer? = null
    private var heldFor = 0
    private val asked = AtomicInteger()  // how often a new picture was called for: a held one from before is not sent any more
    private var lifted = false
    private var turnedAt = 0L
    private val displays = context.getSystemService(DisplayManager::class.java)
    private val turning = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = Unit
        override fun onDisplayRemoved(id: Int) = Unit
        override fun onDisplayChanged(id: Int) { if (id == Display.DEFAULT_DISPLAY && turned() && on) again() }
    }
    private var shown: (() -> Unit)? = null

    /** Off while nobody is asking: nothing of the screen leaves the phone then. */
    @Volatile var on = false
        set(value) {
            val before = field
            field = value
            if (value && !before) again()
        }

    /** The last picture sent was black: the page keeps itself out of captures, or has a password field and the phone hides it. */
    @Volatile var hidden = false
        private set

    /** Sends the screen as it is now, and calls back when its first picture is on its way. */
    fun look(sent: () -> Unit) {
        if (!recorded) { on = true; return sent() }
        timer.post {
            shown = sent
            if (on) again() else on = true
            timer.removeCallbacks(late)
            timer.postDelayed(late, 2000)
        }
    }

    private val late = Runnable { shown?.invoke(); shown = null }

    fun start(): Boolean {
        if (!mirror()) return false
        to.onCapturerStarted(true)
        helper.startListening { frame ->
            if (!wanted) return@startListening
            wanted = false
            if (recorded && frame.timestampNs == 0L) { timer.postDelayed(shoot, 40); return@startListening }  // no picture has come yet
            // A copy: the encoder draws on another thread, and given the texture itself it drew the picture before.
            val copy = frame.buffer.toI420()
            if (recorded) {
                reveal()
                held?.release()
                held = copy
                heldFor = asked.get()
                if (copy != null && on) send(copy)
                late.run()
            } else if (copy != null) {
                send(copy)
                copy.release()
            }
        }
        if (recorded) displays.registerDisplayListener(turning, timer)
        timer.post(::tick)
        return true
    }

    /** The time is new for every frame, for the texture keeps its old one while the screen is still. */
    private fun send(picture: VideoFrame.I420Buffer) {
        hidden = black(picture)
        picture.retain()
        VideoFrame(picture, 0, System.nanoTime()).let { to.onFrameCaptured(it); it.release() }
    }

    /**
     * Next to nothing brighter than black; a dark page still has its text. Without the bars at the top and
     * the bottom part, where the system itself says that it hides the page.
     */
    private fun black(p: VideoFrame.I420Buffer): Boolean {
        var all = 0
        var bright = 0
        for (y in p.height / 10 until p.height * 7 / 10 step 8) for (x in 0 until p.width step 8) {
            all++
            if (p.dataY.get(y * p.strideY + x).toInt() and 255 > 40) bright++
        }
        return bright < all / 200
    }

    private fun tick() {
        if (closed) return
        if (on && !context.getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
            if (recorded) held?.takeIf { heldFor == asked.get() }?.let(::send)
            else {
                val now = ShellLink.service.value ?: return lost("增强权限断开了，看不到屏幕。再点“开始”可以改用录屏")
                if (now !== link || !Hands.size(Display.DEFAULT_DISPLAY).contentEquals(size)) { link = now; mirror() }  // a new helper, or rotated
                wanted = true
                helper.forceFrame()
            }
        }
        timer.postDelayed(::tick, PERIOD_MS)
    }

    /** From a recording: the screen as it is now, in place of the picture held. Otherwise every frame is new anyway. */
    fun again() {
        if (!recorded || closed) return
        asked.incrementAndGet()
        timer.post(ready)
    }

    /** For a moment after the screen turned, pictures still come in the old shape. */
    private val ready: Runnable = object : Runnable {
        override fun run() {
            timer.removeCallbacks(this)
            if (closed || !on) return
            turned()  // the system may not have said so yet
            val wait = turnedAt + TURN_MS - SystemClock.uptimeMillis()
            if (turnedAt > 0 && wait > 0) { timer.postDelayed(this, wait); return }
            if (lifted) return  // light and bar are on their way out already, and a picture comes of that
            timer.removeCallbacks(shoot)
            lifted = Veil.lift { timer.post(shoot) }
            if (!lifted) shoot.run()
        }
    }

    private val shoot: Runnable = Runnable {
        val turned = turnedAt > 0 && turnedAt + TURN_MS > SystemClock.uptimeMillis()
        if (on && !closed && !turned) { wanted = true; helper.forceFrame() } else { reveal(); if (turned) ready.run() }
    }

    private fun turned(): Boolean {
        if (closed || Hands.size(Display.DEFAULT_DISPLAY).contentEquals(size)) return false
        turnedAt = SystemClock.uptimeMillis()
        return mirror()
    }

    private fun reveal() {
        if (lifted) Veil.drop()
        lifted = false
    }

    private fun mirror(): Boolean {
        val real = Hands.size(Display.DEFAULT_DISPLAY) ?: return false
        val long = maxOf(real[0], real[1])
        fun fit(edge: Int) = (edge * LONG_EDGE / long + 8) / 16 * 16  // the nearest: a recording fills what is left over with black
        val (w, h) = fit(real[0]) to fit(real[1])
        helper.setTextureSize(w, h)
        val done = if (recorded) Recording.show(w, h, context.resources.displayMetrics.densityDpi, surface)
        else runCatching { ShellLink.service.value?.stream(Display.DEFAULT_DISPLAY, w, h, surface) }.getOrNull() == true
        if (done) size = real
        return done
    }

    fun close() {
        closed = true
        on = false
        if (recorded) displays.unregisterDisplayListener(turning)
        if (recorded) Recording.pause() else runCatching { ShellLink.service.value?.endStream() }
        helper.stopListening()
        ThreadUtils.invokeAtFrontUninterruptibly(timer) { reveal(); held?.release(); held = null }  // before its thread goes
        helper.dispose()
        surface.release()
    }

    private companion object {
        const val LONG_EDGE = 1280
        const val PERIOD_MS = 250L
        const val TURN_MS = 500L
    }
}
