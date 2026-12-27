import { describe, expect, it } from "vitest";
import { createClock } from "../src/hlc.js";
import {
  attachmentsOf,
  deletedItems,
  itemField,
  pastValues,
  visibleItems,
  type VaultState,
} from "../src/model.js";
import { applyOps } from "../src/ops.js";
import { MemoryVaultStorage, VAULT_DOCUMENT } from "../src/storage.js";
import { VaultSync } from "../src/sync.js";
import { FakeRemote } from "../src/testing.js";

/**
 * Taking a password from one keyring to another when each has its own file.
 *
 * Every keyring gets its own document as soon as backup is on, so this is not
 * the unusual case: it is every move anybody makes. Three things went wrong
 * with it at once. The password disappeared from the list, because the
 * tombstone left in the vault from the day its keyring was split out was taken
 * for a private password being protected from a shared one. Its files stayed
 * behind, still readable by whoever had the old keyring. And choosing another
 * keyring while editing left the original where it was.
 */
class CrashingStorage extends MemoryVaultStorage {
  writes: string[] = [];
  crashAfter: number | null = null;
  override async commitAll(
    ...args: Parameters<MemoryVaultStorage["commitAll"]>
  ): Promise<VaultState> {
    if (this.crashAfter !== null && this.writes.length >= this.crashAfter) {
      throw new Error("the phone died");
    }
    this.writes.push(args[2] ?? VAULT_DOCUMENT);
    return super.commitAll(...args);
  }
}

function engine(alone: (documentId: string) => boolean = () => true) {
  const storage = new CrashingStorage();
  const remotes = new Map<string, FakeRemote>();
  const remoteFor = (id: string) => {
    if (!remotes.has(id)) remotes.set(id, new FakeRemote());
    return remotes.get(id)!;
  };
  const sync = new VaultSync({
    storage,
    remote: remoteFor(VAULT_DOCUMENT),
    remoteFor,
    clock: createClock({ node: "test" }),
    aloneOn: async (id) => alone(id),
  });
  return { storage, sync, remoteFor };
}

const FILE = { name: "scan.pdf", type: "application/pdf", data: "SCAN-BYTES", bytes: 10 };

/** A passport with its scan, saved before either keyring had its own file. */
async function twoKeyrings(alone?: (documentId: string) => boolean) {
  const parts = engine(alone);
  const { sync } = parts;
  await sync.putKeyring({ keyringId: "mine", name: "Just mine" });
  await sync.putKeyring({ keyringId: "house", name: "Household" });
  await sync.putItem({
    itemId: "passport",
    keyringId: "mine",
    fields: { title: "Passport", password: "hunter2", note: "renew in May" },
  });
  await sync.attachFile({ itemId: "passport", keyringId: "mine", blobId: "blob:scan", ...FILE });
  await sync.bindKeyring("mine", "ds-mine");
  await sync.bindKeyring("house", "ds-house");
  return parts;
}

const shown = async (sync: VaultSync) =>
  visibleItems(await sync.state()).map((item) => [
    item.id,
    item.keyring.value,
    itemField(item, "password"),
  ]);
const bytes = async (storage: MemoryVaultStorage, documentId: string) => {
  const blob = (await storage.readState(documentId)).items["blob:scan"];
  return blob ? itemField(blob, "secret:data") : "";
};

describe("moving a password between keyrings that each have a file", () => {
  it("keeps it on the screen, in its new keyring", async () => {
    const { sync } = await twoKeyrings();
    await sync.moveItem("passport", "house");
    expect(await shown(sync)).toEqual([["passport", "house", "hunter2"]]);
  });

  it("can be moved back again", async () => {
    const { sync } = await twoKeyrings();
    await sync.moveItem("passport", "house");
    await sync.moveItem("passport", "mine");
    expect(await shown(sync)).toEqual([["passport", "mine", "hunter2"]]);
  });

  it("works when the password never left the vault document", async () => {
    const { sync } = engine();
    await sync.putKeyring({ keyringId: "mine", name: "Just mine" });
    await sync.putKeyring({ keyringId: "house", name: "Household" });
    await sync.bindKeyring("house", "ds-house");
    await sync.putItem({ itemId: "wifi", keyringId: "mine", fields: { password: "pw" } });
    await sync.moveItem("wifi", "house");
    expect(await shown(sync)).toEqual([["wifi", "house", "pw"]]);
  });

  it("shows the same thing on another device", async () => {
    const { sync, remoteFor } = await twoKeyrings();
    await sync.moveItem("passport", "house");
    await sync.sync();
    const phone = new VaultSync({
      storage: new MemoryVaultStorage(),
      remote: remoteFor(VAULT_DOCUMENT),
      remoteFor,
      clock: createClock({ node: "phone" }),
    });
    await phone.sync();
    expect(await shown(phone)).toEqual([["passport", "house", "hunter2"]]);
  });

  it("does not bring back a password that was deleted", async () => {
    const { sync } = await twoKeyrings();
    await sync.deleteItem("passport");
    await sync.moveItem("passport", "house");
    expect(await shown(sync)).toEqual([]);
  });
});

