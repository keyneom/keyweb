package app.keyweb.data

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteBlobTooBigException
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import app.keyweb.vault.Clock
import app.keyweb.vault.MemoryVaultStorage
import app.keyweb.vault.PlaintextVaultCipher
import app.keyweb.vault.RemoteRevision
import app.keyweb.vault.RemoteVaultStore
import app.keyweb.vault.VAULT_DOCUMENT
import app.keyweb.vault.VaultCipher
import app.keyweb.vault.VaultOp
import app.keyweb.vault.VaultState
import app.keyweb.vault.VaultSync
import app.keyweb.vault.emptyVault
import app.keyweb.vault.field
import app.keyweb.vault.visibleItems
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The vault on disk, on the database it really runs on.
 *
 * Everything else tests the engine against a map in memory, which holds a
 * value of any size. SQLite on Android does not: a row over two megabytes can
 * be written and then never read. That is a vault which saves perfectly and
 * cannot be opened again.
 */
@RunWith(RobolectricTestRunner::class)
// Before Android 12, where SQLite also stops at 999 values in a statement.
@Config(sdk = [30], application = Application::class)
class VaultStorageTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** A name of its own each time, because an opened one is kept for the process. */
    private fun database(name: String = "vault-${UUID.randomUUID()}"): VaultDatabase =
        VaultDatabase.open(context, name)

    /** Counts what it is asked to do, and makes what it seals recognisably not the original. */
    private class CountingCipher : VaultCipher {
        var sealed = 0L
        override fun seal(plaintext: String): String {
            sealed += plaintext.length
            return plaintext.reversed()
        }
        override fun open(sealed: String) = sealed.reversed()
    }

    private object Nowhere : RemoteVaultStore {
        override suspend fun read(): RemoteRevision? = null
        override suspend fun write(state: VaultState, expectedVersion: String?, createOnly: Boolean) = "1"
    }

    private fun engine(storage: RoomVaultStorage) =
        VaultSync(storage, Nowhere, Clock("test"), remoteFor = { Nowhere })

    private suspend fun VaultSync.file(name: String, size: Int, itemId: String = "passport") =
        attachFile(itemId, "mine", "blob:$name", name, "application/pdf", bytes(name, size), size)

    private fun bytes(name: String, size: Int) = name.repeat(size / name.length + 1).take(size)

    private suspend fun VaultSync.passport() {
        putKeyring("mine", "Just mine")
        putItem("passport", "mine", mapOf("title" to "Passport", "url" to "gov.example"))
    }

    @Test
    fun `a vault holding far more than one row can is still readable`() = runBlocking {
        val dao = database().dao()
        val engine = engine(RoomVaultStorage(dao, CountingCipher()))
        engine.passport()
        for (name in listOf("a", "b", "c")) engine.file(name, 5_000_000)

        // A new storage, so nothing is remembered from having written it.
        val storage = RoomVaultStorage(dao, CountingCipher())
        val state = storage.readState()
        for (name in listOf("a", "b", "c")) {
            assertEquals(bytes(name, 5_000_000), state.items["blob:$name"]?.field("secret:data"))
        }
        val queued = storage.pending().filterIsInstance<VaultOp.ItemPut>()
        assertEquals(bytes("c", 5_000_000), queued.last { it.itemId == "blob:c" }.fields["secret:data"])
    }

    /**
     * What is on the phone of somebody who is already locked out.
     *
     * The row was written by the last version and is too long to read. Opening
     * the vault has to work before anything can be rewritten.
     */
    @Test
    fun `a vault an earlier version made unreadable opens, and is put right`() = runBlocking {
        val name = "version-two-${UUID.randomUUID()}"
        val file = context.getDatabasePath(name).apply { parentFile?.mkdirs() }
        val memory = MemoryVaultStorage()
        val before = VaultSync(memory, Nowhere, Clock("old"))
        before.passport()
        before.file("scan", 6_000_000)
        val state = before.state()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { old ->
            old.execSQL("CREATE TABLE vault_state (document TEXT NOT NULL PRIMARY KEY, json TEXT NOT NULL)")
            old.execSQL(
                "CREATE TABLE outbox (seq INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "opId TEXT NOT NULL, json TEXT NOT NULL, document TEXT NOT NULL)",
            )
            old.execSQL("CREATE TABLE meta (`key` TEXT NOT NULL PRIMARY KEY, value TEXT NOT NULL)")
            old.execSQL(
                "INSERT INTO vault_state VALUES ('', ?)",
                arrayOf(Json.encodeToString(VaultState.serializer(), state).reversed()),
            )
            for (op in memory.pending()) {
                old.execSQL(
                    "INSERT INTO outbox (opId, json, document) VALUES (?, ?, '')",
                    arrayOf(op.opId, Json.encodeToString(VaultOp.serializer(), op).reversed()),
                )
            }
            old.version = 2
            // The lockout itself: how the last version asked for this row.
            assertFailsWith<SQLiteBlobTooBigException> {
                old.rawQuery("SELECT json FROM vault_state WHERE document = ''", null)
                    .use { it.moveToFirst(); it.getString(0) }
            }
        }

        val dao = database(name).dao()
        val storage = RoomVaultStorage(dao, CountingCipher())
        assertEquals(state, storage.readState())
        assertEquals(memory.pending(), storage.pending())

        engine(storage).putItem("wifi", "mine", mapOf("title" to "Wifi"))
        assertTrue(dao.stateLength(VAULT_DOCUMENT)!! < 10_000)
        val again = RoomVaultStorage(dao, CountingCipher()).readState()
        assertEquals(state.items["blob:scan"], again.items["blob:scan"])
    }

    @Test
    fun `changing a password does not seal its files again`() = runBlocking {
        val cipher = CountingCipher()
        val engine = engine(RoomVaultStorage(database().dao(), cipher))
        engine.passport()
        engine.file("scan", 3_000_000)
        cipher.sealed = 0
        engine.putItem("passport", "mine", mapOf("note" to "renew in May"))
        assertTrue(cipher.sealed < 20_000, "sealed ${cipher.sealed} characters")
    }

    @Test
    fun `a file taken off a password leaves the disk once it has been published`() = runBlocking {
        val dao = database().dao()
        val storage = RoomVaultStorage(dao, CountingCipher())
        val engine = engine(storage)
        engine.passport()
        engine.file("scan", 3_000_000)
        val id = dao.usedBy(documentOwner(VAULT_DOCUMENT)).single()

        engine.removeAttachment("passport", "blob:scan")
        // Still queued, so still needed: it has not reached the backup.
        assertTrue(dao.piece(id, 0) != null)
        storage.ack(storage.pending().map { it.opId })
        assertEquals(null, dao.piece(id, 0))
        assertEquals("", storage.readState().items["blob:scan"]?.field("secret:data"))
    }

    @Test
    fun `leaving a keyring takes its files off the disk`() = runBlocking {
        val dao = database().dao()
        val storage = RoomVaultStorage(dao, CountingCipher())
        val engine = engine(storage)
        engine.passport()
        engine.file("scan", 100_000)
        storage.ack(storage.pending().map { it.opId })
        engine.bindKeyring("mine", "ds-mine")
        storage.ack(storage.pending().map { it.opId })
        val id = dao.usedBy(documentOwner("ds-mine")).single()
        engine.leaveKeyring("mine")
        assertEquals(null, dao.piece(id, 0))
    }

    @Test
    fun `a damaged file costs that file and nothing else`() = runBlocking {
        val dao = database().dao()
        val engine = engine(RoomVaultStorage(dao, CountingCipher()))
        engine.passport()
        engine.file("scan", 2_000_000)
        val id = dao.usedBy(documentOwner(VAULT_DOCUMENT)).single()
        val other = dao.piece(id, 1)!!
        dao.putPiece(ValuePieceRow(id, 0, other))

        val state = RoomVaultStorage(dao, CountingCipher()).readState()
        assertEquals("Passport", state.items["passport"]?.field("title"))
        assertEquals("", state.items["blob:scan"]?.field("secret:data"))
    }

    @Test
    fun `what the backup has wins over a file this phone lost`() = runBlocking {
        val dao = database().dao()
        val engine = engine(RoomVaultStorage(dao, CountingCipher()))
        engine.passport()
        engine.file("scan", 2_000_000)
        val whole = engine.state()
        val id = dao.usedBy(documentOwner(VAULT_DOCUMENT)).single()
        dao.putPiece(ValuePieceRow(id, 0, "damaged"))

        val storage = RoomVaultStorage(dao, CountingCipher())
        storage.applyRemote(app.keyweb.vault.mergeVaults(whole, storage.readState()))
        assertEquals(
            whole.items["blob:scan"],
            RoomVaultStorage(dao, CountingCipher()).readState().items["blob:scan"],
        )
    }

    @Test
    fun `a large import can be acknowledged`() = runBlocking {
        val storage = RoomVaultStorage(database().dao(), PlaintextVaultCipher)
        val engine = engine(storage)
        engine.putKeyring("mine", "Just mine")
        engine.commitAll(
            (1..2_500).map {
                val stamp = engine.stamp()
                VaultOp.ItemPut(stamp.opId, stamp.ts, "item-$it", "mine", mapOf("title" to "Entry $it"))
            },
        )
        storage.ack(storage.pending().map { it.opId })
        assertEquals(emptyList(), storage.pending())
        assertEquals(2_500, storage.readState().items.size)
    }

    /** Large text that is not a file, with characters a careless cut would break. */
    @Test
    fun `a very long note survives, emoji and all`() = runBlocking {
        val dao = database().dao()
        val note = "🔑ключ".repeat(300_000)
        val engine = engine(RoomVaultStorage(dao, CountingCipher()))
        engine.passport()
        engine.putItem("passport", "mine", mapOf("note" to note))
        engine.putItem("passport", "mine", mapOf("note" to "short"))
        val passport = RoomVaultStorage(dao, CountingCipher()).readState().items.getValue("passport")
        assertEquals("short", passport.field("note"))
        assertEquals(note, passport.history.single { it.field == "note" }.value)
    }

    @Test
    fun `filling in a password sees every keyring, and no files`() = runBlocking {
        val dao = database().dao()
        val engine = engine(RoomVaultStorage(dao, CountingCipher()))
        engine.passport()
        engine.file("scan", 1_000_000)
        engine.bindKeyring("mine", "ds-mine")

        val storage = RoomVaultStorage(dao, CountingCipher())
        assertFalse(visibleItems(storage.readState()).any { it.field("url") == "gov.example" })
        val filling = storage.readForFilling()
        assertEquals(listOf("gov.example"), visibleItems(filling).map { it.field("url") })
        assertEquals("", filling.items["blob:scan"]?.field("secret:data"))
    }

    @Test
    fun `an empty vault reads as one`() = runBlocking {
        assertEquals(emptyVault(), RoomVaultStorage(database().dao()).readState())
    }

    /**
     * A save works out the new vault from a read, then stores it. Anything
     * that landed in between used to be written over, and with no backup set
     * up nothing ever put it back.
     */
    @Test
    fun `two saves made together are both kept`() = runBlocking {
        val dao = database().dao()
        val engine = engine(RoomVaultStorage(dao, CountingCipher()))
        engine.passport()
        coroutineScope {
            for (name in listOf("one", "two", "three")) {
                launch(Dispatchers.Default) { engine.putItem(name, "mine", mapOf("title" to name)) }
            }
        }
        assertEquals(
            setOf("passport", "one", "two", "three"),
            RoomVaultStorage(dao, CountingCipher()).readState().items.keys,
        )
    }
}
