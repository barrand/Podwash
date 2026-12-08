package com.barrandfarm.podwash.core.cleaning

import com.barrandfarm.podwash.core.cleaning.SharedFixtures.contract
import com.barrandfarm.podwash.core.cleaning.SharedFixtures.objects
import com.barrandfarm.podwash.core.cleaning.SharedFixtures.rule
import com.barrandfarm.podwash.core.cleaning.SharedFixtures.strings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WordMatcherTest {
    private val matching = contract("cleaning/matching.v1.json")

    @Test fun normalizeMatchesTheSharedSpecTable() {
        for (case in objects(
            rule(matching, "cleaning.normalize.spec-table").getJSONObject("given").getJSONArray("cases")
        )) {
            assertEquals(
                case.getString("raw"),
                case.getString("normalized"),
                WordMatcher.normalize(case.getString("raw"))
            )
        }
    }

    @Test fun normalizeKeepsInteriorPunctuation() {
        assertEquals("f*ck", WordMatcher.normalize("f*ck"))
        assertEquals("shit's", WordMatcher.normalize("shit's"))
        assertNotEquals("shit", WordMatcher.normalize("shit's"))
        assertEquals("ship", WordMatcher.normalize("'ship'"))
    }

    @Test fun exactMembershipCasesFromTheContract() {
        for (id in listOf("cleaning.match.exact-membership", "cleaning.match.interior-apostrophe-distinct")) {
            val given = rule(matching, id).getJSONObject("given")
            val targets = WordMatcher.normalizedTargetSet(strings(given.getJSONArray("targetWords")))
            for (case in objects(given.getJSONArray("cases"))) {
                val token = case.getString("token")
                assertEquals(
                    "$id: $token",
                    case.getBoolean("matches"),
                    WordMatcher.matches(WordMatcher.normalize(token), targets)
                )
            }
        }
    }

    @Test fun targetSetIsNormalizedAndDropsEmptyWords() {
        val given = rule(matching, "cleaning.targets.normalized-set")
        assertEquals(
            strings(given.getJSONObject("expect").getJSONArray("targetSet")).toSet(),
            WordMatcher.normalizedTargetSet(strings(given.getJSONObject("given").getJSONArray("targetWords")))
        )
    }

    @Test fun emptyTokenNeverMatchesEvenAnEmptyTarget() {
        assertFalse(WordMatcher.matches("", setOf("")))
    }

    @Test fun harmlessProfileHasNoSubstringFalsePositive() {
        val targets = WordMatcher.normalizedTargetSet(WordProfiles.harmless)
        assertTrue(WordMatcher.matches("ship", targets))
        assertTrue(WordMatcher.matches("shipped", targets))
        assertFalse(WordMatcher.matches("shipment", targets))
        assertFalse(WordMatcher.matches("well", targets))
    }

    @Test fun obfuscatedCategorySeedsMatch() {
        val sWord = WordMatcher.normalizedTargetSet(WordCategories.words(WordCategories.S_WORD))
        val fWord = WordMatcher.normalizedTargetSet(WordCategories.words(WordCategories.F_WORD))
        assertTrue(WordMatcher.matches(WordMatcher.normalize("sh!t"), sWord))
        assertTrue(WordMatcher.matches(WordMatcher.normalize("f*ck"), fWord))
        assertTrue(WordMatcher.matches(WordMatcher.normalize("sh1thole"), sWord))
    }

    /** Ports iOS `testCommonCurseVariantsMatchTheirCategoryTargetSet`. */
    @Test fun commonVariantsAreEnumeratedInTheirCategory() {
        val cases = listOf(
            "sWord" to "shitless", "sWord" to "shitstorm", "sWord" to "shittiest",
            "fWord" to "fuckups", "fWord" to "unfuckingbelievable", "dWord" to "damndest",
            "otherProfanity" to "jackasses", "otherProfanity" to "dickwads", "otherProfanity" to "twatwaffles"
        )
        for ((category, word) in cases) {
            val targets = WordMatcher.normalizedTargetSet(WordCategories.words(category))
            assertTrue("$word must be in $category", WordMatcher.matches(WordMatcher.normalize(word), targets))
        }
    }
}
