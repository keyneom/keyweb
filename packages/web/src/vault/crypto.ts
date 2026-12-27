import {
  createV1EnvelopeCrypto,
  encryptSyncEnvelopeV1,
  createWebCryptoBackend,
  deriveContentKey,
  parseSyncEnvelopeV1,
  type SyncEnvelopeV1,
  type V1KeyMetadata,
} from "@keyneom/sync-kit/crypto";
import { WebPasskeyProvider, type WebPasskeyKeyMetadata } from "@keyneom/sync-kit/keys/web-passkey";
import type { WebCryptoSharingIdentity } from "@keyneom/sync-kit/sharing/web-crypto";
import {
  unlockProtectedSharingIdentityV1,
  type ProtectedSharingIdentityV1,
} from "@keyneom/sync-kit/sharing/web-passkey";
import type { SyncCodec } from "@keyneom/sync-kit/core";
import {
  fingerprint,
  mergeVaults,
  type VaultOp,
  type VaultState,
} from "@keyweb/vault-core";
import type { VaultCipher } from "@keyweb/vault-idb";
import { keywebRpId, keywebV1Profile } from "./profile";
import { keywebSharingProfile } from "./sharing/identity";
import {
  importSharingKey,
  recordMetadata,
  sharingKeyBytes,
  type SharingWrappingKey,
} from "./sharing/passkey";

/**
 * Encryption at rest, keyed by a passkey.
 *
 * The vault must not sit in IndexedDB as plaintext: GitHub Pages project sites
 * share one origin, so any other page on that origin can open this database.
 * The stored form is a sync-kit v1 envelope, which is self-describing — it
 * carries the credential id and KDF salt needed to unlock it — and is the same
 * envelope format the encrypted Drive backup will use.
 *
 * The key is AES-GCM, non-extractable, derived from the passkey's PRF output.
 * It lives in memory only and is dropped on lock.
 */

const backend = createWebCryptoBackend();

/** Envelope crypto only calls serialize/parse; merge and fingerprint are
 *  required by the type and unused on this path. */
const stateCodec: SyncCodec<VaultState> = {
  serialize: (value) => value,
  parse: (value) => value as VaultState,
  merge: mergeVaults,
  fingerprint,
};

const opCodec: SyncCodec<VaultOp> = {
  serialize: (value) => value,
  parse: (value) => value as VaultOp,
  merge: (local) => local,
  fingerprint: (value) => value.opId,
};

const stateCrypto = createV1EnvelopeCrypto(keywebV1Profile, stateCodec, backend);
const opCrypto = createV1EnvelopeCrypto(keywebV1Profile, opCodec, backend);

export type UnlockedVault = {
  cipher: VaultCipher;
  /** Drop the key from memory. The vault becomes unreadable until unlocked. */
  lock(): void;
  /**
   * A key for wrapping a sharing identity, from the same touch.
   *
   * Used only for an account that has no sharing identity yet, so that making
   * one does not mean another passkey and another prompt.
   */
  sharing?: SharingWrappingKey;
};

export function passkeySupported(): boolean {
  return (
    typeof window !== "undefined" &&
    window.isSecureContext &&
    typeof window.PublicKeyCredential === "function"
  );
}

/**
 * Unlock, or set up on first run.
 *
 * Pass the raw stored state row. When it is null this is a first run and a new
 * passkey is created; otherwise the existing envelope names the credential to
 * unlock with, and the browser prompts for it.
 */
export type UnlockOptions = {
  rpId?: string;
  /** Injectable so the crypto path can be tested without an authenticator. */
  navigator?: Navigator;
  secureContext?: () => boolean;
};

export async function unlockVault(
  sealedState: unknown | null,
  options: UnlockOptions = {},
): Promise<UnlockedVault> {
  const injected = options.navigator !== undefined;
  if (!injected && !passkeySupported()) {
    throw new Error(
      "This browser can't protect your vault with a passkey. Keyweb needs a secure connection and passkey support.",
    );
  }

  // The passkey gives one secret per touch, and any number of keys can be
  // derived from it. Both are taken now, because asking again is a prompt.
  const sharingSalt = backend.randomBytes(32);
  let sharingKey: Uint8Array | null = null;
  const keyProvider = new WebPasskeyProvider<CryptoKey>(keywebV1Profile, {
    ...passkeyOptions(options),
    deriveKey: async (secret, salt) => {
      sharingKey = await sharingKeyBytes(secret, sharingSalt);
      return deriveContentKey(keywebV1Profile, secret, salt, backend);
    },
  });

  let key: CryptoKey;
  let metadata: WebPasskeyKeyMetadata;
  if (sealedState === null) {
    const created = await keyProvider.create();
    key = created.key;
    metadata = created.metadata;
  } else {
    const envelope = asEnvelope(sealedState);
    key = await keyProvider.unlock(envelope);
    metadata = stateCrypto.metadataFromEnvelope(envelope);
  }

  return {
    cipher: cipherWith(key, metadata),
    lock: () => keyProvider.clear(),
    ...(sharingKey
      ? { sharing: { metadata: { ...metadata, kdfSalt: sharingSalt }, key: sharingKey } }
      : {}),
  };
}

function passkeyOptions(options: UnlockOptions) {
  return {
    rpId: options.rpId ?? keywebRpId(),
    ...(options.navigator ? { navigator: options.navigator } : {}),
    ...(options.secureContext ? { secureContext: options.secureContext } : {}),
  };
}

