package dev.freehands.probe

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView

internal fun Context.column(build: LinearLayout.() -> Unit) = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(40, 0, 40, 0)
    build()
}

internal fun LinearLayout.button(label: String, onClick: (Button) -> Unit) = Button(context).apply {
    text = label
    isAllCaps = false
    setOnClickListener { onClick(this) }
}.also { addView(it) }

/** Switch, dropdown, slider, dialog, and a row that scrolls sideways. */
internal fun controlsPage(activity: Activity): View = activity.column {
    addView(Switch(activity).apply {
        text = "会员价"
        setOnCheckedChangeListener { _, on -> State.values["switch"] = on.toString() }
    })
    addView(Spinner(activity).apply {
        contentDescription = "规格"
        minimumHeight = 120
        adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, listOf("小份", "大份", "特大份"))
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>, v: View?, position: Int, id: Long) { State.values["size"] = p.getItemAtPosition(position).toString() }
            override fun onNothingSelected(p: AdapterView<*>?) = Unit
        }
    })
    addView(activity.slider("数量", 100) { value, _ -> State.values["slider"] = value.toString() })
    button("弹出对话框") {
        AlertDialog.Builder(activity).setTitle("配送说明").setMessage("预计 30 分钟送达")
            .setPositiveButton("知道了") { _, _ -> State.values["dialog"] = "closed" }.show()
    }
    // As apps with controls of their own do: "clicked" to accessibility, and nothing happens. Boxes around it say they can be pressed too.
    addView(object : TextView(activity) {
        init { text = "只认手指"; textSize = 20f; setPadding(40, 30, 40, 30); isClickable = true }
        override fun performClick() = true
        override fun onTouchEvent(e: MotionEvent): Boolean { if (e.actionMasked == MotionEvent.ACTION_UP) State.add("fingers"); return true }
    }.let { word -> (1..12).fold(word as View) { inner, _ -> FrameLayout(activity).apply { isClickable = true; addView(inner) } } })
    val row = LinearLayout(activity)
    repeat(20) { i -> row.addView(TextView(activity).apply { text = "分类 ${i + 1}"; textSize = 20f; setPadding(40, 60, 40, 60) }) }
    addView(HorizontalScrollView(activity).apply {
        contentDescription = "分类栏"
        addView(row)
        setOnScrollChangeListener { _, x, _, _, _ -> State.values["scrollX"] = x.toString() }
    })
    button("横屏") { activity.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
}

/**
 * Like the system's settings: a page longer than the screen, of rows with a title, a line below it, and a switch at
 * the end that has no name and cannot be pressed itself. And a button that greys out once there is no more to add.
 */
internal fun rowsPage(activity: Activity): View = android.widget.ScrollView(activity).apply {
    addView(activity.column {
        fun words(text: String, size: Float) = TextView(activity).apply { this.text = text; textSize = size }
        fun row(name: String, about: String, on: Boolean?) = addView(LinearLayout(activity).apply {
            setPadding(0, 40, 0, 40)
            addView(activity.column { addView(words(name, 18f)); addView(words(about, 13f)) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            val switch = on?.let { Switch(activity).apply { isChecked = it; isClickable = false; isFocusable = false }.also(::addView) }
            setOnClickListener { switch?.toggle(); State.values["row $name"] = switch?.isChecked?.toString() ?: "pressed" }
        })
        addView(words("长页", 24f))
        var more = 0
        button("加一档") { it.isEnabled = ++more < 3; State.values["more"] = "$more" }
        // As beside the field of a texting app: once there is something to send, the button comes to lie over an icon without a name.
        val over = Button(activity).apply { text = "寄出"; isAllCaps = false; visibility = View.INVISIBLE; setOnClickListener { State.add("over") } }
        button("写好了") { over.visibility = View.VISIBLE }
        addView(FrameLayout(activity).apply {
            addView(android.widget.ImageView(activity).apply { setBackgroundColor(Color.LTGRAY); setOnClickListener { State.add("under") } }, FrameLayout.LayoutParams(300, 150))
            addView(over, FrameLayout.LayoutParams(300, 150))
        })
        row("夜间免打扰", "晚上不响铃", false)
        row("锁屏显示", "显示所有通知", true)
        repeat(30) { row("项目 ${it + 1}", "说明 ${it + 1}", null) }
        row("最后的开关", "在这一页的最下面", true)
    })
}

private fun Context.slider(name: String, max: Int, onUser: (Int, SeekBar) -> Unit) = SeekBar(this).apply {
    contentDescription = name
    this.max = max
    setPadding(60, 50, 60, 50)
    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(s: SeekBar, value: Int, user: Boolean) { if (user) onUser(value, s) }
        override fun onStartTrackingTouch(s: SeekBar?) = Unit
        override fun onStopTrackingTouch(s: SeekBar?) = Unit
    })
}

