package app.keyweb.sharing

import app.keyweb.data.MetaRow
import app.keyweb.data.VaultDao
import app.keyweb.vault.Base64Url
import app.keyweb.vault.VaultCipher
import app.keyweb.vault.hkdfSha256
import com.keyneom.synckit.core.Authorization
import com.keyneom.synckit.crypto.V1KeyMetadata
import com.keyneom.synckit.sharing.DriveAppDataProtectedSharingIdentityStore
import com.keyneom.synckit.sharing.ProtectedSharingIdentityCrypto
import com.keyneom.synckit.sharing.ProtectedSharingIdentityStore
import com.keyneom.synckit.sharing.ProtectedSharingIdentityV1
import com.keyneom.synckit.sharing.SharingIdentity
import java.security.SecureRandom
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Who you are to somebody you share a keyring with.
 *
 * The vault key is symmetric — it is how *you* open *your* passwords, and it
 * cannot be given to anyone without giving them everything. Sharing needs the
 * other shape: a keypair, so a keyring's content key can be wrapped for one
 * specific person, and so what they receive can be proved to have come from
 * you.
 *
 * A direct counterpart of `packages/web/src/vault/sharing/identity.ts`, and it
 * has to be: the browser and the phone must be the **same participant**, or
 * one person appears as two and cannot open the keyrings they shared
 * themselves.
 */

/** The app id the record is filed under. Same string on both platforms. */
const val KEYWEB_SHARING_APP_ID = "keyweb"

/**
 * How the recovery secret opens an identity.
 *
 * The ordinary lock is the passkey's, in `SharingPasskey.kt`. This is the
 * other one: the lock the printed code opens, and what every record was
 * wrapped with before the phone could use a passkey. Those still have to open.
 *
 * This label is what separates this key from the vault content key the same
 * secret also derives. It must match the web's `hkdfInfo` exactly.
 */
private const val HKDF_INFO = "keyweb-sharing-identity-wrap-v1"

private const val SALT_BYTES = 32
private const val KEY_BYTES = 32

/**
 * The credential fields are meaningless on this path — no passkey is
 * involved — but the record format requires them, and naming the path makes a
 * stored record self-describing rather than merely valid.
 */
/**
 * Where the recovery lock on the identity is kept, beside the passkey one.
 *
 * Its own app id so the two records sit side by side in app-data and neither
 * overwrites the other.
 */
const val RECOVERY_APP_ID = "keyweb-recovery"

/** What a record wrapped by the printed code calls itself. */
private const val LEGACY_CREDENTIAL_ID = "recovery"
private const val RP_ID = "keyweb"

class SharingIdentityMissing(
    message: String = "This device has no sharing key yet.",
) : Exception(message)

/**
 * Where the wrapped identity is kept.
 *
 * Two places, and the order of the two reads is the whole design.
 *
 * `drive.appdata` is authoritative, because it is per Google account rather
 * than per device: sign in on another device and the identity is already
 * there, so both are the same participant and neither has to be added to
 * anything.
 *
 * But reading it needs the network, and a shared keyring has to open on a
 * train. So a device that has already fetched it keeps its own copy and reads
 * that first. The copy is the *wrapped* blob — unreadable without the recovery
 * secret — which is the same reason it is safe to leave in Drive at all.
 *
 * Absent and unreachable are kept strictly apart. Returning null for a network
 * failure would tell the caller no identity exists, and the caller would
 * respond by generating one: a second identity for the same person, holding
 * none of the grants the first one has. So an unreachable Drive throws.
 */
class KeywebSharingIdentityStore(
    private val local: ProtectedSharingIdentityStore,
    private val remote: ProtectedSharingIdentityStore,
) : ProtectedSharingIdentityStore {

    override suspend fun load(appId: String): ProtectedSharingIdentityV1? {
        local.load(appId)?.let { return it }
        val stored = remote.load(appId) ?: return null
        // Best effort: failing to cache is a slower next start, not a failure.
        runCatching { local.save(stored) }
        return stored
    }

    override suspend fun save(record: ProtectedSharingIdentityV1) {
        // Drive first. A local-only identity would look established to this
        // device while the next one to sign in found nothing and made its own.
        remote.save(record)
        local.save(record)
    }

    override suspend fun delete(appId: String) {
        remote.delete(appId)
        local.delete(appId)
    }

    /**
     * Take the account's record in place of this device's copy, if it changed.
     *
     * Recovering with the printed code elsewhere puts a new key in the
     * account and takes the old one off every keyring; a device that only
     * ever read its own copy would keep offering the old key for ever.
     */
    suspend fun refresh(appId: String) {
        val stored = remote.load(appId) ?: return
        if (stored != local.load(appId)) local.save(stored)
    }
}

