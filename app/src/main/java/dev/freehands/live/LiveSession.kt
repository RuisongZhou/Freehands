package dev.freehands.live

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Display
import dev.freehands.access.HandsService
import dev.freehands.access.Node
import dev.freehands.access.Nodes
import dev.freehands.action.Relative
import dev.freehands.control.Direct
import dev.freehands.control.Functions
import dev.freehands.control.Hands
import dev.freehands.control.Tier
import dev.freehands.safety.SafetyRules
import dev.freehands.shell.ShellLink
import dev.freehands.web.Web
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

enum class LiveState(val title: String) { OFF("未开启"), CONNECTING("正在连接"), LISTENING("在听"), WORKING("正在处理") }

/**
 * One long connection that hears the user, and a [Driver] that works the phone
 * for him. Everything it does goes through [Hands] as command lines, so its
 * rules, its notices to the user and its Stop hold here too.
 *
 * All fields belong to the `loop` thread. Each request is a [Job] on a thread of its own.
 */
class LiveSession private constructor(private val context: Context, private val speak: Boolean) {
    private val loop = Handler(HandlerThread("freehands-live").apply { start() }.looper)
    private val ear = Ear({ loop.post(::userStarts) }, { loop.post(::userEnds) })
    private var peer: Peer? = null
    private var ready = false
    private var tries = 0

    /** Goes up when the user cuts in. Whatever belongs to an older turn is dropped. */
    @Volatile private var turn = 0
    private var speaking: String? = null  // the answer being read out
    private var spoken: String? = null  // what was said and is being written down: the number the service gave it, empty until it has one

    /** The last of the talk. */
    private val talk = ArrayDeque<String>()
    private var heavy = 0
    private var worn = false
    private var clearedAt = SystemClock.uptimeMillis()
    private var renewing = false
    private var busy = false  // a job is at work
    private var waiting: String? = null  // typed while there was no connection
    private var usedAt = SystemClock.uptimeMillis()
    @Volatile private var over = false
    @Volatile private var holding = false
    private var talking = false
    private var voiced = false  // the present turn was spoken, not typed

    // ------------------------------------------------------------ connection

    private fun open() {
        if (over) return
        if (!busy) state.value = LiveState.CONNECTING
        val key = LiveKey.read(context) ?: return end("还没有填写 API Key")
        if (ShellLink.service.value == null && HandsService.service.value == null) return end("不能操作手机：请先开启基础权限")
        // RETIRED-VIDEO if (ShellLink.service.value == null && !Recording.on) return end("看不到屏幕：没有增强权限，也没有允许录屏")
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
        // Work goes on without it. A sentence that was on its way is lost.
        if (!busy) cutIn()
        talking = false
        hearing.value = false
        closePeer()
        if (++tries > MAX_TRIES) return end("$why，重连 $MAX_TRIES 次都没有成功")
        note("$why，正在重连")
        if (!busy) state.value = LiveState.CONNECTING
        loop.postDelayed(::open, 500L shl tries)
    }

    private fun closePeer() {
        ready = false
        speaking = null
        spoken = null
        peer?.close()
        peer = null
    }

    private fun end(why: String) {
        if (over) return
        over = true
        turn++
        ear.reset()
        closePeer()
        // RETIRED-VIDEO if (Recording.on) { Recording.end(); Hands.stayAwake(5_000) }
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
        state.value = LiveState.LISTENING
        workers.execute(Driver::warm)
    }

    private fun userEnds() {
        if (!talking) return
        talking = false
        hearing.value = false
        if (!ready || holding) return
        voiced = true
        heard.value = null
        state.value = LiveState.WORKING
        spoken = ""
        peer?.send(Qwen.commit())
        val mine = turn
        loop.postDelayed({ if (mine == turn && spoken != null) unheard() }, HEAR_MS)
    }

    /** The words are there. Work starts with them, so what is done is what the user reads on the bar. */
    private fun written(text: String) {
        spoken = null
        heard.value = text
        note("你：$text")
        begin(text)
    }

    private fun unheard() {
        spoken = null
        heard.value = ""  // it was only noise
        rest()
    }

    private fun typed(text: String, misheard: Boolean = false) {
        note("你：$text")
        heard.value = text
        cutIn()
        if (misheard && talk.lastOrNull()?.startsWith("用户：") == true) talk.removeLast()  // he never said it
        voiced = false
        if (!ready) waiting = text else begin(text)
    }

    /** The user is correcting the last sentence: nothing of it goes on, and nothing is heard meanwhile. */
    private fun held() {
        talking = false
        hearing.value = false
        cutIn()
        if (ready) rest()
        workers.execute(Driver::warm)
    }

    private fun released(text: String?) {
        holding = false
        ear.reset()
        peer?.muted = !microphone.value
        usedAt = SystemClock.uptimeMillis()
        if (text != null) typed(text, misheard = voiced && text != heard.value)
    }

    private fun begin(text: String) {
        usedAt = SystemClock.uptimeMillis()
        state.value = LiveState.WORKING
        busy = true
        workers.execute(Job(turn, text, talk.toList()))
        remember("用户：$text")
    }

    private fun remember(line: String) {
        talk += line
        while (talk.size > 6) talk.removeFirst()
    }

    /** The user speaks, types or stops: what was going on is void, the connection stays. */
    private fun cutIn() {
        turn++
        busy = false
        Hands.interrupt()
        Notice.dismiss()
        spoken = null
        if (speaking != null) peer?.send(Qwen.cancel())
    }

