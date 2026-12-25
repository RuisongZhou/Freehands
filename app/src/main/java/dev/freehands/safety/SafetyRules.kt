package dev.freehands.safety

import dev.freehands.access.Node

/**
 * What always asks the user first. Fixed words, no model: a later planner may
 * add reasons to ask, never take one of these away.
 */
object SafetyRules {
    private val groups = listOf(
        "付款" to Regex(
            "支付|付款|结算|买单|下单|提交订单|转账|充值|提现|购买|立即订阅|\\b(pay|checkout|purchase|buy|place order|order now|transfer|subscribe)\\b",
            RegexOption.IGNORE_CASE,
        ),
        "发送" to Regex("发送|发布|发表|群发|\\b(send|post|publish|reply)\\b", RegexOption.IGNORE_CASE),
        "删除" to Regex(
            "删除|清空|抹掉|恢复出厂|格式化|注销|卸载|\\b(delete|erase|wipe|factory reset|uninstall|remove)\\b",
            RegexOption.IGNORE_CASE,
        ),
        "安装或授权" to Regex(
            "安装|允许|授权|始终允许|\\b(install|allow|grant|authori[sz]e)\\b",
            RegexOption.IGNORE_CASE,
        ),
        "登录凭据" to Regex("登录|密码|验证码|\\b(log ?in|sign ?in|password|passcode|pin)\\b", RegexOption.IGNORE_CASE),
    )

    /** Why pressing what is under the finger asks first, or null. */
    fun reasonToAsk(under: List<Node>): String? {
        for (node in under) {
            if (node.password || node.editable) continue  // focusing a field sends nothing
            // A whole page is under every finger; only things one presses count.
            if (!node.clickable && node.label.length > 24) continue
            val group = groups.firstOrNull { it.second.containsMatchIn(node.label) } ?: continue
            return "${group.first}：${node.label.take(40)}"
        }
        return null
    }
}
