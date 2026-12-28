package dev.freehands.runtimecheck

import android.app.Activity
import android.app.Instrumentation
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import dev.moss.runtime.client.AgentRuntimeClient
import dev.moss.runtime.client.CallContext
import dev.moss.runtime.contract.CallStatus
import dev.moss.runtime.contract.RuntimeResponse
import java.util.concurrent.TimeUnit.SECONDS
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class Check : Instrumentation() {
    private lateinit var client: AgentRuntimeClient
    private val owner = CallContext(sessionId = "freehands-check")
    private val other = CallContext(sessionId = "freehands-other")
    private val service = "dev.freehands"
    private var id = ""
    private var holder = owner
    private var mode = ""
    private var stage = "connect"
    private val passed = mutableListOf<String>()

    override fun onCreate(arguments: Bundle?) {
        mode = arguments?.getString("mode").orEmpty()
        start()
    }

    override fun onStart() {
        val result = Bundle()
        val success = runCatching {
            AgentRuntimeClient(targetContext, "freehands-check").use {
                client = it
                client.whenConnected().get(8, SECONDS)
                test("discover") {
                    for (name in listOf("open", "read", "act", "close")) {
                        check(client.describe(service, "phone.$name").get(10, SECONDS) != null)
                    }
                }
                try {
                    when (mode) {
                        "expiry", "stop" -> interrupted()
                        "settings" -> settings()
                        else -> exercise()
                    }
                } finally {
                    if (id.isNotEmpty()) result.putBoolean("cleanup", runCatching { call("close", holder).status == CallStatus.OK }.getOrDefault(false))
                }
            }
        }.onFailure { result.putString("failure", "$stage: "+it.javaClass.simpleName) }.isSuccess
        result.putString("passed", passed.joinToString(","))
        finish(if (success) Activity.RESULT_OK else Activity.RESULT_CANCELED, result)
    }

    private fun test(name: String, block: () -> Unit) {
        stage = name
        block()
        passed.add(name)
    }

    private fun call(op: String, who: CallContext = owner, extra: JsonObjectBuilder.() -> Unit = {}): RuntimeResponse {
        val args = buildJsonObject {
            if (op != "open") put("id", id)
            extra()
        }
        return client.call(service, "phone.$op", "1.0", args, who).result.get(12, SECONDS)
    }

    private fun RuntimeResponse.ok(): JsonObject {
        if (status != CallStatus.OK) {
            stage += ":" + error?.code
            error("call failed")
        }
        return result!!.getValue("data").jsonObject
    }

    private fun state(key: String) = targetContext.contentResolver.call(Uri.parse("content://dev.freehands.probe"), "state", null, null)?.getString(key)
    private fun count(key: String) = state(key)?.toIntOrNull() ?: 0
    private fun read() = call("read").ok()
    private fun JsonObject.value(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.find(label: String): Int {
        check(value("package") == "dev.freehands.probe")
        return getValue("elements").jsonArray.first { it.jsonObject.value("label") == label }.jsonObject.value("element").toInt()
    }

    private fun act(page: JsonObject, op: String, element: Int? = null, text: String? = null) = call("act") {
        put("snapshot", page.value("snapshot"))
        put("op", op)
        if (element != null) put("element", element)
        if (text != null) put("text", text)
        if (op == "open") put("package", "dev.freehands.probe")
    }

    private fun settings() {
        test("open") { id = call("open").ok().value("id") }
        test("settings") {
            val page = read()
            call("act") {
                put("snapshot", page.value("snapshot"))
                put("op", "open")
                put("package", "com.android.settings")
            }.ok()
            SystemClock.sleep(1600)
            val settings = read()
            check(settings.value("package") == "com.android.settings")
            check(settings.getValue("elements").jsonArray.isNotEmpty())
        }
        test("release") { call("close").ok(); id = "" }
    }

    private fun interrupted() {
        test("open") { id = call("open").ok().value("id") }
        test(mode) {
            sendStatus(1, Bundle().apply { putString("status", "reserved") })
            SystemClock.sleep(if (mode == "expiry") 92_000 else 12_000)
            check(call("read").error?.code == "PERMISSION_DENIED")
            id = ""
        }
        reacquire()
    }

    private fun exercise() {
        targetContext.contentResolver.call(Uri.parse("content://dev.freehands.probe"), "quit", null, null)
        SystemClock.sleep(500)
        targetContext.contentResolver.call(Uri.parse("content://dev.freehands.probe"), "reset", null, null)
        test("open") { id = call("open").ok().value("id") }
        test("exclusive") { check(call("open", other).error?.code == "RESOURCE_BUSY") }
        test("owner") { check(call("close", other).error?.code == "PERMISSION_DENIED") }
        test("launch") {
            act(read(), "open").ok()
            SystemClock.sleep(1100)
            check(read().value("package") == "dev.freehands.probe")
        }
        test("tap") {
            val page = read()
            val before = count("taps")
            val args = buildJsonObject {
                put("id", id)
                put("snapshot", page.value("snapshot"))
                put("op", "tap")
                put("element", page.find("点我"))
            }
            val results = List(2) { client.call(service, "phone.act", "1.0", args, owner) }.map { it.result.get(10, SECONDS) }
            check(results.count { it.status == CallStatus.OK } == 1)
            SystemClock.sleep(300)
            check(count("taps") == before + 1)
            check(act(page, "tap", page.find("点我")).error?.code == "INVALID_REQUEST")
        }
        test("sensitive") {
            val page = read()
            val before = count("pays")
            check(act(page, "tap", page.find("立即支付")).error?.code == "PERMISSION_DENIED")
            check(count("pays") == before)
        }
        test("input") {
            val page = read()
            act(page, "tap", page.find("输入框")).ok()
            SystemClock.sleep(650)
            val field = read()
            act(field, "type", field.find("输入框"), "麒麟 Runtime").ok()
            SystemClock.sleep(300)
            check(state("text") == "麒麟 Runtime")
            check(!read().toString().contains("麒麟 Runtime"))
        }
        test("scroll") {
            val page = read()
            check(page.value("package") == "dev.freehands.probe")
            val before = count("scrollY")
            act(page, "down").ok()
            SystemClock.sleep(600)
            check(count("scrollY") > before)
        }
        test("stale") {
            val page = read()
            targetContext.contentResolver.call(Uri.parse("content://dev.freehands.probe"), "rows", null, null)
            SystemClock.sleep(400)
            check(act(page, "down").error?.code == "USER_INTERRUPTED")
            id = ""
        }
        test("back") {
            id = call("open").ok().value("id")
            val before = count("backs")
            act(read(), "back").ok()
            SystemClock.sleep(400)
            check(count("backs") == before + 1)
        }
        test("home") { act(read(), "home").ok(); SystemClock.sleep(450) }
        test("scope") {
            check(call("read").error?.code == "USER_INTERRUPTED")
            id = ""
        }
        test("reopen") { id = call("open").ok().value("id") }
        test("release") { call("close").ok(); id = "" }
        reacquire()
    }

    private fun reacquire() {
        test("reacquire") {
            holder = other
            id = call("open", other).ok().value("id")
            call("close", other).ok()
            id = ""
        }
    }
}
