package com.barrandfarm.podwash.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.barrandfarm.podwash.ui.components.NoSuggestionsTextInput
import com.barrandfarm.podwash.ui.components.SupportedSpeeds
import com.barrandfarm.podwash.ui.components.speedLabel
import com.barrandfarm.podwash.ui.data.AdRemovalPreset
import com.barrandfarm.podwash.ui.data.CensorMode
import com.barrandfarm.podwash.ui.data.MuteOverlay
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private fun presetTitle(p: AdRemovalPreset) = when (p) {
    AdRemovalPreset.Obvious -> "Skip obvious interruptions"
    AdRemovalPreset.More -> "Skip more interruptions"
    AdRemovalPreset.Most -> "Skip most interruptions"
}

private fun presetDetail(p: AdRemovalPreset) = when (p) {
    AdRemovalPreset.Obvious -> "Paid ads and sponsor messages."
    AdRemovalPreset.More -> "Also promos and support messages. May remove material you would prefer to hear."
    AdRemovalPreset.Most -> "Also requests, credits, network IDs, and sign-offs. May remove material you would prefer to hear."
}

@Composable
fun SettingsScreen(state: SettingsUiState, viewModel: SettingsViewModel, modifier: Modifier = Modifier) {
    val s = state.settings
    val uri = LocalUriHandler.current
    // Edge-to-edge: the window doesn't resize for the keyboard, so the list makes room itself.
    LazyColumn(modifier.fillMaxSize().imePadding().testTag("settingsList")) {
        section("Cleaning defaults")
        item {
            ChoiceRow("Default cleaning action", CensorMode.entries, s.censorMode, {
                it.name
            }, viewModel::setCensorMode)
            ChoiceRow("Mute overlay sound", MuteOverlay.entries, s.overlay, { it.name }, viewModel::setOverlay)
            SpeedRow(s.defaultSpeed, viewModel::setDefaultSpeed)
        }

        section("Ads")
        item {
            SwitchRow(
                "Skip ads",
                "Skips or mutes segments that seem like ads.",
                s.skipAds,
                viewModel::onSkipAdsToggled,
                tag = "skipAdsSwitch"
            )
            SwitchRow(
                "Use cloud ad detection",
                "Sends the text from your on-device transcript—not audio—to identify ads.",
                s.cloudAdDetection,
                viewModel::onCloudDetectionToggled,
                tag = "cloudDetectionSwitch"
            )
            if (s.skipAds) {
                ChoiceRow("Ads action", listOf(CensorMode.Skip, CensorMode.Mute), s.adsAction, {
                    it.name
                }, viewModel::setAdsAction)
            }
            Text(
                "Choose what PodWash skips",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp)
            )
        }
        item {
            Box(Modifier.selectableGroup()) {
                androidx.compose.foundation.layout.Column {
                    AdRemovalPreset.entries.forEach { preset ->
                        ListItem(
                            headlineContent = { Text(presetTitle(preset)) },
                            supportingContent = { Text(presetDetail(preset)) },
                            leadingContent = { RadioButton(selected = s.adPreset == preset, onClick = null) },
                            trailingContent = if (preset !=
                                AdRemovalPreset.Obvious
                            ) {
                                ({ AssistChip(onClick = {}, label = { Text("Experimental") }, enabled = false) })
                            } else {
                                null
                            },
                            modifier = Modifier.selectable(selected = s.adPreset == preset, role = Role.RadioButton) {
                                viewModel.setAdPreset(preset)
                            }
                        )
                    }
                }
            }
        }

        section("Word categories")
        items(s.categories, key = { "cat_" + it.id }) { category ->
            ListItem(
                headlineContent = { Text(category.title) },
                leadingContent = { Checkbox(checked = category.enabled, onCheckedChange = null) },
                modifier = Modifier
                    .toggleable(value = category.enabled, role = Role.Checkbox) {
                        viewModel.setCategory(category.id, it)
                    }
                    .testTag("category_${category.id}")
            )
        }

        section("Custom words")
        item {
            val bringIntoView = remember { BringIntoViewRequester() }
            val scope = rememberCoroutineScope()
            NoSuggestionsTextInput {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp).bringIntoViewRequester(bringIntoView),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = state.customWordDraft,
                        onValueChange = viewModel::onDraftChange,
                        label = { Text("Custom word") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            imeAction = ImeAction.Done
                        ),
                        keyboardActions = KeyboardActions(onDone = { viewModel.addCustomWord() }),
                        modifier = Modifier.weight(1f).testTag("customWordField").onFocusChanged { focus ->
                            // Once the keyboard has animated in and the list has shrunk, bring
                            // the field and its Add button above it.
                            if (focus.isFocused) {
                                scope.launch {
                                    delay(KEYBOARD_SETTLE_MS)
                                    bringIntoView.bringIntoView()
                                }
                            }
                        }
                    )
                    Button(
                        onClick = viewModel::addCustomWord,
                        enabled = state.canAddCustomWord,
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Text("Add")
                    }
                }
            }
            if (s.customWords.isEmpty()) {
                Text("No custom words", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        items(s.customWords, key = { "word_$it" }) { word ->
            ListItem(
                headlineContent = { Text(word) },
                trailingContent = {
                    IconButton(
                        onClick = {
                            viewModel.removeCustomWord(word)
                        },
                        modifier = Modifier.size(48.dp).semantics {
                            contentDescription =
                                "Remove custom word $word"
                        }
                    ) {
                        Icon(Icons.Filled.Delete, contentDescription = null)
                    }
                }
            )
        }

        section("Episode behavior")
        item {
            SwitchRow(
                "Smart autoplay",
                "When Up Next is empty, continues across subscriptions.",
                s.smartAutoplay,
                viewModel::setSmartAutoplay,
                tag = "smartAutoplaySwitch"
            )
            SwitchRow(
                "Keep episodes ready automatically",
                "Prepares your next two choices. Automatic downloads use Wi-Fi.",
                s.keepEpisodesReady,
                viewModel::setKeepEpisodesReady,
                tag = "keepReadySwitch"
            )
        }

        viewModel.transferImport?.let { transfer ->
            section("Move from iPhone")
            item { ImportFromIphoneRow(transfer, onOfferCloudAds = viewModel::offerCloudAdsAfterImport) }
        }

        section("Privacy & Support")
        item {
            Text(
                "Learn how PodWash handles information or get help.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp)
            )
            LinkRow("Privacy Policy") { uri.openUri(PRIVACY_URL) }
            LinkRow("Contact Support") { uri.openUri(SUPPORT_URL) }
        }

        section("Build")
        item {
            ListItem(headlineContent = {
                Text("Build")
            }, supportingContent = { Text(s.buildId) }, modifier = Modifier.testTag("buildId"))
        }
    }
    if (state.consentRequested) {
        CloudConsentDialog(onAccept = viewModel::acceptConsent, onDecline = viewModel::declineConsent)
    }
}

