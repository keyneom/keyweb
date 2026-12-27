package app.keyweb.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import app.keyweb.vault.Hlc
import app.keyweb.vault.VaultOp
import app.keyweb.vault.VaultState
import app.keyweb.vault.PlaintextVaultCipher
import app.keyweb.vault.VaultCipher
import app.keyweb.vault.VaultStorage
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import app.keyweb.vault.VAULT_DOCUMENT
import app.keyweb.vault.emptyVault
import app.keyweb.vault.mergeVaults
import app.keyweb.vault.wholeVault
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.AEADBadTagException
import kotlinx.serialization.json.Json

/**
 * One row per document.
 *
 * `document` is the empty string for the vault, which is what the single row
 * of every existing database already is — so the migration is a column added
 * with that default and nothing moved.
 */
@Entity(tableName = "vault_state")
data class VaultStateRow(
    @PrimaryKey val document: String = VAULT_DOCUMENT,
    val json: String,
)

@Entity(tableName = "outbox")
data class OutboxRow(
    @PrimaryKey(autoGenerate = true) val seq: Long = 0,
    val opId: String,
    val json: String,
    /** Which document this operation belongs to; empty is the vault. */
    val document: String = VAULT_DOCUMENT,
)

@Entity(tableName = "meta")
data class MetaRow(
    @PrimaryKey val key: String,
    val value: String,
)

/** One piece of a large value, sealed on its own. See `LargeValues.kt`. */
@Entity(tableName = "vault_value", primaryKeys = ["id", "piece"])
data class ValuePieceRow(val id: String, val piece: Int, val json: String)

/**
 * What still needs a large value: a document, or an operation in the outbox.
 *
 * In the clear, and safe to be: the ids are random and say nothing about what
 * they hold. Being able to ask "is anything still using this" without the key
 * is what lets an acknowledged upload be cleared away while locked.
 */
@Entity(tableName = "vault_value_use", primaryKeys = ["owner", "id"])
data class ValueUseRow(val owner: String, val id: String)

/** An outbox row, without its contents when they are too long to read at once. */
data class QueuedRow(val seq: Long, val opId: String, val size: Int, val json: String)

/** The first few characters of a stored row, and whose it is. */
data class RowStart(val owner: String, val start: String)

@Dao
abstract class VaultDao {

    /** Everything in [block], or nothing. */
    @Transaction
    open suspend fun atomically(block: suspend () -> Unit) = block()

    @Query("SELECT length(json) FROM vault_state WHERE document = :document")
    abstract suspend fun stateLength(document: String): Int?

    @Query("SELECT substr(json, :start, :count) FROM vault_state WHERE document = :document")
    abstract suspend fun stateSlice(document: String, start: Int, count: Int): String?

    /**
     * A document's row, however long it is.
     *
     * A slice at a time, because Android cannot hand back a row larger than
     * its two-megabyte window, and a vault with a few thousand passwords is
     * one. This is also what opens a row written before files were kept
     * separately, which could be many times that.
     */
    @Transaction
    open suspend fun stateJson(document: String = VAULT_DOCUMENT): String? {
        val length = stateLength(document) ?: return null
        return inSlices(length) { start -> stateSlice(document, start, SLICE) }
    }

    @Query(
        "SELECT seq, opId, length(json) AS size, " +
            "CASE WHEN length(json) <= :limit THEN json ELSE '' END AS json " +
            "FROM outbox WHERE document = :document ORDER BY seq ASC",
    )
    abstract suspend fun queued(document: String, limit: Int): List<QueuedRow>

    @Query("SELECT substr(json, :start, :count) FROM outbox WHERE seq = :seq")
    abstract suspend fun queuedSlice(seq: Long, start: Int, count: Int): String?

    /** Every queued operation's sealed text, oldest first, whatever its size. */
    @Transaction
    open suspend fun outbox(document: String = VAULT_DOCUMENT): List<String> =
        queued(document, SLICE).map { row ->
            if (row.size <= SLICE) row.json
            else inSlices(row.size) { start -> queuedSlice(row.seq, start, SLICE) }
        }

