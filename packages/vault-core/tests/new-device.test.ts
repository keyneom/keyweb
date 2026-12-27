import { describe, expect, it } from "vitest";
import { createClock } from "../src/hlc.js";
import { liveKeyrings } from "../src/model.js";
import { MemoryVaultStorage, VAULT_DOCUMENT } from "../src/storage.js";
import { VaultSync } from "../src/sync.js";
import { FakeRemote } from "../src/testing.js";

/**
 * A device with nothing on it, joining a backup that already exists.
 *
 * It has made itself a keyring before it has seen the account's, and it is
 * told which keyrings there are before it has any of their passwords. Neither
 * may be mistaken for news.
 */
function devices() {
  const root = new FakeRemote();
  const family = new FakeRemote();
  const device = (node: string, reachable = true) =>
    new VaultSync({
      storage: new MemoryVaultStorage(),
      remote: root,
      remoteFor: (id) =>
        id === VAULT_DOCUMENT ? root : id === "ds-family" && reachable ? family : null,
      clock: createClock({ node }),
    });
  return { device };
}

describe("a new device joining a backup", () => {
  it("keeps the name somebody gave their first keyring", async () => {
    const { device } = devices();
    const old = device("old");
    await old.ensureSomewhere();
    await old.putKeyring({ keyringId: "personal", name: "Home" });
    await old.sync();

    const fresh = device("fresh");
    expect((await fresh.ensureSomewhere()).keyrings["personal"]?.name.value).toBe("Just mine");
    await fresh.sync();
    expect((await fresh.state()).keyrings["personal"]?.name.value).toBe("Home");
    await old.sync();
    expect((await old.state()).keyrings["personal"]?.name.value).toBe("Home");
  });

  it("does not bring back a keyring that was deleted", async () => {
    const { device } = devices();
    const old = device("old");
    await old.putKeyring({ keyringId: "work", name: "Work" });
    await old.ensureSomewhere();
    await old.putKeyring({ keyringId: "personal", name: "Just mine" });
    await old.deleteKeyring("personal");
    await old.sync();

    const fresh = device("fresh");
    await fresh.ensureSomewhere();
    await fresh.sync();
    expect(liveKeyrings(await fresh.state()).map((ring) => ring.id)).toEqual(["work"]);
  });

  it("still makes somewhere to put things once every keyring is deleted", async () => {
    const { device } = devices();
    const only = device("only");
    await only.ensureSomewhere();
    await only.deleteKeyring("personal");
    expect(liveKeyrings(await only.ensureSomewhere())).toHaveLength(1);
  });

  it("knows an empty keyring from one that hasn't arrived", async () => {
    const { device } = devices();
    const old = device("old");
    await old.putKeyring({ keyringId: "family", name: "Family" });
    await old.bindKeyring("family", "ds-family");
    await old.sync();
    expect(await old.notArrived()).toEqual([]);

    const cutOff = device("cut-off", false);
    await cutOff.sync();
    expect((await cutOff.state()).keyrings["family"]?.name.value).toBe("Family");
    expect(await cutOff.notArrived()).toEqual(["family"]);

    const fresh = device("fresh");
    await fresh.sync();
    expect(await fresh.notArrived()).toEqual([]);
  });
});
