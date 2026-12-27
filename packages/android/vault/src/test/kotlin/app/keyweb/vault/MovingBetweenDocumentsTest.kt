package app.keyweb.vault

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * Taking a password from one keyring to another when each has its own file.
 *
 * Parity with the web's `moving-between-documents.test.ts`, question for
 * question: both devices write the same files, so a move that is right on one
 * and wrong on the other is wrong.
 */
class MovingBetweenDocumentsTest {

    private class CrashingStorage(
        private val inner: MemoryVaultStorage = MemoryVaultStorage(),
    ) : VaultStorage by inner {
        var writes = 0
        var crashAfter: Int? = null

        override suspend fun commitAll(
            ops: List<VaultOp>,
            nextState: VaultState,
            documentId: String,
        ): VaultState {
            if (crashAfter?.let { writes >= it } == true) error("the phone died")
            writes += 1
            return inner.commitAll(ops, nextState, documentId)
        }
    }

    private class Rig(
        node: String = "test",
        val remotes: MutableMap<String, FakeRemote> = mutableMapOf(),
        isShared: (String) -> Boolean = { true },
        aloneOn: suspend (String) -> Boolean = { true },
    ) {
        val storage = CrashingStorage()
        fun remote(id: String) = remotes.getOrPut(id) { FakeRemote() }
        val sync = VaultSync(
            storage = storage,
            remote = remote(VAULT_DOCUMENT),
            remoteFor = { remote(it) },
            clock = Clock(node),
            isShared = isShared,
            aloneOn = aloneOn,
        )

        suspend fun scan(itemId: String, keyringId: String) = sync.attachFile(
            itemId = itemId,
            keyringId = keyringId,
            blobId = "blob:scan",
            name = "scan.pdf",
            type = "application/pdf",
            data = "SCAN-BYTES",
            bytes = 10,
        )

        suspend fun shown() = visibleItems(sync.state())
            .map { Triple(it.id, it.keyring.value, it.field("password")) }

        suspend fun bytes(documentId: String): String =
            storage.readState(documentId).items["blob:scan"]?.field("secret:data").orEmpty()
    }

    /** A passport with its scan, saved before either keyring had its own file. */
    private suspend fun twoKeyrings(aloneOn: suspend (String) -> Boolean = { true }): Rig {
        val rig = Rig(aloneOn = aloneOn)
        rig.sync.putKeyring("mine", "Just mine")
        rig.sync.putKeyring("house", "Household")
        rig.sync.putItem(
            "passport",
            "mine",
            mapOf("title" to "Passport", "password" to "hunter2", "note" to "renew in May"),
        )
        rig.scan("passport", "mine")
        rig.sync.bindKeyring("mine", "ds-mine")
        rig.sync.bindKeyring("house", "ds-house")
        return rig
    }

    @Test
    fun `a moved password stays on the screen, there and back`() = runTest {
        val rig = twoKeyrings()
        rig.sync.moveItem("passport", "house")
        assertEquals(listOf(Triple("passport", "house", "hunter2")), rig.shown())
        rig.sync.moveItem("passport", "mine")
        assertEquals(listOf(Triple("passport", "mine", "hunter2")), rig.shown())
    }

    @Test
    fun `another device shows the same thing`() = runTest {
        val rig = twoKeyrings()
        rig.sync.moveItem("passport", "house")
        rig.sync.sync()
        val other = Rig("other", rig.remotes)
        other.sync.sync()
        assertEquals(listOf(Triple("passport", "house", "hunter2")), other.shown())
    }

    @Test
    fun `moving a deleted password does not bring it back`() = runTest {
        val rig = twoKeyrings()
        rig.sync.deleteItem("passport")
        rig.sync.moveItem("passport", "house")
        assertEquals(emptyList(), rig.shown())
    }

