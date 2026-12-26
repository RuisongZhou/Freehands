package dev.freehands.access

import dev.freehands.action.Relative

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
    /** A switch or a tick: on or off. Null for what is neither. */
    val on: Boolean? = null,
    val selected: Boolean = false,
    /** Its window, 0 the topmost. */
    val window: Int = 0,
    /** Its place in the reading, and that of the last thing inside it. What comes later in a window lies on top. */
    val at: Int = 0,
    val end: Int = at,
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
        data class Many(val nodes: List<Node>) : Match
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
            if (outer.size == 1) return Match.One(outer[0])
            // One of them in the open and the others under something: nobody would mean those.
            return outer.filter { covering(nodes, it, it.centerX, it.centerY) == null }.singleOrNull()?.let { Match.One(it) } ?: Match.Many(outer)
        }
        return Match.None
    }

    /** What a finger coming down there would press instead of the node: something above it that is not a part of it. */
    fun covering(nodes: List<Node>, node: Node, x: Int, y: Int): Node? = nodes.firstOrNull {
        it.contains(x, y) && (it.window < node.window ||
            it.window == node.window && it.at > node.end && (it.clickable || it.editable) && !(it.web && node.web))  // a page has an order of its own
    }

    /** Where a finger reaches it: the middle, or another part when something lies over that. Null when no part is free. */
    fun spot(nodes: List<Node>, node: Node, width: Int, height: Int): Pair<Int, Int>? {
        val free = SPOTS.map { (a, b) -> node.left + ((node.right - node.left) * a).toInt() to node.top + ((node.bottom - node.top) * b).toInt() }
            .filter { (x, y) -> x in 0 until width && y in 0 until height && covering(nodes, node, x, y) == null }
        // A row may have a button of its own in the middle.
        return free.firstOrNull { (x, y) -> nodes.none { it.within(node) && it.clickable && it.label.isNotEmpty() && it.label != node.label && it.contains(x, y) } }
            ?: free.firstOrNull()
    }

    private val SPOTS = listOf(.5 to .5, .25 to .5, .75 to .5, .5 to .25, .5 to .75, .1 to .5, .9 to .5)
    private fun Node.within(other: Node) = window == other.window && at > other.at && at <= other.end

    /**
     * What gets a number: every label once, and of the rest only what can be
     * pressed and has nothing inside it. Some apps call each box around a
     * button pressable: a map page of 167 things had 25 with a name, and the
     * two that mattered came last.
     */
    fun listed(nodes: List<Node>): List<Node> {
        val real = nodes.filter { minOf(it.right - it.left, it.bottom - it.top) >= THIN }
        val named = real.filter { it.label.isNotEmpty() || it.editable || it.password }
        val once = named.groupBy { it.window to it.label }.values.flatMap { same ->
            if (same[0].label.isEmpty()) same
            else same.filterIndexed { i, a -> same.withIndex().none { (j, b) -> j != i && inside(a, b) && (b.area > a.area || better(b, j, a, i)) } }
        }
        val bare = real.filter { a -> a.clickable && a.label.isEmpty() && !a.editable && !a.password && named.none { it.window == a.window && a.contains(it.centerX, it.centerY) } }
        val icons = bare.filterIndexed { i, a -> bare.withIndex().none { (j, b) -> j != i && b.window == a.window && inside(b, a) && (b.area < a.area || j > i) } }
        // The words on a button are often not what is pressable, the box around them is. A box with many labels is a page.
        val boxes = nodes.filter { box -> box.clickable && box.end > box.at && named.count { it.within(box) } <= FEW }
        return (once + icons).map { n -> if (n.clickable || boxes.none { n.within(it) }) n else n.copy(clickable = true) }
            .sortedWith(compareBy({ it.window }, { it.at }))
    }

    /** The list as the model reads it, with places as in [Relative]. Too long, it loses plain text first, then whatever comes last, and says so. */
    fun describe(list: List<Node>, width: Int, height: Int, limit: Int = 5000): String {
        val lines = list.mapIndexed { i, n ->
            val kind = if (n.editable) "输入框" else if (n.clickable) "可点" else "文字"
            val label = if (n.password) "（密码框）" else n.label.replace('\n', ' ').take(60)
            val state = (if (n.on == null) "" else if (n.on) " 已开" else " 已关") + if (n.selected) " 已选中" else ""
            "#${i + 1} $kind \"$label\" (${Relative.of(n.centerX, width)},${Relative.of(n.centerY, height)})$state\n"
        }
        var size = lines.sumOf { it.length }
        val out = HashSet<Int>()
        for (all in listOf(false, true)) for (i in lines.indices.reversed()) {
            if (size <= limit) break
            if ((all || !list[i].clickable && !list[i].editable) && out.add(i)) size -= lines[i].length
        }
        return lines.filterIndexed { i, _ -> i !in out }.joinToString("") + if (out.isEmpty()) "" else "（还有 ${out.size} 个没有列出，滚动后再看）\n"
    }

    /** What a step did to the screen, in words: the best sign of whether it worked. */
    fun change(before: List<Node>, after: List<Node>): String {
        val (a, b) = listOf(before, after).map { all -> all.map { it.label.replace('\n', ' ').take(16) }.filter { it.isNotEmpty() }.toSet() }
        val turned = after.filter { n -> n.on != null && n.label.isNotEmpty() && before.any { it.label == n.label && it.on != null && it.on != n.on } }
            .map { "${it.label.take(16)}：${if (it.on == true) "关→开" else "开→关"}" }
        fun few(what: String, all: Set<String>) = if (all.isEmpty()) null else "$what：${all.take(6).joinToString("、")}${if (all.size > 6) "等" else ""}"
        return when {
            a == b && turned.isEmpty() -> "控件没有变化"
            (a intersect b).size * 10 < (a + b).size * 3 -> "换了一页"
            else -> (turned + listOfNotNull(few("不见了", a - b), few("新出现", b - a))).joinToString("；")
        }
    }

    /** Lines and gaps, in pixels. */
    private const val THIN = 8
    private const val FEW = 8

    /** Everything under a point, smallest first: the text on a button, the button, its dialog. */
    fun under(nodes: List<Node>, x: Int, y: Int) = nodes.filter { it.contains(x, y) }.sortedBy { it.area }

    /** Of two with the same edges, the one that can be pressed; else the first. */
    private fun better(b: Node, j: Int, a: Node, i: Int) = b.area == a.area && if (b.clickable != a.clickable) b.clickable else j < i

    private fun inside(a: Node, b: Node) = a.left >= b.left && a.top >= b.top && a.right <= b.right && a.bottom <= b.bottom
}
