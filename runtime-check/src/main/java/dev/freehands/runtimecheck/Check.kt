package dev.freehands.runtimecheck

import android.app.Activity
import android.app.Instrumentation
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import com.kylinos.ai.capability.client.RuntimeClient
import com.kylinos.ai.capability.client.CallContext
import com.kylinos.ai.capability.contract.CallStatus
import com.kylinos.ai.capability.contract.RuntimeResponse
import java.util.concurrent.TimeUnit.SECONDS
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class Check : Instrumentation() {
    private lateinit var client: RuntimeClient
    private val owner = CallContext(sessionId = "freehands-check")
    private val other = CallContext(sessionId = "freehands-other")
    private val service = "phone"
    private var controlId = ""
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
            RuntimeClient(targetContext, "freehands-check").use {
                client = it
                client.whenConnected().get(8, SECONDS)
                test("discover") {
                    for (name in listOf("open", "read", "act", "close")) {
                        check(client.describe(service, name).get(10, SECONDS) != null)
                    }
                }
                try {
                    when (mode) {
                        "expiry", "stop" -> interrupted()
                        "settings" -> settings()
                        else -> exercise()
                    }
                } finally {
                    if (controlId.isNotEmpty()) result.putBoolean("cleanup", runCatching { call("close", holder).status == CallStatus.OK }.getOrDefault(false))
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

    private fun call(capability: String, who: CallContext = owner, extra: JsonObjectBuilder.() -> Unit = {}): RuntimeResponse {
        val args = buildJsonObject {
            if (capability != "open") put("controlId", controlId)
            extra()
        }
        return client.call(service, capability, "2.0", args, who).result.get(12, SECONDS)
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
    private fun awaitProbeFocus(focused: Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 8_000
        while (state("windowFocused") != focused.toString()) {
            check(SystemClock.elapsedRealtime() < deadline)
            SystemClock.sleep(100)
        }
    }

    private fun read() = call("read").ok()
    private fun JsonObject.value(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.find(label: String): Int {
        check(value("packageName") == "dev.freehands.probe")
        return getValue("elements").jsonArray.first { it.jsonObject.value("label") == label }.jsonObject.value("elementId").toInt()
    }

    private fun act(page: JsonObject, action: String, elementId: Int? = null, text: String? = null) = call("act") {
        put("snapshotId", page.value("snapshotId"))
        put("action", action)
        if (elementId != null) put("elementId", elementId)
        if (text != null) put("text", text)
        if (action == "open_app") put("packageName", "dev.freehands.probe")
    }

    private fun settings() {
        test("open") { controlId = call("open").ok().value("controlId") }
        test("settings") {
            val page = read()
            call("act") {
                put("snapshotId", page.value("snapshotId"))
                put("action", "open_app")
                put("packageName", "com.android.settings")
            }.ok()
            SystemClock.sleep(1600)
            val settings = read()
            check(settings.value("packageName") == "com.android.settings")
            check(settings.getValue("elements").jsonArray.isNotEmpty())
        }
        test("release") { call("close").ok(); controlId = "" }
    }

    private fun interrupted() {
        test("open") { controlId = call("open").ok().value("controlId") }
        test(mode) {
            sendStatus(1, Bundle().apply { putString("status", "reserved") })
            SystemClock.sleep(if (mode == "expiry") 92_000 else 12_000)
            check(call("read").error?.code == "PERMISSION_DENIED")
            controlId = ""
        }
        reacquire()
    }

    private fun exercise() {
        targetContext.contentResolver.call(Uri.parse("content://dev.freehands.probe"), "quit", null, null)
        SystemClock.sleep(500)
        targetContext.contentResolver.call(Uri.parse("content://dev.freehands.probe"), "reset", null, null)
        test("open") { controlId = call("open").ok().value("controlId") }
        test("exclusive") { check(call("open", other).error?.code == "RESOURCE_BUSY") }
        test("owner") { check(call("close", other).error?.code == "PERMISSION_DENIED") }
        test("launch") {
            act(read(), "open_app").ok()
            awaitProbeFocus(true)
            check(read().value("packageName") == "dev.freehands.probe")
        }
        test("tap") {
            val old = read()
            val page = read()
            val before = count("taps")
            check(act(old, "tap", old.find("点我")).error?.code == "INVALID_REQUEST")
            val args = buildJsonObject {
                put("controlId", controlId)
                put("snapshotId", page.value("snapshotId"))
                put("action", "tap")
                put("elementId", page.find("点我"))
            }
            val results = List(2) { client.call(service, "act", "2.0", args, owner) }.map { it.result.get(10, SECONDS) }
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
            check(page.value("packageName") == "dev.freehands.probe")
            val before = count("scrollY")
            act(page, "scroll_down").ok()
            SystemClock.sleep(600)
            val scrolled = count("scrollY")
            check(scrolled > before)
            act(read(), "scroll_up").ok()
            SystemClock.sleep(600)
            check(count("scrollY") < scrolled)
        }
        test("stale") {
            val page = read()
            targetContext.contentResolver.call(Uri.parse("content://dev.freehands.probe"), "rows", null, null)
            SystemClock.sleep(400)
            check(act(page, "scroll_down").error?.code == "USER_INTERRUPTED")
            controlId = ""
        }
        test("back") {
            controlId = call("open").ok().value("controlId")
            val before = count("backs")
            act(read(), "back").ok()
            SystemClock.sleep(400)
            check(count("backs") == before + 1)
        }
        test("home") {
            act(read(), "home").ok()
            awaitProbeFocus(false)
            SystemClock.sleep(1000)
        }
        test("scope") {
            check(call("read").error?.code == "USER_INTERRUPTED")
            controlId = ""
        }
        test("reopen") { controlId = call("open").ok().value("controlId") }
        test("release") { call("close").ok(); controlId = "" }
        reacquire()
    }

    private fun reacquire() {
        test("reacquire") {
            holder = other
            controlId = call("open", other).ok().value("controlId")
            call("close", other).ok()
            controlId = ""
        }
    }
}
