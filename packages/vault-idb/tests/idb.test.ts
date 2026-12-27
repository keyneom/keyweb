import "fake-indexeddb/auto";
import { IDBFactory } from "fake-indexeddb";
import { beforeEach, describe, expect, it } from "vitest";
import {
  applyOps,
  createClock,
  emptyVault,
  FakeRemote,
  itemField,
  MemoryVaultStorage,
  seqIds,
  VaultSync,
} from "@keyweb/vault-core";
import { IndexedDbVaultStorage, peekMeta, type VaultCipher } from "../src/index.js";

let factory: IDBFactory;
let dbName: string;
let counter = 0;

beforeEach(() => {
  factory = new IDBFactory();
  dbName = `keyweb-test-${++counter}`;
});

async function openStorage(cipher?: VaultCipher): Promise<IndexedDbVaultStorage> {
  return IndexedDbVaultStorage.open({ factory, name: dbName, ...(cipher ? { cipher } : {}) });
}

describe("IndexedDB storage", () => {
  it("persists state and the outbox across a reopen", async () => {
    const storage = await openStorage();
    const clock = createClock({ node: "A" });
    const remote = new FakeRemote();
    const sync = new VaultSync({ storage, remote, clock, newId: seqIds("A") });

    await sync.putKeyring({ keyringId: "ring", name: "Household" });
    await sync.putItem({ itemId: "bank", keyringId: "ring", fields: { password: "s3cret" } });
    storage.close();

    // Reopen as a fresh process would.
    const reopened = await openStorage();
    const state = await reopened.readState();
    expect(itemField(state.items.bank!, "password")).toBe("s3cret");
    expect(await reopened.pending()).toHaveLength(2);
    expect(await reopened.readClock()).toBeDefined();
  });

  it("joins on applyRemote instead of replacing", async () => {
    const storage = await openStorage();
    const clock = createClock({ node: "A" });
    const remote = new FakeRemote();
    const sync = new VaultSync({ storage, remote, clock, newId: seqIds("A") });

    await sync.putKeyring({ keyringId: "ring", name: "Household" });
    await sync.putItem({ itemId: "local", keyringId: "ring", fields: { password: "keep-me" } });

    const joined = await storage.applyRemote({ items: {}, keyrings: {} });
    expect(itemField(joined.items.local!, "password")).toBe("keep-me");

    const reread = await storage.readState();
    expect(itemField(reread.items.local!, "password")).toBe("keep-me");
  });

  it("acknowledges only the operations it is given", async () => {
    const storage = await openStorage();
    const clock = createClock({ node: "A" });
    const remote = new FakeRemote();
    const sync = new VaultSync({ storage, remote, clock, newId: seqIds("A") });

    await sync.putKeyring({ keyringId: "ring", name: "Household" });
    await sync.putItem({ itemId: "one", keyringId: "ring", fields: { password: "a" } });
    await sync.putItem({ itemId: "two", keyringId: "ring", fields: { password: "b" } });

    const pending = await storage.pending();
    expect(pending).toHaveLength(3);
    await storage.ack([pending[0]!.opId, pending[2]!.opId]);

    const left = await storage.pending();
    expect(left).toHaveLength(1);
    expect(left[0]!.opId).toBe(pending[1]!.opId);
  });

  it("keeps outbox order stable", async () => {
    const storage = await openStorage();
    const clock = createClock({ node: "A" });
    const remote = new FakeRemote();
    const sync = new VaultSync({ storage, remote, clock, newId: seqIds("A") });

    for (let i = 0; i < 30; i += 1) {
      await sync.putItem({ itemId: `item-${i}`, keyringId: "ring", fields: { password: `p${i}` } });
    }
    const pending = await storage.pending();
    expect(pending.map((op) => op.opId)).toEqual(
      Array.from({ length: 30 }, (_, i) => `A-${i + 1}`),
    );
  });
});

