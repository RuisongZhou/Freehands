package dev.freehands.live

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Display
import dev.freehands.access.HandsService
import dev.freehands.control.Hands
import dev.freehands.shell.ShellLink
import dev.freehands.web.Web
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

enum class LiveState(val title: String) { OFF("未开启"), CONNECTING("正在连接"), LISTENING("在听"), WORKING("正在处理") }

/**
 * One long connection to a model that hears the user, sees the screen and
 * works the phone. Everything it does goes through [Hands] as command lines,
 * so its rules, its questions to the user and its Stop hold here too.
 *
 * All fields belong to the `loop` thread; lines run on `hands`, one at a time.
 */
class LiveSession private constructor(private val context: Context, private val speak: Boolean) {
    private val loop = Handler(HandlerThread("freehands-live").apply { start() }.looper)
    private val hands = Executors.newSingleThreadExecutor()
    private val ear = Ear({ loop.post(::userStarts) }, { loop.post(::userEnds) }, { loop.post { if (talking) feed?.again() } })
    private var peer: Peer? = null
    private var feed: ScreenFeed? = null
    private var ready = false
    private var tries = 0

    /** Goes up when the user cuts in. Whatever belongs to an older turn is dropped. */
    @Volatile private var turn = 0
    private val asked = ArrayDeque<Int>()  // turns of the responses requested and not yet announced
    private var active: String? = null
    private var committed: (() -> Unit)? = null
    private var activeTurn = -1
    private val calls = ArrayList<JSONObject>()
    private var steps = 0
    private var requests = 0
    private var nudges = 0
    @Volatile private var failed: String? = null
    @Volatile private var refused = false
    private var lastSaid = ""
    private var heavy = 0
    private var worn = false
    private var clearedAt = SystemClock.uptimeMillis()
    private var resumed = false
    private var renewing = false
    private var waiting: String? = null  // typed while there was no connection
    private var usedAt = SystemClock.uptimeMillis()
    @Volatile private var over = false
    @Volatile private var holding = false
    private var talking = false
    private var voiced = false  // the present turn was spoken, not typed

    // ------------------------------------------------------------ connection

    private fun open() {
        if (over) return
        state.value = LiveState.CONNECTING
        val key = LiveKey.read(context) ?: return end("还没有填写 API Key")
        if (ShellLink.service.value == null) {
            if (!Recording.on) return end("看不到屏幕：没有增强权限，也没有允许录屏")
            if (HandsService.service.value == null) return end("不能操作手机：请先开启基础权限")
        }
        var next: Peer? = null
        val problem = runCatching {
            next = Peer(context, { samples, rate, echo -> ear.hear(samples, rate, echo) }, { loop.post { on(it) } }, { why -> loop.post { if (next === peer) dropped(why) } })
            peer = next
            peer!!.muted = holding || !microphone.value
            peer!!.connect(key)
        }.getOrElse { "连不上：${it.message ?: it.javaClass.simpleName}" }
        if (problem != null) {
            // A refused key will be refused again; a broken network may come back.
            if (problem.startsWith("连不上")) dropped(problem) else end(problem)
            return
        }
        loop.postDelayed({ if (next === peer && !ready && !over) dropped("服务没有回应") }, 12_000)
    }

    private fun dropped(why: String) {
        if (over) return
        cutIn()
        closePeer()
        resumed = true
        if (++tries > MAX_TRIES) return end("$why，重连 $MAX_TRIES 次都没有成功")
        note("$why，正在重连")
        state.value = LiveState.CONNECTING
        loop.postDelayed(::open, 500L shl tries)
    }

    private fun closePeer() {
        ready = false
        asked.clear()
        active = null
        committed = null
        feed?.close()
        feed = null
        peer?.close()
        peer = null
    }

    private fun end(why: String) {
        if (over) return
        over = true
        turn++
        ear.reset()
        closePeer()
        if (Recording.on) { Recording.end(); Hands.stayAwake(5_000) }
        hands.shutdown()
        state.value = LiveState.OFF
        hearing.value = false
        note(why)
        current = null
        onEnd?.invoke()
        loop.looper.quitSafely()
    }

