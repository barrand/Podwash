package com.barrandfarm.podwash.core.cleaning

/** What playback does over a censor interval. [rawValue] is the persisted and contract form. */
enum class CensorAction(val rawValue: String) {
    MUTE("mute"),
    SKIP("skip");

    companion object {
        fun fromRaw(raw: String): CensorAction? = entries.firstOrNull { it.rawValue == raw }
    }
}

/**
 * Why an interval exists. Profanity and unrelated-content (ad) intervals keep independent
 * actions and can be filtered without re-running recognition (ADR-013 §3.2).
 */
enum class IntervalSource(val rawValue: String) {
    PROFANITY("profanity"),
    UNRELATED_CONTENT("unrelatedContent");

    companion object {
        fun fromRaw(raw: String): IntervalSource? = entries.firstOrNull { it.rawValue == raw }
    }
}

/** A padded, mergeable interval in seconds from the episode start. */
data class CensorInterval(
    val start: Double,
    val end: Double,
    val action: CensorAction = CensorAction.MUTE,
    val source: IntervalSource = IntervalSource.PROFANITY,
) {
    val duration: Double get() = maxOf(0.0, end - start)

    /** Strict overlap with `[otherStart, otherEnd]`; touching ranges do not overlap. */
    fun overlaps(otherStart: Double, otherEnd: Double): Boolean = otherStart < end && otherEnd > start
}
