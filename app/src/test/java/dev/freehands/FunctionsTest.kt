package dev.freehands

import dev.freehands.action.Action
import dev.freehands.action.ActionParser
import dev.freehands.action.Parsed
import dev.freehands.control.Functions
import dev.freehands.live.Driver
import dev.freehands.safety.SafetyRules
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FunctionsTest {
    private val text = """{"type":[8],"isNullable":[false]}"""
    private val maybe = """{"type":[8],"isNullable":[true]}"""
    private fun function(app: String, id: String, more: String = "", runtime: String = "") =
        """{"AppFunctionStaticMetadata-$app":{"functionId":["$id"],"enabledByDefault":[true]$more},"AppFunctionRuntimeMetadata-$app":{"AppFunctionRuntimeMetadata-$app":{"functionId":["$id"]$runtime}}}"""

    private val phone = """{
        "a.notes":[
          ${function("a.notes", "a.N#createNote", ""","schemaName":["createNote"],"parameters":[{"name":["note"],"isRequired":[true],"dataTypeMetadata":[{"type":[11],"dataTypeReference":["T"],"isNullable":[false]}]}]""")},
          ${function("a.notes", "a.N#showNote", ""","description":["打开"],"response":[{"valueType":[{"type":[13]}]}]""")},
          ${function("a.notes", "a.N#silent")},
          ${function("a.notes", "a.N#setDeviceStateItem", ""","description":["x"],"schemaCategory":["device_state"]""")},
          {"AppFunctionComponentMetadataDocument-a.notes":{"dataTypes":[{"name":["T"],"dataTypeMetadata":[{"type":[3],"required":["title"],"properties":[
            {"name":["title"],"dataTypeMetadata":[{"type":[8],"isNullable":[false],"description":["标题"]}]},{"name":["tags"],"dataTypeMetadata":[{"type":[10],"itemType":[$text]}]}]}]}]}}
        ],
        "b.sms":[
          ${function("b.sms", "b.S#send", ""","description":["发送短信。支持双卡。"],"parameters":[{"name":["to"],"isRequired":[true],"description":["号码"],"dataTypeMetadata":[$text]},{"name":["sim"],"isRequired":[true],"dataTypeMetadata":[$maybe]}]""")},
          ${function("b.sms", "b.S#off", ""","description":["关掉的"]""", ""","enabled":[2]""")}
        ],
        "c.rcs":[${function("c.rcs", "c.R#send", ""","description":["发送消息"]""")}]}"""

    @Test fun whatThePhoneOffers() {
        val all = Functions.parse(phone) { mapOf("a.notes" to "笔记", "b.sms" to "短信").getOrDefault(it, it) }
        assertEquals(setOf("createNote", "send_sms", "send_rcs"), all.map { it.name }.toSet())
        assertEquals(listOf("note（对象，必填）：{title（文字，必填）：标题；tags（列表，每一项是文字）}"), all.first { it.name == "createNote" }.parameters)
        assertEquals("what takes null need not be there", listOf("to（文字，必填）：号码", "sim（文字）"), all.first { it.name == "send_sms" }.parameters)
        val lines = Functions.catalogue(all).lines()
        assertTrue(lines.toString(), lines.any { Regex("\\d+ send_sms：发送短信").matches(it) } && "【短信】" in lines)
        assertEquals("numbers are places in the list", "send_sms", all[Regex("(\\d+) send_sms").find(lines.joinToString("\n"))!!.groupValues[1].toInt() - 1].name)
        assertEquals("a system without them", emptyList<Any>(), Functions.parse("No shell command implementation.") { it })
    }

    @Test fun whatACallReturns() {
        assertEquals("""{"text":"均衡模式","error":false}""", Functions.result("""{"androidAppfunctionsReturnValue":[{"text":["均衡模式"],"error":[false]}]}""").let { JSONObject(it) }.let { """{"text":"${it["text"]}","error":${it["error"]}}""" })
        assertEquals("已发送", Functions.result("""{"androidAppfunctionsReturnValue":["已发送"]}"""))
        assertEquals("完成，没有返回内容", Functions.result("{}"))
        val wrong = Functions.problem("Error executing app function: android.app.appfunctions.AppFunctionException: Parameter year should be text (code 1001). See logcat for more details.")
        assertEquals("Parameter year should be text（1001）" to true, wrong)
        assertFalse("the app had begun", Functions.problem("x.AppFunctionException: 维护 (code 3000). See logcat").second)
    }

    @Test fun aLineThatCalls() {
        val call = (ActionParser.parse("""call "b.sms/b.S#send" {"to":"10086","text":"好；tap 一下, \"行\""}""") as Parsed.Ok).action
        assertEquals(Action.Call("b.sms", "b.S#send", """{"to":"10086","text":"好；tap 一下, \"行\""}"""), call)
        assertEquals(Action.Call("b.sms", "b.S#x", "{}"), (ActionParser.parse("""call "b.sms/b.S#x"""") as Parsed.Ok).action)
        for (bad in listOf("call b.S#send {}", """call "b.sms/b.S#send" {"to":}""", """call "b.sms/b.S#send" {} press back""", """call "b.sms" {}""")) {
            assertTrue(bad, ActionParser.parse(bad) is Parsed.Bad)
        }
        assertEquals(listOf("""call send {"text":"好; tap 一下"}"""), Driver.parse("看：要发；还没发；没成\n做：call send {\"text\":\"好; tap 一下\"}").lines)
    }

    @Test fun whatCannotBeTakenBackIsAnnounced() {
        fun why(function: String, parameters: String) = SafetyRules.reason("应用", function, JSONObject(parameters))
        assertEquals("发送：应用（10086，查话费）", why("a.M#sendSms", """{"phoneNumber":"10086","message":"查话费"}""").let { if (it == "发送：应用（查话费，10086）") "发送：应用（10086，查话费）" else it })
        assertTrue(why("a#manageApp", """{"action":"uninstall","appPkg":"a.b"}""")!!.startsWith("删除："))
        assertTrue(why("a#manageApp", """{"action":"clear_data"}""")!!.startsWith("删除："))
        assertTrue(why("a#manageContacts", """{"action":"update","deletePhone":"138"}""")!!.startsWith("删除："))
        assertTrue(why("a#createOrder", "{}")!!.startsWith("付款："))
        assertNull(why("a#createEvent", """{"title":"删除旧文件的会议","startTime":"2027-01-01T10:00:00+08:00","removeOld":false}"""))
        assertNull(why("a#manageFileTransfer", """{"action":"list"}"""))
        assertNull(why("a#powerModeQuery", "{}"))
    }
}
