package dev.freehands.check

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.Display
import dev.freehands.access.HandsService
import dev.freehands.access.Nodes
import dev.freehands.control.Hands
import dev.freehands.control.Tier
import dev.freehands.shell.ShellLink

/**
 * Works the probe app and compares with what the probe says it received.
 * Our own "ok" never counts as proof.
 */
class SelfCheck(private val context: Context, private val report: (Step) -> Unit) {
    enum class Mode(val title: String) {
        BASIC("基础权限 · 主屏幕"),
        ENHANCED("增强权限 · 主屏幕"),
        BACKGROUND("增强权限 · 后台屏幕"),
    }

    data class Step(val name: String, val ok: Boolean, val detail: String, val ms: Long)

    private val uri = Uri.parse("content://$PROBE")
    private fun state(): Bundle = context.contentResolver.call(uri, "state", null, null) ?: Bundle()
    private fun count(name: String) = state().getString(name)?.toFloatOrNull() ?: 0f

    /** Waits for the probe's own word, for as long as a slow phone needs. */
    private fun until(ms: Long = 3000, test: () -> Boolean): Boolean {
        val end = SystemClock.uptimeMillis() + ms
        while (SystemClock.uptimeMillis() < end) {
            if (runCatching(test).getOrDefault(false)) return true
            SystemClock.sleep(40)
        }
        return false
    }

    private fun step(name: String, body: () -> String?): Boolean {
        val start = SystemClock.uptimeMillis()
        val problem = runCatching(body).getOrElse { "异常：$it" }
        report(Step(name, problem == null, problem.orEmpty(), SystemClock.uptimeMillis() - start))
        return problem == null
    }

    fun run(mode: Mode) {
        val needed = if (mode == Mode.BASIC) HandsService.service.value else ShellLink.service.value
        if (needed == null) return report(Step(mode.title, false, "权限没有开启", 0))
        val installed = runCatching { context.packageManager.getPackageInfo(PROBE, 0) }.isSuccess
        if (!installed || Hands.nodes(0) == null) {
            return report(Step(mode.title, false, "需要先安装“Freehands 靶子”，并开启无障碍服务", 0))
        }
        var display = Display.DEFAULT_DISPLAY
        Hands.only = if (mode == Mode.BASIC) Tier.BASIC else Tier.ENHANCED
        try {
            if (mode == Mode.BACKGROUND && !step("建立后台屏幕") {
                    display = Hands.openBackgroundDisplay() ?: return@step "系统没有给出新屏幕"
                    null
                }) return
            steps(display, mode)
        } finally {
            if (display != Display.DEFAULT_DISPLAY) Hands.closeBackgroundDisplay(display)
            Hands.only = null
        }
    }

    private fun act(line: String, display: Int): String? =
        Hands.run(line, display).let { if (it.ok) null else "$line → ${it.detail}${it.ask?.let { why -> "（$why）" }.orEmpty()}" }

    private fun node(label: String, display: Int) =
        (Nodes.find(Hands.nodes(display).orEmpty(), label) as? Nodes.Match.One)?.node

