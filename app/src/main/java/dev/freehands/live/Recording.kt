@file:Suppress("DEPRECATION")

package dev.freehands.live

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface

/**
 * The system's own screen recording, for phones without the shell helper. The
 * user agrees in the system's dialog every time a session starts.
 *
 * Android gives one virtual display for one agreement, so it is kept while the
 * connection to the model is renewed and only its surface changes. The system
 * ends the recording by itself when the phone locks, and the user can end it
 * from the status bar.
 *
 * Retired, kept in case video is wanted again, with [ScreenFeed] and
 * [org.webrtc.ScreenEncoders]. `scripts/test.py --basic 录屏` still tests it.
 * To bring it back, look for RETIRED-VIDEO: the video track in Peer, the
 * dialog in LiveCard, its answer in LiveService, the checks in LiveSession,
 * and the permission and service type in the manifest.
 */
@Deprecated("Not used now: the model gets the list of controls and single screenshots, no video. See RETIRED-VIDEO in the code.")
object Recording {
    private var screen: VirtualDisplay? = null
    @Volatile private var projection: MediaProjection? = null

    val on: Boolean get() = projection != null

    /** The dialog. Only the whole screen will do: the work moves from app to app. */
    fun ask(context: Context): Intent {
        val manager = context.getSystemService(MediaProjectionManager::class.java)
        return if (Build.VERSION.SDK_INT >= 34) manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        else manager.createScreenCaptureIntent()
    }

    /** With the dialog's answer, from a foreground service of the mediaProjection type. `ended` is only for an end that was not ours. */
    @Synchronized
    fun begin(context: Context, consent: Intent, ended: () -> Unit): Boolean {
        end()
        val next = runCatching { context.getSystemService(MediaProjectionManager::class.java).getMediaProjection(Activity.RESULT_OK, consent) }
            .onFailure { Log.w("Freehands", "recording", it) }.getOrNull() ?: return false
        next.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                if (projection !== next) return
                end()
                ended()
            }
        }, Handler(Looper.getMainLooper()))
        projection = next
        return true
    }

    @Synchronized
    fun show(width: Int, height: Int, dpi: Int, target: Surface): Boolean = runCatching {
        val now = screen
        if (now == null) {
            screen = projection?.createVirtualDisplay("Freehands", width, height, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, target, null, null)
        } else {
            now.resize(width, height, dpi)
            now.surface = target
        }
        screen != null
    }.onFailure { Log.w("Freehands", "recording", it) }.getOrDefault(false)

    /** Between two connections: nothing is recorded, and the agreement stays. */
    @Synchronized
    fun pause() {
        runCatching { screen?.surface = null }
    }

    @Synchronized
    fun end() {
        val old = projection
        projection = null
        screen?.release()
        screen = null
        runCatching { old?.stop() }
    }
}
