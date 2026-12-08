package com.barrandfarm.podwash.data.settings

/** iOS `SettingsCleaningAction`. */
enum class CleaningAction { Mute, Skip }

/** iOS `SkipPreset`: which removable content reasons are on. */
enum class SkipPreset { Obvious, More, Most }

/** iOS `MuteOverlayMode`. */
enum class MuteOverlay { Off, Beep, Quack }

/**
 * User settings with the iOS defaults (`SettingsStore`, ADR-010). Word
 * category ids are the iOS ids (`fWord`, `sWord`, ...), so word lists in
 * :core map one-to-one.
 */
data class AppSettings(
    val enabledWordCategories: Set<String> = DEFAULT_WORD_CATEGORIES,
    /** Normalized (trimmed, lowercased), unique, in the order added. */
    val customWords: List<String> = emptyList(),
    val cleaningAction: CleaningAction = CleaningAction.Mute,
    val unrelatedContentEnabled: Boolean = false,
    val unrelatedContentAction: CleaningAction = CleaningAction.Skip,
    val skipPreset: SkipPreset = SkipPreset.Obvious,
    val muteOverlay: MuteOverlay = MuteOverlay.Off,
    /** One of [SUPPORTED_PLAYBACK_SPEEDS]. */
    val defaultPlaybackSpeed: Float = 1.0f,
    val smartAutoplayEnabled: Boolean = true,
    /** "Keep episodes ready automatically". */
    val autoDownloadEnabled: Boolean = true,
    /** Automatic downloads wait for an unmetered network. Explicit downloads ignore this. */
    val autoDownloadRequiresWifi: Boolean = true,
    val cloudProcessingEnabled: Boolean = false,
    val cloudConsentPrompted: Boolean = false,
    /** Explicit consent to the current disclosure; never inferred from the toggle. */
    val cloudConsentGranted: Boolean = false,
    val automaticPreparationNoticeDismissed: Boolean = false,
) {
    /** iOS `canUseCloudTranscriptProcessing`. */
    val canUseCloudProcessing: Boolean get() = cloudProcessingEnabled && cloudConsentGranted

    companion object {
        val DEFAULT_WORD_CATEGORIES = setOf("dWord", "fWord", "racialSlurs", "sWord")
        val ALL_WORD_CATEGORIES = DEFAULT_WORD_CATEGORIES + setOf("godsName", "otherProfanity")
        val SUPPORTED_PLAYBACK_SPEEDS = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f)

        fun nearestSupportedSpeed(speed: Float): Float =
            if (speed.isNaN()) 1.0f else SUPPORTED_PLAYBACK_SPEEDS.minBy { kotlin.math.abs(it - speed) }
    }
}
