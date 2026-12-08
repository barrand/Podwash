package com.barrandfarm.podwash.core.cleaning

import com.barrandfarm.podwash.core.TimedWord
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** A stored interval list. A partial (not completed) record must not be reused (Task 030). */
data class IntervalCacheRecord(
    val intervals: List<CensorInterval>,
    val analysisCompleted: Boolean,
)

/** A stored transcript and what it was computed from. */
data class TranscriptRecord(
    val revision: TranscriptRevision,
    val words: List<TimedWord>,
)

/**
 * JSON forms shared with iOS: `TimedWord` (`word`, `start`, `end`), `CensorInterval`
 * (`start`, `end`, `action`, `source`) and the interval cache record. Decoders return null
 * for anything malformed so a corrupt file reads as a cache miss.
 */
object CleaningJson {
    private val json = Json { prettyPrint = false }

    fun encodeIntervalRecord(record: IntervalCacheRecord): String = json.encodeToString(
        JsonElement.serializer(),
        buildJsonObject {
            put("intervals", intervalsToJson(record.intervals))
            put("analysisCompleted", record.analysisCompleted)
        },
    )

    /**
     * Decodes a record, or a bare pre-Task-030 interval array as a completed record.
     * A missing `source` decodes as profanity (pre-Slice-19 caches).
     */
    fun decodeIntervalRecord(text: String): IntervalCacheRecord? {
        val root = parse(text) ?: return null
        return when (root) {
            is JsonArray -> intervalsFromJson(root)?.let { IntervalCacheRecord(it, analysisCompleted = true) }
            is JsonObject -> {
                val intervals = (root["intervals"] as? JsonArray)?.let(::intervalsFromJson) ?: return null
                val completed = (root["analysisCompleted"] as? JsonPrimitive)?.booleanOrNull ?: return null
                IntervalCacheRecord(intervals, completed)
            }
            else -> null
        }
    }

    fun encodeTranscriptRecord(record: TranscriptRecord): String = json.encodeToString(
        JsonElement.serializer(),
        buildJsonObject {
            put("format", record.revision.format)
            put("asrModel", record.revision.asrModelId)
            put("audioRevision", record.revision.audioRevision)
            put("words", wordsToJson(record.words))
        },
    )

    /** A bare iOS-style word array has no revision and is rejected. */
    fun decodeTranscriptRecord(text: String): TranscriptRecord? {
        val root = parse(text) as? JsonObject ?: return null
        val format = (root["format"] as? JsonPrimitive)?.intOrNull ?: return null
        val model = (root["asrModel"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        val audio = (root["audioRevision"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        val words = (root["words"] as? JsonArray)?.let(::wordsFromJson) ?: return null
        return TranscriptRecord(TranscriptRevision(audio, model, format), words)
    }

    fun encodeWords(words: List<TimedWord>): String = json.encodeToString(JsonElement.serializer(), wordsToJson(words))

    fun decodeWords(text: String): List<TimedWord>? = (parse(text) as? JsonArray)?.let(::wordsFromJson)

    fun encodeIntervals(intervals: List<CensorInterval>): String =
        json.encodeToString(JsonElement.serializer(), intervalsToJson(intervals))

    fun decodeIntervals(text: String): List<CensorInterval>? = (parse(text) as? JsonArray)?.let(::intervalsFromJson)

    private fun parse(text: String): JsonElement? = try {
        json.parseToJsonElement(text)
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun wordsToJson(words: List<TimedWord>) = buildJsonArray {
        for (word in words) {
            add(
                buildJsonObject {
                    put("word", word.word)
                    put("start", word.start)
                    put("end", word.end)
                },
            )
        }
    }

    private fun wordsFromJson(array: JsonArray): List<TimedWord>? = array.map { element ->
        val item = element as? JsonObject ?: return null
        val word = (item["word"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        TimedWord(word, item.number("start") ?: return null, item.number("end") ?: return null)
    }

    private fun intervalsToJson(intervals: List<CensorInterval>) = buildJsonArray {
        for (interval in intervals) {
            add(
                buildJsonObject {
                    put("start", interval.start)
                    put("end", interval.end)
                    put("action", interval.action.rawValue)
                    put("source", interval.source.rawValue)
                },
            )
        }
    }

    private fun intervalsFromJson(array: JsonArray): List<CensorInterval>? = array.map { element ->
        val item = element as? JsonObject ?: return null
        val action = item.string("action")?.let(CensorAction::fromRaw) ?: return null
        val source = when (val raw = item["source"]) {
            null, is JsonNull -> IntervalSource.PROFANITY
            else -> (raw as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(IntervalSource::fromRaw) ?: return null
        }
        CensorInterval(item.number("start") ?: return null, item.number("end") ?: return null, action, source)
    }

    private fun JsonObject.number(key: String): Double? =
        (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
}