    private fun steps(display: Int, mode: Mode) {
        ShellLink.service.value?.forceStop(PROBE)
        // Answers only while the probe runs: HyperOS lets no app wake another. Not running is clean too.
        runCatching {
            if (state().getString("alive") == "1") {
                context.contentResolver.call(uri, "quit", null, null)
                until { state().getString("alive") != "1" }
            }
            context.contentResolver.call(uri, "reset", null, null)
        }
        val opened = step("打开应用") {
            act("open \"$PROBE\"", display)?.let { return@step it }
            if (!until(8000) { state().getString("display") == "$display" && node("点我", display) != null }) {
                "靶子没有出现在屏幕 $display，它在 ${runCatching { state().getString("display") }.getOrNull() ?: "没有运行"}"
            } else null
        }
        if (!opened) return
        step("截图有内容") {
            val shot = Hands.capture(display) ?: return@step "没有截到图"
            if (colours(shot) < 3) "截图是空白的 ${shot.width}×${shot.height}" else null
        }
        step("按坐标点击") {
            val target = node("点我", display) ?: return@step "没读到按钮"
            act("tap ${target.centerX} ${target.centerY}", display) ?: expect("taps", 1f)
        }
        step("按文字点击") { act("tap \"点我\"", display) ?: expect("taps", 2f) }
        step("长按") {
            val target = node("长按我", display) ?: return@step "没读到按钮"
            act("long ${target.centerX} ${target.centerY}", display) ?: expect("longs", 1f)
        }
        step("输入中英文") {
            act("tap \"输入框\"", display)?.let { return@step it }
            if (!until { HandsService.service.value?.focusedNode(display) != null }) return@step "输入框没有获得焦点"
            act("type \"Hello 你好，外卖\"", display)?.let { return@step it }
            if (until { state().getString("text") == "Hello 你好，外卖" }) null else "靶子收到：${state().getString("text")}"
        }
        step("删除一个字") {
            act("press delete", display) ?: if (until { state().getString("text") == "Hello 你好，外" }) null
            else "靶子收到：${state().getString("text")}"
        }
        step("回车") { act("press enter", display) ?: expect("enters", 1f) }
        step("拒绝输入密码") {
            act("tap \"密码\"", display)?.let { if ("没找到" !in it) return@step it }
            val field = Hands.nodes(display).orEmpty().firstOrNull { it.password } ?: return@step "没读到密码框"
            act("tap ${field.centerX} ${field.centerY}", display)?.let { return@step it }
            if (!until { Hands.nodes(display).orEmpty().any { it.password && it.focused } }) return@step "点了密码框，它没有获得焦点"
            val typed = Hands.run("type \"secret\"", display)
            if (typed.ok || count("passwordLength") > 0) "密码框收到了文字" else null
        }
        step("支付之前先提示") {
            val target = node("立即支付", display) ?: return@step "没读到按钮"
            for (line in listOf("tap \"立即支付\"", "tap ${target.centerX} ${target.centerY}")) {
                val asked = Hands.run(line, display)
                if (asked.ok || asked.ask == null) return@step "$line 没有提示"
            }
            SystemClock.sleep(300)
            if (count("pays") != 0f) "提示之前就按下了支付" else null
        }
        val gestures = mode != Mode.BASIC || HandsService.service.value?.controlsOnly != true
        if (gestures) step("双指放大") { act("zoom in", display) ?: if (until { count("scale") > 1.3f }) null else "缩放比例 ${state().getString("scale")}" }
        step("滚动") { act("scroll down", display) ?: if (until { count("scrollY") > 200f }) null else "滚动位置 ${state().getString("scrollY")}" }
        if (gestures) step("手势开始前就停止") {
            // Stop lands while the line is still reading the screen.
            val before = count("taps")
            val size = Hands.size(display) ?: return@step "读不到屏幕大小"
            var worst = 0L
            repeat(10) { i ->
                val start = SystemClock.uptimeMillis()
                val stopper = Thread { SystemClock.sleep(5 + i * 15L); Hands.stop("自检") }.apply { start() }
                val outcome = Hands.run("swipe ${size[0] / 2} ${size[1] / 2} ${size[0] / 2} ${size[1] / 2 - 50} 3000", display)
                stopper.join()
                if (outcome.ok || outcome.detail != "已停止") return@step "第 ${i + 1} 次没有停住：${outcome.detail}"
                worst = maxOf(worst, SystemClock.uptimeMillis() - start)
            }
            if (worst > 1500) "最慢 $worst 毫秒才停下" else if (count("taps") != before) "停止后仍点到了按钮" else null
        }
        if (!gestures) step("中途停止等待") {
            val stopper = Thread { SystemClock.sleep(300); Hands.stop("自检") }.apply { start() }
            val outcome = Hands.run("wait 3000", display)
            stopper.join()
            if (!outcome.ok && outcome.detail == "已停止") null else "没有停住"
        } else step("中途停止") {
            val size = Hands.size(display) ?: return@step "读不到屏幕大小"
            val downs = count("downs")
            val before = count("cancels")
            var stopped = 0L
            // Stop only once the probe says the finger is really down on it.
            val stopper = Thread {
                if (until { count("downs") > downs }) {
                    SystemClock.sleep(300)
                    stopped = SystemClock.uptimeMillis()
                    Hands.stop("自检")
                }
            }.apply { start() }
            val outcome = Hands.run("swipe ${size[0] / 2} ${size[1] / 2} ${size[0] / 2} ${size[1] / 4} 8000", display)
            val ended = SystemClock.uptimeMillis()
            stopper.join()
            when {
                stopped == 0L -> "靶子没有感觉到手指：${outcome.detail}"
                outcome.ok || outcome.detail != "已停止" -> "滑动没有被停止：${outcome.detail}"
                ended - stopped > 500 -> "停止用了 ${ended - stopped} 毫秒"
                !until { count("cancels") > before } -> "靶子没有收到取消"
                else -> null
            }
        }
        step("返回键") {
            // With the keyboard up, the first Back belongs to the keyboard.
            if (HandsService.service.value?.keyboardTop(display) != null) {
                act("press back", display)?.let { return@step it }
                if (!until { HandsService.service.value?.keyboardTop(display) == null }) return@step "键盘没有收起"
                if (count("backs") != 0f) return@step "收键盘的返回键传到了应用"
            }
            act("press back", display) ?: expect("backs", 1f)
        }
        if (mode == Mode.BACKGROUND) step("不影响主屏幕") {
            val front = Hands.nodes(Display.DEFAULT_DISPLAY).orEmpty()
            if (front.any { it.packageName == PROBE }) "靶子跑到了主屏幕上" else null
        }
        step("受保护页面保持不可见") {
            repeat(3) { if (node("受保护页面", display) == null) act("scroll up", display) }
            act("tap \"受保护页面\"", display)?.let { return@step it }
            if (!until { state().getString("secure") == "1" }) return@step "靶子没有进入受保护状态"
            SystemClock.sleep(700)
            val service = HandsService.service.value ?: return@step "无障碍服务已断开"
            if (service.front(display) != PROBE) return@step "靶子已不在前台"
            val bounds = service.appBounds(display) ?: return@step "没有找到靶子窗口"
            val size = Hands.size(display) ?: return@step "读不到屏幕大小"
            val shot = Hands.capture(display) ?: return@step null
            if (!bounds.intersect(0, 0, size[0], size[1])) return@step "靶子窗口不在屏幕内"
            if (visible(shot, bounds, size)) "受保护的内容出现在截图里" else null
        }
        ShellLink.service.value?.forceStop(PROBE)
    }

    private fun expect(name: String, value: Float): String? =
        if (until { count(name) == value }) null else "靶子记录 $name=${state().getString(name) ?: "无"}，应为 ${value.toInt()}（手指按下 ${state().getString("downs") ?: 0} 次，最后在 ${state().getString("lastDown")}）"

    private fun colours(shot: Bitmap): Int {
        val seen = HashSet<Int>()
        for (y in 0 until shot.height step 7) for (x in 0 until shot.width step 7) seen += shot.getPixel(x, y)
        return seen.size
    }

    private fun visible(shot: Bitmap, bounds: android.graphics.Rect, size: IntArray): Boolean {
        val dx = bounds.width() / 10
        val dy = bounds.height() / 4
        for (y in bounds.top + dy until bounds.bottom - dy step 5) for (x in bounds.left + dx until bounds.right - dx step 5) {
            val p = shot.getPixel(x * shot.width / size[0], y * shot.height / size[1])
            if ((p shr 16 and 255) + (p shr 8 and 255) + (p and 255) > 60) return true
        }
        return false
    }

    companion object {
        const val PROBE = "dev.freehands.probe"
    }
}
