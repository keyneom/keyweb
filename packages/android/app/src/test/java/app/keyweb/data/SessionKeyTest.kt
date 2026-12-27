package app.keyweb.data

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.keyweb.vault.Clock
import app.keyweb.vault.RemoteRevision
import app.keyweb.vault.RemoteVaultStore
import app.keyweb.vault.VaultCipher
import app.keyweb.vault.VaultState
import app.keyweb.vault.VaultSync
import app.keyweb.vault.field
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The vault stays usable for as long as Keyweb is unlocked, not for five minutes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class SessionKeyTest {

    private class FingerprintTooOld : Exception()

    /** The Keystore's key: usable for a while after a fingerprint, and then not. */
    private class Hardware : VaultCipher {
        var usable = true
        override fun seal(plaintext: String): String {
            if (!usable) throw FingerprintTooOld()
            return "v1.$plaintext"
        }
        override fun open(sealed: String): String {
            if (!usable) throw FingerprintTooOld()
            return sealed.removePrefix("v1.")
        }
    }

    private object Nowhere : RemoteVaultStore {
        override suspend fun read(): RemoteRevision? = null
        override suspend fun write(state: VaultState, expectedVersion: String?, createOnly: Boolean) = "1"
    }

    private val dao = VaultDatabase
        .open(ApplicationProvider.getApplicationContext(), "vault-${UUID.randomUUID()}")
        .dao()

    private fun engine(cipher: VaultCipher) =
        VaultSync(RoomVaultStorage(dao, cipher), Nowhere, Clock("test"), remoteFor = { Nowhere })

    @Test
    fun `a password can be saved long after the fingerprint was given`() = runBlocking {
        val hardware = Hardware()
        val engine = engine(unlockedCipher(dao, hardware))
        hardware.usable = false

        engine.putKeyring("mine", "Just mine")
        engine.putItem("bank", "mine", mapOf("title" to "Bank"))
        assertEquals("Bank", engine.state().items["bank"]?.field("title"))
    }

    @Test
    fun `opening it again takes the fingerprint`() = runBlocking {
        val hardware = Hardware()
        unlockedCipher(dao, hardware)
        hardware.usable = false
        assertFailsWith<FingerprintTooOld> { unlockedCipher(dao, hardware) }
        Unit
    }

    @Test
    fun `the same key comes back every time`() = runBlocking {
        val hardware = Hardware()
        val sealed = unlockedCipher(dao, hardware).seal("secret")
        assertTrue(sealed.startsWith("v2."))
        assertEquals("secret", unlockedCipher(dao, hardware).open(sealed))
    }

    /** A vault from before, with a keyring nobody will touch and an edit still waiting. */
    @Test
    fun `everything the hardware key locked is moved over at unlock`() = runBlocking {
        val hardware = Hardware()
        val before = engine(hardware)
        before.putKeyring("mine", "Just mine")
        before.putItem("bank", "mine", mapOf("title" to "Bank"))
        before.attachFile("bank", "mine", "blob:a", "a.pdf", "application/pdf", "x".repeat(900_000), 900_000)
        before.bindKeyring("mine", "ds-mine")
        dao.putMeta(MetaRow("recovery-secret", hardware.seal("the code")))
        val whole = before.state()
        val waiting = RoomVaultStorage(dao, hardware).pending("ds-mine")
        assertNotEquals(emptyList(), waiting)

        val cipher = unlockedCipher(dao, hardware)
        resealHardwareRows(dao, RoomVaultStorage(dao, cipher), cipher)
        hardware.usable = false

        val storage = RoomVaultStorage(dao, cipher)
        assertEquals(whole, engine(cipher).state())
        assertEquals(waiting, storage.pending("ds-mine"))
        assertEquals("the code", cipher.open(dao.meta("recovery-secret")!!))
    }
}
