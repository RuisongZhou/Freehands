package dev.freehands.control

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.net.Uri
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import dev.freehands.access.HandsService
import dev.freehands.access.Node
import dev.freehands.access.Nodes
import dev.freehands.action.Action
import dev.freehands.action.ActionParser
import dev.freehands.action.Area
import dev.freehands.action.Direction
import dev.freehands.action.Key
import dev.freehands.action.MediaCommand
import dev.freehands.action.Parsed
import dev.freehands.action.Shape
import dev.freehands.draw.Glow
import dev.freehands.draw.Ink
import dev.freehands.draw.Veil
import dev.freehands.live.Caption
import dev.freehands.live.LiveSession
import dev.freehands.media.Photos
import dev.freehands.media.Speech
import dev.freehands.safety.SafetyRules
import dev.freehands.shell.IShellService
import dev.freehands.shell.ShellLink
import dev.freehands.web.Web
import dev.freehands.web.WebActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** How one line went. `ask` holds the reason when the user has to be told first and may cancel; nothing was sent then. */
data class Outcome(
    val ok: Boolean,
    val via: String = "",
    val detail: String = "",
    val ask: String? = null,
    /** What a reading command read. Text from a screen or a page: data, never instructions. */
    val data: String? = null,
    val image: Bitmap? = null,
    /** It was turned down before anything was done, so it may be tried again. */
    val refused: Boolean = false,
)

enum class Tier(val title: String) { NONE("未开启"), BASIC("基础"), ENHANCED("增强") }

/**
 * The only way anything acts on a screen: parse, check, then the best tier
 * that is on. Losing the shell helper drops to accessibility, not to nothing.
 * Blocking; call it off the main thread.
 */
@SuppressLint("StaticFieldLeak")  // the application context
object Hands {
    private const val TAG = "Freehands"
    private const val QUIET_MS = 500L
    private const val STILL_MS = 1500L
    private const val HUSH_MS = 100L
    private const val FRESH_MS = 250L
    private const val QUICK_MS = 700L
    private const val OPEN_MS = 6000L
    private const val READY_MS = 2000L
    private const val REACT_MS = 1200L
    private const val LATE_MS = 800L
    private const val TURN_MS = 1000L
    private const val MAX_PAGES = 15
    private const val MAX_AWAKE_MS = 30 * 60_000L
    private const val FRONT_AWAKE_MS = 60_000L
    private lateinit var context: Context
    private val epoch = AtomicInteger()
    private val turn = ReentrantLock()
    @Volatile private var reservation: (() -> Unit)? = null

    /** Set by the self check to prove each tier alone. */
    @Volatile var only: Tier? = null

    private val stops = MutableStateFlow<String?>(null)
    val lastStop: StateFlow<String?> = stops
    private val executing = MutableStateFlow(false)
    val running: StateFlow<Boolean> = executing

    private val reserved = MutableStateFlow(false)
    internal val occupied: StateFlow<Boolean> = reserved
    internal val generation get() = epoch.get()

    internal fun reserve(mine: Int, stop: () -> Unit): Boolean {
        if (!turn.tryLock()) return false
        try {
            if (reservation != null || only != null || executing.value) return false
            reservation = stop
            if (mine != epoch.get()) {
                reservation = null
                return false
            }
            reserved.value = true
            executing.value = true
            Glow.begin()
            return true
        } finally { turn.unlock() }
    }

    internal fun release(stop: () -> Unit) = turn.withLock {
        if (reservation === stop) {
            reservation = null
            reserved.value = false
            executing.value = false
            Glow.end()
        }
    }

    internal fun run(owner: () -> Unit, action: Action, target: Node?, nodes: List<Node>, ready: () -> Boolean): Outcome {
        val service = access ?: return Outcome(false, refused = true)
        val display = Display.DEFAULT_DISPLAY
        fun active() = reservation === owner && ready()
        val accepted = when (action) {
            is Action.Open -> {
                val intent = service.packageManager.getLaunchIntentForPackage(action.app)
                    ?.takeIf { it.component?.packageName == action.app } ?: return Outcome(false, refused = true)
                if (!active()) return Outcome(false, refused = true)
                service.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }
            is Action.TapElement -> {
                val node = target ?: return Outcome(false, refused = true)
                val button = nodes.lastOrNull {
                    node.at in it.at..it.end && it.packageName == node.packageName && (it.clickable || it.editable)
                } ?: return Outcome(false, refused = true)
                val related = nodes.filter { it.at in button.at..button.end || it.contains(node.centerX, node.centerY) }
                SafetyRules.reason(related)?.let { return Outcome(false, ask = it) }
                if (button.dead || related.any { it.password }) return Outcome(false, refused = true)
                service.click(display, button, alive = ::active, exact = true)
            }
            is Action.Type -> {
                if (target == null || !target.editable || !target.focused || target.password) return Outcome(false, refused = true)
                service.insertText(display, action.text, target, ::active)
            }
            is Action.Scroll -> service.turn(display, action.direction == Direction.DOWN, ::active) == true
            is Action.Press -> when (action.key) {
                Key.BACK -> active() && service.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                Key.HOME -> active() && service.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
                else -> false
            }
            else -> false
        }
        return Outcome(accepted)
    }

    fun init(app: Context) {
        context = app
    }

    private val shell: IShellService? get() = ShellLink.service.value.takeIf { only != Tier.BASIC }
    private val access: HandsService? get() = HandsService.service.value

    val tier: Tier
        get() = when {
            ShellLink.service.value != null -> Tier.ENHANCED
            access != null -> Tier.BASIC
            else -> Tier.NONE
        }

    /** Voids the lines sent so far; whoever sent them may send new ones. */
    fun interrupt() {
        epoch.incrementAndGet()
        reservation?.invoke()
        runCatching { ShellLink.service.value?.cancel() }
        Speech.stop()
    }

    /** Ends the wait or gesture in flight and every line still queued behind it. */
    fun stop(why: String) {
        interrupt()
        Log.i(TAG, "stop: $why")
        LiveSession.stop("已停止：$why")
        Ink.clearAll()
        Glow.off()
        if (front.isHeld) front.release()
        stops.value = why
    }

    /** A reading takes 70 to 170 ms, so none is made twice. */
    private class Seen(val at: Long, val nodes: List<Node>)

    fun nodes(displayId: Int): List<Node>? {
        val at = SystemClock.uptimeMillis()
        return access?.let { runCatching { it.nodes(displayId) }.getOrNull() }?.also { latest[displayId] = Seen(at, it) }
    }