    @Test
    fun `its files go with it, and leave nothing readable behind`() = runTest {
        val rig = twoKeyrings()
        rig.sync.moveItem("passport", "house")
        rig.sync.sync()
        assertEquals("SCAN-BYTES", rig.bytes("ds-house"))
        assertEquals("", rig.bytes("ds-mine"))
        assertEquals(
            "",
            rig.remote("ds-mine").snapshot().items.getValue("blob:scan").field("secret:data"),
        )
        assertEquals(
            "SCAN-BYTES",
            rig.sync.state().items.getValue("blob:scan").field("secret:data"),
        )
    }

    @Test
    fun `a file stays for another password in the old keyring that has it`() = runTest {
        val rig = twoKeyrings()
        rig.sync.putItem("visa", "mine", mapOf("title" to "Visa"))
        rig.scan("visa", "mine")
        rig.sync.moveItem("passport", "house")
        assertEquals("SCAN-BYTES", rig.bytes("ds-mine"))
        assertEquals("SCAN-BYTES", rig.bytes("ds-house"))
    }

    @Test
    fun `a file taken off a shared password goes, even if a private one has it`() = runTest {
        for (remove in listOf(true, false)) {
            val rig = twoKeyrings()
            rig.sync.putItem("visa", "house", mapOf("title" to "Visa"))
            rig.scan("visa", "house")
            if (remove) rig.sync.removeAttachment("visa", "blob:scan")
            else rig.sync.deleteItem("visa")
            assertEquals("", rig.bytes("ds-house"))
            assertEquals("SCAN-BYTES", rig.bytes("ds-mine"))
            assertEquals(
                "SCAN-BYTES",
                rig.sync.state().items.getValue("blob:scan").field("secret:data"),
            )
        }
    }

    @Test
    fun `a file on two keyrings follows each into its own document`() = runTest {
        val rig = Rig()
        rig.sync.putKeyring("mine", "Just mine")
        rig.sync.putKeyring("house", "Household")
        rig.sync.putItem("passport", "mine", mapOf("title" to "Passport"))
        rig.scan("passport", "mine")
        rig.sync.putItem("visa", "house", mapOf("title" to "Visa"))
        rig.scan("visa", "house")
        rig.sync.bindKeyring("mine", "ds-mine")
        assertEquals("SCAN-BYTES", rig.bytes("ds-mine"))
        rig.sync.bindKeyring("house", "ds-house")
        assertEquals("SCAN-BYTES", rig.bytes("ds-house"))
        assertEquals("", rig.bytes(VAULT_DOCUMENT))
    }

    @Test
    fun `choosing another keyring while editing moves rather than copies`() = runTest {
        val rig = twoKeyrings()
        rig.sync.moveItem("passport", "house")
        rig.sync.putItem("passport", "mine", mapOf("password" to "changed"))

        assertEquals(listOf(Triple("passport", "mine", "changed")), rig.shown())
        assertEquals("renew in May", rig.sync.state().items.getValue("passport").field("note"))
        val old = rig.storage.readState("ds-house").items.getValue("passport")
        assertTrue(old.isEmptied())
        assertEquals("", rig.bytes("ds-house"))
        assertEquals("SCAN-BYTES", rig.bytes("ds-mine"))
    }

    @Test
    fun `being interrupted halfway never loses the password`() = runTest {
        for (to in listOf("house", "mine")) {
            val rig = twoKeyrings()
            if (to == "mine") rig.sync.moveItem("passport", "house")
            rig.storage.writes = 0
            rig.storage.crashAfter = 1
            assertFailsWith<IllegalStateException> { rig.sync.moveItem("passport", to) }
            rig.storage.crashAfter = null
            assertEquals(listOf(Triple("passport", to, "hunter2")), rig.shown())
            assertEquals("SCAN-BYTES", rig.bytes("ds-$to"))
        }
    }

