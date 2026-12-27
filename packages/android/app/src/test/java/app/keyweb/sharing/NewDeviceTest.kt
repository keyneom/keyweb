package app.keyweb.sharing

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.keyweb.data.VaultDatabase
import app.keyweb.vault.Clock
import app.keyweb.vault.MemoryVaultStorage
import app.keyweb.vault.VAULT_DOCUMENT
import app.keyweb.vault.VaultSync
import com.keyneom.synckit.crypto.V1KeyMetadata
import com.keyneom.synckit.sharing.ProtectedSharingIdentityCrypto
import com.keyneom.synckit.sharing.ProtectedSharingIdentityStore
import com.keyneom.synckit.sharing.ProtectedSharingIdentityV1
import com.keyneom.synckit.sharing.SharingIdentity
import java.util.UUID
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import app.keyweb.vault.VaultOp
import app.keyweb.vault.VaultState
import app.keyweb.vault.applyOps
import app.keyweb.vault.emptyVault
import app.keyweb.vault.field
import com.keyneom.synckit.sharing.CreateSharedBackupEnvelopeInput
import com.keyneom.synckit.sharing.MemorySharedBackupRegistry
import com.keyneom.synckit.sharing.SharedBackupParticipantInput
import com.keyneom.synckit.sharing.SharedBackupStorage
import com.keyneom.synckit.sharing.SharedDatasetDrivePermission
import com.keyneom.synckit.sharing.SharedDatasetPermission
import com.keyneom.synckit.sharing.SharedBackupEnvelopeV1
import com.keyneom.synckit.sharing.SharedBackupTransport
import com.keyneom.synckit.sharing.SharedDatasetFile
import com.keyneom.synckit.sharing.SharingCrypto
import com.keyneom.synckit.sharing.SharingRole
import com.keyneom.synckit.sharing.VersionedSharedDataset
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest

