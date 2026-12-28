package dev.freehands.runtime

import dev.freehands.access.Node
import dev.moss.runtime.contract.ContractNames
import dev.moss.runtime.contract.RetryPolicy
import dev.moss.runtime.service.DescriptorBuilder
import dev.moss.runtime.service.JsonSchema
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class PhoneUseTest {
    private val descriptor = DescriptorBuilder.validate(File("src/runtime/assets"), "agent/service.json")
    private val button = Node("Read", "Button", 10, 10, 110, 55, clickable = true, packageName = "target", windowId = 2)

    @Test fun leaseAndRetryPolicy() {
        assertTrue(descriptor.isolated.isEmpty())
        assertEquals("dev.freehands", descriptor.serviceId)
        assertEquals(setOf("phone.open", "phone.read", "phone.act", "phone.close"), descriptor.capabilities.map { it.id }.toSet())
        descriptor.capabilities.forEach {
            assertEquals(if (it.id == "phone.close") null else ContractNames.RESOURCE_SYSTEM_UI, it.exclusiveResource)
            assertEquals(if (it.id == "phone.read") RetryPolicy.READ_ONLY else RetryPolicy.UNSAFE, it.retryPolicy)
        }
    }

    @Test fun onlyStructuredActions() {
        val schema = JsonSchema(descriptor.capabilities.single { it.id == "phone.act" }.inputSchema)
        fun problem(body: String) = schema.firstProblem(Json.parseToJsonElement("""{"id":"abc","snapshot":"v",$body}"""))
        assertNull(problem(""""op":"tap","element":1"""))
        assertNotNull(problem(""""op":"tap","element":0"""))
        assertNotNull(problem(""""op":"type","element":1"""))
        assertNotNull(problem(""""op":"tap","element":1,"confirmed":true"""))
        assertNotNull(problem(""""op":"shell""""))
    }

    @Test fun staleWindowOrNodeStopsTheSession() {
        val previous = Screen("target", 2, listOf(button))
        val args = buildJsonObject { put("snapshot", previous.describe().getValue("snapshot")) }
        Screen("target", 2, listOf(button)).validate(previous, args)
        listOf(Screen("other", 2, listOf(button)), Screen("target", 3, listOf(button)),
            Screen("target", 2, listOf(button.copy(label = "Pay")))).forEach {
            assertEquals("USER_INTERRUPTED", assertThrows(Refusal::class.java) { it.validate(previous, args) }.code)
        }
        assertThrows(Refusal::class.java) { previous.validate(null, args) }
    }

    @Test fun noPasswordsOrOtherPackages() {
        val page = Screen("target", 2, listOf(button, button.copy(password = true, label = "private"), button.copy(packageName = "other", label = "hidden")))
        val rows = page.describe().getValue("elements").jsonArray
        assertEquals(1, rows.size)
        assertEquals("Read", rows.first().jsonObject.string("label"))
    }

    @Test fun editableTextIsNotReturnedAndMovingCursorInvalidatesInput() {
        val field = button.copy(editable = true, filled = true, selection = 1 to 1)
        val previous = Screen("target", 2, listOf(field))
        val data = previous.describe()
        assertEquals("", data.getValue("elements").jsonArray.first().jsonObject.string("label"))
        val changed = Screen("target", 2, listOf(field.copy(selection = 0 to 1)))
        assertThrows(Refusal::class.java) { changed.validate(previous, data) }
    }

    @Test fun foregroundTransitionIsBoundToTheRequestedApp() {
        val page = Screen("target", 2, emptyList())
        val expected = page.after(buildJsonObject { put("op", "open"); put("package", "other") })
        assertTrue(expected.allows(Screen.Focus("other", 3)))
        assertFalse(expected.allows(Screen.Focus("unexpected", 4)))
        assertFalse(page.focus.allows(Screen.Focus("target", 3)))
    }
}
