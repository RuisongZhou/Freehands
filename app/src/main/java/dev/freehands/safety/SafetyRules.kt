package dev.freehands.safety

import dev.freehands.access.Node
import org.json.JSONArray
import org.json.JSONObject

/**
 * What cannot be taken back, and so is announced: it goes ahead by itself, but
 * the user gets a moment to cancel it. Everything else is done at once. Fixed
 * words, no model: a later planner may add to them, never take one away.
 */
object SafetyRules {
    const val PAY = "付款"
    private val groups = listOf(
        PAY to Regex(
            "支付|付款|结算|买单|下单|提交订单|转账|充值|提现|购买|立即订阅|\\b(pay|checkout|purchase|buy|place order|order now|transfer|subscribe)\\b",
            RegexOption.IGNORE_CASE,
        ),
        "发送" to Regex("发送|发布|发表|群发|\\b(send|post|publish|reply)\\b", RegexOption.IGNORE_CASE),
        "删除" to Regex(
            "删除|清空|抹掉|恢复出厂|格式化|注销|卸载|\\b(delete|erase|wipe|factory reset|uninstall|remove)\\b",
            RegexOption.IGNORE_CASE,
        ),
        "安装" to Regex("安装|\\binstall\\b", RegexOption.IGNORE_CASE),
    )

    /** Why pressing what is under the finger is announced first, or null. */
    fun reason(under: List<Node>): String? {
        for (node in under) {
            if (node.password || node.editable) continue  // focusing a field sends nothing
            // A whole page is under every finger; only things one presses count.
            val long = node.label.length > 24
            if (!node.clickable && long) continue
            val group = groups.firstOrNull { it.second.containsMatchIn(node.label) } ?: continue
            // A row of a list says what is in it: "draft to be sent to ...". It is opened, nothing is sent.
            if (long && group.first != PAY && !node.role.contains("Button")) continue
            return "${group.first}：${node.label.take(40)}"
        }
        return null
    }

    private val calls = listOf(
        PAY to Regex("\\b(pay|payment|checkout|purchase|buy|(place|create|submit|confirm) order|recharge|withdraw|subscribe)\\b|支付|付款|转账|充值|购买", RegexOption.IGNORE_CASE),
        "发送" to Regex("\\b(send|post|publish|reply|submit)\\b|发送|发布", RegexOption.IGNORE_CASE),
        "删除" to Regex("\\b(delete|erase|wipe|uninstall|remove|clear|reset|purge)\\b|删除|清空|卸载", RegexOption.IGNORE_CASE),
        "安装" to Regex("\\binstall\\b|安装", RegexOption.IGNORE_CASE),
    )
    private val HUMP = Regex("(?<=[a-z0-9])(?=[A-Z])|[_\\-.]")
    private val CHOICE = Regex("[A-Za-z][A-Za-z0-9_\\-]*|\\p{IsHan}{1,4}")

    /**
     * The same for a function of an app, which has no button to read. It goes
     * by the function's name, by which parameters are set, and by values that
     * read like a choice ("uninstall"), not by what the user wrote.
     */
    fun reason(app: String, function: String, parameters: JSONObject): String? {
        val set = ArrayList<Pair<String, String>>()
        fun collect(name: String, value: Any?) {
            when (value) {
                null, JSONObject.NULL, false, "" -> Unit
                is JSONObject -> value.keys().forEach { collect(it, value.opt(it)) }
                is JSONArray -> (0 until value.length()).forEach { collect(name, value.opt(it)) }
                else -> set += name to value.toString()
            }
        }
        collect("", parameters)
        val words = (listOf(function.substringAfterLast('#')) + set.map { it.first } + set.map { it.second }.filter(CHOICE::matches)).joinToString(" ; ") { it.replace(HUMP, " ") }
        val group = calls.firstOrNull { it.second.containsMatchIn(words) } ?: return null
        return "${group.first}：$app（${set.joinToString("，") { it.second }.ifEmpty { function.substringAfterLast('#') }.take(300)}）"
    }
}