describe("the files on a password that moves", () => {
  it("go with it, and leave nothing readable behind", async () => {
    const { storage, sync, remoteFor } = await twoKeyrings();
    // The screens name the password. Nobody picks its files in a list.
    await sync.moveItem("passport", "house");
    await sync.sync();

    expect(await bytes(storage, "ds-house")).toBe("SCAN-BYTES");
    expect(await bytes(storage, "ds-mine")).toBe("");
    expect(
      itemField(remoteFor("ds-mine").snapshot().items["blob:scan"]!, "secret:data"),
    ).toBe("");
    const state = await sync.state();
    expect(attachmentsOf(state.items["passport"]!)).toHaveLength(1);
    expect(itemField(state.items["blob:scan"]!, "secret:data")).toBe("SCAN-BYTES");
  });

  it("stay for another password in the old keyring that has the same file", async () => {
    const { storage, sync } = await twoKeyrings();
    await sync.putItem({ itemId: "visa", keyringId: "mine", fields: { title: "Visa" } });
    await sync.attachFile({ itemId: "visa", keyringId: "mine", blobId: "blob:scan", ...FILE });
    await sync.moveItem("passport", "house");
    expect(await bytes(storage, "ds-mine")).toBe("SCAN-BYTES");
    expect(await bytes(storage, "ds-house")).toBe("SCAN-BYTES");
  });

  it("really go when removed, even if a private password has the same file", async () => {
    const { storage, sync } = await twoKeyrings();
    await sync.putItem({ itemId: "visa", keyringId: "house", fields: { title: "Visa" } });
    await sync.attachFile({ itemId: "visa", keyringId: "house", blobId: "blob:scan", ...FILE });

    await sync.removeAttachment("visa", "blob:scan");
    expect(await bytes(storage, "ds-house")).toBe("");
    expect(itemField((await sync.state()).items["blob:scan"]!, "secret:data")).toBe("SCAN-BYTES");
  });

  it("really go when their password is deleted, on the same rule", async () => {
    const { storage, sync } = await twoKeyrings();
    await sync.putItem({ itemId: "visa", keyringId: "house", fields: { title: "Visa" } });
    await sync.attachFile({ itemId: "visa", keyringId: "house", blobId: "blob:scan", ...FILE });

    await sync.deleteItem("visa");
    expect(await bytes(storage, "ds-house")).toBe("");
    expect(await bytes(storage, "ds-mine")).toBe("SCAN-BYTES");
  });

  it("follow a keyring into its own file even when another keyring holds the bytes", async () => {
    const { storage, sync } = engine();
    await sync.putKeyring({ keyringId: "mine", name: "Just mine" });
    await sync.putKeyring({ keyringId: "house", name: "Household" });
    for (const [itemId, keyringId] of [["passport", "mine"], ["visa", "house"]] as const) {
      await sync.putItem({ itemId, keyringId, fields: { title: itemId } });
      await sync.attachFile({ itemId, keyringId, blobId: "blob:scan", ...FILE });
    }
    await sync.bindKeyring("mine", "ds-mine");
    expect(await bytes(storage, "ds-mine")).toBe("SCAN-BYTES");
    await sync.bindKeyring("house", "ds-house");
    expect(await bytes(storage, "ds-house")).toBe("SCAN-BYTES");
    expect(await bytes(storage, VAULT_DOCUMENT)).toBe("");
  });
});

describe("choosing another keyring while editing", () => {
  it("moves the password rather than copying it", async () => {
    const { storage, sync } = await twoKeyrings();
    await sync.moveItem("passport", "house");
    await sync.putItem({
      itemId: "passport",
      keyringId: "mine",
      fields: { password: "changed" },
    });

    expect(await shown(sync)).toEqual([["passport", "mine", "changed"]]);
    // A field the form did not send is carried, not lost.
    expect(itemField((await sync.state()).items["passport"]!, "note")).toBe("renew in May");
    const old = (await storage.readState("ds-house")).items["passport"]!;
    expect(old.deleted.value).toBe(true);
    expect(itemField(old, "password")).toBe("");
    expect(await bytes(storage, "ds-house")).toBe("");
    expect(await bytes(storage, "ds-mine")).toBe("SCAN-BYTES");
  });
});

