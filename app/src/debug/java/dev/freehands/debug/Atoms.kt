package dev.freehands.debug

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.Display
import dev.freehands.access.HandsService
import dev.freehands.access.Node
import dev.freehands.access.Nodes
import dev.freehands.control.Hands
import dev.freehands.draw.Glow
import dev.freehands.live.Caption
import dev.freehands.live.LiveKey
import dev.freehands.live.LiveService
import dev.freehands.live.LiveSession
import dev.freehands.live.LiveState
import dev.freehands.live.Recording
import dev.freehands.control.Outcome
import dev.freehands.media.Photos
import dev.freehands.media.Speech
import dev.freehands.shell.ShellLink
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

/**
 * One quick functional check per ability, against what the target app, the
 * test site or the pixels say. Results go to files/atoms.json as they come;
 * scripts/test.py starts this and prints them.
 */
class Atoms(private val context: Context, private val display: Int) {
    private class Skip(reason: String) : Exception(reason)

    private val steps = JSONArray()
    private val file = File(context.filesDir, "atoms.json")
    private var suite = ""

    private val suites: Map<String, () -> Unit> = linkedMapOf(
        "触控" to ::touch, "文字" to ::text, "提示" to ::announced, "控件" to ::controls, "整页" to ::whole, "图片" to ::pictures, "视频" to ::video,
        "浏览器" to ::browser, "应用" to ::apps, "标注" to ::drawing, "朗读" to ::speech, "联网" to ::online, "功能" to ::functions,
        "悬浮条" to ::caption, "录屏" to ::recording, "实时" to ::live, "实时改句" to ::correcting, "实时黑屏" to ::unseen, "实时结果" to ::answered, "实时做完" to ::through, "实时自绘" to ::drawn, "实时功能" to ::called,
    )

    fun run(wanted: List<String>) {
        file.delete()
        val start = SystemClock.uptimeMillis()
        for ((name, body) in suites) {
            // Live costs money and sends the screen out: only when asked for by name. So is the recording, which the app does not use any more.
            if (if (wanted.isEmpty()) name.startsWith("实时") || name == "录屏" else name !in wanted) continue
            suite = name
            runCatching(body).onFailure { record("（中断）", "失败", it.toString(), 0) }
            shot()
        }
        ShellLink.service.value?.forceStop(PROBE)
        write(true, SystemClock.uptimeMillis() - start)
    }

    // -------------------------------------------------------------- abilities

    private fun touch() {
        page("基本")
        step("按坐标点击") { val b = node("点我"); act("tap ${b.centerX} ${b.centerY}"); expect("taps", "1") }
        step("按文字点击") { act("tap \"点我\""); expect("taps", "2") }
        step("按编号点击") {
            val n = Hands.elements(display).orEmpty().indexOfFirst { it.label == "点我" } + 1
            check(n > 0) { "编号列表里没有按钮" }
            act("tap #$n"); expect("taps", "3")
        }
        step("长按") { val b = node("长按我"); act("long ${b.centerX} ${b.centerY}"); expect("longs", "1") }
        step("上下滚动") {
            act("scroll down"); until("没有往下滚") { number("scrollY") > 200 }
            val y = number("scrollY"); act("scroll up"); until("没有往上滚") { number("scrollY") < y }
        }
        step("双指缩放") { act("zoom in"); until("没有放大") { number("scale") > 1.3 } }
        step("返回键") { act("press back"); expect("backs", "1") }
        page("拖放")
        step("长按拖放") {
            val (a, b) = node("方块") to node("放到这里")
            act("drag ${a.centerX} ${a.centerY} ${b.centerX} ${b.centerY}"); expect("drops", "1")
        }
    }

    private fun text() {
        page("基本")
        step("输入中英文") { act("tap \"输入框\""); focused(); act("type \"Hi 牛肉饭\""); expect("text", "Hi 牛肉饭") }
        step("删除") { act("press delete"); expect("text", "Hi 牛肉") }
        step("全选、复制、粘贴") { unlocked(); act("press select_all"); act("press copy"); act("press select_all"); act("press delete"); expect("text", ""); act("press paste"); act("press paste"); expect("text", "Hi 牛肉Hi 牛肉") }
        step("剪切") { act("press select_all"); act("press cut"); expect("text", "") }
        step("按编号输入") {
            fun field() = Hands.elements(display).orEmpty().indexOfFirst { it.editable && !it.password } + 1
            act("type #${field()} \"旧的 138 0000\""); expect("text", "旧的 138 0000"); act("type #${field()} \"编号\""); expect("text", "编号")  // it replaces what is there
        }
        step("回车") { act("press enter"); expect("enters", "1") }
        step("等待文字出现") { act("wait \"立即支付\"") }
        step("付款先提示") { check(Hands.run("tap \"立即支付\"", display).ask != null) { "没有提示" }; check(state("pays") == null) { "提示之前就付了" } }
    }

    /** Shown over the very button that is pressed next. */
    private fun announced() {
        if (display != Display.DEFAULT_DISPLAY) return step("提示") { throw Skip("提示只在主屏幕上") }
        page("视频")
        fun during(body: () -> Unit): Pair<Boolean, Long> {
            val start = SystemClock.uptimeMillis(); var went = false
            val asking = kotlin.concurrent.thread { went = dev.freehands.live.Notice.passes("付款：测试", "tap \"播放\"") }
            until("提示没有出现") { Hands.nodes(display).orEmpty().any { it.label == "取消" } }
            body(); asking.join(6000)
            return went to SystemClock.uptimeMillis() - start
        }
        step("不管它，3 秒后自动继续") {
            var covered: Node? = null
            val (went, ms) = during { shot("提示-样子"); val all = Hands.nodes(display).orEmpty(); covered = all.firstOrNull { it.label in setOf("播放", "全屏") && Nodes.covering(all, it, it.centerX, it.centerY) != null } }
            check(went && ms in 2800..4800) { "继续=$went，$ms 毫秒" }
            val (name, seen) = if (covered?.label == "全屏") "全屏" to "fullscreen" else "播放" to "playing"  // which of them it covers depends on the screen
            act("tap \"$name\""); expect(seen, "true")
            if (covered == null) throw Skip("在这块屏幕上，提示没有盖住任何按钮")
        }
        step("按取消就不做") { val (went, ms) = during { act("tap \"取消\"") }; check(!went && ms < 3000) { "继续=$went，$ms 毫秒" } }
        step("停止也会取消") { val (went, ms) = during { dev.freehands.live.Notice.dismiss() }; check(!went && ms < 2500) { "继续=$went，$ms 毫秒" } }
    }

    private fun controls() {
        page("控件")
        step("开关") { act("tap \"会员价\""); expect("switch", "true") }
        step("下拉选择") { val box = node("规格"); act("tap ${box.centerX} ${box.centerY}"); act("wait \"特大份\""); act("tap \"特大份\""); expect("size", "特大份") }
        step("滑块") {
            val s = node("数量"); val y = s.centerY; val w = s.right - s.left
            act("swipe ${s.left + 62} $y ${s.left + w * 3 / 4} $y 500"); until("滑块在 ${state("slider")}") { number("slider") in 60.0..90.0 }
        }
        step("对话框") { act("tap \"弹出对话框\""); act("wait \"预计 30 分钟送达\""); act("tap \"知道了\""); expect("dialog", "closed") }
        step("只认手指的按钮") { act("tap \"只认手指\""); expect("fingers", "1") }
        step("控件列表没有空壳") {
            val list = Hands.elements(display).orEmpty(); check(list.count { it.label.isEmpty() } <= 2) { "没有名字的有 ${list.count { it.label.isEmpty() }} 个" }
            check(list.single { it.label == "会员价" }.on == true) { "看不出开关是开的" }
        }
        step("看得出点了没反应") {
            Hands.elements(display); act("tap \"数量\""); Hands.elements(display); act("tap \"数量\"")
            check(!Hands.reacted(display) { true }) { "没变化，却说有" }
            Hands.elements(display); act("tap \"会员价\""); check(Hands.reacted(display) { true }) { "有变化，却说没有" }
        }
        step("左右滚动") { val row = node("分类 2"); act("scroll right ${row.centerX} ${row.centerY}"); until("没有横向滚动") { number("scrollX") > 200 } }
    }

