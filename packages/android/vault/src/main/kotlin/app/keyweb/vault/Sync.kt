package app.keyweb.vault

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed interface SyncOutcome {
    val pending: Int

    data class Published(val version: String, override val pending: Int) : SyncOutcome
    data class Unchanged(override val pending: Int) : SyncOutcome
    data class Offline(override val pending: Int, val reason: String) : SyncOutcome
    data class ConflictExhausted(override val pending: Int) : SyncOutcome
}

data class SyncStatus(
    /** Edits saved locally but not yet proven present in a published revision. */
    val pending: Int = 0,
    val lastPublishedAtMs: Long? = null,
    val lastError: String? = null,
    val syncing: Boolean = false,
    /**
     * The backup exists and this vault's key does not open it.
     *
     * A flag rather than something inferred from [lastError], because the one
     * action that helps here — overwriting the backup with this device's copy
     * — is destructive, and offering it because a string matched would be a
     * bad way to decide that.
     */
    val backupUnreadable: Boolean = false,
    /**
     * Unreadable because it is *newer*, not because it is foreign.
     *
     * Kept apart from [backupUnreadable] because the two look identical from
     * here and want opposite actions: one asks for this device to catch up,
     * the other offers to overwrite. Offering the overwrite for this one
     * would destroy the very passwords that could not be read.
     */
    val backupBehind: Boolean = false,
)

/**
 * Orchestrates local edits and encrypted backup.
 *
 * The guarantee: once [commit] returns, the edit is durable locally and will
 * reach the published revision, whatever happens next — a sync already in
 * flight, a lost connection, a competing device, or the process being killed.
 *
 * Three rules produce it, and all three matter:
 *
 *  1. An edit is written to durable storage and the outbox *before* commit
 *     returns. The UI's "Saved" state is derived from that write and never from
 *     a sync result.
 *
 *  2. A sync re-applies every pending operation on top of the merged remote
 *     immediately before publishing. So an edit made *during* a sync is not
 *     merely preserved, it is actively folded into the next publish.
 *
 *  3. An operation leaves the outbox only after a revision containing it was
 *     accepted by the remote. A crash between publish and acknowledgement
 *     replays it, which is harmless because the merge is idempotent.
 */
/**
 * Everything on this device, composed from however many documents it is in.
 *
 * Outside the engine because filling in a password has no engine: it opens the
 * storage, looks, and closes. It read the vault document alone, which was the
 * whole vault until every keyring was given a document of its own, and after
 * that was a list of empty records. Autofill offered nothing to anybody.
 */
suspend fun wholeVault(storage: VaultStorage): VaultState {
    val vault = storage.readState()
    val datasets = readDatasets(storage, vault)
    return if (datasets.isEmpty()) vault else composeVault(vault, datasets)
}

/** Every bound document this device actually holds. */
private suspend fun readDatasets(
    storage: VaultStorage,
    vault: VaultState,
): Map<String, VaultState> {
    val wanted = boundDatasets(vault).map { it.datasetId }.toSet()
    if (wanted.isEmpty()) return emptyMap()

    val held = storage.knownDocuments().toSet()
    // A keyring bound on another device arrives before its document does.
    // Skipping it shows the keyring empty rather than failing the read.
    return wanted.filter { it in held }.associateWith { storage.readState(it) }
}

private const val FIRST_KEYRING = "personal"
private val FIRST_KEYRING_TS = encodeHlc(HlcParts(1, 0, "first"))

/** An operation, and the document it has to be written to. */
private data class Targeted(val documentId: String, val op: VaultOp)

/** Every document as it was read, and what they add up to. */
private class View(var vault: VaultState, val datasets: MutableMap<String, VaultState>) {
    val composed: VaultState = compose()

    fun compose(): VaultState = if (datasets.isEmpty()) vault else composeVault(vault, datasets)

    fun document(documentId: String): VaultState =
        if (documentId == VAULT_DOCUMENT) vault else datasets[documentId] ?: emptyVault()
}

/** What to add, and what to take away once that is safely written. */
private class Changes(
    val copies: MutableList<Targeted> = mutableListOf(),
    val removals: MutableList<Targeted> = mutableListOf(),
)

/** A password with a file attached, and where that password lives. */
private data class FileReference(val itemId: String, val keyringId: String, val documentId: String)

/** A password to put on a keyring, and the save that prompted it, if one did. */
private class Move(val itemId: String, val keyringId: String, val save: VaultOp.ItemPut? = null)

/** True when this record still has a file's bytes, not just its name. */
private fun ItemRecord?.holdsFile(): Boolean =
    this != null && !deleted.value && !field("secret:data").isNullOrEmpty()

/** A deleted password, and enough about it to say what it was. */
data class DeletedItem(
    val item: ItemRecord,
    /** The keyring it was on, which may have been deleted too. */
    val keyringId: String,
    /** The document that still has what was in it. */
    val documentId: String,
    val deletedAt: Hlc,
)

private class DeletedView(val view: View, val left: Set<String>, val found: List<DeletedItem>)