describe("the full engine on IndexedDB", () => {
  it("does not lose an edit committed during an in-flight sync", async () => {
    const storage = await openStorage();
    const clock = createClock({ node: "A" });
    const remote = new FakeRemote();
    const sync = new VaultSync({ storage, remote, clock, newId: seqIds("A") });

    await sync.putKeyring({ keyringId: "ring", name: "Household" });
    await sync.sync();

    remote.writeDelayMs = 20;
    let injected = false;
    remote.onBeforeWrite = async () => {
      if (injected) return;
      injected = true;
      await sync.putItem({
        itemId: "bank",
        keyringId: "ring",
        fields: { password: "the-one-that-matters" },
      });
    };

    await sync.putItem({ itemId: "chase", keyringId: "ring", fields: { password: "rotated" } });
    await sync.sync();

    expect(itemField((await storage.readState()).items.bank!, "password")).toBe(
      "the-one-that-matters",
    );
    expect(await sync.isFullyBackedUp()).toBe(false);

    await sync.sync();
    expect(itemField(remote.snapshot().items.bank!, "password")).toBe("the-one-that-matters");
    expect(await sync.isFullyBackedUp()).toBe(true);
  });

  it("behaves identically to the in-memory reference implementation", async () => {
    const scenario = async (storage: MemoryVaultStorage | IndexedDbVaultStorage) => {
      const remote = new FakeRemote();
      const clock = createClock({ node: "A", physical: () => 1_700_000_000_000 });
      const sync = new VaultSync({ storage, remote, clock, newId: seqIds("A") });
      await sync.putKeyring({ keyringId: "ring", name: "Household" });
      await sync.putItem({ itemId: "a", keyringId: "ring", fields: { password: "1" } });
      await sync.sync();
      remote.offline = true;
      await sync.putItem({ itemId: "b", keyringId: "ring", fields: { password: "2" } });
      await sync.sync();
      remote.offline = false;
      await sync.sync();
      await sync.deleteItem("a");
      await sync.sync();
      return remote.snapshot();
    };

    const memory = await scenario(new MemoryVaultStorage());
    const idb = await scenario(await openStorage());

    expect(Object.keys(idb.items).sort()).toEqual(Object.keys(memory.items).sort());
    expect(idb.items.a!.deleted.value).toBe(memory.items.a!.deleted.value);
    expect(itemField(idb.items.b!, "password")).toBe(itemField(memory.items.b!, "password"));
  });
});

/**
 * A real AES-GCM cipher, so the at-rest tests exercise the same shape the app
 * uses rather than a stand-in that happens to satisfy the interface.
 */
async function testCipher(): Promise<VaultCipher> {
  const key = await crypto.subtle.generateKey({ name: "AES-GCM", length: 256 }, false, [
    "encrypt",
    "decrypt",
  ]);
  const seal = async (value: unknown) => {
    const iv = crypto.getRandomValues(new Uint8Array(12));
    const plaintext = new TextEncoder().encode(JSON.stringify(value));
    const ciphertext = await crypto.subtle.encrypt({ name: "AES-GCM", iv }, key, plaintext);
    return { iv: [...iv], ct: [...new Uint8Array(ciphertext)] };
  };
  const open = async (stored: unknown) => {
    const { iv, ct } = stored as { iv: number[]; ct: number[] };
    const plaintext = await crypto.subtle.decrypt(
      { name: "AES-GCM", iv: new Uint8Array(iv) },
      key,
      new Uint8Array(ct),
    );
    return JSON.parse(new TextDecoder().decode(plaintext));
  };
  return {
    sealState: seal,
    openState: open,
    sealOp: seal,
    openOp: open,
  };
}