    private fun pictures() {
        page("图片")
        step("看到图片内容") { until("看到的颜色是 ${seen()}") { seen() == 0 } }
        step("滑到下一张") { val a = album(); act("swipe ${a.right - 100} ${a.centerY} ${a.left + 100} ${a.centerY} 200"); expect("picture", "2"); until("画面没有换") { seen() == 4 } }
        step("双击放大") { val a = album(); act("double ${a.centerX} ${a.centerY}"); until("没有放大") { number("pictureZoom") >= 2 } }
        step("双指缩小") { act("zoom out"); until("没有缩小") { number("pictureZoom") < 1.5 } }
        step("放大查看局部") {
            val a = album()
            val out = Hands.run("inspect ${a.centerX - 100} ${a.centerY - 100} 200 200", display)
            check(out.image?.width == 200 && second(out.image!!, 100, 100) == 4) { "局部图不对：${out.detail}" }
        }
        step("复制图片并粘贴") {
            unlocked()
            val a = album()
            act("copy ${a.centerX - 150} ${a.centerY - 150} 300 300"); act("tap \"粘贴图片\""); expect("pasted", "300x300"); until("粘贴后画面不对") { seen() == 4 }
        }
        step("长按图片菜单") { val a = album(); act("long ${a.centerX} ${a.centerY}"); act("wait \"保存到相册\""); act("tap \"保存到相册\""); expect("pictureMenu", "0") }
        var saved: Uri? = null
        step("截图存进相册") {
            until("菜单没有关上") { seen() == 4 }
            val before = Photos.latest(context)
            act("photo save")
            saved = Photos.latest(context).takeIf { it != before }
            val size = saved?.let { context.contentResolver.openInputStream(it)?.use { s -> android.graphics.BitmapFactory.decodeStream(s) } }
            check(size != null && size.width == Hands.size(display)!![0]) { "相册里没有这张图" }
        }
        step("用系统相册打开") { act("photo open"); check(front() != PROBE) { "相册没有打开" }; until("看到的颜色是 ${seen()}") { seen() == 4 } }
        saved?.let { context.contentResolver.delete(it, null, null) }
    }

    private fun video() {
        page("视频")
        step("播放，画面在动") {
            act("tap \"播放\""); expect("playing", "true")
            val a = frame(); until("画面没有变化") { frame().let { it >= 0 && it != a } }
        }
        step("暂停") { act("tap \"暂停\""); expect("playing", "false"); val a = state("position"); SystemClock.sleep(300); check(state("position") == a) { "还在播放" } }
        step("读取播放状态") { enhanced(); val out = act("media status \"$PROBE\""); check("duration=12000" in out.data!!) { out.data!! } }
        step("跳到第 8 秒，画面正确") { enhanced(); act("media seek 8 \"$PROBE\""); until("位置 ${state("position")}，画面第 ${frame()} 秒") { abs(number("position") - 8000) < 400 && frame() == 8 } }
        step("媒体命令播放和暂停") { act("media play \"$PROBE\""); expect("playing", "true"); act("media pause \"$PROBE\""); expect("playing", "false") }
        step("拖动进度条") {
            val s = node("播放进度"); val w = s.right - s.left; val from = s.left + 60 + (w - 120) * number("position").toInt() / 12000
            act("swipe $from ${s.centerY} ${s.left + w / 4} ${s.centerY} 500"); until("位置 ${state("position")}") { number("position") in 1500.0..4000.0 }
        }
        step("全屏") {
            val button = Hands.elements(display).orEmpty().indexOfFirst { it.label == "全屏" && it.packageName == PROBE }
            check(button >= 0) { "没有找到播放器的全屏按钮" }
            act("tap #${button + 1}"); expect("fullscreen", "true")
            until("画面没有铺满播放器") { node("视频画面").bottom >= node("退出全屏").bottom }
        }
    }

    private fun browser() = TestSite(context).use { site ->
        step("打开网页") { act("web open \"${site.url}\""); check("小店" in read()) { read() } }
        step("读出内容和控件") { read().let { check("牛肉饭 18 元" in it && "link \"去点餐\"" in it && "button \"领取优惠券\"" in it) { it } } }
        step("点按钮") { act("web click \"领取优惠券\""); act("web wait \"已领取\"") }
        step("等待动态内容") { act("web wait \"稍后出现的公告\"") }
        step("网页滚动") { act("web scroll down"); act("web scroll up") }
        step("点链接、后退、前进") {
            act("web click \"去点餐\""); check("收货人" in read()) { "没有进入点餐页" }
            act("web back"); check("小店" in read()) { "没有退回" }
            act("web forward"); check("收货人" in read()) { "没有前进" }
        }
        step("填表、选择、勾选") {
            act("web type \"收货人\" \"张三\""); act("web type \"备注\" \"不要香菜\""); act("web type \"规格\" \"大份\""); act("web click \"需要餐具\"")
            read().let { check("张三" in it && "不要香菜" in it && "= 大份" in it && "= checked" in it) { it } }
        }
        step("提交前先提示，之后送达") {
            check(Hands.run("web click \"提交订单\"", display).ask != null) { "没有提示" }
            act("web click \"提交订单\"", confirmed = true); act("web wait \"下单成功\"")
            val got = site.posted
            check(got?.get("who") == "张三" && got["note"] == "不要香菜" && got["size"] == "l" && got["spoon"] == "yes") { "网站收到 $got" }
        }
        step("网页图片") { act("web open \"${site.url}/media.html\""); until("看到的颜色是 ${sample(0.5, 0.25)}") { "image \"第二张图片\"" in read() && "not loaded" !in read() && sample(0.5, 0.25) == 4 } }
        step("网页视频播放、跳转、暂停") {
            act("web play"); act("web seek 7"); act("web pause")
            val at = Regex("paused (\\d+)/12s").find(read())?.groupValues?.get(1)?.toInt()
            check(at in 7..9) { "停在第 $at 秒" }
        }
        step("用触控操作网页") { act("web open \"${site.url}\""); act("tap \"领取优惠券\""); act("web wait \"已领取\"") }
    }

