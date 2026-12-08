package com.barrandfarm.podwash.core.cleaning

import java.util.Locale
import kotlin.math.floor

/** Aggregated cleaning outcome for one episode's cached interval list (ADR-025). */
data class EpisodeCleaningSummary(
    val profanitySectionCount: Int,
    val adSectionCount: Int,
    /** Sum of `end - start` over unrelated-content intervals, in seconds. */
    val adDurationSeconds: Double,
    /** For example `"1.5 min"`. */
    val formattedAdMinutes: String,
)

object CleaningSummaryModel {
    /**
     * Aggregates a cache hit, including an empty list. Do not call it for a cache miss.
     * Counts what is stored, whatever the current settings (ADR-025 §3).
     */
    fun summary(intervals: List<CensorInterval>): EpisodeCleaningSummary {
        val ads = intervals.filter { it.source == IntervalSource.UNRELATED_CONTENT }
        val adSeconds = ads.sumOf { it.duration }
        return EpisodeCleaningSummary(
            profanitySectionCount = intervals.count { it.source == IntervalSource.PROFANITY },
            adSectionCount = ads.size,
            adDurationSeconds = adSeconds,
            formattedAdMinutes = formattedAdMinutes(adSeconds),
        )
    }

    /** Minutes rounded half up to one decimal (ADR-025 §4), always with a `.` separator. */
    fun formattedAdMinutes(adDurationSeconds: Double): String {
        val rounded = floor(adDurationSeconds / 60.0 * 10.0 + 0.5) / 10.0
        return String.format(Locale.ROOT, "%.1f min", rounded)
    }

    /** Machine-readable value: `profanity:N,ads:N,adMinutes:X.X`. */
    fun accessibilityValue(summary: EpisodeCleaningSummary): String =
        "profanity:${summary.profanitySectionCount},ads:${summary.adSectionCount}," +
            "adMinutes:${summary.formattedAdMinutes.removeSuffix(" min")}"

    /** Row copy, for example `2 profanity · 1 ad · 0.8 min ads`. */
    fun visibleLabel(summary: EpisodeCleaningSummary): String {
        val adNoun = if (summary.adSectionCount == 1) "ad" else "ads"
        return "${summary.profanitySectionCount} profanity · ${summary.adSectionCount} $adNoun · " +
            "${summary.formattedAdMinutes} ads"
    }
}