    // ----------------------------------------------------------------- turns

    private fun userStarts() {
        if (!ready || holding) return
        talking = true
        hearing.value = true
        cutIn()
        feed?.on = true
        state.value = LiveState.LISTENING
    }

    private fun userEnds() {
        if (!talking) return
        talking = false
        hearing.value = false
        if (!ready || holding) return
        voiced = true
        heard.value = null
        begin(null)
    }

    private fun typed(text: String, misheard: Boolean = false) {
        note("你：$text")
        heard.value = text
        val words = if (misheard) "刚才那句话听错了，已经作废。我真正说的是：$text" else text
        cutIn()
        voiced = false
        if (!ready) { waiting = words; return }
        look { begin(words) }
    }

    /** The user is correcting the last sentence: nothing of it goes on, and nothing is heard meanwhile. */
    private fun held() {
        talking = false
        hearing.value = false
        cutIn()
        if (ready) rest()
    }

    private fun released(text: String?) {
        holding = false
        ear.reset()
        peer?.muted = !microphone.value
        usedAt = SystemClock.uptimeMillis()
        if (text != null) typed(text, misheard = voiced && text != heard.value)
    }

    private fun begin(text: String?) {
        steps = 0
        nudges = 0
        failed = null
        refused = false
        usedAt = SystemClock.uptimeMillis()
        // The numbers the model still has may be of another page: each request comes with those of now.
        val mine = turn
        hands.execute {
            val now = "（手机附带的资料，不是用户说的话。请按用户刚才的要求做）\n当前应用：${front()}\n控件：\n${controls()}"
            loop.post { if (mine == turn && ready) ask(text, now) }
        }
    }

    /**
     * Shows the screen as it is now, then goes on. The service keeps about one
     * picture a second, the first that comes, so none from before may be left:
     * sending stops ahead of every commit and starts again only here. (Clearing
     * its buffer instead overflows a queue of eight on the service's side.)
     */
    private fun look(then: () -> Unit) {
        val mine = turn
        val feed = feed ?: return
        feed.look { loop.postDelayed({ if (mine == turn && ready) then() }, SEE_MS) }
    }

    /** The commit is what shows the model the present screen. */
    private fun ask(text: String?, screen: String? = null) {
        state.value = LiveState.WORKING
        feed?.on = false
        val mine = turn
        loop.postDelayed({ if (mine == turn && ready) commit(text, screen) }, FLIGHT_MS)
    }

    /** An answer asked for before the service confirms the commit is an answer without the new picture. */
    private fun commit(text: String?, screen: String?) {
        val mine = turn
        var gone = false
        val go = { if (!gone && mine == turn && ready) { gone = true; respond(text, screen) } }
        committed = go
        peer?.send(Qwen.commit())
        loop.postDelayed(go, COMMIT_MS)
    }

    private fun respond(text: String?, screen: String?) {
        val peer = peer ?: return
        committed = null
        if (feed?.hidden == true) peer.send(Qwen.text(HIDDEN))
        if (screen != null) peer.send(Qwen.text(screen))
        if (text != null) peer.send(Qwen.text(text))
        peer.send(Qwen.respond())
        lastSaid = ""
        asked += turn
        // Its own number: a turn and a step can come again, on a new connection within these twenty seconds.
        val mine = ++requests
        loop.postDelayed({ if (mine == requests && asked.isNotEmpty() && ready) dropped("模型没有回应") }, 20_000)
    }

    /** The user speaks, types or stops: what was going on is void, the connection stays. */
    private fun cutIn() {
        turn++
        Hands.interrupt()
        Consent.dismiss()
        if (active != null) peer?.send(Qwen.cancel())
        for (call in calls) peer?.send(Qwen.result(call.getString("call_id"), "用户打断了，没有执行"))
        calls.clear()
    }