/**
 * The key around your sharing identity, kept on this phone after the first time.
 *
 * Every unlock asked for the passkey a second time, seconds after a
 * fingerprint, because the key it gives was thrown away at each lock. It is
 * kept here instead, sealed by the key the fingerprint opens.
 *
 * Nothing new is trusted to the phone by this. It already keeps the recovery
 * secret under the same lock, and that opens the same identity.
 *
 * Kept with the record it belongs to. Recovering on another device replaces
 * the record, and a key for the old one must not be offered for the new: the
 * passkey is asked for once more, as it should be.
 */
class RememberedSharingKey(
    private val dao: VaultDao,
    private val cipher: VaultCipher,
) {
    @Serializable
    private data class Kept(val credentialId: String, val kdfSalt: String, val prfInput: String, val key: String)

    suspend fun keyFor(record: ProtectedSharingIdentityV1): ByteArray? = runCatching {
        val kept = Json.decodeFromString(
            Kept.serializer(),
            cipher.open(dao.meta(SHARING_KEY_META) ?: return null),
        )
        val same = kept.credentialId == record.credentialId &&
            kept.kdfSalt == record.kdfSalt &&
            kept.prfInput == record.prfInput
        if (same) base64UrlToBytes(kept.key) else null
    }.getOrNull()

    suspend fun remember(record: ProtectedSharingIdentityV1, key: ByteArray) {
        val kept = Kept(record.credentialId, record.kdfSalt, record.prfInput, Base64Url.encode(key))
        dao.putMeta(
            MetaRow(SHARING_KEY_META, cipher.seal(Json.encodeToString(Kept.serializer(), kept))),
        )
    }

    private companion object {
        const val SHARING_KEY_META = "sharing-wrapping-key"
    }
}

/**
 * Loads the sharing identity, or makes the one and only one.
 *
 * Kept warm once unlocked, because every operation touching a shared keyring
 * needs it. Dropped by [clear], which locking the vault calls.
 */