/**
 * Like a map app: terms that come up late the first time, and a way out that
 * asks once more, and gives up on it when nobody answers.
 */
internal fun tripPage(activity: Activity): View = activity.column {
    val page = this
    State.values["trip"] = "off"
    var agreed = false
    fun words(text: String, size: Float = 18f) = addView(TextView(activity).apply { this.text = text; textSize = size; setPadding(0, 30, 0, 30) })
    fun pair(yes: String, no: String, onNo: () -> Unit, onYes: () -> Unit) = addView(LinearLayout(activity).apply {
        for ((label, go) in listOf(yes to onYes, no to onNo)) addView(Button(activity).apply { text = label; setOnClickListener { go() } }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    })
    lateinit var plan: () -> Unit
    fun trip() {
        State.values["trip"] = "on"
        page.removeAllViews()
        words("148 米后右转，进入灯塔路", 26f); words("剩余 12 公里，22:14 到达")
        fun bar() { button("退出按钮") { shut ->
            page.removeView(shut)
            val late = Runnable { page.removeViewAt(page.childCount - 1); bar() }
            page.postDelayed(late, 8000)
            pair("退出导航", "取消", { page.removeCallbacks(late); late.run() }) { page.removeCallbacks(late); State.values["trip"] = "off"; plan() }
        } }
        bar()
    }
    plan = {
        page.removeAllViews()
        words("我的位置 → 海边公园", 24f); words("驾车 25 分钟，12 公里")
        button("开始导航") {
            if (agreed) trip() else page.postDelayed({
                page.removeAllViews()
                words("驾车导航使用提示", 24f); words("使用导航时，会用到你的位置。请阅读并同意后继续。")
                button("同意") { agreed = true; trip() }
                button("取消") { plan() }
            }, 1500)
        }
        button("收藏路线") { State.add("kept") }
    }
    plan()
}

/**
 * A page that draws everything itself, as games and some shops do: to accessibility it is one empty frame. The first
 * screen keeps the tabs above it, the second (`alone`) leaves nothing at all that has a name.
 */
internal class DrawnPage(activity: Activity, private val alone: () -> Unit) : View(activity) {
    private val d = resources.displayMetrics.density
    private val pen = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val spots = ArrayList<Pair<RectF, () -> Unit>>()
    private var night = false
    private var alerts = false
    private var menu = false
    private val counts = intArrayOf(0, 0)

    init { tell() }

    private fun tell() {
        State.values["night"] = night.toString(); State.values["alerts"] = alerts.toString(); State.values["menu"] = menu.toString()
        State.values["beef"] = counts[0].toString(); State.values["chicken"] = counts[1].toString()
    }

    private fun Canvas.words(text: String, x: Float, y: Float, size: Float = 18f, color: Int = Color.BLACK) {
        pen.color = color; pen.textSize = size * d; drawText(text, x * d, y * d, pen)
    }

    private fun Canvas.box(l: Float, t: Float, r: Float, b: Float, color: Int, round: Float = 8f, tap: (() -> Unit)? = null) {
        val at = RectF(l * d, t * d, r * d, b * d)
        pen.color = color; drawRoundRect(at, round * d, round * d, pen)
        if (tap != null) spots += at to tap
    }

    override fun onDraw(canvas: Canvas) {
        spots.clear()
        canvas.drawColor(Color.WHITE)
        val wide = width / d
        if (!menu) {
            fun row(y: Float, name: String, on: Boolean, flip: () -> Unit) {
                canvas.words(name, 24f, y + 26)
                canvas.box(wide - 84, y + 4, wide - 28, y + 34, if (on) 0xFF1B8A5A.toInt() else 0xFFBBBBBB.toInt(), 15f, flip)
                canvas.box(if (on) wide - 56 else wide - 82, y + 6, if (on) wide - 30 else wide - 56, y + 32, Color.WHITE, 13f)
            }
            canvas.words("设置", 24f, 50f, 26f)
            row(90f, "消息提醒", alerts) { alerts = !alerts }
            row(150f, "夜间模式", night) { night = !night; State.add("flips") }
            canvas.box(24f, 230f, wide - 24, 280f, 0xFF2D6CDF.toInt()) { menu = true; alone() }
            canvas.words("开始点单", wide / 2 - 36, 262f, 18f, Color.WHITE)
            canvas.box(24f, 300f, wide - 24, 350f, 0xFFEEEEEE.toInt()) { State.add("coupons") }  // answers nothing
            canvas.words("领优惠券", wide / 2 - 36, 332f)
            return
        }
        canvas.words("点单", 24f, 70f, 26f)
        for ((i, dish) in listOf("牛肉饭  ¥18", "鸡腿饭  ¥16").withIndex()) {
            val y = 120f + i * 90
            canvas.words(dish, 24f, y + 30)
            canvas.box(wide - 150, y, wide - 110, y + 40, 0xFFEEEEEE.toInt()) { if (counts[i] > 0) counts[i]-- }
            canvas.words("−", wide - 136, y + 28, 22f)
            canvas.words("${counts[i]}", wide - 94, y + 28)
            canvas.box(wide - 68, y, wide - 28, y + 40, 0xFFFFC83D.toInt()) { counts[i]++ }
            canvas.words("+", wide - 55, y + 28, 22f)
        }
        canvas.words("合计 ¥${counts[0] * 18 + counts[1] * 16}", 24f, height / d - 60, 22f)
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_UP) { spots.firstOrNull { it.first.contains(e.x, e.y) }?.second?.invoke(); tell(); invalidate() }
        return true
    }
}