    private fun on(event: JSONObject) {
        if (over) return
        when (event.optString("type")) {
            "session.created" -> peer?.send(Qwen.session(speak))
            "session.updated" -> if (!ready) {
                ready = true
                tries = 0
                if (!busy) state.value = LiveState.LISTENING
                heavy = 0
                worn = false
                if (!renewing) note("已连接")
                renewing = false
                // RETIRED-VIDEO lingerAwake()
                idle()
                workers.execute(Driver::warm)
                workers.execute { Hands.functions() }
                waiting?.let { text -> waiting = null; begin(text) }
            }
            "input_audio_buffer.committed" -> if (spoken == "") spoken = event.optString("item_id")
            // Of an earlier sentence, it comes too late: something newer was said or typed.
            "conversation.item.input_audio_transcription.completed" -> if (spoken != null && spoken == event.optString("item_id"))
                event.optString("transcript").trim().let { if (it.isEmpty()) unheard() else written(it) }
            "conversation.item.input_audio_transcription.failed" -> if (spoken != null && spoken == event.optString("item_id")) unheard()
            "response.created" -> speaking = event.getJSONObject("response").getString("id")
            "response.done" -> {
                speaking = null
                event.getJSONObject("response").optJSONObject("usage")?.let {
                    val price = Qwen.cost(it)
                    spent.update { sum -> sum + price }
                    heavy = it.optInt("input_tokens")
                }
            }
            "error" -> {
                val problem = event.optJSONObject("error")?.optString("message").orEmpty()
                // After some eight turns the service starts to drop sound while it answers. Seen, not explained.
                if ("queue overflow" !in problem) Log.w(TAG, "service: ${problem.take(300)}")
                else if (!worn) { worn = true; Log.w(TAG, "service: ${problem.take(80)}; a new connection comes next") }
            }
        }
    }

    /** The turn is over, and this is the last word on it. */
    private fun conclude(mine: Int, answer: String) {
        if (mine != turn || over) return
        note("Freehands：$answer")
        remember("助手：$answer")
        if (speak && ready) {
            peer?.send(Qwen.text(answer))
            peer?.send(Qwen.respond())
        }
        rest()
    }

    private fun rest() {
        usedAt = SystemClock.uptimeMillis()
        busy = false
        state.value = if (ready) LiveState.LISTENING else LiveState.CONNECTING
        // RETIRED-VIDEO lingerAwake()
        val mine = turn
        if (worn || heavy > HEAVY) loop.postDelayed({ if (mine == turn && ready) renew() }, 1500)
    }

    /* RETIRED-VIDEO
    /** A lock ends the system's recording, and with it the session. So the screen waits a while for the next sentence. */
    private fun lingerAwake() {
        if (Recording.on) Hands.stayAwake(LINGER_MS)
    }
    */

    /** A new connection in a quiet moment. */
    private fun renew() {
        closePeer()
        renewing = true
        open()
    }

    /** Between turns the silence sent so far is thrown away, so it is never paid for. */
    private fun idle() {
        if (over || !ready) return
        if (state.value == LiveState.LISTENING && !talking) {
            if (SystemClock.uptimeMillis() - usedAt > IDLE_END_MS) return end("10 分钟没有使用，已断开")
            if (SystemClock.uptimeMillis() - clearedAt > CLEAR_MS) {
                clearedAt = SystemClock.uptimeMillis()
                peer?.send(Qwen.clear())
            }
        }
        val now = peer
        loop.postDelayed({ if (now === peer) idle() }, 8000)
    }

    // ------------------------------------------------------------------- work

    private class Been(val screen: List<Node>, val sight: Bitmap?, val what: String)

