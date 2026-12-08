package com.barrandfarm.podwash.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties

const val PRIVACY_URL = "https://podwash-support.web.app/privacy"
const val SUPPORT_URL = "https://podwash-support.web.app/support"

/**
 * Explicit consent for cloud ad detection. Not dismissible by tapping outside:
 * the listener must choose.
 */
@Composable
fun CloudConsentDialog(onAccept: () -> Unit, onDecline: () -> Unit) {
    val uri = LocalUriHandler.current
    AlertDialog(
        onDismissRequest = onDecline,
        properties = DialogProperties(dismissOnClickOutside = false),
        modifier = Modifier.testTag("cloudConsentDialog"),
        title = { Text("Do you want PodWash to automatically skip ads?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "PodWash can look for likely ad breaks. To do that, it sends the text from an on-device transcript " +
                        "and its timestamps to TypeSafe's Jev cloud model. It never sends the podcast audio.",
                )
                Text(
                    "This is optional. You can turn cloud ad detection off at any time in Settings.",
                    style = MaterialTheme.typography.bodySmall,
                )
                TextButton(onClick = { uri.openUri(PRIVACY_URL) }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Read the Privacy Policy")
                }
            }
        },
        confirmButton = { Button(onClick = onAccept) { Text("Turn On Ad Skips") } },
        dismissButton = { TextButton(onClick = onDecline) { Text("Not now") } },
    )
}