/** An album: swipe between pictures, double tap or pinch to zoom, hold for a menu. */
internal fun picturesPage(activity: Activity): View = activity.column {
    val album = Album(activity)
    button("粘贴图片") {
        val uri = activity.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.uri
        val picture = uri?.let { u -> activity.contentResolver.openInputStream(u)?.use(BitmapFactory::decodeStream) }
        State.values["pasted"] = if (picture == null) "none" else "${picture.width}x${picture.height}"
        if (picture != null) album.show(picture)
    }
    addView(album, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
}

private class Album(private val activity: Activity) : View(activity) {
    private val pictures = listOf(R.raw.pic1, R.raw.pic2, R.raw.pic3)
        .map { resources.openRawResource(it).use(BitmapFactory::decodeStream) }.toMutableList<Bitmap>()
    private var index = 0
    private var zoom = 1f
    private var single = false

    init {
        report()
    }

    fun show(picture: Bitmap) {
        pictures += picture
        index = pictures.lastIndex
        zoom = 1f
        report()
    }

    private fun report() {
        contentDescription = "图片 ${index + 1}/${pictures.size}"
        State.values["picture"] = "${index + 1}"
        State.values["pictureZoom"] = zoom.toString()
        invalidate()
    }

    private val taps = GestureDetector(activity, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onDoubleTap(e: MotionEvent): Boolean { zoom = if (zoom > 1f) 1f else 2f; report(); return true }
        override fun onFling(a: MotionEvent?, b: MotionEvent, vx: Float, vy: Float): Boolean {
            if (zoom > 1f || kotlin.math.abs(vx) < kotlin.math.abs(vy)) return false
            index = (index + if (vx < 0) 1 else -1).coerceIn(0, pictures.lastIndex)
            report()
            return true
        }
        override fun onLongPress(e: MotionEvent) {
            AlertDialog.Builder(activity).setItems(arrayOf("保存到相册", "转发给朋友")) { _, which -> State.values["pictureMenu"] = "$which" }.show()
        }
    })
    private val pinch = ScaleGestureDetector(activity, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean { zoom = (zoom * d.scaleFactor).coerceIn(1f, 5f); report(); return true }
    })

    override fun onTouchEvent(e: MotionEvent): Boolean {
        pinch.onTouchEvent(e)
        if (e.actionMasked == MotionEvent.ACTION_DOWN) single = true
        if (e.pointerCount > 1 && single) {
            single = false
            taps.onTouchEvent(MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL })
        }
        if (single) taps.onTouchEvent(e)
        return true
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        val picture = pictures[index]
        val scale = minOf(width / picture.width.toFloat(), height / picture.height.toFloat()) * zoom
        val (w, h) = picture.width * scale to picture.height * scale
        canvas.drawBitmap(picture, null, RectF((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2), null)
    }
}

