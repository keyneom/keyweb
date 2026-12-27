package app.keyweb.vault

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The web's `health.test.ts` asks the same of the same file. */
class HealthTest {
    @Test
    fun `says which passwords to change, as the browser does`() {
        val fixture = Json.parseToJsonElement(File("../../../fixtures/health-v1.json").readText()).jsonObject
        val items = fixture.getValue("items").jsonArray.map { it.jsonObject }
        val state = applyOps(
            emptyVault(),
            items.mapIndexed { i, item ->
                val id = item.getValue("id").jsonPrimitive.content
                VaultOp.ItemPut(
                    opId = id,
                    ts = "0017000000000${"%02d".format(i)}-00000-t",
                    itemId = id,
                    keyringId = "ring",
                    fields = (item - "id" - "why").mapValues { it.value.jsonPrimitive.content },
                )
            },
        )
        val check = checkPasswords(state)
        val why = check.weak.associate { it.item.id to it.why.name.lowercase() }
        for (item in items) {
            val id = item.getValue("id").jsonPrimitive.content
            val expected = item.getValue("why").takeIf { it != JsonNull }?.jsonPrimitive?.content
            assertEquals(id to expected, id to why[id])
        }
        assertEquals(fixture.getValue("checked").jsonPrimitive.int, check.checked)
        assertEquals(
            fixture.getValue("reused").jsonArray.map { group -> group.jsonArray.map { it.jsonPrimitive.content } },
            check.reused.map { group -> group.map { it.id } },
        )
    }
}
