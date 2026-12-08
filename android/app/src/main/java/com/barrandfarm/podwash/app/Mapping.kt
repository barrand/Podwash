package com.barrandfarm.podwash.app

import com.barrandfarm.podwash.core.adspans.AdSkipSpans
import com.barrandfarm.podwash.core.adspans.ContentSegment
import com.barrandfarm.podwash.core.cleaning.CensorAction
import com.barrandfarm.podwash.core.cleaning.CensorInterval
import com.barrandfarm.podwash.core.cleaning.CleaningSettings
import com.barrandfarm.podwash.core.cleaning.IntervalBuilder
import com.barrandfarm.podwash.core.cleaning.IntervalSource
import com.barrandfarm.podwash.core.cleaning.MuteOverlayMode
import com.barrandfarm.podwash.core.cleaning.SkipPreset
import com.barrandfarm.podwash.core.cleaning.WordCategories
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.data.settings.AppSettings
import com.barrandfarm.podwash.data.settings.CleaningAction
import com.barrandfarm.podwash.data.settings.MuteOverlay as DataMuteOverlay
import com.barrandfarm.podwash.data.settings.SkipPreset as DataSkipPreset
import com.barrandfarm.podwash.playback.audio.OverlayMode
import com.barrandfarm.podwash.ui.data.AdRemovalPreset
import com.barrandfarm.podwash.ui.data.CensorMode
import com.barrandfarm.podwash.ui.data.EpisodeKey as UiKey
import com.barrandfarm.podwash.ui.data.MuteOverlay
import com.barrandfarm.podwash.ui.data.SettingsState
import com.barrandfarm.podwash.ui.data.WordCategory

/**
 * The playback module identifies episodes by one string (media IDs, saved positions, span
 * lookups). It is the feed URL and episode ID joined by a newline, which neither contains,
 * the same form `:analysis` uses for its analysis ID.
 */
object EpisodeIds {
    private const val SEPARATOR = '\n'

    fun encode(key: EpisodeKey): String = key.feedUrl + SEPARATOR + key.episodeId

    fun decode(id: String): EpisodeKey? {
        val at = id.indexOf(SEPARATOR)
        if (at <= 0 || at == id.length - 1) return null
        return EpisodeKey(id.substring(0, at), id.substring(at + 1))
    }
}

fun UiKey.toCore(): EpisodeKey = EpisodeKey(feedUrl, episodeId)

fun EpisodeKey.toUi(): UiKey = UiKey(feedUrl, episodeId)

/** How an episode is played: cleaned, the original audio, or cleaned without ad skipping. */
enum class PlaybackMode { CLEANED, ORIGINAL, WITHOUT_AD_SKIPPING }

/** Settings as the `:core` cleaning rules see them (stored values are already normalized). */
fun AppSettings.toCleaning(): CleaningSettings = CleaningSettings(
    enabledCategoryIds = enabledWordCategories,
    customWords = customWords,
    defaultAction = cleaningAction.toCore(),
    muteOverlayMode = when (muteOverlay) {
        DataMuteOverlay.Off -> MuteOverlayMode.OFF
        DataMuteOverlay.Beep -> MuteOverlayMode.BEEP
        DataMuteOverlay.Quack -> MuteOverlayMode.QUACK
    },
    defaultPlaybackRate = defaultPlaybackSpeed,
    unrelatedContentEnabled = unrelatedContentEnabled,
    unrelatedContentAction = unrelatedContentAction.toCore(),
    skipPreset = when (skipPreset) {
        DataSkipPreset.Obvious -> SkipPreset.OBVIOUS
        DataSkipPreset.More -> SkipPreset.MORE
        DataSkipPreset.Most -> SkipPreset.MOST
    }
).sanitized()

fun CleaningAction.toCore(): CensorAction = when (this) {
    CleaningAction.Mute -> CensorAction.MUTE
    CleaningAction.Skip -> CensorAction.SKIP
}

