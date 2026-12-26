package dev.freehands.live

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Display
import dev.freehands.access.HandsService
import dev.freehands.access.Node
import dev.freehands.access.Nodes
import dev.freehands.action.Relative
import dev.freehands.control.Hands
import dev.freehands.shell.ShellLink
import dev.freehands.web.Web
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import kotlin.math.abs

enum class LiveState(val title: String) { OFF("未开启"), CONNECTING("正在连接"), LISTENING("在听"), WORKING("正在处理") }

/**
 * One long connection to a model that hears the user, sees the screen and
 * works the phone. Everything it does goes through [Hands] as command lines,
 * so its rules, its notices to the user and its Stop hold here too.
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
    @Volatile private var refused = false
    private var announced = false  // the last line: what cannot be taken back

    /** What the model said last. The user reads it only once [Judge] has compared it with the screen. */
    private var answer = ""
    @Volatile private var goal: String? = null  // what it takes to be done, once the judge has said so
    private var rejected = 0
    private var insisted = 0  // rejected, and then it did nothing but say so again

    /** What was done in this turn, how it went and what it changed. Of the `hands` thread, as are the next two. */
    private val did = ArrayList<String>()
    private var shown: List<Node> = emptyList()
    private var listed = ""
    @Volatile private var askedAt = 0L

    /** Steps in a row that changed nothing on the screen, and how it looked after the last of them. */
    @Volatile private var dead = 0
    private var looked: Bitmap? = null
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
        rejected = 0
        insisted = 0
        goal = null
        answer = ""
        refused = false
        usedAt = SystemClock.uptimeMillis()
        // The numbers the model still has may be of another page: each request comes with those of now.
        val mine = turn
        hands.execute {
            dead = 0
            looked = null
            did.clear()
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
        askedAt = SystemClock.uptimeMillis()
        asked += turn
        // Its own number: a turn and a step can come again, on a new connection within these twenty seconds.
        val mine = ++requests
        loop.postDelayed({ if (mine == requests && asked.isNotEmpty() && ready) dropped("模型没有回应") }, 20_000)
    }

    /** The user speaks, types or stops: what was going on is void, the connection stays. */
    private fun cutIn() {
        turn++
        Hands.interrupt()
        Notice.dismiss()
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
        if (text.isNotBlank()) answer = text.trim()
    }

    /** The turn is over. */
    private fun conclude() {
        if (answer.isNotEmpty()) note("Freehands：$answer")
        rest()
    }

    private fun done(response: JSONObject) {
        active = null
        response.optJSONObject("usage")?.let {
            val price = Qwen.cost(it)
            spent.update { sum -> sum + price }
            heavy = it.optInt("input_tokens")
            Log.i(TAG, "usage step=$steps in=${it.optJSONObject("input_tokens_details")} out=${it.optInt("output_tokens")}")
        }
        if (activeTurn != turn) return
        if (response.optString("status") == "failed") {
            note("模型出错了，请再说一次")
            return rest()
        }
        if (calls.isEmpty()) return check()  // it takes two to stop
        answer = ""  // said along the way; nobody asked for it
        insisted = 0
        val batch = calls.toList()
        calls.clear()
        val mine = turn
        steps++
        hands.execute {
            val from = SystemClock.uptimeMillis()
            val answers = batch.map { it.getString("call_id") to run(it, mine) }
            Log.i(TAG, "step=$steps model=${from - askedAt} hands=${SystemClock.uptimeMillis() - from} ms")
            val opinion = inquire(mine, null)
            loop.post {
                for ((call, answer) in answers) peer?.send(Qwen.result(call, answer))
                if (mine != turn || !ready) return@post
                // The last word. Asked for more, model and judge would find that it is not done yet, and do it.
                if (refused) {
                    answer = "你按了取消，这一步没有做"
                    return@post conclude()
                }
                if (steps >= MAX_STEPS) {
                    note("已经做了 $MAX_STEPS 步还没有完成，先停下")
                    return@post rest()
                }
                if (dead >= MAX_DEAD) {
                    note("连续 $dead 次操作，屏幕都没有变化，先停下。可以换个说法，或者自己点一下再让我继续")
                    return@post rest()
                }
                // The new picture and what the judge says of it come together.
                look {
                    opinion.thenAccept { said ->
                        loop.post {
                            if (mine != turn || !ready) return@post
                            if (goal == null) goal = said?.goal?.ifBlank { null }
                            ask(
                                when (said?.done) {
                                    null -> null
                                    true -> "（手机核对）用户要的事看来已经做成了。屏幕上：${said.seen}。没有别的要做，就用一句话告诉用户结果，不再调用 act"
                                    false -> "（手机核对）还没有做完。屏幕上：${said.seen}。还差：${said.left}。以现在的画面为准，接着做"
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    /** Asks the judge about the screen as [listed] and as it looks now. On the `hands` thread; the answer takes a second. */
    private fun inquire(mine: Int, said: String?): CompletableFuture<Judge.Verdict?> {
        if (mine != turn || refused) return CompletableFuture.completedFuture(null)
        val picture = if (feed?.hidden == true) null else Hands.capture(Display.DEFAULT_DISPLAY, PICTURE)
        val (app, controls, done) = Triple(front(), listed, did.toList())
        return CompletableFuture.supplyAsync({
            // The recognised words of a spoken request come in their own time.
            val until = SystemClock.uptimeMillis() + 2000
            while (heard.value == null && mine == turn && SystemClock.uptimeMillis() < until) SystemClock.sleep(50)
            val request = heard.value.orEmpty()
            val key = LiveKey.read(context)
            if (request.isEmpty() || key == null || mine != turn) return@supplyAsync null
            val talk = lines.value.filter { it.startsWith("你：") || it.startsWith("Freehands：") }
            val before = talk.take(talk.indexOfLast { it.startsWith("你：") }.coerceAtLeast(0)).takeLast(6).map { it.replaceFirst("你：", "用户：").replaceFirst("Freehands：", "助手：") }
            val from = SystemClock.uptimeMillis()
            Judge.decide(key, Judge.Case(before, request, if (said == null) goal else null, done, said, app, controls, picture)) { price -> spent.update { it + price } }
                .also { Log.i(TAG, "judge step=${done.size} said=${said != null} done=${it?.done} ${SystemClock.uptimeMillis() - from} ms") }
        }, judges)
    }

    /**
     * The model wants to stop: it is done, or could not go on, or only told
     * what comes next, or takes a pressed button for a thing done. Whichever
     * it is, what it says is held against the screen before the user reads it.
     */
    private fun check() {
        val mine = turn
        val said = answer
        hands.execute {
            controls()
            inquire(mine, said).thenAccept { opinion ->
                loop.post {
                    if (mine != turn || !ready) return@post
                    when {
                        opinion == null -> { if (steps > 0) answer += "（没有核对）"; conclude() }
                        opinion.done -> conclude()
                        // Two that do not agree: the user can see for himself, and is told so. Pushed on, the model might do it twice.
                        ++insisted > 1 || ++rejected > MAX_REJECTED -> {
                            answer += "（不过屏幕上看，${opinion.left.ifEmpty { opinion.seen }}。请你看一眼）"
                            conclude()
                        }
                        else -> {
                            answer = ""
                            look { ask("（手机核对）还不能停。屏幕上：${opinion.seen}。还差：${opinion.left}。你说过已经做到了的不算数，以现在的画面为准，直接调用 act 接着做；确实做不了，就如实说差在哪里。\n最新的控件：\n$listed") }
                        }
                    }
                }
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
        var effect = ""
        if (call.optString("name") == "act") {
            val text = runCatching { JSONObject(call.getString("arguments")).getString("lines") }.getOrDefault("")
            var touched = false
            for (line in text.lines().map { plain(it.trim()) }.filter { it.isNotEmpty() }.take(MAX_LINES)) {
                if (mine != turn) return "用户打断了，后面的没有执行"
                // "tap #9" says nothing to the user, nor to the judge.
                val name = NUMBER.find(line)?.let { Hands.label(it.groupValues[1].toInt(), Display.DEFAULT_DISPLAY) }?.let { "（${it.take(20)}）" }.orEmpty()
                announced = false
                val outcome = line(line, mine)
                val told = "${if (outcome.first) "✓" else "✗"} $line$name${outcome.second.let { if (it.isEmpty() || outcome.first) "" else "：$it" }}"
                note(told)
                // Only of a touch is it unknown whether anything came of it.
                did += if (outcome.first && announced) "$told（已经做过，不能再做一次）" else if (outcome.first && !TOUCHES.containsMatchIn(line)) "$told（手机已确认）" else told
                results.put(JSONObject().put("line", line).put("ok", outcome.first).put("detail", outcome.second.take(6000)))
                touched = touched || TOUCHES.containsMatchIn(line)
                if (!outcome.first) { touched = false; break }
            }
            if (results.length() == 0) return "没有可执行的命令"
            if (touched) effect = effect(mine)
        }
        val before = shown
        val controls = controls()
        if (results.length() > 0) did[did.size - 1] += " → ${Nodes.change(before, shown)}"
        return JSONObject().put("results", results).apply { if (effect.isNotEmpty()) put("effect", effect) }
            .put("app", front()).put("controls", controls).toString()
    }

    /** "Pressed" only says that a finger came down. Told nothing more, the model pressed a dead spot for minutes and called it done. */
    private fun effect(mine: Int): String {
        if (Hands.reacted(Display.DEFAULT_DISPLAY) { mine == turn }) {
            dead = 0
            looked = null
            return ""
        }
        // A map or a game changes only its picture. So from the second such step on, the pictures are compared.
        val now = Hands.capture(Display.DEFAULT_DISPLAY, 128)
        dead = if (looked.let { it != null && now != null && alike(it, now) }) dead + 1 else 1
        looked = now
        return if (dead == 1) "控件和操作之前完全一样。如果画面也没有变，就是没有起作用：换一个控件或坐标，不要重复同一条"
        else "连续 $dead 次操作，屏幕都没有变化，都没有起作用。不要说已经做到了，换别的办法"
    }

    private fun alike(a: Bitmap, b: Bitmap): Boolean {
        if (a.width != b.width || a.height != b.height) return false
        var far = 0
        for (y in 0 until a.height) for (x in 0 until a.width) {
            val (p, q) = a.getPixel(x, y) to b.getPixel(x, y)
            if (abs(Color.red(p) - Color.red(q)) + abs(Color.green(p) - Color.green(q)) + abs(Color.blue(p) - Color.blue(q)) > 40) far++
        }
        return far * 200 < a.width * a.height
    }

    private fun line(line: String, mine: Int): Pair<Boolean, String> {
        // Freehands' own screen holds the key and the switches; it is not the model's to work.
        if (front() == context.packageName && !Web.inFront(Display.DEFAULT_DISPLAY) && TOUCHES.containsMatchIn(line)) {
            return false to "现在是 Freehands 自己的界面，不能操作它。先用 open 打开要用的应用"
        }
        val size = Hands.size(Display.DEFAULT_DISPLAY) ?: return false to "读不到屏幕大小"
        val real = Relative.toPixels(line, size[0], size[1]) ?: return false to "坐标是 0～1000 的相对位置，不能超过 1000"
        var outcome = Hands.run(real)
        outcome.ask?.let { why ->
            note("${Notice.SECONDS} 秒后继续，可以取消：$why")
            val go = Notice.passes(why, line)
            if (mine != turn) return false to "用户打断了"
            if (!go) { refused = true; return false to "用户取消了，所以没有执行，什么都没有发生。不要重试，如实告诉用户没有做" }
            announced = true
            outcome = Hands.run(real, confirmed = true)
        }
        return outcome.ok to listOfNotNull(outcome.detail.ifEmpty { null }, outcome.data).joinToString("\n")
    }

    /** Now and then the model writes every quote as \\". */
    private fun plain(line: String) = if (Regex("(?<!\\\\)\"").containsMatchIn(line)) line else line.replace("\\\"", "\"")

    private fun front() = HandsService.service.value?.front(Display.DEFAULT_DISPLAY).orEmpty()

    private fun controls(): String {
        shown = Hands.elements(Display.DEFAULT_DISPLAY).orEmpty()
        listed = Hands.size(Display.DEFAULT_DISPLAY)?.let { Nodes.describe(shown, it[0], it[1]) }.orEmpty()
        return listed
    }

    companion object {
        private const val TAG = "FreehandsLive"

        /** Of all sessions: one that ends in the middle of a step may still hand it a question. */
        private val judges = Executors.newCachedThreadPool()
        private const val MAX_TRIES = 5
        private const val MAX_STEPS = 40
        private const val MAX_LINES = 8
        private const val MAX_REJECTED = 4
        private const val MAX_DEAD = 3
        private val NUMBER = Regex("^\\w+\\s+#(\\d+)")

        /** Long edge of the picture the judge gets. */
        private const val PICTURE = 768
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
        fun start(context: Context, speak: Boolean = false) {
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
            Notice.dismiss()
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
