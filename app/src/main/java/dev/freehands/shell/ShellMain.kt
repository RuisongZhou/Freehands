package dev.freehands.shell

import android.app.ActivityManager
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log
import kotlin.system.exitProcess

/**
 * Entry point for app_process, started over adb as the shell user (uid 2000).
 * It hands its binder to the Freehands app and answers that app only.
 */
object ShellMain {
    const val TAG = "FreehandsShell"
    const val METHOD_ATTACH = "attach"
    const val KEY_BINDER = "binder"

    // Held here or the garbage collector takes it, and its death notice, along.
    private lateinit var keeper: Keeper

    @JvmStatic
    fun main(args: Array<String>) {
        if (Process.myUid() != Process.SHELL_UID) {
            System.err.println("Freehands runs as the shell user only, not uid ${Process.myUid()}")
            exitProcess(2)
        }
        val packageName = args.firstOrNull() ?: exitProcess(2)
        try {
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
            val context = ShellContext.create()
            val app = context.packageManager.getApplicationInfo(packageName, 0)
            // The code we run must be that app's own, or its uid would mean nothing.
            check(System.getenv("CLASSPATH") == app.sourceDir) { "CLASSPATH is not the installed app" }
            keeper = Keeper(context, packageName, app.sourceDir, ShellService(context, app.uid, packageName))
            keeper.start()
            Log.i(TAG, "started for uid ${app.uid}")
            Looper.loop()
        } catch (e: Throwable) {
            Log.e(TAG, "cannot start", e)
            System.err.println("Freehands shell helper failed: $e")
            exitProcess(1)
        }
    }

    /** Keeps the app attached: once now, and again each time the app comes back. */
    private class Keeper(
        val context: ShellContext,
        val packageName: String,
        val sourceDir: String,
        val service: ShellService,
    ) {
        private val handler = Handler(Looper.getMainLooper())
        private val token = Binder()
        private var client: IBinder? = null

        fun start() {
            if (!attach()) handler.postDelayed(::poll, POLL_MS)
        }

        private fun attach(): Boolean {
            val reply = runCatching {
                Hidden.callProvider(
                    context, "$packageName.shell", METHOD_ATTACH,
                    Bundle().apply { putBinder(KEY_BINDER, service) }, token,
                )
            }.onFailure { Log.w(TAG, "attach failed", it) }.getOrNull()
            val binder = reply?.getBinder(KEY_BINDER) ?: return false
            return runCatching {
                binder.linkToDeath({ handler.post(::lost) }, 0)
                client = binder
            }.isSuccess
        }

        private fun lost() {
            client = null
            service.releaseAll()  // no app, no screens or gestures left behind
            handler.postDelayed(::poll, POLL_MS)
        }

        private fun poll() {
            if (client != null) return
            val installed = runCatching { context.packageManager.getApplicationInfo(packageName, 0).sourceDir }.getOrNull()
            if (installed != sourceDir) {
                Log.i(TAG, "app updated or removed; leaving")
                exitProcess(0)
            }
            // Never start the app just to hand it a binder: wait until it runs.
            val running = context.getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty()
                .any { packageName in it.pkgList.orEmpty() }
            if (!running || !attach()) handler.postDelayed(::poll, POLL_MS)
        }
    }

    private const val POLL_MS = 1500L
}
