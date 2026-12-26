package dev.freehands.action

/**
 * The model gives places as 0 to 1000 of the width and the height, whatever it
 * is told: that is how it has learned to point into pictures. Taken for pixels,
 * its "C" key of a calculator at 169 508 was a spot above the display.
 */
object Relative {
    private val POINT = Regex("^(\\s*(?:tap|click|double|long|scroll\\s+\\w+)\\s+)(\\d+)([\\s,]+)(\\d+)(?!\\d)(.*)$", RegexOption.IGNORE_CASE)
    private val LINE = Regex("^(\\s*(?:swipe|drag)\\s+)(\\d+)([\\s,]+)(\\d+)([\\s,]+)(\\d+)([\\s,]+)(\\d+)(?!\\d)(.*)$", RegexOption.IGNORE_CASE)

    fun of(at: Int, size: Int) = if (size <= 0) 0 else (at.toLong() * 1000 / size).toInt().coerceIn(0, 1000)

    /** The command with its places in pixels; as it is when it has none; null when one lies outside. */
    fun toPixels(line: String, width: Int, height: Int): String? {
        val found = POINT.find(line) ?: LINE.find(line) ?: return line
        val parts = found.groupValues.drop(1).toMutableList()
        for ((n, i) in (1 until parts.size - 1 step 2).withIndex()) {
            val at = parts[i].toIntOrNull()?.takeIf { it <= 1000 } ?: return null
            val size = if (n % 2 == 0) width else height
            parts[i] = (at.toLong() * size / 1000).toInt().coerceAtMost(size - 1).toString()
        }
        return parts.joinToString("")
    }
}
