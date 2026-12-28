package dev.freehands

import dev.freehands.access.Node
import dev.freehands.access.Nodes
import dev.freehands.action.Relative
import dev.freehands.control.Apps
import dev.freehands.safety.SafetyRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TargetTest {
    private fun button(label: String, x: Int = 0, y: Int = 0, w: Int = 100, h: Int = 40) =
        Node(label, "Button", x, y, x + w, y + h, clickable = true)

    @Test fun aControlUnderAnotherWindowIsNeverTheFallback() {
        val behind = button("底层").copy(window = 1, at = 3)
        val cover = Node("", "Window", 0, 0, 100, 40)
        assertNull(Nodes.touchTarget(listOf(behind, cover), 50, 20))
        val top = button("上层").copy(at = 2)
        assertEquals(top, Nodes.touchTarget(listOf(behind, cover, top), 50, 20))
    }

    @Test fun exactLabelWinsOverLongerOnes() {
        val nodes = listOf(button("设置中心"), button("设置", y = 100))
        assertEquals(100, (Nodes.find(nodes, "设置") as Nodes.Match.One).node.top)
    }

    @Test fun twoPlacesAreNeverGuessed() {
        assertTrue(Nodes.find(listOf(button("选规格"), button("选规格", y = 100)), "选规格") is Nodes.Match.Many)
        assertEquals(Nodes.Match.None, Nodes.find(listOf(button("首页")), "购物车"))
    }

    /** Boxes in boxes, all "pressable", as some apps draw a page: number of a thing is its place in the reading. */
    private class Page {
        val nodes = ArrayList<Node>()
        fun add(label: String, x: Int, y: Int, w: Int, h: Int, press: Boolean = label.isEmpty(), window: Int = 0, inside: () -> Unit = {}) {
            val at = nodes.size
            nodes += Node(label, "View", x, y, x + w, y + h, clickable = press, window = window, at = at)
            inside()
            nodes[at] = nodes[at].copy(end = nodes.size - 1)
        }
        fun boxed(label: String, x: Int, y: Int, w: Int, h: Int, times: Int) {
            if (times == 0) add(label, x + w / 4, y + h / 4, w / 2, h / 2) else add("", x, y, w, h) { boxed(label, x, y, w, h, times - 1) }
        }
    }

    private fun mapPage() = Page().apply {
        add("", 0, 0, 1200, 2600) {
            add("", 0, 1650, 1200, 2)  // a line
            for (i in 0 until 12) boxed("推荐 $i", 40 + i % 3 * 380, 1700 + i / 3 * 200, 360, 190, 9)
            for (i in 0 until 4) add("", 40 + i * 280, 1300, 270, 270) { add("", 41 + i * 280, 1301, 268, 268) }  // pictures without a name
            add("", 40, 2430, 1100, 150) { boxed("导航", 620, 2460, 240, 120, 3); boxed("路线", 880, 2460, 240, 120, 3) }
        }
    }.nodes

    @Test fun aClosedDropDownSaysWhatIsChosen() {
        val list = listOf(
            Node("规格", "Spinner", 40, 359, 1160, 503, clickable = true, at = 0, end = 1),
            Node("特大份", "CheckedTextView", 40, 359, 1016, 503, clickable = true, on = false, at = 1),
            Node("会员价", "Switch", 40, 278, 1160, 359, clickable = true, on = false, at = 2),
        )
        val said = Nodes.describe(list, 1200, 2600).lines()
        assertTrue(said[0], said[0].startsWith("#1 下拉框 \"规格\""))
        assertTrue(said[1], said[1].startsWith("#2 下拉框现在的选择 \"特大份\"") && "已关" !in said[1])
        assertTrue(said[2], said[2].endsWith("已关"))
    }

    @Test fun anEmptyFieldOverTheNamedOneIsTheSame() {
        fun field(label: String, at: Int) = Node(label, "EditText", 205, 246, 802, 339, clickable = true, editable = true, at = at)
        val nodes = listOf(field("输入终点", 0), field("", 1))
        assertEquals(listOf("输入终点"), Nodes.listed(nodes).map { it.label })
        assertNotNull(Nodes.spot(nodes, nodes[0], 1200, 2600))
    }

    @Test fun aPageThatTellsNothingLeavesAGap() {
        val tabs = (0 until 6).map { button("页 $it", x = it * 200, y = 134, w = 200, h = 144) }
        val gap = Nodes.gap(tabs, 1200, 2670)!!
        assertTrue("$gap", gap.percent > 70 && gap.top in 90..160)
        val frame = Node("点单", "View", 0, 278, 1200, 2670)
        assertNotNull("a frame with a name is not what is in it", Nodes.gap(tabs + frame, 1200, 2670))
        assertNull(Nodes.gap((0 until 14).map { button("第 $it 行", y = it * 190, w = 1200, h = 180) }, 1200, 2670))
        assertNull("the keyboard is not a gap", Nodes.gap((0 until 9).map { button("第 $it 行", y = it * 190, w = 1200, h = 180) }, 1200, 2670, floor = 1714))
    }

    @Test fun boxesAroundBoxesAreNotListed() {
        val list = Nodes.listed(mapPage())
        assertEquals(12 + 4 + 2, list.size)
        assertEquals(listOf("导航", "路线"), list.takeLast(2).map { it.label })
        assertTrue("words in a pressable box can be pressed", list.all { it.clickable })
        assertTrue(Nodes.describe(list, 1200, 2600).let { "\"路线\"" in it && "没有列出" !in it })
    }

    @Test fun aLabelAndTheSameLabelInsideItAreListedOnce() {
        val page = Page().apply { add("我的位置", 0, 0, 100, 100, press = true) { add("我的位置", 0, 0, 100, 100) } }.nodes
        assertEquals(listOf(page[0]), Nodes.listed(page))
        assertEquals("two of the same name stay two", 2, Nodes.listed(listOf(button("加"), button("加", y = 100))).size)
        assertEquals("empty fields keep their place", 1, Nodes.listed(listOf(Node("", "EditText", 0, 0, 90, 30, editable = true))).size)
    }

    @Test fun aLongListLosesPlainTextFirst() {
        val list = List(200) { Node("说明文字第 $it 段", "TextView", 0, it, 50, it + 40) } + button("提交", y = 900)
        val text = Nodes.describe(list, 1000, 1000, limit = 1000)
        assertTrue(text, "#201 可点 \"提交\"" in text && "没有列出" in text && text.length < 1100)
    }

    @Test fun placesFromTheModelAreParts() {
        assertEquals("tap 202 1356", Relative.toPixels("tap 169 508", 1200, 2670))
        assertEquals("swipe 600 2136 600 534 300", Relative.toPixels("swipe 500 800 500 200 300", 1200, 2670))
        assertEquals("scroll down 600 1335", Relative.toPixels("scroll down 500 500", 1200, 2670))
        assertEquals("the last pixel, not one past it", "tap 1199 2669", Relative.toPixels("tap 1000 1000", 1200, 2670))
        for (line in listOf("tap #17", "tap \"12 30\"", "type #3 \"5 5\"", "scroll down", "press back", "wait 500")) assertEquals(line, Relative.toPixels(line, 1200, 2670))
        assertNull(Relative.toPixels("tap 600 1335", 1200, 2670))
        assertTrue("(500,250)" in Nodes.describe(listOf(button("好", 550, 480, 100, 40)), 1200, 2000))
    }

    @Test fun whatAStepChangedIsPutInWords() {
        fun page(vararg labels: String) = labels.map { button(it) }
        val album = page("照片", "相册", "照片 1", "照片 2", "照片 3")
        assertEquals("不见了：照片 3", Nodes.change(album, album.dropLast(1)))
        assertEquals("控件没有变化", Nodes.change(album, album.map { it.copy(left = 5) }))
        assertEquals("换了一页", Nodes.change(album, page("登录", "密码")))
        assertEquals("不见了：退出按钮；新出现：退出导航、取消", Nodes.change(page("海边路", "148", "退出按钮"), page("海边路", "148", "退出导航", "取消")))
        val off = button("蓝牙").copy(on = false)
        assertEquals("蓝牙：关→开", Nodes.change(listOf(off), listOf(off.copy(on = true))))
    }

    @Test fun aFingerGoesWhereNothingLiesOver() {
        val page = Page().apply {
            add("商品", 0, 0, 400, 100, press = true)
            add("去支付", 150, 0, 100, 100, press = true)
            add("盖住的", 0, 200, 100, 100, press = true)
            add("", 0, 150, 1000, 300)
        }.nodes
        assertEquals("beside the button that lies over its middle", 100 to 50, Nodes.spot(page, page[0], 1000, 1000))
        assertNull(Nodes.spot(page, page[2], 1000, 1000))
        assertNull("off the screen", Nodes.spot(page, page[0].copy(left = -400, right = -10), 1000, 1000))
    }

    @Test fun aWindowOnTopTakesTheFinger() {
        val page = Page().apply { add("", 0, 500, 1000, 500, press = false); add("发布", 0, 600, 100, 50, press = true, window = 1); add("发布", 0, 100, 100, 50, press = true, window = 1) }.nodes
        assertNull(Nodes.spot(page, page[1], 1000, 1000))
        assertEquals("the one in the open is meant", Nodes.Match.One(page[2]), Nodes.find(page, "发布"))
    }

    @Test fun insideItselfNothingLiesOver() {
        val page = mapPage()
        val route = page.last { it.label == "路线" }
        assertEquals(route.centerX to route.centerY, Nodes.spot(page, route, 1200, 2600))
        // A row is pressed beside the button it has in the middle, not on it.
        val row = Page().apply { add("订单", 0, 0, 400, 100, press = true) { add("删除", 150, 0, 100, 100, press = true) } }.nodes
        assertEquals(100 to 50, Nodes.spot(row, row[0], 1000, 1000))
    }

    @Test fun aButtonAndItsOwnTextAreOneTarget() {
        val text = Node("确定", "TextView", 10, 10, 60, 30)
        val found = Nodes.find(listOf(text, button("确定")), "确定") as Nodes.Match.One
        assertEquals("Button", found.node.role)
    }

    @Test fun moneySendingAndDeletingAreAnnounced() {
        listOf(
            "去结算", "提交订单", "立即支付", "确认下单", "免密支付", "Pay now", "Place order", "发送", "删除聊天", "卸载",
            "安装", "Install",
        ).forEach { assertNotNull(it, SafetyRules.reason(listOf(button(it)))) }
    }

    @Test fun everythingElseIsDoneAtOnce() {
        listOf("仅在使用中允许", "同意并继续", "登录", "Sign in", "加入购物车", "选好了", "返回", "搜索", "下一页", "Add to cart", "Display", "Payload", "Settings")
            .forEach { assertNull(it, SafetyRules.reason(listOf(button(it)))) }
    }

    @Test fun aRowIsOneThing() {
        fun row(at: Int, title: String, about: String, on: Boolean?, dead: Boolean = false) = listOf(
            Node("", "LinearLayout", 0, at * 100, 1000, at * 100 + 90, clickable = true, at = at, end = at + 3, dead = dead),
            Node(title, "TextView", 40, at * 100, 400, at * 100 + 40, at = at + 1), Node(about, "TextView", 40, at * 100 + 45, 400, at * 100 + 85, at = at + 2),
            Node("", "Switch", 900, at * 100, 980, at * 100 + 90, on = on, at = at + 3),
        )
        val list = Nodes.listed(row(0, "免打扰", "晚上不响铃", false) + row(4, "锁屏显示", "所有通知", true) + row(8, "热点", "", null, dead = true))
        val said = Nodes.describe(list, 1000, 2000).lines()
        assertTrue(said[0], said[0].startsWith("#1 可点 \"免打扰\"（晚上不响铃）") && said[0].endsWith("已关"))
        assertTrue(said[1], "锁屏显示" in said[1] && said[1].endsWith("已开"))
        assertTrue(said[2], "热点" in said[2] && said[2].endsWith("灰色，现在点不了"))
        assertEquals(mapOf(0 to listOf(1), 2 to listOf(3)), Nodes.rows(list))
        assertEquals("免打扰：关→开", Nodes.change(list, Nodes.listed(row(0, "免打扰", "晚上不响铃", true) + row(4, "锁屏显示", "所有通知", true) + row(8, "热点", "", null, dead = true))))
    }

    @Test fun aRowThatSpeaksOfSendingSendsNothing() {
        val draft = Node("要发送给小王的草稿信息，内容为：我到了。时间为：11 分钟。", "View", 0, 0, 900, 100, clickable = true)
        assertNull(SafetyRules.reason(listOf(draft)))
        assertNotNull(SafetyRules.reason(listOf(draft.copy(role = "Button"))))
        assertNotNull("money is announced however long the words", SafetyRules.reason(listOf(draft.copy(label = "确认支付 38 元，使用尾号 1234 的储蓄卡，开启免密"))))
    }

    @Test fun textOnAButtonIsReadToo() {
        val under = listOf(Node("", "ImageView", 0, 0, 20, 20), Node("¥38 去支付", "TextView", 0, 0, 90, 30), button("", w = 200))
        assertNotNull(SafetyRules.reason(under))
        assertNull(SafetyRules.reason(listOf(Node("支付密码", "EditText", 0, 0, 90, 30, clickable = true, editable = true))))
    }

    @Test fun appsByPackageThenNameThenPart() {
        val apps = listOf(Apps.App("a.b", "地图"), Apps.App("c.d", "地图导航"), Apps.App("e.f", "相机"))
        assertEquals(listOf("a.b"), Apps.pick(apps, "地图").map { it.packageName })
        assertEquals(listOf("c.d"), Apps.pick(apps, "c.d").map { it.packageName })
        assertEquals(listOf("c.d"), Apps.pick(apps, "导航").map { it.packageName })
        assertEquals(0, Apps.pick(apps, "外卖").size)
    }

    @Test fun aWebLinkAndItsTextAreOneTarget() {
        val link = Node("去点餐", "View", 42, 486, 186, 559, clickable = true, web = true)
        val text = link.copy(role = "TextView", clickable = false)
        assertEquals(Nodes.Match.One(link), Nodes.find(listOf(text, link), "去点餐"))
        assertEquals(Nodes.Match.One(text), Nodes.find(listOf(text, text.copy()), "去点餐"))
    }
}
