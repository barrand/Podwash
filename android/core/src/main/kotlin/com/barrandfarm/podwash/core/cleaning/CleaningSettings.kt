package com.barrandfarm.podwash.core.cleaning

import com.barrandfarm.podwash.core.adspans.ContentReason
import kotlin.math.abs

/**
 * Sound played during mute intervals (ADR-017); silence is the default. [rawValue] matches
 * the iOS `MuteOverlayMode` raw values, so `OFF` persists as `"off"`.
 */
enum class MuteOverlayMode(val rawValue: String) {
    OFF("off"),
    BEEP("beep"),
    QUACK("quack");

    /** Stable asset ID for event recording and resource lookup; null for silence. */
    val assetId: String? get() = if (this == OFF) null else rawValue

    companion object {
        /** Unknown or missing values fall back to silence. */
        fun fromRaw(raw: String?): MuteOverlayMode = entries.firstOrNull { it.rawValue == raw } ?: OFF
    }
}

/** Non-normative prototype beep values (matching-spec §1); the overlay engine owns its ramps. */
object BeepOverlayDefaults {
    const val FREQUENCY_HZ = 1000.0
    const val VOLUME = 0.35
    const val FADE_SECONDS = 0.005
}

/** How far unrelated-content skipping reaches (iOS `SkipPreset`). */
enum class SkipPreset(val rawValue: String, val enabledReasons: Set<ContentReason>) {
    OBVIOUS("obvious", setOf(ContentReason.PAID_AD, ContentReason.UNDERWRITING)),
    MORE(
        "more",
        setOf(
            ContentReason.PAID_AD,
            ContentReason.UNDERWRITING,
            ContentReason.CROSS_SHOW_PROMO,
            ContentReason.PUBLISHER_PROMO,
            ContentReason.MEMBERSHIP_APPEAL,
        ),
    ),
    MOST("most", ContentReason.entries.toSet());

    /** True when any of the segment's reasons is enabled by this preset. */
    fun removes(reasons: Collection<ContentReason>): Boolean = reasons.any { it in enabledReasons }

    companion object {
        fun fromRaw(raw: String?): SkipPreset = entries.firstOrNull { it.rawValue == raw } ?: OBVIOUS
    }
}

/** Playback rates offered by the player (iOS `PlaybackEngine.supportedRates`). */
object PlaybackRates {
    val supported: List<Float> = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f)
    const val DEFAULT: Float = 1.0f

    /** The supported rate nearest to [rate]; the lower one wins a tie; non-finite gives 1.0. */
    fun nearest(rate: Float): Float {
        if (!rate.isFinite()) return DEFAULT
        return supported.minBy { abs(it - rate) }
    }
}

/**
 * Cleaning settings as plain values (ADR-010 §3). Persistence belongs to the data layer;
 * every change returns a new instance. Fresh defaults are the PRD profile: F, S, D and
 * slur categories on, mute, silence, 1.0×, unrelated content off.
 */
data class CleaningSettings(
    val enabledCategoryIds: Set<String> = WordCategories.defaultEnabledIds,
    /** Normalized custom words in the order they were added. */
    val customWords: List<String> = emptyList(),
    val defaultAction: CensorAction = CensorAction.MUTE,
    val muteOverlayMode: MuteOverlayMode = MuteOverlayMode.OFF,
    val defaultPlaybackRate: Float = PlaybackRates.DEFAULT,
    val unrelatedContentEnabled: Boolean = false,
    val unrelatedContentAction: CensorAction = CensorAction.SKIP,
    val skipPreset: SkipPreset = SkipPreset.OBVIOUS,
) {
    /** Enabled IDs, sorted, as iOS persists them. */
    val sortedEnabledCategoryIds: List<String> get() = enabledCategoryIds.sorted()

    fun isCategoryEnabled(categoryId: String): Boolean = categoryId in enabledCategoryIds

    fun withCategoryEnabled(categoryId: String, enabled: Boolean): CleaningSettings =
        copy(enabledCategoryIds = if (enabled) enabledCategoryIds + categoryId else enabledCategoryIds - categoryId)

    /** Adds the normalized form; empty or duplicate words change nothing. */
    fun withCustomWordAdded(raw: String): CleaningSettings {
        val normalized = WordMatcher.normalize(raw)
        if (normalized.isEmpty() || normalized in customWords) return this
        return copy(customWords = customWords + normalized)
    }

    /** Removes the word whose normalized form equals that of [rawOrNormalized]. */
    fun withCustomWordRemoved(rawOrNormalized: String): CleaningSettings {
        val normalized = WordMatcher.normalize(rawOrNormalized)
        if (normalized.isEmpty()) return this
        return copy(customWords = customWords - normalized)
    }

    /** Snaps to the nearest supported rate. */
    fun withPlaybackRate(rate: Float): CleaningSettings = copy(defaultPlaybackRate = PlaybackRates.nearest(rate))

    /** Union of enabled category seeds and custom words, normalized. */
    fun activeNormalizedTargetSet(): Set<String> =
        WordMatcher.normalizedTargetSet(enabledCategoryIds.flatMap(WordCategories::words) + customWords)

    /** Keeps only known category IDs and a supported rate, for values read from storage. */
    fun sanitized(): CleaningSettings = copy(
        enabledCategoryIds = enabledCategoryIds.filterTo(LinkedHashSet()) { it in WordCategories.allIds },
        customWords = customWords.map(WordMatcher::normalize).filter(String::isNotEmpty).distinct(),
        defaultPlaybackRate = PlaybackRates.nearest(defaultPlaybackRate),
    )
}
