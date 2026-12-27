package dev.freehands

import dev.freehands.access.Node
import dev.freehands.access.Nodes
import dev.freehands.live.Driver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DriverTest {
    @Test fun aStepOrAnAnswer() {
        val step = Driver.parse("看：要导航；现在有条款；没成\n做：tap #4")
        assertEquals(listOf("tap #4"), step.lines)
        assertNull(step.answer)
        val end = Driver.parse("看：要导航；正在导航；成了\n完：导航已开始。\n预计 25 分钟。")
        assertEquals("导航已开始。\n预计 25 分钟。", end.answer)
        assertEquals(emptyList<String>(), end.lines)
    }

    @Test fun whatIsStillToBeDoneComesFirst() {
        val both = Driver.parse("看：弹窗在问\n做：tap \"退出导航\"\n完：已退出导航")
        assertEquals(listOf("tap \"退出导航\""), both.lines)
        assertNull(both.answer)
    }

    @Test fun severalInOneLineAndNotes() {
        assertEquals(listOf("tap \"5\"", "tap \"加\"", "tap \"等于\""), Driver.parse("看：x\n做：tap \"5\"; tap \"加\"\n做: tap \"等于\"").lines)
        assertEquals(listOf("type #2 \"a; b\""), Driver.parse("做：type #2 \"a; b\"").lines)
        assertEquals("淘宝 ¥899", Driver.parse("看：x\n记：淘宝 ¥899\n做：open \"京东\"").note)
        val mixed = Driver.parse("看：x\n做：记：淘宝 ¥899\nopen \"京东\"")
        assertEquals("淘宝 ¥899" to listOf("open \"京东\""), mixed.note to mixed.lines)
    }

    @Test fun answersOutOfForm() {
        assertEquals("你好，我可以替你操作手机。", Driver.parse("你好，我可以替你操作手机。").answer)
        assertEquals("已返回列表", Driver.parse("看：已返回列表\n完").answer)
        assertEquals("现在正在导航，806公里", Driver.parse("看：要导航到青岛；现在正在导航，806公里；成了").answer)
        assertEquals("请输入 Wi-Fi 密码", Driver.parse("看：要连网；现在弹出密码框；没成\n做：完：请输入 Wi-Fi 密码").answer)
        assertNull("cut off before it said what to do", Driver.parse("看：要导航").answer)
    }

    @Test fun aNotationOfItsOwn() {
        assertEquals(listOf("tap \"电话\""), Driver.parse("看：要关通知；没成\n做：tap \"电话\"\n\n<action>tap \"电话\"</action>").lines)
        assertEquals(listOf("scroll down"), Driver.parse("看：x；没成\n做：scroll down\n\n<tool_call>\n<function=scroll>\n</tool_call>").lines)
    }

    @Test fun aPlaceInThePicture() {
        assertEquals(500 to 387, Driver.place("500 387"))
        assertEquals(500 to 387, Driver.place("(500, 387)"))
        assertNull(Driver.place("没有"))
        assertNull("pixels", Driver.place("620 1050"))
    }

    @Test fun thePageAskedAbout() {
        fun page(vararg labels: String) = labels.map { Node(it, "View", 0, 0, 10, 10) }
        val before = page("25 分钟", "退出导航", "海边路")
        assertTrue("a count going on", Nodes.same(before, page("24 分钟", "退出导航", "海边路")))
        assertFalse(Nodes.same(before, page("25 分钟", "退出导航", "海边路", "确定要退出吗")))
        assertFalse(Nodes.turned(before, page("25 分钟", "退出导航", "海边路", "确定要退出吗")))
        assertTrue(Nodes.turned(before, page("首页", "消息", "我的")))
    }
}