/** A player with the usual controls, and a media session like any music or video app. */
internal class Player(private val activity: Activity) : FrameLayout(activity), TextureView.SurfaceTextureListener {
    private val player = MediaPlayer.create(activity, R.raw.clip)
    private val session = MediaSession(activity, "probe")
    private val texture = TextureView(activity).apply { contentDescription = "视频画面"; surfaceTextureListener = this@Player }
    private lateinit var toggle: Button
    private val seek = activity.slider("播放进度", player.duration) { value, _ -> player.seekTo(value.toLong(), MediaPlayer.SEEK_CLOSEST) }
    private val controls = activity.column {
        toggle = button("播放") { play(!player.isPlaying) }
        addView(seek)
        button("全屏") {
            val full = State.values["fullscreen"] != "true"
            State.values["fullscreen"] = full.toString()
            it.text = if (full) "退出全屏" else "全屏"
            texture.layoutParams = LayoutParams(MATCH_PARENT, if (full) MATCH_PARENT else 600, Gravity.TOP)
        }
    }
    private val tick = object : Runnable {
        override fun run() {
            report()
            postDelayed(this, 100)
        }
    }

    init {
        addView(texture, LayoutParams(MATCH_PARENT, 600, Gravity.TOP))
        addView(controls, LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        player.setOnCompletionListener { play(false) }
        player.setOnSeekCompleteListener { report() }
        session.setMetadata(MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, "测试视频").putLong(MediaMetadata.METADATA_KEY_DURATION, player.duration.toLong()).build())
        session.setCallback(object : MediaSession.Callback() {
            override fun onPlay() = play(true)
            override fun onPause() = play(false)
            override fun onSeekTo(position: Long) = player.seekTo(position, MediaPlayer.SEEK_CLOSEST)
        })
        session.isActive = true
        tick.run()
    }

    private fun play(on: Boolean) {
        if (on) player.start() else if (player.isPlaying) player.pause()
        toggle.text = if (on) "暂停" else "播放"
        report()
    }

    private fun report() {
        State.values["playing"] = player.isPlaying.toString()
        State.values["position"] = player.currentPosition.toString()
        if (!seek.isPressed) seek.progress = player.currentPosition
        session.setPlaybackState(
            PlaybackState.Builder().setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_SEEK_TO)
                .setState(if (player.isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, player.currentPosition.toLong(), if (player.isPlaying) 1f else 0f).build(),
        )
    }

    override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) = player.setSurface(Surface(t))
    override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) = Unit
    override fun onSurfaceTextureDestroyed(t: SurfaceTexture) = true
    override fun onSurfaceTextureUpdated(t: SurfaceTexture) = Unit

    override fun onDetachedFromWindow() {
        removeCallbacks(tick)
        session.release()
        player.release()
        super.onDetachedFromWindow()
    }
}

/** Hold the block until it lifts, then drop it on the target, as when sorting a list. */
internal fun dragPage(activity: Activity): View = FrameLayout(activity).apply {
    val target = TextView(activity).apply { text = "放到这里"; gravity = Gravity.CENTER; setBackgroundColor(Color.LTGRAY) }
    val block = TextView(activity).apply { text = "方块"; gravity = Gravity.CENTER; setBackgroundColor(Color.CYAN) }
    addView(target, FrameLayout.LayoutParams(400, 400, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = 200 })
    addView(block, FrameLayout.LayoutParams(260, 260, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = 100 })
    var lifted = false
    block.setOnLongClickListener { lifted = true; State.add("lifts"); true }
    block.setOnTouchListener { v, e ->
        if (lifted && e.actionMasked == MotionEvent.ACTION_MOVE) {
            v.x += e.x - v.width / 2
            v.y += e.y - v.height / 2
        }
        if (e.actionMasked == MotionEvent.ACTION_UP) {
            val (x, y) = v.x + v.width / 2 to v.y + v.height / 2
            if (lifted && x in target.x..target.x + target.width && y in target.y..target.y + target.height) State.add("drops")
            lifted = false
        }
        false
    }
}
