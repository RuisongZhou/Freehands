package dev.freehands.live

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * How things were done on this phone: the steps that led there, by the names
 * of what was pressed. Shown to the model when something alike is asked for,
 * never replayed by itself: the page may look different today.
 *
 * What is kept is the way, not the occasion. The user's own words are never
 * kept. Numbers, whatever was typed and what stood in fields go by fixed
 * rules ([clean]). Of what is left only those names stay that the model says
 * are the app's own ([settle]). Without its answer nothing is kept at all.
 */
object Ways {
    /** `title` says what kind of thing it is; until [settle] it is what the user said. */
    data class Way(val title: String, val steps: List<String>)

    const val NUMBER = "〔数字〕"
    const val TEXT = "〔内容〕"
    const val NAME = "〔名称〕"
    const val LINK = "〔网址〕"

    /** What stands for something taken out. In a line to be carried out it has no business. */
    val HIDDEN = Regex("〔(?:数字|内容|名称|网址)〕")

    private const val MOST = 100
    private const val MOST_STEPS = 15
    private const val LONG_LABEL = 16
    private const val LONG_TITLE = 30

    // ------------------------------------------------------------- keeping

    /** Null until read from the disk. */
    val all = MutableStateFlow<List<Way>?>(null)

    /** Goes up when the user clears: what was still being tidied then is not kept either. */
    @Volatile var cleared = 0
        private set

    /** Beside the key: in no backup, and out of reach of other apps. */
    fun home(context: Context): File = context.noBackupFilesDir
    private fun file(home: File) = File(home, "ways.json")

    @Synchronized
    fun load(home: File): List<Way> = all.value ?: runCatching {
        JSONArray(file(home).readText()).let { a -> (0 until a.length()).map(a::getJSONObject) }
            .map { o -> Way(o.getString("title"), o.getJSONArray("steps").let { s -> (0 until s.length()).map(s::getString) }) }
    }.getOrDefault(emptyList()).also { all.value = it }

    private fun save(home: File, ways: List<Way>) {
        file(home).writeText(JSONArray(ways.map { JSONObject().put("title", it.title).put("steps", JSONArray(it.steps)) }).toString())
        all.value = ways
    }

    @Synchronized
    fun keep(home: File, way: Way, since: Int) {
        if (since == cleared) save(home, (load(home).filter { it.title != way.title && it.steps.distinct() != way.steps.distinct() } + way).takeLast(MOST))
    }

    /** Followed, and it led nowhere. */
    @Synchronized
    fun drop(home: File, ways: List<Way>) {
        if (ways.isNotEmpty()) save(home, load(home) - ways.toSet())
    }

    @Synchronized
    fun clear(home: File) {
        cleared++
        file(home).delete()
        all.value = emptyList()
    }

    fun tell(ways: List<Way>) = ways.joinToString("\n") { "“${it.title}”：${it.steps.joinToString("；")}" }

    // ---------------------------------------------------------- taking out

    private val DONE = Regex("^✓ (.*?)(?:（手机已确认）|（已经做过，不能再做一次）|，返回：.*)?(?: → .*)?$", RegexOption.DOT_MATCHES_ALL)
    private val NAMED = Regex("(?:[\"“](.+)[\"”]|（(.+)）)\\s*$", RegexOption.DOT_MATCHES_ALL)
    private val TYPED = Regex("^type\\s+(?:(#\\d+)\\s+|[\"“]([^\"”]*)[\"”]\\s+(?=\"))?\"(.*)\"\\s*(?:（(.*)）)?$", RegexOption.DOT_MATCHES_ALL)
    private val CALL = Regex("^call\\s+([^\\s{\"]+)\\s*(.*)$", RegexOption.DOT_MATCHES_ALL)
    private val URL = Regex("[a-z][a-z0-9+.\\-]*://\\S+|www\\.\\S+|[\\w.+\\-]+@[\\w\\-]+\\.[\\w.]+", RegexOption.IGNORE_CASE)
    private val DIGITS = Regex("\\p{Nd}+(?:[\\s\\-./:：()（）]{0,2}\\p{Nd}+)*|[〇零一二两三四五六七八九十百千万幺]{2,}")