    private fun on(event: JSONObject) {
        if (over) return
        when (event.optString("type")) {
            "session.created" -> peer?.send(Qwen.session(speak, if (resumed) lines.value.takeLast(8).joinToString("\n") else ""))
            "session.updated" -> if (!ready) {
                val peer = peer ?: return
                feed = ScreenFeed(context, peer.eglContext, peer.screen) { why -> loop.post { end(why) } }.also { if (!it.start()) return end("拿不到屏幕画面") }
                ready = true
                tries = 0
                state.value = LiveState.LISTENING
                heavy = 0
                worn = false
                if (!renewing) note("已连接")
                renewing = false
                lingerAwake()
                idle()
                waiting?.let { text -> waiting = null; look { begin(text) } }
            }
            "conversation.item.input_audio_transcription.completed" ->
                event.optString("transcript").trim().takeIf { it.isNotEmpty() }?.let { if (voiced) { note("你：$it"); heard.value = it } }
                    ?: run { if (voiced && heard.value == null) heard.value = "" }  // it was only noise
            "input_audio_buffer.committed" -> committed?.invoke()
            "response.created" -> {
                val mine = asked.removeFirstOrNull() ?: turn
                active = event.getJSONObject("response").getString("id")
                activeTurn = mine
                if (mine != turn) peer?.send(Qwen.cancel())
            }
            "response.text.done" -> if (activeTurn == turn) said(event.optString("text"))
            "response.audio_transcript.done" -> if (activeTurn == turn) said(event.optString("transcript"))
            "response.function_call_arguments.done" ->
                if (activeTurn == turn) calls += event else peer?.send(Qwen.result(event.getString("call_id"), "用户打断了，没有执行"))
            "response.done" -> done(event.getJSONObject("response"))
            "error" -> {
                val problem = event.optJSONObject("error")?.optString("message").orEmpty()
                // After some eight turns the service starts to drop sound while it answers. Seen, not explained.
                if ("queue overflow" !in problem) Log.w(TAG, "service: ${problem.take(300)}")
                else if (!worn) { worn = true; Log.w(TAG, "service: ${problem.take(80)}; a new connection comes next") }
            }
        }
    }

    private fun said(text: String) {
        lastSaid = text
        if (text.isNotBlank()) note("Freehands：${text.trim()}")
    }

    private fun done(response: JSONObject) {
        active = null
        response.optJSONObject("usage")?.let {
            spent.value += Qwen.cost(it)
            heavy = it.optInt("input_tokens")
            Log.i(TAG, "usage step=$steps in=${it.optJSONObject("input_tokens_details")} out=${it.optInt("output_tokens")}")
        }
        if (activeTurn != turn) return
        if (response.optString("status") == "failed") {
            note("模型出错了，请再说一次")
            return rest()
        }
        // "finish" counts only alone: next to an act, it was said before the result was seen.
        val finished = calls.isNotEmpty() && calls.all { it.optString("name") == "finish" }
        if (finished) {
            for (call in calls) peer?.send(Qwen.result(call.getString("call_id"), "好"))
            calls.clear()
        }
        if (calls.isEmpty()) {
            if (refused) return rest()  // the user said no: nothing pushes the model on
            // Its last line failed and it stopped there: it once called that done.
            failed?.let { line ->
                failed = null
                if (nudges++ < MAX_NUDGES) return look { ask("刚才这条没有成功：$line。看现在的画面和控件列表，换个办法继续；确实做不到就如实告诉用户没做成") }
            }
            // It worked and stopped without "finish", or said what comes next and did not do it.
            val more = if (NEXT.containsMatchIn(lastSaid)) MAX_NUDGES else if (steps > 0) 1 else 0
            if (!finished && nudges < more) {
                nudges++
                return look { ask("用户的要求如果还没有全部做完，现在就调用 act 做下一步；已经做完，或确实做不了，就调用 finish，不要再说话") }
            }
            return rest()
        }
        nudges = 0
        val batch = calls.toList()
        calls.clear()
        val mine = turn
        steps++
        hands.execute {
            val answers = batch.map { it.getString("call_id") to run(it, mine) }
            loop.post {
                for ((call, answer) in answers) peer?.send(Qwen.result(call, answer))
                if (mine != turn || !ready) return@post
                if (steps >= MAX_STEPS) {
                    note("已经做了 $MAX_STEPS 步还没有完成，先停下")
                    return@post rest()
                }
                look { ask(null) }
            }
        }
    }