describe("being interrupted halfway through a move", () => {
  it.each(["house", "mine"])("never loses the password, going to %s", async (to) => {
    const { storage, sync } = await twoKeyrings();
    if (to === "mine") await sync.moveItem("passport", "house");
    storage.writes = [];
    storage.crashAfter = 1;
    await expect(sync.moveItem("passport", to)).rejects.toThrow(/died/);
    storage.crashAfter = null;
    expect(await shown(sync)).toEqual([["passport", to, "hunter2"]]);
    expect(await bytes(storage, `ds-${to}`)).toBe("SCAN-BYTES");
  });
});

describe("a password somebody else can also write", () => {
  /**
   * The id of a password that used to be shared is known to everyone it was
   * shared with. Merging their copy with ours field by field would show one
   * password made of both, on their keyring, and saving it would send ours.
   */
  it("is never blended with a private one of the same id", async () => {
    const { storage, sync } = await twoKeyrings();
    await sync.moveItem("passport", "house");
    await sync.moveItem("passport", "mine");
    await sync.putItem({ itemId: "passport", keyringId: "mine", fields: { password: "rotated" } });

    const theirs = applyOps(await storage.readState("ds-house"), [
      {
        kind: "item.put",
        opId: "evil",
        ts: "009999999999999-00000-them",
        itemId: "passport",
        keyringId: "house",
        fields: { title: "Passport" },
      },
    ]);
    await storage.applyRemote(theirs, "ds-house");
    const passport = (await sync.state()).items["passport"]!;
    if (passport.keyring.value === "house") {
      expect(itemField(passport, "password")).not.toBe("rotated");
    }
  });
});

describe("putting right what earlier versions left behind", () => {
  /** What an old move did: the password went, the file did not. */
  async function strandedFile() {
    const parts = await twoKeyrings();
    const { storage, sync } = parts;
    await sync.moveItem("passport", "house");
    const mine = await storage.readState("ds-mine");
    const house = await storage.readState("ds-house");
    const { "blob:scan": blob, ...rest } = house.items;
    await storage.forgetDocument("ds-house");
    await storage.applyRemote({ ...house, items: rest }, "ds-house");
    await storage.applyRemote(
      {
        ...mine,
        items: {
          "blob:scan": {
            ...blob!,
            keyring: { value: "mine", ts: blob!.keyring.ts },
          },
        },
      },
      "ds-mine",
    );
    return parts;
  }

  it("moves a stranded file to the password it belongs to", async () => {
    const { storage, sync } = await strandedFile();
    expect(await bytes(storage, "ds-mine")).toBe("SCAN-BYTES");
    expect(await sync.repairFiles()).toBe(true);
    expect(await bytes(storage, "ds-house")).toBe("SCAN-BYTES");
    expect(await bytes(storage, "ds-mine")).toBe("");
    expect(await sync.repairFiles()).toBe(false);
  });

  it("leaves a keyring you can only look at alone", async () => {
    const { storage, sync } = await strandedFile();
    expect(await sync.repairFiles(new Set(["house"]))).toBe(false);
    expect(await bytes(storage, "ds-mine")).toBe("SCAN-BYTES");
  });
});

