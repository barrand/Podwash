package com.barrandfarm.podwash.data.transfer

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferWordsTest {
    private val contract = File(requireNotNull(System.getProperty("podwash.contracts")), "transfer/words.v1.txt")

    @Test
    fun `bundled words match the contract`() {
        assertEquals(contract.readLines().filter(String::isNotBlank), TransferWords.bundled.words)
    }

    @Test
    fun `every word is six lowercase letters and unique`() {
        val words = TransferWords.bundled.words
        assertTrue(words.size >= 900)
        assertEquals(words.size, words.toSet().size)
        words.forEach { assertTrue(it, it.matches(Regex("[a-z]{6}"))) }
    }

    @Test
    fun `typing is forgiving about case and spaces`() {
        val words = TransferWords(listOf("castle", "casual", "coffee"))
        assertTrue(words.isWord(" Castle "))
        assertFalse(words.isWord("castl"))
        assertEquals(emptyList<String>(), words.suggestions("c"))
        assertEquals(listOf("castle", "casual"), words.suggestions("CAS"))
        assertEquals(listOf("castle"), words.suggestions("cast"))
    }
}
