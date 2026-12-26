package dev.freehands.draw

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.HardwareRenderer
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.RoundedCorner
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import dev.freehands.access.HandsService
import dev.freehands.shell.ShellLink

/**
 * Light running around the edge of the phone's screen for as long as
 * Freehands works on it. Touches go through it. With the helper on, it is in
 * no screenshot and not in the video the model sees.
 */
object Glow {
    private const val LINGER_MS = 1200L
    private val main = Handler(Looper.getMainLooper())
    private var busy = 0
    private var ring: Ring? = null
    private val leave = Runnable { ring?.fade(500) }

    val shown: Boolean get() = ring != null

    /** For tests: a glow that screenshots do show. Takes effect the next time it appears. */
    @Volatile var inCaptures = false

    /** Work starts. Every begin has one end; the light goes a moment after the last, so it does not flicker between lines. */
    fun begin() = main.post {
        busy++
        main.removeCallbacks(leave)
        ring?.let { it.back(); return@post }
        val service = HandsService.service.value ?: return@post
        runCatching {
            val display = service.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            val context = service.createDisplayContext(display).createWindowContext(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null)
            val next = Ring(context) { old -> main.post { remove(old) } }
            context.getSystemService(WindowManager::class.java).addView(next, Ink.layout("Freehands glow"))
            ring = next
        }.onFailure { Log.w("Freehands", "glow", it) }
    }

    fun end() = main.post {
        busy = (busy - 1).coerceAtLeast(0)
        if (busy == 0) main.postDelayed(leave, LINGER_MS)
    }

    /** Stopped: the light must not say otherwise. */
    fun off() = main.post {
        main.removeCallbacks(leave)
        ring?.fade(150)
    }

    private fun remove(old: Ring) {
        if (ring !== old || !old.gone) return  // work began again while it faded
        ring = null
        runCatching { old.context.getSystemService(WindowManager::class.java).removeViewImmediate(old) }
    }

    @SuppressLint("ViewConstructor")
    private class Ring(context: Context, private val done: (Ring) -> Unit) : SurfaceView(context), SurfaceHolder.Callback {
        private val shader = RuntimeShader(LIGHT)
        private val paint = Paint().apply { shader = this@Ring.shader }
        private val thread = HandlerThread("freehands-glow").apply { start() }
        private val pen = Handler(thread.looper)
        private val moving = ValueAnimator.areAnimatorsEnabled()  // the user may have turned motion off
        private val born = SystemClock.uptimeMillis()
        private val lock = Any()
        private val node = RenderNode("freehands-glow")

        /** Our own, not lockHardwareCanvas: that one lets go of the surface only after the window is gone, and crashed there. */
        private var renderer: HardwareRenderer? = null
        private var level = 0f
        @Volatile private var step = STEP_MS / 400f
        @Volatile var gone = false
            private set

        init {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            setZOrderOnTop(true)
            holder.setFormat(PixelFormat.TRANSLUCENT)
            holder.addCallback(this)
        }

        fun fade(ms: Int) {
            step = -STEP_MS.toFloat() / ms
        }

        fun back() {
            gone = false
            step = STEP_MS / 400f
            pen.removeCallbacks(frame)
            pen.post(frame)
        }

        override fun surfaceCreated(holder: SurfaceHolder) {
            pen.post {
                // Before the first light is drawn, so no capture ever has it.
                if (!inCaptures) runCatching { ShellLink.service.value?.keepOutOfCaptures(surfaceControl) }.onFailure { Log.w("Freehands", "glow in captures", it) }
                synchronized(lock) {
                    if (!holder.surface.isValid) return@post
                    renderer?.destroy()
                    renderer = HardwareRenderer().apply { isOpaque = false; setContentRoot(node); setSurface(holder.surface) }
                }
            }
            back()
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

        /** The surface goes when this returns, so nothing may still be drawing on it. */
        override fun surfaceDestroyed(holder: SurfaceHolder) = synchronized(lock) {
            renderer?.stop()
            renderer?.destroy()
            renderer = null
        }

        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            thread.quitSafely()
        }

        private val frame = object : Runnable {
            override fun run() {
                level = (level + step).coerceIn(0f, 1f)
                synchronized(lock) { renderer?.let(::draw) }
                if (level == 0f && step < 0) {
                    gone = true
                    return done(this@Ring)
                }
                pen.postDelayed(this, STEP_MS)
            }
        }

