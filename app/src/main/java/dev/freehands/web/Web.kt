package dev.freehands.web

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import dev.freehands.access.Node
import dev.freehands.action.Action
import dev.freehands.action.WebCommand
import dev.freehands.control.Outcome
import dev.freehands.safety.SafetyRules
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Works the built-in browser from the inside: no pixels, no guessing where things are. */
object Web {
    private const val VIA = "内置浏览器"
    private const val LOAD_MS = 25_000L
    private val BROKEN = Regex("CONNECTION_(CLOSED|RESET|ABORTED)|EMPTY_RESPONSE|NETWORK_CHANGED")
    private val main = Handler(Looper.getMainLooper())
    private val pages = ConcurrentHashMap<Int, WebActivity>()

    fun attach(displayId: Int, page: WebActivity) {
        pages.put(displayId, page)?.finish()
    }

    fun detach(page: WebActivity) {
        pages.values.remove(page)
    }

    fun inFront(displayId: Int) = pages[displayId]?.let { page -> onMain { page.hasWindowFocus() } } == true

    /** `launch` puts the browser on the display and says why not otherwise. */
    fun run(a: Action.Web, displayId: Int, confirmed: Boolean, alive: () -> Boolean, launch: () -> String): Outcome {
        if (a.command == WebCommand.OPEN) {
            val url = a.target!!.trim()
            if ("://" in url && !Regex("^https?://", RegexOption.IGNORE_CASE).containsMatchIn(url)) return no("只能打开 http 和 https 网页")
            val old = pages[displayId]
            // Still in front: same window, and the page before stays one step back.
            if (old != null && onMain { old.hasWindowFocus() } == true) {
                return visit(old, url, alive)
            }
            launch().takeIf { it.isNotEmpty() }?.let { return no(it) }
            val page = wait(8000, alive) { pages[displayId]?.takeIf { it !== old && it.ready } } ?: return no("浏览器没有打开")
            return visit(page, url, alive)
        }
        val page = pages[displayId] ?: return no("还没有打开网页，请先 web open")
        return when (a.command) {
            WebCommand.READ -> ask(page, "snapshot").let {
                it.problem() ?: Outcome(true, VIA, "${it.optInt("controls")} 个控件", data = "${it.optString("title")}\n${it.optString("url")}\n\n${it.optString("text")}")
            }
            WebCommand.CLICK -> {
                val at = look(page, a)
                at.problem()?.let { return it }
                question(at, confirmed)?.let { return it }
                val answer = ask(page, "click", JSONObject().put("n", at.getInt("n")))
                answer.problem() ?: settled(page, alive, answer.optBoolean("leaves"))
            }
            WebCommand.TYPE -> {
                val at = look(page, a)
                at.problem()?.let { return it }
                if (at.optBoolean("password")) return no("这是密码框，请你自己输入")
                ask(page, "type", JSONObject().put("n", at.getInt("n")).put("text", a.text)).problem() ?: yes("“${at.optString("name")}”已填写")
            }
            WebCommand.SUBMIT -> {
                val form = ask(page, "form")
                form.problem()?.let { return it }
                if (!confirmed && !form.optBoolean("search")) return Outcome(false, VIA, "要先提示你", ask = "提交网页表单")
                ask(page, "submit").let { it.problem() ?: settled(page, alive, it.optBoolean("leaves")) }
            }
            WebCommand.SCROLL -> ask(page, "scroll", args(a)).let {
                it.problem() ?: yes(if (it.optBoolean("end")) "到底了" else "移动了 ${it.optInt("moved")}")
            }
            WebCommand.WAIT -> {
                val found = wait(a.value.toLong(), alive) { true.takeIf { !page.loading && ask(page, "has", args(a)).optBoolean("ok") } }
                if (found == true) yes() else no("等了 ${a.value / 1000} 秒，网页里没有出现“${a.target}”")
            }
            WebCommand.BACK, WebCommand.FORWARD -> {
                val back = a.command == WebCommand.BACK
                // Not canGoBack(): it leaves out pages a script went to, which is how every click here gets there.
                val there = onMain { page.web.copyBackForwardList().let { if (back) it.currentIndex > 0 else it.currentIndex < it.size - 1 } }
                if (there != true) return no(if (back) "没有上一页" else "没有下一页")
                onMain { page.expectLoad { evaluateJavascript(if (back) "history.back()" else "history.forward()", null) } }
                loaded(page, alive)
            }
            WebCommand.RELOAD -> {
                onMain { page.expectLoad { reload() } }
                loaded(page, alive)
            }
            WebCommand.PLAY, WebCommand.PAUSE, WebCommand.SEEK -> media(page, a, alive)
            WebCommand.OPEN -> error("handled above")
        }
    }