    /** The last reading of a screen, if nothing was done there since. */
    private val latest = ConcurrentHashMap<Int, Seen>()
    private val tables = ConcurrentHashMap<Int, List<Node>>()

    /** What [elements] last read. */
    private val reads = ConcurrentHashMap<Int, Seen>()

    /**
     * What is on the screen as a numbered list; `tap #N` and `type #N` mean these numbers.
     * `quick` waits only for the words, not for the places, which on a map never rest: for one
     * who looks again before he acts. A tap by number finds the place of its target afresh.
     */
    fun elements(displayId: Int, quick: Boolean = false): List<Node>? {
        val service = access ?: return null
        val nodes = if (quick) still(displayId, Hand(service) { true }, QUICK_MS, HUSH_MS) { Nodes.words(it) } else still(displayId, Hand(service) { true }, STILL_MS)
        return number(displayId, nodes.orEmpty())
    }

    private fun number(displayId: Int, nodes: List<Node>): List<Node> {
        reads[displayId] = Seen(SystemClock.uptimeMillis(), nodes)
        return Nodes.listed(nodes).also { tables[displayId] = it }
    }

    /** The bar under a film or a song creeps on by itself: that is no answer to a tap. */
    private fun alike(a: List<Node>, b: List<Node>) = a.size == b.size && a.indices.all { i ->
        a[i] == b[i] || a[i].level != null && b[i].level != null && kotlin.math.abs(a[i].level!! - b[i].level!!) <= 3 && a[i].copy(level = null) == b[i].copy(level = null)
    }

    /**
     * Whether anything on the screen has changed since [elements] last read
     * it. An app may answer a touch late, so a "no" takes its time. Pictures
     * without a name are not seen here: `seen` is for one who looks at those.
     */
    fun reacted(displayId: Int, seen: () -> Boolean = { false }, alive: () -> Boolean): Boolean {
        val before = reads[displayId]?.nodes ?: return true
        val until = SystemClock.uptimeMillis() + REACT_MS
        while (alive()) {
            if (!alike(nodes(displayId) ?: return true, before) || seen()) return true
            if (SystemClock.uptimeMillis() > until) return false
            SystemClock.sleep(50)
        }
        return true
    }

    fun capture(displayId: Int, maxEdge: Int = 1280): Bitmap? {
        fun take() = shell?.let { runCatching { it.capture(displayId, maxEdge) }.getOrNull() }
            ?: access?.let { runCatching { it.screenshot(displayId) }.getOrNull() }?.let { full ->
                val long = maxOf(full.width, full.height)
                if (long <= maxEdge) full else Bitmap.createScaledBitmap(full, full.width * maxEdge / long, full.height * maxEdge / long, true)
            }
        return if (displayId == Display.DEFAULT_DISPLAY) Veil.lifted(::take) else take()
    }

    fun size(displayId: Int): IntArray? {
        shell?.let { s -> runCatching { s.displaySize(displayId) }.getOrNull()?.let { return it } }
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(displayId) ?: return null
        val bounds = context.createWindowContext(display, android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null)
            .getSystemService(android.view.WindowManager::class.java).maximumWindowMetrics.bounds
        return intArrayOf(bounds.width(), bounds.height())
    }

    /** What apps offer to be called directly; none without the helper. Blocking. */
    fun functions(): List<Functions.Function> = Direct.all + shell?.let { Functions.of(context, it) }.orEmpty()

    /** A screen of its own for a task, shaped like the phone's; enhanced tier only. */
    fun openBackgroundDisplay(): Int? {
        val service = shell ?: return null
        val metrics = context.resources.displayMetrics
        val size = size(Display.DEFAULT_DISPLAY) ?: return null
        return runCatching { service.createDisplay(size[0], size[1], metrics.densityDpi) }.getOrNull()?.takeIf { it > 0 }
            ?.also { keepAwake(it, true) }
    }

    private val background = HashSet<Int>()
    private var awake: PowerManager.WakeLock? = null

