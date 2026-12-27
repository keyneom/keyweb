package app.keyweb

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import android.content.IntentSender
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.fragment.app.FragmentActivity
import app.keyweb.data.DriveClient
import app.keyweb.data.DriveVaultRemote
import app.keyweb.data.DriveFiles
import app.keyweb.data.GoogleAuthorizer
import app.keyweb.data.RoomVaultStorage
import app.keyweb.data.VaultPasskey
import app.keyweb.data.SwitchableRemote
import app.keyweb.data.UnlockResult
import app.keyweb.data.VaultDatabase
import app.keyweb.data.VaultKeystore
import app.keyweb.data.VaultUnlock
import app.keyweb.data.GrantBrowser
import app.keyweb.data.needsAuthentication
import app.keyweb.data.resealHardwareRows
import app.keyweb.data.unlockedCipher
import app.keyweb.sharing.AcceptedShare
import app.keyweb.sharing.restorePlan
import app.keyweb.sharing.sealBackupFile
import app.keyweb.sharing.KEYWEB_LANDING_URL
import app.keyweb.sharing.KeywebSharing
import app.keyweb.sharing.KeywebSharingIdentity
import app.keyweb.sharing.IndexRemote
import app.keyweb.sharing.KeywebSharingIdentityStore
import app.keyweb.sharing.RememberedSharingKey
import app.keyweb.sharing.SharingPasskey
import app.keyweb.sharing.Member
import app.keyweb.sharing.PendingInvite
import app.keyweb.sharing.PrefsSharingIdentityStore
import app.keyweb.sharing.RoomSharedBackupRegistry
import app.keyweb.sharing.SharedKeyringRemote
import app.keyweb.sharing.ShareLinks
import app.keyweb.sharing.createKeywebSharingController
import com.keyneom.synckit.sharing.SharingDatasetFileV1
import com.keyneom.synckit.sharing.SharingInvitationV1
import com.keyneom.synckit.sharing.SharingPublicKeyResponseV1
import com.keyneom.synckit.sharing.SharingRole
import com.keyneom.synckit.sharing.encodeSharingDatasetFilesV1
import com.keyneom.synckit.sharing.SharedBackupController
import com.keyneom.synckit.core.Authorization
import app.keyweb.vault.AttachedFile
import app.keyweb.vault.VAULT_DOCUMENT
import app.keyweb.vault.Clock
import app.keyweb.vault.InvalidRecoveryCode
import app.keyweb.vault.Fields
import app.keyweb.vault.AccountPlan
import app.keyweb.vault.Authenticator
import app.keyweb.vault.CsvOmissions
import app.keyweb.vault.PlanReason
import app.keyweb.vault.csvOmissions
import app.keyweb.vault.exportCsv
import app.keyweb.vault.exportJson
import app.keyweb.vault.exportVault
import app.keyweb.vault.planAccounts
import app.keyweb.vault.ItemField
import app.keyweb.vault.NotAnAccountCode
import app.keyweb.vault.ScannedAccount
import app.keyweb.vault.isBlob
import app.keyweb.vault.ItemRecord
import app.keyweb.vault.PasswordGenerator
import app.keyweb.vault.PasswordRules
import app.keyweb.vault.RecoveryCode
import app.keyweb.vault.SavedRules
import app.keyweb.vault.RemoteUnavailableException
import app.keyweb.vault.SyncOutcome
import app.keyweb.vault.SyncStatus
import app.keyweb.vault.VaultEnvelopeCipher
import app.keyweb.vault.VaultState
import app.keyweb.vault.RemoteVaultStore
import app.keyweb.vault.VaultOp
import app.keyweb.vault.datasetOf
import app.keyweb.vault.VaultSync
import app.keyweb.vault.supersededAliases
import app.keyweb.vault.field
import app.keyweb.vault.kdbx.KdbxOversized
import app.keyweb.vault.kdbx.KdbxUnreadable
import app.keyweb.vault.kdbx.MAX_ATTACHMENT_BYTES
import app.keyweb.vault.kdbx.blobIdFor
import app.keyweb.vault.kdbx.importOperations
import app.keyweb.vault.kdbx.KdbxEntry
import app.keyweb.vault.kdbx.KdbxFile
import app.keyweb.vault.kdbx.KdbxReader
import app.keyweb.vault.kdbx.allFields
import app.keyweb.vault.kdbx.kdbxFieldsToItemFields
import app.keyweb.vault.kdbx.suggestedKeyringName
import app.keyweb.vault.HlcParts
import app.keyweb.vault.BLOB_KIND
import app.keyweb.vault.attachmentField
import app.keyweb.vault.decodeHlc
import app.keyweb.vault.encodeHlc
import app.keyweb.vault.kdbx.WrongMasterPassword
import app.keyweb.vault.emptyVault
import app.keyweb.vault.keyringLabel
import app.keyweb.vault.liveItems
import app.keyweb.vault.liveKeyrings
import app.keyweb.vault.visibleItems
import java.util.UUID
import app.keyweb.vault.VaultCipher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Where the backup setup flow has got to.
 *
 * Modelled as one value rather than a handful of booleans so the screen can
 * never render a combination that does not exist -- "connecting and also asking
 * for a code", say.
 */
enum class BackupStage {
    /** No backup. Everything is on this phone only, and the app says so. */
    OFF,

    /** Talking to Google, or waiting for the consent screen to come back. */
    CONNECTING,

    /**
     * Drive already holds a Keyweb backup protected by a code this phone does
     * not have. Minting a fresh one would retire the printed sheet, so it asks.
     */
    NEEDS_CODE,

    /**
     * This Google account has never held a Keyweb backup, and nor has this
     * phone got anything in it. Far likelier the wrong account than a first
     * backup, so it says so before starting one.
     */
    NOTHING_THERE,

    /** A code was just minted. Shown exactly once, for writing down. */
    SHOW_CODE,

    ON,
}

/** Your printed code as a key of yours on every keyring, as Settings shows it. */
data class RecoveryKeysUi(
    /** This phone has the printed code. */
    val holdsCode: Boolean = false,
    /** Recovery keys are on for this account. */
    val on: Boolean = false,
    val coverage: List<app.keyweb.sharing.RecoveryCoverage> = emptyList(),
    /** False until the first look, so Settings doesn't say "off" too early. */
    val checked: Boolean = false,
    val busy: Boolean = false,
)

data class BackupUiState(
    val stage: BackupStage = BackupStage.OFF,
    /** Non-null only in [BackupStage.SHOW_CODE], and never recoverable later. */
    val newCode: String? = null,
    val error: String? = null,
    val busy: Boolean = false,
    /** In [BackupStage.NEEDS_CODE]: the account's passkey would do as well. */
    val passkeyWouldDo: Boolean = false,
)

enum class ImportStage { CHOOSING, PASSWORD, PREVIEW, DONE }

/** Where the entries that are in no group should land. */
sealed interface UngroupedDestination {
    data class New(val name: String) : UngroupedDestination
    data class Existing(val keyringId: String) : UngroupedDestination
}

data class ImportUiState(
    val stage: ImportStage = ImportStage.CHOOSING,
    /** What Drive says this account has handed over. Never a local list. */
    val files: List<DriveFiles.DriveFile> = emptyList(),
    val openingName: String = "",
    val entryCount: Int = 0,
    val keyringNames: List<String> = emptyList(),
    /** How many entries sit at the database root, in no group. */
    val ungrouped: Int = 0,
    /** Where those go. Seeded from the file's name when the preview is built. */
    val ungroupedDestination: UngroupedDestination = UngroupedDestination.New(""),
    /** The keyrings already in the vault, to offer as a destination. */
    val existingKeyrings: List<Pair<String, String>> = emptyList(),
    val skipped: Int = 0,
    /** Files too large to carry, named so the person can keep their original. */
    val oversized: List<KdbxOversized> = emptyList(),
    /** How many earlier versions came across, for the preview to report. */
    val versions: Int = 0,
    /** How many attached files are coming, and how much they come to. */
    val attached: Int = 0,
    val attachedBytes: Long = 0,
    /** Files it lists that have nothing in them. */
    val unreadable: List<KdbxUnreadable> = emptyList(),
    /** Files taken off a password that are still in its history in KeePass. */
    val pastFiles: Int = 0,
    val importedCount: Int = 0,
    val busy: Boolean = false,
    val error: String? = null,
)

/**
 * One account read off a QR code, waiting to be told where to go.
 *
 * Held as a list of decisions rather than written as it is scanned, because a
 * Google Authenticator export arrives in pieces: a person with thirty accounts
 * gets three QR codes and no indication on screen that there is more than one.
 * Writing each code as it lands would mean a half-imported vault whenever
 * somebody stopped early, and would give them no chance to say where any of it
 * belongs.
 */
data class PendingAccount(
    /** Identity for deduplicating a code scanned twice, and for selection. */
    val key: String,
    val selected: Boolean = true,
    /**
     * Where this code is going, worked out over the whole batch at once.
     *
     * A second factor is a property of an account somebody already has, not a
     * new account — adding "GitHub" beside the GitHub password they have used
     * for years means the one they open out of habit is the one without the
     * code in it. But *which* password is a decision with no safe guess in it,
     * so `planAccounts` makes it under guarantees rather than by similarity,
     * and carries the reason so the row can say it before anything is written.
     */
    val plan: AccountPlan,
) {
    val account: ScannedAccount get() = plan.account
}

data class ScanUiState(
    val accounts: List<PendingAccount> = emptyList(),
    /** Which codes of this export have been read, so the screen can say. */
    val seen: Set<Int> = emptySet(),
    val total: Int = 1,
    val batchId: Int? = null,
    val addedTo: String? = null,
    val busy: Boolean = false,
    val error: String? = null,
) {
    val outstanding: Int get() = (total - seen.size).coerceAtLeast(0)
}

/** One candidate vault file, described without opening it. */
data class BackupFileChoice(
    val fileId: String,
    val modifiedAtMs: Long?,
    val chosen: Boolean,
    /** Size of the sealed file: a stub and a real vault are not alike. */
    val bytes: Long? = null,
    /** Whether this is the file this phone is actually reading and writing. */
    val inUse: Boolean = false,
)

enum class VaultPhase {
    /** Working out whether a vault already exists on this device. */
    CHECKING,

    /** A vault exists and needs authentication, or none exists and needs creating. */
    LOCKED,
    UNLOCKING,
    READY,

    /** No screen lock at all, so the Keystore cannot protect anything. */
    UNSUPPORTED,
}

data class VaultUiState(
    val phase: VaultPhase = VaultPhase.CHECKING,
    /**
     * Raise the unlock prompt without being asked.
     *
     * One shot, cleared the moment it is acted on. If it survived a
     * cancellation the sheet would reappear the instant it was dismissed, and
     * the app could not be put down.
     */
    val promptOnEntry: Boolean = false,
    /** True when this device has no vault yet, so unlocking means setting up. */
    val firstRun: Boolean = false,
    val error: String? = null,
    /** Why the lock screen is showing, when Keyweb locked itself. */
    val lockedNotice: String? = null,
    val vault: VaultState = emptyVault(),
    val status: SyncStatus = SyncStatus(),
    val items: List<ItemRecord> = emptyList(),
    val backupConfigured: Boolean = false,
    val recoveryKeys: RecoveryKeysUi = RecoveryKeysUi(),
    val backup: BackupUiState = BackupUiState(),
    /** Rule sets someone named and kept, alongside the built-in presets. */
    val savedRules: List<SavedRules> = emptyList(),
    val import: ImportUiState = ImportUiState(),
    val scan: ScanUiState = ScanUiState(),
    /** What the generator opens with: whatever was used last. */
    val lastRules: PasswordRules = PasswordRules(),
    val share: ShareUiState = ShareUiState(),
    /** Inviting somebody to several keyrings at once. Null when not doing that. */
    val multiShare: MultiShareUiState? = null,
    /** This person's own sharing key, once they have asked to see it. */
    val sharingKey: String? = null,
    /**
     * Keyrings somebody shared with this person as a reader.
     *
     * Empty unless something has actually been shared. The edit screen uses it
     * to stop a save that would be accepted here and refused at the Drive
     * file — which would look exactly like saving, and never arrive.
     */
    val readOnlyKeyrings: Set<String> = emptySet(),
    /** What can still be brought back. Null until somebody looks. */
    val deleted: List<app.keyweb.vault.DeletedItem>? = null,
    /** Keyrings someone else can read. Not "has a file": every keyring has one. */
    val sharedKeyrings: Set<String> = emptySet(),
    /**
     * The backup has no passkey copy this phone can open.
     *
     * Which means it opens on this phone and nowhere else — a browser would
     * need the printed code every time, and would never see a change made
     * here. True for every vault set up before the phone could hold a passkey.
     */
    val backupPhoneOnly: Boolean = false,
    /** Vault files to choose between, when the account holds more than one. */
    val backupFiles: List<BackupFileChoice> = emptyList(),
    val toast: String? = null,
    /** Shares waiting because their keyring id is already used on this phone. */
    val blockedJoins: List<app.keyweb.sharing.BlockedJoin> = emptyList(),
    /** Keyrings on the list whose passwords have never reached this phone. */
    val notArrived: Set<String> = emptySet(),
)

