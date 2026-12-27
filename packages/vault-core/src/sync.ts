import type { Clock, Hlc } from "./hlc.js";
import { encodeHlc, HLC_ZERO } from "./hlc.js";
import { mergeVaults } from "./merge.js";
import type { ItemField, ItemRecord, VaultState } from "./model.js";
import {
  deletedItems,
  isEmptied,
  itemField,
  attachmentField,
  attachmentsOf,
  BLOB_KIND,
  isBlobItem,
  datasetOf,
  datasetReg,
  emptyVault,
  fieldsOf,
  fingerprint,
  historyOf,
  itemsOf,
  liveItems,
  liveKeyrings,
  remembersForgotten,
  remembersPurged,
  keyringsOf,
} from "./model.js";
import type { VaultOp } from "./ops.js";
import { applyOp, applyOps } from "./ops.js";
import type { RemoteVaultStore, VaultStorage } from "./storage.js";
import { VAULT_DOCUMENT } from "./storage.js";
import {
  boundDatasets,
  deletedDatasets,
  composeVault,
  datasetForItem,
  extractDataset,
  withoutDatasetItems,
} from "./datasets.js";
import { BackupUnreadableError,
  RemoteUnavailableError, VersionConflictError } from "./storage.js";

const FIRST_KEYRING = "personal";
const FIRST_KEYRING_TS = encodeHlc({ wall: 1, counter: 0, node: "first" });

export type SyncOutcome =
  | { status: "published"; version: string; pending: number }
  | { status: "unchanged"; pending: number }
  | { status: "offline"; pending: number; reason: string }
  | { status: "conflict-exhausted"; pending: number };

export type SyncStatus = {
  /** Edits saved locally but not yet proven present in a published revision. */
  pending: number;
  lastPublishedAt: string | null;
  lastError: string | null;
  syncing: boolean;
};

/** The highest causal timestamp anywhere in a state. */
export function maxHlc(state: VaultState): Hlc {
  let max = HLC_ZERO;
  const bump = (ts: Hlc) => {
    if (ts > max) max = ts;
  };
  // Read through the accessors: every one of these members is absent, not
  // empty, on anything a phone wrote, and this runs on the result of every
  // single read.
  for (const item of Object.values(itemsOf(state))) {
    bump(item.keyring.ts);
    bump(item.deleted.ts);
    for (const field of Object.values(fieldsOf(item))) bump(field.ts);
  }
  for (const ring of Object.values(keyringsOf(state))) {
    bump(ring.name.ts);
    bump(ring.deleted.ts);
    // Where a keyring lives is causal time like any other write. Skipping it
    // would let a device that has just learned of a binding stamp its next
    // edit *before* that binding, and lose to it.
    bump(datasetReg(ring).ts);
  }
  return max;
}

/** A password with a file attached, and where that password lives. */
type FileReference = { itemId: string; keyringId: string; documentId: string };

function addTo(sets: Map<string, Set<string>>, key: string, value: string): void {
  const known = sets.get(key);
  if (known) known.add(value);
  else sets.set(key, new Set([value]));
}

/** Fields a save names, on top of the ones it leaves alone. */
function over(
  current: Record<ItemField, string | undefined>,
  saved: Record<ItemField, string | undefined>,
): Record<ItemField, string | undefined> {
  const fields = { ...current };
  for (const [field, value] of Object.entries(saved)) {
    if (value !== undefined) fields[field] = value;
  }
  return fields;
}

/** An operation, and the document it has to be written to. */
type Targeted = { documentId: string; op: VaultOp };

/** Every document as it was read, and what they add up to. */
type View = {
  vault: VaultState;
  datasets: Map<string, VaultState>;
  composed: VaultState;
};

/** True when this record still has a file's bytes, not just its name. */
function holdsFile(item: ItemRecord | undefined): boolean {
  return item !== undefined && !item.deleted.value && Boolean(itemField(item, "secret:data"));
}

/** A deleted password, and enough about it to say what it was. */
export type DeletedItem = {
  item: ItemRecord;
  /** The keyring it was on, which may have been deleted too. */
  keyringId: string;
  /** The document that still has what was in it. */
  documentId: string;
  deletedAt: Hlc;
};

export type VaultSyncOptions = {
  storage: VaultStorage;
  remote: RemoteVaultStore;
  /**
   * The remote for a keyring that lives in its own document.
   *
   * Absent, or returning null, means that document has nowhere to publish
   * yet — which is the normal state for a keyring bound locally but whose
   * Drive file has not been made. Its edits stay queued in its own outbox
   * and go up when a remote appears, exactly as an offline vault's do.
   */
  remoteFor?: (documentId: string) => RemoteVaultStore | null;
  clock: Clock;
  /** How many times to re-merge and retry when another device wins the race. */
  maxConflictRetries?: number;
  /**
   * Can anybody else read this keyring?
   *
   * Decides whether a password's earlier values go with it when it moves.
   * They should follow it between keyrings of your own, and should not be
   * handed to people who were never shown them. Assumed shared when not said:
   * losing an old password is a pity, and showing one cannot be taken back.
   */
  isShared?: (keyringId: string) => boolean;
  /**
   * Is this person the only one who can open this document?
   *
   * Asked before a deleted keyring's deletions are sent to its file. If
   * somebody else uses it, sending them would delete the passwords for that
   * person too. Has to come from the file itself, not from what this device
   * remembers, and nothing is sent when it isn't answered.
   */
  aloneOn?: (documentId: string) => Promise<boolean>;
  newId?: () => string;
  now?: () => string;
};

/** A file made ready to go on a password. */
export type AttachedFile = {
  blobId: string;
  name: string;
  type: string;
  /** The bytes, as base64. */
  data: string;
  /**
   * The file's real size, not the length of its base64.
   *
   * Base64 is a third larger and rounds, so deriving the size from it told
   * somebody their 395-byte file was 396 bytes. A number on screen that is
   * almost right is worse than one that is obviously derived.
   */
  bytes: number;
};

/**
 * Orchestrates local edits and encrypted backup.
 *
 * The guarantee: once `commit` resolves, the edit is durable locally and will
 * reach the published revision, whatever happens next - a sync already in
 * flight, a lost connection, a competing device, or the process being killed.
 *
 * Three rules produce it, and all three matter:
 *
 *  1. An edit is written to durable storage and the outbox *before* commit
 *     resolves. The UI's "Saved" state is derived from that write and never
 *     from a sync result.
 *
 *  2. A sync re-applies every pending operation on top of the merged remote
 *     immediately before publishing. So an edit made *during* a sync is not
 *     merely preserved, it is actively folded into the next publish.
 *
 *  3. An operation leaves the outbox only after a revision containing it was
 *     accepted by the remote. A crash between publish and acknowledgement
 *     replays it, which is harmless because the merge is idempotent.
 */
export class VaultSync {
  readonly #storage: VaultStorage;
  readonly #remote: RemoteVaultStore;
  readonly #remoteFor: (documentId: string) => RemoteVaultStore | null;
  readonly #clock: Clock;
  readonly #maxConflictRetries: number;
  readonly #isShared: (keyringId: string) => boolean;
  readonly #aloneOn: (documentId: string) => Promise<boolean>;
  /** Documents of deleted keyrings, and whether only this person has them. */
  readonly #alone = new Map<string, boolean>();
  readonly #newId: () => string;
  readonly #now: () => string;

  #tail: Promise<unknown> = Promise.resolve();
  #syncing = false;
  #lastPublishedAt: string | null = null;
  #lastError: string | null = null;
  #pendingCount = 0;

