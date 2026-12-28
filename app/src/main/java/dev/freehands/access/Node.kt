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
    /** The box it is pressed with, by its place in the reading: a title and the line below it are one row. */
    val box: Int = -1,
    /** Greyed out: a finger on it does nothing. */
    val dead: Boolean = false,
    /** Where a slider stands, in percent. */
    val level: Int? = null,
    /** Of a field: the label is what stands in it, not what it is called. */
    val filled: Boolean = false,
    val windowId: Int = -1,
    val viewId: String? = null,
    val selection: Pair<Int, Int>? = null,
) {
    val centerX get() = (left + right) / 2
    val centerY get() = (top + bottom) / 2
    val area get() = (right - left).toLong() * (bottom - top)
    fun contains(x: Int, y: Int) = x in left until right && y in top until bottom
}

/** A part of the screen, in thousandths of its width and height, and its share of the whole in percent. */
data class Gap(val left: Int, val top: Int, val right: Int, val bottom: Int, val percent: Int)

object Nodes {
    fun touchTarget(nodes: List<Node>, x: Int, y: Int): Node? {
        val at = under(nodes, x, y)
        val top = at.minOfOrNull { it.window } ?: return null
        return at.filter { it.window == top && it.role != "Window" }.maxByOrNull { it.at }
    }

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
        it.contains(x, y) && !twins(it, node) && (it.window < node.window ||
            it.window == node.window && it.at > node.end && (it.clickable || it.editable) && !(it.web && node.web))  // a page has an order of its own
    }

    /** Some apps lay an empty field over the one that has the name. To a finger they are one. */
    private fun twins(a: Node, b: Node) = a.editable && b.editable && a.window == b.window && a.left == b.left && a.top == b.top && a.right == b.right && a.bottom == b.bottom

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
        val named = real.filter { n -> n.label.isNotEmpty() || n.password || n.level != null || n.editable && real.none { it.label.isNotEmpty() && twins(it, n) } }
        val once = named.groupBy { it.window to it.label }.values.flatMap { same ->
            if (same[0].label.isEmpty()) same
            else same.filterIndexed { i, a -> same.withIndex().none { (j, b) -> j != i && inside(a, b) && (b.area > a.area || better(b, j, a, i)) } }
        }
        val bare = real.filter { a -> a.clickable && a.label.isEmpty() && !a.editable && !a.password && named.none { it.window == a.window && a.contains(it.centerX, it.centerY) } }
        val icons = bare.filterIndexed { i, a -> bare.withIndex().none { (j, b) -> j != i && b.window == a.window && inside(b, a) && (b.area < a.area || j > i) } }
        // The words on a button are often not what is pressable, the box around them is. A box with many labels is a page.
        val boxes = nodes.filter { box -> box.clickable && box.end > box.at && named.count { it.within(box) } <= FEW }
        val list = (once + icons).map { n -> if (n.clickable) n else boxes.filter { n.within(it) }.minByOrNull { it.area }?.let { n.copy(clickable = true, box = it.at) } ?: n }
            .sortedWith(compareBy({ it.window }, { it.at }))
        // The switch at the end of a row has no name and is not pressable itself; whether it is on belongs to the name of the row.
        val states = HashMap<Pair<Int, Int>, Boolean>()
        for (c in nodes) if (c.on != null && c.label.isEmpty() && !c.clickable) boxes.filter { c.within(it) }.minByOrNull { it.area }?.let { states[it.window to it.at] = c.on }
        for (box in boxes) if (box.on != null && box.label.isEmpty()) states.putIfAbsent(box.window to box.at, box.on)
        val greyed = nodes.filter { it.dead && it.clickable }.map { it.window to it.at }.toSet()
        if (states.isEmpty() && greyed.isEmpty()) return list
        return list.map { n ->
            val at = n.window to if (n.box >= 0) n.box else n.at
            val on = if (n.on == null && n.label.isNotEmpty()) states.remove(at) else null
            if (on != null || at in greyed && !n.dead) n.copy(on = on ?: n.on, dead = n.dead || at in greyed) else n
        }
    }

    /** A title and what stands beside or below it in the same box are one row: the place of its name in the list, and those of the rest. */
    fun rows(list: List<Node>): Map<Int, List<Int>> =
        list.indices.filter { list[it].let { n -> n.box >= 0 && !n.editable && n.label.isNotEmpty() } }.groupBy { list[it].window to list[it].box }.values
            .filter { row -> row.size > 1 && row.drop(1).all { list[it].on == null } }
            .associate { row ->
                val name = row.firstOrNull { list[it].label.length > 1 } ?: row[0]  // the letter in a circle beside a contact is not its name
                name to row - name
            }

    /** The list as the model reads it, with places as in [Relative]. Too long, it loses plain text first, then whatever comes last, and says so. */
    fun describe(list: List<Node>, width: Int, height: Int, limit: Int = 5000): String {
        val drops = list.filter { it.role == "Spinner" }
        val rows = rows(list)
        val rest = rows.mapValues { (_, others) -> others.joinToString("｜", "（", "）") { list[it].label.replace('\n', ' ').take(60) } }
        val told = rows.values.flatten().toSet()
        val lines = list.mapIndexed { i, n ->
            if (i in told) return@mapIndexed ""
            // Closed, a drop-down holds the choice made as one more thing to press, and says of it that it is off.
            val chosen = drops.any { n.within(it) }
            val kind = if (n.editable) "输入框" else if (chosen) "下拉框现在的选择" else if (n.role == "Spinner") "下拉框" else if (n.clickable) "可点" else "文字"
            val label = if (n.password) "（密码框）" else n.label.replace('\n', ' ').take(60)
            val state = when {
                chosen || n.on == null -> ""
                n.role in PICKS -> if (n.on) " 已选中" else " 未选"
                else -> if (n.on) " 已开" else " 已关"
            } + (if (n.selected && n.on == null) " 已选中" else "") + (n.level?.let { " 滑块在 $it%" } ?: "") + if (n.dead && (n.clickable || n.level != null)) " 灰色，现在点不了" else ""
            "#${i + 1} $kind \"$label\"${rest[i].orEmpty()} (${Relative.of(n.centerX, width)},${Relative.of(n.centerY, height)})$state\n"
        }
        var size = lines.sumOf { it.length }
        val out = HashSet<Int>()
        for (all in listOf(false, true)) for (i in lines.indices.reversed()) {
            if (size <= limit) break
            if ((all || !list[i].clickable && !list[i].editable) && out.add(i)) size -= lines[i].length
        }
        return lines.filterIndexed { i, _ -> i !in out }.joinToString("") + if (out.isEmpty()) "" else "（还有 ${out.size} 个没有列出，滚动后再看）\n"
    }

    const val UNCHANGED = "控件没有变化"

    /** What a step did to the screen, in words: the best sign of whether it worked. */
    fun change(before: List<Node>, after: List<Node>, page: String? = null): String {
        val (a, b) = names(before) to names(after)
        val turned = after.filter { n -> n.on != null && n.label.isNotEmpty() && before.any { it.label == n.label && it.on != null && it.on != n.on } }
            .map { "${it.label.take(16)}：${if (it.on == true) "关→开" else "开→关"}" } +
            after.mapNotNull { n -> n.level?.let { now -> before.firstOrNull { it.level != null && it.label == n.label && it.level != now }?.let { "${n.label.take(16).ifEmpty { "滑块" }}：${it.level}%→$now%" } } } +
            after.filter { n -> n.dead && n.clickable && n.label.isNotEmpty() && before.any { it.label == n.label && it.clickable && !it.dead } }.map { "${it.label.take(16)}：变灰了，不能再点" }
        fun few(what: String, all: Set<String>) = if (all.isEmpty()) null else "$what：${all.take(6).joinToString("、")}${if (all.size > 6) "等" else ""}"
        return when {
            a == b && turned.isEmpty() -> UNCHANGED
            turned(before, after) -> "换了一页" + ((title(after) ?: page)?.let { "：$it" } ?: "")
            else -> (turned + listOfNotNull(few("不见了", a - b), few("新出现", b - a))).joinToString("；")
        }
    }

    /** What a page calls itself: the first words near its top that are no button. */
    fun title(all: List<Node>): String? {
        val floor = all.maxOfOrNull { it.bottom } ?: return null
        return all.firstOrNull { it.label.length in 2..24 && !it.clickable && !it.editable && it.top < floor / 4 }?.label?.replace('\n', ' ')
    }

    private fun names(all: List<Node>) = all.map { it.label.replace('\n', ' ').take(16) }.filter { it.isNotEmpty() }.toSet()

    /** Whether it is another page: little of what was on it is still there. */
    fun turned(before: List<Node>, after: List<Node>): Boolean {
        val (a, b) = names(before) to names(after)
        return (a intersect b).size * 10 < (a + b).size * 3
    }

    private val PICKS = setOf("CheckedTextView", "RadioButton", "CheckBox")
    /**
     * The largest part of the screen above `floor` about which nothing is said, when it is a big one. An app
     * that draws its own page reports a frame, perhaps with a name, and not what is in it.
     */
    fun gap(list: List<Node>, width: Int, height: Int, floor: Int = height): Gap? {
        val (top, bottom) = height / 20 to minOf(floor, height * 19 / 20)
        if (width <= 0 || bottom - top < height / 4) return null
        val told = Array(ROWS) { BooleanArray(COLUMNS) }
        for (n in list) {
            if (n.label.isEmpty() && !n.editable && !n.password) continue
            if (n.area * 6 > width.toLong() * height && n.label.length < 40) continue  // a frame; a long text does fill its place
            for (r in 0 until ROWS) for (c in 0 until COLUMNS) {
                val (y, x) = top + (bottom - top) * r / ROWS to width * c / COLUMNS
                if (n.top < y + (bottom - top) / ROWS && n.bottom > y && n.left < x + width / COLUMNS && n.right > x) told[r][c] = true
            }
        }
        var best: Gap? = null
        for (left in 0 until COLUMNS) for (right in left + 1..COLUMNS) {
            var from = 0
            for (r in 0..ROWS) if (r == ROWS || (left until right).any { told[r][it] }) {
                val share = (right - left) * (r - from) * 100L * (bottom - top) / (COLUMNS * ROWS * height.toLong())
                if (share > (best?.percent ?: 0)) {
                    fun y(row: Int) = Relative.of(top + (bottom - top) * row / ROWS, height)
                    best = Gap(left * 1000 / COLUMNS, y(from), right * 1000 / COLUMNS, y(r), share.toInt())
                }
                from = r + 1
            }
        }
        return best?.takeIf { it.percent >= BIG }
    }

    private const val ROWS = 20
    private const val COLUMNS = 6
    private const val BIG = 30
    private val DIGITS = Regex("\\d+")

    fun words(all: List<Node>, exact: Boolean = false) =
        all.filter { it.label.isNotEmpty() }.map { listOf(if (exact) it.label else it.label.replace(DIGITS, "0"), it.on, it.selected, it.dead) }.toSet()

    /** Whether the screen says the same, apart from numbers: a clock or a count going on is not another page. `exact`: numbers too. */
    fun same(before: List<Node>, after: List<Node>, exact: Boolean = false): Boolean {
        return words(before, exact) == words(after, exact)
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
