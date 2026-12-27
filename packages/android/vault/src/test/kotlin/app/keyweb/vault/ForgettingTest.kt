package app.keyweb.vault

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * What a keyring used to hold, before somebody new can read it.
 *
 * A merge never removes anything, so the hard part is not taking the old
 * passwords out but keeping them out, once a device that still has them syncs.
 * The web's `forgetting.test.ts`, case for case.
 */
class ForgettingTest {

    private val root = FakeRemote()
    private val family = FakeRemote()

    private fun device(node: String) = VaultSync(
        storage = MemoryVaultStorage(),
        remote = root,
        remoteFor = { id ->
            when (id) {
                VAULT_DOCUMENT -> root
                "ds-family" -> family
                else -> null
            }
        },
        clock = Clock(node),
    )

    private suspend fun inFile() = family.read()!!.state

    private fun past(state: VaultState) = state.items.getValue("wifi").pastValues().map { it.value }

    private suspend fun started(): VaultSync {
        val mine = device("mine")
        mine.putKeyring(keyringId = "family", name = "Family")
        for (password in listOf("first", "second", "third")) {
            mine.putItem(
                itemId = "wifi",
                keyringId = "family",
                fields = mapOf("title" to "Wifi", "password" to password),
            )
        }
        mine.putItem(itemId = "old", keyringId = "family", fields = mapOf("password" to "gone"))
        mine.bindKeyring("family", "ds-family", keepHistory = true)
        mine.deleteItems(listOf("old"))
        mine.sync()
        return mine
    }

    @Test
    fun `leaves the file with only what is on the list`() = runTest {
        val mine = started()
        assertEquals(listOf("second", "first"), past(inFile()))
        assertTrue(holdsEarlier(inFile()))

        mine.forgetEarlier(listOf("ds-family"))
        mine.sync()

        assertFalse(holdsEarlier(inFile()))
        assertFalse(Regex("first|second|gone").containsMatchIn(inFile().toString()))
        assertEquals("third", inFile().items.getValue("wifi").field("password"))
    }

    @Test
    fun `holds when a device that still has them syncs`() = runTest {
        val mine = started()
        val other = device("other")
        other.sync()
        assertEquals(listOf("second", "first"), past(other.state()))
        other.putItem(itemId = "wifi", keyringId = "family", fields = mapOf("notes" to "Upstairs"))

        mine.forgetEarlier(listOf("ds-family"))
        mine.sync()
        other.sync()
        mine.sync()

        for (state in listOf(inFile(), other.state(), mine.state())) {
            assertEquals(emptyList(), past(state))
            assertEquals("Upstairs", state.items.getValue("wifi").field("notes"))
        }
    }

    @Test
    fun `still remembers what is replaced from then on`() = runTest {
        val mine = started()
        mine.forgetEarlier(listOf("ds-family"))
        mine.putItem(itemId = "wifi", keyringId = "family", fields = mapOf("password" to "fourth"))
        mine.sync()
        assertEquals(listOf("third"), past(inFile()))
    }

    @Test
    fun `comes out the same in whatever order it is heard`() = runTest {
        val mine = started()
        val before = inFile()
        mine.forgetEarlier(listOf("ds-family"))
        mine.sync()
        val forgot = inFile()
        val (opId, ts) = mine.stamp()
        val edited = applyOps(
            before,
            listOf(VaultOp.ItemPut(opId, ts, "wifi", "family", mapOf("password" to "fourth"))),
        )
        val all = listOf(
            mergeVaults(mergeVaults(before, forgot), edited),
            mergeVaults(before, mergeVaults(forgot, edited)),
            mergeVaults(edited, mergeVaults(before, forgot)),
            mergeVaults(mergeVaults(edited, forgot), forgot),
        )
        for (state in all) {
            assertEquals(all.first(), state)
            assertEquals(listOf("third"), past(state))
        }
    }
}