  constructor(options: VaultSyncOptions) {
    this.#storage = options.storage;
    this.#remote = options.remote;
    this.#remoteFor =
      options.remoteFor ??
      ((documentId) => (documentId === VAULT_DOCUMENT ? options.remote : null));
    this.#clock = options.clock;
    this.#maxConflictRetries = options.maxConflictRetries ?? 5;
    this.#isShared = options.isShared ?? (() => true);
    this.#aloneOn = options.aloneOn ?? (async () => false);
    this.#newId = options.newId ?? (() => crypto.randomUUID());
    this.#now = options.now ?? (() => new Date().toISOString());
  }

  status(): SyncStatus {
    return {
      pending: this.#pendingCount,
      lastPublishedAt: this.#lastPublishedAt,
      lastError: this.#lastError,
      syncing: this.#syncing,
    };
  }

  /**
   * True only when every saved edit is in a published revision. The vault UI
   * must never claim "backed up" on anything weaker than this.
   */
  async isFullyBackedUp(): Promise<boolean> {
    const pending = await this.#storage.pending();
    this.#pendingCount = pending.length;
    return pending.length === 0 && this.#lastPublishedAt !== null;
  }

  /**
   * The vault as a person sees it: its own items plus every dataset's.
   *
   * Composed on every read rather than cached, because a cache here would be
   * one more thing that can disagree with storage, and the merge is cheap
   * beside the decryption that already happened to get the documents.
   */
  async state(): Promise<VaultState> {
    const vault = await this.#storage.readState();
    const datasets = await this.#readDatasets(vault);
    return datasets.size === 0 ? vault : composeVault(vault, datasets);
  }

  /**
   * One document's own state, without the rest of the vault composed in.
   *
   * For a caller that has to publish a document as its own thing — sharing a
   * keyring is the one — where composing would hand over every other keyring
   * as well.
   */
  documentState(documentId: string): Promise<VaultState> {
    return this.#storage.readState(documentId);
  }

  /** Every bound document this device actually holds. */
  async #readDatasets(vault: VaultState): Promise<Map<string, VaultState>> {
    const wanted = new Set(boundDatasets(vault).map((binding) => binding.datasetId));
    if (wanted.size === 0) return new Map();

    const held = new Set(await this.#storage.knownDocuments());
    const datasets = new Map<string, VaultState>();
    for (const datasetId of wanted) {
      // A keyring bound on another device arrives before its document does.
      // Skipping it shows the keyring empty rather than failing the read.
      if (held.has(datasetId)) {
        datasets.set(datasetId, await this.#storage.readState(datasetId));
      }
    }
    return datasets;
  }

  /**
   * Save one edit. Resolves only once the edit is durable, so a caller may
   * show "Saved" the moment this returns - and must not show it before.
   */
  async commit(op: VaultOp): Promise<VaultState> {
    return this.commitAll([op]);
  }

  /**
   * Save several edits as one durable write.
   *
   * Not a convenience wrapper around `commit`. Committing N edits separately
   * costs N reads and N writes of the *whole* vault — and since each write
   * re-encrypts everything and `pending()` re-reads the growing outbox, the
   * cost of deleting a keyring grew with the square of its size. Deleting 200
   * passwords meant 201 whole-vault encryptions and sixty thousand operation
   * decryptions, which is why it appeared to hang.
   *
   * The ops are folded in memory and persisted once, in one transaction, so
   * the vault is never left holding half a bulk change.
   */
  async commitAll(ops: readonly VaultOp[]): Promise<VaultState> {
    if (ops.length === 0) return this.state();
    const view = await this.#view();

    // Routed against the composed view, because deciding where an edit goes
    // needs to know which keyring an item is currently on, and for an item in
    // a shared keyring that fact lives in the dataset rather than the vault.
    const { staying, copies, removals } = this.#relocateSaves(view, ops);
    return this.#commitView(
      view,
      [
        ...staying.map((op) => ({ documentId: this.#documentFor(op, view), op })),
        ...copies,
      ],
      removals,
    );
  }

  /**
   * Every document, read once, and the vault they add up to.
   *
   * Once, because each read is a decrypt of a whole document. A write composes
   * its answer from what it produced rather than reading it back.
   */
  async #view(): Promise<View> {
    const vault = await this.#storage.readState();
    const datasets = await this.#readDatasets(vault);
    return {
      vault,
      datasets,
      composed: datasets.size === 0 ? vault : composeVault(vault, datasets),
    };
  }

  #document(view: View, documentId: string): VaultState {
    return documentId === VAULT_DOCUMENT
      ? view.vault
      : (view.datasets.get(documentId) ?? emptyVault());
  }

  /**
   * Write additions, then removals.
   *
   * That order is the only thing standing between a crash and a lost password.
   * Something that moves between documents is a copy in the one it arrives at
   * and a tombstone in the one it left. Stopping after the copy leaves it in
   * both, and the later copy is the one shown. Stopping after a tombstone
   * would have destroyed the only copy there was.
   *
   * Within each half the vault still goes last, so a binding never points at a
   * document that has not been written.
   */
  async #commitView(
    view: View,
    additions: readonly Targeted[],
    removals: readonly Targeted[],
  ): Promise<VaultState> {
    await this.#write(view, additions);
    await this.#write(view, removals);
    await this.#storage.writeClock(this.#clock.snapshot());
    await this.#refreshPending();
    return view.datasets.size === 0 ? view.vault : composeVault(view.vault, view.datasets);
  }

  /** One write per document, however many operations it is getting. */
  async #write(view: View, targeted: readonly Targeted[]): Promise<void> {
    const byDocument = new Map<string, VaultOp[]>();
    for (const { documentId, op } of targeted) {
      const group = byDocument.get(documentId);
      if (group) group.push(op);
      else byDocument.set(documentId, [op]);
    }

    const order = [...byDocument.keys()].sort().reverse();
    for (const documentId of order) {
      const group = byDocument.get(documentId)!;
      const isVault = documentId === VAULT_DOCUMENT;
      // A keyring adopted under a fresh id is stored in the shared document
      // under the id that document already uses. The composed view speaks the
      // local id; the file must not, or the owner's copy of the keyring would
      // gain a second one and this device's private id would leak into it.
      const writing = isVault ? group : group.map((op) => this.#forDataset(op, view.vault));
      let after = this.#document(view, documentId);
      for (const op of writing) after = applyOp(after, op);

      // What was stored, which has in it anything else that landed meanwhile.
      const stored =
        writing.length === 1 && isVault
          ? await this.#storage.commit(writing[0]!, after)
          : await this.#storage.commitAll(writing, after, documentId);

      if (isVault) view.vault = stored;
      else view.datasets.set(documentId, stored);
    }
  }

  /**
   * A fresh operation id and causal timestamp from this engine's clock.
   *
   * For callers that build their own operations — the KeePass import is the
   * one — so they can hand a whole batch to `commitAll`. The stamp has to come
   * from here rather than from the caller: the clock is what orders an import
   * against edits made in between, and a clock of the caller's own would not
   * be the one the engine persists.
   */
  stamp(): { opId: string; ts: Hlc } {
    return { opId: this.#newId(), ts: this.#clock.now() };
  }

  /**
   * Stamp and delete several items in one write, with their files.
   *
   * A file left behind when its password is deleted is worse than a visible
   * one: it is somebody's scanned passport, still in the vault and still in
   * the backup, with nothing on any screen to remind them it is there. It is
   * purged rather than tombstoned for the same reason `item.purge` exists —
   * in a password manager, deleted has to mean the bytes go.
   *
   * A file referenced by a password that is *not* being deleted survives.
   * Blobs are content-addressed, so the same file attached twice is stored
   * once, and deleting one of the two must not empty the other.
   */
  async deleteItems(itemIds: readonly string[]): Promise<VaultState> {
    const view = await this.#view();
    const { copies, removals } = this.#deletion(view, itemIds);
    return this.#commitView(view, copies, removals);
  }

  /**
   * Deleting these items, and emptying whatever files only they were holding.
   *
   * Shared by deleting one password, several, and a whole keyring, because the
   * rule has to be the same in all three: a file left behind when its password
   * goes is somebody's scanned passport, still in the vault and still in the
   * backup, with nothing on any screen to remind them it is there.
   *
   * A file is purged rather than tombstoned, for the reason `item.purge`
   * exists — in a password manager, deleted has to mean the bytes go. The
   * passwords themselves are only tombstoned, because their superseded values
   * are the undo window and a password is small.
   */
  #deletion(
    view: View,
    itemIds: readonly string[],
  ): { copies: Targeted[]; removals: Targeted[] } {
    const doomed = new Set(itemIds);
    const removals: Targeted[] = [];
    const orphans = new Map<string, Set<string>>();
    for (const itemId of itemIds) {
      const item = view.composed.items[itemId];
      const home = this.#homeOf(view, itemId);
      if (item) {
        const files = attachmentsOf(item).map(({ blobId }) => blobId);
        if (isBlobItem(item)) files.push(itemId);
        for (const blobId of files) addTo(orphans, home, blobId);
      }
      if (item && isBlobItem(item)) continue;
      removals.push({
        documentId: home,
        op: {
          kind: "item.delete" as const,
          opId: this.#newId(),
          ts: this.#clock.now(),
          itemId,
        },
      });
    }
    const files = this.#releaseFiles(view, orphans, doomed);
    return { copies: files.copies, removals: [...removals, ...files.removals] };
  }

