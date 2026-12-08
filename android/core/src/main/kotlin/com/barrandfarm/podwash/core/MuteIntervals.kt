package com.barrandfarm.podwash.core

import java.util.Locale

data class TimedWord(val word: String, val start: Double, val end: Double)

data class MuteInterval(val start: Double, val end: Double)

object MuteIntervals {
    fun build(words: List<TimedWord>, configuredWords: Set<String>): List<MuteInterval> {
        val matches = configuredWords.map(::normalize).filter(String::isNotEmpty).toSet()
        val padded = words.asSequence()
            .filter { it.start.isFinite() && it.end.isFinite() && normalize(it.word) in matches }
            .map { pad(it.start, it.end) }
            .sortedBy { it.start }

        val merged = mutableListOf<MuteInterval>()
        for (interval in padded) {
            val previous = merged.lastOrNull()
            if (previous != null && interval.start <= previous.end) {
                merged[merged.lastIndex] = previous.copy(end = maxOf(previous.end, interval.end))
            } else {
                merged.add(interval)
            }
        }
        return merged
    }

    private fun pad(start: Double, end: Double): MuteInterval {
        val paddedStart = maxOf(0.0, start - 0.080)
        val paddedEnd = end + 0.120
        if (paddedEnd - paddedStart >= 0.180) return MuteInterval(paddedStart, paddedEnd)
        val midpoint = (paddedStart + paddedEnd) / 2
        return MuteInterval(maxOf(0.0, midpoint - 0.090), midpoint + 0.090)
    }

    private fun normalize(word: String): String = word.lowercase(Locale.ROOT).trim {
        it !in 'a'..'z' && it !in '0'..'9'
    }
}