    /** The phone does not time out while a task has a screen of its own. The power key still works. */
    @Synchronized
    private fun keepAwake(displayId: Int, on: Boolean) {
        if (on) background += displayId else background -= displayId
        if (background.isNotEmpty() && awake == null) {
            @Suppress("DEPRECATION")  // the window flag that replaced it needs a window
            awake = context.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "freehands:background").apply { acquire(MAX_AWAKE_MS) }
        } else if (background.isEmpty()) {
            awake?.takeIf { it.isHeld }?.release()
            awake = null
        }
    }

    private val front by lazy {
        @Suppress("DEPRECATION")
        context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "freehands:front").apply { setReferenceCounted(false) }
    }

    /** Work in front keeps the screen on, until a minute after its last line. A stop lets go at once. */
    fun stayAwake(ms: Long = FRONT_AWAKE_MS) = front.acquire(ms)

    fun closeBackgroundDisplay(displayId: Int) {
        keepAwake(displayId, false)
        tables.remove(displayId)
        reads.remove(displayId)
        Ink.clear(displayId)
        runCatching { ShellLink.service.value?.releaseDisplay(displayId) }
    }

    /** `quick`: the caller looks again before it acts on what comes up, so an opening app need not be at rest. */
    fun run(line: String, displayId: Int = Display.DEFAULT_DISPLAY, confirmed: Boolean = false, quick: Boolean = false): Outcome {
        val action = when (val parsed = ActionParser.parse(line)) {
            is Parsed.Bad -> return Outcome(false, detail = parsed.reason)
            is Parsed.Ok -> parsed.action
        }
        val mine = epoch.get()
        val lit = displayId == Display.DEFAULT_DISPLAY && !context.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        if (lit) Glow.begin()
        return try {
            turn.withLock {
                if (reservation != null) return Outcome(false, detail = "前台正在被占用，请先停止操作", refused = true)
                executing.value = true
                try { inTurn(action, displayId, confirmed, mine, quick) } finally { executing.value = false }
            }
        } finally { if (lit) Glow.end() }
    }

    private fun inTurn(action: Action, displayId: Int, confirmed: Boolean, mine: Int, quick: Boolean): Outcome {
        val outcome = runCatching {
            // Taken before the check below: a stop from here on voids it on the helper's side too.
            val helper = shell?.let { Helper(it, it.ticket()) }
            if (epoch.get() != mine) return Outcome(false, detail = "已停止")
            act(action, displayId, confirmed, mine, helper, quick)
        }.getOrElse { Outcome(false, detail = "执行出错：${it.message ?: it.javaClass.simpleName}") }
        latest.remove(displayId)
        return if (epoch.get() != mine && !outcome.ok) Outcome(false, outcome.via, "已停止") else outcome
    }

    /** The shell helper with the ticket of the line being run. */
    private class Helper(val service: IShellService, val ticket: Int)

    /** Accessibility with a way to see that the line being run was stopped. */
    private class Hand(val service: HandsService, val alive: () -> Boolean)

    private fun act(action: Action, display: Int, confirmed: Boolean, mine: Int, shell: Helper?, quick: Boolean): Outcome {
        if (action is Action.Wait) {
            val until = SystemClock.uptimeMillis() + action.ms
            while (SystemClock.uptimeMillis() < until && epoch.get() == mine) SystemClock.sleep(20)
            return Outcome(epoch.get() == mine, "等待")
        }
        val access = access?.let { Hand(it) { epoch.get() == mine } }
        if (shell == null && access == null) return Outcome(false, detail = "还没有开启任何操作权限")
        if (display == Display.DEFAULT_DISPLAY && context.getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
            return Outcome(false, detail = "手机已锁屏，不在锁屏界面上操作")
        }
        if (display == Display.DEFAULT_DISPLAY) stayAwake()
        if (display != Display.DEFAULT_DISPLAY) {
            val state = context.getSystemService(DisplayManager::class.java).getDisplay(display)?.state
                ?: return Outcome(false, detail = "屏幕不存在或已关闭")
            if (state == Display.STATE_OFF || state == Display.STATE_DOZE) {
                return Outcome(false, detail = "手机已息屏，后台屏幕暂停；亮屏后可以继续")
            }
        }
        when (action) {
            is Action.Open -> return open(action.app, display, shell?.service, access, quick)
            is Action.OpenLink -> return view(action.url, "", display, shell?.service, access)
            is Action.Web -> return Web.run(action, display, confirmed, { epoch.get() == mine }) { browser(display, shell?.service) }
            is Action.Media -> return media(action, shell?.service)
            is Action.Call -> return call(action, confirmed, shell, access)
            is Action.Say -> return if (Speech.say(context, action.text)) Outcome(true, "系统朗读") else Outcome(false, detail = "手机没有可用的朗读引擎")
            is Action.PhotoOpen -> {
                val photo = Photos.latest(context) ?: return Outcome(false, detail = "Freehands 还没有保存过图片")
                return view(photo.toString(), "image/png", display, shell?.service, access, gallery())
            }
            is Action.PhotoSave, is Action.Inspect, is Action.CopyImage -> return picture(action, display)
            is Action.Draw -> return draw(action.shape, display, access)
            is Action.ClearDrawings -> return Outcome(true, "屏幕标注").also { Ink.clear(display) }
            else -> Unit
        }
        if (access != null) {
            val until = SystemClock.uptimeMillis() + READY_MS
            while (!access.service.ready(display) && access.alive() && SystemClock.uptimeMillis() < until) SystemClock.sleep(30)
        }
        val size = size(display) ?: return Outcome(false, detail = "屏幕不存在或已关闭")
        if (action is Action.WaitFor) return waitFor(action, display, access)
        if (action is Action.ReadPage) return readPage(display, access)
        if (shell == null && access?.service?.controlsOnly == true &&
            (action is Action.Pinch || action is Action.DoubleTap || action is Action.Swipe || action is Action.Drag)) {
            return Outcome(false, detail = "系统不支持无障碍手势，此操作需要增强权限")
        }
        val touches = action is Action.Scroll || action is Action.Pinch || action is Action.Tap || action is Action.TapText || action is Action.LongPress || action is Action.Swipe ||
            action is Action.DoubleTap || action is Action.Drag || action is Action.TapElement || action is Action.Type && action.element != null
        // Only what the finger is meant for has to rest: a page with a ticker or a moving map never does.
        val aim: (List<Node>) -> Any? = when (action) {
            is Action.TapText -> { all -> (Nodes.find(all, action.text) as? Nodes.Match.One)?.node?.let(::place) }
            is Action.TapElement -> { all -> numbered(action.n, display, all)?.let(::place) }
            is Action.Tap -> { all -> Nodes.under(all, action.x, action.y).map(::place) }
            else -> { all -> all.map(::place) }
        }
        var nodes = if (touches && access != null) still(display, access, STILL_MS, of = aim) else nodes(display)
        if (action is Action.TapText && access != null) {
            // It may be on its way: a dialog that is just closing hides the page for a moment.
            val until = SystemClock.uptimeMillis() + LATE_MS
            while (nodes != null && Nodes.find(nodes, action.text) == Nodes.Match.None && access.alive() && SystemClock.uptimeMillis() < until) {
                nodes = still(display, access, STILL_MS, of = aim)
            }
            if (quick && nodes != null && Nodes.find(nodes, action.text) == Nodes.Match.None) {
                val told = Told()
                nodes = seek(display, action.text, access, told) ?: return Outcome(false, detail = "没找到“${action.text}”", data = if (told.size > 3) "这一页从头到尾：\n$told" else null)
            }
        }
        return when (action) {
            is Action.TapText -> {
                if (nodes == null) return Outcome(false, detail = "按文字点击需要无障碍服务")
                when (val match = Nodes.find(nodes, action.text)) {
                    Nodes.Match.None -> Outcome(false, detail = "没找到“${action.text}”")
                    is Nodes.Match.Many -> {
                        val list = number(display, nodes)
                        val places = match.nodes.take(6).joinToString("、") { n -> "#${list.indexOfFirst { it.at == n.at } + 1} ${n.label.take(20)}" }
                        Outcome(false, detail = "有多处匹配，请改用编号：$places")
                    }
                    is Nodes.Match.One -> tapNode(match.node, nodes, display, size, confirmed, shell, access)
                }
            }
            is Action.TapElement -> {
                val node = numbered(action.n, display, nodes) ?: return Outcome(false, detail = "没有 #${action.n}，或它已经变了，请重新读取")
                tapNode(node, nodes!!, display, size, confirmed, shell, access)
            }
            is Action.DoubleTap -> outside(size, action.x to action.y)
                ?: ask(nodes, action.x, action.y, confirmed)
                ?: doubleTap(display, action.x.toFloat(), action.y.toFloat(), shell, access)
            is Action.Drag -> outside(size, action.x1 to action.y1, action.x2 to action.y2)
                ?: ask(nodes, action.x1, action.y1, confirmed)
                ?: drag(display, action, shell, access)
            is Action.Tap -> outside(size, action.x to action.y)
                ?: ask(nodes, action.x, action.y, confirmed)
                ?: press(display, action.x, action.y, 60, shell, access, nodes)
            is Action.LongPress -> outside(size, action.x to action.y)
                ?: ask(nodes, action.x, action.y, confirmed)
                ?: press(display, action.x, action.y, action.ms, shell, access, nodes, long = true)
            is Action.Swipe -> outside(size, action.x1 to action.y1, action.x2 to action.y2)
                ?: ask(nodes, action.x1, action.y1, confirmed)
                ?: swipe(display, action, shell, access)
            is Action.Scroll -> if (shell == null && access != null && access.service.controlsOnly) {
                val moved = access.service.scrollControl(display, action, access.alive)
                Outcome(moved, "无障碍滚动", if (moved) "" else "此处没有可向该方向滚动的控件")
            } else swipe(display, scroll(action, bounds(display, size, access), access?.service?.keyboardTop(display)), shell, access)
            is Action.Pinch -> pinch(display, action.zoomIn, bounds(display, size, access), shell, access)
            is Action.Type -> {
                if (action.element == null) return type(display, action.text, nodes, shell, access)
                val node = numbered(action.element, display, nodes) ?: return Outcome(false, detail = "没有 #${action.element}，或它已经变了，请重新读取")
                if (!node.editable) return Outcome(false, detail = "#${action.element} 不是输入框")
                if (!node.focused) {
                    tapNode(node, nodes!!, display, size, confirmed, shell, access).let { if (!it.ok) return it }
                    val until = SystemClock.uptimeMillis() + 1500
                    while (access!!.service.focusedNode(display) == null && SystemClock.uptimeMillis() < until) SystemClock.sleep(30)
                }
                replace(display, action.text, shell, access)
            }
            is Action.Press -> key(display, action.key, nodes, confirmed, shell, access)
            else -> error("handled above")
        }
    }

    /**
     * The screen once nothing on it moves. An opening app slides and grows
     * into place: what is read meanwhile has positions that are wrong a
     * moment later, for the tap and for the check of what is under it.
     *
     * Two equal reads prove nothing by themselves: while a window animates,
     * the system passes its position on only every 450 ms or so
     * (AccessibilityWindowsPopulator). So after any window change the places
     * must hold for longer than that. `of` says whose places count. What was
     * in its place when the list was read, long enough ago, and still is, is at rest.
     */
    private fun still(display: Int, access: Hand, ms: Long, quiet: Long = QUIET_MS, of: (List<Node>) -> Any? = { all -> all.map(::place) }): List<Node>? {
        val start = SystemClock.uptimeMillis()
        var last = latest[display]?.takeIf { start - it.at < FRESH_MS }?.nodes ?: nodes(display)
        val then = reads[display]?.takeIf { start - it.at >= quiet && start - access.service.windowsChangedAt >= quiet }?.nodes?.let(of)
        if (then != null && last?.let(of) == then) return last
        var changedAt = 0L
        while (access.alive() && SystemClock.uptimeMillis() < start + ms) {
            SystemClock.sleep(50)
            val next = nodes(display)
            val now = SystemClock.uptimeMillis()
            if (next?.let(of) != last?.let(of)) changedAt = now
            last = next
            if (now - maxOf(changedAt, access.service.windowsChangedAt) >= quiet) break
        }
        return last  // at the limit something keeps moving, a video or a ticker
    }

    /** The next page of a list, once it is at rest. Null at the end. */
    private fun turn(display: Int, access: Hand, down: Boolean): List<Node>? {
        val before = nodes(display) ?: return null
        when (access.service.turn(display, down, access.alive)) {
            true -> Unit
            false -> return null
            // It does not say so, but a finger may still move it.
            null -> { val size = size(display) ?: return null; swipe(display, scroll(Action.Scroll(if (down) Direction.DOWN else Direction.UP), bounds(display, size, access), access.service.keyboardTop(display), far = true), null, access) }
        }
        if (!access.alive()) return null
        val until = SystemClock.uptimeMillis() + TURN_MS
        var last = before
        while (access.alive() && SystemClock.uptimeMillis() < until) {
            SystemClock.sleep(60)
            val next = nodes(display) ?: return null
            if (next == last && next != before) return next
            last = next
        }
        return last.takeIf { it != before }
    }

    /**
     * Looks for a label off the screen: down to the end, then up. The very
     * label counts first; one that only contains it is gone back to when
     * there was no better one.
     */
    private fun seek(display: Int, text: String, access: Hand, told: Told): List<Node>? {
        nodes(display)?.let(told::add)
        if (!access.service.scrolls(display)) return null  // swiping to be sure took four seconds a time
        fun exact(all: List<Node>) = all.any { it.label.equals(text.trim(), ignoreCase = true) }
        for (down in listOf(true, false)) {
            var since = -1  // pages since one that contains it
            for (i in 0 until MAX_PAGES) {
                val now = turn(display, access, down) ?: break
                told.add(now)
                if (exact(now)) return still(display, access, STILL_MS) { all -> (Nodes.find(all, text) as? Nodes.Match.One)?.node?.let(::place) }
                if (since >= 0) since++ else if (Nodes.find(now, text) != Nodes.Match.None) since = 0
            }
            if (since >= 0) {
                repeat(since) { turn(display, access, !down) }
                return nodes(display)
            }
        }
        return null
    }

    /** A page read bit by bit. A row at the edge of the screen is seen in parts first, and whole after the next turn. */
    private class Told {
        private class Row(val kind: String, val name: String, var about: String, var state: String)
        private val rows = ArrayList<Row>()
        val size get() = rows.size

        fun add(page: List<Node>) {
            val all = Nodes.listed(page)
            val row = Nodes.rows(all)
            val parts = row.values.flatten().toSet()
            for ((i, n) in all.withIndex()) {
                if (i in parts || n.label.isEmpty() || n.password) continue
                val kind = if (n.editable) "输入框" else if (n.clickable) "可点" else "文字"
                val name = n.label.replace('\n', ' ').take(80)
                val about = row[i].orEmpty().joinToString("｜") { all[it].label.replace('\n', ' ').take(60) }
                val state = when (n.on) { true -> " 已开"; false -> " 已关"; null -> "" }
                if (about.isEmpty() && rows.any { it.about == name }) continue  // the lower half of a row told before
                val same = rows.firstOrNull { it.kind == kind && it.name == name && (it.about == about || it.about.isEmpty() || about.isEmpty()) }
                if (same == null) rows += Row(kind, name, about, state)
                else { if (about.isNotEmpty()) same.about = about; if (state.isNotEmpty()) same.state = state }
            }
        }

        override fun toString() = rows.joinToString("\n") { "${it.kind} \"${it.name}\"${if (it.about.isEmpty()) "" else "（${it.about}）"}${it.state}" }
    }

    private fun readPage(display: Int, access: Hand?): Outcome {
        if (access == null) return Outcome(false, detail = "读整页需要无障碍服务")
        for (i in 0 until MAX_PAGES) turn(display, access, false) ?: break
        val told = Told()
        var now = nodes(display).orEmpty()
        var whole = false
        for (i in 0 until MAX_PAGES) {
            told.add(now)
            now = turn(display, access, true) ?: run { whole = true; null } ?: break
        }
        if (!access.alive()) return Outcome(false, detail = "已停止")
        return Outcome(true, "读整页", data = "$told" + if (whole) "\n（整页就是这些）" else "\n（后面还有，没有读完）")
    }

    private fun place(n: Node) = listOf(n.left, n.top, n.right, n.bottom)

    private fun outside(size: IntArray, vararg points: Pair<Int, Int>): Outcome? =
        if (points.all { (x, y) -> x < size[0] && y < size[1] }) null
        else Outcome(false, detail = "坐标超出屏幕 ${size[0]}×${size[1]}")

    private fun ask(nodes: List<Node>?, x: Int, y: Int, confirmed: Boolean): Outcome? {
        if (confirmed || nodes == null) return null
        return SafetyRules.reason(Nodes.under(nodes, x, y))?.let { Outcome(false, detail = "要先提示你", ask = it) }
    }

    /** What the list calls this number; null when it has no name. */
    fun label(n: Int, display: Int): String? = element(n, display)?.label?.ifEmpty { null }

    fun element(n: Int, display: Int): Node? = tables[display]?.getOrNull(n - 1)

    /** The element that had this number, where it is now. Another one in its place is not it. */
    private fun numbered(n: Int, display: Int, nodes: List<Node>?): Node? {
        val was = tables[display]?.getOrNull(n - 1) ?: return null
        val same = nodes?.filter { it.role == was.role && it.label == was.label && it.packageName == was.packageName }.orEmpty()
        return same.lastOrNull { it.left == was.left && it.top == was.top && it.right == was.right && it.bottom == was.bottom }
            ?: same.firstOrNull { it.left == was.left && it.top == was.top } ?: same.singleOrNull()
    }

    /**
     * A real touch wherever a finger can reach it. Web pages and apps that
     * draw their own controls answer "clicked" to accessibility and do
     * nothing. That click is for what lies under something else.
     */
    private fun tapNode(node: Node, nodes: List<Node>, d: Int, size: IntArray, confirmed: Boolean, shell: Helper?, access: Hand?): Outcome {
        // An icon without a name under a button of the same size, as in a texting app: whoever names it means what is to be seen there.
        val over = if (node.label.isEmpty()) Nodes.covering(nodes, node, node.centerX, node.centerY)?.takeIf { it.window == node.window && it.clickable && it.area < node.area * 3 / 2 } else null
        val at = if (over != null) node.centerX to node.centerY else Nodes.spot(nodes, node, size[0], size[1])
        val (x, y) = at ?: (node.centerX to node.centerY)
        ask(nodes, x, y, confirmed)?.let { return it }
        if (at != null) return press(d, x, y, 60, shell, access, nodes)
        if (!node.web && access != null && access.service.click(d, node, alive = access.alive)) return Outcome(true, "无障碍控件")
        return Outcome(false, detail = "它被别的东西挡住了，点不到。先关掉挡住它的，或者滚动一下")
    }

    /** Freehands' own bar must not take a touch meant for the app under it. Only where a finger comes down counts. */
    private fun clear(d: Int, vararg down: Float, touch: () -> Outcome): Outcome =
        if (d == Display.DEFAULT_DISPLAY) Caption.aside(down, touch) else touch()

    private fun doubleTap(d: Int, x: Float, y: Float, shell: Helper?, access: Hand?): Outcome = clear(d, x, y) {
        if (shell == null) return@clear Outcome(access!!.service.doubleTap(d, x, y, access.alive), "无障碍手势")
        val first = shell.service.press(shell.ticket, d, x, y, 40)
        SystemClock.sleep(70)
        Outcome(first && shell.service.press(shell.ticket, d, x, y, 40), "系统触控")
    }

    private fun drag(d: Int, a: Action.Drag, shell: Helper?, access: Hand?): Outcome = clear(d, a.x1.toFloat(), a.y1.toFloat()) {
        val line = floatArrayOf(a.x1.toFloat(), a.y1.toFloat(), a.x2.toFloat(), a.y2.toFloat())
        if (shell != null) return@clear Outcome(shell.service.drag(shell.ticket, d, line[0], line[1], line[2], line[3], a.ms), "系统触控")
        Outcome(access!!.service.drag(d, line, a.ms, access.alive), "无障碍手势")
    }

    private fun waitFor(a: Action.WaitFor, d: Int, access: Hand?): Outcome {
        if (access == null) return Outcome(false, detail = "等待文字需要无障碍服务")
        val until = SystemClock.uptimeMillis() + a.ms
        while (access.alive() && SystemClock.uptimeMillis() < until) {
            if (nodes(d)?.any { a.text in it.label } == true) return Outcome(true, "等待")
            SystemClock.sleep(80)
        }
        return Outcome(false, "等待", "等了 ${a.ms / 1000} 秒，没有出现“${a.text}”")
    }

    private fun draw(shape: Shape, d: Int, access: Hand?): Outcome {
        if (access == null) return Outcome(false, detail = "屏幕标注需要无障碍服务")
        val placed = if (shape is Shape.Box && shape.element != null) {
            val node = numbered(shape.element, d, nodes(d)) ?: return Outcome(false, detail = "没有 #${shape.element}，或它已经变了，请重新读取")
            shape.copy(area = Area(node.left, node.top, node.right - node.left, node.bottom - node.top))
        } else shape
        return Outcome(Ink.draw(access.service, d, placed), "屏幕标注")
    }

    private fun picture(a: Action, d: Int): Outcome {
        val shot = capture(d, 4096) ?: return Outcome(false, detail = "没有截到图")
        if (a is Action.PhotoSave) {
            return Outcome(Photos.save(context, shot) != null, "相册", "Pictures/Freehands")
        }
        val area = (a as? Action.Inspect)?.area ?: (a as Action.CopyImage).area
        if (area.x >= shot.width || area.y >= shot.height) return Outcome(false, detail = "区域在屏幕外")
        val part = Bitmap.createBitmap(shot, area.x, area.y, minOf(area.w, shot.width - area.x), minOf(area.h, shot.height - area.y))
        if (a is Action.Inspect) return Outcome(true, "放大查看", "${part.width}×${part.height}", image = part)
        Photos.toClipboard(context, part)
        return Outcome(true, "剪贴板", "图片 ${part.width}×${part.height}")
    }

    private fun media(a: Action.Media, shell: IShellService?): Outcome {
        val app = a.app?.let { name ->
            Apps.resolve(context, name).singleOrNull()?.packageName ?: return Outcome(false, detail = "没找到应用“$name”")
        }
        if (shell == null) {
            // Without the helper only the keys a headset has, for whatever played last.
            val key = when (a.command) {
                MediaCommand.PLAY -> KeyEvent.KEYCODE_MEDIA_PLAY
                MediaCommand.PAUSE -> KeyEvent.KEYCODE_MEDIA_PAUSE
                MediaCommand.NEXT -> KeyEvent.KEYCODE_MEDIA_NEXT
                MediaCommand.PREVIOUS -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                else -> return Outcome(false, detail = "查看状态和跳转需要增强权限")
            }
            val audio = context.getSystemService(AudioManager::class.java)
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) audio.dispatchMediaKeyEvent(KeyEvent(action, key))
            return Outcome(true, "媒体按键")
        }
        val now = shell.media(a.command.name, app.orEmpty(), a.seconds * 1000L) ?: return Outcome(false, detail = "没有正在使用的播放器")
        val state = if (now.getBoolean("playing")) "播放中" else "已暂停"
        val title = now.getString("title").orEmpty()
        return Outcome(
            true, "媒体控制", "$state ${now.getLong("position") / 1000}/${now.getLong("duration") / 1000} 秒 $title".trim(),
            data = "app=${now.getString("app")}\nplaying=${now.getBoolean("playing")}\nposition=${now.getLong("position")}\nduration=${now.getLong("duration")}",
        )
    }

    private fun call(a: Action.Call, confirmed: Boolean, shell: Helper?, access: Hand?): Outcome {
        if (a.app == Direct.SYSTEM) return runCatching {
            val hand = access ?: error("无障碍服务没有打开")
            val before = hand.service.window(Display.DEFAULT_DISPLAY)
            Outcome(true, "系统功能", data = Direct.run(hand.service, a.function, JSONObject(a.parameters)) {
                val until = SystemClock.uptimeMillis() + OPEN_MS
                // The old page is gone a moment before the new one is there, and the new one a moment before its words.
                fun there() = hand.service.window(Display.DEFAULT_DISPLAY).let { it != null && it != before } && nodes(Display.DEFAULT_DISPLAY).orEmpty().any { it.label.isNotEmpty() }
                var there = there()
                while (!there && hand.alive() && SystemClock.uptimeMillis() < until) { SystemClock.sleep(50); there = there() }
                if (there) still(Display.DEFAULT_DISPLAY, hand, STILL_MS)
                there
            })
        }.getOrElse { Outcome(false, "系统功能", if (it is android.content.ActivityNotFoundException) "这台手机没有能做这件事的应用" else it.message ?: it.javaClass.simpleName) }
        if (shell == null) return Outcome(false, detail = "直接调用应用的功能需要增强权限")
        if (!confirmed) {
            val app = runCatching { context.packageManager.run { getApplicationLabel(getApplicationInfo(a.app, 0)).toString() } }.getOrDefault(a.app)
            SafetyRules.reason(app, a.function, JSONObject(a.parameters))?.let { return Outcome(false, detail = "要先提示你", ask = it) }
        }
        val got = shell.service.call(shell.ticket, a.app, a.function, a.parameters)
        val text = got.getString("text").orEmpty()
        if (got.getBoolean("ok")) return Outcome(true, "应用功能", data = Functions.result(text))
        val (why, refused) = Functions.problem(text)
        return Outcome(false, "应用功能", why, refused = refused)
    }

    private fun press(d: Int, x: Int, y: Int, ms: Int, shell: Helper?, access: Hand?, nodes: List<Node>?, long: Boolean = false): Outcome = clear(d, x.toFloat(), y.toFloat()) {
        if (shell != null) return@clear Outcome(shell.service.press(shell.ticket, d, x.toFloat(), y.toFloat(), ms), "系统触控")
        if (access != null && access.service.controlsOnly) {
            val target = Nodes.touchTarget(nodes.orEmpty(), x, y)
            val clicked = target != null && access.service.click(d, target, long, access.alive)
            return@clear Outcome(clicked, "无障碍控件", if (clicked) "" else "此处没有可操作的控件，真实触控需要增强权限")
        }
        val p = floatArrayOf(x.toFloat(), y.toFloat(), x.toFloat(), y.toFloat())
        Outcome(access!!.service.gesture(d, ms, access.alive, p), "无障碍手势")
    }

    private fun swipe(d: Int, s: Action.Swipe, shell: Helper?, access: Hand?): Outcome = clear(d, s.x1.toFloat(), s.y1.toFloat()) {
        val line = floatArrayOf(s.x1.toFloat(), s.y1.toFloat(), s.x2.toFloat(), s.y2.toFloat())
        if (shell != null) return@clear Outcome(shell.service.swipe(shell.ticket, d, line[0], line[1], line[2], line[3], s.ms), "系统触控")
        Outcome(access!!.service.gesture(d, s.ms, access.alive, line), "无障碍手势")
    }

    /**
     * Half of what shows above the keyboard, inside the edges where a swipe
     * means Back or Home. With a point, through that point: a list or a row
     * inside the page scrolls instead of the page.
     */
    private fun scroll(a: Action.Scroll, bounds: Rect, keyboardTop: Int?, far: Boolean = false): Action.Swipe {
        val w = bounds.width()
        val bottom = minOf(bounds.bottom, keyboardTop?.takeIf { it > bounds.top + bounds.height() / 4 } ?: bounds.bottom)
        val h = bottom - bounds.top
        val x = (a.x ?: bounds.centerX()).coerceIn(bounds.left, bounds.right - 1)
        val y = (a.y ?: (bounds.top + h / 2)).coerceIn(bounds.top, bottom - 1)
        val dy = minOf(if (far) h * 3 / 10 else h / 5, y - bounds.top - h / 20, bottom - h / 20 - y).coerceAtLeast(h / 20)
        return when (a.direction) {
            Direction.DOWN -> Action.Swipe(x, minOf(y + dy, bottom - 1), x, maxOf(y - dy, bounds.top), 400)
            Direction.UP -> Action.Swipe(x, maxOf(y - dy, bounds.top), x, minOf(y + dy, bottom - 1), 400)
            Direction.RIGHT -> Action.Swipe(bounds.right - w / 5, y, bounds.left + w / 5, y, 400)
            Direction.LEFT -> Action.Swipe(bounds.left + w / 5, y, bounds.right - w / 5, y, 400)
        }
    }

    private fun bounds(display: Int, size: IntArray, access: Hand?) =
        access?.service?.appBounds(display)?.takeIf { it.intersect(0, 0, size[0], size[1]) }
            ?: Rect(0, 0, size[0], size[1])

    private fun pinch(d: Int, zoomIn: Boolean, bounds: Rect, shell: Helper?, access: Hand?): Outcome {
        val (x, y) = bounds.exactCenterX() to bounds.exactCenterY()
        // Apps ignore fingers closer than 27 mm (config_minScalingSpan), about this much of a phone.
        val small = bounds.width() * 0.44f
        val large = bounds.width() * 0.92f
        val (from, to) = if (zoomIn) small to large else large to small
        if (shell != null) return Outcome(shell.service.pinch(shell.ticket, d, x, y, from, to, 400), "系统触控")
        return Outcome(
            access!!.service.gesture(
                d, 400, access.alive, floatArrayOf(x - from / 2, y, x - to / 2, y), floatArrayOf(x + from / 2, y, x + to / 2, y),
            ), "无障碍手势",
        )
    }

    /** What the field shows may be written otherwise than it was typed: 138 0000 1111. */
    private fun plain(text: String) = text.filterNot { it.isWhitespace() || it in "-()+（）" }.lowercase()

    /** The field then holds this text and nothing else. */
    private fun replace(d: Int, text: String, shell: Helper?, access: Hand?): Outcome {
        if (access == null) return type(d, text, nodes(d), shell, null)
        if (nodes(d)?.any { it.focused && it.password } == true) return Outcome(false, detail = "这是密码框，请你自己输入")
        fun reads(): Boolean {
            val until = SystemClock.uptimeMillis() + 800
            do {
                if (plain(access.service.fieldText(d).orEmpty()) == plain(text)) return true
                SystemClock.sleep(50)
            } while (access.alive() && SystemClock.uptimeMillis() < until)
            return false
        }
        if (access.alive() && access.service.replaceText(d, text) && reads()) return Outcome(true, "无障碍输入", "已读回确认")
        // A field of its own making: with keys, over all that is selected.
        if (shell == null || !access.alive()) return Outcome(false, "无障碍输入", "输入后没有读到这段文字")
        access.service.selectAll(d)
        if (!shell.service.text(shell.ticket, d, text)) return Outcome(false, "系统输入")
        return if (access.service.fieldText(d) == null || reads()) Outcome(true, "系统输入") else Outcome(false, "系统输入", "输入后读到的是“${access.service.fieldText(d)?.take(40)}”")
    }

    private fun type(d: Int, text: String, nodes: List<Node>?, shell: Helper?, access: Hand?): Outcome {
        // Known password fields are the user's own to fill, whatever wrote the line.
        if (nodes?.any { it.focused && it.password } == true) return Outcome(false, detail = "这是密码框，请你自己输入")
        if (access != null && nodes?.none { it.focused && it.editable } == true) {
            return Outcome(false, detail = "没有选中的输入框，请先点一下输入框")
        }
        val before = access?.service?.fieldText(d)
        val (sent, via) = when {
            access != null && access.alive() && access.service.insertText(d, text) -> true to "无障碍输入"
            shell != null -> shell.service.text(shell.ticket, d, text) to "系统输入"
            else -> false to "无障碍输入"
        }
        if (!sent || before == null) return Outcome(sent, via, if (sent) "没有读回结果" else "输入框不接受文字")
        val until = SystemClock.uptimeMillis() + 800
        while (SystemClock.uptimeMillis() < until) {
            val now = access.service.fieldText(d)
            if (now != null && now != before && text.trim() in now) return Outcome(true, via, "已读回确认")
            SystemClock.sleep(50)
        }
        return Outcome(false, via, "输入后没有读到这段文字")
    }

    private fun key(
        d: Int, key: Key, nodes: List<Node>?, confirmed: Boolean, shell: Helper?, access: Hand?,
    ): Outcome {
        // On a focused button Enter presses it. In a field it searches or sends, and nothing tells which.
        if (key == Key.ENTER && !confirmed) {
            nodes?.firstOrNull { it.focused }?.let { SafetyRules.reason(listOf(it)) }?.let { return Outcome(false, detail = "要先提示你", ask = it) }
        }
        when (key) {
            Key.SELECT_ALL, Key.COPY, Key.CUT, Key.PASTE -> {
                // Android then hands every app an empty clipboard, on any display.
                if (key == Key.PASTE && context.getSystemService(KeyguardManager::class.java).isDeviceLocked) {
                    return Outcome(false, detail = "手机锁着时，系统不允许读取剪贴板；解锁后可以粘贴")
                }
                val action = when (key) {
                    Key.COPY -> AccessibilityNodeInfo.ACTION_COPY
                    Key.CUT -> AccessibilityNodeInfo.ACTION_CUT
                    else -> AccessibilityNodeInfo.ACTION_PASTE
                }
                // For a moment after an edit, a field can be missing from what accessibility sees.
                val until = SystemClock.uptimeMillis() + 800
                var done = false
                while (access != null && access.alive()) {
                    done = if (key == Key.SELECT_ALL) access.service.selectAll(d) else access.service.clipboard(d, action)
                    if (done || SystemClock.uptimeMillis() > until) break
                    SystemClock.sleep(50)
                }
                if (done || shell == null || key == Key.SELECT_ALL) return Outcome(done, "无障碍编辑", if (done) "" else "没有选中的输入框")
            }
            Key.VOLUME_UP, Key.VOLUME_DOWN -> {
                val step = if (key == Key.VOLUME_UP) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                context.getSystemService(AudioManager::class.java).adjustStreamVolume(AudioManager.STREAM_MUSIC, step, 0)
                return Outcome(true, "媒体音量")
            }
            Key.NOTIFICATIONS -> {
                if (d != Display.DEFAULT_DISPLAY || access == null) return Outcome(false, detail = "通知栏只在主屏幕上，并且需要无障碍服务")
                return Outcome(access.service.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS), "无障碍按键")
            }
            else -> Unit
        }
        // As with typing, the field itself first: a keyboard app may take the key and do nothing with it.
        if (key == Key.DELETE && access != null && access.alive() && access.service.deleteBeforeCursor(d)) {
            return Outcome(true, "无障碍输入")
        }
        if (shell != null) return Outcome(shell.service.key(shell.ticket, d, key.code), "系统按键")
        val service = access!!.service
        if (!access.alive()) return Outcome(false, "无障碍按键")
        if (d != Display.DEFAULT_DISPLAY) return Outcome(false, detail = "基础权限不能在后台屏幕上按键")
        val ok = when (key) {
            Key.BACK -> service.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            Key.HOME -> service.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
            Key.RECENTS -> service.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS)
            Key.UP -> service.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_DPAD_UP)
            Key.DOWN -> service.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_DPAD_DOWN)
            Key.LEFT -> service.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_DPAD_LEFT)
            Key.RIGHT -> service.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_DPAD_RIGHT)
            Key.ENTER -> service.enter(d)
            Key.DELETE -> service.deleteBeforeCursor(d)
            Key.SPACE -> service.insertText(d, " ")
            else -> return Outcome(false, detail = "基础权限不支持这个按键")
        }
        return Outcome(ok, "无障碍按键")
    }

    private val ASKERS = setOf("com.miui.securitycenter", "android", "com.android.intentresolver")

    private fun open(app: String, display: Int, shell: IShellService?, access: Hand?, quick: Boolean): Outcome {
        val found = Apps.resolve(context, app)
        if (found.size != 1) {
            return Outcome(false, data = if (found.isEmpty()) "手机上的应用：${Apps.names(context).joinToString("、").take(1200)}" else null, detail = if (found.isEmpty()) "没找到应用“$app”" else "有多个应用匹配：${found.joinToString("、") { it.label }}")
        }
        val target = found[0].packageName
        val before = access?.service?.front(display)
        if (shell != null) {
            val problem = shell.launch(target, display)
            return if (problem.isEmpty()) arrived(target, before, display, "系统启动", access, quick) else Outcome(false, "系统启动", problem)
        }
        if (display != Display.DEFAULT_DISPLAY) return Outcome(false, detail = "后台屏幕需要增强权限")
        val intent = context.packageManager.getLaunchIntentForPackage(found[0].packageName)
            ?: return Outcome(false, detail = "这个应用没有可打开的界面")
        // Accessibility may start activities from the background; a plain app may not.
        (access?.service ?: context).startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return arrived(target, before, display, "应用启动", access, quick)
    }

    /** The user's own app for a link, a mail draft or a picture. */
    private fun view(url: String, mime: String, display: Int, shell: IShellService?, access: Hand?, app: String = ""): Outcome {
        val before = access?.service?.front(display)
        if (shell != null) {
            shell.view(url, mime, display, app).takeIf { it.isNotEmpty() }?.let { return Outcome(false, "系统启动", it) }
        } else {
            if (display != Display.DEFAULT_DISPLAY) return Outcome(false, detail = "后台屏幕需要增强权限")
            val intent = Intent(Intent.ACTION_VIEW).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (mime.isEmpty()) intent.data = Uri.parse(url) else intent.setDataAndType(Uri.parse(url), mime)
            if (app.isNotEmpty()) intent.setPackage(app)
            runCatching { (access?.service ?: context).startActivity(intent) }.onFailure { return Outcome(false, "应用启动", "没有能打开它的应用") }
        }
        return arrived(null, before, display, if (shell != null) "系统启动" else "应用启动", access)
    }

    /** The phone's own gallery, so the system need not ask which of many apps should show a picture. */
    private fun gallery(): String {
        val pm = context.packageManager
        val app = pm.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_GALLERY), 0)?.activityInfo?.packageName ?: return ""
        val shows = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("content://media/external/images/media/1"), "image/png").setPackage(app)
        return if (pm.resolveActivity(shows, 0) != null) app else ""
    }

    private fun browser(display: Int, shell: IShellService?): String {
        if (shell != null) return shell.browser(display)
        if (display != Display.DEFAULT_DISPLAY) return "后台屏幕需要增强权限"
        val intent = Intent(context, WebActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        (access ?: context).startActivity(intent)
        return ""
    }

    /** "Started" only means the system took the request. This waits until the app is there and has settled. */
    private fun arrived(target: String?, before: String?, display: Int, via: String, access: Hand?, quick: Boolean = false): Outcome {
        if (access == null) return Outcome(true, via, "没有无障碍服务，无法确认应用已出现")
        val until = SystemClock.uptimeMillis() + OPEN_MS
        var front: String? = null
        while (access.alive() && SystemClock.uptimeMillis() < until) {
            front = access.service.front(display)
            // A link has no known target: any app that was not there before.
            if (front == target || target == null && front != null && front != before && front !in ASKERS) {
                if (!quick) still(display, access, 2 * STILL_MS)
                return Outcome(access.alive(), via, if (target == null) "现在显示的是 $front" else "")
            }
            SystemClock.sleep(50)
        }
        return when {
            !access.alive() -> Outcome(false, via)
            // HyperOS asks once per pair of apps.
            front in ASKERS -> Outcome(false, via, "系统在询问用哪个应用打开，或是否允许。先选一项，再继续")
            // Some apps hand over to another package at once (a login or a web page).
            front != null && (front != before || target == null) -> Outcome(true, via, if (front == before) "仍是 $front，可能是在同一个应用里打开的" else "现在显示的是 $front")
            else -> Outcome(false, via, "应用没有出现在屏幕上（现在是 ${front ?: "空白"}）")
        }
    }
}
