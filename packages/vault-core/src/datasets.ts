import {
  datasetOf,
  emptyVault,
  isEmptied,
  sourceKeyringId,
  type ItemRecord,
  type KeyringRecord,
  type VaultState,
} from "./model.js";
import { mergeVaults } from "./merge.js";

/**
 * Splitting a keyring out of the vault, and putting it back.
 *
 * A shared keyring lives in its own document so that sharing it shares only
 * it — the reasoning is in `docs/keyring-sharing.md`, and the short version is
 * that Drive shares files rather than parts of files, so a keyring left in the
 * vault document would take every other keyring's ciphertext with it.
 *
 * Everything here is a pure function over states. Nothing writes, nothing
 * encrypts and nothing talks to Drive: those belong to the storage layer,
 * which is the only place that can move items between two documents in one
 * transaction. Keeping the decision pure is what makes it testable, and this
 * is the change that is expensive to get wrong.
 */

/** One keyring and its items, as its own document. */
export function extractDataset(vault: VaultState, keyringId: string): VaultState {
  const keyring = vault.keyrings[keyringId];
  if (!keyring) return emptyVault();

  const items = Object.fromEntries(
    Object.entries(vault.items).filter(([, item]) => item.keyring.value === keyringId),
  );
  // Tombstones travel too. A deleted password that stayed behind in the vault
  // would be resurrected the next time the two documents were joined, because
  // the dataset would have no record of it ever existing.
  return { keyrings: { [keyringId]: keyring }, items };
}

/**
 * The vault with a keyring's items removed, the keyring itself kept.
 *
 * The keyring record stays because it is what says the keyring exists, what
 * it is called, and where its items went. Removing it would leave the vault
 * unable to name what it no longer holds.
 */
export function withoutDatasetItems(vault: VaultState, keyringId: string): VaultState {
  const items = Object.fromEntries(
    Object.entries(vault.items).filter(([, item]) => item.keyring.value !== keyringId),
  );
  return { ...vault, items };
}

/**
 * What a shared document is allowed to contribute to the composed vault.
 *
 * A shared file is a complete `VaultState` under a codec that does not
 * constrain it, so a collaborator — or a document whose id we adopted from
 * them — can put anything in it: a `personal` keyring, a later binding, an
 * item that collides with one of ours. Merging that in unsandboxed is how
 * private passwords get routed into someone else's Drive file.
 *
 * The vault already recorded which keyring this dataset is. Only that
 * keyring, under that id, and items already on it, come through. Bindings
 * stay the vault's: a shared document must not be able to move them.
 */
export function sandboxDataset(
  keyringId: string,
  dataset: VaultState,
  vault: VaultState = emptyVault(),
  /**
   * The id this vault bound, when it differs from [keyringId].
   *
   * An adopted share keeps the shared document's id in the file and a fresh
   * id locally. Items this vault already holds belong to the local id, not
   * to the source id, even when those strings would otherwise match — that
   * match is exactly the `"personal"` collision.
   */
  localKeyringId: string = keyringId,
): VaultState {
  const keyring = dataset.keyrings[keyringId];
  const items = Object.fromEntries(
    Object.entries(dataset.items).filter(([id, item]) => {
      if (item.keyring.value !== keyringId) return false;
      const ours = vault.items[id];
      // An item this vault already holds on a different keyring is ours, not
      // theirs. Merging the two would let a later HLC on their copy rebind
      // the register and route the next save into their file.
      //
      // The scrubbed record a password leaves behind when it moves out is not
      // holding it. Every keyring gets its own document, so the vault is full
      // of those, and treating them as passwords to protect hid each one the
      // first time somebody moved it to another keyring.
      return !ours || ours.keyring.value === localKeyringId || isEmptied(ours);
    }),
  );
  return {
    keyrings: keyring ? { [keyringId]: keyring } : {},
    items,
  };
}

/**
 * Which of two documents' copies of one item to show.
 *
 * Copies on the *same* keyring are one record that two documents happen to
 * hold, and merge. Copies on different keyrings are a password that moved, and
 * those must never be blended: the documents may belong to different people,
 * and a record made of both would put a private value on somebody else's
 * keyring, to be sent to them by the next save. So one is chosen whole.
 *
 * A live copy beats a deleted one whatever their times, because "deleted"
 * here says only that this document no longer has it. Between two live copies
 * the later arrival wins, which is what an interrupted move leaves.
 */
function chooseCopy(held: ItemRecord, arriving: ItemRecord): ItemRecord {
  if (held.keyring.value === arriving.keyring.value) {
    return mergeVaults(
      { items: { [held.id]: held }, keyrings: {} },
      { items: { [held.id]: arriving }, keyrings: {} },
    ).items[held.id]!;
  }
  if (held.deleted.value !== arriving.deleted.value) {
    return held.deleted.value ? arriving : held;
  }
  return arriving.keyring.ts > held.keyring.ts ? arriving : held;
}