fun AppSettings.overlayMode(): OverlayMode = when (muteOverlay) {
    DataMuteOverlay.Off -> OverlayMode.OFF
    DataMuteOverlay.Beep -> OverlayMode.BEEP
    DataMuteOverlay.Quack -> OverlayMode.QUACK
}

/**
 * Committed intervals with the listener's current choices applied (`IntervalBuilder.applyActions`),
 * then narrowed by the per-episode [mode]: original audio has no intervals, and "without ad
 * skipping" drops unrelated-content intervals.
 */
fun playbackIntervals(
    committed: List<CensorInterval>,
    settings: AppSettings,
    mode: PlaybackMode
): List<CensorInterval> {
    if (mode == PlaybackMode.ORIGINAL) return emptyList()
    val applied = IntervalBuilder.applyActions(
        committed,
        settings.cleaningAction.toCore(),
        settings.unrelatedContentEnabled,
        settings.unrelatedContentAction.toCore()
    )
    return if (mode == PlaybackMode.WITHOUT_AD_SKIPPING) {
        applied.filter { it.source == IntervalSource.PROFANITY }
    } else {
        applied
    }
}

/**
 * Committed intervals with the cloud ad [segments] the listener's skip preset removes
 * (`AdSkipSpans`). Ads keep `source = unrelatedContent`, so [playbackIntervals] applies the
 * Skip Ads switch, its action and the playback mode to them like any unrelated content.
 */
fun withAds(
    committed: List<CensorInterval>,
    segments: List<ContentSegment>,
    settings: AppSettings
): List<CensorInterval> = if (segments.isEmpty()) {
    committed
} else {
    AdSkipSpans.combine(committed, AdSkipSpans.intervals(segments, settings.toCleaning().skipPreset))
}

/**
 * UI settings screen state. [cloudAdDetection] comes from the cloud consent store
 * (`CloudAdDetection`), not from the `:data` cloud flags, which the app no longer uses.
 */
fun AppSettings.toUi(buildId: String, cloudAdDetection: Boolean = false): SettingsState = SettingsState(
    categories = WordCategories.allIds.map {
        WordCategory(
            it,
            WordCategories.displayTitle(it),
            it in enabledWordCategories
        )
    },
    customWords = customWords,
    censorMode = cleaningAction.toUi(),
    overlay = when (muteOverlay) {
        DataMuteOverlay.Off -> MuteOverlay.Off
        DataMuteOverlay.Beep -> MuteOverlay.Beep
        DataMuteOverlay.Quack -> MuteOverlay.Quack
    },
    defaultSpeed = defaultPlaybackSpeed,
    skipAds = unrelatedContentEnabled,
    adsAction = unrelatedContentAction.toUi(),
    adPreset = when (skipPreset) {
        DataSkipPreset.Obvious -> AdRemovalPreset.Obvious
        DataSkipPreset.More -> AdRemovalPreset.More
        DataSkipPreset.Most -> AdRemovalPreset.Most
    },
    cloudAdDetection = cloudAdDetection,
    smartAutoplay = smartAutoplayEnabled,
    keepEpisodesReady = autoDownloadEnabled,
    buildId = buildId
)

fun CleaningAction.toUi(): CensorMode = if (this == CleaningAction.Mute) CensorMode.Mute else CensorMode.Skip

fun CensorMode.toData(): CleaningAction = if (this == CensorMode.Mute) CleaningAction.Mute else CleaningAction.Skip

fun MuteOverlay.toData(): DataMuteOverlay = when (this) {
    MuteOverlay.Off -> DataMuteOverlay.Off
    MuteOverlay.Beep -> DataMuteOverlay.Beep
    MuteOverlay.Quack -> DataMuteOverlay.Quack
}

fun AdRemovalPreset.toData(): DataSkipPreset = when (this) {
    AdRemovalPreset.Obvious -> DataSkipPreset.Obvious
    AdRemovalPreset.More -> DataSkipPreset.More
    AdRemovalPreset.Most -> DataSkipPreset.Most
}