private fun LazyListScope.section(title: String) {
    item(key = "section_$title") {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 24.dp, bottom = 4.dp).semantics { heading() }
        )
    }
}

@Composable
private fun SwitchRow(title: String, subtitle: String?, checked: Boolean, onChange: (Boolean) -> Unit, tag: String) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = subtitle?.let { { Text(it) } },
        trailingContent = { Switch(checked = checked, onCheckedChange = null) },
        modifier = Modifier.toggleable(value = checked, role = Role.Switch, onValueChange = onChange).testTag(tag)
    )
}

@Composable
private fun <T> ChoiceRow(title: String, options: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    androidx.compose.foundation.layout.Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(bottom = 6.dp))
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            options.forEachIndexed { index, option ->
                SegmentedButton(
                    selected = option == selected,
                    onClick = { onSelect(option) },
                    shape = SegmentedButtonDefaults.itemShape(index, options.size),
                    modifier = Modifier.semantics { contentDescription = "$title: ${label(option)}" }
                ) { Text(label(option)) }
            }
        }
    }
}

@Composable
private fun SpeedRow(speed: Float, onSelect: (Float) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        ListItem(
            headlineContent = { Text("Default playback speed") },
            trailingContent = { Text(speedLabel(speed)) },
            modifier = Modifier.clickable(onClickLabel = "Change default playback speed") {
                open = true
            }.testTag("defaultSpeedRow")
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            SupportedSpeeds.forEach { option ->
                DropdownMenuItem(text = { Text(speedLabel(option)) }, onClick = {
                    open = false
                    onSelect(option)
                })
            }
        }
    }
}

@Composable
private fun LinkRow(title: String, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        trailingContent = { Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null) },
        modifier = Modifier.clickable(role = Role.Button, onClickLabel = "Open in browser", onClick = onClick)
    )
}

/** The keyboard animates in over about 250 ms; bring the field into view after it. */
private const val KEYBOARD_SETTLE_MS = 350L