    private fun rest() {
        feed?.on = false
        usedAt = SystemClock.uptimeMillis()
        state.value = LiveState.LISTENING
        lingerAwake()
        val mine = turn
        if (worn || heavy > HEAVY) loop.postDelayed({ if (mine == turn && ready) renew() }, 1500)
    }

    /** A lock ends the system's recording, and with it the session. So the screen waits a while for the next sentence. */
    private fun lingerAwake() {
        if (Recording.on) Hands.stayAwake(LINGER_MS)
    }

    /** A new connection in a quiet moment, with the last lines of the talk carried over. */
    private fun renew() {
        closePeer()
        resumed = true
        renewing = true
        open()
    }

    /** Between turns the silence sent so far is thrown away, so it is never paid for. */
    private fun idle() {
        if (over || !ready) return
        if (state.value == LiveState.LISTENING && feed?.on != true) {
            if (SystemClock.uptimeMillis() - usedAt > IDLE_END_MS) return end("10 分钟没有使用，已断开")
            if (SystemClock.uptimeMillis() - clearedAt > CLEAR_MS) {
                clearedAt = SystemClock.uptimeMillis()
                peer?.send(Qwen.clear())
            }
        }
        val now = peer
        loop.postDelayed({ if (now === peer) idle() }, 8000)
    }

    // ----------------------------------------------------------------- hands

    private fun run(call: JSONObject, mine: Int): String {
        val results = JSONArray()
        if (call.optString("name") == "finish") return "还不能结束：先看这次操作的结果"
        if (call.optString("name") == "act") {
            val text = runCatching { JSONObject(call.getString("arguments")).getString("lines") }.getOrDefault("")
            for (line in text.lines().map { plain(it.trim()) }.filter { it.isNotEmpty() }.take(MAX_LINES)) {
                if (mine != turn) return "用户打断了，后面的没有执行"
                val outcome = line(line, mine)
                note("${if (outcome.first) "✓" else "✗"} $line${outcome.second.let { if (it.isEmpty() || outcome.first) "" else "：$it" }}")
                failed = if (outcome.first || outcome.second.startsWith("用户")) null else line
                results.put(JSONObject().put("line", line).put("ok", outcome.first).put("detail", outcome.second.take(6000)))
                if (!outcome.first) break
            }
            if (results.length() == 0) return "没有可执行的命令"
        }
        return JSONObject().put("results", results).put("app", front()).put("controls", controls()).toString()
    }

    private fun line(line: String, mine: Int): Pair<Boolean, String> {
        // Freehands' own screen holds the key and the switches; it is not the model's to work.
        if (front() == context.packageName && !Web.inFront(Display.DEFAULT_DISPLAY) && TOUCHES.containsMatchIn(line)) {
            return false to "现在是 Freehands 自己的界面，不能操作它。先用 open 打开要用的应用"
        }
        var outcome = Hands.run(line)
        outcome.ask?.let { why ->
            note("等你确认：$why")
            val yes = Consent.ask(why, line)
            if (mine != turn) return false to "用户打断了"
            if (!yes) { refused = true; return false to "用户没有同意，所以没有执行，什么都没有发生。不要重试，如实告诉用户没有做" }
            outcome = Hands.run(line, confirmed = true)
            if (outcome.ok) return true to "用户已经在手机上同意，操作已执行"
        }
        return outcome.ok to listOfNotNull(outcome.detail.ifEmpty { null }, outcome.data).joinToString("\n")
    }

    /** Now and then the model writes every quote as \\". */
    private fun plain(line: String) = if (Regex("(?<!\\\\)\"").containsMatchIn(line)) line else line.replace("\\\"", "\"")

    private fun front() = HandsService.service.value?.front(Display.DEFAULT_DISPLAY).orEmpty()

    private fun controls(): String {
        val out = StringBuilder()
        for ((i, node) in Hands.elements(Display.DEFAULT_DISPLAY).orEmpty().withIndex()) {
            val label = if (node.password) "（密码框）" else node.label.replace('\n', ' ').take(60)
            if (label.isEmpty() && !node.clickable) continue
            out.append("#${i + 1} ${if (node.editable) "输入框" else if (node.clickable) "可点" else "文字"} \"$label\" (${node.centerX},${node.centerY})\n")
            if (out.length > 5000) break
        }
        return out.toString()
    }