/**
 * A new phone, and a keyring somebody else shared.
 *
 * The file is in the folder of the person who shared it. The phone that joined
 * wrote down which file that was; a new phone has only the keyring's id, and
 * looked for it in its owner's own folder, where it never is.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class NewDeviceTest {

    /** Drive as one account sees it: its own folder, and what others let it open. */
    private class Account(private val everything: MutableMap<String, VersionedSharedDataset>) {
        val own = mutableSetOf<String>()
        val granted = mutableSetOf<String>()
        var offline = false

        /** Only the few calls these tests reach; anything else fails loudly. */
        val transport: SharedBackupTransport = object : SharedBackupTransport by unused() {
            override suspend fun listDatasets() =
                own.map { everything.getValue(it).listed() }

            override suspend fun readDataset(fileId: String): VersionedSharedDataset {
                check(fileId in own || fileId in granted) { "This account can't open $fileId." }
                return everything.getValue(fileId)
            }

            override suspend fun createDataset(
                datasetId: String,
                envelope: SharedBackupEnvelopeV1,
            ): VersionedSharedDataset {
                check(!offline) { "No connection." }
                val made = VersionedSharedDataset(
                    datasetId, "file-${everything.size}", "$datasetId.json", true, envelope, "1",
                )
                everything[made.fileId] = made
                own += made.fileId
                return made
            }

            override suspend fun writeDataset(
                current: VersionedSharedDataset,
                envelope: SharedBackupEnvelopeV1,
            ): VersionedSharedDataset {
                check(!offline) { "No connection." }
                return current.copy(envelope = envelope, version = current.version + "1").also {
                    everything[it.fileId] = it
                }
            }

            override suspend fun listDatasetPermissions(fileId: String) =
                emptyList<SharedDatasetDrivePermission>()

            override suspend fun ensureStorage() = SharedBackupStorage("app", "exchanges")

            override suspend fun setDatasetPermission(
                fileId: String,
                emailAddress: String,
                role: SharingRole,
                existingDirectPermissionId: String?,
                hasInheritedReadAccess: Boolean,
            ) = SharedDatasetPermission("permission-$emailAddress", "writer")
        }

        val reachable: suspend () -> List<SharedDatasetFile> =
            { (own + granted).map { everything.getValue(it).listed() } }

        private fun VersionedSharedDataset.listed() = SharedDatasetFile(datasetId, fileId, name, canEdit)
    }

    private val everything = mutableMapOf<String, VersionedSharedDataset>()
    private val me = SharingCrypto.generateIdentity()
    private val them = SharingCrypto.generateIdentity()

    private fun family(password: String = "theirs"): VaultState = applyOps(
        emptyVault(),
        listOf(
            VaultOp.KeyringPut("k", "001700000000000-00000-them", "family", "Family"),
            VaultOp.ItemPut(
                "i", "001700000000001-00000-them", "tv", "family",
                mapOf("title" to "Television", "password" to password),
            ),
        ),
    )

    /** They made [datasetId] and let me in, and I picked it once on my old phone. */
    private suspend fun sharedWithMe(datasetId: String, mine: Account): String {
        val theirs = Account(everything)
        val envelope = SharingCrypto.createSharedBackupEnvelopeV1(
            value = family(),
            codec = VaultStateCodec,
            identity = them,
            input = CreateSharedBackupEnvelopeInput(
                appId = KEYWEB_APP_ID,
                backupId = datasetId,
                participants = listOf(
                    SharedBackupParticipantInput(them.publicKey, SharingRole.OWNER),
                    SharedBackupParticipantInput(me.publicKey, SharingRole.WRITER),
                ),
            ),
        )
        val fileId = theirs.transport.createDataset(datasetId, envelope).fileId
        mine.granted += fileId
        return fileId
    }

    private fun newPhone(account: Account) = keywebSharingController(
        { me }, ReachableFiles(account.transport, account.reachable), MemorySharedBackupRegistry(),
    )

    @Test
    fun `a new phone opens a keyring that lives in somebody else's folder`() = runTest {
        val mine = Account(everything)
        sharedWithMe("keyweb-family", mine)

        val read = SharedKeyringRemote(newPhone(mine), "keyweb-family").read()

        assertEquals("theirs", read?.state?.items?.get("tv")?.field("password"))
    }

    @Test
    fun `somebody else's file can't stand in for yours`() = runTest {
        val mine = Account(everything)
        sharedWithMe(INDEX_DATASET_ID, mine)
        assertNull(IndexRemote(newPhone(mine)) { null }.read())

        val own = SharedDatasetFile("keyweb-home", "file-own", "home", true)
        val copy = SharedDatasetFile("keyweb-home", "file-copy", "home", true)
        assertEquals(listOf(own), withFilesOfOthers(listOf(own), listOf(own, copy)))
    }

    @Test
    fun `two files claiming to be one keyring are left alone`() {
        val one = SharedDatasetFile("keyweb-family", "file-1", "family", true)
        val two = SharedDatasetFile("keyweb-family", "file-2", "family", true)
        assertEquals(emptyList(), withFilesOfOthers(emptyList(), listOf(one, two)))
        assertEquals(listOf(one), withFilesOfOthers(emptyList(), listOf(one, one)))
    }

    /** One of this person's phones: its own storage and memory, the account's files. */
    private inner class Phone(account: Account, person: Person = Person(me)) {
        private val dao = VaultDatabase
            .open(ApplicationProvider.getApplicationContext(), "vault-${UUID.randomUUID()}")
            .dao()
        val identity = KeywebSharingIdentity(person.records, person.passkey, { error("This phone has no code.") })
        val controller = keywebSharingController(
            { identity.getOrCreate() },
            ReachableFiles(account.transport, account.reachable),
            RoomSharedBackupRegistry(dao),
        )
        private val remotes = mutableMapOf<String, SharedKeyringRemote>()
        private val index = IndexRemote(controller) { null }
        val sync = VaultSync(
            storage = MemoryVaultStorage(),
            remote = index,
            remoteFor = { id ->
                if (id == VAULT_DOCUMENT) index else remotes.getOrPut(id) { SharedKeyringRemote(controller, id) }
            },
            clock = Clock("phone-${UUID.randomUUID()}"),
        )
        val sharing = KeywebSharing(sync, controller, identity, dao)
    }

    /** The account's record, and the passkey its password manager gives to each phone. */
    private class Person(private val identity: SharingIdentity) {
        val records = object : ProtectedSharingIdentityStore {
            val held = mutableMapOf<String, ProtectedSharingIdentityV1>()
            override suspend fun load(appId: String) = held[appId]
            override suspend fun save(record: ProtectedSharingIdentityV1) { held[record.appId] = record }
            override suspend fun delete(appId: String) { held.remove(appId) }
        }
        val passkey = object : SharingKeySource {
            private val key = ByteArray(32) { 9 }
            override suspend fun keyFor(record: ProtectedSharingIdentityV1) = key.copyOf()
            override suspend fun create(appId: String) = wrap(appId, identity)
            override suspend fun wrap(appId: String, identity: SharingIdentity) = WrappedIdentity(
                ProtectedSharingIdentityCrypto.create(
                    appId,
                    V1KeyMetadata("passkey", "keyneom.github.io", ByteArray(32) { 1 }, ByteArray(32) { 2 }),
                    key.copyOf(),
                    identity,
                ),
                key.copyOf(),
            )
        }
    }

    /**
     * The whole of it, with nothing stood in for but Drive: one person shares,
     * the other joins on the phone they have, and then gets a new phone.
     */
    @Test
    fun `a keyring shared by link comes back on the next phone, without its old passwords`() =
        runBlocking<Unit> {
            val theirAccount = Account(everything)
            val myAccount = Account(everything)
            val owner = Phone(theirAccount, Person(them))
            owner.sync.putKeyring(keyringId = "family", name = "Family")
            for (password in listOf("before", "now")) {
                owner.sync.putItem(
                    itemId = "tv", keyringId = "family",
                    fields = mapOf("title" to "Television", "password" to password),
                )
            }
            owner.sync.putItem(itemId = "old", keyringId = "family", fields = mapOf("password" to "gone"))
            owner.sharing.ensureOwnFiles()
            owner.sync.deleteItems(listOf("old"))
            owner.sync.sync()

            val old = Phone(myAccount)
            old.sync.ensureSomewhere()
            old.sync.sync()
            val invited = ShareLinks.parseJoin(
                owner.sharing.shareKeyring("family", "me@example.com", SharingRole.WRITER),
            )!!
            val reply = old.sharing.joinFromLink(invited.invitation, invited.files, invited.label) { files ->
                files.forEach { myAccount.granted += it.fileId }
            }
            // Not let in while the old passwords can't be taken out.
            theirAccount.offline = true
            val answer = ShareLinks.parseResponse(reply)!!
            assertTrue(runCatching { owner.sharing.acceptResponse(answer) }.isFailure)
            assertEquals(emptyList(), old.sharing.adoptJoinedKeyrings())
            theirAccount.offline = false
            owner.sharing.acceptResponse(answer)

            assertEquals(listOf("Family"), old.sharing.adoptJoinedKeyrings())
            old.sync.sync()

            val new = Phone(myAccount)
            new.sync.ensureSomewhere()
            new.sync.sync()
            for (phone in listOf(old, new)) {
                val state = phone.sync.state()
                assertEquals("now", state.items["tv"]?.field("password"))
                assertFalse(Regex("before|gone").containsMatchIn(state.toString()))
            }
            assertEquals(emptyList(), new.sync.notArrived())
        }

    @Test
    fun `a new phone gets back a keyring shared with its last one`() = runBlocking<Unit> {
        val account = Account(everything)
        val old = Phone(account)
        old.sync.ensureSomewhere()
        old.sync.sync()
        sharedWithMe("keyweb-family", account)
        old.sharing.findSharedWithMe()
        assertEquals(listOf("Family"), old.sharing.adoptJoinedKeyrings())
        old.sync.sync()

        val new = Phone(account)
        new.sync.ensureSomewhere()
        new.sync.sync()

        assertEquals("theirs", new.sync.state().items["tv"]?.field("password"))
        assertEquals(emptyList(), new.sync.notArrived())
        new.sharing.refreshShared()
        assertEquals(setOf("family"), new.sharing.sharedKeyrings(new.sync.state()))
        assertEquals(emptySet(), new.sharing.readOnlyKeyrings(new.sync.state()))
    }

    @Test
    fun `and one its last phone never got to write down`() = runBlocking<Unit> {
        val account = Account(everything)
        val old = Phone(account)
        old.sync.ensureSomewhere()
        old.sync.sync()
        sharedWithMe("keyweb-family", account)

        val new = Phone(account)
        new.sync.sync()
        new.sharing.findSharedWithMe()
        assertEquals(listOf("Family"), new.sharing.adoptJoinedKeyrings())
        assertEquals("theirs", new.sync.state().items["tv"]?.field("password"))

        // Removing it is remembered, so the next phone doesn't bring it back.
        new.sync.leaveKeyring("family")
        new.sync.sync()
        val next = Phone(account)
        next.sync.sync()
        next.sharing.findSharedWithMe()
        assertEquals(emptyList(), next.sharing.adoptJoinedKeyrings())
    }

    @Test
    fun `a keyring this account can't open is said to be missing`() = runBlocking<Unit> {
        val account = Account(everything)
        val old = Phone(account)
        old.sync.ensureSomewhere()
        old.sync.sync()
        sharedWithMe("keyweb-family", account)
        old.sharing.findSharedWithMe()
        old.sharing.adoptJoinedKeyrings()
        old.sync.sync()
        account.granted.clear()

        val new = Phone(account)
        new.sync.sync()
        assertEquals("Family", new.sync.state().keyrings["family"]?.name?.value)
        assertEquals(listOf("family"), new.sync.notArrived())
        // And nothing is made in its place that would hide it later.
        new.sharing.ensureOwnFiles()
        assertTrue(account.own.none { everything.getValue(it).datasetId == "keyweb-family" })
    }

    @Test
    fun `a file the connection dropped on is made next time`() = runBlocking<Unit> {
        val account = Account(everything)
        val phone = Phone(account)
        phone.sync.putKeyring(keyringId = "home", name = "Home")
        phone.sync.putItem(itemId = "wifi", keyringId = "home", fields = mapOf("title" to "Wifi"))
        phone.sync.sync()
        account.offline = true
        assertTrue(runCatching { phone.sharing.ensureOwnFiles() }.isFailure)
        account.offline = false
        phone.sharing.ensureOwnFiles()
        phone.sync.sync()

        val new = Phone(account)
        new.sync.sync()
        assertEquals("Wifi", new.sync.state().items["wifi"]?.field("title"))
    }

    private companion object {
        fun unused(): SharedBackupTransport = Proxy.newProxyInstance(
            SharedBackupTransport::class.java.classLoader,
            arrayOf(SharedBackupTransport::class.java),
        ) { _, method, _ -> error("Nothing here asks for ${method.name}.") } as SharedBackupTransport
    }
}