    /**
     * One request, from the first look to the last word. A step is: read the
     * screen, ask what to do, do it. Void as soon as `turn` moves on; then it
     * runs out without touching anything more.
     *
     * The question goes out before the screen is quite at rest, for the answer
     * takes most of a second. Meanwhile the screen is watched: when the page
     * gives way to another, the question is dropped and asked anew.
     */
    private inner class Job(private val mine: Int, private val request: String, private val before: List<String>) : Runnable {
        private val alive get() = mine == turn && !over
        private val did = ArrayList<String>()  // what was done, how it went and what it changed
        private val notes = ArrayList<String>()
        private var read = ""  // what the last step brought to read, such as a web page
        private var shown: List<Node> = emptyList()
        /** What was seen on every page, wherever it was scrolled to. Without it the model went into the same page again and again. */
        private val pages = LinkedHashMap<String, LinkedHashSet<String>>()
        private var page = ""
        private var arrived = true  // the last step led to another page
        private var last: Pair<String, List<Node>>? = null  // the last line done, and the screen before it
        private var seeing = false  // it asked for the picture: from then on it gets one each time
        private var refused = false
        private var announced: String? = null  // the last line cannot be taken back, and why

        /** All of those, each with the screen it was pressed on. Whoever sees nothing come of it wants to press again: that is not left to the model. On another page the same word is another button: "delete", and then "delete" in the question that follows. */
        private val once = HashMap<String, List<Node>>()
        private var twice: String? = null

        /** Where it has been, and what it touched there. Without this it opened and closed a drop-down until it was stopped. */
        private val trail = ArrayDeque<Been>()
        private var circling = false
        private var lost = false
        private var rescues = 0
        private val fails = HashMap<String, Int>()

        /** Long numbers seen on the screens of this turn, and those the model was asked about. */
        private val digits = LinkedHashSet<String>()
        private val doubted = HashSet<String>()

        /** Pages read from top to bottom, and what has been pressed on each: what one looks for may be behind the rest. */
        private val finished = HashSet<String>()
        private val opened = HashMap<String, MutableSet<String>>()
        private val doors = HashMap<String, LinkedHashSet<String>>()
        private val returns = HashMap<String, Int>()

        /** How something like it was done before, and what stood in fields this time: that is not kept with it. */
        private val way = CompletableFuture<List<Ways.Way>>()
        private val fields = HashSet<String>()
        private val typed = HashSet<String>()

        /** Steps in a row that changed nothing on the screen, and how it looked after the last of them. */
        private var dead = 0
        private var looked: Bitmap? = null
        private var actedAt = 0L

        /** The picture that went with the last question; null when it went by the list alone. */
        private var sight: Bitmap? = null
        private var looks = 0  // in a row, and nothing new to see
        private var redrawn = false  // no control changed after the last step, but the picture did

        /** In this app the list was enough although this much of the screen is not in it: a map, say. */
        private var enoughIn = ""
        private var enough = 0
        private var fits: Pair<String, Int>? = null  // if the step now chosen by the list succeeds
        private val key by lazy { LiveKey.read(context) }

        /** Functions of apps that may do it: asked beside the first step, so that a request without any does not wait for them. */
        private val offer = CompletableFuture<List<Functions.Function>>()
        private val failed = HashMap<Functions.Function, Int>()
        private val calls = HashMap<String, Int>()

        private fun offers() = offer.getNow(emptyList()).filter { (failed[it] ?: 0) < MAX_FAILED }

        private fun recall(): List<Ways.Way> {
            val done = Ways.load(Ways.home(context)).reversed().ifEmpty { return emptyList() }
            val from = SystemClock.uptimeMillis()
            val some = key?.let { Driver.recall(it, done.map(Ways.Way::title), request, ::pay) }.orEmpty().mapNotNull { done.getOrNull(it - 1) }
            Log.i(TAG, "done before: ${some.size} of ${done.size} in ${SystemClock.uptimeMillis() - from} ms")
            return some
        }

        private fun known() = way.getNow(emptyList())

        /** After the last word, so that nobody waits for it. */
        private fun learn(since: Int) {
            val choices = offers().flatMap { it.parameters }.flatMap { p -> CHOICES.findAll(p).flatMap { it.groupValues[1].split('/') } }.toSet()
            val way = Ways.clean(request, did, fields.flatMap { listOf(it, it.take(20)) }, choices) ?: return
            val kept = key?.let { Driver.tidy(it, way, ::pay) }?.let { Ways.settle(way, it) }
            Log.i(TAG, "way of ${way.steps.size} steps ${if (kept == null) "not kept" else "kept"}")
            Ways.keep(Ways.home(context), kept ?: return, since)
        }

        private fun pick(): List<Functions.Function> {
            val from = SystemClock.uptimeMillis()
            val all = Hands.functions().ifEmpty { return emptyList() }
            val some = key?.let { Driver.pick(it, Functions.catalogue(all), before, request, ::pay) }.orEmpty().mapNotNull { all.getOrNull(it - 1) }
            Log.i(TAG, "functions ${some.joinToString { it.name }.ifEmpty { "none" }} in ${SystemClock.uptimeMillis() - from} ms")
            return some
        }

        override fun run() {
            workers.execute { way.complete(runCatching(::recall).getOrDefault(emptyList())) }
            workers.execute { offer.complete(runCatching(::pick).getOrDefault(emptyList())) }
            val problem = runCatching { work() }.exceptionOrNull() ?: return
            Log.w(TAG, "job", problem)
            stop("出错了：${problem.message ?: problem.javaClass.simpleName}")
        }

        private fun work() {
            repeat(MAX_STEPS) { step ->
                val from = SystemClock.uptimeMillis()
                val next = next() ?: return if (alive) stop("模型没有回应，请再说一次") else Unit
                if (!alive) return
                if (next.answer != null) return finish(next.answer)
                val asked = SystemClock.uptimeMillis()
                carryOut(next.lines)
                Log.i(TAG, "step=${step + 1} think=${asked - from} hands=${SystemClock.uptimeMillis() - asked} ms")
                // The last word. Asked for more, the model would find that it is not done yet, and do it.
                if (refused) return finish("你按了取消，这一步没有做")
                twice?.let { return finish("“${it.substringAfter("：")}”已经做过一次，没有看出新的结果。为免重复，没有再做，请你看一眼") }
                if (circling) return astray("来回试了几次，又回到了同一页，先停下。可以换个说法，或者自己点一下再让我继续")
                if (looks >= MAX_LOOKS) return astray("画面一直没有变化，先停下。可以换个说法，或者自己点一下再让我继续")
                if (dead >= MAX_DEAD) return astray("连续 $dead 次操作，屏幕都没有变化，先停下。可以换个说法，或者自己点一下再让我继续")
            }
            stop("已经做了 $MAX_STEPS 步还没有完成，先停下")
        }

        private fun finish(answer: String) {
            val since = Ways.cleared
            if (!refused && twice == null && !GIVES_UP.containsMatchIn(answer)) workers.execute { runCatching { learn(since) }.onFailure { Log.w(TAG, "way", it) } }
            loop.post { conclude(mine, answer) }
        }
        private fun stop(why: String) { loop.post { if (mine == turn && !over) { note(why); rest() } } }

        /** It went astray. What it had to go by was then of no help. */
        private fun astray(why: String) {
            if (alive) Ways.drop(Ways.home(context), known())
            stop(why)
        }

        /** What to do now, about the screen as it is now. Null when nobody answers or the turn is over. */
        private fun next(): Driver.Next? {
            var unanswered = 0
            var moved = 0
            while (alive) {
                val offers = offers()
                // First thing of all: what an app does by itself need not be done on the screen.
                val knew = known()
                val offered = { did.isEmpty() && (offers.isEmpty() && offers().isNotEmpty() || knew.isEmpty() && known().isNotEmpty()) }
                val controls = controls()
                val app = front()
                // A function needs no picture of what happens to be on the screen.
                val direct = offers.any { it.packageName != Direct.SYSTEM } && failed.isEmpty() && did.all(CALLED::containsMatchIn)
                val poor = names() < POOR && !direct
                // A tap that changed no control may have changed the picture, and the reason why may be there.
                val wanted = seeing || dead > 0 || poor
                val gap = if (wanted || direct) null else gap()?.takeIf { app != enoughIn || it.percent > enough + 10 }
                var picture = if (wanted || gap != null) picture() else null
                val dark = picture != null && Sight.black(picture)
                val blank = gap != null && picture != null && !dark && !Sight.busy(picture, gap)
                if (blank && Hands.tier != Tier.ENHANCED) { enoughIn = app; enough = gap!!.percent }  // without the helper a picture takes long
                if (dark || blank) picture = null
                sight = picture?.let(Sight::small)
                val unseen = picture == null && (wanted || dark)
                val case = Driver.Case(
                    before, request, did.mapIndexed { i, line -> if (i >= did.size - 3) line else brief(line) }, notes.toList(), read, been(exact = false).groupingBy { it }.eachCount().map { (what, times) -> "$what，$times 次" },
                    app, controls, picture, partial = picture != null && (poor || gap != null), unseen = unseen,
                    functions = Functions.describe(offers), time = LocalDateTime.now().format(TIME),
                    more = more(), pages = elsewhere(), doors = if (page in finished) closed(page) else "", below = arrived && more().isEmpty() && HandsService.service.value?.goesOn(Display.DEFAULT_DISPLAY) == true, hard = hard(), way = Ways.tell(known().filter { way -> did.count { it.startsWith("✓") } < way.steps.size }),
                )
                val from = SystemClock.uptimeMillis()
                val question = ask(case)
                val now = watch(question, moved < MAX_MOVED, offered)
                if (did.isEmpty() && !(offer.isDone && way.isDone)) runCatching { CompletableFuture.allOf(offer, way).get(PICK_MS, TimeUnit.MILLISECONDS) }
                if (!alive) return null
                if (offered()) { Log.i(TAG, "an app may do it, asking again"); continue }
                if (now == null) { moved++; Log.i(TAG, "ask dropped after ${SystemClock.uptimeMillis() - from} ms, the page went on"); continue }
                val next = question.get()
                Log.i(TAG, "ask ${SystemClock.uptimeMillis() - from} ms${if (picture != null) " with a picture" else ""}")
                if (next == null || next.answer == null && next.lines.isEmpty()) { if (++unanswered >= 2) return null else continue }
                if (next.lines.firstOrNull() == LOOK && picture == null && !unseen) { seeing = true; continue }
                // To act, the same page will do: a tap looks for its target itself. The last word has to be about what is there.
                if (next.answer != null && moved < MAX_MOVED && !Nodes.same(shown, now)) { moved++; Log.i(TAG, "the screen went on, asking again"); continue }
                if (next.answer != null && moved == 0 && picture != null && small()?.let { now -> sight?.let { Sight.alike(it, now) } } == false) { moved++; Log.i(TAG, "the picture went on, asking again"); continue }
                // Not before it has looked at the picture: the list says nothing of what is in one.
                if (next.answer != null && picture == null && !unseen && last?.first?.let(CALLED::containsMatchIn) != true && GIVES_UP.containsMatchIn(next.answer)) { seeing = true; continue }
                fits = if (gap != null && picture != null && next.lines.isNotEmpty() && next.lines.none(PLACE::containsMatchIn)) app to gap.percent else null
                if (next.note.isNotEmpty() && next.note !in notes) notes += next.note
                return next
            }
            return null
        }

        /** Now and then an answer takes five seconds or eight. Then the same is asked once more, and the first to come counts. */
        private fun ask(case: Driver.Case): CompletableFuture<Driver.Next?> {
            val answer = CompletableFuture<Driver.Next?>()
            val out = AtomicInteger()
            fun send() {
                out.incrementAndGet()
                workers.execute {
                    val next = key?.let { key -> Driver.next(key, case, ::pay) }
                    if (out.decrementAndGet() == 0 || next != null) answer.complete(next)
                }
            }
            send()
            if (!case.hard) loop.postDelayed({ if (alive && !answer.isDone) { Log.i(TAG, "late, asking twice"); send() } }, LATE_MS)
            return answer
        }

        private fun pay(price: Double) = spent.update { it + price }

        /** Reads the screen until the answer is there, and returns it as last seen; null as soon as it is another page. */
        private fun watch(question: CompletableFuture<*>, strict: Boolean, stale: () -> Boolean): List<Node>? {
            var now = shown
            while (alive) {
                val over = question.isDone
                now = Hands.nodes(Display.DEFAULT_DISPLAY)?.let(Nodes::listed) ?: now
                if (stale() || strict && Nodes.turned(shown, now)) return null
                if (over || question.isDone) return now
                Thread.sleep(20)
            }
            return now
        }

        private fun words(all: List<Node>) = all.filter { it.label.isNotEmpty() && !it.editable && !it.password }.distinctBy { if (it.box >= 0) "${it.window} ${it.box}" else "- ${it.at}" }.map { it.label.replace('\n', ' ').take(20) }

        private fun more() = (pages[page].orEmpty() - words(shown).toSet()).take(MAX_MORE).joinToString("、")

        private fun closed(page: String) = (doors[page].orEmpty() - opened[page].orEmpty()).take(MAX_MORE).joinToString("、")

        private fun elsewhere() = pages.entries.filter { it.key != page && it.value.size > 2 }.toList().takeLast(4)
            .joinToString("\n") { (name, all) ->
                "〈${name.substringAfter('|').take(20)}〉" + if (name in finished) "已经从头读完，没有直接的答案。还没有点进去看过的：${closed(name)}" else all.take(MAX_MORE).joinToString("、")
            }

        /** Going round in circles: the better model is asked, twice at most. Letting this one think first took six seconds a time and changed nothing. */
        private fun hard() = (lost && rescues < MAX_RESCUES).also { if (it) { lost = false; rescues++ } }

        private fun names() = shown.count { it.label.isNotEmpty() }

        private fun picture() = Hands.capture(Display.DEFAULT_DISPLAY, PICTURE)
        private fun small() = picture()?.let(Sight::small)

        private fun gap() = Hands.size(Display.DEFAULT_DISPLAY)?.let { Nodes.gap(shown, it[0], it[1], HandsService.service.value?.keyboardTop(Display.DEFAULT_DISPLAY) ?: it[1]) }

        private fun been(exact: Boolean) = trail.filter { then ->
            Nodes.same(then.screen, shown, exact) && sight.let { it == null || then.sight == null || Sight.alike(then.sight, it) }
        }.map { it.what }

        private fun carryOut(lines: List<String>) {
            read = ""
            redrawn = false
            val touching = lines.filter { TOUCHES.containsMatchIn(it) }.map(::named)
            if (touching.isNotEmpty() && dead == 0) {
                val now = touching.joinToString("，")
                if (been(exact = true).count { it == now } >= MAX_ROUNDS) {
                    if (rescues >= MAX_RESCUES) circling = true
                    else { lost = true; did += "✗ $now：在这一页上已经做过 $MAX_ROUNDS 次，又回到了原处，没有再做"; last = null }
                    return
                }
                trail += Been(shown, sight, now)
                if (trail.size > MAX_TRAIL) trail.removeFirst()
            }
            var touched = false
            var settle = false
            for ((at, line) in lines.map { asCall(plain(it)) }.take(MAX_LINES).withIndex()) {
                if (!alive) return
                if (line == LOOK) {
                    seeing = true
                    // It has the picture already. Told only to wait, it asked for the same one thirty times.
                    sight?.let { before ->
                        Thread.sleep(LOOK_MS)
                        redrawn = redrawn(before)
                        looks = if (redrawn) 0 else looks + 1
                        did += "✓ look"
                        last = did.last() to shown
                    }
                    return
                }
                looks = 0
                val name = named(line)
                announced = null
                val outcome = line(line)
                if (!alive) return
                val (why, more) = outcome.second.substringBefore('\n') to outcome.second.substringAfter('\n', "")
                val told = "${if (outcome.first) "✓" else "✗"} $name${if (why.isEmpty() || outcome.first) "" else "：$why"}"
                if (!outcome.first) read = more.take(6000)
                note(told)
                val touch = TOUCHES.containsMatchIn(line)
                if (WHOLE.containsMatchIn(outcome.second)) finished += page
                if (outcome.first && at == 0) (BY_NAME.find(line)?.groupValues?.get(1) ?: NUMBER.find(name)?.let { name.substringAfter('（').removeSuffix("）") })?.let { opened.getOrPut(page) { HashSet() } += it.take(20) }
                // Only of a touch is it unknown whether anything came of it.
                did += if (outcome.first && CALL.matches(line)) "$told，返回：${outcome.second.take(200)}${if (announced != null) "（已经做过，不能再做一次）" else ""}"
                else if (outcome.first && announced?.startsWith(SafetyRules.PAY) == true) "$told（已经做过，不能再做一次）" else if (outcome.first && !touch) "$told（手机已确认）" else told
                last = did.last() to shown
                if (outcome.first) typed += if (CALL.matches(line)) QUOTED.findAll(line).map { it.groupValues[1] } else listOfNotNull(TEXT.find(line)?.groupValues?.get(1)).asSequence()
                if (outcome.first && !touch) read = (if (CALL.matches(line) && read.isNotEmpty()) "$read\n${outcome.second}" else outcome.second).take(6000)
                touched = touched || touch
                settle = settle || touch || KEYS.containsMatchIn(line)
                if (!outcome.first) {
                    when (fails.merge(name, 1, Int::plus)) {
                        1 -> Unit
                        2 -> { did[did.lastIndex] += "（同样的已经失败 2 次，这条路走不通）"; lost = true }
                        else -> circling = true
                    }
                    // Its name is not in the list: it may have read it in the picture, or guessed it.
                    if (at == 0 && more.isEmpty() && BY_NAME.containsMatchIn(line)) seeing = true
                    return
                }
            }
            fits?.let { (app, percent) -> enoughIn = app; enough = percent }
            if (touched) effect() else if (settle) Hands.reacted(Display.DEFAULT_DISPLAY) { alive }
            actedAt = SystemClock.uptimeMillis()
        }

        /** "tap #9" says nothing to the user, nor to the model a step later. */
        private fun named(line: String) = line + NUMBER.find(line)?.groupValues?.get(1)?.toIntOrNull()?.let { Hands.label(it, Display.DEFAULT_DISPLAY) }?.let { "（${it.take(20)}）" }.orEmpty()

        /** "Pressed" only says that a finger came down. Told nothing more, a model pressed a dead spot for minutes and called it done. */
        private fun effect() {
            val before = sight
            var due = SystemClock.uptimeMillis() + if (Hands.tier == Tier.ENHANCED) 0 else SLOW_MS
            fun seen(): Boolean {
                if (before == null || SystemClock.uptimeMillis() < due) return false
                redrawn = redrawn(before)
                due = SystemClock.uptimeMillis() + if (Hands.tier == Tier.ENHANCED) 0 else SLOW_MS
                return redrawn
            }
            if (Hands.reacted(Display.DEFAULT_DISPLAY, ::seen) { alive }) {
                dead = 0
                looked = null
                return
            }
            if (before != null) { dead++; return }
            // It went by the list, and that is the same. From the second such step on, the pictures are compared as well.
            val now = small()
            dead = if (looked.let { it != null && now != null && Sight.alike(it, now, now.width * now.height / 200) }) dead + 1 else 1
            looked = now
        }

        /** Whether the picture is another one, once it is at rest: the shimmer under a finger passes. */
        private fun redrawn(before: Bitmap): Boolean {
            var now = small() ?: return false
            if (Sight.alike(before, now)) return false
            val until = SystemClock.uptimeMillis() + SETTLE_MS
            while (alive && SystemClock.uptimeMillis() < until) {
                Thread.sleep(80)
                val next = small() ?: return true
                if (Sight.alike(now, next)) return !Sight.alike(before, next)
                now = next
            }
            return true
        }

        /** Now and then the word "call" is left out. */
        private fun asCall(line: String) = if (offers().any { line.substringBefore(' ') == it.name }) "call $line" else line

        /** Asked to switch off "notification dots" it switched off Freehands' own notifications, and with them itself. Unless the user speaks of it, its row in the system settings is left alone. */
        private fun own(line: String, size: IntArray): Boolean {
            val me = context.applicationInfo.loadLabel(context.packageManager).toString()
            if (!TOUCHES.containsMatchIn(line) || !SETTINGS.containsMatchIn(front()) || request.contains(me, true)) return false
            if (BY_NAME.find(line)?.groupValues?.get(1) == me) return true
            val y = NUMBER.find(line)?.groupValues?.get(1)?.toIntOrNull()?.let { shown.getOrNull(it - 1)?.centerY }
                ?: PLACE.find(line)?.groupValues?.get(1)?.let { Relative.toPixels(it, size[0], size[1]) }?.let { NUMBERS.findAll(it).elementAtOrNull(1)?.value?.toIntOrNull() } ?: return false
            return shown.any { it.label == me && it.clickable && y in it.top - (it.bottom - it.top)..it.bottom + (it.bottom - it.top) }
        }

        /** A function of an app. Two failures and it is no longer offered: then it is up to the screen. */
        private fun call(name: String, parameters: String, line: String): Pair<Boolean, String> {
            val function = offers().firstOrNull { it.name == name } ?: return false to "没有这个功能，请操作屏幕"
            if (calls.merge(line, 1, Int::plus)!! > MAX_ROUNDS) { failed[function] = MAX_FAILED; return false to "同样的调用已经做过，不再重复" }
            return perform("call \"${function.packageName}/${function.id}\" ${parameters.ifEmpty { "{}" }}", line).also { if (!it.first) failed.merge(function, 1, Int::plus) }
        }

        /**
         * A long number is copied, never made up: it has to stand in what the user said or on a screen seen
         * this time. The model once left a zero out of a phone number, and the text would have gone to a stranger.
         * Told so, it may insist: it may have worked the number out.
         */
        private fun miscopied(line: String): String? {
            if (!COPIES.containsMatchIn(line)) return null
            val seen = numbers(request) + before.flatMap(::numbers) + digits
            val odd = numbers(line.replace(ELEMENT, "")).firstOrNull { n -> seen.none { it.removePrefix("86") == n.removePrefix("86") } } ?: return null
            if (!doubted.add(odd)) return null
            val near = seen.filter { abs(it.length - odd.length) <= 2 }.minByOrNull { apart(it, odd) }?.takeIf { apart(it, odd) <= 3 }
            return "号码 $odd 在用户的话里和屏幕上都没有出现过" + (near?.let { "，是不是抄错了：$it" } ?: "，请照原样抄")
        }

        private fun line(line: String): Pair<Boolean, String> {
            if (Ways.HIDDEN.containsMatchIn(line)) return false to "〔〕是以前隐去的内容，要写成这次的"
            miscopied(line)?.let { return false to it }
            // What it numbers may never have been in a question: several lines at once, one page after the other.
            NUMBER.find(line)?.groupValues?.get(1)?.toIntOrNull()?.let { Hands.element(it, Display.DEFAULT_DISPLAY) }?.let(::field)
            CALL.matchEntire(line)?.destructured?.let { (name, parameters) -> return call(name, parameters, line) }
            // With the app's name put in as well. There is only one thing it can mean, as in "call open_settings display" below.
            if (line.startsWith("call ") && line.endsWith("}")) WORD.findAll(line.substringBefore('{')).map { it.value }.firstOrNull { w -> offers().any { it.name == w } }
                ?.let { return call(it, "{" + line.substringAfter('{'), line) }
            LOOSE.matchEntire(line)?.destructured?.let { (name, value) ->
                offers().firstOrNull { it.name == name }?.parameters?.singleOrNull()?.let { return call(name, JSONObject().put(it.substringBefore('（'), value.trim('"', ' ')).toString(), line) }
            }
            // Freehands' own screen holds the key and the switches; it is not the model's to work.
            if (front() == context.packageName && !Web.inFront(Display.DEFAULT_DISPLAY) && TOUCHES.containsMatchIn(line)) {
                return false to "现在是 Freehands 自己的界面，不能操作它。先用 open 打开要用的应用"
            }
            val size = Hands.size(Display.DEFAULT_DISPLAY) ?: return false to "读不到屏幕大小"
            // A field by its name, or by what stands in it: written ahead for a page not seen yet, there is no number to give.
            FIELD.find(line)?.destructured?.let { (field, text) ->
                val until = SystemClock.uptimeMillis() + FILL_MS
                while (alive) {
                    val list = Hands.elements(Display.DEFAULT_DISPLAY, quick = true).orEmpty()
                    val at = list.indexOfFirst { it.editable && it.label.equals(field, true) }.takeIf { it >= 0 } ?: list.indexOfFirst { it.editable && (field in it.label || numbers(field).any { n -> n in numbers(it.label) }) }
                    if (at >= 0) { field(list[at]); return perform("type #${at + 1} $text", line) }
                    if (SystemClock.uptimeMillis() > until) return false to "没有叫“$field”的输入框"
                    Thread.sleep(80)
                }
            }
            if (own(line, size)) return false to "这是 Freehands 自己的一行，不是用户要改的，关掉它这次操作就会中断。退回上一页，另找对应的设置"
            // A name read in the picture, which the app does not report: ask where it is, and press there.
            val name = BY_NAME.find(line)?.groupValues?.get(1)
            if (name != null && sight != null && Hands.nodes(Display.DEFAULT_DISPLAY)?.let { Nodes.find(it, name) } == Nodes.Match.None) {
                fits = null
                val from = SystemClock.uptimeMillis()
                val place = picture()?.takeUnless(Sight::black)?.let { shot -> key?.let { Driver.point(it, name, shot, ::pay) } }
                Log.i(TAG, "where is it: ${SystemClock.uptimeMillis() - from} ms found=${place != null}")
                if (!alive) return false to "用户打断了"
                if (place != null) return line("tap ${place.first} ${place.second}")  // else it may be further down
            }
            val named = PLACE.find(line)?.groupValues?.get(2)?.trim('"', '“', '”', '（', '）', '(', ')', ' ')
            if (!named.isNullOrEmpty() && line.trim().startsWith("tap")) {
                val spot = Relative.toPixels(PLACE.find(line)!!.groupValues[1], size[0], size[1])?.let { NUMBERS.findAll(it).mapNotNull { n -> n.value.toIntOrNull() }.toList() }?.takeIf { it.size > 1 }
                val one = Hands.nodes(Display.DEFAULT_DISPLAY)?.let { (Nodes.find(it, named) as? Nodes.Match.One)?.node }
                if (one != null && spot != null && one.label.equals(named, true) && one.contains(spot[0], spot[1])) return perform("tap \"${named.replace("\"", "")}\"", line)
            }
            val real = Relative.toPixels(PLACE.find(line)?.takeIf { it.groupValues[2].isNotEmpty() }?.groupValues?.get(1) ?: line, size[0], size[1]) ?: return false to "坐标是 0～1000 的相对位置，不能超过 1000"
            return perform(real, line)
        }

        /** The same button once more, not another one of that name: "delete" in a menu, and then in the question that follows. After a text is sent its button is still there. */
        private fun again(then: List<Node>, now: List<Node>, what: String): Boolean {
            fun kinds(all: List<Node>) = all.filter { it.label.take(40) == what }.map { it.role }.toSet()
            return !Nodes.turned(then, now) && (kinds(then) intersect kinds(now)).isNotEmpty()
        }

        /** `real` is what the hands get, `line` what the user reads. */
        private fun perform(real: String, line: String): Pair<Boolean, String> {
            var outcome = Hands.run(real, quick = true)
            outcome.ask?.let { why ->
                val then = once[why]
                val now = Nodes.listed(Hands.nodes(Display.DEFAULT_DISPLAY).orEmpty())
                if (then != null && (why.startsWith(SafetyRules.PAY) || again(then, now, why.substringAfter("：")))) {
                    twice = why
                    return false to "已经做过一次，没有再做"
                }
                note("${Notice.SECONDS} 秒后继续，可以取消：$why")
                val go = Notice.passes(why, line)
                if (!alive) return false to "用户打断了"
                if (!go) { refused = true; return false to "用户取消了" }
                announced = why
                once[why] = now
                outcome = Hands.run(real, confirmed = true)
                if (outcome.refused) { announced = null; once.remove(why) }
            }
            return outcome.ok to listOfNotNull(outcome.detail.ifEmpty { null }, outcome.data).joinToString("\n")
        }

        private fun field(n: Node) { if (n.filled) fields += n.label }

        private fun controls(): String {
            shown = Hands.elements(Display.DEFAULT_DISPLAY, quick = true).orEmpty()
            // An app that has just been opened shows its emblem first.
            while (alive && names() < POOR && (sight == null || shown.isEmpty() || last?.first?.contains("open ") == true) && SystemClock.uptimeMillis() - actedAt < FILL_MS) {
                Thread.sleep(80)
                shown = Hands.elements(Display.DEFAULT_DISPLAY, quick = true).orEmpty()
            }
            val title = HandsService.service.value?.title(Display.DEFAULT_DISPLAY)
            val was = page
            page = "${front()}|${title ?: Nodes.title(shown) ?: ""}"
            arrived = page != was || last?.let { Nodes.turned(it.second, shown) } != false
            // Some apps give all their pages one name.
            if (page == was && last?.let { (line, then) -> line.startsWith("✓ tap") && Nodes.turned(then, shown) } == true) { pages.remove(page); doors.remove(page); opened.remove(page); finished.remove(page) }
            // Back for the second time on a page it has read to the end.
            if (page != was && page in finished && returns.merge(page, 1, Int::plus) == 2) lost = true
            val parts = Nodes.rows(shown).values.flatten().toSet()
            doors.getOrPut(page) { LinkedHashSet() }.let { all ->
                shown.forEachIndexed { i, n -> if (i !in parts && n.clickable && !n.editable && n.on == null && n.label.length > 1 && !BACK.matches(n.label)) all += n.label.replace('\n', ' ').take(20) }
                all += DOOR.findAll(read).map { it.groupValues[1].take(20) }.filter { !BACK.matches(it) }
            }
            pages.getOrPut(page) { LinkedHashSet() }.let { all -> all += words(shown); all += READ.findAll(read).map { it.groupValues[1].take(20) } }
            for (n in shown) if (!n.password) { digits += numbers(n.label); field(n) }
            digits += numbers(read)
            last?.let { (line, then) ->
                val change = Nodes.change(then, shown, title)
                if (Nodes.turned(then, shown)) seeing = false  // it asked to see the page before
                // What a function did need not show, and reading a page moves it.
                if ((change != Nodes.UNCHANGED || !CALLED.containsMatchIn(line)) && !line.startsWith("✓ list")) did[did.lastIndex] = "$line → " + when {
                    change != Nodes.UNCHANGED -> change
                    redrawn -> "画面变了"
                    line.endsWith(LOOK) -> "画面和刚才一样，不用再看，直接决定下一步"
                    announced != null -> "已经点到了，只是屏幕没有显示结果，不能再做一次"
                    else -> change
                }
                if (announced?.startsWith("发送") == true && typed.any { t -> shown.any { it.filled && it.label == t } }) did[did.lastIndex] += "；刚才写的字还在输入框里，如果那就是要发的内容，说明没有发出去"
            }
            return Hands.size(Display.DEFAULT_DISPLAY)?.let { Nodes.describe(shown, it[0], it[1]) }.orEmpty()
        }
    }

    /** Of a step some time ago only where it led. */
    private fun brief(line: String) = line.replace(GONE, "").replace(NEW) { "新出现：${it.groupValues[1]}" }.removeSuffix(" → ").removeSuffix("；")

    private fun numbers(text: String) = LONG.findAll(text.map { c -> HAN.indexOf(c).let { if (it < 0) c else '0' + it % 10 } }.joinToString("")).map { m -> m.value.filter(Char::isDigit) }.filter { it.length >= 7 }.toList()

    /** How many digits have to be changed, put in or left out to get from one to the other. */
    private fun apart(a: String, b: String): Int {
        var row = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val next = IntArray(b.length + 1)
            next[0] = i
            for (j in 1..b.length) next[j] = minOf(row[j] + 1, next[j - 1] + 1, row[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            row = next
        }
        return row[b.length]
    }

    /** Now and then the model writes every quote as \\". */
    private fun plain(line: String) = line.trim().replace(BOTH, "$1").replace(AFTER, "$1").let { line -> if (Regex("(?<!\\\\)\"").containsMatchIn(line)) line else line.replace("\\\"", "\"") }

    private fun front() = HandsService.service.value?.front(Display.DEFAULT_DISPLAY).orEmpty()

    companion object {
        private const val TAG = "FreehandsLive"

        /** Of all sessions: one that ends in the middle of a step still has something running here. */
        private val workers = Executors.newCachedThreadPool()
        private const val MAX_TRIES = 5
        private const val MAX_STEPS = 40
        private const val MAX_LINES = 12
        private const val MAX_DEAD = 3
        private val GIVES_UP = Regex("无法|不能|看不|没有?找到|找不到|未找到|未显示|没有?显示|没有?看到|做不到")
        private const val MAX_LOOKS = 3
        private const val MAX_MORE = 40
        private const val MAX_RESCUES = 2
        private val READ = Regex("(?m)^(?:可点|文字) \"(.+?)\"")
        private val DOOR = Regex("(?m)^可点 \"(.{2,}?)\"(?!.*已[开关]$)")
        private val BACK = Regex("返回|转到上一层级|向上导航|Back|Navigate up", RegexOption.IGNORE_CASE)
        private const val MAX_FAILED = 2

        /** How much longer than the first answer it may take to find out which functions there are. */
        private const val PICK_MS = 800L
        private val CALL = Regex("\\s*call\\s+([^\\s{\"]+)\\s*(\\{.*\\})?\\s*", RegexOption.DOT_MATCHES_ALL)
        private val SETTINGS = Regex("settings|securitycenter|systemmanager")
        private val COPIES = Regex("^\\s*(type|call)\\b")
        private val ELEMENT = Regex("^\\s*type\\s+(#\\d+|[\"“][^\"”]*[\"”](?=\\s+\"))")
        private val LONG = Regex("\\d(?:[\\s\\-()（）]{0,2}\\d){6,}")
        private const val HAN = "〇一二三四五六七八九零幺"
        private val FIELD = Regex("^\\s*type\\s+(?:[\"“]|#(?=\\d{5}))([^\"”]+?)[\"”]?\\s+(\".*\")\\s*$")
        private val QUOTED = Regex("\"([^\"]{2,})\"")
        private val TEXT = Regex("^\\s*type\\b.*?\"([^\"]+)\"\\s*$")
        private val WORD = Regex("[A-Za-z_][A-Za-z0-9_]*")
        private val LOOSE = Regex("\\s*call\\s+([^\\s{\"]+)\\s+([^{]+)")
        private val WHOLE = Regex("整页就是这些|这一页从头到尾")
        private val CHOICES = Regex("可选 ([^\\s；{}]+)")
        private val CALLED = Regex("^[✓✗] call ")
        private val TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd EEEE HH:mm", Locale.CHINA)
        private const val MAX_ROUNDS = 2
        private const val MAX_TRAIL = 12  // each may hold a picture

        /** For a picture to come to rest, and how rarely one is taken without the helper. */
        private const val SETTLE_MS = 900L
        private const val SLOW_MS = 500L

        /** A number and the name as well: the number will do. */
        private val BOTH = Regex("^((?:tap|click|long)\\s+#\\d+)\\s+[\"“（(].*$", RegexOption.IGNORE_CASE)
        /** What else stands in the row, copied along with its name. */
        private val AFTER = Regex("^((?:tap|click)\\s+\"[^\"]+\")\\s*（.*$", RegexOption.IGNORE_CASE)
        private val GONE = Regex("不见了：[^；]*(；|$)")
        private val NEW = Regex("新出现：([^、；]*(?:、[^、；]*)?)[^；]*")

        private val BY_NAME = Regex("^\\s*(?:tap|click)\\s+[\"“](.+?)[\"”]\\s*$")
        private const val LATE_MS = 2500L

        /** A place pointed at in the picture. What it is called is for the user and for the steps to come, not for the hands. */
        private val PLACE = Regex("^(\\s*(?:tap|click|double|long|swipe|drag)\\s+\\d+[\\s,]+\\d+)\\s*([\"“（(].*)?")
        private val NUMBERS = Regex("\\d+")
        private val NUMBER = Regex("^\\w+\\s+#(\\d+)")

        /** Long edge of the picture the model gets. At 768 it pointed two in a hundred of the height beside a switch, at 1024 and more it hit 26 of 26 things. */
        private const val PICTURE = 1280

        /** With fewer names than this on the screen, the list says too little. */
        private const val POOR = 3
        private const val FILL_MS = 1500L

        /** So often a step is asked about anew because the page went on; then it is one that never rests. */
        private const val MAX_MOVED = 3
        private const val LOOK = "look"
        private const val LOOK_MS = 400L
        private const val IDLE_END_MS = 10 * 60_000L

        /** For the words of a sentence to come back. */
        private const val HEAR_MS = 5000L
        private const val CLEAR_MS = 90_000L
        // RETIRED-VIDEO private const val LINGER_MS = 3 * 60_000L

        /** Every answer pays again for all that was seen before; past this, a fresh connection is cheaper. */
        private const val HEAVY = 8_000
        private val KEYS = Regex("^\\s*press\\b", RegexOption.IGNORE_CASE)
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
