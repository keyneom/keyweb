package app.keyweb.vault

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest

/**
 * A device with nothing on it, joining a backup that already exists.
 *
 * It has made itself a keyring before it has seen the account's, and it is
 * told which keyrings there are before it has any of their passwords. Neither
 * may be mistaken for news. The web's `new-device.test.ts`, case for case.
 */
class NewDeviceTest {

    private val root = FakeRemote()
    private val family = FakeRemote()

    private fun device(node: String, reachable: Boolean = true) = VaultSync(
        storage = MemoryVaultStorage(),
        remote = root,
        remoteFor = { id ->
            when {
                id == VAULT_DOCUMENT -> root
                id == "ds-family" && reachable -> family
                else -> null
            }
        },
        clock = Clock(node),
    )

    @Test
    fun `keeps the name somebody gave their first keyring`() = runTest {
        val old = device("old")
        old.ensureSomewhere()
        old.putKeyring(keyringId = "personal", name = "Home")
        old.sync()

        val fresh = device("fresh")
        assertEquals("Just mine", fresh.ensureSomewhere().keyrings["personal"]?.name?.value)
        fresh.sync()
        assertEquals("Home", fresh.state().keyrings["personal"]?.name?.value)
        old.sync()
        assertEquals("Home", old.state().keyrings["personal"]?.name?.value)
    }

    @Test
    fun `does not bring back a keyring that was deleted`() = runTest {
        val old = device("old")
        old.putKeyring(keyringId = "work", name = "Work")
        old.putKeyring(keyringId = "personal", name = "Just mine")
        old.deleteKeyring("personal")
        old.sync()

        val fresh = device("fresh")
        fresh.ensureSomewhere()
        fresh.sync()
        assertEquals(listOf("work"), liveKeyrings(fresh.state()).map { it.id })
    }

    @Test
    fun `still makes somewhere to put things once every keyring is deleted`() = runTest {
        val only = device("only")
        only.ensureSomewhere()
        only.deleteKeyring("personal")
        assertEquals(1, liveKeyrings(only.ensureSomewhere()).size)
    }

    @Test
    fun `knows an empty keyring from one that hasn't arrived`() = runTest {
        val old = device("old")
        old.putKeyring(keyringId = "family", name = "Family")
        old.bindKeyring("family", "ds-family")
        old.sync()
        assertEquals(emptyList(), old.notArrived())

        val cutOff = device("cut-off", reachable = false)
        cutOff.sync()
        assertEquals("Family", cutOff.state().keyrings["family"]?.name?.value)
        assertEquals(listOf("family"), cutOff.notArrived())

        val fresh = device("fresh")
        fresh.sync()
        assertEquals(emptyList(), fresh.notArrived())
    }
}
