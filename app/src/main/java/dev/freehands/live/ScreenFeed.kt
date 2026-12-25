package dev.freehands.live

import android.app.KeyguardManager
import android.content.Context
import android.os.Handler
import android.view.Display
import android.view.Surface
import dev.freehands.control.Hands
import dev.freehands.shell.ShellLink
import org.webrtc.CapturerObserver
import org.webrtc.EglBase
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoFrame

/**
 * The phone's screen as video, straight from the shell helper, so there is no
 * recording dialog. Sends what is on the screen at a steady slow pace, moving
 * or not: a video that only carries changes loses the last one when the screen
 * goes still, and the other side is left looking at the old picture.
 */
class ScreenFeed(private val context: Context, egl: EglBase.Context, private val to: CapturerObserver) {
    private val helper = SurfaceTextureHelper.create("freehands-screen", egl)
    private val surface = Surface(helper.surfaceTexture)
    private val timer: Handler = helper.handler
    private var size: IntArray? = null
    private var wanted = false
    @Volatile private var closed = false

    /** Off while nobody is asking: nothing of the screen leaves the phone then. */
    @Volatile var on = false

    fun start(): Boolean {
        if (!mirror()) return false
        to.onCapturerStarted(true)
        helper.startListening { frame ->
            if (!wanted) return@startListening
            wanted = false
            // A copy: the encoder draws on another thread, and given the texture itself it drew the picture before.
            // The time is new too, for the texture keeps its old one while the screen is still.
            val copy = frame.buffer.toI420() ?: return@startListening
            VideoFrame(copy, frame.rotation, System.nanoTime()).let { to.onFrameCaptured(it); it.release() }
        }
        timer.post(::tick)
        return true
    }

    private fun tick() {
        if (closed) return
        if (on && !context.getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
            if (!Hands.size(Display.DEFAULT_DISPLAY).contentEquals(size)) mirror()  // rotated
            wanted = true
            helper.forceFrame()
        }
        timer.postDelayed(::tick, PERIOD_MS)
    }

    private fun mirror(): Boolean {
        val real = Hands.size(Display.DEFAULT_DISPLAY) ?: return false
        val long = maxOf(real[0], real[1])
        fun fit(edge: Int) = (edge * LONG_EDGE / long) / 16 * 16
        helper.setTextureSize(fit(real[0]), fit(real[1]))
        val done = runCatching { ShellLink.service.value?.stream(Display.DEFAULT_DISPLAY, fit(real[0]), fit(real[1]), surface) }.getOrNull() == true
        if (done) size = real
        return done
    }

    fun close() {
        closed = true
        on = false
        runCatching { ShellLink.service.value?.endStream() }
        helper.stopListening()
        helper.dispose()
        surface.release()
    }

    private companion object {
        const val LONG_EDGE = 1280
        const val PERIOD_MS = 250L
    }
}