    private suspend fun inSlices(length: Int, read: suspend (Int) -> String?): String {
        if (length <= SLICE) return read(1).orEmpty()
        val whole = StringBuilder(length)
        // SQLite counts from one.
        for (start in 1..length step SLICE) whole.append(read(start).orEmpty())
        return whole.toString()
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun putPiece(row: ValuePieceRow)

    @Query("SELECT json FROM vault_value WHERE id = :id AND piece = :piece")
    abstract suspend fun piece(id: String, piece: Int): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun putUse(row: ValueUseRow)

    @Query("SELECT id FROM vault_value_use WHERE owner = :owner")
    abstract suspend fun usedBy(owner: String): List<String>

    @Query("DELETE FROM vault_value_use WHERE owner = :owner")
    abstract suspend fun dropUses(owner: String)

    @Query("DELETE FROM vault_value WHERE id NOT IN (SELECT id FROM vault_value_use)")
    abstract suspend fun dropUnusedValues()

    @Query("SELECT document FROM vault_state WHERE document != '' ORDER BY document")
    abstract suspend fun documentIds(): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun putState(row: VaultStateRow)

    @Insert
    abstract suspend fun appendOutbox(row: OutboxRow)

    @Query("DELETE FROM outbox WHERE opId IN (:opIds)")
    abstract suspend fun deleteOutbox(opIds: List<String>)

    /**
     * Take operations out of the queue, and any file only they were holding.
     *
     * In batches: before Android 12, SQLite refuses a statement with more than
     * 999 values in it, and importing a large KeePass file queues more than
     * that. It threw on every sync, so the queue never emptied.
     */
    @Transaction
    open suspend fun acknowledge(opIds: List<String>) {
        for (batch in opIds.chunked(500)) deleteOutbox(batch)
        for (opId in opIds) dropUses(operationOwner(opId))
        dropUnusedValues()
    }

    @Query("SELECT COUNT(*) FROM outbox")
    abstract suspend fun outboxSize(): Int

    @Query("SELECT DISTINCT document FROM outbox WHERE document != '' ORDER BY document")
    abstract suspend fun outboxDocumentIds(): List<String>

    /**
     * Remove a document and everything queued for it, as one transaction.
     *
     * The outbox goes first within it, so there is no moment where queued
     * operations name a document whose state has gone.
     */
    @Transaction
    open suspend fun forget(document: String) {
        dropOutboxUses(document)
        dropUses(documentOwner(document))
        deleteOutboxFor(document)
        deleteState(document)
        dropUnusedValues()
    }

    @Query(
        "DELETE FROM vault_value_use WHERE owner IN " +
            "(SELECT 'op:' || opId FROM outbox WHERE document = :document)",
    )
    abstract suspend fun dropOutboxUses(document: String)

    @Query("DELETE FROM outbox WHERE document = :document")
    abstract suspend fun deleteOutboxFor(document: String)

    @Query("DELETE FROM vault_state WHERE document = :document")
    abstract suspend fun deleteState(document: String)

    @Query("SELECT value FROM meta WHERE key = :key")
    abstract suspend fun meta(key: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun putMeta(row: MetaRow)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun putMetaIfAbsent(row: MetaRow)

    @Query("DELETE FROM meta WHERE key = :key")
    abstract suspend fun dropMeta(key: String)

    @Query("SELECT * FROM meta WHERE substr(value, 1, length(:start)) = :start")
    abstract suspend fun metaStarting(start: String): List<MetaRow>

    /** How each document's row begins, which says what sealed it. */
    @Query("SELECT document AS owner, substr(json, 1, 8) AS start FROM vault_state")
    abstract suspend fun stateStarts(): List<RowStart>

    @Query("SELECT CAST(seq AS TEXT) AS owner, substr(json, 1, 8) AS start FROM outbox")
    abstract suspend fun outboxStarts(): List<RowStart>

    @Query("SELECT length(json) FROM outbox WHERE seq = :seq")
    abstract suspend fun queuedLength(seq: Long): Int?

    @Transaction
    open suspend fun queuedJson(seq: Long): String? {
        val length = queuedLength(seq) ?: return null
        return inSlices(length) { start -> queuedSlice(seq, start, SLICE) }
    }

    @Query("SELECT document FROM outbox WHERE seq = :seq")
    abstract suspend fun queuedDocument(seq: Long): String?

    @Query("UPDATE outbox SET json = :json WHERE seq = :seq")
    abstract suspend fun replaceQueued(seq: Long, json: String)
}

/** How much of a long row to ask for at once. Safe even at four bytes a character. */
private const val SLICE = 500_000

internal fun documentOwner(document: String) = "doc:$document"
internal fun operationOwner(opId: String) = "op:$opId"

@Database(
    entities = [
        VaultStateRow::class,
        OutboxRow::class,
        MetaRow::class,
        ValuePieceRow::class,
        ValueUseRow::class,
    ],
    version = 3,
    exportSchema = false,
)
abstract class VaultDatabase : RoomDatabase() {
    abstract fun dao(): VaultDao

    companion object {
        /**
         * Version 2 gave both tables a `document` column.
         *
         * Written by hand rather than destructively, because the alternative
         * Room offers is dropping the table — which here means deleting
         * somebody's passwords to add a column. Existing rows become the
         * vault, which is exactly what they already were.
         *
         * `vault_state` is rebuilt because its primary key changes from the
         * constant 0 to the document id; SQLite cannot alter a primary key in
         * place, so the table is recreated and its one row carried across.
         */
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE outbox ADD COLUMN document TEXT NOT NULL DEFAULT ''")
                db.execSQL(
                    "CREATE TABLE vault_state_new " +
                        "(document TEXT NOT NULL PRIMARY KEY, json TEXT NOT NULL)",
                )
                db.execSQL(
                    "INSERT INTO vault_state_new (document, json) SELECT '', json FROM vault_state",
                )
                db.execSQL("DROP TABLE vault_state")
                db.execSQL("ALTER TABLE vault_state_new RENAME TO vault_state")
            }
        }

        /**
         * Version 3 gave large values somewhere of their own.
         *
         * Only adds. An existing row keeps whatever is in it, however long,
         * and is rewritten in the new shape the next time it is saved.
         */
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE vault_value (id TEXT NOT NULL, piece INTEGER NOT NULL, " +
                        "json TEXT NOT NULL, PRIMARY KEY(id, piece))",
                )
                db.execSQL(
                    "CREATE TABLE vault_value_use (owner TEXT NOT NULL, id TEXT NOT NULL, " +
                        "PRIMARY KEY(owner, id))",
                )
            }
        }

        private val opened = mutableMapOf<String, VaultDatabase>()

        /**
         * One per process.
         *
         * Filling in a password opens the vault from an activity of its own,
         * and each time used to leave another connection behind.
         */
        fun open(context: Context, name: String = "keyweb-vault"): VaultDatabase =
            synchronized(opened) {
                opened.getOrPut(name) {
                    Room.databaseBuilder(
                        context.applicationContext,
                        VaultDatabase::class.java,
                        name,
                    )
                        .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                        .build()
                }
            }
    }
}

