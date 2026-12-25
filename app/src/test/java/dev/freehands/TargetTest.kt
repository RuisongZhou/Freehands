package dev.freehands

import dev.freehands.access.Node
import dev.freehands.access.Nodes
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

    @Test fun exactLabelWinsOverLongerOnes() {
        val nodes = listOf(button("设置中心"), button("设置", y = 100))
        assertEquals(100, (Nodes.find(nodes, "设置") as Nodes.Match.One).node.top)
    }

    @Test fun twoPlacesAreNeverGuessed() {
        assertTrue(Nodes.find(listOf(button("选规格"), button("选规格", y = 100)), "选规格") is Nodes.Match.Many)
        assertEquals(Nodes.Match.None, Nodes.find(listOf(button("首页")), "购物车"))
    }

    @Test fun aButtonAndItsOwnTextAreOneTarget() {
        val text = Node("确定", "TextView", 10, 10, 60, 30)
        val found = Nodes.find(listOf(text, button("确定")), "确定") as Nodes.Match.One
        assertEquals("Button", found.node.role)
    }

    @Test fun moneySendingAndDeletingAsk() {
        listOf(
            "去结算", "提交订单", "立即支付", "确认下单", "免密支付", "Pay now", "Place order", "发送", "删除聊天", "卸载",
            "始终允许", "安装", "登录", "Sign in",
        ).forEach { assertNotNull(it, SafetyRules.reasonToAsk(listOf(button(it)))) }
    }

    @Test fun ordinaryButtonsDoNotAsk() {
        listOf("加入购物车", "选好了", "返回", "搜索", "下一页", "Add to cart", "Display", "Payload", "Settings")
            .forEach { assertNull(it, SafetyRules.reasonToAsk(listOf(button(it)))) }
    }

    @Test fun textOnAButtonIsReadToo() {
        val under = listOf(Node("", "ImageView", 0, 0, 20, 20), Node("¥38 去支付", "TextView", 0, 0, 90, 30), button("", w = 200))
        assertNotNull(SafetyRules.reasonToAsk(under))
        assertNull(SafetyRules.reasonToAsk(listOf(Node("支付密码", "EditText", 0, 0, 90, 30, clickable = true, editable = true))))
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
