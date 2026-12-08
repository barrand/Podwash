package com.barrandfarm.podwash.core.cleaning

import com.barrandfarm.podwash.core.cleaning.SharedFixtures.contract
import com.barrandfarm.podwash.core.cleaning.SharedFixtures.objects
import com.barrandfarm.podwash.core.cleaning.SharedFixtures.strings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WordCategoriesContractTest {
    private val fixture = contract("cleaning/word-categories.v1.json")

    @Test fun idsOrderAndDefaultsMatchTheContract() {
        assertEquals(strings(fixture.getJSONArray("categoryOrder")), WordCategories.allIds)
        assertEquals(strings(fixture.getJSONArray("defaultEnabledIDs")).toSet(), WordCategories.defaultEnabledIds)
        assertEquals(setOf("dWord", "fWord", "racialSlurs", "sWord"), WordCategories.defaultEnabledIds)
    }

    @Test fun seedListsAndTitlesMatchTheContractExactly() {
        for (category in objects(fixture.getJSONArray("categories"))) {
            val id = category.getString("id")
            assertEquals(id, strings(category.getJSONArray("words")), WordCategories.words(id))
            assertEquals(id, category.getString("title"), WordCategories.displayTitle(id))
            assertEquals(id, category.getBoolean("defaultEnabled"), id in WordCategories.defaultEnabledIds)
        }
        assertEquals(strings(fixture.getJSONArray("harmlessTestProfile")), WordProfiles.harmless)
    }

    /** The contract was extracted from iOS; this catches an iOS edit that skipped the fixture. */
    @Test fun everyIosSeedWordIsInTheContract() {
        val swift = SharedFixtures.repoFile("PodWash/PodWash/WordCategories.swift")
        val quoted = Regex("""^\s+"([^"]*)",\r?$""", RegexOption.MULTILINE).findAll(swift).map {
            it.groupValues[1]
        }.toList()
        val all = WordCategories.allIds.flatMap(WordCategories::words)
        assertEquals(quoted.size, all.size)
        assertEquals(quoted.toSet(), all.toSet())
    }

    @Test fun seedsAreStoredNormalizedAndNonEmpty() {
        for (id in WordCategories.allIds) {
            val words = WordCategories.words(id)
            assertTrue(id, words.isNotEmpty())
            for (word in words) assertEquals("$id: $word", word, WordMatcher.normalize(word))
        }
    }

    @Test fun sWordHasTheSpecBaseForms() {
        assertTrue(WordCategories.words("sWord").containsAll(listOf("shit", "shits", "shitty", "bullshit")))
        assertTrue(WordCategories.words("fWord").contains("fuck"))
    }

    @Test fun unknownCategoryIsEmpty() {
        assertEquals(emptyList<String>(), WordCategories.words("nope"))
        assertEquals("nope", WordCategories.displayTitle("nope"))
    }

    @Test fun profanityProfileIsTheDedupedFAndSUnion() {
        val expected = (WordCategories.words("fWord") + WordCategories.words("sWord")).distinct()
        assertEquals(expected, WordProfiles.profanity)
    }
}
