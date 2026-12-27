package app.keyweb.autofill

import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.keyweb.ui.LocalKeywebStatus
import app.keyweb.ui.SecondaryButton
import app.keyweb.vault.Fields
import app.keyweb.vault.ItemRecord
import app.keyweb.vault.field

/**
 * Who is asking, what they would get, and a deliberate tap to allow it.
 *
 * Every word here is chosen so somebody can refuse. That means naming the
 * recipient before the password, saying plainly when Keyweb is only guessing
 * who the recipient is, and never pre-selecting anything — a screen that can
 * only be agreed with is not a confirmation.
 */
@Composable
fun CredentialChooser(
    asking: String,
    /** Why who is asking can't be relied on, said out loud. Null when it can be. */
    doubt: String?,
    /** What looks like it belongs to them. */
    items: List<ItemRecord>,
    /** Everything else, for finding one by name when nothing matched. */
    everything: List<ItemRecord>,
    onPick: (ItemRecord) -> Unit,
    onCancel: () -> Unit,
) {
    val colors = LocalKeywebStatus.current

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState())) {
            Text(
                when (items.size) {
                    0 -> "Nothing saved for $asking"
                    1 -> "Sign in to $asking?"
                    else -> "Which one for $asking?"
                },
                style = MaterialTheme.typography.titleLarge,
            )
            Text(
                "Tap a password to hand it to whatever asked. Nothing leaves your vault until you do.",
                color = colors.muted,
                modifier = Modifier.padding(top = 4.dp, bottom = 12.dp),
            )

            /*
             * Said out loud rather than smoothed over.
             *
             * Android tells a provider the caller's package name and nothing
             * else, so "chase.com" here is `com.chase` reversed — a guess, and
             * one the caller chose. Somebody who knows they are not in the
             * Chase app can stop; nobody can stop what they were never shown.
             */
            doubt?.let {
                Text(
                    it,
                    color = colors.attention,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(bottom = 12.dp),
                )
            }

            if (items.isNotEmpty()) Choices(items, onPick)

            /*
             * A way through when nothing matched.
             *
             * Unlocking used to be followed by nothing at all, with no word of
             * why, whenever a password had no website saved or an app's name
             * was nothing like its site's.
             */
            var searching by remember { mutableStateOf(items.isEmpty()) }
            var looking by remember { mutableStateOf("") }
            if (searching) {
                Text(
                    "If it is saved under another name, find it here. First make sure this " +
                        "really is where that password belongs.",
                    color = colors.muted,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = 12.dp, bottom = 8.dp),
                )
                OutlinedTextField(
                    value = looking,
                    onValueChange = { looking = it },
                    label = { Text("Search your passwords") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                )
                val found = if (looking.isBlank()) {
                    emptyList()
                } else {
                    everything.filter { item ->
                        listOf(Fields.TITLE, Fields.USERNAME, Fields.URL)
                            .any { item.field(it).orEmpty().contains(looking.trim(), ignoreCase = true) }
                    }
                }
                if (found.isNotEmpty()) {
                    Choices(found.take(MOST_SHOWN), onPick)
                } else if (looking.isNotBlank()) {
                    Text("Nothing called that.", color = colors.muted)
                }
            } else {
                TextButton(onClick = { searching = true }) { Text("Use a different password") }
            }

            Spacer(Modifier.height(16.dp))
            SecondaryButton("Not now", onCancel)
        }
    }
}

/** Said whenever the only thing known about who is asking is what it calls itself. */
internal const val GOING_BY_NAME =
    "Keyweb is going by the app's own name for itself, which any app can choose. If you didn't " +
        "just tap sign in somewhere, close this."

private const val MOST_SHOWN = 20

@Composable
private fun Choices(items: List<ItemRecord>, onPick: (ItemRecord) -> Unit) {
    val colors = LocalKeywebStatus.current
    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surface) {
        Column {
            items.forEach { item ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clickable { onPick(item) }
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                ) {
                    Text(
                        item.field(Fields.TITLE) ?: "Untitled",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    // The username, never the password. This screen exists to
                    // authorise handing one over, so showing it here would
                    // defeat the point of asking.
                    item.field(Fields.USERNAME)?.takeIf { it.isNotBlank() }?.let {
                        Text(it, color = colors.muted, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                HorizontalDivider(color = colors.line)
            }
        }
    }
}
