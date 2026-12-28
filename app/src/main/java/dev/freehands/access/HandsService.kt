package dev.freehands.access

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityWindowInfo
import dev.freehands.action.Action
import dev.freehands.action.Direction
import dev.freehands.control.Hands
import dev.freehands.live.Caption
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** The basic tier: everything here works with accessibility alone. */
class HandsService : AccessibilityService() {
    val controlsOnly by lazy {
        packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN) &&
            !packageManager.hasSystemFeature(PackageManager.FEATURE_FAKETOUCH)
    }

    override fun onServiceConnected() {
        mutable.value = this
    }

    override fun onDestroy() {
        mutable.compareAndSet(this, null)
        super.onDestroy()
    }

    /** When a window last came, went, moved or grew (uptime). */
    @Volatile var windowsChangedAt = 0L
        private set

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        windowsChangedAt = SystemClock.uptimeMillis()
    }

    override fun onInterrupt() = Unit

    // Volume down three times within a second stops everything, whatever is on screen.
    private val presses = ArrayDeque<Long>()

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            presses.addLast(SystemClock.uptimeMillis())
            while (presses.size > 3) presses.removeFirst()
            if (presses.size == 3 && presses.last() - presses.first() <= 1000) {
                presses.clear()
                Hands.stop("音量下键连按三次")
            }
        }
        return false  // the volume still changes
    }

    // --------------------------------------------------------------- reading

    /** Read afresh: the system's cache can go on showing a page the app has already replaced. */
    private fun windows(displayId: Int): List<AccessibilityWindowInfo> {
        clearCache()
        return windowsOnAllDisplays[displayId].orEmpty().sortedByDescending { it.layer }
    }

    fun appBounds(displayId: Int): Rect? = windows(displayId).firstOrNull {
        it.isFocused && it.type == AccessibilityWindowInfo.TYPE_APPLICATION
    }?.let { Rect().apply { it.getBoundsInScreen(this) } }?.takeUnless { it.isEmpty }

    private fun shown(displayId: Int) = windows(displayId).filter { it.root?.contentDescription != Caption.NAME }

    /** A window whose root is described like this takes touches on the main screen. */
    fun sees(name: String) = windows(Display.DEFAULT_DISPLAY).any { it.root?.contentDescription == name }

    private fun label(info: AccessibilityNodeInfo): String {
        if (info.isPassword) return ""
        val text = info.text?.takeIf { it.isNotBlank() && !info.isShowingHintText }
        val label = (text ?: info.contentDescription ?: info.hintText ?: "").toString()
        return (if ('<' in label) label.replace(TAGS, "") else label).trim()
    }

    fun nodes(displayId: Int, onlyWindow: Int? = null): List<Node> {
        val out = ArrayList<Node>()
        val rect = Rect()
        fun walk(info: AccessibilityNodeInfo, depth: Int, typing: Boolean, web: Boolean, window: Int) {
            if (out.size >= MAX_NODES || depth > MAX_DEPTH || !info.isVisibleToUser) return
            info.getBoundsInScreen(rect)
            val label = label(info)
            val mine = out.size
            val kept = label.isNotBlank() || info.isClickable || info.isEditable || info.isCheckable || info.rangeInfo != null  // the switch of a row has no name of its own
            if (kept) {
                @Suppress("DEPRECATION")  // the call that replaced isChecked is newer than Android 16
                out += Node(
                    label, info.className?.toString()?.substringAfterLast('.').orEmpty(),
                    rect.left, rect.top, rect.right, rect.bottom,
                    info.isClickable, info.isEditable, info.isPassword, typing && info.isFocused, info.packageName?.toString().orEmpty(), web,
                    if (info.isCheckable) info.isChecked else null, info.isSelected, window, mine,
                    dead = !info.isEnabled, level = info.rangeInfo?.takeIf { "Seek" in (info.className ?: "") && it.max > it.min }?.let { ((it.current - it.min) * 100 / (it.max - it.min)).toInt() },
                    filled = info.isEditable && !info.isPassword && !info.isShowingHintText && !info.text.isNullOrBlank(),
                    windowId = info.windowId, viewId = info.viewIdResourceName,
                    selection = if (onlyWindow != null && info.isEditable && info.isFocused && !info.isPassword)
                        info.textSelectionStart to info.textSelectionEnd else null,
                )
            }
            val inPage = web || info.className?.endsWith("WebView") == true
            for (i in 0 until info.childCount) info.getChild(i)?.let { walk(it, depth + 1, typing, inPage, window) }
            if (kept) out[mine] = out[mine].copy(end = out.size - 1)
        }
        shown(displayId).forEachIndexed { i, window ->
            if (onlyWindow != null && (window.id != onlyWindow || !window.isFocused)) return@forEachIndexed
            // The window itself, without a name: it takes touches where it has nothing to read, as a keyboard does.
            val frame = out.size
            window.getBoundsInScreen(rect)
            out += Node("", "Window", rect.left, rect.top, rect.right, rect.bottom, window = i, at = frame)
            // The keys of a keyboard and the bars of the system would be half of what the model has to read.
            if (!fixture(window, rect)) window.root?.let { walk(it, 0, window.isFocused, false, i) }
            out[frame] = out[frame].copy(end = out.size - 1)
        }
        return out
    }

    private fun fixture(window: AccessibilityWindowInfo, at: Rect) = window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
        window.type == AccessibilityWindowInfo.TYPE_SYSTEM && minOf(at.width(), at.height()) * 10 < maxOf(resources.displayMetrics.heightPixels, resources.displayMetrics.widthPixels)

    /**
     * Turns the largest list on the screen by a page, as the list itself does it: at once, and
     * without pressing anything. False at its end. Null when nothing here says that it scrolls up and down.
     */
    fun turn(displayId: Int, down: Boolean, alive: () -> Boolean): Boolean? = list(displayId, down)?.let { (list, act) -> act != null && alive() && list.performAction(act.id) }

    /** Whether anything here says that it scrolls up and down. */
    fun scrolls(displayId: Int): Boolean = list(displayId, true) != null

    fun scrollControl(displayId: Int, action: Action.Scroll, alive: () -> Boolean): Boolean {
        val down = action.direction == Direction.DOWN
        if (action.x == null && (down || action.direction == Direction.UP)) return turn(displayId, down, alive) == true
        val direction = when (action.direction) {
            Direction.LEFT -> AccessibilityAction.ACTION_SCROLL_LEFT
            Direction.RIGHT -> AccessibilityAction.ACTION_SCROLL_RIGHT
            Direction.UP -> AccessibilityAction.ACTION_SCROLL_UP
            Direction.DOWN -> AccessibilityAction.ACTION_SCROLL_DOWN
        }
        val rect = Rect()
        fun find(info: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (!info.isVisibleToUser) return null
            info.getBoundsInScreen(rect)
            if (action.x != null && action.y != null && !rect.contains(action.x, action.y)) return null
            for (i in 0 until info.childCount) info.getChild(i)?.let { find(it) }?.let { return it }
            return info.takeIf { direction in it.actionList }
        }
        val target = windows(displayId).firstOrNull { it.isFocused }?.root?.let(::find) ?: return false
        return alive() && target.performAction(direction.id)
    }

    /** Whether the page goes on below what shows. */
    fun goesOn(displayId: Int): Boolean = list(displayId, true)?.second != null

    private fun list(displayId: Int, down: Boolean): Pair<AccessibilityNodeInfo, AccessibilityAction?>? {
        val rect = Rect()
        var best: AccessibilityNodeInfo? = null
        var area = 0
        fun way(info: AccessibilityNodeInfo, down: Boolean): AccessibilityAction? {
            val can = info.actionList
            (if (down) AccessibilityAction.ACTION_SCROLL_DOWN else AccessibilityAction.ACTION_SCROLL_UP).let { if (it in can) return it }
            // Many lists only know forward and backward. Sideways ones do too.
            val rows = info.collectionInfo
            if (AccessibilityAction.ACTION_SCROLL_RIGHT in can || AccessibilityAction.ACTION_SCROLL_LEFT in can || SIDEWAYS.containsMatchIn(info.className ?: "") ||
                rows != null && rows.rowCount == 1 && rows.columnCount > 1) return null
            return (if (down) AccessibilityAction.ACTION_SCROLL_FORWARD else AccessibilityAction.ACTION_SCROLL_BACKWARD).takeIf { it in can }
        }
        fun look(info: AccessibilityNodeInfo, depth: Int) {
            if (depth > MAX_DEPTH || !info.isVisibleToUser) return
            if (info.isScrollable && (way(info, true) ?: way(info, false)) != null) {
                info.getBoundsInScreen(rect)
                val size = rect.width() * rect.height()
                // Of a list in a scrolling page the one that still can.
                if (best == null || size > area && way(best!!, down) == null || size * 10 > area * 7 && way(info, down) != null) { best = info; area = size }
            }
            for (i in 0 until info.childCount) info.getChild(i)?.let { look(it, depth + 1) }
        }
        windows(displayId).firstOrNull { it.isFocused }?.root?.let { look(it, 0) }
        val list = best ?: return null
        return list to way(list, down)
    }

    /** A window here takes input. A starting app can be read a moment before that, and drops taps until then. */
    fun ready(displayId: Int): Boolean = windows(displayId).any { it.isFocused }

    /** Whose window takes input here. While none says it does, whose app is on top; null for an empty screen. */
    fun front(displayId: Int): String? {
        val all = windows(displayId)
        val window = all.firstOrNull { it.isFocused }
            ?: all.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        return window?.root?.packageName?.toString()
    }

    /** Which app window takes input here, or null while none does. A page opened anew has another one, whatever moves on the old page. */
    fun window(displayId: Int): Int? = windows(displayId).firstOrNull { it.isFocused && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }?.takeIf { it.root != null }?.id

    /** What the window in front calls itself: often the name of the page. */
    fun title(displayId: Int): String? = windows(displayId).firstOrNull { it.isFocused }?.title?.toString()?.trim()?.ifEmpty { null }

    /** Where the keyboard starts on this display, or null when none is up. */
    fun keyboardTop(displayId: Int): Int? = windows(displayId)
        .firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        ?.let { Rect().apply(it::getBoundsInScreen) }?.takeIf { it.height() > 0 }?.top

    /**
     * Only in the window that has the input focus. Every window remembers a
     * focused view of its own: the reply box of a notification that was
     * folded away long ago still claims one, above the app on screen.
     */
    private fun focusedField(displayId: Int): AccessibilityNodeInfo? =
        windows(displayId).filter { it.isFocused }
            .firstNotNullOfOrNull { it.root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }

    /** The field typing would go to, or null when none is known. */
    fun focusedNode(displayId: Int): Node? = nodes(displayId).firstOrNull { it.focused && it.editable }

    fun fieldText(displayId: Int): String? = focusedField(displayId)?.takeIf { !it.isPassword }?.let {
        if (it.isShowingHintText) "" else it.text?.toString().orEmpty()
    }

    // ---------------------------------------------------------------- acting

    /** Fingers as straight strokes, played by the system for as long as `alive` holds. */
    fun gesture(displayId: Int, durationMs: Int, alive: () -> Boolean, vararg lines: FloatArray): Boolean =
        play(displayId, durationMs, alive, lines.map { GestureDescription.StrokeDescription(path(it), 0, durationMs.toLong()) })

    fun doubleTap(displayId: Int, x: Float, y: Float, alive: () -> Boolean): Boolean {
        val point = path(floatArrayOf(x, y, x, y))
        return play(displayId, 200, alive, listOf(0L, 120L).map { GestureDescription.StrokeDescription(point, it, 50) })
    }

    fun drag(displayId: Int, line: FloatArray, durationMs: Int, alive: () -> Boolean): Boolean {
        // One pixel of movement: a finger that rests is only a "down" to the system, and the hold is over at once.
        val x = if (line[0] < 1) line[0] + 1 else line[0] - 1
        val hold = GestureDescription.StrokeDescription(path(floatArrayOf(line[0], line[1], x, line[1])), 0, 650, true)
        val move = path(floatArrayOf(x, line[1], line[2], line[3]))
        return play(displayId, 650, alive, listOf(hold)) &&
            play(displayId, durationMs, alive, listOf(hold.continueStroke(move, 0, durationMs.toLong(), false)))
    }

    private fun path(line: FloatArray) = Path().apply { moveTo(line[0], line[1]); lineTo(line[2], line[3]) }

    private fun play(
        displayId: Int, durationMs: Int, alive: () -> Boolean, strokes: List<GestureDescription.StrokeDescription>,
    ): Boolean {
        if (controlsOnly) return false
        val builder = GestureDescription.Builder().setDisplayId(displayId)
        strokes.forEach(builder::addStroke)
        val done = CountDownLatch(1)
        val ok = AtomicBoolean()
        if (!alive()) return false
        val sent = dispatchGesture(builder.build(), object : GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) { ok.set(true); done.countDown() }
            override fun onCancelled(d: GestureDescription?) = done.countDown()
        }, null)
        val until = SystemClock.uptimeMillis() + durationMs + 3000
        while (sent && SystemClock.uptimeMillis() < until) {
            if (done.await(20, TimeUnit.MILLISECONDS)) return ok.get()
            if (!alive()) {
                cancelGesture(displayId)
                return false
            }
        }
        return false
    }

    /** A new gesture cancels the one in flight; this one touches nothing worth touching. */
    private fun cancelGesture(displayId: Int) {
        val dot = Path().apply { moveTo(0f, 0f) }
        dispatchGesture(
            GestureDescription.Builder().setDisplayId(displayId)
                .addStroke(GestureDescription.StrokeDescription(dot, 0, 1)).build(), null, null,
        )
    }

    /** Presses the element itself, so no window that slid over it can take the tap. */
    fun click(displayId: Int, target: Node, long: Boolean = false, alive: () -> Boolean, exact: Boolean = false): Boolean {
        val rect = Rect()
        fun find(info: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            info.getBoundsInScreen(rect)
            if (rect.left == target.left && rect.top == target.top && rect.right == target.right &&
                rect.bottom == target.bottom && info.className?.endsWith(target.role) == true &&
                info.packageName?.toString() == target.packageName && info.isVisibleToUser &&
                info.viewIdResourceName == target.viewId && label(info) == target.label &&
                info.isClickable == target.clickable && info.isEditable == target.editable && info.isPassword == target.password
            ) return info
            for (i in 0 until info.childCount) info.getChild(i)?.let { child -> find(child)?.let { return it } }
            return null
        }
        var node = shown(displayId).getOrNull(target.window)?.takeIf { it.id == target.windowId }?.root?.let(::find)
        while (node != null && alive()) {
            if (!node.isEnabled) return false
            if (long && node.isLongClickable) return node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
            if (!long && node.isClickable) return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (!long && node.isEditable) return node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            if (exact) return false
            node = node.parent
        }
        return false
    }

    /** Puts text at the cursor of the focused field. */
    fun insertText(displayId: Int, text: String, expected: Node? = null, alive: () -> Boolean = { true }): Boolean {
        val field = focusedField(displayId)?.takeIf { it.isEditable && !it.isPassword } ?: return false
        if (expected != null) {
            val rect = Rect().also(field::getBoundsInScreen)
            if (field.windowId != expected.windowId || field.packageName?.toString() != expected.packageName ||
                field.viewIdResourceName != expected.viewId || label(field) != expected.label ||
                expected.selection != (field.textSelectionStart to field.textSelectionEnd) ||
                rect != Rect(expected.left, expected.top, expected.right, expected.bottom) || !field.isEnabled || !field.isVisibleToUser
            ) return false
        }
        val now = if (field.isShowingHintText) "" else field.text?.toString().orEmpty()
        val a = field.textSelectionStart.takeIf { it in 0..now.length } ?: now.length
        val b = field.textSelectionEnd.takeIf { it in 0..now.length } ?: now.length
        val from = minOf(a, b)
        return alive() && setText(field, now.replaceRange(from, maxOf(a, b), text), from + text.length, alive)
    }

    /** Puts text in the focused field in place of what it holds. */
    fun replaceText(displayId: Int, text: String): Boolean {
        val field = focusedField(displayId)?.takeIf { it.isEditable && !it.isPassword } ?: return false
        return setText(field, text, text.length)
    }

    /** The selection, or the character before the cursor. */
    fun deleteBeforeCursor(displayId: Int): Boolean {
        val field = focusedField(displayId)?.takeIf { it.isEditable && !it.isPassword } ?: return false
        val now = if (field.isShowingHintText) "" else field.text?.toString().orEmpty()
        val a = field.textSelectionStart.takeIf { it in 0..now.length } ?: now.length
        val b = field.textSelectionEnd.takeIf { it in 0..now.length } ?: now.length
        val end = maxOf(a, b)
        if (end == 0) return false
        // Never select a range first: that raises the Cut/Copy bar over whatever is next to the field.
        val start = if (a != b) minOf(a, b) else now.offsetByCodePoints(end, -1)
        return setText(field, now.removeRange(start, end), start)
    }

    fun selectAll(displayId: Int): Boolean {
        val field = focusedField(displayId)?.takeIf { it.isEditable && !it.isPassword } ?: return false
        val end = if (field.isShowingHintText) 0 else field.text?.length ?: 0
        // Android answers "no" when exactly this is selected already.
        if (field.textSelectionStart == 0 && field.textSelectionEnd == end) return true
        return field.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
        })
    }

    /** Copy, cut or paste in the field that has the cursor. */
    fun clipboard(displayId: Int, action: Int): Boolean =
        focusedField(displayId)?.takeIf { !it.isPassword }?.performAction(action) == true

    private fun setText(field: AccessibilityNodeInfo, text: String, cursor: Int, alive: () -> Boolean = { true }): Boolean {
        val set = field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        })
        if (set && alive()) field.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor)
        })
        return set
    }

    fun enter(displayId: Int): Boolean =
        focusedField(displayId)?.performAction(AccessibilityAction.ACTION_IME_ENTER.id) == true

    /** The system's own screenshot, no recording dialog. The platform allows about three a second, so one too early waits. */
    fun screenshot(displayId: Int): Bitmap? {
        repeat(5) {
            val (picture, error) = shoot(displayId)
            if (error != ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) return picture
            SystemClock.sleep(100)
        }
        return null
    }

    private fun shoot(displayId: Int): Pair<Bitmap?, Int> {
        var error = 0
        val done = CountDownLatch(1)
        val result = AtomicReference<Bitmap?>()
        takeScreenshot(displayId, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(shot: ScreenshotResult) {
                shot.hardwareBuffer.use { buffer ->
                    result.set(Bitmap.wrapHardwareBuffer(buffer, shot.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false))
                }
                done.countDown()
            }
            override fun onFailure(errorCode: Int) { error = errorCode; done.countDown() }
        })
        done.await(3, TimeUnit.SECONDS)
        return result.get() to error
    }

    companion object {
        private const val MAX_NODES = 1500
        private const val MAX_DEPTH = 60

        private val SIDEWAYS = Regex("Horizontal|ViewPager")

        /** Some apps leave the markup of a text in what they tell accessibility. */
        private val TAGS = Regex("</?[a-zA-Z][^<>]*>")
        private val mutable = MutableStateFlow<HandsService?>(null)
        val service: StateFlow<HandsService?> = mutable
    }
}