describe("a password taken out of a shared keyring, with two devices", () => {
  async function laptopAndPhone() {
    const remotes = new Map<string, FakeRemote>();
    const remoteFor = (id: string) => {
      if (!remotes.has(id)) remotes.set(id, new FakeRemote());
      return remotes.get(id)!;
    };
    const device = (node: string) =>
      new VaultSync({
        storage: new MemoryVaultStorage(),
        remote: remoteFor(VAULT_DOCUMENT),
        remoteFor,
        clock: createClock({ node }),
      });
    const laptop = device("laptop");
    const phone = device("phone");
    await laptop.putKeyring({ keyringId: "mine", name: "Just mine" });
    await laptop.putKeyring({ keyringId: "house", name: "Household" });
    await laptop.bindKeyring("mine", "ds-mine");
    await laptop.bindKeyring("house", "ds-house");
    await laptop.putItem({ itemId: "bank", keyringId: "house", fields: { password: "secret" } });
    await laptop.attachFile({ itemId: "bank", keyringId: "house", blobId: "blob:scan", ...FILE });
    await laptop.sync();
    await phone.sync();
    return { laptop, phone, shared: remoteFor("ds-house") };
  }
  const contents = (remote: FakeRemote) => JSON.stringify(remote.snapshot());

  /**
   * The phone still had the password when it heard it was gone, and filed it
   * as a superseded value. Its next edit to anything on that keyring published
   * it, so taking a password back lasted until somebody changed the wifi.
   */
  it("stays out when the other device next saves something", async () => {
    const { laptop, phone, shared } = await laptopAndPhone();
    await laptop.moveItem("bank", "mine");
    await laptop.sync();
    await phone.sync();
    await phone.putItem({ itemId: "wifi", keyringId: "house", fields: { title: "Wifi" } });
    await phone.sync();

    expect(contents(shared)).toContain("Wifi");
    expect(contents(shared)).not.toContain("secret\"");
    expect(contents(shared)).not.toContain("SCAN-BYTES");
  });

  it("is cleaned out of a file an earlier version put it back into", async () => {
    const { laptop, shared } = await laptopAndPhone();
    await laptop.moveItem("bank", "mine");
    await laptop.sync();
    const dirty = structuredClone(shared.snapshot());
    dirty.items["bank"]!.history = [
      { field: "password", value: "secret", ts: "001700000000000-00000-phone" },
    ];
    shared.landForeignRevision(dirty);

    await laptop.sync();
    expect(contents(shared)).not.toContain("secret\"");
    const writes = shared.writes;
    await laptop.sync();
    expect(shared.writes).toBe(writes);
  });

  it("is cleaned out by a device that never had the password", async () => {
    const { laptop, shared } = await laptopAndPhone();
    await laptop.moveItem("bank", "mine");
    await laptop.sync();
    const dirty = structuredClone(shared.snapshot());
    dirty.items["bank"]!.history = [
      { field: "password", value: "secret", ts: "001700000000000-00000-phone" },
    ];
    shared.landForeignRevision(dirty);
    const fresh = new VaultSync({
      storage: new MemoryVaultStorage(),
      remote: shared,
      clock: createClock({ node: "new" }),
    });
    await fresh.sync();
    expect(contents(shared)).not.toContain("secret\"");
  });

  it("does not fail the sync of somebody who can only read the file", async () => {
    const { laptop, phone, shared } = await laptopAndPhone();
    await laptop.moveItem("bank", "mine");
    await laptop.sync();
    const dirty = structuredClone(shared.snapshot());
    dirty.items["bank"]!.history = [
      { field: "password", value: "secret", ts: "001700000000000-00000-phone" },
    ];
    shared.landForeignRevision(dirty);
    shared.onBeforeWrite = () => {
      throw new Error("You can only look at this one.");
    };
    await phone.sync();
    expect(phone.status().lastError).toBeNull();
  });
});

describe("earlier passwords, when the password moves", () => {
  async function changedTwice(isShared: (keyringId: string) => boolean) {
    const remoteFor = () => new FakeRemote();
    const sync = new VaultSync({
      storage: new MemoryVaultStorage(),
      remote: remoteFor(),
      remoteFor,
      isShared,
      clock: createClock({ node: "test" }),
    });
    await sync.putKeyring({ keyringId: "mine", name: "Just mine" });
    await sync.putKeyring({ keyringId: "work", name: "Work" });
    for (const password of ["first", "second", "third"]) {
      await sync.putItem({ itemId: "bank", keyringId: "mine", fields: { password } });
    }
    return sync;
  }
  const earlier = async (sync: VaultSync) =>
    pastValues((await sync.state()).items["bank"]!)
      .filter((entry) => entry.field === "password")
      .map((entry) => entry.value);

  it("survive their keyring being given its own file", async () => {
    const sync = await changedTwice(() => false);
    await sync.bindKeyring("mine", "ds-mine", undefined, { keepHistory: true });
    expect(await earlier(sync)).toEqual(["second", "first"]);
  });

  it("are left out when the file is being made to share", async () => {
    const sync = await changedTwice(() => false);
    await sync.bindKeyring("mine", "ds-mine");
    expect(await earlier(sync)).toEqual([]);
  });

  it("go along to another keyring of your own, and not to a shared one", async () => {
    for (const [shared, expected] of [
      [false, ["second", "first"]],
      [true, []],
    ] as const) {
      const sync = await changedTwice((id) => shared && id === "work");
      await sync.bindKeyring("mine", "ds-mine", undefined, { keepHistory: true });
      await sync.bindKeyring("work", "ds-work");
      await sync.moveItem("bank", "work");
      expect(await earlier(sync)).toEqual(expected);
      expect(itemField((await sync.state()).items["bank"]!, "password")).toBe("third");
    }
  });
});

