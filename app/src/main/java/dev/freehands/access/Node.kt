package dev.freehands.access

/** One thing on a screen, as accessibility reports it. A password field never carries its value. */
data class Node(
    val label: String,
    val role: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val password: Boolean = false,
    val focused: Boolean = false,
    val packageName: String = "",
    /** Inside a web page, in any app. */
    val web: Boolean = false,
) {
    val centerX get() = (left + right) / 2
    val centerY get() = (top + bottom) / 2
    val area get() = (right - left).toLong() * (bottom - top)
    fun contains(x: Int, y: Int) = x in left until right && y in top until bottom
}

object Nodes {
    sealed interface Match {
        data class One(val node: Node) : Match
        data object None : Match
        data class Many(val labels: List<String>) : Match
    }

    /**
     * The one element a written label means: an exact label first, then a
     * label containing it. Two different places with the same claim is an
     * answer of its own, never a guess.
     */
    fun find(nodes: List<Node>, text: String): Match {
        val wanted = text.trim()
        for (test in listOf<(Node) -> Boolean>(
            { it.label.equals(wanted, ignoreCase = true) },
            { it.label.contains(wanted, ignoreCase = true) },
        )) {
            val hits = nodes.filter { !it.password && it.area > 0 && test(it) }
            if (hits.isEmpty()) continue
            // A button and the text inside it are one target. In web pages the two often have the very same edges.
            val outer = hits.filterIndexed { i, a ->
                hits.withIndex().none { (j, b) -> j != i && inside(a, b) && (b.area > a.area || better(b, j, a, i)) }
            }
            return if (outer.size == 1) Match.One(outer[0]) else Match.Many(outer.map { it.label }.take(5))
        }
        return Match.None
    }

    /** Everything under a point, smallest first: the text on a button, the button, its dialog. */
    fun under(nodes: List<Node>, x: Int, y: Int) = nodes.filter { it.contains(x, y) }.sortedBy { it.area }

    /** Of two with the same edges, the one that can be pressed; else the first. */
    private fun better(b: Node, j: Int, a: Node, i: Int) = b.area == a.area && if (b.clickable != a.clickable) b.clickable else j < i

    private fun inside(a: Node, b: Node) = a.left >= b.left && a.top >= b.top && a.right <= b.right && a.bottom <= b.bottom
}
