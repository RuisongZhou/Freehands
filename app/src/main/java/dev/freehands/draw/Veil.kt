package dev.freehands.draw

import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.SurfaceControl
import android.view.SurfaceView
import dev.freehands.shell.ShellLink
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Keeps Freehands' own light and bar out of pictures of the screen. The shell
 * helper can mark them so that no capture has them. Without it an app cannot:
 * then they fade out for the moment a picture is taken, and come back.
 */
object Veil {
    private const val STEP_MS = 16L

    /** From the system hiding them until a picture is sure to be a later one. */
    private const val SETTLE_MS = 70L
    private const val GIVE_UP_MS = 1200L
    private val pen by lazy { Handler(HandlerThread("freehands-veil").apply { start() }.looper) }
    private val seen = CopyOnWriteArraySet<SurfaceView>()
    private var lifts = 0
    private var round = 0
    private val waiting = ArrayList<() -> Unit>()

    /** How much of them shows: 1 all, 0 nothing. */
    @Volatile var level = 1f
        private set

    /** Before the first drawing on it. Not on the main thread: it asks the helper. */
    fun cover(view: SurfaceView) {
        if (Glow.inCaptures) return
        val kept = runCatching { ShellLink.service.value?.let { it.keepOutOfCaptures(view.surfaceControl); true } }
            .onFailure { Log.w("Freehands", "keep out of captures", it) }.getOrNull() == true
        if (kept) return
        seen += view
        pen.post { if (level < 1f) put() }
    }

    fun uncover(view: SurfaceView) {
        seen -= view
    }

    /** Fades them out and calls `gone` once no new picture has them. False when there is nothing to hide: no call then, and no [drop] is due. */
    fun lift(gone: () -> Unit): Boolean {
        if (seen.isEmpty()) return false
        pen.post { lifts++; waiting += gone; if (level == 0f) hide() else step.run() }
        return true
    }

    fun drop() {
        pen.post { if (--lifts == 0) { waiting.clear(); round++ }; step.run() }
    }

    fun <T> lifted(picture: () -> T): T {
        val gone = CountDownLatch(1)
        if (!lift(gone::countDown)) return picture()
        gone.await(1500, TimeUnit.MILLISECONDS)
        try { return picture() } finally { drop() }
    }

    private val step = object : Runnable {
        override fun run() {
            pen.removeCallbacks(this)
            val goal = if (lifts > 0) 0f else 1f
            if (level == goal) return
            level = if (goal < level) (level - 0.25f).coerceAtLeast(0f) else (level + 0.125f).coerceAtMost(1f)
            if (level == 0f) return hide()
            put()
            pen.postDelayed(this, STEP_MS)
        }
    }

    /** How long the system takes to do it varies, and most on a busy phone: so it is asked to say when. */
    private fun hide() {
        val mine = ++round
        if (!put { it.addTransactionCommittedListener(pen::post) { hidden(mine) } }) return hidden(mine)
        pen.postDelayed({ hidden(mine) }, GIVE_UP_MS)
    }

    /** An answer that comes late, when they are already back, is not for the picture that is due now. */
    private fun hidden(which: Int) {
        if (which != round) return
        round++
        val now = waiting.toList()
        waiting.clear()
        pen.postDelayed({ now.forEach { it() } }, SETTLE_MS)
    }

    /** False when their windows are gone, which can happen at any moment. */
    private fun put(more: (SurfaceControl.Transaction) -> Unit = {}): Boolean {
        val change = SurfaceControl.Transaction()
        val there = seen.count { view ->
            runCatching { view.surfaceControl.takeIf { it.isValid }?.let { change.setAlpha(it, level) } != null }.getOrDefault(false)
        }
        return there > 0 && runCatching { more(change); change.apply() }.onFailure { Log.w("Freehands", "veil", it) }.isSuccess
    }
}
