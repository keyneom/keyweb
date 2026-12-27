package app.keyweb.sharing

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.keyweb.data.VaultDatabase
import app.keyweb.vault.VaultCipher
import com.keyneom.synckit.crypto.V1KeyMetadata
import com.keyneom.synckit.sharing.ProtectedSharingIdentityCrypto
import com.keyneom.synckit.sharing.ProtectedSharingIdentityStore
import com.keyneom.synckit.sharing.ProtectedSharingIdentityV1
import com.keyneom.synckit.sharing.SharingIdentity
import java.security.SecureRandom
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Opening the app asks for a fingerprint, and not for a passkey after it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class RememberedSharingKeyTest {

    /** A passkey, counting how often somebody would have been asked for it. */
    private class CountingPasskey : SharingKeySource {
        var asked = 0
        private val keys = mutableMapOf<String, ByteArray>()

        override suspend fun keyFor(record: ProtectedSharingIdentityV1): ByteArray {
            asked += 1
            return keys.getValue(record.credentialId).copyOf()
        }

        override suspend fun create(appId: String) = make(appId, null)
        override suspend fun wrap(appId: String, identity: SharingIdentity) = make(appId, identity)

        private fun make(appId: String, identity: SharingIdentity?): WrappedIdentity {
            asked += 1
            val metadata = V1KeyMetadata("passkey-$asked", "keyneom.github.io", random(), random())
            val key = random()
            keys[metadata.credentialId] = key.copyOf()
            return WrappedIdentity(ProtectedSharingIdentityCrypto.create(appId, metadata, key, identity), key)
        }

        private fun random() = ByteArray(32).also(SecureRandom()::nextBytes)
    }

    private class Records : ProtectedSharingIdentityStore {
        val held = mutableMapOf<String, ProtectedSharingIdentityV1>()
        override suspend fun load(appId: String) = held[appId]
        override suspend fun save(record: ProtectedSharingIdentityV1) { held[record.appId] = record }
        override suspend fun delete(appId: String) { held.remove(appId) }
    }

    private class Reversing(private val opens: Boolean = true) : VaultCipher {
        override fun seal(plaintext: String) = plaintext.reversed()
        override fun open(sealed: String) = if (opens) sealed.reversed() else error("Damaged.")
    }

    private val dao = VaultDatabase
        .open(ApplicationProvider.getApplicationContext(), "vault-${UUID.randomUUID()}")
        .dao()
    private val passkey = CountingPasskey()
    private val records = Records()

    /** Everything the app has after an unlock: nothing in memory, only what was stored. */
    private fun unlocked(cipher: VaultCipher = Reversing()) = KeywebSharingIdentity(
        store = records,
        passkey = passkey,
        secret = { ByteArray(20) { 7 } },
        remembered = RememberedSharingKey(dao, cipher),
    )

    @Test
    fun `is asked for once, however many times the app is unlocked`() = runBlocking {
        val me = unlocked().getOrCreate().publicKey.keyId
        repeat(3) { assertEquals(me, unlocked().get().publicKey.keyId) }
        assertEquals(1, passkey.asked)
    }

    @Test
    fun `is asked for once on a phone joining an account that already has one`() = runBlocking {
        val elsewhere = passkey.create(KEYWEB_SHARING_APP_ID)
        records.save(elsewhere.result.record)
        passkey.asked = 0
        repeat(3) { unlocked().get() }
        assertEquals(1, passkey.asked)
    }

    @Test
    fun `is asked for again when the record was replaced on another device`() = runBlocking {
        val me = unlocked().getOrCreate()
        records.save(passkey.wrap(KEYWEB_SHARING_APP_ID, me).result.record)
        passkey.asked = 0
        repeat(2) { assertEquals(me.publicKey.keyId, unlocked().get().publicKey.keyId) }
        assertEquals(1, passkey.asked)
    }

    @Test
    fun `falls back to the passkey when what was kept cannot be read`() = runBlocking {
        val me = unlocked().getOrCreate().publicKey.keyId
        assertEquals(me, unlocked(Reversing(opens = false)).get().publicKey.keyId)
        assertEquals(2, passkey.asked)
    }

    @Test
    fun `a record only the code opens asks for nothing until somebody wants the passkey`() =
        runBlocking {
            val me = unlocked().getOrCreate()
            // The lock the printed code opens, standing where the passkey's should be.
            records.save(relabel(records.held.getValue(RECOVERY_APP_ID), me))
            passkey.asked = 0

            assertEquals(me.publicKey.keyId, unlocked().get().publicKey.keyId)
            assertFalse(unlocked().opensWithPasskey())
            assertEquals(0, passkey.asked)

            unlocked().addPasskey()
            assertTrue(unlocked().opensWithPasskey())
            assertEquals(me.publicKey.keyId, unlocked().get().publicKey.keyId)
            assertEquals(1, passkey.asked)
        }

    /** The recovery lock again, filed under the everyday id as the first versions did. */
    private fun relabel(lock: ProtectedSharingIdentityV1, me: SharingIdentity): ProtectedSharingIdentityV1 {
        val salt = base64UrlToBytes(lock.kdfSalt)
        val metadata = V1KeyMetadata("recovery", "keyweb", ByteArray(32) { 1 }, salt)
        val key = app.keyweb.vault.hkdfSha256(
            ByteArray(20) { 7 },
            salt,
            "keyweb-sharing-identity-wrap-v1".toByteArray(),
            32,
        )
        return ProtectedSharingIdentityCrypto.create(KEYWEB_SHARING_APP_ID, metadata, key, me).record
    }
}
