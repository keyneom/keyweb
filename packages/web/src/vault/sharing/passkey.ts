import {
  base64UrlToBytes,
  bytesToBase64Url,
  type V1KeyMetadata,
} from "@keyneom/sync-kit/crypto";
import {
  WebPasskeyProvider,
  type WebPasskeyKeyMetadata,
  type WebPasskeyProviderOptions,
} from "@keyneom/sync-kit/keys/web-passkey";
import {
  PasskeyProtectedSharingIdentityProvider,
  type ProtectedSharingIdentityStore,
  type ProtectedSharingIdentityV1,
} from "@keyneom/sync-kit/sharing/web-passkey";
import type { WebCryptoSharingIdentity } from "@keyneom/sync-kit/sharing/web-crypto";
import type { VaultCipher } from "@keyweb/vault-idb";
import { KEYWEB_SHARING_APP_ID, keywebSharingProfile, type SharingIdentityLike } from "./identity";

/**
 * Your sharing key, without a passkey prompt each time.
 *
 * Opening Keyweb used to ask twice: once for this browser's copy, and again a
 * moment later for the sharing key every file in the backup is wrapped to. The
 * key the second one gave was thrown away at each lock.
 *
 * Two things end that. The key is kept, sealed inside the copy the first
 * prompt opens. And where there is no sharing key yet, it is made under the
 * passkey that was just used, instead of under another one.
 */

/** The key around a sharing identity, as bytes, and the record it is for. */
export type SharingWrappingKey = { metadata: WebPasskeyKeyMetadata; key: Uint8Array };

/** Where the sealed key is kept beside this browser's copy. */
export const SHARING_KEY = "sharing-key";

/**
 * The bytes a passkey's secret gives for wrapping a sharing identity.
 *
 * The same derivation sync-kit does, stopped one step short: it hands back a
 * key that cannot be exported, and this one has to be sealed and kept. An
 * exportable key is never made, only bytes that are sealed at once.
 */
export async function sharingKeyBytes(secret: Uint8Array, salt: Uint8Array): Promise<Uint8Array> {
  const material = await crypto.subtle.importKey("raw", Uint8Array.from(secret), "HKDF", false, [
    "deriveBits",
  ]);
  const bits = await crypto.subtle.deriveBits(
    {
      name: "HKDF",
      hash: "SHA-256",
      salt: Uint8Array.from(salt),
      info: new TextEncoder().encode(keywebSharingProfile.hkdfInfo),
    },
    material,
    256,
  );
  return new Uint8Array(bits);
}

export function importSharingKey(bytes: Uint8Array): Promise<CryptoKey> {
  return crypto.subtle.importKey("raw", Uint8Array.from(bytes), "AES-GCM", false, [
    "encrypt",
    "decrypt",
  ]);
}

export function recordMetadata(record: ProtectedSharingIdentityV1): V1KeyMetadata {
  return {
    credentialId: record.credentialId,
    rpId: record.rpId,
    prfInput: base64UrlToBytes(record.prfInput),
    kdfSalt: base64UrlToBytes(record.kdfSalt),
  };
}

type Meta = {
  readMeta(key: string): Promise<unknown>;
  writeMeta(key: string, value: unknown): Promise<void>;
};

/**
 * The sharing key as this browser keeps it.
 *
 * Kept with the record it belongs to. Recovering on another device replaces
 * the record, and a key for the old one must not be offered for the new: the
 * passkey is asked for once more, as it should be.
 *
 * Failing to read or write it costs a prompt and nothing else, so neither is
 * ever reported.
 */
export class RememberedSharingKey {
  readonly #meta: Meta;
  readonly #cipher: VaultCipher;

  constructor(meta: Meta, cipher: VaultCipher) {
    this.#meta = meta;
    this.#cipher = cipher;
  }