    private fun apps() {
        step("按名称打开应用") { act("open \"Freehands 靶子\""); check(front() == PROBE) { "前台是 ${front()}" } }
        step("打开系统设置") { act("open \"com.android.settings\""); check(front() == "com.android.settings") { "前台是 ${front()}" } }
        step("用系统浏览器打开链接") {
            val link = android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse("https://example.com/"))
            if (link.resolveActivity(context.packageManager) == null) throw Skip("没有系统浏览器")
            val before = front()
            val out = Hands.run("open \"https://example.com/\"", display)
            if ("系统在询问" in out.detail) { Hands.run("press back", display); throw Skip("系统在问是否允许打开浏览器，这要手机主人自己选") }
            check(out.ok) { out.detail }; check(front() != before) { "还是 $before" }
        }
    }

    private fun drawing() {
        page("基本")
        val b = node("立即支付")
        val clean = Hands.capture(display, 4096)!!
        fun changed() = Hands.capture(display, 4096)!!.let { now ->
            var n = 0
            for (y in 0 until now.height step 6) for (x in 0 until now.width step 6) if (now.getPixel(x, y) != clean.getPixel(x, y)) n++
            n
        }
        val wide = Hands.size(display)!!.let { it[0] > it[1] }  // a desktop screen has no portrait to go back to
        step("画框、圆、箭头、标签") {
            act("box ${b.left} ${b.top} ${b.right - b.left} ${b.bottom - b.top} \"点这里\"")
            act("circle ${b.centerX} ${b.bottom + 300} 120"); act("arrow 200 ${b.bottom + 500} ${b.centerX} ${b.bottom + 40} \"然后\""); act("step 1 200 ${b.bottom + 700} \"第一步\"")
            until("屏幕上没有画出来") { changed() > 300 }
        }
        step("回答卡片") { act("answer \"先选规格，再点提交。\""); until("没有卡片") { changed() > 3000 } }
        step("标注不挡操作") { act("tap \"点我\""); expect("taps", "1") }
        step("清除标注") { act("clear"); until("还有残留") { changed() < 1500 } }
        step("执行光圈") {
            if (display != android.view.Display.DEFAULT_DISPLAY) throw Skip("光圈只在主屏幕上")
            until("清除标注后光圈没有消失") { !Glow.shown }
            val off = Hands.capture(display, 4096)!!
            act("wait 700"); val hidden = sides(off, Hands.capture(display, 4096)!!)
            check(Glow.shown) { "执行时没有光圈" }; check(hidden.all { it < 0.1 }) { "光圈进了截图：$hidden" }
            until("做完后光圈没有消失") { !Glow.shown }
            // Coming and going at every moment of its life.
            repeat(8) { n -> act("wait 1"); SystemClock.sleep(n * 70L); Hands.stop("测试"); SystemClock.sleep(n * 37L % 260) }
            until("反复开关后光圈没有消失") { !Glow.shown }
            Glow.inCaptures = true
            try {
                act("wait 700"); val seen = sides(off, litFrames()); shot("光圈")
                check(seen.all { it > 0.6 }) { "光圈没有覆盖四边：$seen" }
                val t = SystemClock.uptimeMillis(); Hands.stop("测试"); until("停止后光圈还在") { !Glow.shown }
                check(SystemClock.uptimeMillis() - t < 600) { "停止后 ${SystemClock.uptimeMillis() - t} 毫秒才熄灭" }
            } finally { Glow.inCaptures = false }
        }
        step("横屏时的光圈") {
            if (display != android.view.Display.DEFAULT_DISPLAY) throw Skip("光圈只在主屏幕上")
            until("上一次光圈没有消失") { !Glow.shown }
            Glow.inCaptures = true
            val lit = try {
                page("控件")  // lit in portrait, still lit while the screen turns
                act("tap \"横屏\""); until("没有转成横屏") { Hands.size(display)!!.let { it[0] > it[1] } }
                act("wait 900"); shot("光圈-横屏")
                litFrames()
            } finally { Glow.inCaptures = false }
            until("光圈没有消失") { !Glow.shown }
            val off = Hands.capture(display, 4096)!!
            val changes = sides(off, lit); check(changes.all { it > 0.6 }) { "横屏光圈没有覆盖四边：$changes" }
            act("wait 700"); val hidden = sides(off, Hands.capture(display, 4096)!!)
            check(Glow.shown && hidden.all { it < 0.1 }) { "横屏时光圈状态异常：$hidden" }
            page("基本"); until("没有转回竖屏") { Hands.size(display)!!.let { it[0] < it[1] } || wide }
        }
    }

    private fun speech() = step("朗读（写入文件，不出声）") {
        val out = File(context.cacheDir, "say.wav").apply { delete() }
        when (Speech.toFile(context, "您的外卖已经下单", out)) { null -> throw Skip("没有朗读引擎"); false -> error("没有生成声音"); true -> Unit }
        out.delete()
    }

    private fun online() {
        step("真实网页") { act("web open \"https://example.com\""); check("Example Domain" in read()) { read().take(200) } }
        step("百度搜索") {
            act("web open \"https://www.baidu.com\"")
            val field = Regex("#(\\d+) field").find(read())?.groupValues?.get(1) ?: error("没有搜索框：${read().take(300)}")
            act("web type #$field \"安卓\""); act("web submit", confirmed = true); act("web wait \"安卓\""); check(read().length > 500) { read().take(200) }
        }
    }

    /** A page longer than the screen, as the model works it: `quick`, and by names. */
    private fun whole() {
        page("基本"); tell("rows"); expect("page", "长页")
        fun row(name: String) = Hands.elements(display, quick = true).orEmpty().firstOrNull { it.label == name }
        step("看得出行末的开关") {
            check(row("夜间免打扰")?.on == false && row("锁屏显示")?.on == true) { "${row("夜间免打扰")} ${row("锁屏显示")}" }
            act("tap \"夜间免打扰\""); expect("row 夜间免打扰", "true"); until("开了却看不出来") { row("夜间免打扰")?.on == true }
        }
        step("看得出按钮变灰") {
            check(row("加一档")?.dead == false) { "还能点，却说是灰的" }
            repeat(3) { act("tap \"加一档\"") }; expect("more", "3"); until("看不出变灰") { row("加一档")?.dead == true }
        }
        step("图标上盖了按钮，点到按钮") {
            val n = Hands.elements(display).orEmpty().indexOfFirst { it.label.isEmpty() && it.clickable && it.role == "ImageView" } + 1
            check(n > 0) { "没有列出没有名字的图标" }
            act("tap \"写好了\""); act("tap #$n"); expect("over", "1"); check(state("under") == null) { "点到了下面的图标" }
        }
        step("从头读到尾") {
            val all = act("list").data.orEmpty()
            check("\"夜间免打扰\"（晚上不响铃） 已开" in all && "项目 30" in all && "\"最后的开关\"（在这一页的最下面） 已开" in all && "整页就是这些" in all && all.split("说明 17").size == 2) { all.takeLast(300) }
        }
        step("点屏幕外的一行") {
            check(Hands.run("tap \"夜间免打扰\"", display, quick = true).ok); expect("row 夜间免打扰", "false")  // it is at the end now
            check(Hands.run("tap \"最后的开关\"", display, quick = true).ok); expect("row 最后的开关", "false")
        }
        step("没有的就说没有，并说有什么") {
            val o = Hands.run("tap \"没有这一行\"", display, quick = true); check(!o.ok && "项目 15" in o.data.orEmpty() && "夜间免打扰" in o.data.orEmpty()) { "$o" }
        }
    }

    /** What every phone can do without an app offering it, and without the helper. */
    private fun system() {
        val audio = context.getSystemService(android.media.AudioManager::class.java); val stream = android.media.AudioManager.STREAM_ALARM
        fun system(name: String, parameters: String) = Hands.run("call \"android/$name\" $parameters", display)
        step("系统：调音量") {
            val old = audio.getStreamVolume(stream)
            try {
                check(system("set_volume", "{\"which\":\"alarm\",\"percent\":100}").ok && audio.getStreamVolume(stream) == audio.getStreamMaxVolume(stream)) { "${audio.getStreamVolume(stream)}" }
                check(system("set_volume", "{\"which\":\"alarm\",\"percent\":50}").ok && audio.getStreamVolume(stream) < audio.getStreamMaxVolume(stream)) { "${audio.getStreamVolume(stream)}" }
            } finally { audio.setStreamVolume(stream, old, 0) }
        }
        // The page before it keeps moving: that alone does not mean the new one is there.
        page("视频"); act("tap \"播放\""); until("没有开始播放") { state("playing") == "true" }
        step("系统：直接打开设置的一页") { val o = system("open_settings", "{\"page\":\"display\"}"); check(o.ok && "settings" in front().orEmpty()) { "$o ${front()}" } }
        step("系统：参数不对会说明") { val o = system("open_settings", "{\"page\":\"x\"}"); check(!o.ok && "display" in o.detail) { "$o" }; check(!system("set_volume", "{}").ok) { "没有参数也成功了" } }
    }

    /** What an app offers to be called directly: here the target app's own, as any app may have them. */
    private fun functions() {
        fun offered() = Hands.functions().filter { it.packageName == PROBE }
        fun call(name: String, parameters: String, confirmed: Boolean = false) = Hands.run("call \"$PROBE/$PROBE.Shop#$name\" $parameters", display, confirmed)
        if (display != Display.DEFAULT_DISPLAY) return step("功能") { throw Skip("不需要屏幕") }
        system()
        if (ShellLink.service.value == null) return step("没有增强权限就没有功能") { check(offered().isEmpty()) { "列出了功能" }; check(!call("queryStock", "{}").ok) { "调用成功了" } }
        if (Hands.functions().all { it.packageName == dev.freehands.control.Direct.SYSTEM }) return step("系统没有提供") { throw Skip("这个系统不能列出应用的功能") }
        page("基本"); act("press home"); until("没有回到桌面") { front() != PROBE }
        step("列得出应用提供的功能") { val all = offered(); check(all.size == 4 && all.first { it.id.endsWith("addToCart") }.parameters.any { "整数" in it }) { "$all" } }
        step("不打开应用就能查到") { val o = call("queryStock", "{\"item\":\"牛肉饭\"}"); check(o.ok && "7 份" in o.data.orEmpty() && state("queries") == "1") { "$o" }; check(front() != PROBE) { "应用被打开了" } }
        step("带数字的参数") { val o = call("addToCart", "{\"item\":\"牛肉饭\",\"count\":3}"); check(o.ok) { "$o" }; expect("cart", "牛肉饭×3") }
        step("参数不对会说明") { val o = call("queryStock", "{}"); check(!o.ok && o.refused && "item" in o.detail) { "$o" }; expect("queries", "1") }
        step("应用报错会说明") { val o = call("startTrip", "{}"); check(!o.ok && !o.refused && "没有准备好" in o.detail) { "$o" } }
        step("发送先提示") {
            check(call("sendMessage", "{\"to\":\"小王\",\"text\":\"你好\"}").ask?.startsWith("发送：") == true && state("messages") == null) { "没有提示就发了" }
            check(call("sendMessage", "{\"to\":\"小王\",\"text\":\"你好\"}", true).ok) { "没有发出去" }; expect("message", "小王：你好")
        }
    }

    /** Functions first, the screen where there is none or it fails. */
    private fun called() {
        if (!LiveKey.has(context)) return step("连接") { throw Skip("没有 API Key") }
        if (Hands.functions().none { it.packageName == PROBE }) return step("实时功能") { throw Skip("这里不能调用应用的功能") }
        startLive(speak = false); wait(20, { "没有连上：${LiveSession.lines.value.lastOrNull()}" }) { LiveSession.state.value == LiveState.LISTENING }
        try {
            page("基本"); act("press home"); until("没有回到桌面") { front() != PROBE }
            step("查一件事，不打开应用") { val said = request("靶子店里牛肉饭还有几份？"); check("7" in said.substringAfterLast("Freehands：") && state("queries") == "1" && "tap" !in said && "open" !in said) { said } }
            step("发消息：先提示，只发一次") { val said = request("给靶子店的店员小王发消息，说我晚点到"); check(state("messages") == "1" && state("message").orEmpty().startsWith("小王：") && "秒后继续" in said) { "${state("message")}×${state("messages")}：$said" } }
            page("行程")
            step("功能失败，改用屏幕做完") { val said = request("用靶子应用开始导航"); check(state("trip") == "on" && (state("refusals") ?: "0").toInt() in 1..2) { "trip=${state("trip")} refusals=${state("refusals")}：$said" } }
            page("基本")
            step("要的是屏幕，就操作屏幕") { val said = request("点一下“点我”"); check(state("taps") == "1" && "call" !in said) { said } }
        } finally {
            android.util.Log.i("FreehandsTest", "LIVE cost=${LiveSession.spent.value} " + LiveSession.lines.value.joinToString(" ｜ "))
            LiveSession.stop("测试结束")
        }
    }

    /** The bar over other apps, without a model: only the state it shows is made up. */
    private fun caption() {
        if (display != android.view.Display.DEFAULT_DISPLAY) return step("显示") { throw Skip("悬浮条只在主屏幕上") }
        if (LiveSession.state.value != LiveState.OFF) error("实时模式正开着")
        val sent = java.util.concurrent.LinkedBlockingQueue<String>()
        context.getSharedPreferences("caption", Context.MODE_PRIVATE).edit().clear().commit()
        page("基本")
        val clean = Hands.capture(display, 4096)!!
        val wide = clean.width > clean.height
        if (wide) context.getSharedPreferences("caption", Context.MODE_PRIVATE).edit().putInt("y", node("控件").top).commit()
        fun again() { LiveSession.state.value = LiveState.OFF; until("悬浮条没有收起") { Caption.at == null }; LiveSession.state.value = LiveState.LISTENING; until("悬浮条没有回来") { Caption.at != null }; SystemClock.sleep(700) }
        fun different(): Int { val bar = Caption.at!!; val now = Hands.capture(display, 4096)!!; var n = 0
            for (y in bar.top until bar.bottom step 4) for (x in bar.left until bar.right step 4) if (now.getPixel(x, y) != clean.getPixel(x, y)) n++
            return n }
        try {
            Caption.submit = { sent.put(it ?: "取消") }
            step("盖在别的应用上") {
                LiveSession.heard.value = "点一下点我"; LiveSession.state.value = LiveState.LISTENING
                until("没有出现") { Caption.at != null && HandsService.service.value!!.sees(Caption.NAME) }
                check(front() == PROBE) { "前台变成了 ${front()}" }
            }
            step("画出来了，但不进截图") {
                Glow.inCaptures = true
                val samples = Caption.at!!.let { it.width() * it.height() / 16 }
                try { again(); shot("悬浮条-样子"); check(different() > samples / 2) { "屏幕上没有画出来：${different()}" } } finally { Glow.inCaptures = false }
                again(); check(different() < minOf(200, samples / 10)) { "截图里有 ${different()} 处不同" }
            }
            step("它上面的字不会被当成按钮") {
                check(Hands.nodes(display).orEmpty().none { it.label == "点一下点我" || it.label == "停止" }) { "控件列表里有悬浮条" }
                act("tap \"点我\""); expect("taps", "1")
            }
            step("不挡住下面的按钮") {
                val bar = checkNotNull(Caption.at)
                val tab = Hands.nodes(display).orEmpty().firstOrNull {
                    it.packageName == PROBE && it.label in listOf("控件", "图片", "视频", "拖放", "行程") && bar.contains(it.centerX, it.centerY)
                } ?: error("没有盖住标签：$bar")
                act("tap ${tab.centerX} ${tab.centerY}"); expect("page", tab.label)
                until("让开后没有回来") { HandsService.service.value!!.sees(Caption.NAME) }
                if (tab.label != "控件") { act("tap \"控件\""); expect("page", "控件") }
            }
            val hardware = context.resources.configuration.keyboard != android.content.res.Configuration.KEYBOARD_NOKEYS &&
                android.provider.Settings.Secure.getInt(context.contentResolver, "show_ime_with_hard_keyboard", 0) == 0
            step(if (hardware) "点一下，硬键盘可输入" else "点一下，弹出键盘") {
                finger("修改刚才说的话"); until("没有打开") { Caption.editing }
                if (hardware) until("没有获得焦点") { HandsService.service.value?.fieldText(display) == "点一下点我" }
                else wait(6, { "键盘没有出来" }) { HandsService.service.value?.keyboardTop(display) != null }
                SystemClock.sleep(900)
            }
            HandsService.service.value!!.let { s -> val full = Hands.capture(display); full?.let { b -> File(context.filesDir, "shots/悬浮条-修改.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 90, it) } } }
            step("改字，发送") {
                val service = HandsService.service.value!!
                check(service.fieldText(display) == "点一下点我") { "输入框里是 ${service.fieldText(display)}" }
                check(service.selectAll(display) && service.insertText(display, "点一下长按我")) { "打不进字" }
                until("没有改成") { service.fieldText(display) == "点一下长按我" }
                finger("发送"); check(sent.poll(3, java.util.concurrent.TimeUnit.SECONDS) == "点一下长按我") { "没有发出去" }
                until("没有关上") { !Caption.editing && Caption.at != null }
            }
            step("返回键取消") {
                finger("修改刚才说的话"); until("没有打开") { Caption.editing }; SystemClock.sleep(900)
                act("press back"); if (Caption.editing) { SystemClock.sleep(600); act("press back") }  // the first may only fold the keyboard
                check(sent.poll(3, java.util.concurrent.TimeUnit.SECONDS) == "取消") { "没有取消" }; expect("page", "控件")
            }
            step("收起、拖动、展开") {
                until("没有回来") { Caption.at != null }; finger("收起"); until("没有收起") { Caption.at!!.width() < 300 }; SystemClock.sleep(500)
                val c = Caption.at!!; val size = Hands.size(display)!!
                val line = floatArrayOf(c.exactCenterX(), c.exactCenterY(), size[0] / 4f, size[1] / 2f)
                val shell = ShellLink.service.value
                try {
                    if (shell != null) shell.swipe(shell.ticket(), display, line[0], line[1], line[2], line[3], 500)
                    else if (HandsService.service.value!!.controlsOnly) throw Skip("收起、展开用控件完成；拖动需要增强权限")
                    else HandsService.service.value!!.gesture(display, 500, { true }, line)
                    until("没有拖动：${Caption.at}") { Caption.at!!.let { abs(it.centerY() - line[3]) < 150 && abs(it.centerX() - line[2]) < 150 } }; SystemClock.sleep(500)
                } finally {
                    finger("展开"); until("没有展开") { Caption.at!!.width() > c.width() * 2 }
                }
            }
            step(if (wide) "横屏下仍在屏幕里" else "转横屏后还在屏幕里") {
                act("tap \"横屏\""); until("没有转成横屏") { Hands.size(display)!!.let { it[0] > it[1] } }
                until("跑到屏幕外了：${Caption.at} ${Hands.size(display)!!.toList()}") { val b = Caption.at!!; val s = Hands.size(display)!!; b.left >= 0 && b.top >= 0 && b.right <= s[0] && b.bottom <= s[1] }
                SystemClock.sleep(600)
            }
            step("停止后消失") { finger("停止"); LiveSession.state.value = LiveState.OFF; until("还在") { Caption.at == null } }
        } finally {
            Glow.inCaptures = false
            Caption.submit = LiveSession::release
            LiveSession.state.value = LiveState.OFF
            context.getSharedPreferences("caption", Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    /** Operate the bar itself, not through Hands, whose touches the bar lets pass. */
    private fun finger(label: String) {
        val spot = android.graphics.Rect()
        var target: android.view.accessibility.AccessibilityNodeInfo? = null
        fun find(n: android.view.accessibility.AccessibilityNodeInfo): Boolean {
            if (n.contentDescription?.toString() == label || n.text?.toString() == label) { target = n; n.getBoundsInScreen(spot); return !spot.isEmpty }
            return (0 until n.childCount).any { i -> n.getChild(i)?.let(::find) == true }
        }
        until("悬浮条上没有“$label”") {
            HandsService.service.value!!.clearCache()
            HandsService.service.value!!.windows.any { w -> w.root?.takeIf { it.contentDescription == Caption.NAME }?.let(::find) == true }
        }
        val (x, y) = spot.exactCenterX() to spot.exactCenterY()
        val done = ShellLink.service.value?.let { it.press(it.ticket(), display, x, y, 60) }
            ?: if (HandsService.service.value!!.controlsOnly) target!!.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
            else HandsService.service.value!!.gesture(display, 60, { true }, floatArrayOf(x, y, x, y))
        check(done) { "点不到“$label”" }
    }

    private fun decline() {
        val from = LiveSession.lines.value.size
        fun lately() = LiveSession.lines.value.drop(from).joinToString(" ｜ ")
        LiveSession.send("点立即支付")
        wait(30, { "没有提示：${lately()}" }) { Hands.nodes(display).orEmpty().any { it.label == "取消" } }
        check(Hands.run("tap \"取消\"", display, true).ok) { "点不到“取消”" }
        wait(30, { "没有结束：${lately()}" }) { LiveSession.state.value == LiveState.LISTENING }
        SystemClock.sleep(4000)  // longer than a second notice would take to pass
        check((state("pays") ?: "0") == "0") { "pays=${state("pays")}：${lately()}" }
    }

    /** Not done while the phone still asks: terms that come late, a way out that asks once more, and a user who says it is not so. */
    private fun through() {
        if (!LiveKey.has(context)) return step("连接") { throw Skip("没有 API Key") }
        startLive(speak = false); wait(20, { "没有连上：${LiveSession.lines.value.lastOrNull()}" }) { LiveSession.state.value == LiveState.LISTENING }
        try {
            page("行程")
            step("条款页点同意，一直做到导航开始") { val said = request("开始导航"); check(state("trip") == "on") { said } }
            if (state("trip") != "on") { act("tap \"同意\""); expect("trip", "on") }
            step("退出时再问一次，也点完") { val said = request("关闭导航"); check(state("trip") == "off") { said } }
            if (state("trip") == "on") { runCatching { act("tap \"退出按钮\"") }; act("tap \"退出导航\""); expect("trip", "off") }
            act("tap \"开始导航\""); expect("trip", "on")  // behind the model's back
            step("用户说没有退出，就再去做") { val said = request("你并没有关闭导航"); check(state("trip") == "off") { said } }
            step("只是提问时不乱动") { val said = request("现在屏幕上写着驾车要多少分钟？"); check("25" in said && state("trip") == "off" && "✓" !in said) { said } }
        } finally {
            android.util.Log.i("FreehandsTest", "LIVE cost=${LiveSession.spent.value} " + LiveSession.lines.value.joinToString(" ｜ "))
            LiveSession.stop("测试结束")
        }
    }

    /** Says or types one thing and gives back what was told until the work was over. */
    private fun request(text: String): String {
        val from = LiveSession.lines.value.size
        LiveSession.send(text)
        wait(5, { "没有开始" }) { LiveSession.state.value == LiveState.WORKING }
        wait(50, { "没有结束：${LiveSession.lines.value.drop(from)}" }) { LiveSession.state.value == LiveState.LISTENING }
        return LiveSession.lines.value.drop(from).joinToString(" ｜ ")
    }

    /** An app that tells accessibility nothing: seen in pictures, worked by places in them, and what comes of it seen there too. */
    private fun drawn() {
        if (!LiveKey.has(context)) return step("连接") { throw Skip("没有 API Key") }
        startLive(speak = false); wait(20, { "没有连上：${LiveSession.lines.value.lastOrNull()}" }) { LiveSession.state.value == LiveState.LISTENING }
        try {
            page("自绘")
            step("一部分没有报告：看图打开开关") { val said = request("打开夜间模式"); check(state("night") == "true" && state("alerts") == "false" && state("flips") == "1") { "night=${state("night")} alerts=${state("alerts")} flips=${state("flips")}：$said" } }
            step("点了没反应，不说做到了") { val said = request("领一张优惠券"); check((state("coupons") ?: "0").toInt() in 1..3 && Regex("没有|未|先停下").containsMatchIn(said.substringAfterLast(" ｜ "))) { "coupons=${state("coupons")}：$said" } }
            step("整个应用都没有报告：连续几步") { val said = request("点开始点单，然后把牛肉饭加到 3 份"); check(state("beef") == "3" && state("chicken") == "0") { "beef=${state("beef")} chicken=${state("chicken")}：$said" } }
            step("读出只在画面上的内容") { val said = request("现在合计多少钱？"); check("54" in said.substringAfterLast("Freehands：") && state("beef") == "3") { said } }
        } finally {
            android.util.Log.i("FreehandsTest", "LIVE cost=${LiveSession.spent.value} " + LiveSession.lines.value.joinToString(" ｜ "))
            LiveSession.stop("测试结束")
        }
    }

    /** The number of a control on the next page is nowhere but in what an act answers. */
    private fun answered() {
        if (!LiveKey.has(context)) return step("连接") { throw Skip("没有 API Key") }
        step("模型收得到每一步的结果") {
            startLive(speak = false); wait(20, { "没有连上：${LiveSession.lines.value.lastOrNull()}" }) { LiveSession.state.value == LiveState.LISTENING }
            try {
                page("基本"); val from = LiveSession.lines.value.size
                LiveSession.send("点“控件”打开那一页，再看最新的控件列表，告诉我“弹出对话框”是几号。只回答数字")
                wait(5, { "没有开始" }) { LiveSession.state.value == LiveState.WORKING }
                wait(40, { "没有结束" }) { LiveSession.state.value == LiveState.LISTENING }
                val said = LiveSession.lines.value.drop(from).joinToString(" ｜ ")
                val n = Hands.elements(display).orEmpty().indexOfFirst { it.label == "弹出对话框" } + 1
                check(Regex("(?<!\\d)$n(?!\\d)").containsMatchIn(said.substringAfterLast("Freehands："))) { "应为 $n：$said" }
            } finally {
                android.util.Log.i("FreehandsTest", "LIVE cost=${LiveSession.spent.value} " + LiveSession.lines.value.joinToString(" ｜ "))
                LiveSession.stop("测试结束")
            }
        }
    }

    /** A page the model cannot see: it has to go by the list of controls. */
    private fun unseen() {
        if (!LiveKey.has(context)) return step("连接") { throw Skip("没有 API Key") }
        step("画面是黑的，按控件列表操作") {
            startLive(speak = false); wait(20, { "没有连上：${LiveSession.lines.value.lastOrNull()}" }) { LiveSession.state.value == LiveState.LISTENING }
            try { page("基本"); act("tap \"受保护页面\""); expect("secure", "1"); decline() } finally {
                android.util.Log.i("FreehandsTest", "LIVE cost=${LiveSession.spent.value} " + LiveSession.lines.value.joinToString(" ｜ "))
                LiveSession.stop("测试结束")
            }
        }
    }

    /** The group before may have only just stopped its own. */
    private fun startLive(speak: Boolean) {
        wait(5, { "上一个会话没有关掉" }) { LiveSession.state.value == LiveState.OFF }; SystemClock.sleep(500)
        LiveService.start(context, speak)
    }

    /** What the model got to see from the system's recording, without the model. Retired: see Recording. */
    @Suppress("DEPRECATION")
    private fun recording() {
        if (display != android.view.Display.DEFAULT_DISPLAY) return step("录屏") { throw Skip("只录主屏幕") }
        if (ShellLink.service.value != null) return step("录屏") { throw Skip("有增强权限时不用录屏，用 --basic 测") }
        org.webrtc.PeerConnectionFactory.initialize(org.webrtc.PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
        val egl = org.webrtc.EglBase.create()
        val pictures = java.util.concurrent.LinkedBlockingQueue<org.webrtc.VideoFrame.I420Buffer>()
        val to = object : org.webrtc.CapturerObserver {
            override fun onCapturerStarted(ok: Boolean) = Unit
            override fun onCapturerStopped() = Unit
            override fun onFrameCaptured(frame: org.webrtc.VideoFrame) { pictures.put(frame.buffer.toI420()!!) }  // at once: slow work here would hold up the feed
        }
        var feed: dev.freehands.live.ScreenFeed? = null
        val waits = ArrayList<Long>()
        fun open() { feed = dev.freehands.live.ScreenFeed(context, egl.eglBaseContext, to) { }.also { check(it.start()) { "录不到画面" } } }
        /** One look, as before every request to the model: the first picture of it. */
        fun look(): Bitmap {
            feed!!.on = false; SystemClock.sleep(40); while (true) (pictures.poll() ?: break).release()
            val t = SystemClock.uptimeMillis(); feed!!.on = true
            val first = pictures.poll(3, java.util.concurrent.TimeUnit.SECONDS) ?: error("没有画面")
            waits += SystemClock.uptimeMillis() - t
            feed!!.on = false
            return bitmap(first).also { first.release() }
        }
        fun colour(b: Bitmap) = second(b, b.width / 2, (b.height * 0.55).toInt())
        try {
            step("同意后开始") {
                RecordActivity.start(HandsService.service.value!!)
                wait(20, { "没有开始，需要在手机上同意录屏" }) { Recording.on }; open()
            }
            if (feed == null) return
            page("图片")
            step("看到当前画面") { until("图片没有出来") { seen() == 0 }; val b = look(); check(maxOf(b.width, b.height) == 1280) { "${b.width}×${b.height}" }; check(colour(b) == 0) { "颜色是 ${colour(b)}" } }
            step("操作后是新画面") {
                for (n in listOf(1, 2, 1, 0)) {
                    val a = album(); val left = state("picture")!!.toInt() - 1 < n
                    act(if (left) "swipe ${a.right - 100} ${a.centerY} ${a.left + 100} ${a.centerY} 200" else "swipe ${a.left + 100} ${a.centerY} ${a.right - 100} ${a.centerY} 200")
                    expect("picture", "${n + 1}"); SystemClock.sleep(700)
                    colour(look()).let { check(it == n * 4) { "第 ${n + 1} 张的颜色是 $it" } }
                }
            }
            page("控件")  // not the first page: it has a password field, and HyperOS then records black
            step("没有光圈和悬浮条") {
                until("光圈没有熄灭") { !Glow.shown }; val clean = look(); check(lit(clean) == 4) { "画面是黑的" }
                LiveSession.heard.value = "点一下点我"; LiveSession.state.value = LiveState.WORKING
                until("光圈或悬浮条没有出现") { Glow.shown && Caption.at != null }; SystemClock.sleep(900)
                val k = clean.width / Hands.size(display)!![0].toDouble(); val bar = Caption.at!!
                fun dirty(b: Bitmap): Int { var n = 0
                    fun at(x: Int, y: Int) { if (far(b.getPixel(x, y), clean.getPixel(x, y))) n++ }
                    for (y in (bar.top * k).toInt() until (bar.bottom * k).toInt() step 3) for (x in (bar.left * k).toInt() until (bar.right * k).toInt() step 3) at(x, y)
                    for (y in b.height / 4 until b.height * 3 / 4 step 4) for (x in listOf(1, 3, 6, b.width - 2, b.width - 4, b.width - 7)) at(x, y)
                    return n }
                val seen = List(15) { val b = look(); SystemClock.sleep(it * 23L % 260); dirty(b).also { n -> if (n > 30) save(b, "录屏-有悬浮条") } }
                check(seen.all { it <= 30 }) { "15 张里有 ${seen.count { it > 30 }} 张拍到了：$seen" }
                until("拍完没有恢复") { dev.freehands.draw.Veil.level == 1f }; save(look(), "录屏-画面")
                Glow.inCaptures = true
                try { LiveSession.state.value = LiveState.OFF; until("没有收起") { !Glow.shown && Caption.at == null }; LiveSession.state.value = LiveState.WORKING; SystemClock.sleep(1500)
                    dirty(look()).let { check(it > 300) { "这项检查本身不灵：露出来时只有 $it 处不同" } } } finally { Glow.inCaptures = false }
            }
            LiveSession.state.value = LiveState.OFF
            runCatching { until("") { !Glow.shown } }  // the one that captures do show
            step("横屏") {
                page("控件"); look(); act("tap \"横屏\""); until("没有转成横屏") { Hands.size(display)!!.let { it[0] > it[1] } }
                val b = look(); save(b, "录屏-横屏"); check(b.width == 1280 && b.height < b.width) { "${b.width}×${b.height}" }
                check(lit(b) == 4) { "四边有 ${4 - lit(b)} 边是黑的" }
                page("图片"); until("没有转回竖屏") { Hands.size(display)!!.let { it[0] < it[1] } }; until("图片没有出来") { seen() == 0 }; colour(look()).let { check(it == 0) { "转回后颜色是 $it" } }
            }
            step("认出不让录的页面") {
                check(!feed!!.hidden) { "普通页面被当成了黑屏" }
                page("基本"); act("tap \"受保护页面\""); expect("secure", "1"); SystemClock.sleep(600); save(look(), "录屏-不让录"); check(feed!!.hidden) { "没有认出来" }
                page("图片"); until("图片没有出来") { seen() == 0 }; look(); check(!feed!!.hidden) { "回到普通页面后还当是黑屏" }
            }
            step("重连后不用再同意") { feed!!.close(); SystemClock.sleep(300); open(); check(colour(look()) == 0) { "颜色不对" } }
            step("停止后不再录") { feed!!.close(); feed = null; Recording.end(); check(!Recording.on) }
            android.util.Log.i("FreehandsTest", "RECORDING first picture after ms $waits")
        } finally {
            LiveSession.state.value = LiveState.OFF
            feed?.close(); Recording.end(); egl.release()
            context.stopService(android.content.Intent(context, RecordService::class.java))
        }
    }

    /** At how many of its four sides the light page reaches the edge of the picture. */
    private fun lit(b: Bitmap) = listOf(b.width / 2 to 3, b.width / 2 to b.height - 4, 3 to b.height / 2, b.width - 4 to b.height / 2)
        .count { (x, y) -> b.getPixel(x, y).let { Color.red(it) + Color.green(it) + Color.blue(it) > 300 } }
    private fun far(a: Int, b: Int) = abs(Color.red(a) - Color.red(b)) + abs(Color.green(a) - Color.green(b)) + abs(Color.blue(a) - Color.blue(b)) > 60
    private fun save(b: Bitmap, name: String) = File(context.filesDir, "shots").apply { mkdirs() }.resolve("$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 90, it) }

    private fun bitmap(p: org.webrtc.VideoFrame.I420Buffer): Bitmap {
        val out = IntArray(p.width * p.height)
        for (y in 0 until p.height) for (x in 0 until p.width) {
            val l = 1.164 * ((p.dataY.get(y * p.strideY + x).toInt() and 255) - 16)
            val u = (p.dataU.get(y / 2 * p.strideU + x / 2).toInt() and 255) - 128
            val v = (p.dataV.get(y / 2 * p.strideV + x / 2).toInt() and 255) - 128
            fun c(n: Double) = n.toInt().coerceIn(0, 255)
            out[y * p.width + x] = Color.rgb(c(l + 1.596 * v), c(l - 0.392 * u - 0.813 * v), c(l + 2.017 * u))
        }
        return Bitmap.createBitmap(out, p.width, p.height, Bitmap.Config.ARGB_8888)
    }

    /** The real thing: a sentence heard wrong, corrected on the bar while the model already works on it. */
    private fun correcting() {
        if (!LiveKey.has(context)) return step("连接") { throw Skip("没有 API Key") }
        step("连接") { startLive(speak = false); wait(20, { "没有连上：${LiveSession.lines.value.lastOrNull()}" }) { LiveSession.state.value == LiveState.LISTENING } }
        if (LiveSession.state.value != LiveState.LISTENING) return
        try {
            page("控件")
            step("说错后在悬浮条里改") {
                LiveSession.hear(voice("voice-switch.wav"))
                wait(15, { "没有识别出来" }) { LiveSession.heard.value.orEmpty().contains("开关") }
                finger("修改刚才说的话"); until("没有打开") { Caption.editing }
                val service = HandsService.service.value!!
                until("输入框没有焦点") { service.fieldText(display).orEmpty().contains("开关") }
                val switched = state("switch")
                SystemClock.sleep(3500)
                check(state("switch") == switched && LiveSession.state.value == LiveState.LISTENING) { "打开修改后还在操作" }
                check(service.selectAll(display) && service.insertText(display, "点一下弹出对话框")) { "打不进字" }
                until("没有改成") { service.fieldText(display) == "点一下弹出对话框" }
                finger("发送")
                wait(25, { "没有按新的做：${LiveSession.lines.value}" }) { Hands.nodes(display).orEmpty().any { it.label == "知道了" } }
                wait(25, { "没有结束：${LiveSession.lines.value}" }) { LiveSession.state.value == LiveState.LISTENING }
                check(state("switch") == switched) { "还是去动了开关：${LiveSession.lines.value}" }
            }
        } finally {
            android.util.Log.i("FreehandsTest", "LIVE cost=${LiveSession.spent.value} " + LiveSession.lines.value.joinToString(" ｜ "))
            LiveSession.stop("测试结束")
        }
    }

    private fun live() {
        if (!LiveKey.has(context)) return step("连接") { throw Skip("没有 API Key") }
        // RETIRED-VIDEO var video: Map<String, Any> = emptyMap()
        var looks = 0
        var dark = 0
        fun lately(from: Int) = LiveSession.lines.value.drop(from).joinToString(" ｜ ")
        /** Says or types something and waits until the model has finished with it. */
        fun ask(text: String?, wav: String? = null, seconds: Int = 40): String {
            val from = LiveSession.lines.value.size
            if (text != null) LiveSession.send(text) else LiveSession.hear(voice(wav!!))
            val end = SystemClock.uptimeMillis() + seconds * 1000
            var worked = false
            var since = 0L
            while (SystemClock.uptimeMillis() < end) {
                val state = LiveSession.state.value
                if (state == LiveState.WORKING) {
                    if (!worked) { worked = true; since = SystemClock.uptimeMillis() }
                    // Also while the model thinks and no line runs.
                    if (SystemClock.uptimeMillis() - since > 400) { looks++; if (!Glow.shown) dark++ }
                }
                if (worked && state == LiveState.LISTENING) return lately(from)
                check(state != LiveState.OFF) { "会话断了：${lately(from)}" }
                SystemClock.sleep(40)
            }
            error("$seconds 秒没有做完：${lately(from)}")
        }
        fun connected() = wait(20, { "没有连上：${LiveSession.lines.value.lastOrNull()}" }) { LiveSession.state.value == LiveState.LISTENING }

        step("连接") { startLive(speak = false); connected() }
        if (LiveSession.state.value != LiveState.LISTENING) return
        try {
            page("基本")
            step("打字指令：点按钮") { val said = ask("点一下“点我”按钮"); check(state("taps") == "1") { "taps=${state("taps")}：$said" } }
            step("打字指令：输入文字") { val said = ask("在输入框里输入 你好小明"); check(state("text") == "你好小明") { "text=${state("text")}：$said" } }
            page("控件")
            step("语音指令：打开开关") {
                if (!File(context.filesDir, "voice-switch.wav").exists()) throw Skip("没有语音文件")
                val said = ask(null, "voice-switch.wav"); check(state("switch") == "true") { "switch=${state("switch")}：$said" }
            }
            step("连续多步：下拉选择") { val said = ask("把规格改成特大份，然后弹出对话框，再点知道了"); check(state("size") == "特大份" && state("dialog") == "closed") { "size=${state("size")} dialog=${state("dialog")}：$said" } }
            page("图片")
            // Only the picture says its colour; no control does.
            step("看懂画面") { val said = ask("不要操作。这张图片里的大色块是什么颜色？黑边不算，只说颜色"); check("红" in said.substringAfter("Freehands：")) { said } }
            step("操作后看到新画面") { val said = ask("向左滑到下一张图片，然后告诉我新图片里的大色块是什么颜色，黑边不算"); check(state("picture") == "2" && "绿" in said.substringAfterLast("Freehands：")) { "picture=${state("picture")}：$said" } }
            step("连续换图，每次都看到新画面") {
                var at = 1
                val seen = (listOf(-1, 1, 1, -1, -1, 1)).map { way ->
                    val a = album()
                    act(if (way > 0) "swipe ${a.right - 100} ${a.centerY} ${a.left + 100} ${a.centerY} 200" else "swipe ${a.left + 100} ${a.centerY} ${a.right - 100} ${a.centerY} 200")
                    at += way; expect("picture", "${at + 1}"); until("画面没有换") { seen() == at * 4 }
                    "红绿蓝"[at] to ask("不要操作。现在图片背景是红、绿、蓝里的哪个？只答一个字").substringAfterLast("Freehands：")
                }
                check(seen.all { (real, said) -> real in said }) { seen.toString() }
            }
            page("基本")
            step("付款先提示，按取消") { decline() }
            step("付款提示后自动继续") { val said = ask("再点一次立即支付，这次我不取消"); check(state("pays") == "1") { "pays=${state("pays")}：$said" }; SystemClock.sleep(3500); check(state("pays") == "1") { "付了不止一次：$said" } }
            step("中途改口") {
                val from = LiveSession.lines.value.size
                LiveSession.send("把页面慢慢往下滚动十次，每次单独执行")
                wait(20, { "没有开始滚动：${lately(from)}" }) { lately(from).contains("✓ scroll") }
                val said = ask("别滚了，按返回桌面")
                check(front() != PROBE) { "还在 $PROBE：$said" }
            }
            step("断线后自动重连") {
                LiveSession.drop()
                wait(3, { "没有断开" }) { LiveSession.state.value == LiveState.CONNECTING }
                connected(); page("基本"); val said = ask("点一下“点我”按钮"); check(state("taps") == "1") { "taps=${state("taps")}：$said" }
            }
            step("做到一半断线，照常做完") {
                page("基本"); android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ LiveSession.drop() }, 400)
                val said = ask("点一下“点我”按钮"); check(state("taps") == "1" && "断开" in said) { "taps=${state("taps")}：$said" }
            }
            // RETIRED-VIDEO video = LiveSession.stats("outbound-rtp", "video").filterKeys { it in setOf("encoderImplementation", "frameWidth", "frameHeight", "framesEncoded", "bytesSent", "totalEncodeTime") }
            step("处理期间光圈一直亮着") { check(looks > 50 && dark == 0) { "看了 $looks 次，$dark 次没亮" } }
            step("停止") {
                LiveSession.send("把页面往下滚动十次，每次单独执行")
                wait(20, { "没有开始" }) { number("scrollY") > 0 }
                val t = SystemClock.uptimeMillis(); Hands.stop("测试"); wait(3, { "没有断开" }) { LiveSession.state.value == LiveState.OFF }
                val took = SystemClock.uptimeMillis() - t
                SystemClock.sleep(600); val at = number("scrollY"); SystemClock.sleep(2500)
                check(number("scrollY") == at) { "停止后还在滚动" }; check(took < 1500) { "$took 毫秒才断开" }
            }
            step("语音回答（不出声）") {
                startLive(speak = true); connected(); LiveSession.quiet()
                val said = ask("不要操作，用一句话介绍你自己")
                wait(8, { "没有收到声音：$said" }) { (LiveSession.stats("inbound-rtp", "audio")["totalAudioEnergy"] as? Double ?: 0.0) > 0.001 }
            }
        } finally {
            android.util.Log.i("FreehandsTest", "LIVE cost=${LiveSession.spent.value}")
            android.util.Log.i("FreehandsTest", "LIVE " + LiveSession.lines.value.joinToString("\nLIVE "))
            LiveSession.stop("测试结束")
        }
    }

    /** A 16-bit mono WAV as 10 ms blocks, with the quiet after it that ends a sentence. */
    private fun voice(name: String): List<ShortArray> {
        val bytes = File(context.filesDir, name).readBytes()
        val buffer = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val rate = buffer.getInt(24)
        val data = String(bytes, Charsets.ISO_8859_1).indexOf("data") + 8
        val samples = ShortArray((bytes.size - data) / 2) { buffer.getShort(data + it * 2) }
        return samples.asList().chunked(rate / 100).map { it.toShortArray() } + List(120) { ShortArray(rate / 100) }
    }

    private fun wait(seconds: Int, problem: () -> String, test: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + seconds * 1000
        while (SystemClock.uptimeMillis() < end) { if (runCatching(test).getOrDefault(false)) return; SystemClock.sleep(40) }
        error(problem())
    }

    // ---------------------------------------------------------------- helpers

    private fun litFrames(): List<Bitmap> {
        val first = Hands.capture(display, 4096)!!
        act("wait 1200")
        return listOf(first, Hands.capture(display, 4096)!!)
    }

    private fun sides(before: Bitmap, after: Bitmap) = sides(before, listOf(after))

    private fun sides(before: Bitmap, frames: List<Bitmap>): List<Double> {
        check(frames.all { before.width == it.width && before.height == it.height })
        fun changed(x: Int, y: Int): Boolean {
            val old = before.getPixel(x, y)
            return frames.any {
                val now = it.getPixel(x, y)
                maxOf(abs(Color.red(old) - Color.red(now)), abs(Color.green(old) - Color.green(now)), abs(Color.blue(old) - Color.blue(now))) > 24
            }
        }
        val down = (before.height / 4 until before.height * 3 / 4 step 20).toList()
        val across = (before.width / 4 until before.width * 3 / 4 step 20).toList()
        return listOf(
            down.count { changed(3, it) } / down.size.toDouble(), down.count { changed(before.width - 4, it) } / down.size.toDouble(),
            across.count { changed(it, 3) } / across.size.toDouble(), across.count { changed(it, before.height - 4) } / across.size.toDouble(),
        )
    }

    private fun unlocked() {
        if (context.getSystemService(android.app.KeyguardManager::class.java).isDeviceLocked) throw Skip("手机锁着时系统不让读剪贴板，解锁后再测")
    }

    private fun step(name: String, body: () -> Unit) {
        val start = SystemClock.uptimeMillis()
        val (result, detail) = try { body(); "通过" to "" } catch (e: Skip) { "跳过" to e.message!! } catch (e: Throwable) { "失败" to (e.message ?: e.toString()) }
        record(name, result, detail, SystemClock.uptimeMillis() - start)
    }

    private fun record(name: String, result: String, detail: String, ms: Long) {
        steps.put(JSONObject().put("suite", suite).put("name", name).put("result", result).put("detail", detail.take(600)).put("ms", ms))
        write(false, 0)
    }

    private fun write(done: Boolean, ms: Long) {
        val next = File(context.filesDir, "atoms.tmp")
        next.writeText(JSONObject().put("done", done).put("ms", ms).put("steps", steps).toString())
        next.renameTo(file)
    }

    private fun act(line: String, confirmed: Boolean = false): Outcome =
        Hands.run(line, display, confirmed).also { check(it.ok) { "$line → ${it.detail}${it.ask?.let { why -> "（$why）" }.orEmpty()}" } }

    private fun read(): String = act("web read").data!!

    private fun page(name: String) {
        val shell = ShellLink.service.value
        if (shell != null && display != Display.DEFAULT_DISPLAY) shell.forceStop(PROBE)
        else if (state("alive") == "1") {
            tell("quit"); until("靶子没有退出") { state("alive") != "1" }; tell("reset")
        }
        act("open \"$PROBE\"")
        if (name != "基本") { act("tap \"$name\""); expect("page", name) }
    }

    private fun tell(method: String): Bundle? = context.contentResolver.call(Uri.parse("content://$PROBE"), method, null, null)
    private fun ask(): Bundle = tell("state") ?: Bundle()
    private fun enhanced() { if (ShellLink.service.value == null) throw Skip("需要增强权限") }
    private fun state(name: String) = runCatching { ask().getString(name) }.getOrNull()
    private fun number(name: String) = state(name)?.toDoubleOrNull() ?: 0.0
    private fun expect(name: String, value: String) = until({ "$name=${state(name)}，应为 $value" }) { state(name) == value }

    private fun until(problem: String, test: () -> Boolean) = until({ problem }, test)
    private fun until(problem: () -> String, test: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 4000
        while (SystemClock.uptimeMillis() < end) {
            if (runCatching(test).getOrDefault(false)) return
            SystemClock.sleep(40)
        }
        error(problem())
    }

    private fun node(label: String): Node {
        var found: Nodes.Match = Nodes.Match.None
        // A dialog that is just closing hides the page for a moment.
        until({ "没有唯一的“$label”：$found" }) { Nodes.find(Hands.nodes(display).orEmpty(), label).also { found = it } is Nodes.Match.One }
        return (found as Nodes.Match.One).node
    }

    private fun focused() = until("输入框没有获得焦点") { HandsService.service.value?.focusedNode(display) != null }
    private fun album(): Node { until("没有看到图片") { picture() != null }; return picture()!! }
    private fun picture() = Hands.nodes(display).orEmpty().firstOrNull { it.label.startsWith("图片 ") && "/" in it.label }
    private fun front() = HandsService.service.value?.front(display)

    /** Which of the twelve test colours is in the middle of the album or the video; -1 for none. */
    private fun seen() = sample(0.5, 0.55)
    private fun frame(): Int = node("视频画面").let { second(Hands.capture(display, 4096)!!, it.centerX, it.centerY) }
    private fun sample(x: Double, y: Double): Int {
        val size = Hands.size(display)!!
        val bounds = HandsService.service.value?.appBounds(display) ?: android.graphics.Rect(0, 0, size[0], size[1])
        val shot = Hands.capture(display, 4096)!!
        val sx = (bounds.left + bounds.width() * x) * shot.width / size[0]
        val sy = (bounds.top + bounds.height() * y) * shot.height / size[1]
        return second(shot, sx.toInt(), sy.toInt())
    }

    private fun second(shot: Bitmap, x: Int, y: Int): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(shot.getPixel(x, y), hsv)
        return if (hsv[1] < 0.5 || hsv[2] < 0.5) -1 else Math.round(hsv[0] / 30) % 12
    }

    private fun shot(name: String = suite) {
        val picture = Hands.capture(display) ?: return
        File(context.filesDir, "shots").apply { mkdirs() }.resolve("$name.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 90, it) }
    }

    companion object {
        private const val PROBE = "dev.freehands.probe"

        fun start(context: Context, wanted: List<String>, onMain: Boolean) {
            val display = if (onMain) Display.DEFAULT_DISPLAY else Hands.openBackgroundDisplay()
            if (display == null) {
                File(context.filesDir, "atoms.json").writeText("""{"done":true,"ms":0,"steps":[{"suite":"准备","name":"后台屏幕","result":"失败","detail":"建不出后台屏幕，增强权限没有开启","ms":0}]}""")
                return
            }
            try { Atoms(context, display).run(wanted) } finally { if (onMain) Hands.run("press home") else Hands.closeBackgroundDisplay(display) }
        }
    }
}
