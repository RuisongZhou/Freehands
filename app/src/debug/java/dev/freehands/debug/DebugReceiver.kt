package dev.freehands.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.provider.Settings
import android.util.Log
import dev.freehands.adb.AdbLink
import dev.freehands.check.SelfCheck
import dev.freehands.control.Hands
import dev.freehands.live.LiveSession
import dev.freehands.live.LiveState
import dev.freehands.shell.ShellGrant
import dev.freehands.shell.ShellLink
import java.io.File
import kotlin.concurrent.thread

/** Test hooks for scripts/e2e.sh. Debug builds only, and only adb holds the permission to call it. */
class DebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        when (intent.action) {
            "dev.freehands.debug.CHECK" -> thread {
                val mode = SelfCheck.Mode.valueOf(intent.getStringExtra("mode")!!)
                var bad = 0
                SelfCheck(app) {
                    if (!it.ok) bad++
                    Log.i(TAG, "${if (it.ok) "PASS" else "FAIL"} ${it.name} ${it.ms}ms ${it.detail}")
                }.run(mode)
                Log.i(TAG, "DONE $mode failed=$bad")
            }
            "dev.freehands.debug.ATOMS" -> thread {
                Atoms.start(app, intent.getStringExtra("suites").orEmpty().split(',').filter { it.isNotBlank() }, !intent.getBooleanExtra("background", false))
            }
            "dev.freehands.debug.GRANT" -> thread {
                for (grant in ShellGrant.here) {
                    Log.i(TAG, "GRANT ${grant.name} ${ShellLink.service.value?.grant(grant.name)?.ifEmpty { "ok" } ?: "no helper"}")
                }
                val facts = ShellLink.service.value?.diagnose()
                facts?.keySet()?.sorted()?.forEach { Log.i(TAG, "SHELL $it=${facts.getBoolean(it)}") }
                Log.i(TAG, "DONE GRANT")
            }
            // Does the helper outlive adbd? Turns all debugging off for a while, then USB back on.
            "dev.freehands.debug.ADB_OFF" -> thread {
                val settings = app.contentResolver
                Settings.Global.putInt(settings, "adb_wifi_enabled", 0)
                Settings.Global.putInt(settings, "adb_enabled", 0)
                Thread.sleep(8000)
                Log.i(TAG, "ADB_OFF helper=${ShellLink.service.value != null} tier=${Hands.tier} run=${Hands.run("press home")}")
                Settings.Global.putInt(settings, "adb_enabled", 1)
            }
            // A real app on a background display; writes what that display shows to files/demo.png.
            "dev.freehands.debug.DEMO" -> thread {
                val display = Hands.openBackgroundDisplay() ?: return@thread Unit.also { Log.i(TAG, "DEMO no display") }
                TestSite(app).use { site ->
                    for (line in intent.getStringExtra("lines")!!.replace("{site}", site.url).split(';')) {
                        if (line.trim() == "nodes") Hands.elements(display)?.forEachIndexed { i, n -> Log.i(TAG, "DEMO #${i + 1} $n") }
                        else Log.i(TAG, "DEMO $line -> ${Hands.run(line.trim(), display)}")
                    }
                }
                val file = File(app.filesDir, "demo.png")
                Hands.capture(display)?.let { shot -> file.outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) } }
                Log.i(TAG, "DEMO front=${Hands.nodes(0)?.firstOrNull()?.packageName} DONE")
                Hands.closeBackgroundDisplay(display)
            }
            // A phone away from Wi-Fi with USB debugging kept on: wireless off, USB on.
            "dev.freehands.debug.WIFI_OFF" -> thread {
                Settings.Global.putInt(app.contentResolver, "adb_wifi_enabled", 0)
                Thread.sleep(4000)
                Log.i(TAG, "WIFI_OFF helper=${ShellLink.service.value != null}")
            }
            "dev.freehands.debug.RESTORE" -> thread {
                Log.i(TAG, "RESTORE ${AdbLink.restore(app) ?: "ok"} tier=${Hands.tier}")
            }
            // files/live.key goes into the Keystore and is deleted: a key in an intent could end up in a log.
            "dev.freehands.debug.LIVE_KEY" -> File(app.filesDir, "live.key").let { file ->
                if (file.exists()) dev.freehands.live.LiveKey.save(app, file.readText())
                file.delete()
                Log.i(TAG, "LIVE_KEY ${dev.freehands.live.LiveKey.has(app)}")
            }
            // What the main screen reads as, to files/nodes.txt: a screen's text does not belong in the log.
            "dev.freehands.debug.NODES" -> thread {
                val t = android.os.SystemClock.uptimeMillis()
                val list = Hands.elements(0).orEmpty()
                val text = list.withIndex().joinToString("\n") { (i, n) -> "#${i + 1} ${n.role} w=${n.window} click=${n.clickable} edit=${n.editable} on=${n.on} web=${n.web} [${n.left},${n.top},${n.right},${n.bottom}] ${n.packageName} | ${n.label.take(60)}" }
                File(app.filesDir, "nodes.txt").writeText("${android.os.SystemClock.uptimeMillis() - t} ms, ${list.size}\n$text")
                Log.i(TAG, "NODES ${list.size}")
            }
            // Requests to the real model about whatever is in front, as if typed, with | between them. It costs money. The talk goes to files/live.txt.
            "dev.freehands.debug.ASK" -> thread {
                val out = File(app.filesDir, "live.txt").apply { delete() }
                // Kept only when asked for: it holds all that was on the screen.
                if (intent.getBooleanExtra("trace", false)) File(app.filesDir, "trace").let { dir ->
                    dir.mkdirs()
                    dev.freehands.live.Driver.trace = { case, answer ->
                        val name = File(dir, "${System.currentTimeMillis()}")
                        case.picture?.let { b -> File("$name.jpg").outputStream().use { b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 60, it) } }
                        File("$name.json").writeText(org.json.JSONObject().put("question", dev.freehands.live.Driver.question(case)).put("answer", answer ?: org.json.JSONObject.NULL).toString())
                    }
                }
                fun until(seconds: Int, test: () -> Boolean): Boolean {
                    val end = android.os.SystemClock.uptimeMillis() + seconds * 1000
                    while (!test()) { if (android.os.SystemClock.uptimeMillis() > end) return false; Thread.sleep(100) }
                    return true
                }
                if (LiveSession.state.value == LiveState.OFF) dev.freehands.live.LiveService.start(app)
                until(20) { LiveSession.state.value == LiveState.LISTENING }
                Hands.run("press home")
                for (text in intent.getStringExtra("text")!!.split('|')) {
                    val start = android.os.SystemClock.uptimeMillis()
                    val from = LiveSession.lines.value.size  // 60 are kept, enough for a few requests
                    var told = from
                    LiveSession.send(text)
                    until(5) { LiveSession.state.value == LiveState.WORKING }
                    val done = until(intent.getIntExtra("seconds", 120)) {
                        val now = LiveSession.lines.value
                        for (line in now.drop(told)) out.appendText("${(android.os.SystemClock.uptimeMillis() - start) / 100 / 10.0}s $line\n")
                        told = now.size
                        LiveSession.state.value != LiveState.WORKING
                    }
                    for (line in LiveSession.lines.value.drop(told)) out.appendText("${(android.os.SystemClock.uptimeMillis() - start) / 100 / 10.0}s $line\n")
                    out.appendText("-- ${if (done) "结束" else "超时"} ${LiveSession.state.value} ¥${LiveSession.spent.value}\n")
                    Thread.sleep(1500)
                }
                out.appendText("DONE\n")
                LiveSession.stop("测试结束")
                Log.i(TAG, "ASK done")
            }
            "dev.freehands.debug.FORGET" -> dev.freehands.live.Ways.run { clear(home(app)) }
            "dev.freehands.debug.LINE" -> thread {
                val t = android.os.SystemClock.uptimeMillis()
                val outcome = Hands.run(intent.getStringExtra("line")!!, intent.getIntExtra("display", 0), confirmed = intent.getBooleanExtra("confirmed", false), quick = intent.getBooleanExtra("quick", false))
                Log.i(TAG, "LINE ${android.os.SystemClock.uptimeMillis() - t} ms $outcome tier=${Hands.tier}")
            }
        }
    }

    private companion object { const val TAG = "FreehandsTest" }
}