/**
 * Show a shared document's keyring under the id this vault bound.
 *
 * The bytes in the file keep the source id, so the owner and every other
 * member still see their own keyring. Only this device's composed view uses
 * the local id. Writing back translates the other way.
 */
function presentAs(dataset: VaultState, sourceId: string, localId: string): VaultState {
  if (sourceId === localId) return dataset;
  const ring = dataset.keyrings[sourceId];
  const keyrings = { ...dataset.keyrings };
  delete keyrings[sourceId];
  if (ring) keyrings[localId] = { ...ring, id: localId };
  const items: VaultState["items"] = {};
  for (const [id, item] of Object.entries(dataset.items)) {
    items[id] =
      item.keyring.value === sourceId
        ? { ...item, keyring: { ...item.keyring, value: localId } }
        : item;
  }
  return { keyrings, items };
}

/**
 * The vault as a person sees it: its own items, plus those of every dataset.
 *
 * Datasets are joined in a fixed order (by id) so that two devices assembling
 * the same set of documents produce byte-identical state, which the sync
 * engine's fingerprint depends on.
 *
 * Each dataset is sandboxed to the keyring the *vault* bound to it before
 * the merge. A plain `mergeVaults` of the raw documents would treat a
 * collaborator's file as if it were our vault, which it is not.
 */
export function composeVault(
  vault: VaultState,
  datasets: ReadonlyMap<string, VaultState>,
): VaultState {
  const expected = new Map(boundDatasets(vault).map((binding) => [binding.datasetId, binding.keyringId]));
  let composed = vault;
  for (const id of [...datasets.keys()].sort()) {
    const keyringId = expected.get(id);
    if (!keyringId) continue;
    const sourceId = sourceKeyringId(vault.keyrings[keyringId], keyringId);
    const arriving = presentAs(
      sandboxDataset(sourceId, datasets.get(id)!, vault, keyringId),
      sourceId,
      keyringId,
    );
    const items = { ...composed.items };
    for (const [itemId, item] of Object.entries(arriving.items)) {
      const held = items[itemId];
      items[itemId] = held ? chooseCopy(held, item) : item;
    }
    composed = {
      items,
      keyrings: mergeVaults(
        { items: {}, keyrings: composed.keyrings },
        { items: {}, keyrings: arriving.keyrings },
      ).keyrings,
    };
  }
  // Bindings are this device's record of where items live. Restore them from
  // the vault after the merge so a later register in a shared file cannot
  // re-route writes.
  const keyrings = { ...composed.keyrings };
  for (const [id, ring] of Object.entries(vault.keyrings)) {
    const current = keyrings[id];
    if (!current) continue;
    const next: KeyringRecord = { ...current, dataset: ring.dataset };
    if (ring.source) next.source = ring.source;
    else delete next.source;
    keyrings[id] = next;
  }
  return { ...composed, keyrings };
}

/**
 * Which dataset an operation belongs to, or null for the vault.
 *
 * Every write has to be routed: an edit to a password in a shared keyring
 * belongs in that keyring's document, and putting it in the vault instead
 * would mean the other person never saw it while this device looked correct.
 */
export function datasetForItem(
  composed: VaultState,
  keyringId: string | undefined,
): string | null {
  if (!keyringId) return null;
  return datasetOf(composed.keyrings[keyringId]);
}

/** Every dataset the vault currently expects to be able to read. */
export function boundDatasets(vault: VaultState): { keyringId: string; datasetId: string }[] {
  return Object.values(vault.keyrings)
    .filter((keyring) => !keyring.deleted.value)
    .flatMap((keyring) => {
      const datasetId = datasetOf(keyring);
      return datasetId ? [{ keyringId: keyring.id, datasetId }] : [];
    })
    .sort((a, b) => a.datasetId.localeCompare(b.datasetId));
}

/**
 * Documents of keyrings that were deleted, and that no live keyring uses.
 *
 * Deleting a keyring used to be the last anybody heard of its document. The
 * deletions were written into it here and never sent, because only documents
 * of live keyrings were synced, so the file in Drive went on holding every
 * password in it.
 */
export function deletedDatasets(vault: VaultState): { keyringId: string; datasetId: string }[] {
  const inUse = new Set(boundDatasets(vault).map((binding) => binding.datasetId));
  return Object.values(vault.keyrings)
    .filter((keyring) => keyring.deleted.value)
    .flatMap((keyring) => {
      const datasetId = datasetOf(keyring);
      return datasetId && !inUse.has(datasetId) ? [{ keyringId: keyring.id, datasetId }] : [];
    })
    .sort((a, b) => a.datasetId.localeCompare(b.datasetId));
}
