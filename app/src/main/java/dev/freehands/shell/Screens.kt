package dev.freehands.shell

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface

/** The virtual displays we own, and a short-lived mirror of any other display we capture. */
internal class Screens(private val context: ShellContext) {
    private class Screen(val display: VirtualDisplay, val reader: ImageReader, val width: Int, val height: Int, val own: Boolean) {
        var last: Image? = null
        var usedAt = 0L

        fun close() {
            last?.close()
            display.release()
            reader.close()
        }
    }

    private val screens = HashMap<Int, Screen>()
    private var stream: VirtualDisplay? = null
    private val timer = Handler(HandlerThread("freehands-screens").apply { start() }.looper)

    @Synchronized
    fun create(width: Int, height: Int, dpi: Int): Int {
        if (screens.values.count { it.own } >= MAX_DISPLAYS) return -1
        val reader = reader(width, height)
        val display = Hidden.newDisplay(context, "Freehands", width, height, dpi, reader.surface, FLAGS)
        val id = display.display.displayId
        screens[id] = Screen(display, reader, width, height, own = true)
        // Typing there must not raise a keyboard on the screen the user is looking at.
        runCatching { Hidden.setImePolicy(id, IME_HIDE) }.onFailure { Log.w(ShellMain.TAG, "ime policy", it) }
        return id
    }

    @Synchronized
    fun release(id: Int) {
        if (screens[id]?.own == true) screens.remove(id)?.close()
    }

    @Synchronized
    fun stream(id: Int, width: Int, height: Int, target: Surface) {
        endStream()
        stream = Hidden.mirror("Freehands stream", width, height, id, target)
    }

    @Synchronized
    fun endStream() {
        stream?.release()
        stream = null
    }

    @Synchronized
    fun releaseAll() {
        endStream()
        screens.values.forEach { it.close() }
        screens.clear()
    }

    @Synchronized
    fun capture(id: Int, maxEdge: Int): Bitmap? {
        val screen = screens[id]?.takeIf { it.own } ?: mirror(id) ?: return null
        screen.usedAt = SystemClock.uptimeMillis()
        // A still screen delivers no new image: the last one is what it shows.
        val deadline = SystemClock.uptimeMillis() + FIRST_FRAME_MS
        while (true) {
            val next = screen.reader.acquireLatestImage()
            if (next != null) {
                screen.last?.close()
                screen.last = next
            }
            if (screen.last != null || SystemClock.uptimeMillis() > deadline) break
            SystemClock.sleep(10)
        }
        return screen.last?.let { bitmap(it, maxEdge) }
    }

    private fun mirror(id: Int): Screen? {
        val facts = Hidden.display(id) ?: return null
        screens[id]?.let {
            if (it.width == facts.width && it.height == facts.height) return it
            screens.remove(id)?.close()  // rotated or resized
        }
        val reader = reader(facts.width, facts.height)
        val display = runCatching { Hidden.mirror("Freehands mirror", facts.width, facts.height, id, reader.surface) }
            .onFailure { reader.close() }.getOrThrow()
        return Screen(display, reader, facts.width, facts.height, own = false).also {
            screens[id] = it
            timer.postDelayed({ expire(id) }, MIRROR_IDLE_MS)
        }
    }

    /** No standing copy of the user's own screen: it closes when nobody asks. */
    @Synchronized
    private fun expire(id: Int) {
        val screen = screens[id]?.takeIf { !it.own } ?: return
        val left = screen.usedAt + MIRROR_IDLE_MS - SystemClock.uptimeMillis()
        if (left > 0) timer.postDelayed({ expire(id) }, left) else screens.remove(id)?.close()
    }

    private fun reader(width: Int, height: Int) = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)

    private fun bitmap(image: Image, maxEdge: Int): Bitmap {
        val plane = image.planes[0]
        val stride = plane.rowStride / plane.pixelStride
        val padded = Bitmap.createBitmap(stride, image.height, Bitmap.Config.ARGB_8888)
        plane.buffer.rewind()
        padded.copyPixelsFromBuffer(plane.buffer)
        val full = if (stride == image.width) padded else Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
        val edge = maxOf(full.width, full.height)
        if (edge <= maxEdge) return full
        return Bitmap.createScaledBitmap(full, full.width * maxEdge / edge, full.height * maxEdge / edge, true)
    }

    private companion object {
        const val MAX_DISPLAYS = 3
        const val FIRST_FRAME_MS = 1500L
        const val MIRROR_IDLE_MS = 10_000L
        const val IME_HIDE = 2

        // android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_*, several of them hidden.
        const val FLAGS = (1 shl 0) or // PUBLIC
            (1 shl 1) or // PRESENTATION
            (1 shl 3) or // OWN_CONTENT_ONLY: never shows the user's screen
            (1 shl 6) or // SUPPORTS_TOUCH
            (1 shl 7) or // ROTATES_WITH_CONTENT
            (1 shl 8) or // DESTROY_CONTENT_ON_REMOVAL
            (1 shl 10) or // TRUSTED
            // OWN_DISPLAY_GROUP: awake on its own. Android 17 ignores it and puts every virtual display
            // in the phone's own group (DisplayGroupAllocator), so there it sleeps with the screen.
            (1 shl 11) or
            (1 shl 12) or // ALWAYS_UNLOCKED: a task keeps going after the phone locks
            (1 shl 13) or // TOUCH_FEEDBACK_DISABLED
            (1 shl 14) // OWN_FOCUS: the user's own focus stays where it is
    }
}
