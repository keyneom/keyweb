package app.keyweb.autofill

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.annotation.RequiresApi
import androidx.credentials.PasswordCredential
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.provider.PendingIntentHandler
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import app.keyweb.data.RoomVaultStorage
import app.keyweb.ui.KeywebTheme
import app.keyweb.data.UnlockResult
import app.keyweb.data.VaultDatabase
import app.keyweb.data.VaultKeystore
import app.keyweb.data.VaultUnlock
import app.keyweb.data.unlockedCipher
import app.keyweb.vault.Fields
import app.keyweb.vault.ItemRecord
import app.keyweb.vault.field
import app.keyweb.vault.visibleItems
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Unlocking, then handing one password to whoever asked for it.
 *
 * The Credential Manager counterpart of [AutofillUnlockActivity], and the same
 * shape for the same reason: the provider service holds no key, and the vault
 * is opened here, behind the device lock, only once a person has chosen to.
 *
 * The difference is what comes back. Autofill types text into two fields it
 * had to identify; this returns a [PasswordCredential] to an app that asked
 * for one by name, so there is nothing to guess about which field is which.
 *
 * Returning without a result cancels the request, which leaves the asking app
 * to fall back to its own sign-in rather than hang waiting.
 *
 * ## Why a password is never handed over silently
 *
 * This used to return the single matching entry as soon as the device lock was
 * satisfied. The person saw a fingerprint prompt and then nothing: not which
 * password left the vault, and not who received it.
 *
 * That would be defensible if the recipient were established. It is not.
 * Credential Manager gives a non-privileged provider a package name and
 * nothing more — `CallingAppInfo.origin` is null unless the caller is
 * privileged — so the site a request belongs to is *inferred* by reversing the
 * package name, which is a guess, unverified, and chosen by the caller. An app
 * named `com.chase` would be offered the Chase password without anybody being
 * shown that it was about to happen.
 *
 * So the vault is opened behind the device lock, and then the person is shown
 * what is being asked for and by whom, and picks. Digital Asset Links is the
 * real answer to the identity question and needs a network call per lookup;
 * until it is here, a human confirming is the check.
 *
 * Asking also fixed the other half. Two accounts on one site is ordinary, and
 * the old code refused to help at all in that case rather than guess between
 * them — correct, and useless. A list is the answer to both problems.
 */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
class CredentialUnlockActivity : FragmentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(Activity.RESULT_CANCELED)

        lifecycleScope.launch {
            val unlocked = VaultUnlock.prompt(this@CredentialUnlockActivity, firstRun = false)
            if (unlocked !is UnlockResult.Unlocked) {
                cancel("That was cancelled.")
                return@launch
            }

            val found = runCatching { matches() }.getOrNull()
            if (found == null || found.everything.isEmpty()) {
                cancel("Keyweb has no password saved for this.")
                return@launch
            }

            setContent {
                KeywebTheme {
                    CredentialChooser(
                        asking = found.asking,
                        doubt = GOING_BY_NAME,
                        items = found.items,
                        everything = found.everything,
                        onPick = ::hand,
                        onCancel = { cancel("That was cancelled.") },
                    )
                }
            }
        }
    }

    /** Hand one password to the app that asked, and only when told to. */
    private fun hand(item: ItemRecord) {
        val result = Intent()
        PendingIntentHandler.setGetCredentialResponse(
            result,
            androidx.credentials.GetCredentialResponse(
                PasswordCredential(
                    id = item.field(Fields.USERNAME).orEmpty(),
                    password = item.field(Fields.PASSWORD).orEmpty(),
                ),
            ),
        )
        setResult(Activity.RESULT_OK, result)
        finish()
    }

    /**
     * What could plausibly be meant.
     *
     * Nothing identifies the caller but its package name, reversed into a
     * domain, and the chooser always says so. It used not to when the name
     * itself looked like a website: an app calling itself `x.chase.com` was
     * offered the Chase password with no warning, because the name was also
     * passed along as if it were the site asking.
     */
    private data class Candidates(
        val items: List<ItemRecord>,
        val everything: List<ItemRecord>,
        val asking: String,
    )

    private suspend fun matches(): Candidates? = withContext(Dispatchers.IO) {
        if (!VaultKeystore.exists()) return@withContext null
        val database = VaultDatabase.open(applicationContext)
        val storage = RoomVaultStorage(database.dao(), unlockedCipher(database.dao()))
        val items = visibleItems(storage.readForFilling())

        val packageName = intent.getStringExtra(EXTRA_PACKAGE)
        val guessed = Matching.domainGuessedFromPackage(packageName)
        Candidates(
            items = items.filter { Matching.urlMatches(it.field(Fields.URL), guessed) },
            everything = items,
            asking = guessed ?: packageName ?: "this app",
        )
    }

    private fun cancel(because: String) {
        val result = Intent()
        PendingIntentHandler.setGetCredentialException(
            result,
            GetCredentialCancellationException(because),
        )
        setResult(Activity.RESULT_OK, result)
        finish()
    }

    companion object {
        const val EXTRA_PACKAGE = "app.keyweb.credentials.PACKAGE"
    }
}
