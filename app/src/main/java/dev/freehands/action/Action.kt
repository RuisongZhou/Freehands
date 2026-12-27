package dev.freehands.action

import org.json.JSONException
import org.json.JSONObject

/** One step on a screen. Coordinates are pixels of the target display. */
sealed interface Action {
    data class Tap(val x: Int, val y: Int) : Action
    data class TapText(val text: String) : Action
    /** Element N of the last numbered reading (Hands.elements). */
    data class TapElement(val n: Int) : Action
    data class DoubleTap(val x: Int, val y: Int) : Action
    data class LongPress(val x: Int, val y: Int, val ms: Int = 700) : Action
    data class Swipe(val x1: Int, val y1: Int, val x2: Int, val y2: Int, val ms: Int = 300) : Action
    /** Holds until the thing lifts, then moves it: reordering, drag and drop. */
    data class Drag(val x1: Int, val y1: Int, val x2: Int, val y2: Int, val ms: Int = 600) : Action
    data class Scroll(val direction: Direction, val x: Int? = null, val y: Int? = null) : Action
    data class Pinch(val zoomIn: Boolean) : Action
    data class Type(val text: String, val element: Int? = null) : Action
    data class Press(val key: Key) : Action
    data class Open(val app: String) : Action
    /** The whole page from top to bottom, also what is off the screen. */
    data object ReadPage : Action
    data class OpenLink(val url: String) : Action
    data class Wait(val ms: Int) : Action
    data class WaitFor(val text: String, val ms: Int) : Action
    /** Looks closer: the region at full resolution, in Outcome.image. */
    data class Inspect(val area: Area) : Action
    /** Puts a region of the screen on the clipboard as a picture. */
    data class CopyImage(val area: Area) : Action
    data object PhotoSave : Action
    data object PhotoOpen : Action
    data class Media(val command: MediaCommand, val seconds: Int = 0, val app: String? = null) : Action
    /** A function an app offers to be called directly. `parameters` is a JSON object. */
    data class Call(val app: String, val function: String, val parameters: String) : Action
    data class Say(val text: String) : Action
    data class Draw(val shape: Shape) : Action
    data object ClearDrawings : Action
    data class Web(val command: WebCommand, val target: String? = null, val n: Int? = null, val text: String? = null, val value: Int = 0) : Action
}

data class Area(val x: Int, val y: Int, val w: Int, val h: Int)

/** Where the content goes looking: `DOWN` shows what is further down. */
enum class Direction { UP, DOWN, LEFT, RIGHT }

/** Keys a line may press, with their KeyEvent codes. */
enum class Key(val code: Int) {
    BACK(4), HOME(3), RECENTS(187), ENTER(66), DELETE(67), TAB(61), SPACE(62), ESCAPE(111),
    UP(19), DOWN(20), LEFT(21), RIGHT(22), PAGE_UP(92), PAGE_DOWN(93), NOTIFICATIONS(83),
    COPY(278), CUT(277), PASTE(279), VOLUME_UP(24), VOLUME_DOWN(25),
    /** Has no key of its own; see Hands. */
    SELECT_ALL(0),
}

enum class MediaCommand { STATUS, PLAY, PAUSE, NEXT, PREVIOUS, SEEK }
enum class WebCommand { OPEN, READ, CLICK, TYPE, SUBMIT, SCROLL, BACK, FORWARD, RELOAD, WAIT, PLAY, PAUSE, SEEK }

/** Drawn over the screen to show something; never touches it. */
sealed interface Shape {
    val label: String?
    data class Box(val area: Area, override val label: String?, val filled: Boolean = false, val element: Int? = null) : Shape
    data class Circle(val x: Int, val y: Int, val r: Int, override val label: String?) : Shape
    data class Arrow(val x1: Int, val y1: Int, val x2: Int, val y2: Int, override val label: String?) : Shape
    data class Label(val x: Int, val y: Int, override val label: String, val step: Int? = null) : Shape
    data class Answer(override val label: String) : Shape
}

sealed interface Parsed {
    data class Ok(val action: Action) : Parsed
    data class Bad(val reason: String) : Parsed
}

/**
 * One command per line, the way Freefall's planner writes them, with the
 * phone's own verbs. The whole list is in docs/commands.md.
 */
object ActionParser {
    const val MAX_TYPE = 2_000
    const val MAX_WAIT = 10_000

