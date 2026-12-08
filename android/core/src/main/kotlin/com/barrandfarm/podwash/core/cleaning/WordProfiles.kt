package com.barrandfarm.podwash.core.cleaning

/**
 * Fixture word profiles (matching-spec §7). Production settings compose
 * [WordCategories] instead; these stay for matcher and pipeline tests.
 */
object WordProfiles {
    /** Clean-language test profile; also the prototype's default target list. */
    val harmless: List<String> = listOf("freak", "freaking", "ship", "shipped")

    /** Union of the F-word and S-word seeds, first occurrence of each normalized word kept. */
    val profanity: List<String> by lazy {
        val seen = HashSet<String>()
        (WordCategories.words(WordCategories.F_WORD) + WordCategories.words(WordCategories.S_WORD))
            .filter { word -> WordMatcher.normalize(word).let { it.isNotEmpty() && seen.add(it) } }
    }
}
