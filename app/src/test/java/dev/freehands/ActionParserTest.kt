package dev.freehands

import dev.freehands.action.Action
import dev.freehands.action.ActionParser
import dev.freehands.action.Direction
import dev.freehands.action.Key
import dev.freehands.action.MediaCommand
import dev.freehands.action.Parsed
import dev.freehands.action.Shape
import dev.freehands.action.WebCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionParserTest {
    private fun ok(line: String) = (ActionParser.parse(line) as Parsed.Ok).action
    private fun bad(line: String) = assertTrue(line, ActionParser.parse(line) is Parsed.Bad)

    @Test fun readsEveryVerb() {
        assertEquals(Action.Tap(10, 20), ok("tap 10 20"))
        assertEquals(Action.Tap(10, 20), ok("  TAP 10, 20 "))
        assertEquals(Action.TapText("加入购物车"), ok("tap \"加入购物车\""))
        assertEquals(Action.LongPress(1, 2, 700), ok("long 1 2"))
        assertEquals(Action.Swipe(1, 2, 3, 4, 500), ok("swipe 1 2 3 4 500"))
        assertEquals(Action.Scroll(Direction.DOWN), ok("scroll down"))
        assertEquals(Action.Pinch(false), ok("zoom out"))
        assertEquals(Action.Press(Key.PAGE_DOWN), ok("press page_down"))
        assertEquals(Action.Open("设置"), ok("open \"设置\""))
    }

    @Test fun keepsTypedTextExactly() {
        assertEquals(Action.Type("a \"b\"\n\\ 你好"), ok("type \"a \\\"b\\\"\\n\\\\ 你好\""))
        assertEquals(Action.Type(" 前后空格 "), ok("type \" 前后空格 \""))
    }

    @Test fun refusesWhatItCannotReadExactly() {
        listOf(
            "", "tap", "tap 1", "tap -1 5", "tap 1 2 3", "tap a b", "tap \"没有结束", "type 没有引号", "type \"\"",
            "type \"a\" press enter", "type \"\\x\"", "press power", "scroll sideways", "rm -rf /", "tap 99999999999 1",
        ).forEach(::bad)
    }

    @Test fun readsTheWiderSet() {
        assertEquals(Action.TapElement(12), ok("tap #12"))
        assertEquals(Action.Type("外卖", 3), ok("type #3 \"外卖\""))
        assertEquals(Action.Drag(1, 2, 3, 4), ok("drag 1 2 3 4"))
        assertEquals(Action.Scroll(Direction.RIGHT, 500, 900), ok("scroll right 500 900"))
        assertEquals(Action.OpenLink("https://example.com"), ok("open \"https://example.com\""))
        assertEquals(Action.WaitFor("加载完成", 5000), ok("wait \"加载完成\""))
        assertEquals(Action.Media(MediaCommand.SEEK, 30, "音乐"), ok("media seek 30 \"音乐\""))
        assertEquals(Action.Web(WebCommand.TYPE, n = 2, text = "你好"), ok("web type #2 \"你好\""))
        assertEquals(Action.Draw(Shape.Circle(10, 20, 30, "这里")), ok("circle 10 20 30 \"这里\""))
        listOf("tap #0", "web type \"只有一个\"", "media seek", "copy 1 2 3", "web eval \"x\"", "box 1 2 3 4 5").forEach(::bad)
    }

    @Test fun boundsTimes() {
        assertEquals(Action.Wait(10_000), ok("wait 999999"))
        assertEquals(Action.LongPress(1, 2, 300), ok("long 1 2 1"))
        assertEquals(10_000, (ok("swipe 1 2 3 4 999999") as Action.Swipe).ms)
        bad("type \"${"x".repeat(ActionParser.MAX_TYPE + 1)}\"")
    }
}