function cipherWith(key: CryptoKey, metadata: V1KeyMetadata): VaultCipher {
  return {
    sealState: (state) => stateCrypto.encrypt(state, key, metadata),
    sealStateAt: (state, updatedAt) => sealAt(state, key, metadata, updatedAt),
    openState: (stored) => stateCrypto.decrypt(asEnvelope(stored), key),
    sealOp: (op) => opCrypto.encrypt(op, key, metadata),
    openOp: (stored) => opCrypto.decrypt(asEnvelope(stored), key),
  };
}

/**
 * Become yourself on a new browser, with one touch of the passkey you have.
 *
 * Opens your sharing identity, which every file in the backup is wrapped to,
 * and from the same touch gives this browser a lock for its own copy. So a new
 * browser needs neither a passkey of its own nor a second prompt, and from then
 * on the same passkey opens it every day.
 */
export async function unlockAsYou(
  record: ProtectedSharingIdentityV1,
  options: UnlockOptions = {},
): Promise<{ vault: UnlockedVault; identity: WebCryptoSharingIdentity; sharing: SharingWrappingKey }> {
  const vaultSalt = backend.randomBytes(32);
  let vaultKey: CryptoKey | null = null;
  let sharingKey: Uint8Array | null = null;
  const provider = new WebPasskeyProvider<CryptoKey>(keywebSharingProfile, {
    ...passkeyOptions(options),
    deriveKey: async (secret, salt) => {
      vaultKey = await deriveContentKey(keywebV1Profile, secret, vaultSalt, backend);
      sharingKey = await sharingKeyBytes(secret, salt);
      return importSharingKey(sharingKey);
    },
  });
  const metadata = recordMetadata(record);
  // Proved by opening it before anything is locked with the other key.
  const identity = await unlockProtectedSharingIdentityV1(
    record,
    await provider.unlockMetadata(metadata),
  );
  if (!vaultKey || !sharingKey) throw new Error("The passkey gave no key.");
  return {
    identity,
    sharing: { metadata, key: sharingKey },
    vault: {
      cipher: cipherWith(vaultKey, { ...metadata, kdfSalt: vaultSalt }),
      lock: () => provider.clear(),
    },
  };
}

function asEnvelope(value: unknown): SyncEnvelopeV1 {
  return parseSyncEnvelopeV1(
    typeof value === "string" ? value : JSON.stringify(value),
    keywebV1Profile,
  );
}


/**
 * The browser's local copy, locked by its own key.
 *
 * The local copy used to be locked by a key derived from the passkey, and
 * nothing else — so a browser whose passkey was unavailable could not open its
 * own copy of your passwords, even with the printed code in hand. Now the copy
 * is locked by a random key of its own, and that key is kept twice: once sealed
 * by the passkey, for every day, and once sealed to your identity, which the
 * recovery code can unlock with no network and no passkey at all.
 *
 * The envelopes it writes name themselves `local`, so a stored row says which
 * key it needs rather than implying a passkey that did not seal it.
 */
export async function createLocalCipher(
  localKey: Uint8Array,
  salt: Uint8Array,
  rpId: string = keywebRpId(),
): Promise<VaultCipher> {
  const metadata: V1KeyMetadata = {
    credentialId: "local",
    rpId,
    prfInput: new Uint8Array(32),
    kdfSalt: salt,
  };
  const key = await deriveContentKey(keywebV1Profile, localKey, salt, backend);
  return cipherWith(key, metadata);
}

/**
 * A cipher keyed by the printed recovery code rather than the passkey.
 *
 * Pass the existing recovery envelope to reuse its salt, so the same code keeps
 * opening the same backup. Omit it at setup, when a fresh salt is minted.
 */
export async function createRecoveryCipher(
  secret: Uint8Array,
  existing?: unknown,
  rpId: string = keywebRpId(),
): Promise<VaultCipher> {
  let metadata: V1KeyMetadata;
  if (existing) {
    metadata = stateCrypto.metadataFromEnvelope(asEnvelope(existing));
  } else {
    metadata = {
      // The credential fields are meaningless on this path -- there is no
      // passkey involved -- but the envelope format requires them, and naming
      // the path makes a stored envelope self-describing.
      credentialId: "recovery",
      rpId,
      prfInput: backend.randomBytes(32),
      kdfSalt: backend.randomBytes(32),
    };
  }
  const key = await deriveContentKey(
    keywebV1Profile,
    secret,
    metadata.kdfSalt,
    backend,
  );
  return cipherWith(key, metadata);
}

/**
 * Seal a vault with the time written in by the caller.
 *
 * `createV1EnvelopeCrypto`'s `encrypt` does not forward the clock, so this
 * reaches for the primitive underneath it, which does. Everything else about
 * the envelope — profile, codec, backend — is the same, so a copy sealed this
 * way is indistinguishable from any other except in carrying the moment the
 * *write* happened rather than the moment this particular envelope was built.
 */
function sealAt(
  state: VaultState,
  key: CryptoKey,
  metadata: V1KeyMetadata,
  updatedAt: string,
): Promise<SyncEnvelopeV1> {
  const at = new Date(updatedAt);
  return encryptSyncEnvelopeV1(state, key, metadata, keywebV1Profile, stateCodec, backend, {
    now: () => at,
  });
}