    /** Names of people, as far as a rule can tell: a common surname and one or two characters more. The second list also begins many a word on a button. */
    private val PERSON = Regex("[王李张刘陈杨赵吴徐孙胡朱郭罗梁宋郑韩唐冯董萧曹袁邓傅沈彭吕苏卢蒋蔡贾丁魏薛阎潘杜戴汪姜范姚谭廖邹熊郝崔邱秦侯邵孟尹黎乔贺赖龚]\\p{IsHan}{1,2}|[周高林何马谢黄叶程余钟田任方石夏陆许曾]\\p{IsHan}{2}")

    /** Of places these alone would say much about the user. */
    private val PLACE = Regex("\\p{IsHan}+(?:科|医院|诊所|大学|中学|小学|幼儿园|小区|公寓|公司|银行|大街|路)")

    /**
     * What was done, without numbers, addresses, what was typed or handed to
     * an app, and what stood in fields (`fields`). `choices` are the values
     * an app itself offers for a parameter: those say how, not what. Null when
     * there is no way to keep, or a line that cannot be read with certainty.
     */
    fun clean(request: String, did: List<String>, fields: Collection<String>, choices: Set<String>): Way? {
        val lines = did.mapNotNull { DONE.find(it)?.groupValues?.get(1)?.trim() }.filter { it.substringBefore(' ') !in IDLE }
        // A way starts from somewhere that can be found again. "Press this once" is none: remembered, it was pressed twelve times the next time.
        if (lines.size > MOST_STEPS || lines.firstOrNull()?.substringBefore(' ') !in STARTS) return null
        val secret = HashMap<String, String>()
        fields.forEach { secret[it] = TEXT }
        for (line in lines) when (line.substringBefore(' ')) {
            "type" -> secret[TYPED.find(line)?.groupValues?.get(3) ?: return null] = TEXT
            "call" -> values(parameters(line) ?: return null).forEach { if (it is String && it !in choices) secret[it] = TEXT }
            "tap", "long" -> label(line)?.takeIf { PERSON.matches(it) && it in request || PLACE.matches(it) }?.let { secret[it] = NAME }
        }
        val apps = lines.filter { it.startsWith("open ") }.mapNotNull(::label).filter { !URL.containsMatchIn(it) }
        val hide = Hide(secret, apps)
        val steps = lines.map { line ->
            val verb = line.substringBefore(' ')
            when (verb) {
                "tap", "long", "double" -> label(line)?.let { "$verb \"${short(hide(it))}\"" } ?: "$verb 一个没有名字的地方"
                "type" -> {
                    val (number, name, _, seen) = TYPED.find(line)!!.destructured
                    val field = hide(name.ifEmpty { seen })
                    if (field.isEmpty() || HIDDEN.containsMatchIn(field)) "type ${if (number.isEmpty() && name.isEmpty()) "" else "#编号 "}\"$TEXT\"" else "type \"${short(field)}\" \"$TEXT\""
                }
                "call" -> "call ${CALL.find(line)!!.groupValues[1]} ${masked(parameters(line)!!, choices)}"
                "open" -> label(line)?.let { "open \"${if (it in apps) it else LINK}\"" } ?: return null
                "web" -> line.split(' ').take(2).joinToString(" ")
                "press", "scroll", "zoom", "swipe" -> if ('"' in line || '“' in line) verb else line
                else -> verb
            }
        }
        return Way(hide(request), steps)
    }

