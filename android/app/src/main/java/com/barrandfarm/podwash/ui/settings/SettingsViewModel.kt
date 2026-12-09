package com.barrandfarm.podwash.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.barrandfarm.podwash.ui.data.AdRemovalPreset
import com.barrandfarm.podwash.ui.data.CensorMode
import com.barrandfarm.podwash.ui.data.MuteOverlay
import com.barrandfarm.podwash.ui.data.SettingsSource
import com.barrandfarm.podwash.ui.data.SettingsState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

data class SettingsUiState(
    val settings: SettingsState = SettingsState(),
    val customWordDraft: String = "",
    /** The explicit cloud consent dialog is showing. */
    val consentRequested: Boolean = false
) {
    val canAddCustomWord: Boolean get() = normalizedWord(customWordDraft).isNotEmpty()
}

internal fun normalizedWord(raw: String): String = raw.trim().lowercase()

/**
 * Cloud ad detection is opt-in. Nothing reaches [SettingsSource.setCloudAdDetection]
 * with `true` unless the listener accepts the consent dialog.
 */
class SettingsViewModel(private val source: SettingsSource) : ViewModel() {
    private val draft = MutableStateFlow("")
    private val consent = MutableStateFlow(false)

    val state: StateFlow<SettingsUiState> = combine(source.settings, draft, consent, ::SettingsUiState)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsUiState(source.settings.value))

    /** The one-time iPhone import, when this build offers it. */
    val transferImport = source.transferImport

    /** After an import, offer cloud ad detection again if the iPhone used it and it is off here. */
    fun offerCloudAdsAfterImport() {
        if (!source.settings.value.cloudAdDetection) consent.value = true
    }

    fun setCategory(id: String, enabled: Boolean) = source.setCategoryEnabled(id, enabled)
    fun setCensorMode(mode: CensorMode) = source.setCensorMode(mode)
    fun setOverlay(overlay: MuteOverlay) = source.setOverlay(overlay)
    fun setDefaultSpeed(speed: Float) = source.setDefaultSpeed(speed)
    fun setSmartAutoplay(enabled: Boolean) = source.setSmartAutoplay(enabled)
    fun setKeepEpisodesReady(enabled: Boolean) = source.setKeepEpisodesReady(enabled)
    fun setAdsAction(mode: CensorMode) = source.setAdsAction(mode)
    fun setAdPreset(preset: AdRemovalPreset) = source.setAdPreset(preset)

    fun onDraftChange(value: String) {
        draft.value = value
    }

    fun addCustomWord() {
        val word = normalizedWord(draft.value)
        if (word.isEmpty()) return
        source.addCustomWord(word)
        draft.value = ""
    }

    fun removeCustomWord(word: String) = source.removeCustomWord(word)

    fun onSkipAdsToggled(enabled: Boolean) {
        when {
            !enabled -> source.setSkipAds(false)
            source.settings.value.cloudAdDetection -> source.setSkipAds(true)
            else -> consent.value = true
        }
    }

    fun onCloudDetectionToggled(enabled: Boolean) {
        if (enabled) {
            consent.value = true
        } else {
            source.setCloudAdDetection(false)
            source.setSkipAds(false)
        }
    }

    fun acceptConsent() {
        consent.value = false
        source.setCloudAdDetection(true)
        source.setSkipAds(true)
    }

    fun declineConsent() {
        consent.value = false
        source.declineCloudAdDetection()
    }
}