class KeywebSharingIdentity(
    private val store: ProtectedSharingIdentityStore,
    /**
     * The key this identity is wrapped with, derived from the passkey.
     *
     * The same passkey that opens the vault, through the sharing profile whose
     * HKDF label the web shares — so this phone and a browser derive one
     * identity rather than one each. That is the whole point of keeping the
     * record in the account's app-data folder, and it was undone by wrapping
     * with the printed recovery code, which only the device that minted it
     * ever had.
     */
    private val passkey: SharingKeySource,
    /**
     * The vault's recovery secret, for a record wrapped before the passkey was
     * used. Migrating it needs this; nothing else does.
     */
    private val secret: suspend () -> ByteArray,
    /** The key from last time, so the passkey is not asked for at every unlock. */
    private val remembered: RememberedSharingKey? = null,
    private val appId: String = KEYWEB_SHARING_APP_ID,
    private val random: SecureRandom = SecureRandom(),
) {
    private val gate = Mutex()

    @Volatile
    private var cached: SharingIdentity? = null

    /** True once unlocked, so callers can skip work that would need the vault. */
    val warm: Boolean get() = cached != null

    /** The existing identity. Throws [SharingIdentityMissing] if there is none. */
    suspend fun get(): SharingIdentity = load(create = false)

    /** The existing identity, creating it the first time. */
    suspend fun getOrCreate(): SharingIdentity = load(create = true)

    fun clear() {
        cached = null
    }

    /**
     * One at a time, whatever asks.
     *
     * Unwrapping needs the recovery secret, which needs the vault open. Letting
     * a background sync and a share flow each ask separately is how one of them
     * fails on a prompt the person never saw.
     */
    private suspend fun load(create: Boolean): SharingIdentity {
        cached?.let { return it }
        return gate.withLock {
            cached?.let { return@withLock it }
            val identity = loadUnlocked(create)
            cached = identity
            ensureRecoveryLock(identity)
            identity
        }
    }

    private suspend fun loadUnlocked(create: Boolean): SharingIdentity {
        val stored = store.load(appId)

        if (stored != null) {
            // Parsed rather than trusted: the record comes back from Drive, and
            // a malformed one must fail as a bad record rather than as a crypto
            // error somewhere further in.
            val record = ProtectedSharingIdentityCrypto.parse(stored)

            /*
             * A record from before the passkey wrapped it.
             *
             * Re-wrapped in place, never regenerated: the keypair inside is
             * what every person this vault has shared with has pinned, and a
             * fresh one would leave them trusting a key nobody holds. Only a
             * device that has the printed code can do this, which is the
             * device that minted it — after which every other device of theirs
             * opens the record with its passkey and needs no code at all.
             *
             * Not done from here. This runs in the background at unlock, and
             * a passkey sheet nobody asked for teaches people to dismiss them.
             * [addPasskey] does it from the notice that says what is missing.
             */
            if (record.credentialId == LEGACY_CREDENTIAL_ID) {
                return ProtectedSharingIdentityCrypto.unlock(
                    record,
                    wrapping(secret(), base64UrlToBytes(record.kdfSalt)),
                )
            }

            // The key kept from last time, if it is this record's and still
            // opens it. Anything else is what the passkey is for.
            remembered?.keyFor(record)?.let { key ->
                runCatching { ProtectedSharingIdentityCrypto.unlock(record, key) }
                    .getOrNull()
                    ?.let { return it }
            }
            val key = passkey.keyFor(record)
            val identity = ProtectedSharingIdentityCrypto.unlock(record, key)
            remember(record, key)
            return identity
        }
        if (!create) throw SharingIdentityMissing()
        return keep(passkey.create(appId))
    }

    /** Store a record just made, and the key to it. The record first: it is the one that matters. */
    private suspend fun keep(made: WrappedIdentity): SharingIdentity {
        store.save(made.result.record)
        remember(made.result.record, made.key)
        return made.result.identity
    }

    /** Failing to remember costs a prompt next time, never the thing being done. */
    private suspend fun remember(record: ProtectedSharingIdentityV1, key: ByteArray) {
        runCatching { remembered?.remember(record, key) }
    }

    /**
     * Whether another device of yours can become you with a passkey.
     *
     * False only for a record wrapped with the printed code alone, which a
     * browser cannot open without being handed the piece of paper.
     */
    suspend fun opensWithPasskey(): Boolean =
        store.load(appId)?.let { it.credentialId != LEGACY_CREDENTIAL_ID } ?: false

    /** Put a passkey on an identity only the printed code opens. Asks for one. */
    suspend fun addPasskey() {
        val identity = getOrCreate()
        if (opensWithPasskey()) return
        gate.withLock { cached = keep(passkey.wrap(appId, identity)) }
    }

    /**
     * A second lock on the same identity, opened by the printed recovery code.
     *
     * Every keyring now lives in its own file, with its key wrapped to its
     * participants — and you are a participant on every one of yours. So the
     * recovery code does not need to be a reader of each file, and there is no
     * second copy of anything to keep current: it only needs to be able to
     * make you *you* again on a device that has lost the passkey. It does that
     * by unwrapping this record, which holds the very keypair the passkey
     * record does.
     *
     * Written by a device that holds both — which is the phone that minted
     * the code — and never regenerated: the keypair is what everyone you have
     * shared with has pinned. Best effort, like the migration above, because
     * failing to write the spare key must not stop you using the real one.
     */
    private suspend fun ensureRecoveryLock(identity: SharingIdentity) {
        runCatching {
            if (store.load(RECOVERY_APP_ID) != null) return
            val code = secret()
            val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
            val metadata = V1KeyMetadata(
                credentialId = LEGACY_CREDENTIAL_ID,
                rpId = RP_ID,
                prfInput = ByteArray(SALT_BYTES).also(random::nextBytes),
                kdfSalt = salt,
            )
            val locked = ProtectedSharingIdentityCrypto.create(
                RECOVERY_APP_ID,
                metadata,
                wrapping(code, salt),
                identity,
            )
            store.save(locked.record)
        }
    }

    /**
     * Become yourself again from the printed code alone.
     *
     * For a device with no passkey that works — a new phone, a reset, a lost
     * account passkey. The recovery record gives back the same keypair, and
     * a fresh passkey is wrapped around it so this device never needs the code
     * again. Nothing is regenerated, so every file you are on still opens.
     */
    suspend fun recoverWith(code: ByteArray): SharingIdentity = gate.withLock {
        val stored = store.load(RECOVERY_APP_ID) ?: throw SharingIdentityMissing()
        val identity = unlockRecoveryLock(stored, code)
        runCatching { keep(passkey.wrap(appId, identity)) }
        cached = identity
        identity
    }

    /** Pick up a key replaced on another device, for the next unlock. */
    suspend fun refreshFromAccount() {
        (store as? KeywebSharingIdentityStore)?.refresh(appId)
    }

    /**
     * Become a participant again through the recovery key on your files.
     *
     * For an account the code never wrote a lock for. A new passkey and a new
     * key under it; [rotate] has the recovery key sign that key in where the
     * lost one was, acting as the new key throughout — which is why it is
     * held here before [rotate] runs. Saved only once the rotation has landed,
     * so a failure leaves the account's record as it was.
     */
    suspend fun recoverWithRecoveryKey(rotate: suspend (SharingIdentity) -> Unit): SharingIdentity =
        gate.withLock {
            val created = passkey.create(appId)
            cached = created.result.identity
            try {
                rotate(created.result.identity)
            } catch (cause: Exception) {
                cached = null
                throw cause
            }
            keep(created)
        }

    /**
     * The lock the printed code opens, as it stands in the account.
     *
     * For a backup file, which carries it so the file opens with the code and
     * nothing else. Null until a phone holding the code has written one.
     */
    suspend fun recoveryLock(): ProtectedSharingIdentityV1? =
        store.load(RECOVERY_APP_ID)?.let(ProtectedSharingIdentityCrypto::parse)

    companion object {
        /**
         * A short code people can read to each other.
         *
         * Not decoration. The link-carried exchange is only as trustworthy as
         * the channel it travelled over, and the one defence against a swapped
         * invitation is the two of them comparing this out loud. A port of the
         * web's `sharingKeyFingerprint`, so both show the same one.
         */
        fun fingerprint(keyId: String): String =
            base64UrlToBytes(keyId)
                .take(12)
                .joinToString("") { "%02x".format(it) }
                .chunked(4)
                .joinToString("-")

        /** The app-data half of the store, against the signed-in Google account. */
        fun driveStore(
            authorization: suspend () -> Authorization,
        ): ProtectedSharingIdentityStore =
            DriveAppDataProtectedSharingIdentityStore({ authorization() })
    }
}