  async keyFor(metadata: V1KeyMetadata): Promise<Uint8Array | null> {
    try {
      const sealed = await this.#meta.readMeta(SHARING_KEY);
      if (!sealed) return null;
      const kept = (await this.#cipher.openOp(sealed)) as unknown as { record: string; key: string };
      return kept.record === recordName(metadata) ? base64UrlToBytes(kept.key) : null;
    } catch {
      return null;
    }
  }

  async remember({ metadata, key }: SharingWrappingKey): Promise<void> {
    try {
      const kept = { record: recordName(metadata), key: bytesToBase64Url(key) };
      await this.#meta.writeMeta(SHARING_KEY, await this.#cipher.sealOp(kept as never));
    } catch {
      // Asked for again next time.
    }
  }

  async forget(): Promise<void> {
    await this.#meta.writeMeta(SHARING_KEY, null).catch(() => undefined);
  }
}

function recordName(metadata: V1KeyMetadata): string {
  return [
    metadata.credentialId,
    bytesToBase64Url(metadata.prfInput),
    bytesToBase64Url(metadata.kdfSalt),
  ].join(".");
}

type SharingKeyOptions = Omit<WebPasskeyProviderOptions<CryptoKey>, "deriveKey"> & {
  store: ProtectedSharingIdentityStore;
  remembered: RememberedSharingKey | null;
  /** Derived when this browser's copy was opened, for an account with no sharing key yet. */
  spare: SharingWrappingKey | null;
  /** Some other way in that asks nobody anything, tried before the passkey is. */
  withoutAsking?: () => Promise<WebCryptoSharingIdentity | null>;
};

/** The passkey, asked only when nothing already in hand will do. */
class QuietPasskeyProvider extends WebPasskeyProvider<CryptoKey> {
  readonly #remembered: RememberedSharingKey | null;
  readonly #spare: SharingWrappingKey | null;
  readonly #derived: { salt: Uint8Array; key: Uint8Array }[];
  /** The key behind the last answer, to be kept once it has opened something. */
  last: SharingWrappingKey | null = null;
  usedRemembered = false;

  constructor({ remembered, spare, ...options }: Omit<SharingKeyOptions, "store">) {
    const derived: { salt: Uint8Array; key: Uint8Array }[] = [];
    super(keywebSharingProfile, {
      ...options,
      deriveKey: async (secret, salt) => {
        const key = await sharingKeyBytes(secret, salt);
        derived.push({ salt, key });
        return importSharingKey(key);
      },
    });
    this.#derived = derived;
    this.#remembered = remembered;
    this.#spare = spare;
  }

  override async unlockMetadata(metadata: V1KeyMetadata): Promise<CryptoKey> {
    const kept = this.usedRemembered ? null : await this.#remembered?.keyFor(metadata);
    if (kept) {
      this.usedRemembered = true;
      return importSharingKey(kept);
    }
    const key = await super.unlockMetadata(metadata);
    this.#note(metadata);
    return key;
  }

  override async create(): Promise<{ metadata: WebPasskeyKeyMetadata; key: CryptoKey }> {
    if (this.#spare) {
      this.last = this.#spare;
      return { metadata: this.#spare.metadata, key: await importSharingKey(this.#spare.key) };
    }
    const created = await super.create();
    this.#note(created.metadata);
    return created;
  }

  #note(metadata: WebPasskeyKeyMetadata) {
    const derived = this.#derived.pop();
    this.last = derived ? { metadata, key: derived.key } : null;
  }
}

/** Your sharing identity, asking for the passkey only when it has to. */
export function createQuietSharingIdentity(options: SharingKeyOptions): SharingIdentityLike {
  const { store, withoutAsking, ...forPasskey } = options;
  const passkey = new QuietPasskeyProvider(forPasskey);
  const provider = new PasskeyProtectedSharingIdentityProvider({
    appId: KEYWEB_SHARING_APP_ID,
    passkeyProvider: passkey,
    store,
  });
  let already: WebCryptoSharingIdentity | null = null;
  // One at a time: a sync and a share flow asking together is two prompts, the
  // second arriving while the first is still on screen.
  let opening: Promise<WebCryptoSharingIdentity> | null = null;

  const open = async (): Promise<WebCryptoSharingIdentity> => {
    already ??= (await withoutAsking?.().catch(() => null)) ?? null;
    if (already) return already;
    let identity: WebCryptoSharingIdentity;
    try {
      identity = await provider.getOrCreate();
    } catch (cause) {
      if (!passkey.usedRemembered) throw cause;
      // What was kept did not open it. Back to asking.
      await options.remembered?.forget();
      identity = await provider.getOrCreate();
    }
    // Only now: a key that has opened nothing is not worth keeping.
    if (passkey.last) {
      await options.remembered?.remember(passkey.last);
      passkey.last = null;
    }
    return identity;
  };

  return {
    getOrCreate: () => {
      opening ??= open().finally(() => {
        opening = null;
      });
      return opening;
    },
    clear: () => {
      already = null;
      provider.clear();
    },
  };
}
