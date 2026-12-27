import { describe, expect, it } from "vitest";
import {
  applyOps,
  createClock,
  emptyVault,
  holdsEarlier,
  itemField,
  MemoryVaultStorage,
  mergeVaults,
  pastValues,
  VAULT_DOCUMENT,
  type VaultState,
  VaultSync,
} from "../src/index.js";
import { FakeRemote } from "../src/testing.js";

/**
 * What a keyring used to hold, before somebody new can read it.
 *
 * A merge never removes anything, so the hard part is not taking the old
 * passwords out but keeping them out, once a device that still has them syncs.
 */
function household() {
  const root = new FakeRemote();
  const family = new FakeRemote();
  const device = (node: string) =>
    new VaultSync({
      storage: new MemoryVaultStorage(),
      remote: root,
      remoteFor: (id) => (id === VAULT_DOCUMENT ? root : id === "ds-family" ? family : null),
      clock: createClock({ node }),
    });
  const inFile = async () => (await family.read())!.state;
  return { device, inFile };
}

const past = (state: VaultState, id = "wifi") =>
  pastValues(state.items[id]!).map((entry) => entry.value);

async function started() {
  const parts = household();
  const mine = parts.device("mine");
  await mine.putKeyring({ keyringId: "family", name: "Family" });
  for (const password of ["first", "second", "third"]) {
    await mine.putItem({ itemId: "wifi", keyringId: "family", fields: { title: "Wifi", password } });
  }
  await mine.putItem({ itemId: "old", keyringId: "family", fields: { password: "gone" } });
  await mine.bindKeyring("family", "ds-family", undefined, { keepHistory: true });
  await mine.deleteItems(["old"]);
  await mine.sync();
  return { ...parts, mine };
}

describe("forgetting what a keyring used to hold", () => {
  it("leaves the file with only what is on the list", async () => {
    const { mine, inFile } = await started();
    expect(past(await inFile())).toEqual(["second", "first"]);
    expect(holdsEarlier(await inFile())).toBe(true);

    await mine.forgetEarlier(["ds-family"]);
    await mine.sync();

    const file = await inFile();
    expect(holdsEarlier(file)).toBe(false);
    expect(JSON.stringify(file)).not.toMatch(/first|second|gone/);
    expect(itemField(file.items["wifi"]!, "password")).toBe("third");
  });

  it("holds when a device that still has them syncs", async () => {
    const { mine, device, inFile } = await started();
    const other = device("other");
    await other.sync();
    expect(past(await other.state())).toEqual(["second", "first"]);
    await other.putItem({ itemId: "wifi", keyringId: "family", fields: { notes: "Upstairs" } });

    await mine.forgetEarlier(["ds-family"]);
    await mine.sync();
    await other.sync();
    await mine.sync();

    for (const state of [await inFile(), await other.state(), await mine.state()]) {
      expect(past(state)).toEqual([]);
      expect(itemField(state.items["wifi"]!, "notes")).toBe("Upstairs");
    }
  });

  it("still remembers what is replaced from then on", async () => {
    const { mine, inFile } = await started();
    await mine.forgetEarlier(["ds-family"]);
    await mine.putItem({ itemId: "wifi", keyringId: "family", fields: { password: "fourth" } });
    await mine.sync();
    expect(past(await inFile())).toEqual(["third"]);
  });

  it("comes out the same in whatever order it is heard", async () => {
    const { inFile, mine } = await started();
    const before = await inFile();
    await mine.forgetEarlier(["ds-family"]);
    await mine.sync();
    const forgot = await inFile();
    const edited = applyOps(before, [
      {
        kind: "item.put",
        ...mine.stamp(),
        itemId: "wifi",
        keyringId: "family",
        fields: { password: "fourth" },
      },
    ]);
    const all = [
      mergeVaults(mergeVaults(before, forgot), edited),
      mergeVaults(before, mergeVaults(forgot, edited)),
      mergeVaults(edited, mergeVaults(before, forgot)),
      mergeVaults(mergeVaults(edited, forgot), forgot),
      mergeVaults(mergeVaults(emptyVault(), edited), forgot),
    ];
    for (const state of all) {
      expect(state).toEqual(all[0]);
      expect(past(state)).toEqual(["third"]);
    }
  });
});
