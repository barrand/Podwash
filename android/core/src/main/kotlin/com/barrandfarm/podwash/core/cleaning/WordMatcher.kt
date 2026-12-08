package com.barrandfarm.podwash.core.cleaning

import java.util.Locale

/**
 * Token normalization and exact set-membership matching (matching-spec §3–4).
 *
 * There is no stemming, substring or fuzzy matching: inflections are enumerated in the
 * word lists instead ([WordCategories]).
 */
object WordMatcher {

    /**
     * Normalizes a raw ASR token (matching-spec §3).
     *
     * 1. Lowercase, then trim surrounding whitespace.
     * 2. Strip leading and trailing runs of any character outside `a-z` and `0-9`
     *    (edge apostrophes included).
     * 3. Leave interior characters alone: `"f*ck"` stays `"f*ck"` and `"shit's"` stays
     *    `"shit's"`, which is not `"shit"`.
     */
    fun normalize(word: String): String {
        val lowered = word.lowercase(Locale.ROOT)
        val first = lowered.indexOfFirst(::isBoundaryKeep)
        if (first < 0) return ""
        val last = lowered.indexOfLast(::isBoundaryKeep)
        return lowered.substring(first, last + 1)
    }

    /** Exact membership of an already-normalized token. The empty string never matches. */
    fun matches(normalizedWord: String, targetSet: Set<String>): Boolean =
        normalizedWord.isNotEmpty() && normalizedWord in targetSet

    /** Normalizes each raw target and drops empty results (spec §4). */
    fun normalizedTargetSet(words: Iterable<String>): Set<String> =
        words.mapNotNullTo(LinkedHashSet()) { normalize(it).ifEmpty { null } }

    private fun isBoundaryKeep(c: Char): Boolean = c in 'a'..'z' || c in '0'..'9'
}