    private sealed interface Token {
        data class Num(val value: Int) : Token
        data class Str(val value: String) : Token
        data class Ref(val n: Int) : Token
        data class Word(val value: String) : Token
    }

    private class BadLine(message: String) : Exception(message)

    fun parse(line: String): Parsed = try {
        val clean = line.trim()
        if (clean.startsWith("call ", ignoreCase = true)) Parsed.Ok(call(clean))
        else Parsed.Ok(read(clean.substringBefore(' ').lowercase(), Args(tokens(clean.substringAfter(' ', "")))))
    } catch (e: BadLine) {
        Parsed.Bad(e.message!!)
    }

    private fun read(verb: String, a: Args): Action = when (verb) {
        "tap", "click" -> when {
            a.isStr -> Action.TapText(a.str(200))
            a.isRef -> Action.TapElement(a.ref())
            else -> Action.Tap(a.num(), a.num())
        }
        "double" -> Action.DoubleTap(a.num(), a.num())
        "long" -> Action.LongPress(a.num(), a.num(), a.numOr(700).coerceIn(300, 10_000))
        "swipe" -> Action.Swipe(a.num(), a.num(), a.num(), a.num(), a.numOr(300).coerceIn(50, 10_000))
        "drag" -> Action.Drag(a.num(), a.num(), a.num(), a.num(), a.numOr(600).coerceIn(100, 10_000))
        "scroll" -> {
            val direction = a.word<Direction>("scroll 需要 up、down、left 或 right")
            if (a.isNum) Action.Scroll(direction, a.num(), a.num()) else Action.Scroll(direction)
        }
        "zoom" -> Action.Pinch(a.word<Zoom>("zoom 需要 in 或 out") == Zoom.IN)
        "type" -> if (a.isRef) a.ref().let { Action.Type(a.str(MAX_TYPE), it) } else Action.Type(a.str(MAX_TYPE))
        "press" -> Action.Press(a.word<Key>("不认识的按键"))
        "open" -> a.str(2000).let { if (LINK.containsMatchIn(it)) Action.OpenLink(it) else Action.Open(it) }
        "list" -> Action.ReadPage
        "wait" -> if (a.isStr) Action.WaitFor(a.str(200), a.numOr(5000).coerceAtMost(30_000)) else Action.Wait(a.num().coerceAtMost(MAX_WAIT))
        "inspect" -> Action.Inspect(a.area())
        "copy" -> Action.CopyImage(a.area())
        "photo" -> if (a.word<Photo>("photo 需要 save 或 open") == Photo.SAVE) Action.PhotoSave else Action.PhotoOpen
        "media" -> {
            val command = a.word<MediaCommand>("media 需要 status、play、pause、next、previous 或 seek")
            Action.Media(command, if (command == MediaCommand.SEEK) a.num() else 0, a.strOrNull(200))
        }
        "say" -> Action.Say(a.str(500))
        "box", "highlight" -> Action.Draw(
            if (a.isRef) Shape.Box(Area(0, 0, 0, 0), element = a.ref(), label = a.strOrNull(120), filled = verb == "highlight")
            else Shape.Box(a.area(), a.strOrNull(120), verb == "highlight"),
        )
        "circle" -> Action.Draw(Shape.Circle(a.num(), a.num(), a.num(), a.strOrNull(120)))
        "arrow" -> Action.Draw(Shape.Arrow(a.num(), a.num(), a.num(), a.num(), a.strOrNull(120)))
        "label" -> Action.Draw(Shape.Label(a.num(), a.num(), a.str(120)))
        "step" -> a.num().let { k -> Action.Draw(Shape.Label(a.num(), a.num(), a.strOrNull(120).orEmpty(), k)) }
        "answer" -> Action.Draw(Shape.Answer(a.str(4000)))
        "clear" -> Action.ClearDrawings
        "web" -> web(a)
        else -> throw BadLine("不认识的命令：$verb")
    }.also { a.end() }

