package dev.freehands.shell

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Binder
import android.os.Bundle
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.PersistableBundle
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceControl
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess

/** Runs inside the shell-uid process. Every call is checked against the app's uid first. */
internal class ShellService(
    private val context: ShellContext,
    private val appUid: Int,
    private val appPackage: String,
) : IShellService.Stub() {
    private val screens = Screens(context)
    private val gesture = Any()
    private val epoch = AtomicInteger()

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (Binder.getCallingUid() != appUid) throw SecurityException("not Freehands")
        // The system must see the shell user's own identity for what we do next.
        val identity = Binder.clearCallingIdentity()
        try {
            return super.onTransact(code, data, reply, flags)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    override fun uid() = Process.myUid()

    override fun diagnose() = Bundle().apply {
        for (name in WATCHED) {
            putBoolean(
                name,
                context.packageManager.checkPermission("android.permission.$name", ShellContext.SHELL) ==
                    PackageManager.PERMISSION_GRANTED,
            )
        }
    }

    // ------------------------------------------------------------- displays

    override fun createDisplay(width: Int, height: Int, dpi: Int): Int {
        if (width !in 200..4096 || height !in 200..4096 || dpi !in 72..800) return -1
        return runCatching { screens.create(width, height, dpi) }
            .onFailure { Log.e(TAG, "createDisplay", it) }.getOrDefault(-1)
    }

    override fun releaseDisplay(displayId: Int) = screens.release(displayId)

    override fun displaySize(displayId: Int): IntArray? =
        runCatching { Hidden.display(displayId) }.getOrNull()?.let { intArrayOf(it.width, it.height) }

    override fun stream(displayId: Int, width: Int, height: Int, target: Surface): Boolean {
        if (width !in 64..4096 || height !in 64..4096) return false
        return runCatching { screens.stream(displayId, width, height, target) }.onFailure { Log.e(TAG, "stream", it) }.isSuccess
    }

    override fun endStream() = screens.endStream()

    override fun keepOutOfCaptures(surface: SurfaceControl) = Hidden.skipInCaptures(surface)

    override fun capture(displayId: Int, maxEdge: Int): Bitmap? =
        runCatching { screens.capture(displayId, maxEdge.coerceIn(64, 4096)) }
            .onFailure { Log.e(TAG, "capture", it) }.getOrNull()

    /** The app went away: leave nothing running on its behalf. */
    fun releaseAll() {
        cancel()
        screens.releaseAll()
    }

    // ----------------------------------------------------------------- apps

    override fun launch(packageName: String, displayId: Int): String {
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(packageName)
        val activity = context.packageManager.queryIntentActivities(query, 0).firstOrNull()?.activityInfo
            ?: return "没有可打开的界面：$packageName"
        val result = run(
            "cmd", "activity", "start-activity", "--display", "$displayId",
            "-a", Intent.ACTION_MAIN, "-c", Intent.CATEGORY_LAUNCHER, "-f", "0x10200000",
            "-n", "${activity.packageName}/${activity.name}",
        )
        return if (result.ok && "Error" !in result.output) "" else result.output.take(300).ifBlank { "启动失败" }
    }

    override fun view(url: String, mimeType: String, displayId: Int, packageName: String): String {
        if (!VIEWABLE.containsMatchIn(url) || packageName.isNotEmpty() && !PACKAGE.matches(packageName)) return "不能打开这种链接"
        val app = if (packageName.isEmpty()) emptyArray() else arrayOf("-p", packageName)
        val type = if (mimeType.isEmpty()) emptyArray() else arrayOf("-t", mimeType)
        val result = run(
            "cmd", "activity", "start-activity", "--display", "$displayId",
            "-a", Intent.ACTION_VIEW, "-d", url, *type, *app, "-f", if (url.startsWith("content")) "0x10000001" else "0x10000000",  // may read the picture
        )
        return if (result.ok && "Error" !in result.output) "" else result.output.take(300).ifBlank { "启动失败" }
    }

    override fun browser(displayId: Int): String {
        val result = run(
            "cmd", "activity", "start-activity", "--display", "$displayId", "-f", "0x18000000",
            "-n", "$appPackage/$appPackage.web.WebActivity",
        )
        return if (result.ok && "Error" !in result.output) "" else result.output.take(300).ifBlank { "启动失败" }
    }

    override fun forceStop(packageName: String): Boolean {
        if (packageName == appPackage || !PACKAGE.matches(packageName)) return false
        return run("cmd", "activity", "force-stop", packageName).ok
    }

    // ---------------------------------------------------------------- input

    override fun cancel() {
        epoch.incrementAndGet()
    }

    override fun ticket() = epoch.get()

    override fun press(ticket: Int, displayId: Int, x: Float, y: Float, durationMs: Int) =
        fingers(ticket, displayId, durationMs.coerceIn(1, 10_000)) { arrayOf(floatArrayOf(x, y)) }

    override fun swipe(ticket: Int, displayId: Int, x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Int) =
        fingers(ticket, displayId, durationMs.coerceIn(16, 10_000)) { t ->
            arrayOf(floatArrayOf(x1 + (x2 - x1) * t, y1 + (y2 - y1) * t))
        }

    override fun pinch(
        ticket: Int, displayId: Int, x: Float, y: Float, fromSpan: Float, toSpan: Float, durationMs: Int,
    ) =
        fingers(ticket, displayId, durationMs.coerceIn(50, 10_000)) { t ->
            val half = (fromSpan + (toSpan - fromSpan) * t) / 2
            arrayOf(floatArrayOf(x - half, y), floatArrayOf(x + half, y))
        }

    override fun drag(ticket: Int, displayId: Int, x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Int): Boolean {
        val move = durationMs.coerceIn(50, 10_000)
        val total = LIFT_MS + move + REST_MS
        return fingers(ticket, displayId, total) { t ->
            val part = ((t * total - LIFT_MS) / move).coerceIn(0f, 1f)
            arrayOf(floatArrayOf(x1 + (x2 - x1) * part, y1 + (y2 - y1) * part))
        }
    }

    /** Plays one gesture in real time. A cancel lifts the fingers with ACTION_CANCEL. */
    private fun fingers(
        ticket: Int, displayId: Int, durationMs: Int, at: (Float) -> Array<FloatArray>,
    ): Boolean = synchronized(gesture) {
        if (epoch.get() != ticket) return false
        val down = SystemClock.uptimeMillis()
        var points = at(0f)
        fun send(action: Int, count: Int = points.size) = touch(displayId, down, action, points.copyOf(count).requireNoNulls())
        if (!send(MotionEvent.ACTION_DOWN, 1)) return false
        if (points.size == 2) send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT))
        var step = 0
        while (true) {
            // A busy phone takes long over each event: slow down rather than skip the way in between.
            val elapsed = minOf(SystemClock.uptimeMillis() - down, ++step * durationMs / MIN_MOVES.toLong())
            if (epoch.get() != ticket) {
                send(MotionEvent.ACTION_CANCEL)
                return false
            }
            if (elapsed >= durationMs) break
            val next = at(elapsed.toFloat() / durationMs)
            val moved = next.indices.any { next[it][0] != points[it][0] || next[it][1] != points[it][1] }
            points = next
            if (moved) send(MotionEvent.ACTION_MOVE)
            SystemClock.sleep(8)
        }
        points = at(1f)
        send(MotionEvent.ACTION_MOVE)
        if (points.size == 2) send(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT))
        send(MotionEvent.ACTION_UP, 1)
    }

    private fun touch(displayId: Int, down: Long, action: Int, points: Array<FloatArray>): Boolean {
        val up = action and MotionEvent.ACTION_MASK == MotionEvent.ACTION_UP
        val properties = Array(points.size) {
            MotionEvent.PointerProperties().apply { id = it; toolType = MotionEvent.TOOL_TYPE_FINGER }
        }
        val coords = Array(points.size) {
            MotionEvent.PointerCoords().apply {
                x = points[it][0]; y = points[it][1]; size = 1f; pressure = if (up) 0f else 1f
            }
        }
        val event = MotionEvent.obtain(
            down, SystemClock.uptimeMillis(), action, points.size, properties, coords,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        return try { Hidden.inject(event, displayId) } finally { event.recycle() }
    }

    override fun key(ticket: Int, displayId: Int, keyCode: Int) = epoch.get() == ticket && stroke(displayId, keyCode)

    private fun stroke(displayId: Int, keyCode: Int): Boolean {
        val now = SystemClock.uptimeMillis()
        val event = KeyEvent(
            now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD,
        )
        return Hidden.inject(event, displayId) and Hidden.inject(KeyEvent.changeAction(event, KeyEvent.ACTION_UP), displayId)
    }

    /** Keys when the keyboard has them all, otherwise a paste with the clipboard put back. */
    override fun text(ticket: Int, displayId: Int, text: String): Boolean {
        if (epoch.get() != ticket) return false
        val events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(text.toCharArray())
        if (events != null && text.none { it == '\n' }) return events.all { epoch.get() == ticket && Hidden.inject(it, displayId) }
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val before = runCatching { clipboard.primaryClip }.getOrNull()
        clipboard.setPrimaryClip(
            ClipData.newPlainText("Freehands", text).apply {
                description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
            },
        )
        val pasted = stroke(displayId, KeyEvent.KEYCODE_PASTE)
        SystemClock.sleep(250)  // the app reads the clip after the key arrives
        if (before != null) clipboard.setPrimaryClip(before) else clipboard.clearPrimaryClip()
        return pasted
    }

    // ---------------------------------------------------------------- media

    override fun media(command: String, packageName: String, positionMs: Long): Bundle? {
        val sessions = context.getSystemService(MediaSessionManager::class.java).getActiveSessions(null)
        val session = (if (packageName.isEmpty()) sessions.firstOrNull() else sessions.firstOrNull { it.packageName == packageName })
            ?: return null
        when (command) {
            "PLAY" -> session.transportControls.play()
            "PAUSE" -> session.transportControls.pause()
            "NEXT" -> session.transportControls.skipToNext()
            "PREVIOUS" -> session.transportControls.skipToPrevious()
            "SEEK" -> session.transportControls.seekTo(positionMs)
        }
        if (command != "STATUS") SystemClock.sleep(250)  // the app answers through its state
        val state = session.playbackState
        val playing = state?.state == PlaybackState.STATE_PLAYING
        val since = if (playing) SystemClock.elapsedRealtime() - state.lastPositionUpdateTime else 0
        return Bundle().apply {
            putString("app", session.packageName)
            putBoolean("playing", playing)
            putLong("position", (state?.position ?: 0) + (since * (state?.playbackSpeed ?: 0f)).toLong())
            putLong("duration", session.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0)
            putString("title", session.metadata?.description?.title?.toString().orEmpty())
        }
    }

    // ------------------------------------------------------ functions of apps

    override fun functions(): ParcelFileDescriptor {
        val (from, to) = ParcelFileDescriptor.createPipe()
        Thread {
            runCatching {
                ParcelFileDescriptor.AutoCloseOutputStream(to).use { out ->
                    val process = ProcessBuilder("cmd", "app_function", "list-app-functions").redirectErrorStream(true).start()
                    process.outputStream.close()
                    try { process.inputStream.copyTo(out) } finally { process.destroy() }
                }
            }.onFailure { Log.w(TAG, "functions", it) }
        }.start()
        return from
    }

    override fun call(ticket: Int, packageName: String, functionId: String, parameters: String): Bundle {
        val result = when {
            epoch.get() != ticket -> Result(false, "已停止")
            !PACKAGE.matches(packageName) || !FUNCTION.matches(functionId) || !parameters.startsWith("{") -> Result(false, "不能这样调用")
            else -> run(
                "cmd", "app_function", "execute-app-function", "--package", packageName, "--function", functionId,
                "--parameters", parameters, "--timeout-duration", "$CALL_S", seconds = CALL_S + 5L,
            ) { epoch.get() == ticket }
        }
        return Bundle().apply { putBoolean("ok", result.ok); putString("text", result.output.take(MAX_RESULT)) }
    }

    // --------------------------------------------------------------- grants

    override fun grant(name: String): String {
        val grant = ShellGrant.here.firstOrNull { it.name == name } ?: return "未知项目"
        val results = when (grant) {
            ShellGrant.ACCESSIBILITY -> return enableAccessibility()
            ShellGrant.SECURE_SETTINGS -> listOf(run("pm", "grant", appPackage, "android.permission.WRITE_SECURE_SETTINGS"))
            ShellGrant.KEEP_ALIVE -> listOf(run("settings", "put", "global", "adb_enabled", "1"))
            ShellGrant.NOTIFICATIONS -> listOf(run("pm", "grant", appPackage, "android.permission.POST_NOTIFICATIONS"))
            ShellGrant.MICROPHONE -> listOf(run("pm", "grant", appPackage, "android.permission.RECORD_AUDIO"))
            ShellGrant.OVERLAY -> listOf(run("cmd", "appops", "set", appPackage, "SYSTEM_ALERT_WINDOW", "allow"))
            ShellGrant.AUTOSTART ->
                listOf(run("cmd", "appops", "set", appPackage, "${ShellGrant.OP_AUTOSTART}", "allow"))
            ShellGrant.BACKGROUND_START ->
                listOf(run("cmd", "appops", "set", appPackage, "${ShellGrant.OP_BACKGROUND_START}", "allow"))
            ShellGrant.BATTERY -> listOf(run("cmd", "deviceidle", "whitelist", "+$appPackage"))
        }
        return results.firstOrNull { !it.ok }?.output?.take(300)?.ifBlank { "系统拒绝" } ?: ""
    }

    /** Adds our service next to the ones already on; never removes another. */
    private fun enableAccessibility(): String {
        val ours = "$appPackage/$appPackage.access.HandsService"
        val now = run("settings", "get", "secure", "enabled_accessibility_services").output.trim()
        val others = if (now == "null") emptyList() else now.split(':').filter { it.isNotBlank() }
        // A sideloaded app is a "restricted setting" until this is allowed.
        run("cmd", "appops", "set", appPackage, "ACCESS_RESTRICTED_SETTINGS", "allow")
        if (ours !in others) {
            val put = run("settings", "put", "secure", "enabled_accessibility_services", (others + ours).joinToString(":"))
            if (!put.ok) return put.output.take(300)
        }
        return if (run("settings", "put", "secure", "accessibility_enabled", "1").ok) "" else "系统拒绝"
    }

    override fun shutdown() {
        releaseAll()
        Log.i(TAG, "shutdown")
        Thread { SystemClock.sleep(100); exitProcess(0) }.start()
    }

    // -------------------------------------------------------------- helpers

    private class Result(val ok: Boolean, val output: String)

    /** Fixed programs with an argument list: no shell ever parses these. */
    private fun run(vararg command: String, seconds: Long = 10, alive: (() -> Boolean)? = null): Result = runCatching {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        process.outputStream.close()
        if (alive != null) Thread {
            while (process.isAlive && alive()) SystemClock.sleep(50)
            process.destroyForcibly()
        }.start()
        val output = process.inputStream.bufferedReader().readText()
        val done = process.waitFor(seconds, TimeUnit.SECONDS)
        if (!done) process.destroyForcibly()
        Result(done && process.exitValue() == 0, output.trim())
    }.getOrElse { Result(false, it.toString()) }

    private companion object {
        const val TAG = ShellMain.TAG
        const val MIN_MOVES = 12
        const val LIFT_MS = 650  // past the system's long press
        const val REST_MS = 150  // still when it is let go, so it is dropped and not thrown
        val VIEWABLE = Regex("^(https?://|mailto:|content://media/)", RegexOption.IGNORE_CASE)
        const val CALL_S = 30
        const val MAX_RESULT = 100_000
        val FUNCTION = Regex("[A-Za-z_][\\w.$#/:-]{0,300}")
        val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")
        val WATCHED = listOf(
            "INJECT_EVENTS", "CAPTURE_VIDEO_OUTPUT", "ADD_TRUSTED_DISPLAY", "ADD_ALWAYS_UNLOCKED_DISPLAY",
            "WRITE_SECURE_SETTINGS", "GRANT_RUNTIME_PERMISSIONS", "MANAGE_APP_OPS_MODES", "FORCE_STOP_PACKAGES",
            // Held by the shell user in Android 17's source, not in 16's: the official route.
            "ACCESS_COMPUTER_CONTROL",
            // Not held on purpose: protected screens stay black.
            "CAPTURE_SECURE_VIDEO_OUTPUT",
        )
    }
}
