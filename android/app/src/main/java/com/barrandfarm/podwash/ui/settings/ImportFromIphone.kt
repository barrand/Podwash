package com.barrandfarm.podwash.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.barrandfarm.podwash.ui.data.ImportPhase
import com.barrandfarm.podwash.ui.data.TransferImportSource

/**
 * Settings → Import from iPhone: pick the file exported by PodWash on iPhone, preview it,
 * import it, then show what came across (docs/specs/ios-to-android-transfer.md §7).
 */
@Composable
fun ImportFromIphoneRow(transfer: TransferImportSource, onOfferCloudAds: () -> Unit) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) transfer.open(uri.toString())
    }
    ListItem(
        headlineContent = { Text("Import from iPhone") },
        supportingContent = {
            Text("Choose the file from Settings → Move to Android in PodWash on your iPhone.")
        },
        modifier = Modifier
            .clickable(role = Role.Button) {
                picker.launch(arrayOf("application/json", "application/octet-stream", "*/*"))
            }
            .testTag("importFromIphoneRow")
    )
    val phase by transfer.phase.collectAsState()
    ImportDialog(phase, transfer, onOfferCloudAds)
}

@Composable
private fun ImportDialog(phase: ImportPhase, transfer: TransferImportSource, onOfferCloudAds: () -> Unit) {
    when (phase) {
        ImportPhase.Idle -> Unit
        ImportPhase.Reading -> ProgressDialog("Reading the file…", null)
        is ImportPhase.Importing -> ProgressDialog(
            if (phase.total > 0) "Adding shows (${phase.done} of ${phase.total})…" else "Importing…",
            if (phase.total > 0) phase.done.toFloat() / phase.total else null
        )
        is ImportPhase.Preview -> AlertDialog(
            onDismissRequest = transfer::dismiss,
            modifier = Modifier.testTag("importPreviewDialog"),
            title = { Text("Import from iPhone?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "${count(phase.shows, "show")} · ${count(phase.episodes, "episode")} with progress · " +
                            "${phase.queued} in Up Next · ${count(phase.history, "history entry", "history entries")}"
                    )
                    Text("PodWash subscribes to each show again and downloads your unplayed downloads again.")
                    if (phase.hasExisting) {
                        Text(
                            "For episodes in the file, the iPhone's progress replaces what is here. Nothing else is removed.",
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
            title = { Text("Can't import this file") },
            text = { Text(phase.message) },
            confirmButton = { TextButton(onClick = transfer::dismiss) { Text("OK") } }
        )
    }
}

@Composable
private fun ProgressDialog(message: String, progress: Float?) {
    AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnClickOutside = false, dismissOnBackPress = false),
        title = { Text("Importing from iPhone") },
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