/** What the edit form does: new details, a new file and a new keyring, all in one press of Save. */
describe("saving with files", () => {
  const save = (sync: VaultSync) =>
    sync.saveItem({
      itemId: "passport",
      keyringId: "house",
      fields: { title: "Passport", password: "changed" },
      files: [{ ...FILE, blobId: "blob:photo", name: "photo.jpg", data: "PHOTO" }],
    });

  it("moves the password, its old file and its new one together", async () => {
    const { sync, storage } = await twoKeyrings();
    await save(sync);
    expect(await shown(sync)).toEqual([["passport", "house", "changed"]]);
    const house = await storage.readState("ds-house");
    expect(attachmentsOf(house.items["passport"]!).map((file) => file.name).sort()).toEqual([
      "photo.jpg",
      "scan.pdf",
    ]);
    expect(itemField(house.items["blob:photo"]!, "secret:data")).toBe("PHOTO");
    expect(itemField(house.items["blob:scan"]!, "secret:data")).toBe("SCAN-BYTES");
    const mine = await storage.readState("ds-mine");
    expect(mine.items["blob:photo"]).toBeUndefined();
  });

  it("is one write when it stays where it is", async () => {
    const { sync, storage } = await twoKeyrings();
    storage.writes.length = 0;
    await sync.saveItem({
      itemId: "visa",
      keyringId: "mine",
      fields: { title: "Visa" },
      files: [{ ...FILE, blobId: "blob:photo" }],
    });
    expect(storage.writes).toEqual(["ds-mine"]);
  });
});

describe("deleted passwords", () => {
  it("can be brought back, without the file that went with them", async () => {
    const { sync } = await twoKeyrings();
    const after = await sync.deleteItem("passport");
    expect(deletedItems(after).map((item) => item.id)).toEqual(["passport"]);

    const back = await sync.bringBack("passport", "mine");
    expect(await shown(sync)).toEqual([["passport", "mine", "hunter2"]]);
    expect(attachmentsOf(back.items["passport"]!)).toEqual([]);
    expect(deletedItems(back)).toEqual([]);
  });

  it("can go on another keyring when theirs was deleted too", async () => {
    const { sync, storage } = await twoKeyrings();
    await sync.deleteKeyringWithItems("mine");
    expect((await sync.deleted()).map((entry) => [entry.item.id, entry.keyringId])).toEqual([
      ["passport", "mine"],
    ]);
    await sync.bringBack("passport", "house");
    expect(await sync.deleted()).toEqual([]);
    expect(await shown(sync)).toEqual([["passport", "house", "hunter2"]]);
    expect(itemField((await storage.readState("ds-house")).items["passport"]!, "password")).toBe("hunter2");
  });

  it("can be emptied for good", async () => {
    const { sync, storage } = await twoKeyrings();
    await sync.deleteItem("passport");
    const after = await sync.forgetItems(["passport"]);
    expect(deletedItems(after)).toEqual([]);
    for (const documentId of ["", "ds-mine", "ds-house"]) {
      expect(JSON.stringify((await storage.readState(documentId)).items)).not.toContain("hunter2");
    }
  });
});

describe("deleting a keyring that has its own file", () => {
  it("reaches the file, rather than leaving every password in it", async () => {
    const { sync, remoteFor } = await twoKeyrings();
    await sync.sync();
    await sync.deleteKeyringWithItems("mine");
    await sync.sync();
    const inDrive = (await remoteFor("ds-mine").read())!.state;
    expect(inDrive.items["passport"]!.deleted.value).toBe(true);
    expect(JSON.stringify(inDrive)).not.toContain("SCAN-BYTES");
    expect(sync.status().pending).toBe(0);

    await sync.forgetItems(["passport"]);
    await sync.sync();
    expect(JSON.stringify((await remoteFor("ds-mine").read())!.state)).not.toContain("hunter2");
    expect(await sync.deleted()).toEqual([]);
  });

  it("leaves the file alone when somebody else can open it too", async () => {
    const { sync, remoteFor } = await twoKeyrings(() => false);
    await sync.sync();
    await sync.deleteKeyringWithItems("mine");
    await sync.sync();
    const theirs = (await remoteFor("ds-mine").read())!.state;
    expect(theirs.items["passport"]!.deleted.value).toBe(false);
    expect(JSON.stringify(theirs)).toContain("SCAN-BYTES");
    // And nothing waits for ever to be sent.
    expect(sync.status().pending).toBe(0);
  });

  it("sends nothing when it can't find out who has the file", async () => {
    const { sync, remoteFor } = await twoKeyrings(() => {
      throw new Error("offline");
    });
    await sync.sync();
    await sync.deleteKeyringWithItems("mine");
    await sync.sync();
    expect((await remoteFor("ds-mine").read())!.state.items["passport"]!.deleted.value).toBe(false);
    expect(sync.status().pending).toBeGreaterThan(0);
  });
});
