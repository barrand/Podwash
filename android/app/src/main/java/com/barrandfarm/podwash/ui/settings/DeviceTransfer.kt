package com.barrandfarm.podwash.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.barrandfarm.podwash.ui.data.DeviceTransferSource
import com.barrandfarm.podwash.ui.data.ImportPhase
import com.barrandfarm.podwash.ui.data.SendPhase
import kotlinx.coroutines.delay

/**
 * Settings → Switch devices: send this phone's library with a one-word code, or get
 * another phone's (docs/specs/device-transfer.md §7–§9).
 */
@Composable
fun SwitchDevicesRows(transfer: DeviceTransferSource, onOfferCloudAds: () -> Unit) {
    ListItem(
        headlineContent = { Text("Send to another device") },
        supportingContent = { Text("Shows, progress, Up Next, history and settings") },
        modifier = Modifier
            .clickable(role = Role.Button) { transfer.startSend() }
            .testTag("sendToDeviceRow")
    )
    ListItem(
        headlineContent = { Text("Get from another device") },
        supportingContent = { Text("Enter a word from your other phone") },
        modifier = Modifier
            .clickable(role = Role.Button) { transfer.startReceive() }
            .testTag("getFromDeviceRow")
    )
    val send by transfer.send.collectAsState()
    SendDialog(send, transfer)
    val receive by transfer.receive.collectAsState()
    // Kept across a failed lookup so the listener can fix one letter instead of retyping.
    var typed by remember { mutableStateOf("") }
    ReceiveDialog(receive, transfer, typed, { typed = it }, onOfferCloudAds)
}

@Composable
private fun SendDialog(phase: SendPhase, transfer: DeviceTransferSource) {
    when (phase) {
        SendPhase.Idle -> Unit
        SendPhase.Preparing -> ProgressDialog("Send to another device", "Getting a code…", null)
        is SendPhase.Showing -> AlertDialog(
            onDismissRequest = {},
            properties = DialogProperties(dismissOnClickOutside = false),
            modifier = Modifier.testTag("sendCodeDialog"),
            title = { Text("Send to another device") },
            text = { ShowingCode(phase) },
            confirmButton = { TextButton(onClick = transfer::closeSend) { Text("Close") } },
            dismissButton = {
                TextButton(onClick = transfer::cancelSend, modifier = Modifier.testTag("cancelCodeButton")) {
                    Text("Cancel code", color = MaterialTheme.colorScheme.error)
                }
            }
        )
        SendPhase.Moved -> AlertDialog(
            onDismissRequest = transfer::closeSend,
            modifier = Modifier.testTag("sendMovedDialog"),
            title = { Text("Moved") },
            text = { Text("Your library is on your other device. The copy on the server is deleted.") },
            confirmButton = { Button(onClick = transfer::closeSend) { Text("Done") } }
        )
        SendPhase.Expired -> AlertDialog(
            onDismissRequest = transfer::closeSend,
            title = { Text("This code expired") },
            text = { Text("Get a new code and enter it on your other device within 15 minutes.") },
            confirmButton = { Button(onClick = transfer::startSend) { Text("Get a new code") } },
            dismissButton = { TextButton(onClick = transfer::closeSend) { Text("Close") } }
        )
        is SendPhase.Failed -> AlertDialog(
            onDismissRequest = transfer::closeSend,
            title = { Text("Couldn't get a code") },
            text = { Text(phase.message) },
            confirmButton = { TextButton(onClick = transfer::startSend) { Text("Try again") } },
            dismissButton = { TextButton(onClick = transfer::closeSend) { Text("Close") } }
        )
    }
}