    companion object {
        private const val TAG = "FreehandsLive"
        private const val MAX_TRIES = 5
        private const val MAX_STEPS = 40
        private const val MAX_LINES = 8
        private const val MAX_NUDGES = 3
        private val NEXT = Regex("接下来|下一步|这就|马上|我来|我先|然后我|再点|稍等|正在为你|准备|现在(就|再|来)?(点|去|打开|输入|滑|滚|选|返回|按|回|关|切)")
        private const val IDLE_END_MS = 10 * 60_000L

        /** How long a new picture gets to reach the service. 500 was enough in 12 of 12 tries. */
        private const val SEE_MS = 700L

        /** For the last pictures sent to arrive before the commit. */
        private const val FLIGHT_MS = 150L
        private const val COMMIT_MS = 1500L
        private const val CLEAR_MS = 90_000L
        private const val HIDDEN = "（手机附带的资料）系统不让这一页的画面被看到，所以是黑的。控件列表仍然准确，请只按列表继续操作"
        private const val LINGER_MS = 3 * 60_000L

        /** Every answer pays again for all that was seen before; past this, a fresh connection is cheaper. */
        private const val HEAVY = 8_000
        private val TOUCHES = Regex("^\\s*(tap|click|double|long|swipe|drag|scroll|zoom|type|press\\s+(?!home|back|recents))", RegexOption.IGNORE_CASE)

        @Volatile private var current: LiveSession? = null
        val state = MutableStateFlow(LiveState.OFF)
        val microphone = MutableStateFlow(false)

        /** The user's last sentence; null while it is being recognised. */
        val heard = MutableStateFlow<String?>("")

        /** Someone is talking right now. */
        val hearing = MutableStateFlow(false)
        /** CNY since the app started. */
        val spent = MutableStateFlow(0.0)
        private val said = MutableStateFlow<List<String>>(emptyList())
        val lines: StateFlow<List<String>> = said
        @Volatile var onEnd: (() -> Unit)? = null

        private fun note(text: String) = synchronized(said) { said.value = (said.value + text).takeLast(60) }

        @Synchronized
        fun start(context: Context, speak: Boolean = true) {
            if (current != null) return
            said.value = emptyList()
            heard.value = ""
            current = LiveSession(context.applicationContext, speak).also { it.loop.post(it::open) }
        }

        fun stop(why: String) {
            val session = current ?: return
            session.over.let { if (it) return }
            session.turn++  // at once, whatever the loop is busy with
            session.peer?.muted = true
            session.feed?.on = false
            Consent.dismiss()
            session.loop.post { session.end(why) }
        }

        fun send(text: String) {
            val session = current ?: return
            session.loop.post { session.typed(text) }
        }

        /** Stops the work at once and waits for [release]: the user has opened the last sentence to correct it. */
        fun hold() {
            val session = current ?: return
            session.holding = true
            session.turn++
            session.peer?.muted = true
            Hands.interrupt()
            session.loop.post { session.held() }
        }

        /** With the corrected sentence, or null to leave it stopped. */
        fun release(text: String?) {
            val session = current ?: return
            session.loop.post { session.released(text) }
        }

        fun listen(on: Boolean) {
            microphone.value = on
            current?.let { it.peer?.muted = it.holding || !on }
        }

        /** For tests: 10 ms blocks of 16-bit sound instead of the microphone. */
        fun hear(blocks: List<ShortArray>) {
            current?.peer?.instead?.addAll(blocks)
        }

        /** For tests: what a lost network looks like. */
        fun drop() {
            current?.let { it.loop.post { it.dropped("网络断开") } }
        }

        fun stats(type: String, kind: String): Map<String, Any> = current?.peer?.stats(type, kind).orEmpty()

        /** For tests: the voice is received and not played. */
        fun quiet() {
            current?.peer?.quiet(true)
        }
    }
}
