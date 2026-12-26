package dev.freehands.draw

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View
import android.view.WindowManager
import dev.freehands.access.HandsService
import dev.freehands.action.Shape
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** Drawings over a screen. Touches go through them, and they leave by themselves. */
object Ink {
    private const val LIFE_MS = 30_000L
    private val main = Handler(Looper.getMainLooper())
    private val boards = HashMap<Int, Board>()

    fun draw(service: HandsService, displayId: Int, shape: Shape): Boolean = onMain {
        val board = boards.getOrPut(displayId) {
            val display = service.getSystemService(DisplayManager::class.java).getDisplay(displayId) ?: return@onMain false
            val context = service.createDisplayContext(display)
                .createWindowContext(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null)
            Board(context).also { context.getSystemService(WindowManager::class.java).addView(it, layout()) }
        }
        if (shape is Shape.Answer) board.shapes.removeAll { it is Shape.Answer }
        board.shapes += shape
        board.invalidate()
        main.removeCallbacksAndMessages(board)
        main.postDelayed({ remove(displayId) }, board, LIFE_MS)
        true
    } == true

    fun clear(displayId: Int) = onMain { remove(displayId) }
    fun clearAll() = main.post { boards.keys.toList().forEach(::remove) }

    private fun remove(displayId: Int) {
        val board = boards.remove(displayId) ?: return
        main.removeCallbacksAndMessages(board)
        runCatching { board.context.getSystemService(WindowManager::class.java).removeViewImmediate(board) }
    }

    private fun <T> onMain(body: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return body()
        val done = CountDownLatch(1)
        var result: T? = null
        main.post { try { result = body() } finally { done.countDown() } }
        done.await(3, TimeUnit.SECONDS)
        return result
    }

    /** A window over the whole screen that takes no touch and no focus. */
    internal fun layout(name: String = "Freehands drawings") = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply {
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        fitInsetsTypes = 0
        title = name
    }

    @SuppressLint("ViewConstructor")
    private class Board(context: Context) : View(context) {
        val shapes = ArrayList<Shape>()
        private val dp = resources.displayMetrics.density
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 4 * dp; color = INK; strokeCap = Paint.Cap.ROUND
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 15 * dp; color = Color.WHITE }

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }

        override fun onDraw(canvas: Canvas) = shapes.forEach { shape ->
            when (shape) {
                is Shape.Box -> {
                    val r = RectF(shape.area.x.toFloat(), shape.area.y.toFloat(), (shape.area.x + shape.area.w).toFloat(), (shape.area.y + shape.area.h).toFloat())
                    if (shape.filled) canvas.drawRoundRect(r, 6 * dp, 6 * dp, fill.apply { color = MARKER })
                    else canvas.drawRoundRect(r, 6 * dp, 6 * dp, line)
                    tag(canvas, shape.label, r.left, r.top)
                }
                is Shape.Circle -> {
                    canvas.drawCircle(shape.x.toFloat(), shape.y.toFloat(), shape.r.toFloat(), line)
                    tag(canvas, shape.label, shape.x.toFloat() - shape.r, shape.y.toFloat() - shape.r)
                }
                is Shape.Arrow -> {
                    val (x, y) = shape.x2.toFloat() to shape.y2.toFloat()
                    canvas.drawLine(shape.x1.toFloat(), shape.y1.toFloat(), x, y, line)
                    val angle = atan2(shape.y2.toDouble() - shape.y1, shape.x2.toDouble() - shape.x1)
                    val head = Path()
                    for (side in listOf(-0.5, 0.5)) {
                        head.moveTo(x, y)
                        head.lineTo(x - (18 * dp * cos(angle + side)).toFloat(), y - (18 * dp * sin(angle + side)).toFloat())
                    }
                    canvas.drawPath(head, line)
                    tag(canvas, shape.label, shape.x1.toFloat(), shape.y1.toFloat())
                }
                is Shape.Label -> tag(
                    canvas, listOfNotNull(shape.step?.toString(), shape.label.ifEmpty { null }).joinToString("  "),
                    shape.x.toFloat(), shape.y.toFloat() + 28 * dp,
                )
                is Shape.Answer -> {
                    val side = 16 * dp
                    val body = StaticLayout.Builder.obtain(shape.label, 0, shape.label.length, text, (width - 4 * side).toInt())
                        .setAlignment(Layout.Alignment.ALIGN_NORMAL).setLineSpacing(3 * dp, 1f).build()
                    val top = height * 0.72f - body.height
                    canvas.drawRoundRect(
                        RectF(side, top.coerceAtLeast(side), width - side, top.coerceAtLeast(side) + body.height + 2 * side),
                        14 * dp, 14 * dp, fill.apply { color = CARD },
                    )
                    canvas.save()
                    canvas.translate(2 * side, top.coerceAtLeast(side) + side)
                    body.draw(canvas)
                    canvas.restore()
                }
            }
        }

        /** A small sign whose foot stands on (x, y). */
        private fun tag(canvas: Canvas, label: String?, x: Float, y: Float) {
            if (label.isNullOrEmpty()) return
            val w = text.measureText(label) + 16 * dp
            val left = x.coerceIn(0f, (width - w).coerceAtLeast(0f))
            val top = (y - 28 * dp).coerceAtLeast(0f)
            canvas.drawRoundRect(RectF(left, top, left + w, top + 25 * dp), 6 * dp, 6 * dp, fill.apply { color = INK })
            canvas.drawText(label, left + 8 * dp, top + 18 * dp, text)
        }
    }

    private val INK = Color.rgb(255, 64, 96)
    private val MARKER = Color.argb(110, 255, 214, 0)
    private val CARD = Color.argb(240, 24, 28, 32)
}
