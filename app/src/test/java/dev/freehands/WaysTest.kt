package dev.freehands

import dev.freehands.live.Ways
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WaysTest {
    private fun clean(request: String, vararg did: String, fields: List<String> = emptyList(), choices: Set<String> = emptySet()) =
        Ways.clean(request, did.toList(), fields, choices)

    /** The same, begun by opening an app, and told without that. */
    private fun after(request: String, vararg did: String, choices: Set<String> = emptySet()) =
        clean(request, "✓ open \"应用\"", *did, choices = choices)?.let { it.copy(steps = it.steps.drop(1)) }

    @Test fun whatWasTypedAndWhatStoodThereIsGone() {
        val way = clean(
            "把韩梅梅的电话改成 13900003333，备注写高中同学",
            "✓ open \"通讯录\"（手机已确认） → 换了一页：通讯录", "✓ tap \"韩梅梅\" → 换了一页：韩梅梅", "✓ tap \"修改\" → 换了一页：修改联系人",
            "✓ type #14 \"13900003333\"（13800002222） → 不见了：13800002222", "✓ type \"老邻居\" \"高中同学\"", "✓ type \"公司\" \"灯塔书店\"", "✓ tap #9（保存） → 换了一页：韩梅梅",
            fields = listOf("韩梅梅", "13800002222", "老邻居"),
        )!!
        assertEquals("把〔名称〕的电话改成 〔内容〕，备注写〔内容〕", way.title)
        assertEquals(
            listOf("open \"通讯录\"", "tap \"〔名称〕\"", "tap \"修改\"", "type #编号 \"〔内容〕\"", "type #编号 \"〔内容〕\"", "type \"公司\" \"〔内容〕\"", "tap \"保存\""), way.steps,
        )
    }

    @Test fun aNameOnlyPressed() {
        val way = clean("删除联系人韩梅梅", "✓ open \"通讯录\"（手机已确认）", "✓ tap #5（韩梅梅） → 换了一页", "✓ tap \"删除\"")!!
        assertEquals("删除联系人〔名称〕" to "tap \"〔名称〕\"", way.title to way.steps[1])
        assertEquals("tap \"〔名称〕\"", after("挂个号", "✓ tap \"心内科\"")!!.steps[0])
        assertEquals("a button is no person", "tap \"通知\"", after("打开通知", "✓ tap \"通知\"")!!.steps[0])
        assertEquals("tap \"高级设置\"", after("打开高级设置", "✓ tap \"高级设置\"")!!.steps[0])
    }

    @Test fun numbersInAnyWriting() {
        for (said in listOf("138 0000-1111", "１３８００００１１１１", "幺三八零零零零", "7:20", "0532) 8888 1234", "20.5")) assertEquals(said, "拨打〔数字〕", after("拨打$said", "✓ press home")!!.title)
        assertEquals("tap \"〔数字〕 分钟\"", after("自动息屏 5 分钟", "✓ tap \"5 分钟\"")!!.steps[0])
        assertEquals("发给〔网址〕", after("发给li.lei+a@example.com", "✓ press home")!!.title)
    }

    @Test fun whatAnAppWasHanded() {
        val choices = setOf("display", "alarm")
        fun step(line: String) = clean("x", "✓ $line", choices = choices)?.steps?.single()
        assertEquals("call set_alarm {\"hour\":\"〔数字〕\",\"label\":\"〔内容〕\"}", step("call set_alarm {\"hour\":7,\"label\":\"接小宝\"}，返回：闹钟已经设好"))
        assertEquals("call open_settings {\"page\":\"display\"}", step("call open_settings {\"page\":\"display\"}，返回：已经打开 → 换了一页：显示"))
        assertEquals("call open_settings \"display\"", step("call open_settings display，返回：已经打开"))
        assertEquals("one is enough to show the form", 1, step("call add {\"items\":[{\"name\":\"牛奶\"},{\"name\":\"药\"}]}")!!.split("〔内容〕").size - 1)
        assertEquals("call add {\"now\":true}", step("call add {\"now\":true}"))
        assertNull("cut in the middle", clean("x", "✓ call send {\"text\":\"他说 → 好\"}"))
        assertEquals("给王叔发〔内容〕", clean("给王叔发我晚点到", "✓ call send {\"text\":\"我晚点到\"}，返回：完成（已经做过，不能再做一次）")!!.title)
    }

    @Test fun onlyWhatWorkedAndOnlyWhatHelps() {
        val way = after("x", "✗ tap \"设置\"：没找到“设置”", "✓ wait 1000（手机已确认）", "✓ look", "✓ list（手机已确认）", "✓ tap 858 905 \"夜间模式\"", "✓ tap #3", "✓ scroll down", "✓ open \"https://example.com/?q=秘密\"（手机已确认）", "✓ web type #2 \"秘密\"（手机已确认）", "✓ tap \"付款\"（已经做过，不能再做一次）")!!
        assertEquals(listOf("tap \"夜间模式\"", "tap 一个没有名字的地方", "scroll down", "open \"〔网址〕\"", "web type", "tap \"付款\""), way.steps)
        assertNull(clean("x", "✗ tap \"设置\"：没找到"))
        assertNull("it began on whatever was in front", clean("点一下点我", "✓ tap \"点我\""))
        assertNull(after("x", *Array(16) { "✓ tap \"下一页\"" }))
        assertEquals("a message, not a button", "tap \"〔名称〕\"", after("x", "✓ tap \"您的快递已经放在小区门口的柜子里了请尽快取\"")!!.steps[0])
        assertEquals("用12306查〔内容〕的票", clean("用12306查青岛的票", "✓ open \"12306\"", "✓ type \"到达\" \"青岛\"")!!.title)
    }

    @Test fun theSecondLook() {
        val way = clean("给老妈发微信说到了", "✓ open \"微信\"", "✓ tap \"老妈❤️\"", "✓ type #3 \"到了\"（说点什么）", "✓ tap \"发送\"")!!
        assertTrue("老妈" in way.title)
        val kept = Ways.settle(way, "办法：在微信给老妈发 2 条消息\n保留：发送、说点什么")!!
        assertEquals(Ways.Way("在微信给〔名称〕发 〔数字〕 条消息", listOf("open \"微信\"", "tap \"〔名称〕\"", "type \"说点什么\" \"〔内容〕\"", "tap \"发送\"")), kept)
        assertEquals("在微信发消息", Ways.settle(way, "办法：在微信发消息\n保留：无")!!.title)
        assertEquals("not named, not kept", listOf("open \"微信\"", "tap \"〔名称〕\"", "type \"〔名称〕\" \"〔内容〕\"", "tap \"〔名称〕\""), Ways.settle(way, "办法：在微信发消息\n保留：无")!!.steps)
        for (bad in listOf("在微信发消息", "办法：在微信发消息", "保留：发送", "办法：\n保留：无", "办法：在微信发消息\n保留：", "办法：${"很长".repeat(20)}\n保留：无")) assertNull(bad, Ways.settle(way, bad))
        assertNotNull(Ways.settle(way, " 办法: 在微信发消息 \n\n保留: “发送” "))
        assertEquals("分享〔名称〕", Ways.settle(after("x", "✓ tap \"体检报告.pdf\"")!!, "办法：分享体检报告\n保留：无")!!.title)
    }

    @Test fun keptUntilCleared() {
        val home = java.nio.file.Files.createTempDirectory("ways").toFile()
        val file = java.io.File(home, "ways.json")
        fun again() { Ways.all.value = null }  // as after a restart
        again()
        val (a, b) = Ways.Way("改电话", listOf("open \"通讯录\"")) to Ways.Way("关蓝牙", listOf("tap \"蓝牙\""))
        assertEquals(emptyList<Ways.Way>(), Ways.load(home))
        Ways.keep(home, a, Ways.cleared); Ways.keep(home, b, Ways.cleared); Ways.keep(home, a.copy(steps = listOf("新的")), Ways.cleared)
        again()
        assertEquals("the newest of a kind, last", listOf(b, a.copy(steps = listOf("新的"))), Ways.load(home))
        Ways.keep(home, Ways.Way("关闭蓝牙", listOf("tap \"蓝牙\"", "tap \"蓝牙\"")), Ways.cleared)
        assertEquals("the same steps under another title are one way", listOf("改电话", "关闭蓝牙"), Ways.load(home).map { it.title })
        Ways.drop(home, Ways.load(home).takeLast(1)); again()
        assertEquals(listOf("改电话"), Ways.load(home).map { it.title })
        val since = Ways.cleared
        Ways.clear(home)
        assertFalse(file.exists())
        Ways.keep(home, b, since)  // still being tidied when the user cleared
        assertFalse(file.exists()); again()
        assertEquals(emptyList<Ways.Way>(), Ways.load(home))
        repeat(120) { Ways.keep(home, Ways.Way("第 $it 件", listOf("$it")), Ways.cleared) }
        assertEquals(100 to "第 20 件", Ways.load(home).size to Ways.load(home)[0].title)
        file.writeText("broken"); again()
        assertEquals(emptyList<Ways.Way>(), Ways.load(home))
        home.deleteRecursively(); again()
    }

    @Test fun signsAreNotToBeCarriedOut() {
        assertTrue(Ways.HIDDEN.containsMatchIn("tap \"〔名称〕\""))
        assertFalse(Ways.HIDDEN.containsMatchIn("tap \"〔限时〕\""))
    }
}