    /**
     * `answer`: what kind of thing it was, and which names in the steps belong
     * to the app and may stay. All others go: asked the other way round, for
     * what is private, it overlooked one in eight, and that one was then kept.
     * Null when it does not say both.
     */
    fun settle(way: Way, answer: String): Way? {
        val lines = answer.lines().map { it.trim() }
        val title = lines.firstNotNullOfOrNull { TITLE.find(it)?.groupValues?.get(1)?.trim() }?.takeIf { it.length in 1..LONG_TITLE } ?: return null
        val stay = (lines.firstNotNullOfOrNull { STAY.find(it)?.groupValues?.get(1)?.trim() }?.takeIf { it.isNotEmpty() } ?: return null)
            .split('、', '，', ',', ';', '；').map(::same).toSet()
        val gone = ArrayList<String>()
        val steps = way.steps.map { step ->
            // The names of apps and of functions are nobody's secret.
            if (step.startsWith("open ") || step.startsWith("call ")) step
            else step.replace(QUOTED) { val name = it.groupValues[1]; if (HIDDEN.matches(name) || same(name) in stay) it.value else "\"$NAME\"".also { gone += name } }
        }
        return Way(gone.fold(Hide(emptyMap(), emptyList())(title), ::without), steps)
    }

    private fun same(name: String) = name.trim('"', '“', '”', ' ', '。').lowercase()

    /** The title without anything it has in common with a name that was taken out. */
    private fun without(title: String, name: String): String {
        for (size in name.length downTo 2) for (at in 0..name.length - size) {
            val part = name.substring(at, at + size)
            if (part.all { it.isLetter() } && part in title && part !in NAME && part !in NUMBER) return without(title.replace(part, NAME), name)
        }
        return title
    }

    private class Hide(secret: Map<String, String>, private val spare: List<String>) {
        /** Longest first. One character alone is no secret that could be told apart. */
        private val secrets = secret.entries.filter { it.key.trim().length > 1 }.sortedByDescending { it.key.length }.map { it.key.trim() to it.value }

        operator fun invoke(text: String): String {
            val app = spare.firstOrNull { it in text } ?: return bare(text)
            return invoke(text.substringBefore(app)) + app + invoke(text.substringAfter(app))
        }

        private fun bare(text: String): String {
            var out = text.replace(URL, LINK)
            for ((word, sign) in secrets) out = out.replace(word, sign, ignoreCase = true)
            // Between the signs only: they must not be taken apart again.
            var at = 0
            val whole = StringBuilder()
            for (sign in HIDDEN.findAll(out)) { whole.append(out.substring(at, sign.range.first).replace(DIGITS, NUMBER)).append(sign.value); at = sign.range.last + 1 }
            return whole.append(out.substring(at).replace(DIGITS, NUMBER)).toString()
        }
    }

    private val STARTS = setOf("open", "call")
    private val IDLE = setOf("wait", "look", "list")
    private val QUOTED = Regex("\"([^\"]*)\"")
    private val TITLE = Regex("^办法\\s*[：:](.*)$")
    private val STAY = Regex("^保留\\s*[：:](.*)$")

    private fun label(line: String) = NAMED.find(line)?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }?.trim()?.ifEmpty { null }

    /** Buttons have short names. What is longer is a message, an order, a headline. */
    private fun short(label: String) = if (label.length > LONG_LABEL) NAME else label

    /** Null when it cannot be read. */
    private fun parameters(line: String): Any? {
        val text = CALL.find(line)?.groupValues?.get(2)?.trim() ?: return null
        if (text.isEmpty()) return JSONObject()
        return if (text.startsWith("{")) runCatching { JSONObject(text) }.getOrNull() else text.trim('"', ' ')
    }

    private fun values(of: Any?): List<Any?> = when (of) {
        is JSONObject -> of.keys().asSequence().toList().flatMap { values(of.opt(it)) }
        is JSONArray -> (0 until of.length()).flatMap { values(of.opt(it)) }
        else -> listOf(of)
    }

    private fun masked(value: Any?, choices: Set<String>): String = when (value) {
        is JSONObject -> value.keys().asSequence().joinToString(",", "{", "}") { "\"$it\":${masked(value.opt(it), choices)}" }
        is JSONArray -> if (value.length() == 0) "[]" else "[${masked(value.opt(0), choices)}]"
        is Boolean -> "$value"
        is Number -> "\"$NUMBER\""
        is String -> if (value in choices) "\"$value\"" else "\"$TEXT\""
        else -> "null"
    }
}
