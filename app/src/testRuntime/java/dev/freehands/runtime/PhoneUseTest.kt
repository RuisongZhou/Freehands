package dev.freehands.runtime

import dev.freehands.access.Node
import com.kylinos.ai.capability.contract.ContractNames
import com.kylinos.ai.capability.contract.RetryPolicy
import com.kylinos.ai.capability.service.DescriptorBuilder
import com.kylinos.ai.capability.service.JsonSchema
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class PhoneUseTest {
    private val descriptor = DescriptorBuilder.validate(File("src/runtime/assets"), "capability/service.json")
    private val button = Node("Read", "Button", 10, 10, 110, 55, clickable = true, packageName = "target", windowId = 2)

    @Test fun leaseAndRetryPolicy() {
        assertTrue(descriptor.isolated.isEmpty())
        assertEquals("phone", descriptor.serviceId)
        assertEquals("2.0.0", descriptor.serviceVersion)
        assertEquals("2.0", descriptor.spiVersion.toString())
        assertEquals(setOf("open", "read", "act", "close"), descriptor.capabilities.map { it.id }.toSet())
        descriptor.capabilities.forEach {
            assertEquals("2.0", it.version.toString())
            assertEquals(if (it.id == "close") null else ContractNames.RESOURCE_SYSTEM_UI, it.exclusiveResource)
            assertEquals(if (it.id == "read") RetryPolicy.READ_ONLY else RetryPolicy.UNSAFE, it.retryPolicy)
        }
    }

    @Test fun onlyStructuredActions() {
        val schema = JsonSchema(descriptor.capabilities.single { it.id == "act" }.inputSchema)
        fun problem(body: String) = schema.firstProblem(Json.parseToJsonElement("""{"controlId":"abc","snapshotId":"v",$body}"""))
        assertNull(problem(""""action":"open_app","packageName":"target""""))
        assertNotNull(problem(""""action":"open_app""""))
        assertNull(problem(""""action":"type","elementId":1,"text":"hello""""))
        for (action in listOf("scroll_up", "scroll_down", "back", "home")) {
            assertNull(problem(""""action":"$action""""))
        }
        assertNull(problem(""""action":"tap","elementId":1"""))
        assertNotNull(problem(""""action":"tap","elementId":0"""))
        assertNotNull(problem(""""action":"type","elementId":1"""))
        assertNotNull(problem(""""action":"tap","elementId":1,"confirmed":true"""))
        assertNotNull(problem(""""action":"shell""""))
    }

    @Test fun staleWindowOrNodeStopsTheSession() {
        val previous = Screen("target", 2, listOf(button))
        val args = buildJsonObject { put("snapshotId", previous.describe().getValue("snapshotId")) }
        Screen("target", 2, listOf(button)).validate(previous, args)
        listOf(Screen("other", 2, listOf(button)), Screen("target", 3, listOf(button)),
            Screen("target", 2, listOf(button.copy(label = "Pay")))).forEach {
            assertEquals("USER_INTERRUPTED", assertThrows(Refusal::class.java) { it.validate(previous, args) }.code)
        }
        assertThrows(Refusal::class.java) { previous.validate(null, args) }
    }

    @Test fun noPasswordsOrOtherPackages() {
        val page = Screen("target", 2, listOf(button, button.copy(password = true, label = "private"), button.copy(packageName = "other", label = "hidden")))
        val data = page.describe()
        assertEquals(setOf("packageName", "snapshotId", "elements"), data.keys)
        assertEquals("target", data.string("packageName"))
        val rows = data.getValue("elements").jsonArray
        assertEquals("1", rows.first().jsonObject.string("elementId"))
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
        val expected = page.after(buildJsonObject { put("action", "open_app"); put("packageName", "other") })
        assertTrue(expected.allows(Screen.Focus("other", 3)))
        assertFalse(expected.allows(Screen.Focus("unexpected", 4)))
        assertFalse(page.focus.allows(Screen.Focus("target", 3)))
    }
}