  /**
   * The document whose copy of an item is the one on screen.
   *
   * Usually its keyring's. The exception is something deleted before its
   * keyring was given a document: that was never carried across, so the vault
   * still has it and the vault is where it has to be changed.
   */
  #homeOf(view: View, itemId: string): string {
    const documentId =
      datasetForItem(view.composed, view.composed.items[itemId]?.keyring.value) ?? VAULT_DOCUMENT;
    if (
      documentId !== VAULT_DOCUMENT &&
      view.datasets.has(documentId) &&
      !itemsOf(this.#document(view, documentId))[itemId] &&
      itemsOf(view.vault)[itemId]
    ) {
      return VAULT_DOCUMENT;
    }
    return documentId;
  }

  /** Who refers to each file: the password, its keyring, and its document. */
  #fileReferences(view: View): Map<string, FileReference[]> {
    const references = new Map<string, FileReference[]>();
    for (const item of liveItems(view.composed)) {
      const files = attachmentsOf(item);
      if (files.length === 0) continue;
      const reference = {
        itemId: item.id,
        keyringId: item.keyring.value,
        documentId: this.#homeOf(view, item.id),
      };
      for (const { blobId } of files) {
        const known = references.get(blobId);
        if (known) known.push(reference);
        else references.set(blobId, [reference]);
      }
    }
    return references;
  }

  /**
   * Empty the files these passwords were holding, document by document.
   *
   * The question is asked of each document separately. A file is stored once
   * per document that needs it, and "somebody still has this attached" is only
   * a reason to keep the copy *they* read. Asking it of the whole vault kept a
   * scan in a shared keyring after it had been taken off there, because a
   * private password happened to have the same one.
   *
   * Earlier versions could leave a password's file in a document it had moved
   * out of. If the bytes about to go are the only ones such a password has, it
   * is given its own copy first.
   */
  #releaseFiles(
    view: View,
    orphans: ReadonlyMap<string, ReadonlySet<string>>,
    leaving: ReadonlySet<string>,
  ): { copies: Targeted[]; removals: Targeted[] } {
    const copies: Targeted[] = [];
    const removals: Targeted[] = [];
    if (orphans.size === 0) return { copies, removals };
    const references = this.#fileReferences(view);
    for (const [documentId, blobIds] of orphans) {
      for (const blobId of blobIds) {
        const others = (references.get(blobId) ?? []).filter(({ itemId }) => !leaving.has(itemId));
        if (others.some((other) => other.documentId === documentId)) continue;
        const held = itemsOf(this.#document(view, documentId))[blobId];
        if (!held) continue;
        // Stamped before any copy, so that a version of Keyweb which merges
        // the two still ends up with the bytes.
        removals.push({ documentId, op: this.#purge(blobId) });
        if (!holdsFile(held)) continue;
        for (const other of others) {
          if (holdsFile(itemsOf(this.#document(view, other.documentId))[blobId])) continue;
          copies.push({ documentId: other.documentId, op: this.#copy(held, other.keyringId) });
        }
      }
    }
    return { copies, removals };
  }

  /**
   * Put files back beside the passwords they belong to.
   *
   * Moving a password used to leave its files in the keyring it came from,
   * still readable by everybody on that keyring and unreadable by the people
   * it had moved to. Those files are still where they were left, so this finds
   * them. Cheap when there is nothing to do, which is every time but the
   * first, and it says whether it changed anything.
   *
   * Nothing is touched while a document this vault expects has not arrived:
   * a file that looks unwanted may be what a password in there is using.
   */
  async repairFiles(readOnlyKeyrings: ReadonlySet<string> = new Set()): Promise<boolean> {
    const view = await this.#view();
    const bound = boundDatasets(view.vault);
    if (bound.some(({ datasetId }) => !view.datasets.has(datasetId))) return false;
    const fixed = new Set(
      bound.filter(({ keyringId }) => readOnlyKeyrings.has(keyringId)).map((b) => b.datasetId),
    );

    const copies: Targeted[] = [];
    const removals: Targeted[] = [];
    for (const [blobId, references] of this.#fileReferences(view)) {
      const wanted = new Map(references.map((ref) => [ref.documentId, ref.keyringId]));
      const holding = [VAULT_DOCUMENT, ...view.datasets.keys()].filter((documentId) =>
        holdsFile(itemsOf(this.#document(view, documentId))[blobId]),
      );
      const source = holding[0];
      if (source === undefined) continue;
      const missing = [...wanted].filter(([documentId]) => !holding.includes(documentId));
      // If one of them cannot be given its copy, the stray one is all it has.
      if (missing.some(([documentId]) => fixed.has(documentId))) continue;
      for (const documentId of holding) {
        if (wanted.has(documentId) || fixed.has(documentId)) continue;
        removals.push({ documentId, op: this.#purge(blobId) });
      }
      const held = itemsOf(this.#document(view, source))[blobId]!;
      for (const [documentId, keyringId] of missing) {
        copies.push({ documentId, op: this.#copy(held, keyringId) });
      }
    }
    if (copies.length === 0 && removals.length === 0) return false;
    await this.#commitView(view, copies, removals);
    return true;
  }

  /**
   * Stamp and move several items in one write.
   *
   * A move within one document is just a change of keyring. A move that leaves
   * one document for another cannot be, for the reason `#relocation` explains:
   * the item would stay behind in the document it left. That matters most in
   * the direction people care about — dragging a password *out* of a shared
   * keyring has to actually take it away from the people it was shared with,
   * not merely stop showing it here.
   */
  async moveItems(itemIds: readonly string[], keyringId: string): Promise<VaultState> {
    const view = await this.#view();
    const { copies, removals } = this.#relocate(
      view,
      itemIds.map((itemId) => ({ itemId, keyringId })),
    );
    return this.#commitView(view, copies, removals);
  }

  /**
   * Everything it takes to put these passwords on these keyrings.
   *
   * Their files are found here rather than asked for. No screen lists a file
   * beside the passwords, so nobody ever selected one, and every move left
   * them behind.
   */
  #relocate(
    view: View,
    moves: readonly {
      itemId: string;
      keyringId: string;
      /** The save that prompted this, whose fields go on top of what is there. */
      save?: Extract<VaultOp, { kind: "item.put" }>;
    }[],
  ): { copies: Targeted[]; removals: Targeted[] } {
    const orphans = new Map<string, Set<string>>();
    const steps = moves.flatMap((move) => {
      const item = view.composed.items[move.itemId];
      // Moving something deleted would bring it back, since the copy is a save.
      if (!item || item.deleted.value) return [];
      const source = this.#homeOf(view, item.id);
      const destination = datasetForItem(view.composed, move.keyringId) ?? VAULT_DOCUMENT;
      const files = isBlobItem(item) ? [item.id] : attachmentsOf(item).map((file) => file.blobId);
      if (source !== destination) for (const blobId of files) addTo(orphans, source, blobId);
      return [{ ...move, item, source, destination, files }];
    });

    // Before any copy is stamped. The purge has to be the earlier of the two
    // for a device still running a version that merges them field by field.
    const released = this.#releaseFiles(view, orphans, new Set(moves.map((m) => m.itemId)));
    const copies = [...released.copies];
    const removals = [...released.removals];
    const arriving = new Set<string>();

    for (const { itemId, keyringId, save, item, source, destination, files } of steps) {
      if (source === destination) {
        copies.push({
          documentId: destination,
          op: {
            kind: "item.move",
            opId: this.#newId(),
            ts: this.#clock.now(),
            itemId,
            keyringId,
          },
        });
      } else if (!isBlobItem(item)) {
        // Stamped first and written second. See #relocation for the stamp,
        // and #commitView for the write.
        removals.push({ documentId: source, op: this.#purge(itemId) });
        if (!this.#isShared(keyringId)) {
          for (const op of this.#earlierValues(item, keyringId)) {
            copies.push({ documentId: destination, op });
          }
        }
        const copy = this.#copy(item, keyringId);
        copies.push({
          documentId: destination,
          op: save ? { ...copy, opId: save.opId, fields: over(copy.fields, save.fields) } : copy,
        });
      }

      for (const blobId of files) {
        const key = `${destination} ${blobId}`;
        if (arriving.has(key)) continue;
        const there = itemsOf(this.#document(view, destination))[blobId];
        if (holdsFile(there) && source !== destination) continue;
        const held = [this.#document(view, source).items[blobId], view.composed.items[blobId]].find(
          holdsFile,
        );
        if (!held || (source === destination && isBlobItem(item))) continue;
        arriving.add(key);
        copies.push({
          documentId: destination,
          op:
            source === destination && there
              ? {
                  kind: "item.move",
                  opId: this.#newId(),
                  ts: this.#clock.now(),
                  itemId: blobId,
                  keyringId,
                }
              : this.#copy(held, keyringId),
        });
      }
    }

    return { copies, removals };
  }

  /**
   * Saves that name a different keyring from the one the password is on.
   *
   * The edit form has a keyring picker, so this is a move somebody made while
   * changing something else. Written as an ordinary save it lands in the new
   * document and says nothing to the old one, which goes on holding the
   * password for whoever could read it there.
   */
  #relocateSaves(
    view: View,
    ops: readonly VaultOp[],
  ): { staying: VaultOp[]; copies: Targeted[]; removals: Targeted[] } {
    const moving = new Map<string, Extract<VaultOp, { kind: "item.put" }>>();
    for (const op of ops) {
      if (op.kind !== "item.put") continue;
      const item = view.composed.items[op.itemId];
      // A file is stored wherever it is wanted, so saving one is never a move.
      if (!item || item.deleted.value || isBlobItem(item)) continue;
      const destination = datasetForItem(view.composed, op.keyringId) ?? VAULT_DOCUMENT;
      if (destination === this.#homeOf(view, op.itemId)) continue;
      const known = moving.get(op.itemId);
      if (!known || op.ts > known.ts) moving.set(op.itemId, op);
    }
    if (moving.size === 0) return { staying: [...ops], copies: [], removals: [] };
    const replaced = new Set([...moving.values()].map((op) => op.opId));
    const { copies, removals } = this.#relocate(
      view,
      [...moving.values()].map((save) => ({
        itemId: save.itemId,
        keyringId: save.keyringId,
        save,
      })),
    );
    return { staying: ops.filter((op) => !replaced.has(op.opId)), copies, removals };
  }

  /**
   * Delete a keyring and the passwords in it, as one write.
   *
   * The items go first in the op order, so a reader replaying the outbox sees
   * them deleted in their own right rather than merely orphaned by a keyring
   * that vanished.
   */
  async deleteKeyringWithItems(keyringId: string): Promise<VaultState> {
    const view = await this.#view();
    // Files too: a keyring's attachments are items on it, and leaving them
    // would keep somebody's scanned passport in the vault after they deleted
    // the folder they put it in.
    const doomed = liveItems(view.composed).filter((item) => item.keyring.value === keyringId);
    const { copies, removals } = this.#deletion(view, doomed.map((item) => item.id));
    return this.#commitView(view, copies, [
      ...removals,
      {
        documentId: VAULT_DOCUMENT,
        op: { kind: "keyring.delete", opId: this.#newId(), ts: this.#clock.now(), keyringId },
      },
    ]);
  }

  /**
   * The two operations that carry one password from one document to another.
   *
   * A CRDT cannot forget. Merging never removes anything, so an item simply
   * left out of a document's next state comes straight back the moment that
   * document is joined with a revision that still has it — which is what made
   * the first attempt at this silently republish every password it had just
   * moved out. The only way to say "not here any more" is to say it in the
   * language the merge understands: a tombstone.
   *
   * So a relocation is a tombstone in the document it leaves and a full copy
   * in the document it arrives in, and the copy is stamped **after** the
   * tombstone. That ordering is what makes the pair survive being merged in
   * either order on any device: wherever the two meet, the live copy is the
   * later write and wins.
   *
   * The copy does not include the history, because a keyring somebody else can
   * read would be handing them superseded passwords they were never shown.
   * `#earlierValues` carries it separately when that is not so.
   */
  #relocation(item: ItemRecord, keyringId: string): [VaultOp, VaultOp] {
    return [this.#purge(item.id), this.#copy(item, keyringId)];
  }

  #purge(itemId: string): Extract<VaultOp, { kind: "item.purge" }> {
    return { kind: "item.purge", opId: this.#newId(), ts: this.#clock.now(), itemId };
  }

  /**
   * A password's superseded values, as the saves they originally were.
   *
   * No operation says "here is some history", and none is needed: replaying an
   * old save before the current one leaves exactly the record that editing it
   * here all along would have. The KeePass import does the same.
   */
  #earlierValues(item: ItemRecord, keyringId: string): VaultOp[] {
    return historyOf(item)
      .filter((entry) => entry.value !== "")
      .sort((a, b) => (a.ts < b.ts ? -1 : a.ts > b.ts ? 1 : 0))
      .map((entry) => ({
        kind: "item.put" as const,
        opId: this.#newId(),
        ts: entry.ts,
        itemId: item.id,
        keyringId,
        fields: { [entry.field]: entry.value },
      }));
  }

  #copy(item: ItemRecord, keyringId: string): Extract<VaultOp, { kind: "item.put" }> {
    const fields: Record<ItemField, string | undefined> = {};
    for (const [field, value] of Object.entries(fieldsOf(item))) fields[field] = value.value;
    return {
      kind: "item.put",
      opId: this.#newId(),
      ts: this.#clock.now(),
      itemId: item.id,
      keyringId,
      fields,
    };
  }

  /**
   * Everything live on a keyring, files included.
   *
   * `visibleItems` would be wrong here: it hides the files attached to
   * passwords, and moving a keyring without them would leave them behind in
   * the document it came from — orphaned, and still readable by whoever holds
   * that document.
   */
  #itemsOn(composed: VaultState, keyringId: string): ItemRecord[] {
    const there = liveItems(composed).filter((item) => item.keyring.value === keyringId);
    // A file attached on two keyrings is one record that names only one of
    // them, so the other has to ask for it.
    const ids = new Set(there.map((item) => item.id));
    for (const { blobId } of there.flatMap(attachmentsOf)) {
      const file = composed.items[blobId];
      if (ids.has(blobId) || !holdsFile(file)) continue;
      ids.add(blobId);
      there.push(file!);
    }
    return there;
  }

  /**
   * Move a keyring's passwords into their own document, so it can be shared.
   *
   * Two writes, and the dataset is written first. In between, the passwords
   * exist in both documents — harmless, because the tombstone that removes
   * them from the vault is the *second* write, and until it lands the vault
   * still holds the originals. The other order would delete them from the
   * vault before anything else held them.
   *
   * Nothing here encrypts, uploads, or talks to anyone. Binding is the local
   * rearrangement only; a bound keyring with no remote yet simply queues, and
   * sharing it with a person is a separate step.
   */
  async bindKeyring(
    keyringId: string,
    datasetId: string,
    sourceKeyringId?: string,
    /**
     * Bring earlier values too, for a document only its owner can read.
     *
     * Every keyring is given a document of its own, so without this the first
     * backup threw away every previous password in the vault, including the
     * ones an import had just carried over from KeePass.
     */
    { keepHistory = false }: { keepHistory?: boolean } = {},
  ): Promise<VaultState> {
    if (!datasetId) throw new Error("A shared keyring needs a document to live in.");
    const vault = await this.#storage.readState();
    const datasets = await this.#readDatasets(vault);
    const composed = datasets.size === 0 ? vault : composeVault(vault, datasets);

    const keyring = composed.keyrings[keyringId];
    if (!keyring) throw new Error("That keyring doesn't exist.");
    const already = datasetOf(keyring);
    if (already === datasetId) return composed;
    if (already) throw new Error("That keyring already lives in its own document.");

    // An adopted share is filed locally under a fresh id and in the shared
    // document under the id that document already has. Writing the local id
    // into that document would publish a second keyring beside the owner's.
    const alias = sourceKeyringId && sourceKeyringId !== keyringId ? sourceKeyringId : null;
    const moving = this.#itemsOn(composed, keyringId);
    const relocations = moving.map((item) => this.#relocation(item, alias ?? keyringId));
    // A file another keyring in the vault still has attached stays there too.
    const leaving = new Set(moving.map((item) => item.id));
    const stillWanted = new Set(
      liveItems(vault)
        .filter((item) => !leaving.has(item.id))
        .flatMap(attachmentsOf)
        .map(({ blobId }) => blobId),
    );

    // Read rather than taken from the composed map, which only holds documents
    // that are *already* bound. This one is not, and a document that has just
    // been pulled down — a keyring somebody else shared — would otherwise be
    // overwritten with an empty one.
    const base = await this.#storage.readState(datasetId);

    // The name is written into the dataset only when the dataset does not
    // already agree with it. Writing it unconditionally would queue an
    // operation a *reader* has no right to publish, and their status line
    // would say "1 change still to back up" for as long as they kept the
    // keyring. An alias skips this entirely: the shared document already has
    // its keyring, under the source id, and a reader must not rename it.
    const named = base.keyrings[alias ?? keyringId];
    const renames: VaultOp[] =
      alias || named?.name.value === keyring.name.value
        ? []
        : [
            {
              kind: "keyring.put",
              opId: this.#newId(),
              ts: this.#clock.now(),
              keyringId,
              name: keyring.name.value,
            },
          ];
    const earlier = keepHistory
      ? moving
          .filter((item) => !isBlobItem(item))
          .flatMap((item) => this.#earlierValues(item, alias ?? keyringId))
      : [];
    const datasetOps: VaultOp[] = [...renames, ...earlier, ...relocations.map(([, put]) => put)];
    const dataset =
      datasetOps.length > 0
        ? await this.#storage.commitAll(datasetOps, applyOps(base, datasetOps), datasetId)
        : base;

    const vaultOps: VaultOp[] = [
      ...relocations
        .map(([tombstone]) => tombstone)
        .filter((op) => op.kind !== "item.purge" || !stillWanted.has(op.itemId)),
      {
        kind: "keyring.bind",
        opId: this.#newId(),
        ts: this.#clock.now(),
        keyringId,
        datasetId,
        ...(alias ? { sourceKeyringId: alias } : {}),
      },
    ];
    const remaining = await this.#storage.commitAll(
      vaultOps,
      applyOps(vault, vaultOps),
      VAULT_DOCUMENT,
    );

    datasets.set(datasetId, dataset);
    await this.#storage.writeClock(this.#clock.snapshot());
    await this.#refreshPending();
    return composeVault(remaining, datasets);
  }

  /**
   * Leave only what is on the list in documents somebody new is about to read.
   *
   * Every keyring has a document of its own, and it keeps what each password
   * used to be and the ones that were deleted, so that a mistake can be undone.
   * Sharing the keyring handed all of that over as well: a password changed
   * *because* somebody knew it came with the one it replaced.
   *
   * Gone for whoever is on the keyring already too, since it is one document
   * and there is no keeping something in it from only some of its readers.
   */
  async forgetEarlier(datasetIds: readonly string[]): Promise<void> {
    for (const datasetId of datasetIds) {
      const document = await this.#storage.readState(datasetId);
      const ops: VaultOp[] = [];
      for (const item of Object.values(itemsOf(document))) {
        if (isEmptied(item)) continue;
        if (item.deleted.value) {
          ops.push(this.#purge(item.id));
          continue;
        }
        const fields = fieldsOf(item);
        const upTo: Record<ItemField, Hlc> = {};
        for (const { field } of historyOf(item)) {
          const current = fields[field];
          if (current) upTo[field] = current.ts;
        }
        if (Object.keys(upTo).length === 0) continue;
        ops.push({
          kind: "item.forget",
          opId: this.#newId(),
          ts: this.#clock.now(),
          itemId: item.id,
          upTo,
        });
      }
      if (ops.length > 0) {
        await this.#storage.commitAll(ops, applyOps(document, ops), datasetId);
      }
    }
    await this.#storage.writeClock(this.#clock.snapshot());
    await this.#refreshPending();
  }

  /**
   * Take a document's remote state in, for one that has just become readable.
   *
   * A keyring somebody shared exists in Drive before it exists here. This is
   * how its contents arrive before there is any binding pointing at them — a
   * join, in other words, not an assignment, so a document already holding
   * something keeps it.
   */
  adoptDocument(documentId: string, state: VaultState): Promise<VaultState> {
    return this.#storage.applyRemote(state, documentId);
  }

  /**
   * Bring a keyring's passwords home and stop treating it as shared.
   *
   * For the owner un-sharing something of their own. Deliberately *not*
   * symmetric with binding: the vault takes copies, and the shared document is
   * left exactly as it is rather than tombstoned. Tombstoning it would empty
   * the file out from under anyone still holding a grant, and un-sharing is
   * meant to stop new reading, not to reach into what somebody already has.
   *
   * Because the document keeps its contents, re-sharing this keyring must mint
   * a fresh dataset id. Re-binding to the old one would resurrect whatever it
   * still holds — including passwords deleted in the meantime.
   */
  async unbindKeyring(keyringId: string): Promise<VaultState> {
    const vault = await this.#storage.readState();
    const datasets = await this.#readDatasets(vault);
    const composed = datasets.size === 0 ? vault : composeVault(vault, datasets);

    const datasetId = datasetOf(composed.keyrings[keyringId]);
    if (!datasetId) return composed;

    const returning = this.#itemsOn(composed, keyringId);
    const ops: VaultOp[] = [
      ...returning.map((item) => this.#copy(item, keyringId)),
      {
        kind: "keyring.put",
        opId: this.#newId(),
        ts: this.#clock.now(),
        keyringId,
        name: composed.keyrings[keyringId]?.name.value ?? "",
      },
      {
        kind: "keyring.bind",
        opId: this.#newId(),
        ts: this.#clock.now(),
        keyringId,
        datasetId: "",
      },
    ];

    const returned = await this.#storage.commitAll(ops, applyOps(vault, ops), VAULT_DOCUMENT);

    datasets.delete(datasetId);
    await this.#storage.writeClock(this.#clock.snapshot());
    await this.#refreshPending();
    return datasets.size === 0 ? returned : composeVault(returned, datasets);
  }

  /**
   * Stop carrying a keyring somebody else shared.
   *
   * Deliberately not `deleteKeyringWithItems`. The passwords belong to the
   * person who shared them, and deleting them here would delete them for
   * everybody — the tombstones would publish straight back into the shared
   * document. So the keyring is tombstoned in *this* vault only, which the
   * routing rules guarantee stays local, and the binding is cleared so the
   * document stops syncing.
   *
   * What it cannot do is take back what was already read. Leaving is the app
   * forgetting a keyring, not the passwords becoming unseen.
   */
  async leaveKeyring(keyringId: string): Promise<VaultState> {
    const vault = await this.#storage.readState();
    const datasetId = datasetOf(vault.keyrings[keyringId]);

    const ops: VaultOp[] = [
      {
        kind: "keyring.bind",
        opId: this.#newId(),
        ts: this.#clock.now(),
        keyringId,
        datasetId: "",
      },
      {
        kind: "keyring.delete",
        opId: this.#newId(),
        ts: this.#clock.now(),
        keyringId,
      },
    ];

    await this.#storage.commitAll(ops, applyOps(vault, ops), VAULT_DOCUMENT);

    // The local copy goes too. Leaving it would mean "remove it from my vault"
    // left every password in it sitting on the device — listed nowhere, which
    // is worse than visible, because nothing would ever prompt anyone to
    // remove it. Second, and after the vault write: a crash in between leaves
    // a document nothing points at, which the next leave clears, rather than
    // a binding pointing at a document that is gone.
    if (datasetId) {
      await this.#storage.forgetDocument(datasetId);
    }

    await this.#storage.writeClock(this.#clock.snapshot());
    await this.#refreshPending();
    return this.state();
  }

  // ---- Edit helpers: build a stamped operation and commit it. ----

  putItem(input: {
    itemId?: string;
    keyringId: string;
    fields: Record<ItemField, string | undefined>;
  }): Promise<VaultState> {
    return this.commit({
      kind: "item.put",
      opId: this.#newId(),
      ts: this.#clock.now(),
      itemId: input.itemId ?? this.#newId(),
      keyringId: input.keyringId,
      fields: input.fields,
    });
  }

  /** One password, and any file that was only attached to it. */
  deleteItem(itemId: string): Promise<VaultState> {
    return this.deleteItems([itemId]);
  }

  /**
   * Attach a file to a password.
   *
   * The bytes become an item of their own on the same keyring, so they are
   * encrypted, merged, shared and deleted by the machinery that already
   * exists — and the password gains one field pointing at them.
   *
   * `blobId` is content-derived and supplied by the caller, because hashing is
   * the one part of this that is platform-specific and vault-core deliberately
   * touches no crypto. Content-addressing is what makes the same file attached
   * to two passwords cost one copy, and what makes two devices attaching the
   * same file converge instead of duplicating it.
   */
  attachFile(input: { itemId: string; keyringId: string } & AttachedFile): Promise<VaultState> {
    return this.saveItem({ ...input, fields: {}, files: [input] });
  }

  /**
   * One password and the files being added to it, in one write.
   *
   * Together, so a crash cannot leave a password naming a file that was never
   * stored, or a file nothing names. The pointers go in the password's own
   * operation rather than a second one, because a save can also move the
   * password to another keyring and only one operation should decide where.
   */
  saveItem(input: {
    itemId: string;
    keyringId: string;
    fields: Record<ItemField, string | undefined>;
    files?: readonly AttachedFile[];
    /** Anything that has to be written ahead of it, such as its keyring. */
    first?: readonly VaultOp[];
  }): Promise<VaultState> {
    const files = input.files ?? [];
    return this.commitAll([
      ...(input.first ?? []),
      ...files.map(
        (file): VaultOp => ({
          kind: "item.put",
          opId: this.#newId(),
          ts: this.#clock.now(),
          itemId: file.blobId,
          keyringId: input.keyringId,
          fields: {
            kind: BLOB_KIND,
            name: file.name,
            type: file.type,
            size: String(file.bytes),
            // Prefixed so it is masked, never rendered, and never logged.
            "secret:data": file.data,
          },
        }),
      ),
      {
        kind: "item.put",
        opId: this.#newId(),
        ts: this.#clock.now(),
        itemId: input.itemId,
        keyringId: input.keyringId,
        fields: {
          ...input.fields,
          ...Object.fromEntries(files.map((file) => [attachmentField(file.blobId), file.name])),
        },
      },
    ]);
  }

  /**
   * Take a file off a password, and out of the vault if nothing else wants it.
   *
   * Purged rather than tombstoned, so the bytes actually go. Kept when another
   * password still references the same content, which content-addressing makes
   * possible to know.
   */
  async removeAttachment(itemId: string, blobId: string): Promise<VaultState> {
    const view = await this.#view();
    const home = this.#homeOf(view, itemId);
    const files = this.#releaseFiles(
      view,
      new Map([[home, new Set([blobId])]]),
      new Set([itemId]),
    );
    return this.#commitView(view, files.copies, [
      {
        documentId: home,
        op: {
          kind: "item.put",
          opId: this.#newId(),
          ts: this.#clock.now(),
          itemId,
          keyringId: view.composed.items[itemId]?.keyring.value ?? "",
          // Emptied rather than removed: a CRDT has no way to say "this field
          // is gone" except by writing a later value, and empty is what the
          // readers already treat as no attachment.
          fields: { [attachmentField(blobId)]: "" },
        },
      },
      ...files.removals,
    ]);
  }

  restoreItem(itemId: string): Promise<VaultState> {
    return this.commit({
      kind: "item.restore",
      opId: this.#newId(),
      ts: this.#clock.now(),
      itemId,
    });
  }

  /**
   * Deleted passwords that can still be brought back, latest first.
   *
   * Including those that went with their keyring. Their document is no longer
   * part of the vault, so they are in nothing `state` returns.
   */
  async deleted(): Promise<DeletedItem[]> {
    return (await this.#deletedView()).found;
  }

  async #deletedView(): Promise<{ view: View; left: Set<string>; found: DeletedItem[] }> {
    const view = await this.#view();
    const left = await this.#heldDeletedDatasets(view.vault);
    for (const { datasetId } of left) {
      view.datasets.set(datasetId, await this.#storage.readState(datasetId));
    }
    const found = new Map<string, DeletedItem>();
    for (const item of deletedItems(view.composed)) {
      const documentId = this.#homeOf(view, item.id);
      found.set(item.id, {
        item,
        keyringId: item.keyring.value,
        documentId,
        deletedAt: item.deleted.ts,
      });
    }
    for (const { keyringId, datasetId } of left) {
      for (const item of Object.values(itemsOf(this.#document(view, datasetId)))) {
        const shown = view.composed.items[item.id];
        if (isBlobItem(item) || isEmptied(item) || (shown && !shown.deleted.value)) continue;
        // On a device that only heard about the keyring, they went when it did.
        const deletedAt = (item.deleted.value ? item : view.vault.keyrings[keyringId]!).deleted.ts;
        const known = found.get(item.id);
        if (known && known.deletedAt >= deletedAt) continue;
        found.set(item.id, { item, keyringId, documentId: datasetId, deletedAt });
      }
    }
    return {
      view,
      left: new Set(left.map(({ datasetId }) => datasetId)),
      found: [...found.values()].sort((a, b) => (a.deletedAt < b.deletedAt ? 1 : -1)),
    };
  }

  /**
   * Bring a deleted password back, onto this keyring.
   *
   * Its files usually don't come with it: deleting takes the bytes. The names
   * of those are taken off too, or each would sit there for good saying it was
   * still arriving from another device.
   */
  async bringBack(itemId: string, keyringId: string): Promise<VaultState> {
    const { view, left, found } = await this.#deletedView();
    const entry = found.find(({ item }) => item.id === itemId);
    if (!entry) return view.composed;
    const { item, documentId: source } = entry;
    const destination = datasetForItem(view.composed, keyringId) ?? VAULT_DOCUMENT;
    const moving = source !== destination;

    const removals: Targeted[] = moving
      ? [
          { documentId: source, op: this.#purge(itemId) },
          ...(left.has(source) ? this.#purgeFiles(view, source, new Set([itemId])) : []),
        ]
      : [];
    const copies: Targeted[] = [];
    const missing: Record<ItemField, string> = {};
    for (const { blobId } of attachmentsOf(item)) {
      const there = itemsOf(this.#document(view, destination))[blobId];
      const records = [there, view.composed.items[blobId], itemsOf(this.#document(view, source))[blobId]];
      const held = records.find(holdsFile);
      if (!held) {
        // Never seen here at all is different: it may yet turn up.
        if (records.some(Boolean)) missing[attachmentField(blobId)] = "";
      } else if (held !== there) {
        copies.push({ documentId: destination, op: this.#copy(held, keyringId) });
      }
    }
    if (moving && !this.#isShared(keyringId)) {
      for (const op of this.#earlierValues(item, keyringId)) {
        copies.push({ documentId: destination, op });
      }
    }
    const copy = this.#copy(item, keyringId);
    copies.push({
      documentId: destination,
      op: { ...copy, fields: moving ? { ...copy.fields, ...missing } : missing },
    });
    return this.#commitView(view, copies, removals);
  }

  /** Empty deleted passwords for good, here and in the backup. */
  async forgetItems(itemIds: readonly string[]): Promise<VaultState> {
    const { view, left, found } = await this.#deletedView();
    const going = new Set(itemIds);
    const removals: Targeted[] = [];
    for (const { item, documentId } of found) {
      if (!going.has(item.id)) continue;
      const holding = [...left].filter((id) => {
        const record = itemsOf(this.#document(view, id))[item.id];
        return record !== undefined && !isEmptied(record);
      });
      for (const id of new Set([documentId, ...holding])) {
        removals.push({ documentId: id, op: this.#purge(item.id) });
      }
    }
    for (const documentId of left) removals.push(...this.#purgeFiles(view, documentId, going));
    return this.#commitView(view, [], removals);
  }

  /** The files in a deleted keyring's document that only these were holding. */
  #purgeFiles(view: View, documentId: string, leaving: ReadonlySet<string>): Targeted[] {
    const items = itemsOf(this.#document(view, documentId));
    const wanted = new Set<string>();
    const going = new Set<string>();
    for (const item of Object.values(items)) {
      for (const { blobId } of attachmentsOf(item)) {
        (leaving.has(item.id) ? going : wanted).add(blobId);
      }
    }
    return [...going]
      .filter((blobId) => !wanted.has(blobId) && holdsFile(items[blobId]))
      .map((blobId) => ({ documentId, op: this.#purge(blobId) }));
  }

  /** One password to another keyring, crossing documents if it has to. */
  moveItem(itemId: string, keyringId: string): Promise<VaultState> {
    return this.moveItems([itemId], keyringId);
  }

  putKeyring(input: { keyringId?: string; name: string }): Promise<VaultState> {
    return this.commit({
      kind: "keyring.put",
      opId: this.#newId(),
      ts: this.#clock.now(),
      keyringId: input.keyringId ?? this.#newId(),
      name: input.name,
    });
  }

  /**
   * Somewhere to put things, for a vault that has no keyring.
   *
   * Dated before everything, because on a new device it is made before the
   * device has seen the account's backup. Dated now, it was the latest word on
   * a keyring every vault has, and joining the backup put its name back to
   * "Just mine" on every device.
   *
   * A new id when that one was deleted, because deleting is for good: putting
   * the same keyring again left a vault with nowhere to save anything.
   */
  async ensureSomewhere(): Promise<VaultState> {
    const current = await this.state();
    if (liveKeyrings(current).length > 0) return current;
    if (current.keyrings[FIRST_KEYRING]) return this.putKeyring({ name: "Just mine" });
    return this.commit({
      kind: "keyring.put",
      opId: this.#newId(),
      ts: FIRST_KEYRING_TS,
      keyringId: FIRST_KEYRING,
      name: "Just mine",
    });
  }

  /**
   * Keyrings on the list whose passwords have never reached this device.
   *
   * The list says a keyring exists and its own file says what is in it, so one
   * can arrive without the other. It then looks like an empty keyring, which is
   * the one thing it must not be mistaken for.
   */
  async notArrived(): Promise<string[]> {
    const vault = await this.#storage.readState();
    const waiting: string[] = [];
    for (const { keyringId, datasetId } of boundDatasets(vault)) {
      const held = await this.#storage.readState(datasetId);
      if (Object.keys(held.keyrings).length === 0 && Object.keys(held.items).length === 0) {
        waiting.push(keyringId);
      }
    }
    return waiting;
  }

  deleteKeyring(keyringId: string): Promise<VaultState> {
    return this.commit({
      kind: "keyring.delete",
      opId: this.#newId(),
      ts: this.#clock.now(),
      keyringId,
    });
  }

  /** Serialize syncs so two never publish from the same base. */
  sync(): Promise<SyncOutcome> {
    const run = this.#tail.then(
      () => this.#syncNow(),
      () => this.#syncNow(),
    );
    this.#tail = run.then(
      () => undefined,
      () => undefined,
    );
    return run;
  }

  /**
   * Sync the vault, then every keyring that lives in its own document.
   *
   * The vault goes first and its result is what the caller sees, because the
   * vault is what says which datasets exist — syncing them first would use
   * this device's idea of the bindings rather than the agreed one.
   *
   * A dataset that fails does not fail the whole sync. One shared keyring
   * whose file has been revoked or moved must not stop the rest of someone's
   * passwords from backing up; the failure is reported through the status
   * line, which already knows how to say that something is not backed up.
   */
  async #syncNow(): Promise<SyncOutcome> {
    const outcome = await this.#syncDocument(VAULT_DOCUMENT, this.#remote);

    const vault = await this.#storage.readState();
    for (const { datasetId } of boundDatasets(vault)) {
      const remote = this.#remoteFor(datasetId);
      if (!remote) continue;
      try {
        await this.#syncDocument(datasetId, remote);
      } catch {
        // Already recorded in #lastError by the document's own run.
      }
    }
    await this.#syncDeletedKeyrings(vault);
    return { ...outcome, pending: await this.#refreshPending() };
  }

  /**
   * Send a deleted keyring's deletions to the file it had.
   *
   * Only until there is nothing left in it, and only when nobody else can open
   * it. Failing is quiet: the work stays queued, and the count says so.
   */
  async #syncDeletedKeyrings(vault: VaultState): Promise<void> {
    for (const { datasetId } of await this.#heldDeletedDatasets(vault)) {
      const remote = this.#remoteFor(datasetId);
      if (!remote || this.#alone.get(datasetId) === false) continue;
      const waiting = (await this.#storage.pending(datasetId)).length > 0;
      const items = Object.values(itemsOf(await this.#storage.readState(datasetId)));
      if (!waiting && items.every(isEmptied)) continue;
      try {
        if (!this.#alone.has(datasetId)) {
          this.#alone.set(datasetId, await this.#aloneOn(datasetId));
        }
        if (this.#alone.get(datasetId)) await this.#syncDocument(datasetId, remote);
      } catch {
        // Not known, so nothing is sent. Asked again next time.
      }
    }
  }

  async #heldDeletedDatasets(
    vault: VaultState,
  ): Promise<{ keyringId: string; datasetId: string }[]> {
    const deleted = deletedDatasets(vault);
    if (deleted.length === 0) return [];
    const held = new Set(await this.#storage.knownDocuments());
    return deleted.filter(({ datasetId }) => held.has(datasetId));
  }

  async #syncDocument(
    documentId: string,
    store: RemoteVaultStore,
  ): Promise<SyncOutcome> {
    this.#syncing = true;
    try {
      for (let attempt = 0; attempt <= this.#maxConflictRetries; attempt += 1) {
        let remote: Awaited<ReturnType<RemoteVaultStore["read"]>>;
        try {
          remote = await store.read();
        } catch (error) {
          return this.#offline(error);
        }

        // Adopt remote causal time so our next local write sorts after it,
        // even if this device's wall clock is behind. Only the vault document
        // is ours to trust: a collaborator who publishes a year-3000
        // timestamp in a shared file would otherwise pin this clock — and
        // every other device we own, once they sync the vault — so that
        // every later conflict in the private vault is lost forever.
        if (remote && documentId === VAULT_DOCUMENT) {
          this.#clock.observe(maxHlc(remote.state));
          await this.#storage.writeClock(this.#clock.snapshot());
        }

        const local = await this.#storage.readState(documentId);
        const base = remote ? remote.state : emptyVault();

        // Capture pending *before* the write. Anything committed after this
        // point stays queued for the next sync rather than being falsely
        // acknowledged.
        const pending = await this.#storage.pending(documentId);
        const pendingIds = pending.map((op) => op.opId);

        // Rule 2: fold every unacknowledged edit into what we are about to
        // publish. Idempotent, so re-applying already-published work is free.
        const merged = applyOps(mergeVaults(base, local), pending);

        if (remote && fingerprint(merged) === fingerprint(remote.state)) {
          if (remembersPurged(remote.state) || remembersForgotten(remote.state, merged)) {
            // Same content, except for something it was told to forget. Worth
            // a write, and worth nothing more: somebody who can only read this
            // file cannot fix it, and their sync has not failed because of it.
            await store.write(merged, remote.version, false).catch(() => undefined);
          }
          await this.#storage.applyRemote(merged, documentId);
          await this.#storage.ack(pendingIds, documentId);
          this.#lastError = null;
          if (this.#lastPublishedAt === null) this.#lastPublishedAt = this.#now();
          return { status: "unchanged", pending: await this.#refreshPending() };
        }

        let version: string;
        try {
          version = await store.write(merged, remote ? remote.version : null, !remote);
        } catch (error) {
          if (error instanceof VersionConflictError) continue; // re-read, re-merge
          return this.#offline(error);
        }

        await this.#storage.applyRemote(merged, documentId);

        // Rule 3: acknowledge only work we have *seen* in a published
        // revision, never work we merely uploaded. Google Drive offers no
        // compare-and-set, so a competing device can land a revision between
        // our freshness check and our upload. Acking on our own write alone
        // would let the loser of that race drop edits it had already marked
        // safe -- silent data loss, the exact failure this engine exists to
        // prevent. One extra read closes it.
        if (await this.#published(pending, store)) {
          await this.#storage.ack(pendingIds, documentId);
        }
        this.#lastPublishedAt = this.#now();
        this.#lastError = null;
        return { status: "published", version, pending: await this.#refreshPending() };
      }

      this.#lastError = "Another device kept changing the vault while we were saving.";
      return { status: "conflict-exhausted", pending: await this.#refreshPending() };
    } finally {
      this.#syncing = false;
    }
  }

  /**
   * Is every pending operation reflected in what the remote now holds?
   *
   * Uses the CRDT's idempotence: re-applying operations that are already
   * present cannot change the state, so an unchanged fingerprint proves they
   * survived. A failed read is treated as unproven, which keeps the work
   * queued rather than risking its loss.
   */
  async #published(
    pending: readonly VaultOp[],
    store: RemoteVaultStore,
  ): Promise<boolean> {
    if (pending.length === 0) return true;
    try {
      const confirmed = await store.read();
      if (!confirmed) return false;
      return (
        fingerprint(applyOps(confirmed.state, pending)) === fingerprint(confirmed.state)
      );
    } catch {
      return false;
    }
  }

  async #offline(error: unknown): Promise<SyncOutcome> {
    /*
     * A backup that will not open stops the sync; it never becomes a publish.
     *
     * The one thing that must never happen is treating a backup we cannot read
     * as a backup that is not there — that turns "I can't open this" into
     * "I'll overwrite it", which is how a browser replaced a phone's vault
     * with an empty one. Rethrowing it instead, as this did, is barely better:
     * it escaped the engine and took the app down with it.
     *
     * So it lands here like any other reason the remote is unusable. The local
     * vault is untouched and the pending queue keeps its work.
     */
    if (error instanceof BackupUnreadableError) {
      this.#lastError = error.message;
      return {
        status: "offline",
        pending: await this.#refreshPending(),
        reason: error.message,
      };
    }
    if (!(error instanceof RemoteUnavailableError)) throw error;
    this.#lastError = error.message;
    return {
      status: "offline",
      pending: await this.#refreshPending(),
      reason: error.message,
    };
  }

  /**
   * Work still queued, across every document.
   *
   * Counted over all of them because the status line speaks for the whole
   * vault: "3 changes still to back up" must not omit the ones waiting in a
   * shared keyring, or someone is told they are safe when they are not.
   */
  async #refreshPending(): Promise<number> {
    let total = (await this.#storage.pending()).length;
    for (const documentId of await this.#storage.knownDocuments()) {
      // Deletions that will never be sent, because the file is also somebody
      // else's. Counting them would say "not backed up" for good.
      if (this.#alone.get(documentId) === false) continue;
      total += (await this.#storage.pending(documentId)).length;
    }
    this.#pendingCount = total;
    return this.#pendingCount;
  }

  /**
   * Which document an operation belongs in.
   *
   * Item operations follow their keyring. An edit to a password in a shared
   * keyring belongs in that keyring's document; putting it in the vault
   * instead would leave this device looking correct while the other person
   * never saw the change.
   *
   * A rename follows the keyring too, once it is shared. The name is part of
   * what was shared — two people looking at the same keyring should not be
   * looking at differently-named things — so it belongs beside the items
   * rather than in a vault only one of them can read.
   *
   * Binding and deleting stay in the vault whatever happens. `keyring.bind`
   * is this device's record of where the items went, and writing it into the
   * document it is describing would be circular. `keyring.delete` is the
   * subtler one: for a keyring somebody else shared, "delete" means *leave*,
   * and a tombstone published into the shared document would delete it out
   * from under everyone else instead.
   */
  /**
   * Rewrite a local keyring id to the one the shared document uses.
   *
   * No-op for every keyring whose ids match, which is all of them except one
   * adopted despite a collision.
   */
  #forDataset(op: VaultOp, vault: VaultState): VaultOp {
    const sourceOf = (id: string) => {
      const source = vault.keyrings[id]?.source?.value;
      return source ? source : id;
    };
    if (op.kind === "item.put" || op.kind === "item.move" || op.kind === "keyring.put") {
      const source = sourceOf(op.keyringId);
      return source === op.keyringId ? op : { ...op, keyringId: source };
    }
    return op;
  }

  #documentFor(op: VaultOp, view: View): string {
    const { composed } = view;
    switch (op.kind) {
      case "keyring.delete":
      case "keyring.bind":
        return VAULT_DOCUMENT;
      case "keyring.put":
        return datasetOf(composed.keyrings[op.keyringId]) ?? VAULT_DOCUMENT;
      case "item.put":
        return datasetForItem(composed, op.keyringId) ?? VAULT_DOCUMENT;
      case "item.move":
        return datasetForItem(composed, op.keyringId) ?? VAULT_DOCUMENT;
      default:
        return this.#homeOf(view, op.itemId);
    }
  }
}
