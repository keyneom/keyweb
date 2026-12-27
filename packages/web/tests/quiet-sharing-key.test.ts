import "fake-indexeddb/auto";
import { IDBFactory } from "fake-indexeddb";
import { readFileSync } from "node:fs";
import { beforeAll, beforeEach, describe, expect, it } from "vitest";
import { createWebPasskeyProvider } from "@keyneom/sync-kit/keys/web-passkey";
import {
  PasskeyProtectedSharingIdentityProvider,
  type ProtectedSharingIdentityStore,
  type ProtectedSharingIdentityV1,
} from "@keyneom/sync-kit/sharing/web-passkey";
import { unlockAsYou, unlockVault } from "../src/vault/crypto";
import { openWithPasskey, type OpenedVault } from "../src/vault/localVault";
import {
  identityFromKeptCode,
  KEYWEB_RECOVERY_APP_ID,
  KEYWEB_SHARING_APP_ID,
  keywebSharingProfile,
} from "../src/vault/sharing/identity";
import { createQuietSharingIdentity, RememberedSharingKey } from "../src/vault/sharing/passkey";

/**
 * One touch opens Keyweb, however much of it the touch has to open.
 *
 * Runs against a pretend authenticator: real keys, real derivation, and a
 * count of how often a person would have seen a prompt.
 */
class Authenticator {
  prompts = 0;
  readonly made: string[] = [];
  readonly #secrets = new Map<string, Uint8Array>();