/** Read every stored byte without going through the cipher. */
async function rawDump(name: string, factory: IDBFactory): Promise<string> {
  const db = await new Promise<IDBDatabase>((resolve, reject) => {
    const req = factory.open(name);
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(req.error);
  });
  const read = (store: string) =>
    new Promise<unknown[]>((resolve, reject) => {
      const req = db.transaction(store, "readonly").objectStore(store).getAll();
      req.onsuccess = () => resolve(req.result);
      req.onerror = () => reject(req.error);
    });
  const dump = JSON.stringify({ meta: await read("meta"), outbox: await read("outbox") });
  db.close();
  return dump;
}

describe("encryption at rest", () => {
  it("writes no plaintext to disk, not in the state and not in the outbox", async () => {
    const storage = await openStorage(await testCipher());
    const clock = createClock({ node: "A" });
    const sync = new VaultSync({
      storage,
      remote: new FakeRemote(),
      clock,
      newId: seqIds("A"),
    });

    await sync.putKeyring({ keyringId: "ring", name: "Household" });
    await sync.putItem({
      itemId: "bank",
      keyringId: "ring",
      fields: { title: "Credit Union", password: "correct-horse-battery" },
    });

    const dump = await rawDump(dbName, factory);
    // The password must not be recoverable by reading the database, and neither
    // must the queued operation that carries it.
    expect(dump).not.toContain("correct-horse-battery");
    expect(dump).not.toContain("Credit Union");
    expect(dump).not.toContain("Household");
    // The operation id stays clear so an acknowledgement needs no key.
    expect(dump).toContain("A-1");
  });

  it("reads its own ciphertext back correctly", async () => {
    const cipher = await testCipher();
    const storage = await openStorage(cipher);
    const clock = createClock({ node: "A" });
    const sync = new VaultSync({
      storage,
      remote: new FakeRemote(),
      clock,
      newId: seqIds("A"),
    });

    await sync.putKeyring({ keyringId: "ring", name: "Household" });
    await sync.putItem({ itemId: "bank", keyringId: "ring", fields: { password: "s3cret" } });

    const reopened = await openStorage(cipher);
    const state = await reopened.readState();
    expect(itemField(state.items.bank!, "password")).toBe("s3cret");
    expect(await reopened.pending()).toHaveLength(2);
    expect((await reopened.pending())[1]!.opId).toBe("A-2");
  });

  it("still joins rather than replaces when encrypted", async () => {
    const cipher = await testCipher();
    const storage = await openStorage(cipher);
    const clock = createClock({ node: "A" });
    const sync = new VaultSync({
      storage,
      remote: new FakeRemote(),
      clock,
      newId: seqIds("A"),
    });

    await sync.putKeyring({ keyringId: "ring", name: "Household" });
    await sync.putItem({ itemId: "local", keyringId: "ring", fields: { password: "keep-me" } });

    const joined = await storage.applyRemote({ items: {}, keyrings: {} });
    expect(itemField(joined.items.local!, "password")).toBe("keep-me");
  });

  it("cannot be read with the wrong key", async () => {
    const storage = await openStorage(await testCipher());
    const clock = createClock({ node: "A" });
    const sync = new VaultSync({
      storage,
      remote: new FakeRemote(),
      clock,
      newId: seqIds("A"),
    });
    await sync.putKeyring({ keyringId: "ring", name: "Household" });

    // A different session, a different key: the bytes must be useless.
    const wrongKey = await openStorage(await testCipher());
    await expect(wrongKey.readState()).rejects.toThrow();
  });
});

/**
 * Re-encrypting a browser's whole local copy under a new key.
 *
 * Run once, on somebody's only local copy of their passwords, when the copy
 * moves from being locked by the passkey to being locked by its own key — the
 * one the passkey and the recovery code each hold. So what matters is that
 * nothing is left behind under the old key and that the new key is stored in
 * the same breath as the data it opens.
 */
