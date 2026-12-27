package app.keyweb.vault

private fun mergeHistory(a: List<HistoryEntry>, b: List<HistoryEntry>): List<HistoryEntry> =
    capHistory(
        (a + b)
            .distinctBy { it.field to it.ts }
            .sortedByDescending { it.ts },
    )

private fun mergeItem(a: ItemRecord, b: ItemRecord): ItemRecord {
    val fields = mutableMapOf<ItemField, Reg<String>>()
    // The losing value of a concurrent edit is not in either history yet: each
    // device archived only what it itself overwrote. Without this, one of the
    // two passwords is gone from the item and from the undo window.
    var history = mergeHistory(a.history, b.history)
    for (name in a.fields.keys + b.fields.keys) {
        val left = a.fields[name]
        val right = b.fields[name]
        val winner = pickReg(left, right) ?: continue
        fields[name] = winner
        val loser = if (winner === left) right else left
        if (loser != null && loser.ts != winner.ts && loser.value != winner.value) {
            history = capHistory(
                listOf(HistoryEntry(name, loser.value, loser.ts)) +
                    history.filterNot { it.field == name && it.ts == loser.ts },
            )
        }
    }
    /*
     * A purge has to survive meeting a device that has not heard about it.
     *
     * That device still holds the password, so its copy loses to the blanks
     * and was archived above as a superseded value like any other. The next
     * thing it published then carried the password straight back into the file
     * it had been taken out of, in the history, for everybody on that keyring
     * to read. A file's bytes came back the same way.
     */
    return ItemRecord(
        id = a.id,
        keyring = pickReg(a.keyring, b.keyring) ?: a.keyring,
        deleted = pickReg(a.deleted, b.deleted) ?: a.deleted,
        fields = fields,
        history = history,
        forgotten = (a.forgotten.keys + b.forgotten.keys).associateWith { name ->
            maxOf(a.forgotten[name] ?: "", b.forgotten[name] ?: "")
        },
    ).withoutForgotten().withoutPurgedHistory()
}

/** A purged record keeps nothing, whoever wrote it. */
private fun ItemRecord.withoutPurgedHistory(): ItemRecord =
    if (history.isNotEmpty() && isEmptied()) copy(history = emptyList()) else this

private fun mergeKeyring(a: KeyringRecord, b: KeyringRecord): KeyringRecord =
    KeyringRecord(
        id = a.id,
        name = pickReg(a.name, b.name) ?: a.name,
        deleted = pickReg(a.deleted, b.deleted) ?: a.deleted,
        // A register like the rest, so two devices that move the same keyring
        // into its own document at the same moment converge on one dataset
        // instead of each keeping their own and splitting the passwords in two.
        dataset = pickReg(a.dataset, b.dataset) ?: Reg("", HLC_ZERO),
        source = pickReg(a.source, b.source) ?: a.source,
    )

/**
 * Join two vault states.
 *
 * This is a CRDT merge, so it is commutative (merge(a,b) == merge(b,a)),
 * associative, and idempotent (merge(a,a) == a). Those three properties are the
 * reason the sync engine can retry a failed publish, re-apply an operation it
 * already published, or process the same remote revision twice without ever
 * losing or duplicating a change.
 */
fun mergeVaults(a: VaultState, b: VaultState): VaultState {
    val items = buildMap {
        for (id in a.items.keys + b.items.keys) {
            val left = a.items[id]
            val right = b.items[id]
            val merged = when {
                left != null && right != null -> mergeItem(left, right)
                left != null -> left.withoutPurgedHistory()
                right != null -> right.withoutPurgedHistory()
                else -> null
            }
            merged?.let { put(id, it) }
        }
    }
    val keyrings = buildMap {
        for (id in a.keyrings.keys + b.keyrings.keys) {
            val left = a.keyrings[id]
            val right = b.keyrings[id]
            val merged = when {
                left != null && right != null -> mergeKeyring(left, right)
                left != null -> left
                right != null -> right
                else -> null
            }
            merged?.let { put(id, it) }
        }
    }
    return VaultState(items = items, keyrings = keyrings)
}

/** The highest causal timestamp anywhere in a state. */
fun maxHlc(state: VaultState): Hlc {
    var max = HLC_ZERO
    fun bump(ts: Hlc) { if (ts > max) max = ts }
    for (item in state.items.values) {
        bump(item.keyring.ts)
        bump(item.deleted.ts)
        for (field in item.fields.values) bump(field.ts)
    }
    for (ring in state.keyrings.values) {
        bump(ring.name.ts)
        bump(ring.deleted.ts)
        // Where a keyring lives is causal time like any other write. Skipping
        // it would let a device that has just learned of a binding stamp its
        // next edit *before* that binding, and lose to it.
        bump(ring.dataset.ts)
    }
    return max
}