@Composable
private fun ShowingCode(phase: SendPhase.Showing) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(phase.expiresAt) {
        while (now < phase.expiresAt) {
            delay(1_000)
            now = System.currentTimeMillis()
        }
    }
    val remaining = ((phase.expiresAt - now) / 1000).coerceAtLeast(0)
    Column(verticalArrangement = Arrangement.spacedBy(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            "On your other device, open PodWash → Settings → Get from another device and enter",
            textAlign = TextAlign.Center
        )
        Text(
            phase.word.replaceFirstChar { it.uppercase() },
            fontSize = 40.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.testTag("transferWord")
        )
        Text(
            if (phase.importing) {
                "Your other device is importing…"
            } else {
                "Expires in %d:%02d".format(remaining / 60, remaining % 60)
            }
        )
        LinearProgressIndicator(
            progress = { (remaining / (15 * 60f)).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth()
        )
        Text(
            "${count(phase.shows, "show")} · ${count(phase.history, "history entry", "history entries")} · " +
                "${phase.queued} in Up Next",
            style = MaterialTheme.typography.bodySmall
        )
        Text(
            "Your library is kept on PodWash's server for up to 15 minutes, until your other device imports it.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun ReceiveDialog(
    phase: ImportPhase,
    transfer: DeviceTransferSource,
    text: String,
    onText: (String) -> Unit,
    onOfferCloudAds: () -> Unit
) {
    when (phase) {
        ImportPhase.Idle -> Unit
        is ImportPhase.EnterWord -> EnterWordDialog(phase, transfer, text, onText)
        ImportPhase.Fetching -> ProgressDialog("Get from another device", "Getting your library…", null)
        is ImportPhase.Importing -> ProgressDialog(
            "Importing your library",
            if (phase.total > 0) "Adding shows (${phase.done} of ${phase.total})…" else "Importing…",
            if (phase.total > 0) phase.done.toFloat() / phase.total else null
        )
        is ImportPhase.Preview -> AlertDialog(
            onDismissRequest = transfer::dismiss,
            modifier = Modifier.testTag("importPreviewDialog"),
            title = { Text("Import this library?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "${count(phase.shows, "show")} · ${count(phase.episodes, "episode")} with progress · " +
                            "${phase.queued} in Up Next · ${count(phase.history, "history entry", "history entries")}"
                    )
                    Text("PodWash subscribes to each show again and downloads your unplayed downloads again.")
                    if (phase.hasExisting) {
                        Text(
                            "For episodes in the transfer, the other phone's progress replaces what is here. " +
                                "Nothing else is removed.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            },
            confirmButton = { Button(onClick = transfer::confirm) { Text("Import") } },
            dismissButton = { TextButton(onClick = transfer::dismiss) { Text("Cancel") } }
        )
        is ImportPhase.Done -> AlertDialog(
            onDismissRequest = {},
            properties = DialogProperties(dismissOnClickOutside = false),
            modifier = Modifier.testTag("importResultDialog"),
            title = { Text(if (phase.failedShows.isEmpty()) "Import complete" else "Import mostly complete") },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        "${count(phase.shows, "show")} · ${count(phase.episodes, "episode")} with progress · " +
                            "${phase.queued} in Up Next · ${count(phase.history, "history entry", "history entries")}"
                    )
                    if (phase.downloads > 0) Text("Downloading ${count(phase.downloads, "episode")} again.")
                    if (phase.failedShows.isNotEmpty()) {
                        Text("Couldn't reach:", style = MaterialTheme.typography.titleSmall)
                        phase.failedShows.forEach { Text("• $it") }
                    }
                    if (phase.unmatched.isNotEmpty()) {
                        Text("No longer in their feeds:", style = MaterialTheme.typography.titleSmall)
                        phase.unmatched.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    transfer.dismiss()
                    if (phase.offerCloudAds) onOfferCloudAds()
                }) { Text("Done") }
            },
            dismissButton = if (phase.failedShows.isEmpty()) {
                null
            } else {
                {
                    TextButton(onClick = transfer::retryFailed, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text("Retry")
                    }
                }
            }
        )
        is ImportPhase.Failed -> AlertDialog(
            onDismissRequest = transfer::dismiss,
            title = { Text("Can't import this library") },
            text = { Text(phase.message) },
            confirmButton = { TextButton(onClick = transfer::dismiss) { Text("OK") } }
        )
    }
}

@Composable
private fun EnterWordDialog(
    phase: ImportPhase.EnterWord,
    transfer: DeviceTransferSource,
    text: String,
    onText: (String) -> Unit
) {
    var localError by remember(phase) { mutableStateOf<String?>(null) }
    val suggestions = remember(text) {
        transfer.suggestions(text).filterNot { it == text.trim().lowercase() }
    }
    val submit = {
        if (transfer.isWord(text)) {
            transfer.fetch(text)
        } else {
            localError = "That isn't one of PodWash's words. Check the spelling."
        }
    }
    val message = localError ?: phase.message
    AlertDialog(
        onDismissRequest = transfer::dismiss,
        modifier = Modifier.testTag("enterWordDialog"),
        title = { Text("Get from another device") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Enter the word shown on your other phone.")
                OutlinedTextField(
                    value = text,
                    onValueChange = {
                        onText(it.filter(Char::isLetter).take(6))
                        localError = null
                    },
                    singleLine = true,
                    isError = message != null,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Go
                    ),
                    keyboardActions = KeyboardActions(onGo = { submit() }),
                    modifier = Modifier.fillMaxWidth().testTag("transferWordField")
                )
                suggestions.forEach { word ->
                    Text(
                        word.replaceFirstChar { it.uppercase() },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable(role = Role.Button) {
                                onText(word)
                                localError = null
                            }
                            .testTag("transferSuggestion_$word"),
                        style = MaterialTheme.typography.bodyLarge
                    )
                }
                if (message != null) {
                    Text(message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(onClick = submit, modifier = Modifier.testTag("transferContinueButton")) { Text("Continue") }
        },
        dismissButton = { TextButton(onClick = transfer::dismiss) { Text("Cancel") } }
    )
}

@Composable
private fun ProgressDialog(title: String, message: String, progress: Float?) {
    AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnClickOutside = false, dismissOnBackPress = false),
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(message)
                if (progress != null) LinearProgressIndicator(progress = { progress }) else LinearProgressIndicator()
            }
        },
        confirmButton = {}
    )
}

private fun count(n: Int, one: String, many: String = one + "s") = "$n ${if (n == 1) one else many}"