  /** A passkey synced to this device from another. */
  static sharing(other: Authenticator): Authenticator {
    const next = new Authenticator();
    for (const [id, secret] of other.#secrets) next.#secrets.set(id, secret);
    return next;
  }

  get navigator(): Navigator {
    return {
      credentials: {
        create: async ({ publicKey }: CredentialCreationOptions) => {
          this.prompts += 1;
          const rawId = crypto.getRandomValues(new Uint8Array(16));
          this.#secrets.set(hex(rawId), crypto.getRandomValues(new Uint8Array(32)));
          this.made.push(hex(rawId));
          return this.#answer(rawId, publicKey!.extensions);
        },
        get: async ({ publicKey }: CredentialRequestOptions) => {
          this.prompts += 1;
          const rawId = new Uint8Array(publicKey!.allowCredentials![0]!.id as ArrayBuffer);
          if (!this.#secrets.has(hex(rawId))) throw new DOMException("No such passkey", "NotAllowedError");
          return this.#answer(rawId, publicKey!.extensions);
        },
      },
    } as unknown as Navigator;
  }

  async #answer(rawId: Uint8Array, extensions: unknown) {
    const input = (extensions as { prf: { eval: { first: ArrayBuffer } } }).prf.eval.first;
    const secret = Uint8Array.from(this.#secrets.get(hex(rawId))!);
    const key = await crypto.subtle.importKey("raw", secret, { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
    const first = await crypto.subtle.sign("HMAC", key, input);
    return { rawId: Uint8Array.from(rawId).buffer, getClientExtensionResults: () => ({ prf: { results: { first } } }) };
  }
}

const hex = (bytes: Uint8Array) => Buffer.from(bytes).toString("hex");

/** The account's app-data folder, which every device of yours sees. */
class Account implements ProtectedSharingIdentityStore {
  readonly records = new Map<string, ProtectedSharingIdentityV1>();
  load = async (appId: string) => this.records.get(appId) ?? null;
  save = async (record: ProtectedSharingIdentityV1) => void this.records.set(record.appId, record);
  delete = async (appId: string) => void this.records.delete(appId);
}

const fixture = JSON.parse(
  readFileSync(new URL("../../../fixtures/sharing-recovery-lock-v1.json", import.meta.url), "utf8"),
) as { secretBase64: string; keyId: string; record: ProtectedSharingIdentityV1 };

const rpId = "localhost";
let account: Account;
let hands: Authenticator;

/** A browser of yours, opened and closed as often as you like. */
class Browser {
  readonly factory = new IDBFactory();
  readonly #device: Authenticator;
  constructor(device: Authenticator) {
    this.#device = device;
  }

  get options() {
    return { rpId, navigator: this.#device.navigator, secureContext: () => true };
  }

  open(): Promise<OpenedVault> {
    return openWithPasskey({
      factory: this.factory,
      name: "vault",
      unlock: (sealed) => unlockVault(sealed, this.options),
    });
  }

  async restore(): Promise<{ opened: OpenedVault; keyId: string }> {
    const you = await unlockAsYou(account.records.get(KEYWEB_SHARING_APP_ID)!, this.options);
    const opened = await openWithPasskey({
      factory: this.factory,
      name: "vault",
      unlock: async () => you.vault,
    });
    await new RememberedSharingKey(opened.storage, opened.cipher).remember(you.sharing);
    return { opened, keyId: you.identity.publicKey.keyId };
  }

  async whoAmI(opened: OpenedVault, code?: Uint8Array): Promise<string> {
    const identity = createQuietSharingIdentity({
      ...this.options,
      store: account,
      remembered: new RememberedSharingKey(opened.storage, opened.cipher),
      spare: opened.sharing,
      ...(code ? { withoutAsking: () => identityFromKeptCode(account, code) } : {}),
    });
    return (await identity.getOrCreate()).publicKey.keyId;
  }
}

beforeAll(() => {
  (globalThis as { location?: unknown }).location ??= { hostname: rpId };
});

beforeEach(() => {
  account = new Account();
  hands = new Authenticator();
});

describe("the prompts somebody sees", () => {
  it("is one, and one passkey, to set up a new account", async () => {
    const laptop = new Browser(hands);
    await laptop.whoAmI(await laptop.open());
    expect(hands.prompts).toBe(1);
    expect(hands.made).toHaveLength(1);
  });

  it("is one each time after that", async () => {
    const laptop = new Browser(hands);
    const me = await laptop.whoAmI(await laptop.open());
    for (const _ of [1, 2, 3]) {
      hands.prompts = 0;
      expect(await laptop.whoAmI(await laptop.open())).toBe(me);
      expect(hands.prompts).toBe(1);
    }
  });

  it("is one to set up a second browser, which makes no passkey of its own", async () => {
    const laptop = new Browser(hands);
    const me = await laptop.whoAmI(await laptop.open());

    const elsewhere = Authenticator.sharing(hands);
    const desktop = new Browser(elsewhere);
    const { opened, keyId } = await desktop.restore();
    expect(keyId).toBe(me);
    expect(await desktop.whoAmI(opened)).toBe(me);
    expect(elsewhere.prompts).toBe(1);
    expect(elsewhere.made).toEqual([]);

    elsewhere.prompts = 0;
    expect(await desktop.whoAmI(await desktop.open())).toBe(me);
    expect(elsewhere.prompts).toBe(1);
  });

  it("is one more, once, for a browser from before the key was kept", async () => {
    // Two passkeys, as every browser had until now.
    const laptop = new Browser(hands);
    const first = await laptop.open();
    const separate = new PasskeyProtectedSharingIdentityProvider({
      appId: KEYWEB_SHARING_APP_ID,
      passkeyProvider: createWebPasskeyProvider(keywebSharingProfile, laptop.options),
      store: account,
      locks: null,
    });
    const me = (await separate.getOrCreate()).publicKey.keyId;
    expect(hands.made).toHaveLength(2);
    first.storage.close();

    hands.prompts = 0;
    expect(await laptop.whoAmI(await laptop.open())).toBe(me);
    expect(hands.prompts).toBe(2);
    hands.prompts = 0;
    expect(await laptop.whoAmI(await laptop.open())).toBe(me);
    expect(hands.prompts).toBe(1);
  });
});

describe("when the key that was kept no longer fits", () => {
  it("asks again for a record replaced on another device", async () => {
    const laptop = new Browser(hands);
    await laptop.whoAmI(await laptop.open());

    const other = new Account();
    const replaced = createQuietSharingIdentity({
      ...laptop.options, store: other, remembered: null, spare: null,
    });
    const now = (await replaced.getOrCreate()).publicKey.keyId;
    await account.save(other.records.get(KEYWEB_SHARING_APP_ID)!);

    hands.prompts = 0;
    expect(await laptop.whoAmI(await laptop.open())).toBe(now);
    expect(hands.prompts).toBe(2);
  });

  it("asks again when what was kept is wrong, and keeps the right one", async () => {
    const laptop = new Browser(hands);
    const opened = await laptop.open();
    const me = await laptop.whoAmI(opened);
    const record = account.records.get(KEYWEB_SHARING_APP_ID)!;
    const memory = new RememberedSharingKey(opened.storage, opened.cipher);
    await memory.remember({
      metadata: {
        credentialId: record.credentialId,
        rpId,
        prfInput: new Uint8Array(Buffer.from(record.prfInput, "base64url")),
        kdfSalt: new Uint8Array(Buffer.from(record.kdfSalt, "base64url")),
      },
      key: new Uint8Array(32),
    });
    hands.prompts = 0;
    expect(await laptop.whoAmI(opened)).toBe(me);
    expect(hands.prompts).toBe(1);
    expect(await laptop.whoAmI(opened)).toBe(me);
    expect(hands.prompts).toBe(1);
  });

  it("is not left readable in the browser's storage", async () => {
    const laptop = new Browser(hands);
    const opened = await laptop.open();
    await laptop.whoAmI(opened);
    const stored = JSON.stringify(await opened.storage.readMeta("sharing-key"));
    expect(stored).toContain("ciphertext");
    expect(stored).not.toContain(account.records.get(KEYWEB_SHARING_APP_ID)!.kdfSalt);
  });
});

describe("a browser set up with the printed code, its passkey lost", () => {
  const code = Uint8Array.from(Buffer.from(fixture.secretBase64, "base64"));

  it("is still you at the next unlock, without asking for the lost passkey", async () => {
    // The account's record is locked by a passkey nobody has any more.
    await account.save({ ...fixture.record, appId: KEYWEB_SHARING_APP_ID, credentialId: "bG9zdA", rpId });
    await account.save(fixture.record);
    const laptop = new Browser(hands);
    const opened = await laptop.open();
    hands.prompts = 0;
    expect(await laptop.whoAmI(opened, code)).toBe(fixture.keyId);
    expect(hands.prompts).toBe(0);
  });

  it("does not stay somebody the account has replaced", async () => {
    const laptop = new Browser(hands);
    const opened = await laptop.open();
    const now = await laptop.whoAmI(opened);
    await account.save(fixture.record);
    expect(account.records.has(KEYWEB_RECOVERY_APP_ID)).toBe(true);
    expect(await identityFromKeptCode(account, code)).toBeNull();
    expect(await laptop.whoAmI(opened, code)).toBe(now);
  });
});
