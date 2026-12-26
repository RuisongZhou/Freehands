package dev.freehands.control

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import dev.freehands.shell.IShellService
import org.json.JSONArray
import org.json.JSONObject

/**
 * What the apps on this phone offer to be called directly: Android's
 * AppFunctions, from Android 16 on. One call does what takes many taps, and
 * says how it went. Only the system's own assistant and the shell user may
 * call them, so this needs the helper; without it, or where an app offers
 * nothing, the screen is worked as ever.
 */
object Functions {
    /** `name` is what the model writes, and tells it from all others. `about` and `parameters` are the app's own words. */
    data class Function(val app: String, val packageName: String, val id: String, val name: String, val about: String, val parameters: List<String>)

    private const val KEEP_MS = 10 * 60_000L
    private var from: IShellService? = null
    private var at = 0L
    private var all: List<Function> = emptyList()

    /** All that can be called now. Takes about a second the first time, so it is read ahead. */
    @Synchronized
    fun of(context: Context, helper: IShellService): List<Function> {
        val now = SystemClock.uptimeMillis()
        if (helper === from && now - at < KEEP_MS) return all
        val manager = context.packageManager
        all = runCatching {
            val text = ParcelFileDescriptor.AutoCloseInputStream(helper.functions()).bufferedReader().use { it.readText() }
            parse(text) { app -> runCatching { manager.getApplicationLabel(manager.getApplicationInfo(app, 0)).toString() }.getOrDefault(app) }
        }.onFailure { Log.w("Freehands", "functions: ${it.message?.take(200)}") }.getOrDefault(emptyList())
        from = helper
        at = now
        Log.i("Freehands", "functions: ${all.size} in ${SystemClock.uptimeMillis() - now} ms")
        return all
    }

    // ------------------------------------------------- what the system lists

    private const val STATIC = "AppFunctionStaticMetadata"
    private const val RUNTIME = "AppFunctionRuntimeMetadata"
    private const val COMPONENT = "AppFunctionComponentMetadata"
    private const val DISABLED = 2L

    /** Everything in it is a list, most of one. */
    private fun JSONObject.one(name: String): Any? = when (val value = opt(name)) { is JSONArray -> value.opt(0); else -> value }
    private fun JSONObject.text(name: String) = one(name)?.toString().orEmpty().trim()
    private fun JSONObject.list(name: String): List<Any> = (opt(name) as? JSONArray)?.let { all -> (0 until all.length()).map(all::get) }.orEmpty()
    private fun JSONObject.objects(name: String) = list(name).filterIsInstance<JSONObject>()

    /**
     * Left out: what is switched off, what says nothing about itself, the
     * large generic settings interface (`device_state`), and what only
     * returns a link to a page, which the shell does not hand on. Empty for a
     * system that has no such list.
     */
    fun parse(text: String, label: (String) -> String): List<Function> {
        val apps = runCatching { JSONObject(text) }.getOrNull() ?: return emptyList()
        val found = ArrayList<Function>()
        for (app in apps.keys()) {
            val parts = (apps.optJSONArray(app) ?: continue).let { all -> (0 until all.length()).mapNotNull(all::optJSONObject) }
                .map { part -> part.keys().asSequence().toList().associate { it.substringBefore('-') to part.optJSONObject(it) } }
            val types = parts.flatMap { it.entries }.filter { it.key.startsWith(COMPONENT) }
                .flatMap { it.value?.objects("dataTypes").orEmpty() }.associate { it.text("name") to it.one("dataTypeMetadata") as? JSONObject }
            val name = label(app)
            for (part in parts) {
                val it = part[STATIC] ?: continue
                val state = part[RUNTIME]?.let { r -> r.keys().asSequence().mapNotNull(r::optJSONObject).firstOrNull() ?: r }?.one("enabled")?.toString()?.toLongOrNull() ?: 0L
                if (state == DISABLED || state == 0L && it.one("enabledByDefault") == false) continue
                val about = it.text("description")
                if (it.text("schemaCategory") == "device_state" || about.isEmpty() && it.text("schemaName").isEmpty()) continue
                if (it.objects("response").flatMap { r -> r.objects("valueType") }.any { t -> isPage(t, types, 0) }) continue
                val id = it.text("functionId")
                val parameters = it.objects("parameters").map { p ->
                    parameter(p.text("name"), p.one("dataTypeMetadata") as? JSONObject, p.one("isRequired") == true, p.text("description"), types, 0)
                }
                found += Function(name, app, id, id.substringAfterLast('#').substringAfterLast('/'), about, parameters)
            }
        }
        val shared = found.groupingBy { it.name }.eachCount()
        return found.sortedBy { it.app }.map { if (shared[it.name] == 1) it else it.copy(name = "${it.name}_${it.packageName.substringAfterLast('.')}") }
    }

