package dev.freehands.runtime

import android.view.Display
import dev.freehands.access.HandsService
import dev.freehands.access.Node
import dev.freehands.access.Nodes
import dev.freehands.action.Action
import dev.freehands.action.Direction
import dev.freehands.action.Key
import dev.freehands.control.Hands
import com.kylinos.ai.capability.contract.ErrorCodes
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class Screen(private val app: String, private val window: Int, private val nodes: List<Node>) {
    private val token = UUID.randomUUID().toString()
    val focus = Focus(app, window)
    private val elements = Nodes.listed(nodes).filter { it.packageName == app && !it.password }.take(200)

    fun describe() = buildJsonObject {
        put("packageName", app)
        put("snapshotId", token)
        put("elements", buildJsonArray {
            elements.forEachIndexed { index, node ->
                add(buildJsonObject {
                    put("elementId", index + 1)
                    put("role", node.role.take(64))
                    put("label", if (node.editable && node.filled) "" else node.label.take(120))
                    if (node.filled) put("filled", true)
                    if (node.editable) put("editable", true)
                    if (node.focused) put("focused", true)
                    if (node.dead) put("disabled", true)
                    node.on?.let { put("checked", it) }
                })
            }
        })
    }

    fun validate(previous: Screen?, args: JsonObject) {
        if (previous == null || previous.token != args.string("snapshotId")) throw Refusal(ErrorCodes.INVALID_REQUEST, "请用最近一次读取且未使用的 snapshotId")
        if (focus != previous.focus) interrupted()
        val action = args.string("action")
        if (action != "open_app" && action != "home" && nodes != previous.nodes) interrupted()
    }

    fun act(owner: () -> Unit, service: HandsService, args: JsonObject, dispatch: () -> Boolean) {
        val index = if ("elementId" in args) args.string("elementId").toBigDecimal().intValueExact() else null
        val target = index?.let { elements.getOrNull(it - 1)?.takeUnless(Node::dead) }
        val action = when (args.string("action")) {
            "open_app" -> Action.Open(args.string("packageName"))
            "tap" -> Action.TapElement(requireNotNull(index))
            "type" -> Action.Type(args.string("text"), index)
            "scroll_up" -> Action.Scroll(Direction.UP)
            "scroll_down" -> Action.Scroll(Direction.DOWN)
            "home" -> Action.Press(Key.HOME)
            "back" -> Action.Press(Key.BACK)
            else -> throw Refusal(ErrorCodes.INVALID_REQUEST, "不支持该 action")
        }
        val result = Hands.run(owner, action, target, nodes) {
            if (focus(service) != focus) interrupted()
            dispatch()
        }
        if (result.ask != null) throw Refusal(ErrorCodes.PERMISSION_DENIED, "敏感操作请由用户在设备上完成")
        if (result.refused) throw Refusal(ErrorCodes.INVALID_REQUEST, "请检查 packageName、elementId 或输入焦点")
        if (!result.ok) throw Refusal("ACTION_FAILED", "系统未接受操作，请重新读取界面")
    }

    data class Focus(val app: String, val window: Int? = null) {
        fun allows(now: Focus) = app == now.app && (window == null || window == now.window)
    }

    fun after(args: JsonObject) = when (args.string("action")) {
        "open_app" -> Focus(args.string("packageName"))
        "tap", "back" -> Focus(app)
        else -> Focus(app, window)
    }

    companion object {
        private const val DISPLAY = Display.DEFAULT_DISPLAY

        private fun interrupted(): Nothing = throw Refusal("USER_INTERRUPTED", "前台窗口或控件已改变，本次会话已停止")

        fun focus(service: HandsService) = Focus(service.front(DISPLAY) ?: interrupted(), service.window(DISPLAY) ?: interrupted())

        fun read(service: HandsService, expected: Focus): Screen {
            val current = focus(service)
            if (!expected.allows(current)) interrupted()
            val window = requireNotNull(current.window)
            val nodes = if (current.app == service.packageName) emptyList() else service.nodes(DISPLAY, window)
            if (focus(service) != current) interrupted()
            return Screen(current.app, window, nodes)
        }
    }
}