    private fun media(page: WebActivity, a: Action.Web, alive: () -> Boolean): Outcome {
        ask(page, "media", JSONObject().put("target", a.command.name).put("value", a.value)).problem()?.let { return it }
        val status = JSONObject().put("target", "STATUS")
        val now = wait(5000, alive) {
            ask(page, "media", status).takeIf {
                it.has("error") || when (a.command) {
                    WebCommand.PLAY -> it.optBoolean("playing") && it.optDouble("position") > 0
                    WebCommand.PAUSE -> !it.optBoolean("playing")
                    else -> it.optInt("ready") >= 2 && it.optDouble("position") >= a.value - 0.5
                }
            }
        } ?: return no("视频没有响应")
        now.problem()?.let { return it }
        return yes("${if (now.optBoolean("playing")) "播放中" else "已暂停"} ${now.optDouble("position").toInt()}/${now.optDouble("duration").toInt()} 秒")
    }

    private fun args(a: Action.Web) = JSONObject().put("target", a.target ?: "").put("n", a.n ?: 0).put("value", a.value)
    private fun look(page: WebActivity, a: Action.Web) = ask(page, "look", args(a))

    /** The same words that announce a button in an app announce it on a page. */
    private fun question(at: JSONObject, confirmed: Boolean): Outcome? {
        if (confirmed || at.optString("role") == "field") return null
        val why = SafetyRules.reason(listOf(Node(at.optString("name"), at.optString("role"), 0, 0, 1, 1, clickable = true)))
        return why?.let { Outcome(false, VIA, "要先提示你", ask = it) }
    }

    /** A click may or may not lead to another page. */
    private fun settled(page: WebActivity, alive: () -> Boolean, leaves: Boolean): Outcome {
        wait(if (leaves) 4000 else 150, alive) { true.takeIf { page.loading } }
        return if (page.loading) loaded(page, alive) else yes()
    }

    /** Once more when the connection broke, as anyone would. */
    private fun visit(page: WebActivity, url: String, alive: () -> Boolean): Outcome {
        onMain { page.go(url) }
        val first = loaded(page, alive)
        if (first.ok || !alive() || page.failure?.let(BROKEN::containsMatchIn) != true) return first
        SystemClock.sleep(500)
        onMain { page.go(url) }
        return loaded(page, alive)
    }

    private fun loaded(page: WebActivity, alive: () -> Boolean): Outcome {
        wait(LOAD_MS, alive) { true.takeIf { !page.loading } } ?: return no(if (alive()) "网页 ${LOAD_MS / 1000} 秒还没有打开" else "")
        page.failure?.let { return no("网页打不开：$it") }
        return yes(onMain { page.web.title }.orEmpty())
    }

    private fun yes(detail: String = "") = Outcome(true, VIA, detail)
    private fun no(detail: String) = Outcome(false, VIA, detail)
    private fun JSONObject.problem(): Outcome? = optString("error").takeIf { it.isNotEmpty() }?.let(::no)

    private fun ask(page: WebActivity, action: String, args: JSONObject = JSONObject()): JSONObject {
        val answer = AtomicReference<String?>()
        val done = CountDownLatch(1)
        main.post {
            page.web.evaluateJavascript("window.__freehands ? window.__freehands(${JSONObject.quote(action)}, $args) : null") {
                answer.set(it)
                done.countDown()
            }
        }
        done.await(5, TimeUnit.SECONDS)
        return runCatching { JSONObject(answer.get()!!) }.getOrElse { JSONObject().put("error", "网页没有回应") }
    }

    private fun <T> wait(ms: Long, alive: () -> Boolean, test: () -> T?): T? {
        val until = SystemClock.uptimeMillis() + ms
        while (alive() && SystemClock.uptimeMillis() < until) {
            test()?.let { return it }
            SystemClock.sleep(40)
        }
        return null
    }

    private fun <T> onMain(body: () -> T): T? {
        val done = CountDownLatch(1)
        val result = AtomicReference<T?>()
        main.post { try { result.set(body()) } finally { done.countDown() } }
        done.await(5, TimeUnit.SECONDS)
        return result.get()
    }
}