    private val CALL = Regex("call\\s+\"([^\"/\\s]+)/([^\"\\s]+)\"\\s*(\\{.*\\})?", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    /** What follows is JSON, not our own words and strings. */
    private fun call(line: String): Action {
        val (app, function, parameters) = CALL.matchEntire(line)?.destructured ?: throw BadLine("写法是 call \"包名/功能\" {\"参数\":值}")
        try { JSONObject(parameters.ifEmpty { "{}" }) } catch (e: JSONException) { throw BadLine("参数不是正确的 JSON：${e.message?.take(80)}") }
        return Action.Call(app, function, parameters.ifEmpty { "{}" })
    }

    private fun web(a: Args): Action {
        val command = a.word<WebCommand>("web 后面不认识")
        fun target() = if (a.isRef) null to a.ref() else a.str(200) to null
        return when (command) {
            WebCommand.OPEN -> Action.Web(command, a.str(2000))
            WebCommand.CLICK -> target().let { (text, n) -> Action.Web(command, text, n) }
            WebCommand.TYPE -> target().let { (text, n) -> Action.Web(command, text, n, a.str(MAX_TYPE)) }
            WebCommand.SCROLL -> Action.Web(command, a.word<Direction>("web scroll 需要 up 或 down").name)
            WebCommand.WAIT -> Action.Web(command, a.str(200), value = a.numOr(8000).coerceAtMost(30_000))
            WebCommand.SEEK -> Action.Web(command, value = a.num())
            else -> Action.Web(command)
        }
    }

    private enum class Zoom { IN, OUT }
    private enum class Photo { SAVE, OPEN }
    private val LINK = Regex("^(https?://|mailto:)", RegexOption.IGNORE_CASE)

    private class Args(private val tokens: List<Token>) {
        var i = 0
        private fun peek() = tokens.getOrNull(i)
        val isStr get() = peek() is Token.Str
        val isNum get() = peek() is Token.Num
        val isRef get() = peek() is Token.Ref

        fun num() = (peek() as? Token.Num ?: throw BadLine("需要非负整数")).value.also { i++ }
        fun numOr(default: Int) = if (isNum) num() else default
        fun ref() = (peek() as? Token.Ref ?: throw BadLine("需要 #编号")).n.also { i++ }
        fun area() = Area(num(), num(), num(), num()).also { if (it.w < 8 || it.h < 8) throw BadLine("区域太小") }
        fun strOrNull(max: Int) = if (isStr) str(max) else null

        fun str(max: Int): String {
            val value = (peek() as? Token.Str ?: throw BadLine("文字要放在英文双引号里")).value
            if (value.isEmpty()) throw BadLine("文字是空的")
            if (value.length > max) throw BadLine("文字超过 $max 个字符")
            i++
            return value
        }

        inline fun <reified T : Enum<T>> word(problem: String): T {
            val word = (peek() as? Token.Word)?.value ?: throw BadLine(problem)
            i++
            return enumValues<T>().firstOrNull { it.name.equals(word, ignoreCase = true) } ?: throw BadLine("$problem：$word")
        }

        fun end() {
            if (i < tokens.size) throw BadLine("后面有多余的内容")
        }
    }

    /** Numbers, words, #N, and complete double-quoted strings with \n, \t, \" and \\. */
    private fun tokens(text: String): List<Token> {
        val out = ArrayList<Token>()
        var i = 0
        while (i < text.length) {
            if (text[i].isWhitespace() || text[i] == ',') { i++; continue }
            if (text[i] == '"') {
                val value = StringBuilder()
                i++
                while (true) {
                    when (val c = text.getOrNull(i++) ?: throw BadLine("引号没有结束")) {
                        '"' -> break
                        '\\' -> value.append(
                            when (text.getOrNull(i++)) {
                                'n' -> '\n'
                                't' -> '\t'
                                '"' -> '"'
                                '\\' -> '\\'
                                else -> throw BadLine("不支持的转义")
                            },
                        )
                        else -> value.append(c)
                    }
                }
                if (i < text.length && !text[i].isWhitespace()) throw BadLine("引号后面要有空格")
                out += Token.Str(value.toString())
                continue
            }
            val from = i
            while (i < text.length && !text[i].isWhitespace() && text[i] != ',' && text[i] != '"') i++
            val word = text.substring(from, i)
            val number = word.toIntOrNull()?.takeIf { it >= 0 && word[0] != '+' }
            val ref = word.removePrefix("#").toIntOrNull()?.takeIf { word[0] == '#' && it > 0 }
            out += if (number != null) Token.Num(number) else if (ref != null) Token.Ref(ref) else Token.Word(word)
        }
        return out
    }
}