describe("re-encrypting under a new key", () => {
  async function filled(cipher: VaultCipher) {
    const storage = await openStorage(cipher);
    const sync = new VaultSync({
      storage,
      remote: new FakeRemote(),
      clock: createClock({ node: "A" }),
      newId: seqIds("A"),
    });
    await sync.putKeyring({ keyringId: "ring", name: "Household" });
    await sync.putItem({ itemId: "bank", keyringId: "ring", fields: { password: "s3cret" } });
    // A second document, as a keyring in its own file has.
    await storage.commitAll(
      [{ kind: "keyring.put", opId: "d1", ts: "001700000000000-00000-A", keyringId: "house", name: "House" }],
      applyOps(emptyVault(), [
        { kind: "keyring.put", opId: "d1", ts: "001700000000000-00000-A", keyringId: "house", name: "House" },
      ]),
      "keyweb-house",
    );
    await storage.writeMeta("recovery-secret", await cipher.sealOp([1, 2, 3] as never));
    return storage;
  }

  it("leaves every record readable under the new key", async () => {
    const before = await testCipher();
    const after = await testCipher();
    const storage = await filled(before);

    await storage.rekey(after, { sealedMeta: ["recovery-secret"] });

    const reopened = await openStorage(after);
    const vault = await reopened.readState();
    expect(itemField(vault.items["bank"]!, "password")).toBe("s3cret");
    expect((await reopened.readState("keyweb-house")).keyrings["house"]!.name.value).toBe("House");
    expect((await reopened.pending()).length).toBeGreaterThan(0);
    expect(await after.openOp((await reopened.readMeta("recovery-secret"))!)).toEqual([1, 2, 3]);
  });

  it("leaves nothing readable under the old key", async () => {
    const before = await testCipher();
    const after = await testCipher();
    const storage = await filled(before);
    await storage.rekey(after, { sealedMeta: ["recovery-secret"] });

    const withOldKey = await openStorage(before);
    await expect(withOldKey.readState()).rejects.toThrow();
    await expect(withOldKey.pending()).rejects.toThrow();
  });

  it("stores the wrapped key in the same write as the data it opens", async () => {
    const before = await testCipher();
    const after = await testCipher();
    const storage = await filled(before);

    await storage.rekey(after, { alongside: { "local-key:passkey": { wrapped: "the-key" } } });

    expect(await peekMeta("local-key:passkey", factory, dbName)).toEqual({ wrapped: "the-key" });
  });

  it("keeps working on the same storage object afterwards", async () => {
    const before = await testCipher();
    const after = await testCipher();
    const storage = await filled(before);
    await storage.rekey(after);

    // Writes after the rekey are sealed with the new key, not the old one.
    await storage.writeMeta("unrelated", "plain");
    await storage.commit(
      { kind: "keyring.put", opId: "late", ts: "001700000000099-00000-A", keyringId: "late", name: "Late" },
      applyOps(await storage.readState(), [
        { kind: "keyring.put", opId: "late", ts: "001700000000099-00000-A", keyringId: "late", name: "Late" },
      ]),
    );
    const reopened = await openStorage(after);
    expect((await reopened.readState()).keyrings["late"]!.name.value).toBe("Late");
  });
});

it("keeps both of two saves made together, in one tab or two", async () => {
  const cipher = await testCipher();
  const make = (storage: IndexedDbVaultStorage, node: string) =>
    new VaultSync({ storage, remote: new FakeRemote(), clock: createClock({ node }), newId: seqIds(node) });
  const here = make(await openStorage(cipher), "A");
  const there = make(await openStorage(cipher), "B");
  await here.putKeyring({ keyringId: "ring", name: "Household" });
  const put = (sync: VaultSync, itemId: string) =>
    sync.putItem({ itemId, keyringId: "ring", fields: { title: itemId } });
  await Promise.all([put(here, "one"), put(there, "two"), put(here, "three"), put(there, "four")]);
  const reopened = await openStorage(cipher);
  expect(Object.keys((await reopened.readState()).items).sort()).toEqual(["four", "one", "three", "two"]);
  expect(await reopened.pending()).toHaveLength(5);
});
