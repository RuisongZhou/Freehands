package dev.freehands.live

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.freehands.R
import dev.freehands.access.HandsService
import dev.freehands.control.Hands
import dev.freehands.draw.Veil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * What the user said and what is being done about it, over whatever app is in
 * front. A press on the sentence stops the work and opens it for correction.
 *
 * The model must not meet it: it is in no picture and no list of controls, and
 * it lets the model's own touches through. Everything here is on the main thread
 * unless it says otherwise.
 */
@SuppressLint("StaticFieldLeak")  // views of the accessibility service, dropped when they go
object Caption {
    /** How [HandsService] knows these windows, to leave them out. */
    const val NAME = "Freehands 悬浮条"
    private const val EMPTY = "点这里输入，或打开麦克风说话"

    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Context
    private var bar: Bar? = null
    private var editor: Editor? = null
    private var home = false

    /** Where it is, for touches that must pass; null when it is not there. Read from any thread. */
    @Volatile private var place: Rect? = null

    /** What a corrected sentence goes to; null means it was left as it was. Tests put their own here. */
    @Volatile var submit: (String?) -> Unit = LiveSession::release

    fun watch(context: Context, scope: CoroutineScope) {
        app = context
        context.registerReceiver(
            object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) = refresh() },
            IntentFilter().apply { addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT) },
            Context.RECEIVER_NOT_EXPORTED,
        )
        scope.launch(Dispatchers.Main) {
            combine(LiveSession.state, LiveSession.microphone, LiveSession.lines, LiveSession.heard, LiveSession.hearing, HandsService.service) { }
                .collect { refresh() }
        }
    }

    /** Freehands' own screen shows the same and more. */
    fun home(front: Boolean) {
        home = front
        refresh()
    }

    private fun refresh() {
        val service = HandsService.service.value
        val on = service != null && LiveSession.state.value != LiveState.OFF && !app.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        if (!on) closeEditor()
        editor?.fill(LiveSession.heard.value.orEmpty())
        if (!on || home || editor != null) {
            bar?.remove()
            bar = null
            place = null
            return
        }
        runCatching { (bar ?: Bar(windowContext(service!!)).also { bar = it; it.add() }).show() }.onFailure { Log.w("Freehands", "caption", it) }
    }

    private fun windowContext(service: HandsService): Context {
        val display = service.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        return service.createDisplayContext(display).createWindowContext(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null)
    }

    private fun edit() {
        val service = HandsService.service.value ?: return
        LiveSession.hold()
        val said = LiveSession.heard.value.orEmpty()
        editor = Editor(windowContext(service), said) { text ->
            closeEditor()
            submit(text)
            refresh()
        }
        refresh()
        runCatching { editor!!.add() }.onFailure { Log.w("Freehands", "caption editor", it); editor = null; submit(null); refresh() }
    }

    private fun closeEditor() {
        editor?.remove()
        editor = null
    }

    // --------------------------------------------------------- any thread

    /** Runs a touch that starts at these points, with the bar out of its way if it lies there. */
    fun <T> aside(points: FloatArray, touch: () -> T): T {
        val here = place
        if (here == null || points.toList().chunked(2).none { (x, y) -> here.contains(x.toInt(), y.toInt()) }) return touch()
        main.post { bar?.through(true) }
        // The system leaves windows out of this list once they take no touches.
        val until = SystemClock.uptimeMillis() + 400
        do SystemClock.sleep(20) while (HandsService.service.value?.sees(NAME) == true && SystemClock.uptimeMillis() < until)
        try {
            return touch()
        } finally {
            main.post { bar?.through(false) }
        }
    }

    /** For tests. */
    val at: Rect? get() = place
    val editing: Boolean get() = editor != null

    // ------------------------------------------------------------- the bar

    private fun status(): String {
        val last = LiveSession.lines.value.lastOrNull().orEmpty()
        return when {
            LiveSession.state.value == LiveState.CONNECTING -> "正在连接…"
            LiveSession.hearing.value -> "正在听…"
            LiveSession.heard.value == null -> "正在识别…"
            LiveSession.state.value == LiveState.WORKING -> if (last.startsWith("你：")) "正在想怎么做…" else last.removePrefix("Freehands：")
            last.isEmpty() || last.startsWith("你：") -> "点这句话可以修改"
            else -> last.removePrefix("Freehands：")
        }
    }

    private fun Context.dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    private fun top(windows: WindowManager) = windows.currentWindowMetrics.windowInsets
        .getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()).top

    private fun width(context: Context, windows: WindowManager) =
        minOf(windows.currentWindowMetrics.bounds.width() - context.dp(16), context.dp(440))

    private fun round(color: Int, radius: Float) = GradientDrawable().apply { setColor(color); cornerRadius = radius }

    /**
     * Its views live in the window, for touches and for screen readers, and are
     * drawn on a surface of their own: only a surface can be kept out of captures.
     */
    @SuppressLint("ViewConstructor", "ClickableViewAccessibility")
    private class Bar(context: Context) : FrameLayout(context), SurfaceHolder.Callback {
        private val windows = context.getSystemService(WindowManager::class.java)
        private val saved = app.getSharedPreferences("caption", Context.MODE_PRIVATE)
        private var folded = saved.getBoolean("folded", false)
        private val surface = SurfaceView(context)
        private var hidden = false  // from captures
        private val said = text(15f, Color.WHITE, 2)
        private val doing = text(12f, 0xFFB8C4C2.toInt(), 1)
        private val mic = button("", 40) { LiveSession.listen(!LiveSession.microphone.value) }
        private val open = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(16), 0, context.dp(6), 0)
            background = round(PANEL, context.dp(20).toFloat())
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                addView(said)
                addView(doing)
                contentDescription = "修改刚才说的话"
                setOnClickListener { edit() }
            }, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            addView(mic)
            addView(button("停止", 40, R.drawable.ic_stop) { Hands.stop("悬浮条上的停止按钮") })
            addView(button("收起", 32, R.drawable.ic_fold) { fold(true) })
        }
        private val chip = ImageView(context).apply {
            setImageResource(R.drawable.ic_hand)
            setPadding(context.dp(8), context.dp(8), context.dp(8), context.dp(8))
            contentDescription = "展开"
            setOnClickListener { fold(false) }
        }
        private val content = FrameLayout(context).apply { addView(open, LayoutParams(MATCH_PARENT, MATCH_PARENT)); addView(chip, LayoutParams(MATCH_PARENT, MATCH_PARENT)) }
        private val params = WindowManager.LayoutParams(
            0, 0, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
            title = NAME
        }

        init {
            contentDescription = NAME
            surface.setZOrderOnTop(true)
            surface.holder.setFormat(PixelFormat.TRANSLUCENT)
            surface.holder.addCallback(this)
            surface.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            addView(surface, LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(content, LayoutParams(MATCH_PARENT, MATCH_PARENT))
            viewTreeObserver.addOnPreDrawListener { paint(); true }
        }

        fun add() {
            arrange()
            windows.addView(this, params)
        }

        fun remove() {
            runCatching { windows.removeViewImmediate(this) }
        }

        fun show() {
            val heard = LiveSession.heard.value
            put(said, if (heard.isNullOrEmpty()) (if (heard == null) "…" else EMPTY) else heard)
            put(doing, status())
            val talking = LiveSession.microphone.value
            mic.setImageResource(if (talking) R.drawable.ic_mic else R.drawable.ic_mic_off)
            mic.background = round(if (talking) ACCENT else 0, context.dp(20).toFloat())
            mic.contentDescription = if (talking) "关麦克风" else "开麦克风"
            chip.background = round(if (LiveSession.state.value == LiveState.WORKING) ACCENT else PANEL, context.dp(22).toFloat())
        }

        fun through(on: Boolean) {
            val flag = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            params.flags = if (on) params.flags or flag else params.flags and flag.inv()
            runCatching { windows.updateViewLayout(this, params) }
        }

        private fun fold(on: Boolean) {
            folded = on
            saved.edit().putBoolean("folded", on).apply()
            move()
        }

        private fun move() {
            arrange()
            runCatching { windows.updateViewLayout(this, params) }
        }

        /** Size and place, always wholly on the screen. */
        private fun arrange() {
            open.visibility = if (folded) GONE else VISIBLE
            chip.visibility = if (folded) VISIBLE else GONE
            val metrics = windows.currentWindowMetrics
            val screen = metrics.bounds
            val first = top(windows) + context.dp(6)
            params.width = if (folded) context.dp(44) else width(context, windows)
            params.height = if (folded) context.dp(44) else context.dp(72)
            val centre = (screen.width() - params.width) / 2
            params.x = if (folded) {
                val gestures = metrics.windowInsets.getInsets(WindowInsets.Type.systemGestures())
                val left = maxOf(context.dp(8), gestures.left).coerceAtMost(centre)
                val right = screen.width() - params.width - maxOf(context.dp(8), gestures.right)
                saved.getInt("x", screen.width()).coerceIn(left, maxOf(left, right))
            } else centre
            params.y = saved.getInt("y", first).coerceIn(first, maxOf(first, screen.height() - params.height - context.dp(24)))
            place = Rect(params.x, params.y, params.x + params.width, params.y + params.height)
        }

        override fun onConfigurationChanged(newConfig: Configuration) {
            super.onConfigurationChanged(newConfig)
            post { if (isAttachedToWindow) move() }
        }

        // Dragging it anywhere on itself moves it.
        private var from = FloatArray(4)
        private val slop = ViewConfiguration.get(context).scaledTouchSlop

        override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_DOWN) from = floatArrayOf(e.rawX, e.rawY, params.x.toFloat(), params.y.toFloat())
            return e.actionMasked == MotionEvent.ACTION_MOVE && (abs(e.rawY - from[1]) > slop || folded && abs(e.rawX - from[0]) > slop)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_MOVE) {
                saved.edit().apply {
                    putInt("y", (from[3] + e.rawY - from[1]).toInt())
                    if (folded) putInt("x", (from[2] + e.rawX - from[0]).toInt())
                }.apply()
                move()
            }
            return true
        }

        // ------------------------------------------------------- its picture

        override fun drawChild(canvas: Canvas, child: View, time: Long) = if (child === content) false else super.drawChild(canvas, child, time)

        private fun paint() {
            if (!hidden || !surface.holder.surface.isValid) return
            val canvas = surface.holder.lockCanvas() ?: return
            try {
                canvas.drawColor(0, PorterDuff.Mode.CLEAR)
                content.draw(canvas)
            } finally {
                surface.holder.unlockCanvasAndPost(canvas)
            }
        }

        override fun surfaceCreated(holder: SurfaceHolder) {
            thread(name = "freehands-caption") {
                Veil.cover(surface)  // nothing is painted before this, so no picture ever has it
                post { hidden = true; paint() }
            }
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = paint()

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            hidden = false
            Veil.uncover(surface)
        }

        private fun put(view: TextView, text: String) {
            if (view.text.toString() != text) view.text = text
        }

        private fun text(size: Float, color: Int, lines: Int) = TextView(context).apply {
            textSize = size
            setTextColor(color)
            maxLines = lines
            ellipsize = TextUtils.TruncateAt.END
        }

        private fun button(label: String, side: Int, icon: Int = 0, press: () -> Unit) = ImageView(context).apply {
            if (icon != 0) setImageResource(icon)
            contentDescription = label
            scaleType = ImageView.ScaleType.CENTER
            layoutParams = LinearLayout.LayoutParams(context.dp(side), context.dp(40))
            setOnClickListener { press() }
        }
    }

    // ---------------------------------------------------------- correcting

    /** At the top of the screen, where no keyboard reaches. The session waits while it is open. */
    @SuppressLint("ViewConstructor")
    private class Editor(context: Context, private val before: String, private val done: (String?) -> Unit) : LinearLayout(context) {
        private val windows = context.getSystemService(WindowManager::class.java)
        private val field = EditText(context).apply {
            setText(before)
            setSelection(before.length)
            hint = "要做什么"
            textSize = 16f
            // One paragraph that wraps, with "send" on the keyboard and not a new line.
            inputType = EditorInfo.TYPE_CLASS_TEXT
            setHorizontallyScrolling(false)
            maxLines = 5
            setTextColor(Color.WHITE)
            setHintTextColor(0xFF8A9693.toInt())
            background = round(0xFF2A3233.toInt(), context.dp(12).toFloat())
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, action, _ -> (action == EditorInfo.IME_ACTION_SEND).also { if (it) send() } }
        }

        init {
            contentDescription = NAME
            orientation = VERTICAL
            setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(6))
            background = round(PANEL, context.dp(20).toFloat())
            addView(TextView(context).apply { text = "已停下，改好后发送"; textSize = 12f; setTextColor(0xFFB8C4C2.toInt()); setPadding(0, 0, 0, context.dp(8)) })
            addView(field, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(LinearLayout(context).apply {
                gravity = Gravity.END
                addView(press("取消", 0xFFB8C4C2.toInt()) { done(null) })
                addView(press("发送", ACCENT) { send() })
            }, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        fun add() {
            windows.addView(this, WindowManager.LayoutParams(
                width(context, windows), WRAP_CONTENT, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = top(windows) + context.dp(6)
                fitInsetsTypes = 0
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
                title = NAME
            })
            field.requestFocus()
        }

        fun remove() {
            context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(windowToken, 0)
            runCatching { windows.removeViewImmediate(this) }
        }

        /** The words were still being recognised when it opened. */
        fun fill(text: String) {
            if (before.isEmpty() && field.text.isEmpty() && text.isNotEmpty()) { field.setText(text); field.setSelection(text.length) }
        }

        private fun send() {
            val text = field.text.toString().trim()
            if (text.isNotEmpty()) done(text)
        }

        override fun onWindowFocusChanged(focused: Boolean) {
            super.onWindowFocusChanged(focused)
            if (focused) field.post { context.getSystemService(InputMethodManager::class.java).showSoftInput(field, 0) }
        }

        override fun dispatchKeyEvent(e: KeyEvent): Boolean {
            if (e.keyCode != KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(e)
            if (e.action == KeyEvent.ACTION_UP) done(null)
            return true
        }

        private fun press(label: String, color: Int, go: () -> Unit) = TextView(context).apply {
            text = label
            textSize = 15f
            setTextColor(color)
            gravity = Gravity.CENTER
            minWidth = context.dp(64)
            minHeight = context.dp(44)
            setOnClickListener { go() }
        }
    }

    private const val PANEL = 0xF2161B1C.toInt()
    private const val ACCENT = 0xFF1DB89D.toInt()
}