/** Where a share flow has got to, from either end of it. */
/**
 * One invitation covering several keyrings.
 *
 * Held apart from [ShareUiState], which is about one keyring and everything
 * known about it — members, who owns it, what is outstanding. This is a single
 * question asked once ("who, and what may they do") and a link to send, and
 * folding it into the other would make every screen that reads a keyring's
 * members have an opinion about which keyrings are selected.
 */
data class MultiShareUiState(
    val keyringIds: List<String>,
    val names: List<String>,
    val busy: Boolean = false,
    val link: String? = null,
    val error: String? = null,
)

enum class ShareStage {
    /** Nothing in progress; the sharing screens show what already is. */
    IDLE,

    /** Somebody opened a link that shares a keyring with this phone. */
    INVITED,

    /** Waiting for the browser to come back with the file grant. */
    AWAITING_GRANT,

    /** The reply is made and needs sending back to the person who invited. */
    REPLY_READY,

    /** A reply came back; waiting for the fingerprint check before wrapping. */
    CONFIRM_ACCEPT,

    /** A reply came back and is being turned into access. */
    ACCEPTING,

    /** Somebody was let in. */
    ACCEPTED,
}

data class ShareUiState(
    val stage: ShareStage = ShareStage.IDLE,
    /** The keyring the share screens are about, when one is open. */
    val keyringId: String? = null,
    val datasetId: String? = null,
    /** Everyone who can read it, once Drive has been asked. */
    val members: List<Member> = emptyList(),
    /** Null until Drive has answered: unknown is a real state, not a spinner. */
    val youOwnIt: Boolean? = null,
    val pending: List<PendingInvite> = emptyList(),
    /** A link waiting to be sent to somebody. */
    val link: String? = null,
    /** A handover link, once one has been made, so it can be copied out. */
    val handoverLink: String? = null,
    /** The invitation this phone was sent, while it is being decided on. */
    val invite: PendingShareInvite? = null,
    val accepted: AcceptedShare? = null,
    /** Shown before wrapping, so the fingerprint can still stop the share. */
    val preview: AcceptedShare? = null,
    /** This person's own key, for reading aloud on the reply screen. */
    val fingerprint: String? = null,
    /** Held so a failed accept can be retried without the link being sent again. */
    val reply: SharingPublicKeyResponseV1? = null,
    val busy: Boolean = false,
    val error: String? = null,
)

/** An invitation opened on this phone, held while the flow runs. */
data class PendingShareInvite(
    val invitation: SharingInvitationV1,
    val files: List<SharingDatasetFileV1>,
    val label: String?,
    val ownerEmail: String?,
    val role: SharingRole,
)

class VaultViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = app.getSharedPreferences("keyweb", android.content.Context.MODE_PRIVATE)
    private val database = VaultDatabase.open(app)

    private val _state = MutableStateFlow(VaultUiState())
    val state: StateFlow<VaultUiState> = _state.asStateFlow()

    private var sync: VaultSync? = null
    private var storage: RoomVaultStorage? = null

    /** Opens what this phone keeps, while Keyweb is unlocked. Null is locked. */
    private var cipher: VaultCipher? = null
    private var sharing: KeywebSharing? = null
    private var sharingController: SharedBackupController<VaultState>? = null
    private var sharingIdentity: KeywebSharingIdentity? = null

    private val authorizer = GoogleAuthorizer(app) { prefs.getString(GOOGLE_ACCOUNT_KEY, null) }
    private val remote = SwitchableRemote()

    /**
     * A consent screen Google wants shown. The Activity collects it and
     * launches it, because a ViewModel must not hold one.
     */
    /** What to run once Google's consent screen comes back. See [needsConsent]. */
    private var afterConsent: (() -> Unit)? = null

    private val _consent = MutableStateFlow<IntentSender?>(null)
    val consent: StateFlow<IntentSender?> = _consent.asStateFlow()

    /** Stable per-device id, so causal ordering survives a reinstall-free restart. */
    private fun deviceNode(): String =
        prefs.getString("device-node", null) ?: UUID.randomUUID().toString().take(8).also {
            prefs.edit().putString("device-node", it).apply()
        }

    /**
     * Do something somebody asked for, and say so if it fails.
     *
     * Most of these had nothing to catch a failure, and on Android that does
     * not mean the tap does nothing: it closes the app, along with whatever
     * was typed into it.
     */
    private fun work(block: suspend CoroutineScope.() -> Unit) {
        viewModelScope.launch(whenItFails, block = block)
    }

    private val whenItFails = CoroutineExceptionHandler { _, cause ->
        if (needsAuthentication(cause)) {
            relock("Keyweb needed you to unlock again.")
        } else {
            showToast(cause.message ?: "Keyweb couldn't do that. Your passwords haven't changed.")
        }
    }

    init {
        val firstRun = !VaultKeystore.exists()
        _state.value = _state.value.copy(
            phase = VaultPhase.LOCKED,
            firstRun = firstRun,
            // A returning person opened the app to get at their passwords, and
            // the only way through is this prompt — so raise it rather than
            // making them ask for the thing they already asked for.
            //
            // Not on first run. There the prompt would be creating a key and
            // choosing how the vault is protected, and the screen explaining
            // that should be read before a system dialog covers it.
            promptOnEntry = !firstRun,
            savedRules = readSavedRules(),
            lastRules = readLastRules(),
        )
    }

    // ---- Password generator rules ----------------------------------------
    //
    // Kept in this device's own preferences rather than in the vault. They are
    // a convenience, not a secret, and putting them in the synced document
    // would mean a merge conflict over a slider position. The trade is that
    // they do not follow you to another device yet.

    private val rulesJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

    private fun readSavedRules(): List<SavedRules> =
        prefs.getString("generator-rules", null)?.let {
            runCatching {
                rulesJson.decodeFromString(
                    kotlinx.serialization.builtins.ListSerializer(SavedRules.serializer()),
                    it,
                )
            }.getOrNull()
        } ?: emptyList()

    private fun readLastRules(): PasswordRules =
        prefs.getString("generator-last", null)?.let {
            runCatching {
                rulesJson.decodeFromString(PasswordRules.serializer(), it)
            }.getOrNull()
        } ?: PasswordGenerator.presets.first().rules

    fun saveRules(name: String, rules: PasswordRules) {
        // Re-saving under an existing name replaces it, rather than stacking up
        // near-identical entries nobody can tell apart.
        val next = _state.value.savedRules.filterNot { it.name.equals(name, ignoreCase = true) } +
            SavedRules(id = UUID.randomUUID().toString(), name = name, rules = rules)
        prefs.edit().putString(
            "generator-rules",
            rulesJson.encodeToString(
                kotlinx.serialization.builtins.ListSerializer(SavedRules.serializer()),
                next,
            ),
        ).apply()
        _state.value = _state.value.copy(savedRules = next, toast = "Saved \"$name\".")
    }

    fun rememberLastRules(rules: PasswordRules) {
        prefs.edit()
            .putString("generator-last", rulesJson.encodeToString(PasswordRules.serializer(), rules))
            .apply()
        _state.value = _state.value.copy(lastRules = rules)
    }

    /**
     * Authenticate, then open the vault.
     *
     * Raised on entry for a returning person, and by the button otherwise —
     * after a cancellation, after a failure, and on first run. The button
     * never goes away: it is the only way back once the sheet has been
     * dismissed, and the prompt cannot be raised again automatically without
     * making the app impossible to leave.
     */
    /** The Activity a passkey sheet can be raised from, while one is unlocked. */
    private var passkeyHost: java.lang.ref.WeakReference<FragmentActivity>? = null

    fun unlock(activity: FragmentActivity) {
        val firstRun = _state.value.firstRun
        _state.value = _state.value.copy(
            phase = VaultPhase.UNLOCKING,
            error = null,
            promptOnEntry = false,
        )
        work {
            when (val result = VaultUnlock.prompt(activity, firstRun)) {
                is UnlockResult.Cancelled ->
                    _state.value = _state.value.copy(
                        phase = VaultPhase.LOCKED,
                        error = "That was cancelled. Your passwords are still locked.",
                    )

                is UnlockResult.NoDeviceLock ->
                    _state.value = _state.value.copy(phase = VaultPhase.UNSUPPORTED)

                is UnlockResult.Failed ->
                    _state.value = _state.value.copy(
                        phase = VaultPhase.LOCKED,
                        error = result.message,
                    )

                is UnlockResult.Unlocked -> {
                    /*
                     * Held for the passkey ceremony, which Credential Manager
                     * can only run from an Activity — and the backup is
                     * restored a moment later, off this same unlock.
                     *
                     * A weak reference so a rotated-away Activity cannot be
                     * kept alive by the view model, and cleared on lock. The
                     * only thing it is ever used for is raising the sheet.
                     */
                    passkeyHost = java.lang.ref.WeakReference(activity)
                    openVault()
                }
            }
        }
    }

    private suspend fun openVault() {
        try {
            val opened = unlockedCipher(database.dao())
            cipher = opened
            val store = RoomVaultStorage(database.dao(), opened)
            // Now, while the fingerprint is seconds old, and not when some
            // keyring is first looked at half an hour from here.
            resealHardwareRows(database.dao(), store, opened)
            storage = store
            val clock = Clock(deviceNode(), resume = store.readClock())

            // Sharing is wired in before the engine starts, because the engine
            // asks for a dataset's remote the first time it syncs one — and a
            // keyring bound on another device can already be waiting in the
            // vault it is about to pull down.
            val identity = KeywebSharingIdentity(
                store = KeywebSharingIdentityStore(
                    local = PrefsSharingIdentityStore(prefs),
                    remote = KeywebSharingIdentity.driveStore {
                        Authorization(authorizer.accessToken(), null)
                    },
                ),
                // The same passkey that opens the vault, so this phone and a
                // browser signed into the same account are one participant.
                passkey = SharingPasskey { passkeyHost?.get() },
                // Only for a record wrapped before the passkey was used: the
                // migration needs it, nothing else does.
                secret = {
                    storedSecret() ?: error(
                        "This phone needs your recovery code to move your sharing key over. " +
                            "Set up backup first.",
                    )
                },
                remembered = RememberedSharingKey(database.dao(), opened),
            )
            sharingIdentity = identity
            val controller = createKeywebSharingController(
                identity = identity,
                registry = RoomSharedBackupRegistry(database.dao()),
                accessToken = { authorizer.accessToken() },
            )
            sharingController = controller

            val datasetRemotes = mutableMapOf<String, SharedKeyringRemote>()
            val engine = VaultSync(
                storage = store,
                remote = remote,
                clock = clock,
                isShared = { keyringId ->
                    sharedCheckedAt == 0L || keyringId in _state.value.sharedKeyrings
                },
                aloneOn = { datasetId -> sharing?.onlyMe(datasetId) ?: false },
                remoteFor = { documentId ->
                    if (documentId == VAULT_DOCUMENT) {
                        remote
                    } else {
                        // Held rather than rebuilt, so "is this file there" is
                        // not re-derived on every sync of every shared keyring.
                        datasetRemotes.getOrPut(documentId) {
                            SharedKeyringRemote(controller, documentId)
                        }
                    }
                },
            )
            sync = engine
            sharing = KeywebSharing(engine, controller, identity, database.dao())

            // Backup, if it was already set up, resumes without asking again --
            // off the unlock path, because it talks to the network and nobody
            // should wait on Google to see their own passwords.
            work { restoreBackupIfConfigured() }

            var current = engine.state()
            // First run: give people somewhere to put things rather than an
            // empty screen with no obvious next step.
            // Live ones. Counting records meant a vault whose only keyring had
            // been deleted started with nowhere to put anything, and every save
            // from then on aimed at a keyring that was not there.
            if (liveKeyrings(current).isEmpty()) {
                current = engine.ensureSomewhere()
            }
            idle.touch()
            publish(current, phase = VaultPhase.READY)

            // A file picked before the window closed, attached now that it is
            // open again — so the trip back through the picker is not repeated.
            pendingAttachment?.let { (itemId, uris) ->
                pendingAttachment = null
                attachFiles(itemId, uris)
            }
        } catch (error: Exception) {
            sync = null
            _state.value = _state.value.copy(
                phase = VaultPhase.LOCKED,
                error = if (needsAuthentication(error)) {
                    "Keyweb needed you to unlock again."
                } else {
                    error.message ?: "Keyweb couldn't open your vault."
                },
            )
        }
    }

    private val idle = IdleClock { android.os.SystemClock.elapsedRealtime() }

    /** Someone touched the app. */
    fun touched() = idle.touch()

    /**
     * Lock if nobody has used the app for [after].
     *
     * [returning] is the check made as the app comes back to the front. Then
     * the fingerprint is asked for straight away, as on any other opening; the
     * tick while the app sits unattended on screen locks without raising a
     * prompt nobody is there to answer.
     *
     * While locked the clock is kept current, so the time spent on the lock
     * screen is never counted against the next unlock.
     */
    fun lockIfIdle(after: LockAfter, returning: Boolean) {
        if (_state.value.phase != VaultPhase.READY) {
            idle.touch()
            return
        }
        if (!idle.expired(after)) return
        lock()
        _state.value = _state.value.copy(
            promptOnEntry = returning,
            lockedNotice = "Keyweb locked itself after ${after.words} without being used.",
        )
    }

    /** The app is closed, and what it held goes with it. */
    override fun onCleared() = dropSecrets()

    /** Drop the decrypted vault. The Keystore window may still be open, but
     *  nothing readable stays in memory. */
    fun lock() {
        passkeyHost = null
        recoveryCheckedAt = 0L
        sharedCheckedAt = 0L
        dropSecrets()
        _state.value = VaultUiState(phase = VaultPhase.LOCKED, firstRun = false)
    }

    /** Drop every key the process is holding. The UI lock is the caller's job. */
    private fun dropSecrets() {
        VaultPasskey.clear()
        sync = null
        // Holds the attached files it has read.
        storage = null
        cipher = null
        sharingIdentity?.clear()
        sharingIdentity = null
        sharing = null
        sharingController = null
    }

    private fun publish(
        vault: VaultState,
        phase: VaultPhase = _state.value.phase,
        toast: String? = null,
    ) {
        _state.value = _state.value.copy(
            phase = phase,
            error = null,
            vault = vault,
            items = visibleItems(vault),
            status = sync?.status() ?: SyncStatus(),
            toast = toast,
        )
    }

    fun clearToast() {
        _state.value = _state.value.copy(toast = null)
    }

    /** A passing message on the current screen, for things that need no decision. */
    fun showToast(message: String) {
        _state.value = _state.value.copy(toast = message)
    }

    /**
     * Save one password, and be sure it is actually in the vault afterwards.
     *
     * Each of these guards exists because, on its own, it was enough to make a
     * password vanish while the screen said "Saved on this phone".
     *
     * A keyring id that matches no keyring used to be written anyway. The item
     * was real, synced and backed up, and no screen on either platform would
     * show it. The list no longer hides such an item, but the better answer is
     * not to make one, so a save aimed at a keyring that is gone lands in a
     * keyring that is not — the first one there is, or a new one if this vault
     * somehow has none — and the toast says where it went.
     *
     * And the result is read back. A save that reports success without the
     * password being in the state it returns is a bug further down, and the
     * person in front of it should hear about it at the moment it happens
     * rather than the next time they go looking for that password.
     */
    fun saveItem(
        itemId: String?,
        keyringId: String,
        fields: Map<ItemField, String>,
        /** Files picked on the form, which go in with the same write. */
        files: List<Uri> = emptyList(),
        /** Handed the id it was saved under, so the caller can go and show it. */
        onDone: (String) -> Unit = {},
    ) {
        val engine = sync
        if (engine == null) {
            _state.value = _state.value.copy(toast = "Keyweb is locked. Unlock it and try again.")
            return
        }
        work {
            // Read before anything is written, so a file that can't be stops
            // the save with the form still open rather than leaving a password
            // without it.
            val picked = try {
                withContext(Dispatchers.IO) { files.map(::readPicked) }
            } catch (cause: CantKeepFile) {
                _state.value = _state.value.copy(toast = cause.message)
                return@work
            }
            val before = engine.state()
            val wanted = before.keyrings[keyringId]
            val id = itemId ?: UUID.randomUUID().toString()
            var landedOn = keyringId
            val first = mutableListOf<VaultOp>()
            if (wanted == null || wanted.deleted.value) {
                // Never a keyring shared with this phone to look at: a save
                // rescued into one of those is a save the owner never accepts.
                val readOnly = _state.value.readOnlyKeyrings
                val fallback = liveKeyrings(before).firstOrNull { it.id !in readOnly }
                landedOn = fallback?.id ?: UUID.randomUUID().toString()
                if (fallback == null) {
                    val stamp = engine.stamp()
                    first += VaultOp.KeyringPut(stamp.opId, stamp.ts, landedOn, "Just mine")
                }
            }
            val next = engine.saveItem(id, landedOn, fields, picked, first)

            if (next.items[id] == null) {
                publish(next, toast = "Keyweb could not save that password. Nothing was changed.")
                return@work
            }
            publish(
                next,
                toast = if (landedOn == keyringId) {
                    "Saved on this phone."
                } else {
                    "Saved in ${keyringLabel(next, landedOn)}, because the keyring you chose is no longer there."
                },
            )
            onDone(id)
        }
    }

    /**
     * Put a value this item used to hold back where it was.
     *
     * A new write rather than a rewind. The value it replaces goes into
     * history in its turn, so somebody who restores the wrong one can restore
     * their way out again — the way back is never a one-way door.
     */
    fun restoreValue(itemId: String, field: ItemField, value: String) {
        val engine = sync ?: return
        val item = _state.value.vault.items[itemId] ?: return
        work {
            val next = engine.putItem(
                itemId = itemId,
                keyringId = item.keyring.value,
                fields = mapOf(field to value),
            )
            publish(next, toast = "Put back. The value it replaced is in the list too.")
        }
    }

    fun deleteItem(itemId: String, onDone: () -> Unit = {}) {
        val engine = sync ?: return
        work {
            val next = engine.deleteItem(itemId)
            publish(next, toast = "Deleted.")
            onDone()
        }
    }

    fun moveItem(itemId: String, keyringId: String) {
        val engine = sync ?: return
        work { publish(engine.moveItem(itemId, keyringId)) }
    }

    /**
     * Delete several passwords in one gesture.
     *
     * One write, not one per password. Each op is still stamped by the live
     * clock and queued individually, so the outbox and the merge behave
     * exactly as they always did — but the vault is read, re-encrypted and
     * stored once.
     */
    fun deleteItems(itemIds: List<String>) {
        val engine = sync ?: return
        if (itemIds.isEmpty()) return
        work {
            val next = engine.deleteItems(itemIds)
            publish(
                next,
                toast = "${itemIds.size} password${if (itemIds.size == 1) "" else "s"} deleted.",
            )
        }
    }

    /** Move several passwords to one keyring. */
    fun moveItems(itemIds: List<String>, keyringId: String) {
        val engine = sync ?: return
        if (itemIds.isEmpty()) return
        work {
            val next = engine.moveItems(itemIds, keyringId)
            val name = next.keyrings[keyringId]?.name?.value ?: "that keyring"
            publish(
                next,
                toast = "${itemIds.size} password${if (itemIds.size == 1) "" else "s"} moved to $name.",
            )
        }
    }

    /**
     * Delete a keyring and the passwords in it.
     *
     * The passwords go too, deliberately. Deleting only the keyring leaves
     * them in storage and in the Drive backup forever — invisible, because
     * the list hides anything whose keyring is gone, but still there. A
     * password manager should not keep passwords a person believes they
     * deleted.
     *
     * One atomic write, so the vault is never left holding half of it — which
     * also removes the question of what an interrupted bulk delete leaves
     * behind, since it can no longer be interrupted partway.
     */
    fun deleteKeyring(keyringId: String) {
        val engine = sync ?: return
        work {
            val name = engine.state().keyrings[keyringId]?.name?.value ?: "That keyring"
            // One that other people have is left instead. Its file is theirs
            // too, and deleting what is in it would delete it for them.
            val next = if (keyringId in _state.value.sharedKeyrings) {
                engine.leaveKeyring(keyringId)
            } else {
                engine.deleteKeyringWithItems(keyringId)
            }
            publish(next, toast = "$name was deleted.")
        }
    }

    fun loadDeleted() {
        val engine = sync ?: return
        work { _state.value = _state.value.copy(deleted = engine.deleted()) }
    }

    fun bringBack(itemId: String, keyringId: String) {
        val engine = sync ?: return
        work {
            val next = engine.bringBack(itemId, keyringId)
            val title = next.items[itemId]?.field(Fields.TITLE).orEmpty().ifEmpty { "It" }
            publish(next, toast = "$title is back, in ${keyringLabel(next, keyringId)}.")
        }
    }

    /** Empties them, here and in the backup. Nothing brings them back after this. */
    fun forgetDeleted(itemIds: List<String>) {
        val engine = sync ?: return
        work {
            val next = engine.forgetItems(itemIds)
            publish(
                next,
                toast = if (itemIds.size == 1) "Deleted for good." else "${itemIds.size} deleted for good.",
            )
        }
    }

    fun addKeyring(name: String) {
        val engine = sync ?: return
        work {
            val next = engine.putKeyring(keyringId = UUID.randomUUID().toString(), name = name)
            publish(next, toast = "The $name keyring is ready.")
        }
    }

    // ---- Encrypted backup ------------------------------------------------
    //
    // The file holds the vault sealed twice: under the passkey both platforms
    // derive from one credential, and under the printed recovery code. This
    // device writes both when it has the passkey, and only the recovery copy
    // when it does not — carrying the other forward untouched. See
    // DriveVaultRemote.

    /**
     * The root document's remote: the index file, with the old vault file
     * behind it as a read-only source for the one-time move.
     *
     * Without sharing there is no identity to wrap an index to, so the root
     * stays where it was. With it, every write goes to the index and the old
     * file is never written again.
     */
    private fun indexOver(client: DriveClient, secret: ByteArray?): RemoteVaultStore? =
        sharingController?.let { controller ->
            IndexRemote(controller) {
                try {
                    // Without the code this phone joined through the index, so
                    // a missing index is a problem and not a reason to make
                    // one that leaves the old file's passwords out.
                    oldBackup(
                        client,
                        secret ?: throw RemoteUnavailableException(
                            "Keyweb couldn't find your backup in this Google account.",
                        ),
                    )
                } catch (cause: Exception) {
                    // Whatever went wrong, show which files are there. It is
                    // the question somebody has at exactly this moment.
                    listBackupFiles()
                    throw cause
                }
            }
        }

    /**
     * The backup as it was kept before there was an index.
     *
     * Only for an account no device has moved yet, and only ever read. This is
     * the one place opening the app can still ask for a passkey besides your
     * sharing one, and it happens once.
     */
    private suspend fun oldBackup(client: DriveClient, secret: ByteArray): RemoteVaultStore {
        val probe = DriveVaultRemote(client, VaultEnvelopeCipher.forRecoveryCode(secret))
        return DriveVaultRemote(
            client,
            // The salt already in Drive, or the derived key will differ from
            // the one that sealed the backup and open nothing.
            VaultEnvelopeCipher.forRecoveryCode(secret, probe.fetchRecoverySealed()),
            passkeyCipher = passkeyCipherFor(probe),
            sharingSeed = secret,
        )
    }

    /** Say whether a browser of yours could open this backup by itself. */
    private suspend fun refreshPhoneOnly() {
        val passkey = runCatching { sharingIdentity?.opensWithPasskey() }.getOrNull() ?: return
        _state.value = _state.value.copy(backupPhoneOnly = !passkey)
    }

    /** The recovery secret, sealed by the vault's key, alongside the vault. */
    private suspend fun storedSecret(): ByteArray? {
        val opens = cipher ?: return null
        val sealed = database.dao().meta(RECOVERY_SECRET_KEY) ?: return null
        return try {
            android.util.Base64.decode(
                opens.open(sealed),
                android.util.Base64.NO_WRAP,
            )
        } catch (cause: Exception) {
            null
        }
    }

    private suspend fun rememberSecret(secret: ByteArray) {
        val seals = cipher ?: error("Open Keyweb and unlock it first.")
        database.dao().putMeta(
            app.keyweb.data.MetaRow(
                RECOVERY_SECRET_KEY,
                seals
                    .seal(android.util.Base64.encodeToString(secret, android.util.Base64.NO_WRAP)),
            ),
        )
    }

    private fun driveClient() = DriveClient(
        token = { authorizer.accessToken() },
        chosenFile = { prefs.getString(CHOSEN_BACKUP_KEY, null) },
    )

    /**
     * Every vault file in the account, for somebody to choose between.
     *
     * Offered rather than only refused. Refusing to guess was the safe half
     * and only the safe half: it left somebody with a true statement and
     * nothing to do about it. These are separate vaults sealed whole, so they
     * cannot be merged and somebody has to say which is theirs — but they can
     * only say it if they are shown the dates, because the names are
     * identical.
     */
    fun listBackupFiles() {
        work {
            val found = runCatching {
                driveClient().listFiles().filter { it.keywebMarker == "vault-v1" }
            }.getOrNull().orEmpty()
            _state.value = _state.value.copy(
                backupFiles = found.map {
                    val chosen = prefs.getString(CHOSEN_BACKUP_KEY, null)
                    BackupFileChoice(
                        fileId = it.fileId,
                        modifiedAtMs = it.modifiedAtMs,
                        chosen = it.fileId == chosen,
                        bytes = it.bytes,
                        // With one file and no choice recorded, that one file
                        // is the one in use — saying otherwise would offer to
                        // delete the only backup there is.
                        inUse = it.fileId == chosen || (chosen == null && found.size == 1),
                    )
                },
            )
        }
    }

    /**
     * Throw away a backup file this phone is not using.
     *
     * Never the one in use: that one is reachable through "replace the
     * backup", which writes rather than deletes, so no path here ends in no
     * backup at all. Drive keeps what it deletes in the owner's bin for thirty
     * days, which the screen says rather than this relying on it.
     */
    fun deleteBackupFile(fileId: String) {
        val inUse = _state.value.backupFiles.firstOrNull { it.fileId == fileId }?.inUse == true
        if (inUse) {
            showToast("That is the backup Keyweb is using. Choose the other one first.")
            return
        }
        work {
            try {
                driveClient().deleteFile(fileId)
                showToast("That backup file was deleted. It is in your Drive bin for 30 days.")
                listBackupFiles()
            } catch (cause: Exception) {
                showToast(describeBackup(cause))
            }
        }
    }

    /** Say which file is the real vault, and carry on with it. */
    fun chooseBackupFile(fileId: String) {
        prefs.edit().putString(CHOSEN_BACKUP_KEY, fileId).apply()
        _state.value = _state.value.copy(backupFiles = emptyList())
        work {
            restoreBackupIfConfigured()
        }
    }

    /**
     * The passkey copy's cipher, when this phone can have one.
     *
     * Best effort on purpose. A phone that declines the sheet, has no
     * Credential Manager, or is on a build where the asset link has not
     * propagated still syncs perfectly through the recovery envelope — it
     * simply carries the passkey copy forward instead of refreshing it, which
     * is what any device that cannot rewrite an envelope should do.
     *
     * When there is no passkey envelope in the file, one is *not* created:
     * nothing writes this file any more.
     */
    private suspend fun passkeyCipherFor(probe: DriveVaultRemote): VaultEnvelopeCipher? {
        val activity = passkeyHost?.get() ?: return null
        val envelope = runCatching { probe.fetchPasskeySealed() }.getOrNull() ?: return null
        val cipher = runCatching { VaultPasskey.unlock(activity, envelope) }.getOrNull() ?: return null
        // A key that does not open the copy on the file is not a key to this
        // backup, whatever the ceremony said. Reporting it as one is how the
        // phone came to believe it had caught up while reading nothing new.
        return if (runCatching { cipher.open(envelope) }.isSuccess) cipher else null
    }

    /**
     * Put a passkey on this person's sharing key, so a browser can open it.
     *
     * Every file in the backup is wrapped to that key. Until it has a passkey
     * only the printed code opens it, which is a device that has been handed
     * the piece of paper and no other.
     */
    fun addPasskeyToBackup() {
        val identity = sharingIdentity
        if (identity == null || passkeyHost?.get() == null) {
            showToast("Open Keyweb and unlock it first.")
            return
        }
        work {
            try {
                identity.addPasskey()
                // Asked of the record rather than assumed from the sheet
                // having closed: that is not the same thing, and saying "done"
                // on the strength of it has been wrong here before.
                refreshPhoneOnly()
                showToast(
                    if (_state.value.backupPhoneOnly) {
                        "That didn't take. Your backup is unchanged."
                    } else {
                        "Done. You can open this backup in a browser now."
                    },
                )
            } catch (cause: Exception) {
                showToast(cause.message ?: "Keyweb couldn't set up a passkey for the backup.")
            }
        }
    }

    /** Turn the remote back on at unlock, silently, if it was set up before. */
    private suspend fun restoreBackupIfConfigured() {
        val secret = storedSecret()
        if (secret == null && !prefs.getBoolean(JOINED_WITH_PASSKEY_KEY, false)) return
        try {
            // Consent withdrawn since last time is something only a person can
            // put right, so it is found out here rather than by a sync failing.
            // Being offline is not: backup is on, and catches up when it can.
            try {
                authorizer.accessToken()
            } catch (cause: GoogleAuthorizer.ConsentRequired) {
                throw cause
            } catch (_: Exception) {
            }
            remote.attach(indexOver(driveClient(), secret) ?: return)
            _state.value = _state.value.copy(
                backupConfigured = true,
                backup = BackupUiState(stage = BackupStage.ON),
            )
            syncNow()
        } catch (cause: Exception) {
            // Consent since revoked. Backup stays off for this session; the
            // vault is fully usable and the status line says so.
            _state.value = _state.value.copy(
                backup = BackupUiState(stage = BackupStage.OFF, error = describeBackup(cause)),
            )
            // Whatever went wrong, show which files are there. It answers a
            // question somebody has at exactly this moment and needs no key.
            listBackupFiles()
        }
    }

    /**
     * Begin, or resume, setting up backup.
     *
     * Split into stages because the middle one asks a question that must not be
     * guessed: if Drive already holds a Keyweb backup, some other device minted
     * the recovery code, and minting a second one here would silently retire
     * the sheet already written down.
     *
     * A phone joining a backup that already exists needs to be shown it is
     * you, and the account's passkey does that. It used to ask for the printed
     * code regardless, and told anybody without it that the phone could not
     * join: a new phone, holding the right passkey, turned away from its own
     * passwords and from every keyring shared with it.
     *
     * [startNew] is somebody saying yes, this account really is new.
     */
    fun setUpBackup(startNew: Boolean = false) {
        _state.value = _state.value.copy(
            backup = _state.value.backup.copy(stage = BackupStage.CONNECTING, busy = true, error = null),
        )
        work {
            try {
                val client = driveClient()
                val controller = sharingController ?: error("Open Keyweb and unlock it first.")
                val identity = sharingIdentity ?: error("Open Keyweb and unlock it first.")
                val files = controller.listDatasets()
                val hasIndex = files.any { it.datasetId == app.keyweb.sharing.INDEX_DATASET_ID }
                if (hasIndex) {
                    val problem = opensWithPasskey(controller, identity)
                    if (problem != null) {
                        _state.value = _state.value.copy(
                            backup = BackupUiState(
                                stage = BackupStage.NEEDS_CODE,
                                passkeyWouldDo = true,
                                error = problem,
                            ),
                        )
                        return@work
                    }
                }
                /*
                 * Is there a code? Asked, never assumed from a failure: making
                 * a second one retires the sheet somebody already wrote down.
                 *
                 * No old file is not the same as no code. A lock another
                 * device wrote, or a recovery key a browser put on the index,
                 * means one already exists.
                 */
                val probe = DriveVaultRemote(client, VaultEnvelopeCipher.forRecoveryCode(ByteArray(20)))
                val codeExists = probe.fetchRecoverySealed() != null ||
                    identity.recoveryLock() != null ||
                    (hasIndex && sharing?.hasRecoveryKey() == true)
                if (hasIndex && codeExists) {
                    prefs.edit().putBoolean(JOINED_WITH_PASSKEY_KEY, true).apply()
                    remote.attach(indexOver(client, null) ?: error("Open Keyweb and unlock it first."))
                    _state.value = _state.value.copy(
                        backupConfigured = true,
                        backup = BackupUiState(stage = BackupStage.ON),
                        toast = "You're back in. Your passwords are on their way.",
                    )
                    syncNow()
                    return@work
                }
                if (files.isEmpty() && !codeExists && !startNew && liveItems(_state.value.vault).isEmpty()) {
                    _state.value = _state.value.copy(
                        backup = BackupUiState(stage = BackupStage.NOTHING_THERE),
                    )
                    return@work
                }
                if (codeExists) {
                    _state.value = _state.value.copy(
                        backup = BackupUiState(stage = BackupStage.NEEDS_CODE),
                    )
                    return@work
                }
                val secret = RecoveryCode.generate()
                finishSetup(secret)
                _state.value = _state.value.copy(
                    backupConfigured = true,
                    backup = BackupUiState(
                        stage = BackupStage.SHOW_CODE,
                        newCode = RecoveryCode.format(secret),
                    ),
                )
            } catch (cause: GoogleAuthorizer.ConsentRequired) {
                // Not an error: Google simply has not been asked yet.
                needsConsent(cause.intentSender) { setUpBackup(startNew) }
            } catch (cause: Exception) {
                _state.value = _state.value.copy(
                    backup = BackupUiState(stage = BackupStage.OFF, error = describeBackup(cause)),
                )
            }
        }
    }

    /**
     * Open the account's backup with the passkey it already has.
     *
     * Null when it opened, and otherwise what to say. Opened rather than only
     * unlocked: a passkey that works for a key this backup isn't locked to
     * would otherwise look like success and show an empty vault.
     */
    private suspend fun opensWithPasskey(
        controller: SharedBackupController<VaultState>,
        identity: KeywebSharingIdentity,
    ): String? = try {
        identity.get()
        if (IndexRemote(controller) { null }.read() == null) "Keyweb couldn't open that backup." else null
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (cause: GoogleAuthorizer.ConsentRequired) {
        throw cause
    } catch (cause: RemoteUnavailableException) {
        cause.message
    } catch (_: Exception) {
        "This phone couldn't use the passkey for your backup."
    }

    /** Use a different Google account, and look again. */
    fun useGoogleAccount(address: String) {
        prefs.edit().putString(GOOGLE_ACCOUNT_KEY, address).apply()
        setUpBackup()
    }

    /**
     * Raise Google's consent screen, and remember what it was for.
     *
     * The screen is an `IntentSender` only an Activity can launch, so the flow
     * that needed it cannot simply wait — it has to stop, hand the sender up,
     * and be started again afterwards. Which flow that is has to be recorded
     * here, because by the time consent comes back there is nothing left to
     * say who asked.
     */
    private fun needsConsent(sender: IntentSender, retry: () -> Unit) {
        afterConsent = retry
        _consent.value = sender
    }

    /**
     * The consent screen came back. Resume whatever raised it.
     *
     * This used to call `setUpBackup()` unconditionally, whatever had asked —
     * so somebody joining a shared keyring approved Google's screen and the
     * app went off and resumed *backup setup* instead. The join screen stayed
     * exactly as it was, with the same Continue button and the same sentence
     * about needing permission, and pressing it again did the same thing. From
     * the outside: a modal that flashes and changes nothing, forever.
     */
    fun consentHandled() {
        _consent.value = null
        val resume = afterConsent
        afterConsent = null
        if (resume != null) resume() else setUpBackup()
    }

    /**
     * Ask for the code that opens the backup that is actually in Drive.
     *
     * [useExistingCode] could only ever be reached while *setting up* backup,
     * on the one screen that asks whether Drive already holds one. But the
     * person who needs it most is the opposite of a new one: their phone is
     * set up, and the code it remembers no longer opens what is in the file —
     * a browser minted its own at some point, or this vault was restored from
     * a different one. All the app offered them was to overwrite the backup
     * with this phone's copy, which destroys whatever the other device has
     * been saving there.
     *
     * The same trap existed in the browser, where the recovery field sat
     * behind a first-run check. This is that fix, on this side.
     */
    fun askForBackupCode() {
        _state.value = _state.value.copy(
            backup = BackupUiState(stage = BackupStage.NEEDS_CODE),
        )
    }

    /**
     * Adopt the code that already protects this backup.
     *
     * Proved by opening the remote envelope with it, not by shape. Accepting an
     * unverified code would leave the phone believing it can keep the backup
     * current when every write would in fact be unreadable.
     */
    fun useExistingCode(typed: String) {
        _state.value = _state.value.copy(backup = _state.value.backup.copy(busy = true, error = null))
        work {
            try {
                val secret = RecoveryCode.parse(typed)
                val client = driveClient()

                /*
                 * You, first. Every keyring is a file wrapped to you, so what
                 * the code has to restore is *you*: the lock beside your
                 * passkey record gives back the same keypair, and a fresh
                 * passkey is wrapped around it so this phone never needs the
                 * code again. With that, the index and every keyring open.
                 */
                val recovered = runCatching { sharingIdentity?.recoverWith(secret) }.getOrNull()

                // The old file too, when there is one: until the index exists
                // it holds the root, and it is only ever read.
                val existing = runCatching {
                    DriveVaultRemote(client, VaultEnvelopeCipher.forRecoveryCode(secret))
                        .fetchRecoverySealed()
                }.getOrNull()
                val opensOld = existing != null && runCatching {
                    VaultEnvelopeCipher.forRecoveryCode(secret, existing).open(existing)
                }.isSuccess

                /*
                 * Neither: an account whose code was only ever put on its
                 * keyrings as a recovery key, by a browser. If this phone is
                 * already you, opening that key proves the code and nothing
                 * else is needed. If it isn't — no passkey this phone can use
                 * — the key signs a new key of yours in where the lost one was.
                 */
                val viaKey = recovered == null && !opensOld &&
                    runCatching { sharing?.recoveryKeyOpensWith(secret) == true }.getOrDefault(false)
                if (viaKey) {
                    val alreadyMe = runCatching { sharingIdentity?.get() }.getOrNull() != null
                    val controller = sharingController
                    if (!alreadyMe && controller != null) {
                        sharingIdentity?.recoverWithRecoveryKey { replacement ->
                            app.keyweb.sharing.recoverWithParticipantKey(
                                controller = controller,
                                secret = secret,
                                replacement = replacement,
                                indexDatasetId = app.keyweb.sharing.INDEX_DATASET_ID,
                            ) {
                                val index = controller.loadDataset(app.keyweb.sharing.INDEX_DATASET_ID).value
                                app.keyweb.vault.boundDatasets(index).map { it.datasetId }.distinct()
                            }
                        }
                    }
                }

                if (recovered == null && !opensOld && !viaKey) {
                    throw InvalidRecoveryCode("That code doesn't open anything in this Google account.")
                }

                finishSetup(secret)
                _state.value = _state.value.copy(
                    backupConfigured = true,
                    backup = BackupUiState(stage = BackupStage.ON),
                    toast = "Backup is on. Your passwords are safe if this phone is lost.",
                )
            } catch (cause: Exception) {
                _state.value = _state.value.copy(
                    backup = _state.value.backup.copy(
                        stage = BackupStage.NEEDS_CODE,
                        busy = false,
                        error = describeBackup(cause),
                    ),
                )
            }
        }
    }

    private suspend fun finishSetup(secret: ByteArray) {
        rememberSecret(secret)
        /*
         * The passkey is asked for by the first sync, and only once.
         *
         * Somebody turning on backup is already here, already deliberate, and
         * already expecting to be asked something. The index is wrapped to
         * their sharing key, and that key to a passkey, so publishing the
         * index is what raises the sheet. A second passkey used to be made
         * first, for the old backup file, which nothing writes any more.
         */
        remote.attach(indexOver(driveClient(), secret) ?: error("Open Keyweb and unlock it first."))
        // Publish immediately, so "backup is on" is true the moment it is said
        // rather than at some later sync.
        syncNow()
    }

    /** Dismiss the written-down code. It is never shown again. */
    fun codeWrittenDown() {
        _state.value = _state.value.copy(
            backup = BackupUiState(stage = BackupStage.ON),
            toast = "Backup is on. Keep that code somewhere safe.",
        )
    }

    fun dismissBackupError() {
        _state.value = _state.value.copy(backup = _state.value.backup.copy(error = null))
    }

    /**
     * Back up now, and take whatever another device has published.
     *
     * Publishes the resulting state, not just the status. A sync pulls as well
     * as pushes, so a password added on another device arrives here — and
     * updating only the status would leave it sitting in storage, invisible
     * until something else happened to redraw the list.
     */
    fun syncNow() {
        val engine = sync ?: return
        if (!remote.configured) return
        work {
            val outcome = engine.sync()
            val reached = outcome is SyncOutcome.Published || outcome is SyncOutcome.Unchanged
            refreshPhoneOnly()
            // Only once the list is up to date, or every keyring on it would
            // look like one the list doesn't have.
            if (reached) runCatching { sharing?.findSharedWithMe() }
            adoptSharedKeyrings()
            // Every keyring into a file of its own, after the sync so one
            // another device already moved is seen as moved. Quiet on
            // failure: idempotent, and it simply runs again next sync.
            runCatching { sharing?.ensureOwnFiles() }
            runCatching { tendKeyrings(engine) }
            if (System.currentTimeMillis() - recoveryCheckedAt > RECOVERY_KEYS_EVERY_MS) {
                runCatching { refreshRecoveryKeys(turnOn = null) }
            }
            refreshReadOnly()
            if (reached) {
                _state.value = _state.value.copy(notArrived = engine.notArrived().toSet())
            }
            publish(engine.state())
        }
    }

    /** When the recovery keys were last looked after, so a sync doesn't do it every time. */
    private var recoveryCheckedAt = 0L

    /** When each keyring's file was last asked who can read it. Zero until it has answered. */
    private var sharedCheckedAt = 0L

    /**
     * Find out who can read each keyring, and put stray files back.
     *
     * After a sync, like the rest of the upkeep, because both need every
     * keyring's file to be here.
     */
    private suspend fun tendKeyrings(engine: VaultSync) {
        val sharing = sharing ?: return
        val now = System.currentTimeMillis()
        if (now - sharedCheckedAt > RECOVERY_KEYS_EVERY_MS && sharing.refreshShared()) {
            sharedCheckedAt = now
        }
        val vault = engine.state()
        _state.value = _state.value.copy(sharedKeyrings = sharing.sharedKeyrings(vault))
        if (engine.repairFiles(sharing.readOnlyKeyrings(vault))) engine.sync()
    }

    /**
     * Keep your recovery key on your keyrings, and say where it is.
     *
     * After a sync and no more than every ten minutes: it reads each
     * keyring's list of keys, which is a request per keyring, and nothing about
     * it changes from one save to the next. The account's copy of your sharing
     * key is looked at too, so a key replaced by a recovery on another device
     * is picked up here.
     */
    private suspend fun refreshRecoveryKeys(turnOn: Boolean?) {
        val engine = sharing ?: return
        recoveryCheckedAt = System.currentTimeMillis()
        runCatching { sharingIdentity?.refreshFromAccount() }
        val secret = storedSecret()
        if (secret == null) {
            _state.value = _state.value.copy(recoveryKeys = RecoveryKeysUi(checked = true))
            return
        }
        val coverage = engine.keepRecoveryKeys(secret, turnOn)
        _state.value = _state.value.copy(
            recoveryKeys = RecoveryKeysUi(
                holdsCode = true,
                on = coverage.isNotEmpty(),
                coverage = coverage,
                checked = true,
            ),
        )
    }

    /**
     * Turn recovery keys on for this account, from this phone.
     *
     * The one deliberate step: a keyring that allows them can't be opened by
     * Keyweb before 0.2.0-beta.37, so whoever presses it is saying their other
     * devices are up to date. Every device of theirs carries on by itself.
     */
    fun turnOnRecoveryKeys() {
        _state.value = _state.value.copy(recoveryKeys = _state.value.recoveryKeys.copy(busy = true))
        work {
            try {
                refreshRecoveryKeys(turnOn = true)
                showToast("Your recovery code now protects your keyrings.")
            } catch (cause: Exception) {
                _state.value = _state.value.copy(
                    recoveryKeys = _state.value.recoveryKeys.copy(busy = false),
                )
                showToast(cause.message ?: "Keyweb couldn't set that up. Try again.")
            }
        }
    }

    /**
     * Pick up a shared keyring that has become readable.
     *
     * After a sync rather than on a timer, because "readable" changes only when
     * Drive says so — and by then there is already a token in hand, so this
     * never causes a sign-in nobody asked for. A keyring that is not ready yet
     * is the normal case and not worth an error; it will be ready on some later
     * sync.
     */
    private suspend fun adoptSharedKeyrings(): List<String> {
        val engine = sharing
        val adopted = runCatching { engine?.adoptJoinedKeyrings().orEmpty() }
            .getOrDefault(emptyList())
        _state.value = _state.value.copy(blockedJoins = engine?.blockedJoins().orEmpty())
        refreshReadOnly()
        return adopted
    }

    /** File a collided share under a new keyring id. The private one stays put. */
    fun adoptBlockedJoin(datasetId: String) {
        val engine = sharing ?: return
        val vault = sync ?: return
        work {
            try {
                val name = engine.adoptAsNewKeyring(datasetId)
                _state.value = _state.value.copy(blockedJoins = engine.blockedJoins())
                publish(vault.state(), toast = "$name was added as its own keyring.")
            } catch (cause: Exception) {
                showToast(cause.message ?: "Keyweb couldn't add that keyring.")
            }
        }
    }

    /** Not knowing must never make a read-only keyring look editable. */
    private suspend fun refreshReadOnly() {
        val engine = sharing ?: return
        val vault = sync?.state() ?: return
        runCatching { engine.readOnlyKeyrings(vault) }.getOrNull()?.let {
            _state.value = _state.value.copy(readOnlyKeyrings = it)
        }
        runCatching { engine.sharedKeyrings(vault) }.getOrNull()?.let {
            _state.value = _state.value.copy(sharedKeyrings = it)
        }
    }


    // ---- Files kept on a password -----------------------------------------

    /**
     * Files picked but not yet attached, because Keyweb locked meanwhile.
     *
     * Choosing a file leaves the app, and the trip through the system picker
     * can take longer than Keyweb stays open for. Making somebody find the
     * files again after unlocking would be punishing them for how long the
     * picker took.
     */
    private var pendingAttachment: Pair<String, List<Uri>>? = null

    /**
     * Attach the files the person picked.
     *
     * The keyring comes from the item rather than the caller, so a file always
     * lands in the same document as the password it belongs to — which is what
     * makes it travel when the keyring is shared.
     */
    fun attachFiles(itemId: String, uris: List<Uri>) {
        if (uris.isEmpty()) return
        val engine = sync
        if (engine == null) {
            pendingAttachment = itemId to uris
            return
        }
        work {
            try {
                // The ones that can be kept still go in. One that can't is no
                // reason to make somebody pick the other five again.
                val problems = mutableListOf<String>()
                val files = withContext(Dispatchers.IO) {
                    uris.mapNotNull { uri ->
                        try {
                            readPicked(uri)
                        } catch (cause: CantKeepFile) {
                            problems += cause.message.orEmpty()
                            null
                        }
                    }
                }
                pendingAttachment = null
                val keyringId = _state.value.vault.items[itemId]?.keyring?.value
                if (files.isEmpty() || keyringId == null) {
                    _state.value = _state.value.copy(toast = problems.firstOrNull())
                    return@work
                }
                val added = if (files.size == 1) {
                    "${files.single().name} was added to this password."
                } else {
                    "${files.size} files were added to this password."
                }
                publish(
                    engine.saveItem(itemId, keyringId, emptyMap(), files),
                    toast = (listOf(added) + problems).joinToString(" "),
                )
                syncNow()
            } catch (cause: Exception) {
                if (!needsAuthentication(cause)) throw cause
                // Kept, and re-run the moment the vault is open again.
                pendingAttachment = itemId to uris
                relock("Keyweb needed you to unlock again. What you picked is still waiting.")
            }
        }
    }

    /** A picked file that can't go in the vault, and why, in words to show. */
    private class CantKeepFile(message: String) : Exception(message)

    /**
     * What a picked file is called, and how big it is if the picker says.
     *
     * For the edit form, which lists files before they are read.
     */
    fun describePicked(uri: Uri): Pair<String, Long?> = runCatching {
        getApplication<Application>().contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null,
        )?.use { row ->
            if (!row.moveToFirst()) return@use null
            (row.getString(0) ?: "file") to (if (row.isNull(1)) null else row.getLong(1))
        }
    }.getOrNull() ?: ("file" to null)

    /**
     * One picked file, ready to store.
     *
     * Stops one byte past the limit. It used to read the whole file and then
     * ask how big it was, so picking a long video ran the phone out of memory
     * and closed the app instead of saying the file was too big.
     */
    private fun readPicked(uri: Uri): AttachedFile {
        val resolver = getApplication<Application>().contentResolver
        val (name, size) = describePicked(uri)
        fun tooBig(bytes: Long?) = CantKeepFile(
            (if (bytes == null) "$name is too big." else "$name is %.1f MB.".format(bytes / 1024.0 / 1024.0)) +
                " Keyweb can hold files up to ${MAX_ATTACHMENT_BYTES / 1024 / 1024} MB — anything " +
                "larger would make saving a password slow every time.",
        )
        if (size != null && size > MAX_ATTACHMENT_BYTES) throw tooBig(size)
        val bytes = try {
            resolver.openInputStream(uri)?.use { it.readAtMost(MAX_ATTACHMENT_BYTES + 1) }
        } catch (cause: java.io.IOException) {
            null
        } catch (cause: SecurityException) {
            null
        } ?: throw CantKeepFile("Keyweb couldn't read $name.")
        if (bytes.size > MAX_ATTACHMENT_BYTES) throw tooBig(null)
        // Stored exactly like a file whose bytes have not arrived yet.
        if (bytes.isEmpty()) {
            throw CantKeepFile("There is nothing in $name, so there is nothing to keep.")
        }
        return AttachedFile(
            blobId = blobIdFor(bytes),
            name = name,
            type = resolver.getType(uri) ?: "application/octet-stream",
            data = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP),
            bytes = bytes.size,
        )
    }

    private fun java.io.InputStream.readAtMost(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val piece = ByteArray(64 * 1024)
        while (out.size() < limit) {
            val read = read(piece, 0, minOf(piece.size, limit - out.size()))
            if (read < 0) break
            out.write(piece, 0, read)
        }
        return out.toByteArray()
    }

    /**
     * Send somebody back to the unlock screen, with the prompt already raised.
     *
     * A write that fails because the Keystore's authorisation window closed is
     * not an error to report and move on from: there is nothing the person can
     * do about it from the screen they are on, and a toast saying "unlock
     * again" with no way to unlock is worse than useless.
     */
    private fun relock(message: String) {
        dropSecrets()
        _state.value = _state.value.copy(
            phase = VaultPhase.LOCKED,
            promptOnEntry = true,
            error = message,
            vault = emptyVault(),
            items = emptyList(),
            blockedJoins = emptyList(),
        )
    }

    fun removeAttachment(itemId: String, blobId: String) {
        val engine = sync ?: return
        work {
            publish(
                engine.removeAttachment(itemId, blobId),
                toast = "That file was removed from your vault.",
            )
            syncNow()
        }
    }

    /**
     * Write a file out of the vault to somewhere the person chose.
     *
     * Deliberately the only way bytes leave: a saved file is outside
     * everything the vault protects, which the screen says before offering it.
     */
    fun saveAttachment(blobId: String, uri: android.net.Uri) {
        work {
            val data = _state.value.vault.items[blobId]?.field("secret:data") ?: return@work
            try {
                withContext(Dispatchers.IO) {
                    getApplication<Application>().contentResolver.openOutputStream(uri)?.use {
                        it.write(android.util.Base64.decode(data, android.util.Base64.DEFAULT))
                    }
                }
                _state.value = _state.value.copy(toast = "Saved to this phone.")
            } catch (cause: Exception) {
                _state.value = _state.value.copy(toast = "Keyweb couldn't save that file.")
            }
        }
    }

    // ---- Sharing a keyring ------------------------------------------------
    //
    // The awkward part of this on a phone is the file grant. `drive.file` is
    // per file, Google only issues it through the Picker, and the Picker only
    // runs in a browser — so joining a shared keyring means a trip out to the
    // web app and back. Everything else, including every prompt, happens on
    // this side of that trip.

    private fun setShare(update: (ShareUiState) -> ShareUiState) {
        _state.value = _state.value.copy(share = update(_state.value.share))
    }

    /** True when this build can share at all: it needs a Google account. */
    val canShare: Boolean get() = sharing != null

    /** The six characters naming this person, for reading aloud to someone. */
    fun showSharingKey() {
        val engine = sharing ?: return
        work {
            try {
                _state.value = _state.value.copy(sharingKey = engine.myFingerprint())
            } catch (cause: Exception) {
                _state.value = _state.value.copy(toast = describeShare(cause))
            }
        }
    }

    /**
     * Open the sharing screen for one keyring.
     *
     * Members are read from Drive rather than remembered, because who can see a
     * keyring is a fact about the file and not about this phone. Failing to
     * reach Drive leaves it unknown, which the screen shows as unknown instead
     * of as an empty list of people.
     */
    fun openSharing(keyringId: String) {
        val engine = sharing ?: return
        val datasetId = datasetOf(_state.value.vault.keyrings[keyringId])
        setShare {
            ShareUiState(
                stage = ShareStage.IDLE,
                keyringId = keyringId,
                datasetId = datasetId,
                busy = datasetId != null,
            )
        }
        work {
            val pending = runCatching { engine.pendingInvites(keyringId) }
                .getOrDefault(emptyList())
            if (datasetId == null) {
                setShare { it.copy(pending = pending, busy = false) }
                return@work
            }
            val members = runCatching { engine.members(datasetId) }.getOrNull()
            refreshReadOnly()
            setShare {
                it.copy(
                    members = members.orEmpty(),
                    youOwnIt = members?.firstOrNull { member -> member.you }
                        // An admin can invite and revoke too, which is the
                        // whole point of the role. Checking only for OWNER
                        // would have offered an admin nothing but a list.
                        ?.let { me ->
                            me.role == SharingRole.OWNER || me.role == SharingRole.ADMIN
                        },
                    pending = pending,
                    busy = false,
                )
            }
        }
    }

    fun closeSharing() {
        setShare { ShareUiState() }
    }

    /** Make a link inviting somebody to a keyring. */
    fun shareKeyring(keyringId: String, email: String, role: SharingRole) {
        val engine = sharing ?: return
        setShare { it.copy(busy = true, error = null) }
        work {
            try {
                val link = engine.shareKeyring(keyringId, email, role)
                setShare { it.copy(link = link, busy = false) }
                openSharing(keyringId)
                setShare { it.copy(link = link) }
            } catch (cause: Exception) {
                setShare { it.copy(busy = false, error = describeShare(cause)) }
            }
        }
    }

    /** Ask who to invite to the keyrings that are selected. */
    fun beginMultiShare(keyringIds: List<String>) {
        val state = _state.value.vault
        val chosen = keyringIds.filter { id ->
            state.keyrings[id]?.takeIf { !it.deleted.value } != null
        }
        if (chosen.isEmpty()) return
        _state.value = _state.value.copy(
            multiShare = MultiShareUiState(
                keyringIds = chosen,
                names = chosen.mapNotNull { state.keyrings[it]?.name?.value },
            ),
        )
    }

    fun cancelMultiShare() {
        _state.value = _state.value.copy(multiShare = null)
    }

    /** One invitation, one link, every keyring that was selected. */
    fun submitMultiShare(email: String, role: SharingRole) {
        val pending = _state.value.multiShare ?: return
        val engine = sharing ?: return
        _state.value = _state.value.copy(
            multiShare = pending.copy(busy = true, error = null),
        )
        work {
            try {
                val link = engine.shareKeyrings(pending.keyringIds, email, role)
                _state.value = _state.value.copy(
                    multiShare = pending.copy(busy = false, link = link),
                )
            } catch (cause: GoogleAuthorizer.ConsentRequired) {
                _state.value = _state.value.copy(multiShare = pending.copy(busy = false))
                needsConsent(cause.intentSender) { submitMultiShare(email, role) }
            } catch (cause: Exception) {
                _state.value = _state.value.copy(
                    multiShare = pending.copy(busy = false, error = describeShare(cause)),
                )
            }
        }
    }

    fun cancelInvite(exchangeId: String) {
        val engine = sharing ?: return
        val keyringId = _state.value.share.keyringId ?: return
        work {
            runCatching { engine.cancelInvite(exchangeId) }
            openSharing(keyringId)
        }
    }

    /**
     * Hand a keyring to somebody already on it, and get the link to send them.
     *
     * Nothing changes at this point except that a link exists. The transfer
     * happens when they open it, which is deliberate: there is no moment where
     * the keyring belongs to nobody, and an owner who changes their mind
     * before sending the link has changed nothing.
     */
    fun proposeOwnership(keyId: String, email: String?) {
        val engine = sharing ?: return
        val datasetId = _state.value.share.datasetId ?: return
        setShare { it.copy(busy = true, error = null) }
        work {
            try {
                val link = engine.proposeOwnership(datasetId, keyId, email.orEmpty())
                setShare { it.copy(busy = false, handoverLink = link) }
            } catch (cause: Exception) {
                setShare { it.copy(busy = false, error = describeShare(cause)) }
            }
        }
    }

    fun setShareRole(keyId: String, role: SharingRole) {
        val engine = sharing ?: return
        val datasetId = _state.value.share.datasetId ?: return
        val keyringId = _state.value.share.keyringId ?: return
        setShare { it.copy(busy = true, error = null) }
        work {
            try {
                engine.setRole(datasetId, keyId, role)
                openSharing(keyringId)
            } catch (cause: Exception) {
                setShare { it.copy(busy = false, error = describeShare(cause)) }
            }
        }
    }

    fun revokeShare(keyId: String) {
        val engine = sharing ?: return
        val datasetId = _state.value.share.datasetId ?: return
        val keyringId = _state.value.share.keyringId ?: return
        setShare { it.copy(busy = true, error = null) }
        work {
            try {
                engine.revoke(datasetId, keyId)
                openSharing(keyringId)
            } catch (cause: Exception) {
                setShare { it.copy(busy = false, error = describeShare(cause)) }
            }
        }
    }

    /** Stop sharing a keyring of your own and bring its passwords home. */
    fun stopSharing(keyringId: String) {
        val engine = sync ?: return
        val sharingEngine = sharing
        work {
            val name = _state.value.vault.keyrings[keyringId]?.name?.value ?: "That keyring"
            try {
                val datasetId = datasetOf(engine.state().keyrings[keyringId])
                if (datasetId != null && sharingEngine != null) {
                    val members = try {
                        sharingEngine.members(datasetId)
                    } catch (cause: Exception) {
                        showToast(
                            "Keyweb couldn't see who has this keyring, so it is still shared.",
                        )
                        return@work
                    }
                    for (member in members) {
                        if (member.you) continue
                        try {
                            sharingEngine.revoke(datasetId, member.keyId)
                        } catch (cause: Exception) {
                            val who = member.email ?: "someone"
                            showToast("Keyweb couldn't remove $who. The keyring is still shared.")
                            return@work
                        }
                    }
                }
                // The keyring keeps its own file. Every keyring has one now,
                // shared or not, so "private again" means nobody else holds
                // its key — which the revocations above just made true — not
                // that it moves anywhere.
                datasetId?.let { sharingEngine?.forgetShared(it) }
                setShare { ShareUiState() }
                publish(engine.state(), toast = "$name is private again.")
            } catch (cause: Exception) {
                showToast(cause.message ?: "Keyweb couldn't stop sharing that keyring.")
            }
        }
    }

    /** Stop carrying a keyring somebody else shared. Theirs is untouched. */
    fun leaveKeyring(keyringId: String) {
        val engine = sync ?: return
        work {
            val name = _state.value.vault.keyrings[keyringId]?.name?.value ?: "That keyring"
            val next = engine.leaveKeyring(keyringId)
            setShare { ShareUiState() }
            publish(next, toast = "$name was removed from this vault.")
        }
    }

    // ---- Links opened on this phone ----

    /**
     * A link somebody sent, arriving as an intent.
     *
     * Returns true when it was a share link and has been taken over, so the
     * caller knows not to treat it as an ordinary page.
     */
    fun openShareLink(url: String?): Boolean {
        if (url == null) return false
        ShareLinks.parseJoin(url)?.let { join ->
            setShare {
                ShareUiState(
                    stage = ShareStage.INVITED,
                    invite = PendingShareInvite(
                        invitation = join.invitation,
                        files = join.files,
                        label = join.label,
                        ownerEmail = join.ownerEmail,
                        role = join.files.firstOrNull()?.role
                            ?: join.invitation.requestedGrants.firstOrNull()?.role
                            ?: SharingRole.VIEWER,
                    ),
                )
            }
            return true
        }
        ShareLinks.parseResponse(url)?.let { response ->
            previewShareResponse(response)
            return true
        }
        /*
         * A keyring being handed over. Applied rather than shown as a screen
         * to confirm: there is nothing to decide, because the person receiving
         * it is already a member, the artifact is signed by the current owner,
         * and refusing it would leave the keyring owned by somebody who has
         * already decided to stop owning it. The toast says what happened.
         */
        ShareLinks.parseOwnership(url)?.let { transfer ->
            val engine = sharing ?: return@let
            work {
                try {
                    engine.acceptOwnership(transfer)
                    showToast("That keyring is yours now. You can invite and remove people on it.")
                } catch (cause: Exception) {
                    showToast(describeShare(cause))
                }
            }
            return true
        }

        /*
         * A link that came here and meant nothing must say so.
         *
         * Returning false let the app open on the password list with no sign
         * that anything had been handed to it — the same screen as tapping the
         * icon. Somebody who has just tapped an invitation reads that as the
         * app ignoring them, and has no way to tell a truncated link from a
         * link for something else entirely.
         *
         * Only for links that were aimed at Keyweb and carry something: the
         * bare landing address is an ordinary way to open the app, and saying
         * "that link had nothing in it" to somebody who tapped a plain link
         * would be noise.
         */
        if (url.contains("?") && url.startsWith(KEYWEB_LANDING_URL)) {
            showToast(
                "That link didn't have an invitation in it. If it was sent to you in pieces, " +
                    "copy the whole thing and paste it here.",
            )
        }
        return false
    }

    /**
     * Step one of joining: send the person to a browser to grant the file.
     *
     * The identity is unlocked *before* the browser opens, so the trip out and
     * back needs nothing further from them. If this is left until afterwards,
     * the prompt arrives when attention has moved on — or after Android has
     * discarded the process while the browser was in front.
     */
    fun beginShareGrant(activity: FragmentActivity) {
        val invite = _state.value.share.invite ?: return
        val engine = sharing ?: return
        setShare { it.copy(busy = true, error = null) }
        work {
            try {
                val fingerprint = engine.myFingerprint()
                val url = GrantBrowser.shareGrantUrl(
                    encodeSharingDatasetFilesV1(invite.files),
                )
                // Copied first: if nothing on the device takes an https link,
                // the fallback is pasting it rather than a dead end.
                GrantBrowser.copyLink(activity, url)
                val opened = GrantBrowser.open(activity, url)
                setShare {
                    it.copy(
                        stage = ShareStage.AWAITING_GRANT,
                        fingerprint = fingerprint,
                        busy = false,
                        error = if (opened) {
                            null
                        } else {
                            "Keyweb couldn't find a browser. The link is on your clipboard — " +
                                "paste it into one, then come back."
                        },
                    )
                }
            } catch (cause: GoogleAuthorizer.ConsentRequired) {
                /*
                 * Consent is a step in this flow, not a failure of it.
                 *
                 * Caught by the generic handler below, it became the sentence
                 * "Keyweb needs your permission to use Google Drive" printed
                 * on the join screen — true, and with nothing behind it. The
                 * screen that would grant the permission was never launched,
                 * so the only thing left to do was press Continue again and
                 * read the same sentence.
                 */
                setShare { it.copy(busy = false) }
                /*
                 * Resolved when consent comes back, not captured now.
                 *
                 * `afterConsent` is a field on this view model, which outlives
                 * the activity — capturing one here held it across the whole
                 * round trip and any rotation, and handed a destroyed activity
                 * to `GrantBrowser` on the way back. `passkeyHost` is the weak
                 * reference the rest of this class already uses for exactly
                 * this.
                 */
                needsConsent(cause.intentSender) {
                    passkeyHost?.get()?.let { host -> beginShareGrant(host) }
                }
            } catch (cause: Exception) {
                setShare { it.copy(busy = false, error = describeShare(cause)) }
            }
        }
    }

    /**
     * Step two: finish the join now the file has been granted.
     *
     * Separate from step one and driven by a tap, because there is no way to be
     * told the browser is finished. A 404 from Drive here means the file was
     * not actually picked, which is an ordinary mistake and is reported as one.
     */
    fun finishShareJoin() {
        val invite = _state.value.share.invite ?: return
        val engine = sharing ?: return
        setShare { it.copy(busy = true, error = null) }
        work {
            try {
                val link = engine.joinFromLink(
                    invitation = invite.invitation,
                    files = invite.files,
                    label = invite.label,
                    grantAccess = { files ->
                        val client = driveClient()
                        val missing = files.filter { !client.canReadFile(it.fileId) }
                        if (missing.isNotEmpty()) {
                            error(
                                "Keyweb can't see that shared file yet. Pick it in the browser, " +
                                    "then come back and try again.",
                            )
                        }
                    },
                )
                setShare { it.copy(stage = ShareStage.REPLY_READY, link = link, busy = false) }
            } catch (cause: GoogleAuthorizer.ConsentRequired) {
                // The same step as in `beginShareGrant`, reached from the other
                // half of the join. Asking is the answer; saying so is not.
                setShare { it.copy(busy = false) }
                needsConsent(cause.intentSender) { finishShareJoin() }
            } catch (cause: Exception) {
                setShare {
                    it.copy(
                        stage = ShareStage.AWAITING_GRANT,
                        busy = false,
                        error = describeShare(cause),
                    )
                }
            }
        }
    }

    /** Show the fingerprint; wrapping waits until they confirm it. */
    fun previewShareResponse(response: SharingPublicKeyResponseV1) {
        val engine = sharing ?: return
        setShare { ShareUiState(stage = ShareStage.CONFIRM_ACCEPT, reply = response) }
        work {
            try {
                val preview = engine.previewResponse(response)
                setShare { it.copy(preview = preview) }
            } catch (cause: Exception) {
                setShare { it.copy(error = describeShare(cause)) }
            }
        }
    }

    /** The owner's last step: turn a reply link into access. */
    fun acceptShareResponse(response: SharingPublicKeyResponseV1) {
        val engine = sharing ?: return
        setShare { ShareUiState(stage = ShareStage.ACCEPTING, reply = response) }
        work {
            try {
                val accepted = engine.acceptResponse(response)
                setShare { it.copy(stage = ShareStage.ACCEPTED, accepted = accepted) }
            } catch (cause: Exception) {
                setShare { it.copy(stage = ShareStage.ACCEPTING, error = describeShare(cause)) }
            }
        }
    }

    /** Try the accept again with the reply already in hand. */
    fun retryAccept() {
        _state.value.share.reply?.let(::acceptShareResponse)
    }

    private fun describeShare(cause: Throwable): String = when {
        needsAuthentication(cause) -> "Keyweb needed you to unlock again."
        else -> cause.message ?: "Keyweb couldn't finish that."
    }

    // ---- Importing from KeePass ------------------------------------------

    /** Bytes of the file being opened, held only until the password arrives. */
    private var pendingBytes: ByteArray? = null
    private var pendingFile: KdbxFile? = null

    private fun setImport(update: (ImportUiState) -> ImportUiState) {
        _state.value = _state.value.copy(import = update(_state.value.import))
    }

    /**
     * Ask Drive which files this account has handed over.
     *
     * Under `drive.file` the answer is exactly the granted files, so this is
     * the same question the web app asks and gives the same answer. Nothing is
     * kept on the device and nothing needs syncing: a file picked in a browser
     * simply appears here.
     */
    fun refreshImportFiles(interactive: Boolean = true) {
        setImport { it.copy(busy = true, error = null) }
        work {
            try {
                val files = driveClient().listFiles()
                    // Keyweb's own backup carries a marker and is not something
                    // anyone wants to import into itself.
                    .filter { it.keywebMarker == null }
                    .filter { it.name.endsWith(".kdbx", ignoreCase = true) }
                    .sortedByDescending { it.modifiedAtMs ?: 0L }
                setImport { it.copy(files = files, busy = false) }
            } catch (cause: GoogleAuthorizer.ConsentRequired) {
                // Opening the screen must not throw a Google account prompt at
                // someone who has not asked for one -- especially since the
                // local-file option below needs no Google account at all. The
                // prompt belongs to the button that asks for Drive.
                if (interactive) {
                    needsConsent(cause.intentSender) { refreshImportFiles(interactive = true) }
                }
                setImport { it.copy(busy = false) }
            } catch (cause: Exception) {
                setImport {
                    it.copy(busy = false, error = if (interactive) describeBackup(cause) else null)
                }
            }
        }
    }

    /**
     * Open a file chosen from this phone.
     *
     * Android's own document picker, which reaches local storage and any
     * provider the phone has — the Drive app, Dropbox, a USB stick. Worth being
     * clear about what this is *not*: the permission it grants is to this app
     * on this device, and authorizes nothing at the Drive API, so a file opened
     * this way does not become visible to the website or to another phone. That
     * is what the Picker grant is for. This is for the file that is simply
     * here.
     */
    fun openLocalFile(uri: android.net.Uri) {
        setImport { it.copy(busy = true, error = null) }
        work {
            try {
                val resolver = getApplication<Application>().contentResolver
                val name = withContext(Dispatchers.IO) {
                    resolver.query(uri, null, null, null, null)?.use { cursor ->
                        val column = cursor.getColumnIndex(
                            android.provider.OpenableColumns.DISPLAY_NAME,
                        )
                        if (column >= 0 && cursor.moveToFirst()) cursor.getString(column) else null
                    }
                } ?: "that file"
                pendingBytes = withContext(Dispatchers.IO) {
                    resolver.openInputStream(uri)?.use { it.readBytes() }
                } ?: throw IllegalStateException("Keyweb couldn't open that file.")
                setImport {
                    it.copy(stage = ImportStage.PASSWORD, openingName = name, busy = false)
                }
            } catch (cause: Exception) {
                setImport {
                    it.copy(busy = false, error = cause.message ?: "Keyweb couldn't open that file.")
                }
            }
        }
    }

    /** Open the file, holding its bytes until a password is supplied. */
    fun openImportFile(fileId: String) {
        val name = _state.value.import.files.firstOrNull { it.fileId == fileId }?.name.orEmpty()
        setImport { it.copy(busy = true, error = null) }
        work {
            try {
                pendingBytes = driveClient().readBytes(fileId)
                setImport {
                    it.copy(stage = ImportStage.PASSWORD, openingName = name, busy = false)
                }
            } catch (cause: Exception) {
                setImport { it.copy(busy = false, error = describeBackup(cause)) }
            }
        }
    }

    /**
     * Read the file with the master password.
     *
     * The password is used once and dropped. The parse happens off the main
     * thread because Argon2 is deliberately slow — that is the entire point of
     * it — and a KeePass file with strong settings can take seconds.
     */
    fun unlockImportFile(password: String) {
        val bytes = pendingBytes ?: return
        setImport { it.copy(busy = true, error = null) }
        work {
            try {
                val file = withContext(Dispatchers.Default) { KdbxReader.read(bytes, password) }
                if (file.entries.isEmpty()) {
                    setImport {
                        it.copy(busy = false, error = "That file opened, but there were no passwords in it.")
                    }
                    return@work
                }
                pendingFile = file
                val rings = sync?.state()?.keyrings?.values
                    ?.filter { !it.deleted.value }
                    ?.map { ring -> ring.id to ring.name.value }
                    .orEmpty()
                setImport {
                    it.copy(
                        stage = ImportStage.PREVIEW,
                        entryCount = file.entries.size,
                        keyringNames = file.keyringNames,
                        ungrouped = file.ungrouped,
                        // Suggested from the file that was actually opened, so
                        // it follows a second import rather than sticking.
                        ungroupedDestination = UngroupedDestination.New(
                            suggestedKeyringName(it.openingName),
                        ),
                        existingKeyrings = rings,
                        skipped = file.skipped,
                        oversized = file.oversized,
                        versions = file.versions,
                        attached = file.files,
                        attachedBytes = file.fileBytes,
                        unreadable = file.unreadable,
                        pastFiles = file.pastFiles,
                        busy = false,
                    )
                }
            } catch (cause: WrongMasterPassword) {
                setImport { it.copy(busy = false, error = cause.message) }
            } catch (cause: Exception) {
                setImport {
                    it.copy(busy = false, error = cause.message ?: "Keyweb couldn't read that file.")
                }
            }
        }
    }

    /**
     * Copy the entries in.
     *
     * Item ids are derived from the KeePass UUID, so importing the same file
     * again updates what changed rather than making a second copy of
     * everything. That is what makes re-importing safe to do repeatedly.
     */
    /** The user's answer to where the entries in no group should go. */
    fun setUngroupedDestination(destination: UngroupedDestination) {
        setImport { it.copy(ungroupedDestination = destination, error = null) }
    }

    fun confirmImport() {
        val engine = sync ?: return
        val file = pendingFile ?: return
        val choice = _state.value.import.ungroupedDestination
        if (file.ungrouped > 0 && choice is UngroupedDestination.New && choice.name.isBlank()) {
            setImport {
                it.copy(error = "Give the new keyring a name, or choose one you already have.")
            }
            return
        }
        setImport { it.copy(busy = true) }
        work {
            try {
                // Insertion-ordered: `fallback` below takes the first
                // value, and a plain HashMap made "first" an arbitrary
                // consequence of string hashing — so an entry that missed the
                // map landed in a different folder depending on what the
                // groups happened to be called.
                val rings = LinkedHashMap<String, String>()
                val current = engine.state()
                val ops = mutableListOf<VaultOp>()

                // Remembers what it has already queued, not just what the
                // vault already had. Two callers can ask for the same name in
                // one import — the ungrouped keyring defaults to the file's
                // name, which may well match a group in it — and without this
                // they would each mint an id and the import would end with two
                // keyrings wearing the same name.
                val minted = mutableMapOf<String, String>()
                fun keyringFor(name: String): String {
                    minted[name]?.let { return it }
                    val existing = current.keyrings.values
                        .firstOrNull { !it.deleted.value && it.name.value == name }
                    if (existing != null) return existing.id.also { minted[name] = it }
                    val id = UUID.randomUUID().toString()
                    val stamp = engine.stamp()
                    ops += VaultOp.KeyringPut(stamp.opId, stamp.ts, id, name)
                    minted[name] = id
                    return id
                }

                for (name in file.keyringNames) rings[name] = keyringFor(name)
                // Where the entries in no group go. Resolved before any
                // entry is written, so a half-finished import cannot leave
                // them somewhere arbitrary.
                val ungroupedId = when {
                    file.ungrouped == 0 -> ""
                    choice is UngroupedDestination.Existing -> choice.keyringId
                    else -> keyringFor((choice as UngroupedDestination.New).name.trim())
                }

                // The same op builder the vault tests exercise, rather than a
                // second copy of the rules inline here. It throws on a keyring
                // it was not given, which is the behaviour those tests pin.
                ops += importOperations(
                    entries = file.entries,
                    keyringIds = rings,
                    ungroupedKeyringId = ungroupedId,
                    existing = current,
                    stamp = engine::stamp,
                )

                // One write. Importing a file of two hundred passwords used to
                // commit two hundred times, each re-encrypting the whole vault
                // and re-reading a growing outbox — the same cost that made
                // deleting a large keyring slow, on the path people meet
                // first. The keyring ops are ahead of the item ops, so a
                // device replaying the outbox never sees an item naming a
                // keyring that does not exist yet.
                val next = engine.commitAll(ops)
                pendingBytes = null
                pendingFile = null
                publish(next)
                setImport {
                    it.copy(
                        stage = ImportStage.DONE,
                        importedCount = file.entries.size,
                        busy = false,
                    )
                }
            } catch (cause: Exception) {
                setImport {
                    it.copy(busy = false, error = cause.message ?: "Keyweb couldn't finish the import.")
                }
            }
        }
    }

    // ---- Reading an authenticator's QR code ----------------------------

    private fun setScan(update: (ScanUiState) -> ScanUiState) {
        _state.value = _state.value.copy(scan = update(_state.value.scan))
    }

    fun closeScan() {
        _state.value = _state.value.copy(scan = ScanUiState())
    }

    /**
     * What one QR code turned out to hold.
     *
     * Accounts accumulate rather than replace: a large export is several codes
     * and the person is told how many are left. Scanning the same code twice
     * is harmless — the key is the account itself, so a repeat lands on the
     * row that is already there.
     */
    fun onCodeScanned(text: String) {
        val batch = try {
            Authenticator.read(text)
        } catch (cause: NotAnAccountCode) {
            setScan {
                it.copy(
                    error = cause.message ?: "That QR code isn't an authenticator code.",
                )
            }
            return
        }

        val current = _state.value.scan
        // A second export while one is half-scanned is a different set of
        // accounts, and mixing them would silently drop whichever codes did
        // not match. Starting over is the honest answer.
        val fresh = current.batchId != null && current.batchId != batch.batchId
        val base = if (fresh) ScanUiState() else current
        val items = _state.value.vault.items.values

        /*
         * Replanned over everything scanned so far, not just the new code.
         *
         * Where a code belongs depends on what else is in the batch: two codes
         * from one company must not both claim one password, and that is only
         * knowable once both have arrived. Planning each code as it landed
         * would have decided the first one's destination before the second one
         * existed to contradict it.
         */
        fun key(account: ScannedAccount) =
            "${account.issuer}\u0000${account.name}\u0000${account.otp}"

        val seenKeys = mutableSetOf<String>()
        val scanned = buildList {
            for (pending in base.accounts) if (seenKeys.add(pending.key)) add(pending.account)
            for (account in batch.accounts) if (seenKeys.add(key(account))) add(account)
        }
        // Whether a row was ticked is the person's, and survives a replan.
        val ticked = base.accounts.filter { !it.selected }.map { it.key }.toSet()

        setScan {
            base.copy(
                accounts = planAccounts(scanned, items).map { plan ->
                    PendingAccount(
                        key = key(plan.account),
                        selected = !ticked.contains(key(plan.account)),
                        plan = plan,
                    )
                },
                seen = base.seen + batch.index,
                total = maxOf(batch.total, base.total),
                batchId = batch.batchId,
                error = null,
                addedTo = null,
            )
        }
    }

    fun reportScanProblem(message: String) {
        setScan { it.copy(error = message, busy = false) }
    }

    /**
     * Say by hand where a scanned code should go.
     *
     * The automatic rules refuse to guess wherever guessing could lose a
     * second factor, which is right and also leaves the person who *knows* the
     * answer with no way to say it. This is that way.
     *
     * It does not relax the guarantees, it satisfies them differently. Pointing
     * a code at a password takes that password away from any other row holding
     * it, because two rows writing one `otp` field would still lose one of
     * them — a person choosing the destination is choosing, not overriding the
     * arithmetic. Passing null sends it back to being a new password.
     */
    fun retargetScanned(key: String, itemId: String?) {
        val item = itemId?.let { _state.value.vault.items[it] }
        setScan { state ->
            state.copy(
                error = null,
                accounts = state.accounts.map { row ->
                    when {
                        row.key == key -> row.copy(
                            plan = row.plan.copy(
                                existingItemId = item?.id,
                                existingTitle = item?.field(Fields.TITLE),
                                existingUsername = item?.field(Fields.USERNAME),
                                reason = if (item == null) {
                                    PlanReason.NEW
                                } else {
                                    PlanReason.ONTO_EXISTING
                                },
                            ),
                        )

                        // Guarantee 1 still holds: nothing else may keep it.
                        item != null && row.plan.existingItemId == item.id -> row.copy(
                            plan = row.plan.copy(
                                existingItemId = null,
                                reason = PlanReason.NEW,
                            ),
                        )

                        else -> row
                    }
                },
            )
        }
    }

    fun toggleScanned(key: String) {
        setScan { state ->
            state.copy(
                accounts = state.accounts.map {
                    if (it.key == key) it.copy(selected = !it.selected) else it
                },
            )
        }
    }

    fun setAllScanned(selected: Boolean) {
        setScan { it.copy(accounts = it.accounts.map { row -> row.copy(selected = selected) }) }
    }

    /**
     * Put the ticked accounts on a keyring, and take them off the list.
     *
     * Taking them off is what makes "some here, some there" possible without a
     * dropdown on every row: tick a few, choose where they go, and what is
     * left on screen is what still needs a decision.
     *
     * [newKeyringName] makes one on the way, because "all of them on a keyring
     * of their own" is the common case and having to leave for another screen
     * to prepare for it is how somebody loses their place mid-export.
     */
    fun addScanned(keyringId: String?, newKeyringName: String? = null) {
        val engine = sync ?: return
        val state = _state.value.scan
        val chosen = state.accounts.filter { it.selected }
        if (chosen.isEmpty()) {
            setScan { it.copy(error = "Tick the accounts you want to add first.") }
            return
        }
        setScan { it.copy(busy = true, error = null) }

        work {
            try {
                val ops = mutableListOf<VaultOp>()
                val ring = when {
                    !newKeyringName.isNullOrBlank() -> {
                        val existing = engine.state().keyrings.values.firstOrNull {
                            !it.deleted.value && it.name.value == newKeyringName.trim()
                        }
                        existing?.id ?: UUID.randomUUID().toString().also { id ->
                            val stamp = engine.stamp()
                            ops += VaultOp.KeyringPut(
                                stamp.opId,
                                stamp.ts,
                                id,
                                newKeyringName.trim(),
                            )
                        }
                    }

                    keyringId != null -> keyringId
                    else -> {
                        setScan { it.copy(busy = false, error = "Choose a keyring first.") }
                        return@work
                    }
                }

                // Guarantee 1, restated where the writes are actually made:
                // two puts on one item's `otp` would resolve to the later one
                // and lose the other, so a plan that somehow contained a
                // duplicate must stop here rather than half-work.
                val targets = chosen.mapNotNull { it.plan.existingItemId }
                check(targets.size == targets.toSet().size) {
                    "Two codes were pointed at the same password."
                }

                for (pending in chosen) {
                    val stamp = engine.stamp()
                    val onto = pending.plan.existingItemId
                    if (onto != null) {
                        // Only the code. Nothing else about the password they
                        // already have is this QR code's business.
                        ops += VaultOp.ItemPut(
                            opId = stamp.opId,
                            ts = stamp.ts,
                            itemId = onto,
                            keyringId = _state.value.vault.items[onto]?.keyring?.value ?: ring,
                            fields = mapOf(Fields.OTP to pending.account.otp),
                        )
                    } else {
                        ops += VaultOp.ItemPut(
                            opId = stamp.opId,
                            ts = stamp.ts,
                            itemId = UUID.randomUUID().toString(),
                            keyringId = ring,
                            fields = buildMap {
                                put(
                                    Fields.TITLE,
                                    pending.account.issuer.ifEmpty {
                                        pending.account.name.ifEmpty { "Second-factor code" }
                                    },
                                )
                                if (pending.account.name.isNotEmpty()) {
                                    put(Fields.USERNAME, pending.account.name)
                                }
                                put(Fields.OTP, pending.account.otp)
                            },
                        )
                    }
                }

                val next = engine.commitAll(ops)
                publish(next)
                val ringName = next.keyrings[ring]?.name?.value ?: "your vault"
                setScan { current ->
                    current.copy(
                        accounts = current.accounts.filter { !it.selected },
                        busy = false,
                        addedTo = "${chosen.size} added to $ringName.",
                    )
                }
            } catch (cause: Exception) {
                setScan {
                    it.copy(
                        busy = false,
                        error = cause.message ?: "Keyweb couldn't add those.",
                    )
                }
            }
        }
    }

    // ---- Taking everything back out ------------------------------------

    /**
     * What an export would contain, so the screen can say it before writing.
     *
     * Counted rather than estimated, and counted from the same function that
     * builds the file — a warning derived separately from the thing it warns
     * about is a warning that goes stale.
     */
    fun exportSummary(): Pair<Int, CsvOmissions> {
        val exported = exportVault(_state.value.vault, java.time.Instant.now().toString())
        return exported.items.size to csvOmissions(exported)
    }

    /**
     * Write a plaintext copy of everything to a file the person chose.
     *
     * Unencrypted on purpose: an encrypted export that only Keyweb can open is
     * the thing being escaped from. The screen says so, and so does the file.
     */
    fun writeExport(uri: android.net.Uri, asCsv: Boolean) {
        work {
            try {
                val exported = withContext(Dispatchers.Default) {
                    exportVault(_state.value.vault, java.time.Instant.now().toString())
                }
                val text = withContext(Dispatchers.Default) {
                    if (asCsv) exportCsv(exported) else exportJson(exported)
                }
                withContext(Dispatchers.IO) {
                    getApplication<Application>().contentResolver
                        .openOutputStream(uri, "wt")
                        ?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                        ?: error("Keyweb couldn't write to that file.")
                }
                showToast(
                    "Saved ${exported.items.size} password" +
                        (if (exported.items.size == 1) "" else "s") +
                        ". Remember it isn't encrypted.",
                )
            } catch (cause: Exception) {
                showToast(cause.message ?: "Keyweb couldn't save that file.")
            }
        }
    }

    /**
     * Save a locked backup: the vault sealed so the printed code opens it.
     *
     * The file the web saves too, in the same format, so either opens on the
     * other. Needs the lock the code opens, which this phone writes the first
     * time it is unlocked with backup on; without one there is nothing the
     * code could open, and a backup nobody can open is worse than none.
     */
    fun writeBackupFile(uri: android.net.Uri) {
        val engine = sync ?: return
        val identity = sharingIdentity
        work {
            try {
                if (identity == null) error("Turn on backup first, so Keyweb knows who you are.")
                val you = identity.getOrCreate()
                val lock = identity.recoveryLock()
                    ?: error("Your recovery code isn't set up for backups yet. Try again once backup has run.")
                val text = withContext(Dispatchers.Default) {
                    sealBackupFile(engine.state(), you, lock)
                }
                withContext(Dispatchers.IO) {
                    getApplication<Application>().contentResolver
                        .openOutputStream(uri, "wt")
                        ?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                        ?: error("Keyweb couldn't write to that file.")
                }
                showToast("Saved. Your recovery code opens it.")
            } catch (cause: Exception) {
                showToast(cause.message ?: "Keyweb couldn't save that file.")
            }
        }
    }

    /**
     * Bring a locked backup file's passwords into this phone.
     *
     * Added to what is here, never replacing it: the same merge a sync does,
     * so opening an old file cannot undo anything newer. Each keyring's
     * passwords go into the document that keyring lives in.
     */
    fun openBackupFile(uri: android.net.Uri, code: String) {
        val engine = sync ?: return
        val store = storage ?: return
        work {
            try {
                val secret = RecoveryCode.parse(code)
                val text = withContext(Dispatchers.IO) {
                    getApplication<Application>().contentResolver
                        .openInputStream(uri)
                        ?.use { it.readBytes().toString(Charsets.UTF_8) }
                        ?: error("Keyweb couldn't read that file.")
                }
                val opened = withContext(Dispatchers.Default) {
                    app.keyweb.sharing.openBackupFile(text, secret)
                }
                val plan = restorePlan(store.readState(), opened.state)
                for ((documentId, part) in plan) store.applyRemote(part, documentId)
                publish(engine.state())
                val count = opened.state.items.values.count { !it.deleted.value }
                showToast(
                    "Opened. $count password" + (if (count == 1) "" else "s") + " from the file are here now.",
                )
                syncNow()
            } catch (cause: InvalidRecoveryCode) {
                showToast("That doesn't look like a recovery code. Check it and try again.")
            } catch (cause: Exception) {
                showToast(cause.message ?: "Keyweb couldn't open that file.")
            }
        }
    }

    /**
     * Put this phone's vault back into Drive, over a backup it cannot read.
     *
     * Deliberately a button somebody presses, not something the sync does on
     * its own. The engine now refuses to publish over a backup it could not
     * open — that refusal is the whole safety property, and automating a way
     * around it would give it back with extra steps.
     *
     * What it writes is this phone's local vault, which is untouched: the
     * failure was reading the *backup*, not the vault. The passkey envelope,
     * if the file has one, is carried forward as always, because this device
     * cannot read it and therefore has no business deciding it is worthless.
     */
    fun replaceBackupFromThisPhone() {
        val store = storage ?: return
        work {
            try {
                // The index alone, which is what this file is. Every keyring
                // has its own, and copying them all in here would leave a
                // keyring somebody shared with you behind after leaving it.
                val local = store.readState()
                // No expected version: this is the deliberate overwrite, and
                // the thing it is overwriting is by definition not ours.
                remote.write(local, null)
                showToast("The backup in Drive is this phone's vault again.")
                syncNow()
            } catch (cause: Exception) {
                showToast(cause.message ?: "Keyweb couldn't rewrite the backup.")
            }
        }
    }

    /**
     * Read out what is in the backup file, and what this phone holds.
     *
     * A diagnostic that exists because the alternative was another round of
     * inferring the file's contents from two apps' behaviour. One line
     * somebody can read back settles which file each device is on, which
     * copies exist and when each was written.
     */
    fun describeBackupFile() {
        work {
            val secret = storedSecret()
            if (secret == null) {
                showToast("No backup set up on this phone.")
                return@work
            }
            try {
                val remote = DriveVaultRemote(driveClient(), VaultEnvelopeCipher.forRecoveryCode(secret))
                val local = sync?.state()
                val items = local?.let { visibleItems(it).size } ?: 0
                showToast("$items here · " + remote.describe())
            } catch (cause: Exception) {
                showToast(cause.message ?: "Couldn't read the backup file.")
            }
        }
    }

    fun reportImportProblem(message: String) {
        setImport { it.copy(error = message, busy = false) }
    }

    /** Leaving the screen drops the file and the parsed contents from memory. */
    fun closeImport() {
        pendingBytes = null
        pendingFile = null
        _state.value = _state.value.copy(import = ImportUiState())
    }

    private fun describeBackup(cause: Exception): String = when (cause) {
        is InvalidRecoveryCode -> cause.message ?: "That code isn't right."
        is GoogleAuthorizer.NotSignedIn ->
            "Keyweb couldn't reach your Google account. Check you're signed in on this phone."
        is app.keyweb.vault.EnvelopeDecryptException ->
            "That code didn't open the backup. Check it and try again."
        else -> cause.message ?: "Keyweb couldn't set up backup just now."
    }

    private companion object {
        const val RECOVERY_SECRET_KEY = "recovery-secret"
        const val RECOVERY_KEYS_EVERY_MS = 10 * 60_000L
        const val CHOSEN_BACKUP_KEY = "chosen-backup-file"

        /** The Google account somebody chose, when Google's own pick was wrong. */
        const val GOOGLE_ACCOUNT_KEY = "google-account"

        /** Backup is on without this phone ever having been given the code. */
        const val JOINED_WITH_PASSKEY_KEY = "joined-with-passkey"
    }
}