    @Test
    fun `a stranded file is moved to the password it belongs to`() = runTest {
        val rig = twoKeyrings()
        rig.sync.moveItem("passport", "house")
        // What an old move did: the password went, the file did not.
        val house = rig.storage.readState("ds-house")
        val blob = house.items.getValue("blob:scan")
        rig.storage.forgetDocument("ds-house")
        rig.storage.applyRemote(house.copy(items = house.items - "blob:scan"), "ds-house")
        rig.storage.applyRemote(
            VaultState(items = mapOf("blob:scan" to blob.copy(keyring = Reg("mine", blob.keyring.ts)))),
            "ds-mine",
        )
        assertEquals("SCAN-BYTES", rig.bytes("ds-mine"))

        assertFalse(rig.sync.repairFiles(setOf("house")))
        assertTrue(rig.sync.repairFiles())
        assertEquals("SCAN-BYTES", rig.bytes("ds-house"))
        assertEquals("", rig.bytes("ds-mine"))
        assertFalse(rig.sync.repairFiles())
    }

    private suspend fun laptopAndPhone(): Pair<Rig, Rig> {
        val laptop = Rig("laptop")
        val phone = Rig("phone", laptop.remotes)
        laptop.sync.putKeyring("mine", "Just mine")
        laptop.sync.putKeyring("house", "Household")
        laptop.sync.bindKeyring("mine", "ds-mine")
        laptop.sync.bindKeyring("house", "ds-house")
        laptop.sync.putItem("bank", "house", mapOf("password" to "secret"))
        laptop.scan("bank", "house")
        laptop.sync.sync()
        phone.sync.sync()
        return laptop to phone
    }

    /**
     * The phone still had the password when it heard it was gone, and filed it
     * as a superseded value. Its next edit to anything on that keyring
     * published it.
     */
    @Test
    fun `what was taken back stays out when the other device next saves`() = runTest {
        val (laptop, phone) = laptopAndPhone()
        laptop.sync.moveItem("bank", "mine")
        laptop.sync.sync()
        phone.sync.sync()
        phone.sync.putItem("wifi", "house", mapOf("title" to "Wifi"))
        phone.sync.sync()

        val shared = laptop.remote("ds-house").snapshot()
        assertTrue("wifi" in shared.items)
        assertFalse(shared.toString().contains("secret,"))
        assertFalse(shared.toString().contains("SCAN-BYTES"))
        assertEquals(emptyList(), shared.items.getValue("bank").history)
    }

    @Test
    fun `a file an earlier version put it back into is cleaned`() = runTest {
        val (laptop, phone) = laptopAndPhone()
        laptop.sync.moveItem("bank", "mine")
        laptop.sync.sync()
        val remote = laptop.remote("ds-house")
        fun soil() {
            val clean = remote.snapshot()
            val bank = clean.items.getValue("bank")
                .copy(history = listOf(HistoryEntry("password", "secret", "001700000000000-00000-phone")))
            remote.landForeignRevision(clean.copy(items = clean.items + ("bank" to bank)))
        }

        // Somebody who can only read it is not told their sync has failed.
        soil()
        remote.onBeforeWrite = { error("You can only look at this one.") }
        phone.sync.sync()
        assertNull(phone.sync.status().lastError)
        remote.onBeforeWrite = null

        laptop.sync.sync()
        assertFalse(remembersPurged(remote.snapshot()))
        val writes = remote.writes
        laptop.sync.sync()
        assertEquals(writes, remote.writes)
    }

    @Test
    fun `earlier passwords follow it between keyrings of your own`() = runTest {
        for (shared in listOf(false, true)) {
            val rig = Rig(isShared = { shared && it == "work" })
            rig.sync.putKeyring("mine", "Just mine")
            rig.sync.putKeyring("work", "Work")
            for (password in listOf("first", "second", "third")) {
                rig.sync.putItem("bank", "mine", mapOf("password" to password))
            }
            suspend fun earlier() =
                rig.sync.state().items.getValue("bank").pastValues().map { it.value }

            rig.sync.bindKeyring("mine", "ds-mine", keepHistory = true)
            assertEquals(listOf("second", "first"), earlier())
            rig.sync.bindKeyring("work", "ds-work")
            rig.sync.moveItem("bank", "work")
            assertEquals(if (shared) emptyList() else listOf("second", "first"), earlier())
        }
    }

