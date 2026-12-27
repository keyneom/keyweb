package app.keyweb.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.keyweb.vault.DeletedItem
import app.keyweb.vault.Fields
import app.keyweb.vault.ItemRecord
import app.keyweb.vault.VaultState
import app.keyweb.vault.Weakness
import app.keyweb.vault.checkPasswords
import app.keyweb.vault.decodeHlc
import app.keyweb.vault.field
import app.keyweb.vault.keyringLabel
import app.keyweb.vault.liveKeyrings

private fun ItemRecord.name(): String = field(Fields.TITLE).orEmpty().ifEmpty { "Untitled" }

@Composable
private fun CareScreen(
    title: String,
    explanation: String,
    onBack: () -> Unit,
    content: @Composable () -> Unit,
) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.padding(horizontal = 16.dp).verticalScroll(rememberScrollState())) {
            TextButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                Text(" Back", style = MaterialTheme.typography.bodyLarge)
            }
            Text(title, style = MaterialTheme.typography.titleLarge)
            Text(
                explanation,
                color = LocalKeywebStatus.current.muted,
                modifier = Modifier.padding(bottom = 20.dp),
            )
            content()
            Spacer(Modifier.height(24.dp))
        }
    }
}

/**
 * Which passwords are worth changing.
 *
 * No score. A number out of a hundred is something to feel bad about and says
 * nothing about what to do; a list of names does. Reuse comes first because it
 * is how accounts are actually taken: one site leaks, and the same password is
 * tried everywhere else.
 */
@Composable
fun PasswordCheckScreen(state: VaultState, onOpen: (String) -> Unit, onBack: () -> Unit) {
    val check = remember(state) { checkPasswords(state) }
    val colors = LocalKeywebStatus.current

    @Composable
    fun row(item: ItemRecord, why: String?) {
        VaultRow(
            initials = item.name().take(2).uppercase(),
            title = item.name(),
            subtitle = why
                ?: item.field(Fields.USERNAME).orEmpty()
                    .ifEmpty { keyringLabel(state, item.keyring.value) },
            onClick = { onOpen(item.id) },
        )
        HorizontalDivider(color = colors.line)
    }

    CareScreen(
        "Password check",
        "Keyweb looked at ${check.checked} password${if (check.checked == 1) "" else "s"} on " +
            "this phone. Nothing was sent anywhere, so it can't tell you whether one has been " +
            "in a leak.",
        onBack,
    ) {
        if (check.reused.isEmpty() && check.weak.isEmpty()) {
            StatusLine(
                if (check.checked == 0) Tone.CALM else Tone.SAFE,
                if (check.checked == 0) "No passwords to check yet" else "Nothing to change",
                if (check.checked == 0) {
                    "Add one, then come back."
                } else {
                    "None are used twice, and none are easy to guess."
                },
            )
        }
        if (check.reused.isNotEmpty()) {
            Text("Used in more than one place", style = MaterialTheme.typography.labelLarge)
            Text(
                "If one of these sites is broken into, the others are open too. Give each its own.",
                color = colors.muted,
                style = MaterialTheme.typography.bodyMedium,
            )
            for (group in check.reused) {
                Text(
                    "These ${group.size} have the same password",
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = 14.dp, bottom = 4.dp),
                )
                for (item in group) row(item, null)
            }
            Spacer(Modifier.height(24.dp))
        }
        if (check.weak.isNotEmpty()) {
            Text("Easy to guess", style = MaterialTheme.typography.labelLarge)
            for (weak in check.weak) {
                row(
                    weak.item,
                    when (weak.why) {
                        Weakness.COMMON -> "One of the first anybody would try"
                        Weakness.GUESSABLE -> "Close to the name of the site, or yours"
                        Weakness.SHORT -> "Short enough to work out by trying"
                    },
                )
            }
        }
    }
}

/**
 * Passwords somebody deleted, and the way back.
 *
 * Deleting has always kept what a password held, so that a mistake could be
 * undone, and nothing ever offered to undo it. That was the worst of both: a
 * password deleted by accident was gone as far as anybody could tell, and one
 * deleted on purpose was still in the vault with no way to be rid of it.
 */
@Composable
fun DeletedScreen(
    state: VaultState,
    /** Null until it has been read. */
    deleted: List<DeletedItem>?,
    readOnlyKeyrings: Set<String>,
    onBringBack: (itemId: String, keyringId: String) -> Unit,
    onForget: (List<String>) -> Unit,
    onBack: () -> Unit,
) {
    val colors = LocalKeywebStatus.current
    var confirming by remember { mutableStateOf<List<DeletedItem>?>(null) }
    val writable = liveKeyrings(state).filter { it.id !in readOnlyKeyrings }
    // Somebody who can only read a keyring can't undo what its owner deleted.
    val shown = deleted.orEmpty().filter { it.keyringId !in readOnlyKeyrings }

    CareScreen(
        "Recently deleted",
        "These stay here, and in your backup, until you delete them for good.",
        onBack,
    ) {
        if (deleted != null && shown.isEmpty()) {
            StatusLine(
                Tone.CALM,
                "Nothing here",
                "Passwords you delete will wait here in case you want them back.",
            )
        }
        for (entry in shown) {
            val home = writable.firstOrNull { it.id == entry.keyringId }
            val target = home ?: writable.firstOrNull()
            Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                Text(entry.item.name(), fontWeight = FontWeight.SemiBold)
                Text(
                    "Deleted ${whenChanged(decodeHlc(entry.deletedAt).wall)} · " + when {
                        home != null -> home.name.value
                        target != null -> "goes to ${target.name.value}"
                        else -> keyringLabel(state, entry.keyringId)
                    },
                    color = colors.muted,
                    style = MaterialTheme.typography.bodyMedium,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(
                        onClick = { target?.let { onBringBack(entry.item.id, it.id) } },
                        enabled = target != null,
                    ) { Text("Bring back") }
                    TextButton(onClick = { confirming = listOf(entry) }) {
                        Text("Delete for good", color = colors.risk)
                    }
                }
            }
            HorizontalDivider(color = colors.line)
        }
        if (shown.size > 1) {
            Spacer(Modifier.height(20.dp))
            SecondaryButton(
                "Delete all ${shown.size} for good",
                { confirming = shown },
                danger = true,
            )
        }
    }

    confirming?.let { going ->
        AlertDialog(
            onDismissRequest = { confirming = null },
            title = {
                Text(
                    "Delete ${going.singleOrNull()?.item?.name() ?: "all ${going.size}"} for good?",
                )
            },
            text = { Text("This empties it here and in your backup. It can't be undone.") },
            confirmButton = {
                TextButton(onClick = {
                    onForget(going.map { it.item.id })
                    confirming = null
                }) { Text("Yes, delete for good", color = colors.risk) }
            },
            dismissButton = {
                TextButton(onClick = { confirming = null }) {
                    Text(if (going.size == 1) "Keep it" else "Keep them")
                }
            },
        )
    }
}