private const val CLOCK_KEY = "clock"

/** Marks a row whose large values are kept apart. JSON never starts this way. */
private const val SPLIT = "split\n"

/**
 * Room implementation of the vault storage contract. The two atomicity-critical
 * operations delegate to @Transaction DAO methods above.
 */
class RoomVaultStorage(
    private val dao: VaultDao,
    /**
     * Everything written through here is sealed first. Queued operations carry
     * passwords too, so the outbox is encrypted alongside the state; operation
     * ids stay in the clear so an acknowledgement needs no key.
     */
    private val cipher: VaultCipher = PlaintextVaultCipher,
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val newId: () -> String = { UUID.randomUUID().toString() },
) : VaultStorage {

    /**
     * Large values already read, by the id they are stored under.
     *
     * Every read of a document hands back the same strings rather than another
     * copy of each file, which is what keeps a vault with thirty megabytes of
     * scans in it from needing several times that to change one password. Gone
     * when this object is, which is at lock.
     */
    private val values = ConcurrentHashMap<String, String>()

    /** Ids whose pieces would not go back together, so they are never reused. */
    private val damaged = ConcurrentHashMap.newKeySet<String>()

    /** What each document was last seen to hold, checked before it is relied on. */
    private val known = ConcurrentHashMap<String, List<ValueRef>>()

    override suspend fun readState(documentId: String): VaultState {
        var state = emptyVault()
        dao.atomically { state = load(documentId) }
        return state
    }

    /**
     * Every password in every document, without the files.
     *
     * For filling one in, which needs neither a scan of a passport nor the
     * time it takes to open one.
     */
    suspend fun readForFilling(): VaultState =
        wholeVault(object : VaultStorage by this {
            override suspend fun readState(documentId: String): VaultState =
                stored(documentId)?.state ?: emptyVault()
        })

    private suspend fun load(documentId: String): VaultState {
        val stored = stored(documentId) ?: return emptyVault()
        known[documentId] = stored.values
        return stored.attach(::value)
    }

    private suspend fun stored(documentId: String): StoredState? {
        val text = dao.stateJson(documentId)?.let(cipher::open) ?: return null
        return if (text.startsWith(SPLIT)) {
            json.decodeFromString(StoredState.serializer(), text.removePrefix(SPLIT))
        } else {
            StoredState(json.decodeFromString(VaultState.serializer(), text))
        }
    }

    /**
     * One large value, put back together.
     *
     * A piece that is missing or damaged costs the file it belonged to and
     * nothing else. Failing here instead would lock somebody out of every
     * password they have because of one attachment, and the backup still has
     * the file: a sync puts it back, since between two copies written at the
     * same moment the backup's is the one kept.
     */
    private suspend fun value(ref: ValueRef): String {
        values[ref.id]?.let { return it }
        val whole = whole(ref)
        if (whole == null) damaged += ref.id else values[ref.id] = whole
        return whole.orEmpty()
    }

    private suspend fun whole(ref: ValueRef): String? {
        val whole = ByteArrayOutputStream(ref.length)
        for (piece in 0 until ref.pieces) {
            val sealed = dao.piece(ref.id, piece) ?: return null
            val text = try {
                cipher.open(sealed)
            } catch (_: AEADBadTagException) {
                return null
            }
            val label = pieceLabel(ref.id, piece)
            if (!text.startsWith(label)) return null
            whole.write(text.substring(label.length).toByteArray(Charsets.UTF_8))
        }
        return whole.toString(Charsets.UTF_8.name())
    }

    /** Sealed in with the text, so a piece cannot be passed off as another. */
    private fun pieceLabel(id: String, piece: Int) = "$id/$piece\n"

    /**
     * Atomic: a document and what is queued from it land together or not at all.
     *
     * If the state landed but the outbox append did not, a crash before the
     * next sync would lose the edit from the cloud forever while the device
     * kept showing it. Half a bulk delete would be worse: the next sync would
     * quietly restore it from the backup.
     *
     * Call inside [VaultDao.atomically].
     */
    private suspend fun store(documentId: String, state: VaultState, ops: List<VaultOp>) {
        val owner = documentOwner(documentId)
        val large = LargeRows(documentId).prepare()
        val stored = state.detach(large::keep)
        val queued = ops.map { it.detach(large::keep) }
        large.write()

        dao.putState(
            VaultStateRow(
                document = documentId,
                json = cipher.seal(SPLIT + json.encodeToString(StoredState.serializer(), stored)),
            ),
        )
        dao.dropUses(owner)
        for (ref in stored.values) dao.putUse(ValueUseRow(owner, ref.id))
        for (op in queued) {
            dao.appendOutbox(
                OutboxRow(opId = op.op.opId, json = sealed(op), document = documentId),
            )
            for (ref in op.values) dao.putUse(ValueUseRow(operationOwner(op.op.opId), ref.id))
        }
        dao.dropUnusedValues()

        known[documentId] = stored.values
        large.remember()
        // Only what a document still holds is worth keeping to hand.
        val wanted = known.values.flatten().mapTo(mutableSetOf()) { it.id }
        values.keys.retainAll(wanted)
    }

    private fun sealed(op: StoredOp): String =
        cipher.seal(SPLIT + json.encodeToString(StoredOp.serializer(), op))

    /** The large values of one write: those already stored, and those arriving. */
    private inner class LargeRows(private val documentId: String) {
        private var refs: MutableMap<ValueKey, ValueRef>? = null
        private val arriving = mutableListOf<Pair<ValueRef, String>>()

        /** Read once, before anything is replaced. */
        suspend fun prepare(): LargeRows = apply {
            val present = dao.usedBy(documentOwner(documentId)).toSet()
            refs = known[documentId].orEmpty()
                .filter { it.id in present && it.id !in damaged }
                .associateByTo(mutableMapOf()) { it.key() }
        }

        fun keep(key: ValueKey, value: String): ValueRef {
            val stored = checkNotNull(refs)
            return stored[key]?.takeIf { it.length == value.length }
                ?: ValueRef(
                    item = key.item,
                    field = key.field,
                    ts = key.ts,
                    id = newId(),
                    pieces = value.pieces().size,
                    length = value.length,
                ).also {
                    stored[key] = it
                    arriving += it to value
                }
        }

        suspend fun write() {
            for ((ref, value) in arriving) {
                value.pieces().forEachIndexed { index, text ->
                    dao.putPiece(
                        ValuePieceRow(ref.id, index, cipher.seal(pieceLabel(ref.id, index) + text)),
                    )
                }
            }
        }

        fun remember() {
            for ((ref, value) in arriving) values[ref.id] = value
        }
    }

    /**
     * Seal again whatever was sealed in a way [old] recognises by how it starts.
     *
     * For moving onto a new key. Rows are rewritten in today's shape as they
     * go, so a document that had grown too long to read is put right here.
     */
    suspend fun resealWhere(old: (String) -> Boolean) {
        for (row in dao.stateStarts()) {
            if (old(row.start)) {
                dao.atomically {
                    val state = load(row.owner)
                    // As if nothing were stored, so its files are sealed again too.
                    known.remove(row.owner)
                    store(row.owner, state, emptyList())
                }
            }
        }
        for (row in dao.outboxStarts()) {
            if (!old(row.start)) continue
            val seq = row.owner.toLong()
            dao.atomically {
                val document = dao.queuedDocument(seq)
                val op = dao.queuedJson(seq)?.let { operation(it) }
                if (document != null && op != null) {
                    val large = LargeRows(document).prepare()
                    val stored = op.detach(large::keep)
                    large.write()
                    dao.replaceQueued(seq, sealed(stored))
                    for (ref in stored.values) {
                        dao.putUse(ValueUseRow(operationOwner(op.opId), ref.id))
                    }
                }
            }
        }
    }

    /**
     * Documents other than the vault, from what is actually stored.
     *
     * The outbox is consulted as well as the state table, so a keyring bound
     * locally counts as known before its first write has been composed.
     */
    override suspend fun knownDocuments(): List<String> =
        (dao.documentIds() + dao.outboxDocumentIds()).distinct().sorted()

    override suspend fun commit(op: VaultOp, nextState: VaultState): VaultState =
        commitAll(listOf(op), nextState, VAULT_DOCUMENT)

    override suspend fun commitAll(
        ops: List<VaultOp>,
        nextState: VaultState,
        documentId: String,
    ): VaultState = if (ops.isEmpty()) readState(documentId) else join(nextState, ops, documentId)

    override suspend fun applyRemote(incoming: VaultState, documentId: String): VaultState =
        join(incoming, emptyList(), documentId)

    /**
     * Atomic read-join-write, for a sync and for a save alike.
     *
     * Never a blind assignment: an edit committed while a sync was in flight
     * exists only in local state, and overwriting instead of joining is
     * exactly how a saved password silently disappears. A save is no
     * different. The state it hands over was worked out from a read made
     * before this transaction, and something else may have written since.
     */
    private suspend fun join(
        incoming: VaultState,
        ops: List<VaultOp>,
        documentId: String,
    ): VaultState {
        var joined = incoming
        dao.atomically {
            // Incoming first. It wins a tie, and the only way two copies of
            // one write can differ is that this device lost part of its own.
            joined = mergeVaults(incoming, load(documentId))
            store(documentId, joined, ops)
        }
        return joined
    }

    override suspend fun pending(documentId: String): List<VaultOp> =
        dao.outbox(documentId).map { operation(it) }

    private suspend fun operation(sealed: String): VaultOp {
        val text = cipher.open(sealed)
        return if (text.startsWith(SPLIT)) {
            json.decodeFromString(StoredOp.serializer(), text.removePrefix(SPLIT)).attach(::value)
        } else {
            json.decodeFromString(VaultOp.serializer(), text)
        }
    }

    /** Operation ids are unique across documents, so this needs no filter. */
    override suspend fun ack(opIds: List<String>, documentId: String) {
        if (opIds.isNotEmpty()) dao.acknowledge(opIds)
    }

    /**
     * Remove a document entirely, for leaving a keyring somebody else shared.
     *
     * "Remove it from my vault" has to mean the passwords go, not merely that
     * they stop being listed — an unlisted copy is worse than a visible one,
     * because nothing would ever prompt anyone to remove it.
     */
    override suspend fun forgetDocument(documentId: String) {
        require(documentId != VAULT_DOCUMENT) { "The vault itself cannot be forgotten." }
        dao.forget(documentId)
        known.remove(documentId)
    }

    override suspend fun readClock(): Hlc? = dao.meta(CLOCK_KEY)

    override suspend fun writeClock(value: Hlc) = dao.putMeta(MetaRow(CLOCK_KEY, value))
}
