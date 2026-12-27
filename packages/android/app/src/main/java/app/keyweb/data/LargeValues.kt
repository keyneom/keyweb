package app.keyweb.data

import app.keyweb.vault.Hlc
import app.keyweb.vault.ItemField
import app.keyweb.vault.ItemRecord
import app.keyweb.vault.VaultOp
import app.keyweb.vault.VaultState
import kotlinx.serialization.Serializable

/**
 * Keeping attached files out of the row that holds the passwords.
 *
 * A document used to be one row: every password in it and every file, sealed
 * together. Android reads query results through a two-megabyte window, and a
 * row that does not fit cannot be read at all — not slowly, not partly. So a
 * megabyte or so of attachments, on any device that synced to this one, was
 * enough to make a keyring unreadable and the app unable to open.
 *
 * Changing one password also meant sealing every file again.
 *
 * A large value is now stored once, in pieces small enough to read, and the
 * document says where it went. Nothing above the storage layer can tell: a
 * state read back has its values in it.
 */

/** Longer than any password, note or key; shorter than any file worth splitting. */
internal const val LARGE_VALUE = 32 * 1024

/** How much text goes in one piece. Sealed, it stays well inside the window. */
internal const val PIECE = 512 * 1024

/**
 * Which value this is.
 *
 * A register is written once at any one time, so its item, field and time name
 * its contents. That is what lets an unchanged file be recognised without
 * reading or hashing it.
 */
internal data class ValueKey(val item: String, val field: ItemField, val ts: Hlc)

/** Where a large value went. Lives inside the sealed document, never beside it. */
@Serializable
internal data class ValueRef(
    val item: String,
    val field: ItemField,
    val ts: Hlc,
    val id: String,
    val pieces: Int,
    val length: Int,
) {
    fun key(): ValueKey = ValueKey(item, field, ts)
}

@Serializable
internal data class StoredState(val state: VaultState, val values: List<ValueRef> = emptyList())

@Serializable
internal data class StoredOp(val op: VaultOp, val values: List<ValueRef> = emptyList())

/** The state with its large values taken out, and a note of each one. */
internal fun VaultState.detach(keep: (ValueKey, String) -> ValueRef): StoredState {
    val refs = linkedMapOf<ValueKey, ValueRef>()
    fun out(key: ValueKey, value: String): String {
        refs.getOrPut(key) { keep(key, value) }
        return ""
    }
    val slim = items.mapValues { (id, item) ->
        if (!item.hasLargeValue()) return@mapValues item
        item.copy(
            fields = item.fields.mapValues { (field, reg) ->
                if (reg.value.length < LARGE_VALUE) reg
                else reg.copy(value = out(ValueKey(id, field, reg.ts), reg.value))
            },
            history = item.history.map { entry ->
                if (entry.value.length < LARGE_VALUE) entry
                else entry.copy(value = out(ValueKey(id, entry.field, entry.ts), entry.value))
            },
        )
    }
    return StoredState(copy(items = slim), refs.values.toList())
}

private fun ItemRecord.hasLargeValue(): Boolean =
    fields.values.any { it.value.length >= LARGE_VALUE } ||
        history.any { it.value.length >= LARGE_VALUE }

/** The state as it was, given somewhere to look its large values up. */
internal suspend fun StoredState.attach(read: suspend (ValueRef) -> String): VaultState {
    if (values.isEmpty()) return state
    val byItem = values.groupBy { it.item }
    val items = state.items.toMutableMap()
    for ((id, refs) in byItem) {
        val item = items[id] ?: continue
        val found = refs.associate { (it.field to it.ts) to read(it) }
        items[id] = item.copy(
            fields = item.fields.mapValues { (field, reg) ->
                found[field to reg.ts]?.let { reg.copy(value = it) } ?: reg
            },
            history = item.history.map { entry ->
                found[entry.field to entry.ts]?.let { entry.copy(value = it) } ?: entry
            },
        )
    }
    return state.copy(items = items)
}

/** The same, for a queued save. No other operation carries a value. */
internal fun VaultOp.detach(keep: (ValueKey, String) -> ValueRef): StoredOp {
    if (this !is VaultOp.ItemPut || fields.values.none { it.length >= LARGE_VALUE }) {
        return StoredOp(this)
    }
    val refs = mutableListOf<ValueRef>()
    val slim = fields.mapValues { (field, value) ->
        if (value.length < LARGE_VALUE) return@mapValues value
        refs += keep(ValueKey(itemId, field, ts), value)
        ""
    }
    return StoredOp(copy(fields = slim), refs)
}

internal suspend fun StoredOp.attach(read: suspend (ValueRef) -> String): VaultOp {
    val put = op as? VaultOp.ItemPut ?: return op
    if (values.isEmpty()) return op
    val found = values.associate { it.field to read(it) }
    return put.copy(fields = put.fields.mapValues { (field, value) -> found[field] ?: value })
}

/** Cut without splitting a character that takes two units. */
internal fun String.pieces(size: Int = PIECE): List<String> {
    if (length <= size) return listOf(this)
    val out = ArrayList<String>(length / size + 1)
    var start = 0
    while (start < length) {
        var end = minOf(start + size, length)
        if (end < length && this[end - 1].isHighSurrogate()) end -= 1
        out += substring(start, end)
        start = end
    }
    return out
}
