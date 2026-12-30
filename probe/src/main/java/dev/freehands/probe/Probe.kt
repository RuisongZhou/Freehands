package dev.freehands.probe

import android.app.Activity
import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.ConcurrentHashMap

/** What the target app itself saw. Nothing here is reported by Freehands. */
object State {
    val values = ConcurrentHashMap<String, String>()
    fun add(name: String) = values.merge(name, "1") { a, _ -> (a.toInt() + 1).toString() }
    fun reset() {
        values.keys.removeAll { it != "display" && it != "alive" }
    }
}

/** A plain screen with one of everything Freehands should be able to work. */
class ProbeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        shown = java.lang.ref.WeakReference(this)
        State.values["display"] = display!!.displayId.toString()
        State.values["alive"] = "1"
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 0, 40, 0) }
        fun button(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            setOnClickListener { onClick() }
        }.also { column.addView(it) }

        val count = TextView(this).apply { text = "计数 0" }
        val first = button("点我") { State.add("taps"); count.text = "计数 ${State.values["taps"]}" }
        column.addView(count)
        button("长按我") { State.add("shortOnLong") }.setOnLongClickListener { State.add("longs"); true }
        column.addView(EditText(this).apply {
            hint = "输入框"
            setSingleLine()
            addTextChangedListener(object : android.text.TextWatcher {
                override fun afterTextChanged(s: android.text.Editable) { State.values["text"] = s.toString() }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            })
            // A hardware Enter reports both its down and its up here.
            setOnEditorActionListener { _, _, event ->
                if (event == null || event.action == KeyEvent.ACTION_DOWN) State.add("enters")
                true
            }
        })
        column.addView(EditText(this).apply {
            hint = "密码"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            addTextChangedListener(object : android.text.TextWatcher {
                override fun afterTextChanged(s: android.text.Editable) { State.values["passwordLength"] = s.length.toString() }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            })
        })
        button("立即支付") { State.add("pays") }
        button("受保护页面") {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            State.values["secure"] = "1"
        }
        repeat(60) { row ->
            column.addView(TextView(this).apply { text = "第 ${row + 1} 行"; textSize = 20f; setPadding(0, 24, 0, 24) })
        }
        val scroll = object : ScrollView(this) {
            val scale = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                var total = 1f
                override fun onScale(d: ScaleGestureDetector): Boolean {
                    total *= d.scaleFactor
                    State.values["scale"] = total.toString()
                    return true
                }
            })
            override fun dispatchTouchEvent(e: MotionEvent): Boolean {
                scale.onTouchEvent(e)
                if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                    State.add("downs")
                    val at = IntArray(2).also(first::getLocationOnScreen)
                    State.values["lastDown"] = "${e.rawX.toInt()},${e.rawY.toInt()} 按钮顶部 ${at[1]} 高 ${first.height}"
                }
                if (e.actionMasked == MotionEvent.ACTION_CANCEL) State.add("cancels")
                return super.dispatchTouchEvent(e)
            }
        }
        scroll.setOnScrollChangeListener { _: View, _: Int, y: Int, _: Int, _: Int -> State.values["scrollY"] = y.toString() }
        scroll.addView(column)
        val content = FrameLayout(this)
        val tabs = LinearLayout(this)
        val pages = listOf<Pair<String, () -> View>>(
            "基本" to { scroll }, "控件" to { controlsPage(this) }, "图片" to { picturesPage(this) },
            "视频" to { Player(this) }, "拖放" to { dragPage(this) }, "行程" to { tripPage(this) },
            "自绘" to { DrawnPage(this) { tabs.visibility = View.GONE } },
        )
        for ((name, make) in pages) tabs.addView(Button(this).apply {
            text = name
            setOnClickListener { content.removeAllViews(); content.addView(make()); State.values["page"] = name }
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        rows = { content.removeAllViews(); content.addView(rowsPage(this)); State.values["page"] = "长页" }
        content.addView(scroll)
        val screen = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(tabs)
            addView(content, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        screen.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(screen)
        onBackInvokedDispatcher.registerOnBackInvokedCallback(0) { State.add("backs") }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        State.values["windowFocused"] = hasFocus.toString()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_UP) State.values["lastKey"] = event.keyCode.toString()
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        State.values["alive"] = "0"
        super.onDestroy()
    }

    /** Shows the long page. It has no tab: with one more the names of the others would wrap. */
    var rows: () -> Unit = {}

    companion object { @Volatile var shown: java.lang.ref.WeakReference<ProbeActivity>? = null }
}

class StateProvider : ContentProvider() {
    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method == "reset") State.reset()
        // A fresh start where nobody may force-stop it.
        if (method == "quit") ProbeActivity.shown?.get()?.let { it.runOnUiThread { it.finishAndRemoveTask() } }
        if (method == "rows") ProbeActivity.shown?.get()?.let { it.runOnUiThread { it.rows() } }
        return Bundle().apply { State.values.forEach { (k, v) -> putString(k, v) } }
    }
    override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?) =
        MatrixCursor(arrayOf("name", "value")).apply { State.values.toSortedMap().forEach { (k, v) -> addRow(arrayOf(k, v)) } }
    override fun getType(uri: Uri) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
}