    private const val OBJECT = 3
    private const val LIST = 10
    private const val REFERENCE = 11
    private const val PAGE = 13
    private const val DEEP = 3
    private val KINDS = mapOf(1 to "true/false", 4 to "小数", 5 to "小数", 6 to "整数", 7 to "整数", 8 to "文字", LIST to "列表", OBJECT to "对象")

    private fun JSONObject.kind() = text("type").toIntOrNull() ?: 0

    private fun resolve(type: JSONObject, types: Map<String, JSONObject?>): JSONObject =
        if (type.kind() == REFERENCE) types[type.text("dataTypeReference")] ?: type else type

    private fun isPage(type: JSONObject, types: Map<String, JSONObject?>, depth: Int): Boolean {
        val real = resolve(type, types)
        return real.kind() == PAGE || depth < DEEP && (
            (real.objects("allOf") + real.objects("oneOf") + real.objects("itemType")).any { isPage(it, types, depth + 1) } ||
                real.objects("properties").any { p -> (p.one("dataTypeMetadata") as? JSONObject)?.let { isPage(it, types, depth + 1) } == true }
            )
    }

    /** Some apps call a parameter required and take null for it: then it need not be there. */
    private fun parameter(name: String, type: JSONObject?, required: Boolean, about: String, types: Map<String, JSONObject?>, depth: Int): String {
        val real = type?.let { resolve(it, types) }
        val item = real?.takeIf { it.kind() == LIST }?.let { it.one("itemType") as? JSONObject }?.let { resolve(it, types) }
        val kind = (KINDS[real?.kind()] ?: "其他") + (item?.let { "，每一项是${KINDS[it.kind()] ?: "其他"}" } ?: "")
        val choices = real?.list("enumValues").orEmpty()
        val inside = (item ?: real)?.takeIf { it.kind() == OBJECT && depth < DEEP }?.let { of ->
            val must = of.list("required").map { it.toString() }
            of.objects("properties").joinToString("；", "{", "}") { p ->
                val t = p.one("dataTypeMetadata") as? JSONObject
                parameter(p.text("name"), t, p.text("name") in must, t?.text("description").orEmpty(), types, depth + 1)
            }
        }
        val said = listOfNotNull(about.lineSequence().joinToString(" ") { it.trim() }.take(300).ifEmpty { null }, choices.joinToString("/", "可选 ").takeIf { choices.isNotEmpty() }, inside)
        return "$name（$kind${if (required && type?.one("isNullable") != true) "，必填" else ""}）${if (said.isEmpty()) "" else "：" + said.joinToString(" ")}"
    }

    // ------------------------------------------------------ for the model

    /** One line each, numbered from 1, for the question which of them could be of use. */
    fun catalogue(all: List<Function>): String {
        var app = ""
        return all.withIndex().joinToString("\n") { (i, it) ->
            val head = if (it.app != app) "【${it.app}】\n" else ""
            app = it.app
            val short = it.about.removePrefix("用途：").split('。', '\n')[0].trim().take(40)
            "$head${i + 1} ${it.name}${if (short.isEmpty()) "" else "：$short"}"
        }
    }

    /** All there is to know to call these few. */
    fun describe(some: List<Function>) = some.joinToString("\n") {
        "${it.name}（${it.app}）：${it.about.lineSequence().joinToString(" ") { line -> line.trim() }.take(700)}" +
            it.parameters.joinToString("") { p -> "\n  $p" }.ifEmpty { "\n  没有参数" }
    }

    /** What it returned, without the wrapping. */
    fun result(text: String): String {
        val whole = runCatching { JSONObject(text) }.getOrNull() ?: return text
        val value = bare(whole.opt("androidAppfunctionsReturnValue") ?: whole)
        return value.toString().replace("\\/", "/").takeIf { it != "{}" && it != "[]" } ?: "完成，没有返回内容"
    }

    private fun bare(value: Any?): Any? = when (value) {
        is JSONArray -> if (value.length() == 1) bare(value.get(0)) else JSONArray().also { all -> for (i in 0 until value.length()) all.put(bare(value.get(i))) }
        is JSONObject -> JSONObject().also { all -> value.keys().forEach { all.put(it, bare(value.get(it))) } }
        else -> value
    }

    private val PROBLEM = Regex("Exception: (.*?)\\s*\\(code (\\d+)\\)", RegexOption.DOT_MATCHES_ALL)

    /** Why it did not go, and whether that was before anything was done: codes from 1000 to 1999 are about the call itself. */
    fun problem(text: String): Pair<String, Boolean> {
        val (why, code) = PROBLEM.find(text)?.destructured ?: return text.lineSequence().firstOrNull().orEmpty().take(300).ifEmpty { "没有回应" } to ("JSONException" in text)
        return "${why.take(300).ifEmpty { "应用报告出错" }}（$code）" to (code.length == 4 && code.startsWith("1"))
    }
}
