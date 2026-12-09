package com.barrandfarm.podwash.data.transfer

/**
 * The 6-letter words the server hands out (contracts/transfer/words.v1.txt, bundled as
 * `transfer_words.txt`). Lets the "Get from another device" field suggest words and
 * reject a typo without spending one of the five tries.
 */
class TransferWords(val words: List<String>) {
    private val set = words.toHashSet()

    fun normalize(input: String): String = input.trim().lowercase()

    fun isWord(input: String): Boolean = normalize(input) in set

    /** Up to [limit] words starting with [input], once at least 2 letters are typed. */
    fun suggestions(input: String, limit: Int = 4): List<String> {
        val prefix = normalize(input)
        if (prefix.length < 2) return emptyList()
        return words.asSequence().filter { it.startsWith(prefix) }.take(limit).toList()
    }

    companion object {
        const val RESOURCE = "/transfer_words.txt"

        val bundled: TransferWords by lazy {
            val text = checkNotNull(TransferWords::class.java.getResourceAsStream(RESOURCE)) {
                "$RESOURCE is missing"
            }.use { it.readBytes().decodeToString() }
            TransferWords(text.lines().map(String::trim).filter(String::isNotEmpty))
        }
    }
}