    /** What the edit form does: new details, a new file and a new keyring, in one press of Save. */
    @Test
    fun `saving with files moves the password, its old file and its new one together`() = runTest {
        val rig = twoKeyrings()
        rig.sync.saveItem(
            itemId = "passport",
            keyringId = "house",
            fields = mapOf("title" to "Passport", "password" to "changed"),
            files = listOf(AttachedFile("blob:photo", "photo.jpg", "image/jpeg", "PHOTO", 5)),
        )
        val shown = visibleItems(rig.sync.state()).single()
        assertEquals("house" to "changed", shown.keyring.value to shown.field("password"))
        val house = rig.storage.readState("ds-house")
        assertEquals(
            setOf("photo.jpg", "scan.pdf"),
            house.items.getValue("passport").attachments().map { it.name }.toSet(),
        )
        assertEquals("PHOTO", house.items.getValue("blob:photo").field("secret:data"))
        assertEquals(null, rig.storage.readState("ds-mine").items["blob:photo"])
    }

    @Test
    fun `a deleted password can be brought back, without the file that went with it`() = runTest {
        val rig = twoKeyrings()
        assertEquals(listOf("passport"), deletedItems(rig.sync.deleteItem("passport")).map { it.id })
        val back = rig.sync.bringBack("passport", "mine")
        assertEquals(listOf(Triple("passport", "mine", "hunter2")), rig.shown())
        assertEquals(emptyList(), back.items.getValue("passport").attachments())
        assertEquals(emptyList(), deletedItems(back))
    }

    @Test
    fun `a deleted password can go on another keyring when its own was deleted too`() = runTest {
        val rig = twoKeyrings()
        rig.sync.deleteKeyringWithItems("mine")
        assertEquals(
            listOf("passport" to "mine"),
            rig.sync.deleted().map { it.item.id to it.keyringId },
        )
        rig.sync.bringBack("passport", "house")
        assertEquals(listOf(Triple("passport", "house", "hunter2")), rig.shown())
        assertEquals(emptyList(), rig.sync.deleted())
    }

    private suspend fun Rig.inDrive() = remotes.getValue("ds-mine").read()!!.state

    @Test
    fun `deleting a keyring reaches its file, rather than leaving every password in it`() = runTest {
        val rig = twoKeyrings()
        rig.sync.sync()
        rig.sync.deleteKeyringWithItems("mine")
        rig.sync.sync()
        assertEquals(true, rig.inDrive().items.getValue("passport").deleted.value)
        assertEquals(false, "SCAN-BYTES" in rig.inDrive().toString())
        assertEquals(0, rig.sync.status().pending)

        rig.sync.forgetItems(listOf("passport"))
        rig.sync.sync()
        assertEquals(false, "hunter2" in rig.inDrive().toString())
        assertEquals(emptyList(), rig.sync.deleted())
    }

    @Test
    fun `deleting a keyring leaves its file alone when somebody else can open it too`() = runTest {
        val rig = twoKeyrings { false }
        rig.sync.sync()
        rig.sync.deleteKeyringWithItems("mine")
        rig.sync.sync()
        assertEquals(false, rig.inDrive().items.getValue("passport").deleted.value)
        assertEquals(true, "SCAN-BYTES" in rig.inDrive().toString())
        // And nothing waits for ever to be sent.
        assertEquals(0, rig.sync.status().pending)
    }

    @Test
    fun `deleting a keyring sends nothing when it can't find out who has the file`() = runTest {
        val rig = twoKeyrings { error("offline") }
        rig.sync.sync()
        rig.sync.deleteKeyringWithItems("mine")
        rig.sync.sync()
        assertEquals(false, rig.inDrive().items.getValue("passport").deleted.value)
        assertEquals(true, rig.sync.status().pending > 0)
    }

    @Test
    fun `a deleted password can be emptied for good`() = runTest {
        val rig = twoKeyrings()
        rig.sync.deleteItem("passport")
        assertEquals(emptyList(), deletedItems(rig.sync.forgetItems(listOf("passport"))))
        for (documentId in listOf(VAULT_DOCUMENT, "ds-mine", "ds-house")) {
            assertEquals(false, "hunter2" in rig.storage.readState(documentId).items.toString())
        }
    }
}
