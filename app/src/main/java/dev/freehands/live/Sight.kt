package dev.freehands.live

import android.graphics.Bitmap
import android.graphics.Color
import dev.freehands.access.Gap
import kotlin.math.abs

/** What can be told from pictures of the screen without a model: for apps that say nothing, or not all, about their controls. */
object Sight {
    /** Long edge of the pictures compared, and as many pixels as one digit that changes; the blinking cursor of a field is fewer. */
    private const val EDGE = 768
    const val DIGIT = 25

    /** For comparing. Only pictures shrunk in the same way can be told apart. */
    fun small(p: Bitmap): Bitmap {
        val long = maxOf(p.width, p.height)
        return if (long <= EDGE) p else Bitmap.createScaledBitmap(p, p.width * EDGE / long, p.height * EDGE / long, true)
    }

    /** Whether two pictures show the same. The clock at the top does not count. */
    fun alike(a: Bitmap, b: Bitmap, least: Int = DIGIT): Boolean {
        if (a.width != b.width || a.height != b.height) return false
        val top = a.height / 25
        val (p, q) = pixels(a, top) to pixels(b, top)
        var far = 0
        for (i in p.indices) if (p[i] != q[i] && apart(p[i], q[i]) && ++far >= least) return false
        return true
    }

    /** The page keeps itself out of pictures. Next to nothing brighter than black; a dark page still has its text. The system's bars do not count. */
    fun black(p: Bitmap): Boolean {
        var all = 0
        var bright = 0
        for (y in p.height / 10 until p.height * 7 / 10 step 5) for (x in 0 until p.width step 5) {
            all++
            if (Color.luminance(p.getPixel(x, y)) > 0.02f) bright++
        }
        return bright < all / 200
    }

    /** Whether there is anything to see in that part, or only its background. */
    fun busy(p: Bitmap, part: Gap): Boolean {
        val counts = HashMap<Int, Int>()
        var all = 0
        for (y in p.height * part.top / 1000 until p.height * part.bottom / 1000 step 3) for (x in p.width * part.left / 1000 until p.width * part.right / 1000 step 3) {
            val c = p.getPixel(x, y)
            counts.merge(Color.red(c) / 32 * 64 + Color.green(c) / 32 * 8 + Color.blue(c) / 32, 1, Int::plus)
            all++
        }
        return all > 0 && all - counts.values.max() > all / 100
    }

    private fun pixels(p: Bitmap, top: Int) = IntArray(p.width * (p.height - top)).also { p.getPixels(it, 0, p.width, 0, top, p.width, p.height - top) }

    private fun apart(p: Int, q: Int) = abs(Color.red(p) - Color.red(q)) + abs(Color.green(p) - Color.green(q)) + abs(Color.blue(p) - Color.blue(q)) > 60
}