private fun wrapping(secret: ByteArray, salt: ByteArray): ByteArray =
    hkdfSha256(secret, salt, HKDF_INFO.toByteArray(Charsets.UTF_8), KEY_BYTES)

/**
 * Become yourself from the printed code and a recovery lock, wherever the lock
 * came from — the account's app-data folder, or a backup file.
 *
 * The same derivation the web's `unlockRecoveryIdentity` uses, so a lock
 * either one wrote opens on the other. Throws on the wrong code.
 */
internal fun unlockRecoveryLock(record: ProtectedSharingIdentityV1, code: ByteArray): SharingIdentity {
    val parsed = ProtectedSharingIdentityCrypto.parse(record)
    return ProtectedSharingIdentityCrypto.unlock(
        parsed,
        wrapping(code, base64UrlToBytes(parsed.kdfSalt)),
    )
}

/**
 * Base64url without padding, as every sync-kit field is encoded.
 *
 * `java.util.Base64` rather than `android.util.Base64`: the platform class is
 * an unimplemented stub in a JVM unit test and throws rather than decoding, so
 * using it here would make the identity untestable off a device — which is
 * exactly where the cross-platform fixture has to be checked.
 */
internal fun base64UrlToBytes(value: String): ByteArray =
    java.util.Base64.getUrlDecoder().decode(value.trimEnd('='))