        private fun draw(renderer: HardwareRenderer) {
            if (width == 0 || height == 0) return
            node.setPosition(0, 0, width, height)
            val canvas = node.beginRecording()
            val w = width.toFloat()
            val h = height.toFloat()
            // Read every time: both change when a foldable opens or a display is resized.
            // A tablet or a desktop screen is seen from further away, so its light is wider.
            val density = resources.displayMetrics.density
            val dp = density * (minOf(w, h) / density / PHONE_DP).coerceIn(1f, 1.8f)
            // A screen with square corners still gets a rounded light.
            val corner = maxOf(display?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius?.toFloat() ?: 0f, 14 * dp)
            shader.setFloatUniform("size", w, h)
            shader.setFloatUniform("corner", corner)
            shader.setFloatUniform("dp", dp)
            shader.setFloatUniform("level", level)
            shader.setFloatUniform("time", if (moving) (SystemClock.uptimeMillis() - born) / 1000f else 0f)
            // Only the edges: the middle has no light to work out.
            val edge = maxOf(40 * dp, corner).coerceAtMost(minOf(w, h) / 2)
            canvas.drawRect(0f, 0f, w, edge, paint)
            canvas.drawRect(0f, h - edge, w, h, paint)
            canvas.drawRect(0f, edge, edge, h - edge, paint)
            canvas.drawRect(w - edge, edge, w, h - edge, paint)
            node.endRecording()
            renderer.createRenderRequest().syncAndDraw()
        }
    }

    private const val STEP_MS = 33L
    private const val PHONE_DP = 440f

    /** Colours drift slowly around the edge; two brighter spots run around it faster. */
    private const val LIGHT = """
        uniform float2 size;
        uniform float corner;
        uniform float dp;
        uniform float level;
        uniform float time;

        float3 colour(float t) {
            t = fract(t) * 5.0;
            float3 a = float3(0.11, 0.80, 0.68);
            float3 b = float3(0.20, 0.52, 1.00);
            float3 c = float3(0.62, 0.32, 1.00);
            float3 d = float3(1.00, 0.30, 0.58);
            float3 e = float3(1.00, 0.68, 0.22);
            float f = smoothstep(0.0, 1.0, fract(t));
            if (t < 1.0) return mix(a, b, f);
            if (t < 2.0) return mix(b, c, f);
            if (t < 3.0) return mix(c, d, f);
            if (t < 4.0) return mix(d, e, f);
            return mix(e, a, f);
        }

        // How far along the edge, 0 to 1: by length and not by angle, or the light would race along the long sides.
        float way(float2 m, float2 b) {
            float2 d = b - abs(m);
            float s;
            if (d.y < d.x) {
                float x = m.x * b.x / max(b.x - d.y, 1.0);
                s = m.y < 0.0 ? b.x + x : 3.0 * b.x + 2.0 * b.y - x;
            } else {
                float y = m.y * b.y / max(b.y - d.x, 1.0);
                s = m.x > 0.0 ? 2.0 * b.x + b.y + y : 4.0 * b.x + 3.0 * b.y - y;
            }
            return s / (4.0 * (b.x + b.y));
        }

        half4 main(float2 p) {
            float2 m = p - size * 0.5;
            float2 q = abs(m) - size * 0.5 + corner;
            float inside = max(0.0, corner - length(max(q, 0.0)) - min(max(q.x, q.y), 0.0));
            float around = way(m, size * 0.5);
            float run = 0.5 + 0.5 * cos(12.5663706 * (around - time * 0.16));
            float spot = run * run * run;
            float wide = dp * (5.0 + 1.5 * sin(6.2831853 * (around * 3.0 + time * 0.21)) + 5.0 * spot);
            float soft = exp(-inside / wide) * (0.62 + 0.38 * spot);
            float line = 1.0 - smoothstep(1.5 * dp, 3.5 * dp, inside);
            float fade = 1.0 - smoothstep(26.0 * dp, 38.0 * dp, inside);
            float a = clamp(max(soft, line * (0.75 + 0.25 * spot)) * fade, 0.0, 1.0) * level;
            float3 c = mix(colour(around + time * 0.07), float3(1.0), 0.35 * spot * line);
            return half4(half3(c * a), half(a));
        }
    """
}
