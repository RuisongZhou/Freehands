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
    val row = LinearLayout(activity)
    repeat(20) { i -> row.addView(TextView(activity).apply { text = "分类 ${i + 1}"; textSize = 20f; setPadding(40, 60, 40, 60) }) }
    addView(HorizontalScrollView(activity).apply {
        contentDescription = "分类栏"
        addView(row)
        setOnScrollChangeListener { _, x, _, _, _ -> State.values["scrollX"] = x.toString() }
    })
    button("横屏") { activity.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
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