class VaultSync(
    private val storage: VaultStorage,
    private val remote: RemoteVaultStore,
    private val clock: Clock,
    /**
     * The remote for a keyring that lives in its own document.
     *
     * Returning null means that document has nowhere to publish yet — the
     * normal state for a keyring bound locally whose Drive file has not been
     * made. Its edits stay queued in its own outbox and go up when a remote
     * appears, exactly as an offline vault's do.
     */
    private val remoteFor: (String) -> RemoteVaultStore? = { documentId ->
        if (documentId == VAULT_DOCUMENT) remote else null
    },
    private val maxConflictRetries: Int = 5,
    /**
     * Can anybody else read this keyring?
     *
     * Decides whether a password's earlier values go with it when it moves.
     * They should follow it between keyrings of your own, and should not be
     * handed to people who were never shown them. Assumed shared when not
     * said: losing an old password is a pity, and showing one cannot be taken
     * back.
     */
    private val isShared: (String) -> Boolean = { true },
    /**
     * Is this person the only one who can open this document?
     *
     * Asked before a deleted keyring's deletions are sent to its file. If
     * somebody else uses it, sending them would delete the passwords for that
     * person too. Has to come from the file itself, not from what this phone
     * remembers, and nothing is sent when it isn't answered.
     */
    private val aloneOn: suspend (String) -> Boolean = { false },
    private val newId: () -> String = { java.util.UUID.randomUUID().toString() },
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val syncMutex = Mutex()

    /** Documents of deleted keyrings, and whether only this person has them. */
    private val alone = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    @Volatile
    private var statusValue = SyncStatus()

    fun status(): SyncStatus = statusValue

    /**
     * True only when every saved edit is in a published revision. The vault UI
     * must never claim "backed up" on anything weaker than this.
     */
    suspend fun isFullyBackedUp(): Boolean {
        val pending = storage.pending()
        statusValue = statusValue.copy(pending = pending.size)
        return pending.isEmpty() && statusValue.lastPublishedAtMs != null
    }

    /**
     * The vault as a person sees it: its own items plus every dataset's.
     *
     * Composed on every read rather than cached, because a cache here is one
     * more thing that can disagree with storage, and the merge is cheap beside
     * the decryption that already happened to get the documents.
     */
    suspend fun state(): VaultState = wholeVault(storage)

    /**
     * One document's own state, without the rest of the vault composed in.
     *
     * For a caller that has to publish a document as its own thing — sharing a
     * keyring is the one — where composing would hand over every other keyring
     * as well.
     */
    suspend fun documentState(documentId: String): VaultState = storage.readState(documentId)

    /**
     * Save one edit. Returns only once the edit is durable, so a caller may show
     * "Saved" the moment it returns — and must not show it before.
     */
    suspend fun commit(op: VaultOp): VaultState = commitAll(listOf(op))

    /**
     * Save several edits as one durable write.
     *
     * Not a convenience wrapper around [commit]. Committing N edits separately
     * costs N reads and N writes of the *whole* vault — and since each write
     * re-encrypts everything and [VaultStorage.pending] re-reads the growing
     * outbox, the cost of deleting a keyring grew with the square of its size.
     * Deleting 200 passwords meant 201 whole-vault encryptions and sixty
     * thousand operation decryptions, which is why it appeared to hang.
     *
     * The ops are folded in memory and persisted once, in one transaction, so
     * the vault is never left holding half a bulk change.
     */
    suspend fun commitAll(ops: List<VaultOp>): VaultState {
        if (ops.isEmpty()) return state()
        val view = view()

        // Routed against the composed view: deciding where an edit goes needs
        // to know which keyring an item is on, and for an item in a shared
        // keyring that fact lives in the dataset rather than the vault.
        val moving = savesThatMove(view, ops)
        val replaced = moving.mapTo(mutableSetOf()) { it.opId }
        val changes = relocate(view, moving.map { Move(it.itemId, it.keyringId, it) })
        val staying = ops.filterNot { it.opId in replaced }
            .map { Targeted(documentFor(it, view), it) }
        return commitView(view, staying + changes.copies, changes.removals)
    }

    /**
     * Every document, read once, and the vault they add up to.
     *
     * Once, because each read decrypts a whole document. A write composes its
     * answer from what it produced rather than reading it back.
     */
    private suspend fun view(): View {
        val vault = storage.readState()
        return View(vault, readDatasets(storage, vault).toMutableMap())
    }

    /**
     * Write additions, then removals.
     *
     * That order is the only thing standing between a crash and a lost
     * password. Something that moves between documents is a copy in the one it
     * arrives at and a tombstone in the one it left. Stopping after the copy
     * leaves it in both, and the later copy is the one shown. Stopping after a
     * tombstone would have destroyed the only copy there was.
     *
     * Within each half the vault still goes last, so a binding never points at
     * a document that has not been written.
     */
    private suspend fun commitView(
        view: View,
        additions: List<Targeted>,
        removals: List<Targeted>,
    ): VaultState {
        write(view, additions)
        write(view, removals)
        storage.writeClock(clock.snapshot())
        refreshPending()
        return view.compose()
    }

    /** One write per document, however many operations it is getting. */
    private suspend fun write(view: View, targeted: List<Targeted>) {
        val byDocument = targeted.groupBy({ it.documentId }, { it.op })
        for (documentId in byDocument.keys.sortedDescending()) {
            val group = byDocument.getValue(documentId)
            val isVault = documentId == VAULT_DOCUMENT
            // A keyring adopted under a fresh id is stored in the shared
            // document under the id that document already uses.
            val writing = if (isVault) group else group.map { forDataset(it, view.vault) }
            val after = applyOps(view.document(documentId), writing)

            // What was stored, which has in it anything else that landed meanwhile.
            val stored = if (writing.size == 1 && isVault) {
                storage.commit(writing.first(), after)
            } else {
                storage.commitAll(writing, after, documentId)
            }

            if (isVault) view.vault = stored else view.datasets[documentId] = stored
        }
    }

    /**
     * A fresh operation id and causal timestamp from this engine's clock.
     *
     * For callers that build their own operations — the KeePass import is the
     * one — so they can hand a whole batch to [commitAll]. The stamp has to
     * come from here rather than from the caller: the clock is what orders an
     * import against edits made in between, and a clock of the caller's own
     * would not be the one the engine persists.
     */
    fun stamp(): Stamp = Stamp(newId(), clock.now())

    /**
     * Stamp and delete several items in one write, with their files.
     *
     * A file left behind when its password is deleted is worse than a visible
     * one: it is somebody's scanned passport, still in the vault and still in
     * the backup, with nothing on any screen to remind them it is there.
     */
    suspend fun deleteItems(itemIds: List<String>): VaultState {
        val view = view()
        val changes = deletion(view, itemIds)
        return commitView(view, changes.copies, changes.removals)
    }

    /**
     * Deleting these items, and emptying whatever files only they were holding.
     *
     * Shared by deleting one password, several, and a whole keyring, because
     * the rule has to be the same in all three.
     *
     * A file is purged rather than tombstoned, for the reason
     * [VaultOp.ItemPurge] exists — in a password manager, deleted has to mean
     * the bytes go. The passwords themselves are only tombstoned, because
     * their superseded values are the undo window and a password is small.
     */
    private fun deletion(view: View, itemIds: List<String>): Changes {
        val removals = mutableListOf<Targeted>()
        val orphans = linkedMapOf<String, MutableSet<String>>()
        for (itemId in itemIds) {
            val item = view.composed.items[itemId]
            val home = homeOf(view, itemId)
            if (item != null) {
                val held = orphans.getOrPut(home) { linkedSetOf() }
                for (file in item.attachments()) held += file.blobId
                if (item.isBlob()) held += itemId
            }
            if (item?.isBlob() == true) continue
            removals += Targeted(home, VaultOp.ItemDelete(newId(), clock.now(), itemId))
        }
        val released = releaseFiles(view, orphans, itemIds.toSet())
        released.removals.addAll(0, removals)
        return released
    }

    /**
     * The document whose copy of an item is the one on screen.
     *
     * Usually its keyring's. The exception is something deleted before its
     * keyring was given a document: that was never carried across, so the
     * vault still has it and the vault is where it has to be changed.
     */
    private fun homeOf(view: View, itemId: String): String {
        val documentId = datasetForItem(view.composed, view.composed.items[itemId]?.keyring?.value)
            ?: return VAULT_DOCUMENT
        val dataset = view.datasets[documentId] ?: return documentId
        return if (dataset.items[itemId] == null && view.vault.items[itemId] != null) {
            VAULT_DOCUMENT
        } else {
            documentId
        }
    }

    /** Who refers to each file: the password, its keyring, and its document. */
    private fun fileReferences(view: View): Map<String, List<FileReference>> {
        val references = linkedMapOf<String, MutableList<FileReference>>()
        for (item in liveItems(view.composed)) {
            val files = item.attachments()
            if (files.isEmpty()) continue
            val reference = FileReference(item.id, item.keyring.value, homeOf(view, item.id))
            for (file in files) references.getOrPut(file.blobId) { mutableListOf() } += reference
        }
        return references
    }

    /**
     * Empty the files these passwords were holding, document by document.
     *
     * The question is asked of each document separately. A file is stored once
     * per document that needs it, and "somebody still has this attached" is
     * only a reason to keep the copy *they* read. Asking it of the whole vault
     * kept a scan in a shared keyring after it had been taken off there,
     * because a private password happened to have the same one.
     *
     * Earlier versions could leave a password's file in a document it had
     * moved out of. If the bytes about to go are the only ones such a password
     * has, it is given its own copy first.
     */
    private fun releaseFiles(
        view: View,
        orphans: Map<String, Set<String>>,
        leaving: Set<String>,
    ): Changes {
        val changes = Changes()
        if (orphans.isEmpty()) return changes
        val references = fileReferences(view)
        for ((documentId, blobIds) in orphans) {
            for (blobId in blobIds) {
                val others = references[blobId].orEmpty().filterNot { it.itemId in leaving }
                if (others.any { it.documentId == documentId }) continue
                val held = view.document(documentId).items[blobId] ?: continue
                // Stamped before any copy, so that a version of Keyweb which
                // merges the two still ends up with the bytes.
                changes.removals += Targeted(documentId, purge(blobId))
                if (!held.holdsFile()) continue
                for (other in others) {
                    if (view.document(other.documentId).items[blobId].holdsFile()) continue
                    changes.copies += Targeted(other.documentId, copyOf(held, other.keyringId))
                }
            }
        }
        return changes
    }

    /**
     * Put files back beside the passwords they belong to.
     *
     * Moving a password used to leave its files in the keyring it came from,
     * still readable by everybody on that keyring and unreadable by the people
     * it had moved to. Those files are still where they were left, so this
     * finds them. Cheap when there is nothing to do, which is every time but
     * the first, and it says whether it changed anything.
     *
     * Nothing is touched while a document this vault expects has not arrived:
     * a file that looks unwanted may be what a password in there is using.
     */
    suspend fun repairFiles(readOnlyKeyrings: Set<String> = emptySet()): Boolean {
        val view = view()
        val bound = boundDatasets(view.vault)
        if (bound.any { it.datasetId !in view.datasets }) return false
        val fixed = bound.filter { it.keyringId in readOnlyKeyrings }.map { it.datasetId }.toSet()

        val changes = Changes()
        for ((blobId, references) in fileReferences(view)) {
            val wanted = references.associate { it.documentId to it.keyringId }
            val holding = (listOf(VAULT_DOCUMENT) + view.datasets.keys)
                .filter { view.document(it).items[blobId].holdsFile() }
            val source = holding.firstOrNull() ?: continue
            val missing = wanted.filterKeys { it !in holding }
            // If one of them cannot be given its copy, the stray one is all it has.
            if (missing.keys.any { it in fixed }) continue
            for (documentId in holding) {
                if (documentId in wanted || documentId in fixed) continue
                changes.removals += Targeted(documentId, purge(blobId))
            }
            val held = view.document(source).items.getValue(blobId)
            for ((documentId, keyringId) in missing) {
                changes.copies += Targeted(documentId, copyOf(held, keyringId))
            }
        }
        if (changes.copies.isEmpty() && changes.removals.isEmpty()) return false
        commitView(view, changes.copies, changes.removals)
        return true
    }

    /**
     * Attach a file to a password.
     *
     * The bytes become an item of their own on the same keyring, so they are
     * encrypted, merged, shared and deleted by the machinery that already
     * exists — and the password gains one field pointing at them.
     *
     * [blobId] is content-derived and supplied by the caller, because hashing
     * is the one platform-specific part and this module deliberately touches
     * no crypto. Content-addressing is what makes the same file attached to
     * two passwords cost one copy, and what makes two devices attaching the
     * same file converge instead of duplicating it.
     */
    suspend fun attachFile(
        itemId: String,
        keyringId: String,
        blobId: String,
        name: String,
        type: String,
        data: String,
        bytes: Int,
    ): VaultState = saveItem(
        itemId,
        keyringId,
        emptyMap(),
        listOf(AttachedFile(blobId, name, type, data, bytes)),
    )

    /**
     * One password and the files being added to it, in one write.
     *
     * Together, so a crash cannot leave a password naming a file that was
     * never stored, or a file nothing names. The pointers go in the password's
     * own operation rather than a second one, because a save can also move the
     * password to another keyring and only one operation should decide where.
     *
     * [first] is anything that has to be written ahead of it, such as the
     * keyring it is going on.
     */
    suspend fun saveItem(
        itemId: String,
        keyringId: String,
        fields: Map<ItemField, String>,
        files: List<AttachedFile> = emptyList(),
        first: List<VaultOp> = emptyList(),
    ): VaultState = commitAll(
        first + files.map { file ->
            VaultOp.ItemPut(
                opId = newId(),
                ts = clock.now(),
                itemId = file.blobId,
                keyringId = keyringId,
                fields = mapOf(
                    "kind" to BLOB_KIND,
                    "name" to file.name,
                    "type" to file.type,
                    "size" to file.bytes.toString(),
                    // Prefixed so it is masked, never rendered, never logged.
                    "secret:data" to file.data,
                ),
            )
        } + VaultOp.ItemPut(
            opId = newId(),
            ts = clock.now(),
            itemId = itemId,
            keyringId = keyringId,
            fields = fields + files.associate { attachmentField(it.blobId) to it.name },
        ),
    )

    /**
     * Take a file off a password, and out of the vault if nothing else wants it.
     *
     * Purged rather than tombstoned, so the bytes actually go. Kept when
     * another password still references the same content, which
     * content-addressing makes possible to know.
     */
    suspend fun removeAttachment(itemId: String, blobId: String): VaultState {
        val view = view()
        val home = homeOf(view, itemId)
        val changes = releaseFiles(view, mapOf(home to setOf(blobId)), setOf(itemId))
        changes.removals.add(
            0,
            Targeted(
                home,
                VaultOp.ItemPut(
                    opId = newId(),
                    ts = clock.now(),
                    itemId = itemId,
                    keyringId = view.composed.items[itemId]?.keyring?.value.orEmpty(),
                    // Emptied rather than removed: a CRDT has no way to say
                    // "this field is gone" except by writing a later value,
                    // and empty is what the readers already treat as none.
                    fields = mapOf(attachmentField(blobId) to ""),
                ),
            ),
        )
        return commitView(view, changes.copies, changes.removals)
    }

    /**
     * Stamp and move several items in one write.
     *
     * A move within one document is just a change of keyring. A move that
     * leaves one document for another cannot be, for the reason [relocation]
     * explains: the item would stay behind in the document it left. That
     * matters most in the direction people care about — dragging a password
     * *out* of a shared keyring has to actually take it away from the people
     * it was shared with, not merely stop showing it here.
     */
    suspend fun moveItems(itemIds: List<String>, keyringId: String): VaultState {
        val view = view()
        val changes = relocate(view, itemIds.map { Move(it, keyringId) })
        return commitView(view, changes.copies, changes.removals)
    }

    /**
     * Everything it takes to put these passwords on these keyrings.
     *
     * Their files are found here rather than asked for. No screen lists a file
     * beside the passwords, so nobody ever selected one, and every move left
     * them behind.
     */
    private fun relocate(view: View, moves: List<Move>): Changes {
        class Step(
            val move: Move,
            val item: ItemRecord,
            val source: String,
            val destination: String,
            val files: List<String>,
        )
        if (moves.isEmpty()) return Changes()

        val orphans = linkedMapOf<String, MutableSet<String>>()
        val steps = moves.mapNotNull { move ->
            // Moving something deleted would bring it back, since the copy is a save.
            val item = view.composed.items[move.itemId]?.takeUnless { it.deleted.value }
                ?: return@mapNotNull null
            val source = homeOf(view, item.id)
            val destination = datasetForItem(view.composed, move.keyringId) ?: VAULT_DOCUMENT
            val files = if (item.isBlob()) listOf(item.id) else item.attachments().map { it.blobId }
            if (source != destination) orphans.getOrPut(source) { linkedSetOf() } += files
            Step(move, item, source, destination, files)
        }

        // Before any copy is stamped. The purge has to be the earlier of the
        // two for a device still running a version that merges them field by
        // field.
        val changes = releaseFiles(view, orphans, moves.map { it.itemId }.toSet())
        val arriving = mutableSetOf<Pair<String, String>>()

        for (step in steps) {
            val item = step.item
            val keyringId = step.move.keyringId
            val within = step.source == step.destination
            if (within) {
                changes.copies += Targeted(
                    step.destination,
                    VaultOp.ItemMove(newId(), clock.now(), item.id, keyringId),
                )
            } else if (!item.isBlob()) {
                // Stamped first and written second. See [relocation] for the
                // stamp, and [commitView] for the write.
                changes.removals += Targeted(step.source, purge(item.id))
                if (!isShared(keyringId)) {
                    earlierValues(item, keyringId).mapTo(changes.copies) {
                        Targeted(step.destination, it)
                    }
                }
                val copy = copyOf(item, keyringId)
                val save = step.move.save
                changes.copies += Targeted(
                    step.destination,
                    if (save == null) copy
                    else copy.copy(opId = save.opId, fields = copy.fields + save.fields),
                )
            }

            for (blobId in step.files) {
                val key = step.destination to blobId
                if (key in arriving) continue
                val there = view.document(step.destination).items[blobId]
                if (there.holdsFile() && !within) continue
                val held = view.document(step.source).items[blobId]?.takeIf { it.holdsFile() }
                    ?: view.composed.items[blobId]?.takeIf { it.holdsFile() }
                if (held == null || (within && item.isBlob())) continue
                arriving += key
                changes.copies += Targeted(
                    step.destination,
                    if (within && there != null) {
                        VaultOp.ItemMove(newId(), clock.now(), blobId, keyringId)
                    } else {
                        copyOf(held, keyringId)
                    },
                )
            }
        }
        return changes
    }

    /**
     * Saves that name a different keyring from the one the password is on.
     *
     * The edit form has a keyring picker, so this is a move somebody made
     * while changing something else. Written as an ordinary save it lands in
     * the new document and says nothing to the old one, which goes on holding
     * the password for whoever could read it there.
     */
    private fun savesThatMove(view: View, ops: List<VaultOp>): List<VaultOp.ItemPut> =
        ops.filterIsInstance<VaultOp.ItemPut>()
            .filter { op ->
                val item = view.composed.items[op.itemId]
                // A file is stored wherever it is wanted, so saving one is
                // never a move.
                item != null && !item.deleted.value && !item.isBlob() &&
                    (datasetForItem(view.composed, op.keyringId) ?: VAULT_DOCUMENT) !=
                    homeOf(view, op.itemId)
            }
            .groupBy { it.itemId }
            .map { (_, saves) -> saves.maxBy { it.ts } }

    /**
     * Delete a keyring and the passwords in it, as one write.
     *
     * The items come first in the op order, so a reader replaying the outbox
     * sees them deleted in their own right rather than merely orphaned by a
     * keyring that vanished.
     */
    suspend fun deleteKeyringWithItems(keyringId: String): VaultState {
        // Composed, and files included: a keyring's attachments are items on
        // it, and leaving them would keep somebody's scanned passport in the
        // vault after they deleted the folder they put it in.
        val view = view()
        val doomed = liveItems(view.composed).filter { it.keyring.value == keyringId }
        val changes = deletion(view, doomed.map { it.id })
        val deleteKeyring = VaultOp.KeyringDelete(newId(), clock.now(), keyringId)
        return commitView(
            view,
            changes.copies,
            changes.removals + Targeted(VAULT_DOCUMENT, deleteKeyring),
        )
    }

    /**
     * The two operations that carry one password from one document to another.
     *
     * A CRDT cannot forget. Merging never removes anything, so an item simply
     * left out of a document's next state comes straight back the moment that
     * document is joined with a revision that still has it — which is what
     * made the first attempt at this silently republish every password it had
     * just moved out. The only way to say "not here any more" is to say it in
     * the language the merge understands: a tombstone.
     *
     * So a relocation is a purge in the document it leaves and a full copy in
     * the document it arrives in, and the copy is stamped **after** the purge.
     * That ordering is what makes the pair survive being merged in either
     * order on any device: wherever the two meet, the live copy is the later
     * write and wins.
     *
     * The copy does not include the history, because a keyring somebody else
     * can read would be handing them superseded passwords they were never
     * shown. [earlierValues] carries it separately when that is not so.
     */
    private fun relocation(
        item: ItemRecord,
        keyringId: String,
    ): Pair<VaultOp.ItemPurge, VaultOp.ItemPut> {
        val purge = purge(item.id)
        return purge to copyOf(item, keyringId)
    }

    private fun purge(itemId: String) = VaultOp.ItemPurge(newId(), clock.now(), itemId)

    private fun copyOf(item: ItemRecord, keyringId: String) = VaultOp.ItemPut(
        opId = newId(),
        ts = clock.now(),
        itemId = item.id,
        keyringId = keyringId,
        fields = item.fields.mapValues { (_, value) -> value.value },
    )

    /**
     * A password's superseded values, as the saves they originally were.
     *
     * No operation says "here is some history", and none is needed: replaying
     * an old save before the current one leaves exactly the record that
     * editing it here all along would have. The KeePass import does the same.
     */
    private fun earlierValues(item: ItemRecord, keyringId: String): List<VaultOp> =
        item.history.filter { it.value.isNotEmpty() }.sortedBy { it.ts }.map { entry ->
            VaultOp.ItemPut(newId(), entry.ts, item.id, keyringId, mapOf(entry.field to entry.value))
        }

    /**
     * Everything live on a keyring, files included.
     *
     * [visibleItems] would be wrong here: it hides the files attached to
     * passwords, and moving a keyring without them would leave them behind in
     * the document it came from — orphaned, and still readable by whoever
     * holds that document.
     */
    private fun itemsOn(composed: VaultState, keyringId: String): List<ItemRecord> {
        val there = liveItems(composed).filter { it.keyring.value == keyringId }
        // A file attached on two keyrings is one record that names only one of
        // them, so the other has to ask for it.
        val ids = there.mapTo(mutableSetOf()) { it.id }
        val files = there.flatMap { it.attachments() }
            .filter { ids.add(it.blobId) }
            .mapNotNull { file -> composed.items[file.blobId]?.takeIf { it.holdsFile() } }
        return there + files
    }

    /**
     * Move a keyring's passwords into their own document, so it can be shared.
     *
     * Two writes, and the dataset is written first. In between, the passwords
     * exist in both documents — harmless, because the purge that removes them
     * from the vault is the *second* write, and until it lands the vault still
     * holds the originals. The other order would delete them from the vault
     * before anything else held them.
     *
     * Nothing here encrypts, uploads, or talks to anyone. Binding is the local
     * rearrangement only; a bound keyring with no remote yet simply queues,
     * and sharing it with a person is a separate step.
     */
    suspend fun bindKeyring(
        keyringId: String,
        datasetId: String,
        sourceKeyringId: String? = null,
        /**
         * Bring earlier values too, for a document only its owner can read.
         *
         * Every keyring is given a document of its own, so without this the
         * first backup threw away every previous password in the vault,
         * including the ones an import had just carried over from KeePass.
         */
        keepHistory: Boolean = false,
    ): VaultState {
        require(datasetId.isNotEmpty()) { "A shared keyring needs a document to live in." }
        val vault = storage.readState()
        val datasets = readDatasets(storage, vault).toMutableMap()
        val composed = if (datasets.isEmpty()) vault else composeVault(vault, datasets)

        val keyring = composed.keyrings[keyringId] ?: error("That keyring doesn't exist.")
        val already = datasetOf(keyring)
        if (already == datasetId) return composed
        check(already == null) { "That keyring already lives in its own document." }

        val alias = sourceKeyringId?.takeIf { it.isNotEmpty() && it != keyringId }
        val moving = itemsOn(composed, keyringId)
        val relocations = moving.map { relocation(it, alias ?: keyringId) }
        // A file another keyring in the vault still has attached stays there too.
        val leaving = moving.mapTo(mutableSetOf()) { it.id }
        val stillWanted = liveItems(vault).filterNot { it.id in leaving }
            .flatMap { it.attachments() }
            .mapTo(mutableSetOf()) { it.blobId }

        // Read rather than taken from the composed map, which only holds
        // documents that are *already* bound. This one is not, and a document
        // just pulled down — a keyring somebody else shared — would otherwise
        // be overwritten with an empty one.
        val base = storage.readState(datasetId)

        // The name is written into the dataset only when the dataset does not
        // already agree with it. An alias skips this: the shared document
        // already has its keyring, and a reader must not rename it.
        val datasetOps = buildList {
            val named = base.keyrings[alias ?: keyringId]
            if (alias == null && named?.name?.value != keyring.name.value) {
                add(VaultOp.KeyringPut(newId(), clock.now(), keyringId, keyring.name.value))
            }
            if (keepHistory) {
                for (item in moving) {
                    if (!item.isBlob()) addAll(earlierValues(item, alias ?: keyringId))
                }
            }
            for ((_, copy) in relocations) add(copy)
        }
        val dataset = if (datasetOps.isEmpty()) {
            base
        } else {
            storage.commitAll(datasetOps, applyOps(base, datasetOps), datasetId)
        }

        val vaultOps = buildList {
            for ((purge, _) in relocations) if (purge.itemId !in stillWanted) add(purge)
            add(VaultOp.KeyringBind(newId(), clock.now(), keyringId, datasetId, alias))
        }
        val remaining = storage.commitAll(vaultOps, applyOps(vault, vaultOps), VAULT_DOCUMENT)

        datasets[datasetId] = dataset
        storage.writeClock(clock.snapshot())
        refreshPending()
        return composeVault(remaining, datasets)
    }

    /**
     * Leave only what is on the list in documents somebody new is about to read.
     *
     * Every keyring has a document of its own, and it keeps what each password
     * used to be and the ones that were deleted, so that a mistake can be
     * undone. Sharing the keyring handed all of that over as well: a password
     * changed *because* somebody knew it came with the one it replaced.
     *
     * Gone for whoever is on the keyring already too, since it is one document
     * and there is no keeping something in it from only some of its readers.
     */
    suspend fun forgetEarlier(datasetIds: List<String>) {
        for (datasetId in datasetIds) {
            val document = storage.readState(datasetId)
            val ops = document.items.values.filterNot { it.isEmptied() }.mapNotNull { item ->
                if (item.deleted.value) return@mapNotNull purge(item.id)
                val upTo = item.history.map { it.field }.distinct()
                    .mapNotNull { field -> item.fields[field]?.let { field to it.ts } }
                    .toMap()
                if (upTo.isEmpty()) null else VaultOp.ItemForget(newId(), clock.now(), item.id, upTo)
            }
            if (ops.isNotEmpty()) storage.commitAll(ops, applyOps(document, ops), datasetId)
        }
        storage.writeClock(clock.snapshot())
        refreshPending()
    }

    /**
     * Take a document's remote state in, for one that has just become readable.
     *
     * A keyring somebody shared exists in Drive before it exists here. This is
     * how its contents arrive before there is any binding pointing at them — a
     * join, in other words, not an assignment, so a document already holding
     * something keeps it.
     */
    suspend fun adoptDocument(documentId: String, state: VaultState): VaultState =
        storage.applyRemote(state, documentId)

    /**
     * Bring a keyring's passwords home and stop treating it as shared.
     *
     * For the owner un-sharing something of their own. Deliberately *not*
     * symmetric with binding: the vault takes copies, and the shared document
     * is left exactly as it is rather than purged. Purging it would empty the
     * file out from under anyone still holding a grant, and un-sharing is
     * meant to stop new reading, not to reach into what somebody already has.
     *
     * Because the document keeps its contents, re-sharing this keyring must
     * mint a fresh dataset id. Re-binding to the old one would resurrect
     * whatever it still holds — including passwords deleted in the meantime.
     */
    suspend fun unbindKeyring(keyringId: String): VaultState {
        val vault = storage.readState()
        val datasets = readDatasets(storage, vault).toMutableMap()
        val composed = if (datasets.isEmpty()) vault else composeVault(vault, datasets)

        val datasetId = datasetOf(composed.keyrings[keyringId]) ?: return composed

        val ops = buildList {
            for (item in itemsOn(composed, keyringId)) add(copyOf(item, keyringId))
            add(
                VaultOp.KeyringPut(
                    newId(),
                    clock.now(),
                    keyringId,
                    composed.keyrings[keyringId]?.name?.value.orEmpty(),
                ),
            )
            add(VaultOp.KeyringBind(newId(), clock.now(), keyringId, ""))
        }

        val returned = storage.commitAll(ops, applyOps(vault, ops), VAULT_DOCUMENT)

        datasets.remove(datasetId)
        storage.writeClock(clock.snapshot())
        refreshPending()
        return if (datasets.isEmpty()) returned else composeVault(returned, datasets)
    }

    /**
     * Stop carrying a keyring somebody else shared.
     *
     * Deliberately not [deleteKeyringWithItems]. The passwords belong to the
     * person who shared them, and deleting them here would delete them for
     * everybody — the tombstones would publish straight back into the shared
     * document. So the keyring is tombstoned in *this* vault only, which the
     * routing rules guarantee stays local, and the binding is cleared so the
     * document stops syncing.
     *
     * What it cannot do is take back what was already read. Leaving is the app
     * forgetting a keyring, not the passwords becoming unseen.
     */
    suspend fun leaveKeyring(keyringId: String): VaultState {
        val vault = storage.readState()
        val datasetId = datasetOf(vault.keyrings[keyringId])
        val ops = listOf(
            VaultOp.KeyringBind(newId(), clock.now(), keyringId, ""),
            VaultOp.KeyringDelete(newId(), clock.now(), keyringId),
        )
        storage.commitAll(ops, applyOps(vault, ops), VAULT_DOCUMENT)

        // The local copy goes too. Leaving it would mean "remove it from my
        // vault" left every password in it sitting on the device — listed
        // nowhere, which is worse than visible, because nothing would ever
        // prompt anyone to remove it. Second, and after the vault write: a
        // crash in between leaves a document nothing points at, which the next
        // leave clears, rather than a binding pointing at a document that has
        // gone.
        if (datasetId != null) storage.forgetDocument(datasetId)

        storage.writeClock(clock.snapshot())
        refreshPending()
        return state()
    }

    // ---- Edit helpers: build a stamped operation and commit it. ----

    suspend fun putItem(
        itemId: String? = null,
        keyringId: String,
        fields: Map<ItemField, String>,
    ): VaultState = commit(
        VaultOp.ItemPut(
            opId = newId(),
            ts = clock.now(),
            itemId = itemId ?: newId(),
            keyringId = keyringId,
            fields = fields,
        ),
    )

    /** One password, and any file that was only attached to it. */
    suspend fun deleteItem(itemId: String): VaultState = deleteItems(listOf(itemId))

    suspend fun restoreItem(itemId: String): VaultState =
        commit(VaultOp.ItemRestore(newId(), clock.now(), itemId))

    /**
     * Deleted passwords that can still be brought back, latest first.
     *
     * Including those that went with their keyring. Their document is no
     * longer part of the vault, so they are in nothing [state] returns.
     */
    suspend fun deleted(): List<DeletedItem> = deletedView().found

    private suspend fun deletedView(): DeletedView {
        val view = view()
        val left = heldDeletedDatasets(view.vault)
        for ((_, datasetId) in left) view.datasets[datasetId] = storage.readState(datasetId)
        val found = linkedMapOf<String, DeletedItem>()
        for (item in deletedItems(view.composed)) {
            found[item.id] =
                DeletedItem(item, item.keyring.value, homeOf(view, item.id), item.deleted.ts)
        }
        for ((keyringId, datasetId) in left) {
            for (item in view.document(datasetId).items.values) {
                if (item.isBlob() || item.isEmptied()) continue
                if (view.composed.items[item.id]?.deleted?.value == false) continue
                // On a phone that only heard about the keyring, they went when it did.
                val at = if (item.deleted.value) {
                    item.deleted.ts
                } else {
                    view.vault.keyrings.getValue(keyringId).deleted.ts
                }
                if ((found[item.id]?.deletedAt ?: "") >= at) continue
                found[item.id] = DeletedItem(item, keyringId, datasetId, at)
            }
        }
        return DeletedView(
            view,
            left.map { it.datasetId }.toSet(),
            found.values.sortedByDescending { it.deletedAt },
        )
    }

    /**
     * Bring a deleted password back, onto this keyring.
     *
     * Its files usually don't come with it: deleting takes the bytes. The
     * names of those are taken off too, or each would sit there for good
     * saying it was still arriving from another device.
     */
    suspend fun bringBack(itemId: String, keyringId: String): VaultState {
        val deleted = deletedView()
        val view = deleted.view
        val entry = deleted.found.firstOrNull { it.item.id == itemId } ?: return view.composed
        val item = entry.item
        val source = entry.documentId
        val destination = datasetForItem(view.composed, keyringId) ?: VAULT_DOCUMENT
        val moving = source != destination
        val changes = Changes()

        if (moving) {
            changes.removals += Targeted(source, purge(itemId))
            if (source in deleted.left) changes.removals += purgeFiles(view, source, setOf(itemId))
        }
        val missing = mutableMapOf<ItemField, String>()
        for (file in item.attachments()) {
            val there = view.document(destination).items[file.blobId]
            val records =
                listOf(there, view.composed.items[file.blobId], view.document(source).items[file.blobId])
            val held = records.firstOrNull { it.holdsFile() }
            if (held == null) {
                // Never seen here at all is different: it may yet turn up.
                if (records.any { it != null }) missing[attachmentField(file.blobId)] = ""
            } else if (held !== there) {
                changes.copies += Targeted(destination, copyOf(held, keyringId))
            }
        }
        if (moving && !isShared(keyringId)) {
            earlierValues(item, keyringId).mapTo(changes.copies) { Targeted(destination, it) }
        }
        val copy = copyOf(item, keyringId)
        changes.copies +=
            Targeted(destination, copy.copy(fields = if (moving) copy.fields + missing else missing))
        return commitView(view, changes.copies, changes.removals)
    }

    /** Empty deleted passwords for good, here and in the backup. */
    suspend fun forgetItems(itemIds: List<String>): VaultState {
        val deleted = deletedView()
        val view = deleted.view
        val going = itemIds.toSet()
        val removals = deleted.found.filter { it.item.id in going }.flatMap { entry ->
            val holding = deleted.left.filter { documentId ->
                view.document(documentId).items[entry.item.id]?.isEmptied() == false
            }
            (setOf(entry.documentId) + holding).map { Targeted(it, purge(entry.item.id)) }
        }
        return commitView(
            view,
            emptyList(),
            removals + deleted.left.flatMap { purgeFiles(view, it, going) },
        )
    }

    /** The files in a deleted keyring's document that only these were holding. */
    private fun purgeFiles(view: View, documentId: String, leaving: Set<String>): List<Targeted> {
        val items = view.document(documentId).items
        val (going, staying) = items.values.partition { it.id in leaving }
        val wanted = staying.flatMap { it.attachments() }.map { it.blobId }.toSet()
        return going.flatMap { it.attachments() }.map { it.blobId }.distinct()
            .filter { it !in wanted && items[it].holdsFile() }
            .map { Targeted(documentId, purge(it)) }
    }

    /** One password to another keyring, crossing documents if it has to. */
    suspend fun moveItem(itemId: String, keyringId: String): VaultState =
        moveItems(listOf(itemId), keyringId)

    suspend fun putKeyring(keyringId: String? = null, name: String): VaultState =
        commit(VaultOp.KeyringPut(newId(), clock.now(), keyringId ?: newId(), name))

    /**
     * Somewhere to put things, for a vault that has no keyring.
     *
     * Dated before everything, because on a new phone it is made before the
     * phone has seen the account's backup. Dated now, it was the latest word on
     * a keyring every vault has, and joining the backup put its name back to
     * "Just mine" on every device.
     *
     * A new id when that one was deleted, because deleting is for good: putting
     * the same keyring again left a vault with nowhere to save anything.
     */
    suspend fun ensureSomewhere(): VaultState {
        val current = state()
        if (liveKeyrings(current).isNotEmpty()) return current
        if (FIRST_KEYRING in current.keyrings) return putKeyring(name = "Just mine")
        return commit(VaultOp.KeyringPut(newId(), FIRST_KEYRING_TS, FIRST_KEYRING, "Just mine"))
    }

    /**
     * Keyrings on the list whose passwords have never reached this device.
     *
     * The list says a keyring exists and its own file says what is in it, so
     * one can arrive without the other. It then looks like an empty keyring,
     * which is the one thing it must not be mistaken for.
     */
    suspend fun notArrived(): List<String> {
        val vault = storage.readState()
        return boundDatasets(vault).filter { binding ->
            val held = storage.readState(binding.datasetId)
            held.keyrings.isEmpty() && held.items.isEmpty()
        }.map { it.keyringId }
    }

    suspend fun deleteKeyring(keyringId: String): VaultState =
        commit(VaultOp.KeyringDelete(newId(), clock.now(), keyringId))

    /** Serialised so two syncs never publish from the same base. */
    suspend fun sync(): SyncOutcome = syncMutex.withLock { syncNow() }

    /**
     * Sync the vault, then every keyring that lives in its own document.
     *
     * The vault goes first and its result is what the caller sees, because the
     * vault is what says which datasets exist — syncing them first would use
     * this device's idea of the bindings rather than the agreed one.
     *
     * A dataset that fails does not fail the whole sync. One shared keyring
     * whose file has been revoked must not stop the rest of someone's
     * passwords from backing up.
     */
    private suspend fun syncNow(): SyncOutcome {
        val outcome = syncDocument(VAULT_DOCUMENT, remote)

        for (binding in boundDatasets(storage.readState())) {
            val store = remoteFor(binding.datasetId) ?: continue
            runCatching { syncDocument(binding.datasetId, store) }
        }
        syncDeletedKeyrings(storage.readState())
        return when (outcome) {
            is SyncOutcome.Published -> outcome.copy(pending = refreshPending())
            is SyncOutcome.Unchanged -> outcome.copy(pending = refreshPending())
            else -> outcome
        }
    }

    /**
     * Send a deleted keyring's deletions to the file it had.
     *
     * Only until there is nothing left in it, and only when nobody else can
     * open it. Failing is quiet: the work stays queued, and the count says so.
     */
    private suspend fun syncDeletedKeyrings(vault: VaultState) {
        for ((_, datasetId) in heldDeletedDatasets(vault)) {
            val store = remoteFor(datasetId) ?: continue
            if (alone[datasetId] == false) continue
            val waiting = storage.pending(datasetId).isNotEmpty()
            if (!waiting && storage.readState(datasetId).items.values.all { it.isEmptied() }) continue
            try {
                val mine = alone[datasetId] ?: aloneOn(datasetId).also { alone[datasetId] = it }
                if (mine) syncDocument(datasetId, store)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Not known, so nothing is sent. Asked again next time.
            }
        }
    }

    private suspend fun heldDeletedDatasets(vault: VaultState): List<DatasetBinding> {
        val deleted = deletedDatasets(vault)
        if (deleted.isEmpty()) return emptyList()
        val held = storage.knownDocuments().toSet()
        return deleted.filter { it.datasetId in held }
    }

    private suspend fun syncDocument(documentId: String, store: RemoteVaultStore): SyncOutcome {
        statusValue = statusValue.copy(syncing = true)
        try {
            repeat(maxConflictRetries + 1) {
                val revision = try {
                    store.read()
                } catch (error: RemoteUnavailableException) {
                    return offline(error)
                } catch (error: BackupUnreadableException) {
                    /*
                     * Stop. Do not publish.
                     *
                     * The one thing that must never happen here is treating a
                     * backup we cannot read as a backup that is not there:
                     * that turns "I can't open this" into "I'll overwrite it",
                     * which is exactly how a browser wiped a phone's backup.
                     * The local vault is untouched and the pending queue keeps
                     * its work; somebody is told, and decides.
                     */
                    statusValue = statusValue.copy(
                        lastError = error.message
                            ?: "This backup was not written by this vault.",
                        backupUnreadable = true,
                        backupBehind = error is BackupBehindException,
                    )
                    return SyncOutcome.Offline(
                        refreshPending(),
                        error.message ?: "This backup was not written by this vault.",
                    )
                }

                // Adopt remote causal time so our next local write sorts after
                // it, even if this device's wall clock is behind. Only the
                // vault document is ours to trust: a collaborator who
                // publishes a year-3000 timestamp in a shared file would
                // otherwise pin this clock — and every other device we own,
                // once they sync the vault — so that every later conflict in
                // the private vault is lost forever.
                if (revision != null && documentId == VAULT_DOCUMENT) {
                    clock.observe(maxHlc(revision.state))
                    storage.writeClock(clock.snapshot())
                }

                statusValue = statusValue.copy(backupUnreadable = false, backupBehind = false)
                val local = storage.readState(documentId)
                val base = revision?.state ?: emptyVault()

                // Capture pending *before* the write. Anything committed after
                // this point stays queued rather than being falsely acked.
                val pending = storage.pending(documentId)
                val pendingIds = pending.map { it.opId }

                // Rule 2: fold every unacknowledged edit into what we are about
                // to publish. Idempotent, so re-applying published work is free.
                val merged = applyOps(mergeVaults(base, local), pending)

                if (revision != null && fingerprint(merged) == fingerprint(revision.state)) {
                    if (remembersPurged(revision.state) || remembersForgotten(revision.state, merged)) {
                        // Same content, except for something it was told to
                        // forget. Worth a write, and worth nothing more:
                        // somebody who can only read this file cannot fix it,
                        // and their sync has not failed because of it.
                        try {
                            store.write(merged, revision.version, createOnly = false)
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                        }
                    }
                    storage.applyRemote(merged, documentId)
                    storage.ack(pendingIds, documentId)
                    statusValue = statusValue.copy(
                        lastError = null,
                        lastPublishedAtMs = statusValue.lastPublishedAtMs ?: nowMs(),
                    )
                    return SyncOutcome.Unchanged(refreshPending())
                }

                val version = try {
                    store.write(merged, revision?.version, createOnly = revision == null)
                } catch (conflict: VersionConflictException) {
                    return@repeat // re-read, re-merge
                } catch (error: RemoteUnavailableException) {
                    return offline(error)
                }

                storage.applyRemote(merged, documentId)

                // Rule 3: acknowledge only work we have *seen* in a published
                // revision, never work we merely uploaded. Google Drive offers
                // no compare-and-set, so a competing device can land a revision
                // between our freshness check and our upload. Acking on our own
                // write alone would let the loser of that race drop edits it had
                // already marked safe -- silent data loss, the exact failure
                // this engine exists to prevent. One extra read closes it.
                if (published(pending, store)) storage.ack(pendingIds, documentId)
                statusValue = statusValue.copy(lastPublishedAtMs = nowMs(), lastError = null)
                return SyncOutcome.Published(version, refreshPending())
            }

            statusValue = statusValue.copy(
                lastError = "Another device kept changing the vault while we were saving.",
            )
            return SyncOutcome.ConflictExhausted(refreshPending())
        } finally {
            statusValue = statusValue.copy(syncing = false)
        }
    }

    /**
     * Is every pending operation reflected in what the remote now holds?
     *
     * Uses the CRDT's idempotence: re-applying operations already present
     * cannot change the state, so an unchanged fingerprint proves they
     * survived. A failed read counts as unproven, keeping the work queued
     * rather than risking its loss.
     */
    private suspend fun published(pending: List<VaultOp>, store: RemoteVaultStore): Boolean {
        if (pending.isEmpty()) return true
        return try {
            val confirmed = store.read() ?: return false
            fingerprint(applyOps(confirmed.state, pending)) == fingerprint(confirmed.state)
        } catch (error: Exception) {
            false
        }
    }

    private suspend fun offline(error: RemoteUnavailableException): SyncOutcome {
        val message = error.message ?: "The encrypted backup could not be reached."
        statusValue = statusValue.copy(lastError = message)
        return SyncOutcome.Offline(refreshPending(), message)
    }

    /**
     * Work still queued, across every document.
     *
     * Counted over all of them because the status line speaks for the whole
     * vault: "3 changes still to back up" must not omit the ones waiting in a
     * shared keyring, or someone is told they are safe when they are not.
     */
    private suspend fun refreshPending(): Int {
        var count = storage.pending().size
        for (documentId in storage.knownDocuments()) {
            // Deletions that will never be sent, because the file is also
            // somebody else's. Counting them would say "not backed up" for good.
            if (alone[documentId] == false) continue
            count += storage.pending(documentId).size
        }
        statusValue = statusValue.copy(pending = count)
        return count
    }

    /**
     * Which document an operation belongs in.
     *
     * Item operations follow their keyring. An edit to a password in a shared
     * keyring belongs in that keyring's document; putting it in the vault
     * would leave this device looking correct while the other person never saw
     * the change.
     *
     * A rename follows the keyring too, once it is shared. The name is part of
     * what was shared — two people looking at the same keyring should not be
     * looking at differently-named things — so it belongs beside the items
     * rather than in a vault only one of them can read.
     *
     * Binding and deleting stay in the vault whatever happens. [VaultOp.KeyringBind]
     * is this device's record of where the items went, and writing it into the
     * document it describes would be circular. [VaultOp.KeyringDelete] is the
     * subtler one: for a keyring somebody else shared, "delete" means *leave*,
     * and a tombstone published into the shared document would delete it out
     * from under everyone else instead.
     */
    /** Rewrite a local keyring id to the one the shared document uses. */
    private fun forDataset(op: VaultOp, vault: VaultState): VaultOp {
        fun sourceOf(id: String): String = sourceKeyringId(vault.keyrings[id], id)
        return when (op) {
            is VaultOp.ItemPut -> {
                val source = sourceOf(op.keyringId)
                if (source == op.keyringId) op else op.copy(keyringId = source)
            }
            is VaultOp.ItemMove -> {
                val source = sourceOf(op.keyringId)
                if (source == op.keyringId) op else op.copy(keyringId = source)
            }
            is VaultOp.KeyringPut -> {
                val source = sourceOf(op.keyringId)
                if (source == op.keyringId) op else op.copy(keyringId = source)
            }
            else -> op
        }
    }

    private fun documentFor(op: VaultOp, view: View): String = when (op) {
        is VaultOp.KeyringDelete, is VaultOp.KeyringBind -> VAULT_DOCUMENT
        is VaultOp.KeyringPut -> datasetOf(view.composed.keyrings[op.keyringId]) ?: VAULT_DOCUMENT
        is VaultOp.ItemPut -> datasetForItem(view.composed, op.keyringId) ?: VAULT_DOCUMENT
        is VaultOp.ItemMove -> datasetForItem(view.composed, op.keyringId) ?: VAULT_DOCUMENT
        is VaultOp.ItemDelete -> homeOf(view, op.itemId)
        is VaultOp.ItemPurge -> homeOf(view, op.itemId)
        is VaultOp.ItemForget -> homeOf(view, op.itemId)
        is VaultOp.ItemRestore -> homeOf(view, op.itemId)
    }
}

/** A file made ready to go on a password. */
class AttachedFile(
    val blobId: String,
    val name: String,
    val type: String,
    /** The bytes, as base64. */
    val data: String,
    /**
     * The file's real size, not the length of its base64.
     *
     * Base64 is a third larger and rounds, so deriving the size from it told
     * somebody their 395-byte file was 396 bytes.
     */
    val bytes: Int,
)

/** An operation id and the causal time it happened at. */
data class Stamp(val opId: String, val ts: Hlc)
