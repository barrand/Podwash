package com.barrandfarm.podwash.core.adspans

import com.barrandfarm.podwash.core.TimedWord
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The upload builder against `contracts/phase0/ad-spans.v2.json`. */
class AdSpanPayloadTest {
    private val fixture: JsonObject = Json.parseToJsonElement(
        File(requireNotNull(System.getProperty("podwash.contracts")), "phase0/ad-spans.v2.json").readText()
    ).jsonObject
    private val submit = fixture.getValue("submit").jsonObject

    /** Spreads each fixture sentence's words evenly over its time range, as ASR would. */
    private val fixtureWords: List<TimedWord> = submit.getValue("sentences").jsonArray.flatMap { element ->
        val row = element.jsonObject
        val start = row.getValue("start").jsonPrimitive.double
        val end = row.getValue("end").jsonPrimitive.double
        val tokens = row.getValue("text").jsonPrimitive.content.split(" ")
        val step = (end - start) / tokens.size
        tokens.mapIndexed { index, token ->
            TimedWord(token, start + index * step, if (index == tokens.lastIndex) end else start + (index + 1) * step)
        }
    }

    @Test fun transcriptWordsBuildTheCanonicalRequestExactly() {
        val episode = submit.getValue("episode").jsonObject
        val request = AdSpanPayload.request(
            requestId = submit.getValue("request_id").jsonPrimitive.content,
            episodeId = submit.getValue("episode_id").jsonPrimitive.content,
            transcript = fixtureWords,
            metadata = EpisodeMetadata(
                showTitle = episode.getValue("show").jsonPrimitive.content,
                episodeTitle = episode.getValue("title").jsonPrimitive.content
            )
        )!!
        val encoded = AdSpanJson.encodeToJsonElement(AdSpanRequest.serializer(), request)
        assertEquals(normalize(submit), normalize(encoded))
    }

    @Test fun onlyTimedTranscriptTextAndBoundedMetadataAreSent() {
        val request = AdSpanPayload.request(
            "request-id-0123456789",
            "episode",
            fixtureWords,
            EpisodeMetadata("Show", "Show about things", "Title", "Episode notes")
        )!!
        val encoded = AdSpanJson.encodeToJsonElement(AdSpanRequest.serializer(), request).jsonObject
        assertEquals(setOf("request_id", "episode_id", "episode", "sentences"), encoded.keys)
        assertEquals(
            setOf("show", "show_description", "title", "description"),
            encoded.getValue("episode").jsonObject.keys
        )
        encoded.getValue("sentences").jsonArray.forEach {
            assertEquals(setOf("id", "start", "end", "text"), it.jsonObject.keys)
        }
        // Nothing binary or audio-shaped can appear: every value is a short string or a number.
        val text = encoded.toString()
        assertTrue(text.length < 2_000)
        listOf("audio", "pcm", "wav", "mp3", "base64", "file").forEach { word ->
            assertTrue("unexpected '$word' in $text", !encoded.keys.any { it.contains(word) })
        }
    }

    @Test fun emptyOrUntimedTranscriptsSendNothing() {
        assertNull(AdSpanPayload.request("request-id-0123456789", "e", emptyList()))
        val untimed = listOf(
            TimedWord("nan", Double.NaN, 1.0),
            TimedWord("inf", 0.0, Double.POSITIVE_INFINITY),
            TimedWord("backwards", 2.0, 1.0),
            TimedWord("empty", 3.0, 3.0),
            TimedWord("negative", -1.0, 0.5)
        )
        assertNull(AdSpanPayload.request("request-id-0123456789", "e", untimed))
    }

    @Test fun sentencesBreakAtPunctuationLengthGapsAndDuration() {
        val punctuated = AdSpanPayload.sentences(
            listOf(w("Hi?", 0.0), w("Yes!", 1.0), w("Ok", 2.0), w("then.", 3.0), w("tail", 4.0))
        )
        assertEquals(listOf("Hi?", "Yes!", "Ok then.", "tail"), punctuated.map { it.text })
        assertEquals((0..3).toList(), punctuated.map { it.id })
        assertEquals(2.0, punctuated[2].start, 0.0)
        assertEquals(3.5, punctuated[2].end, 0.0)

        val eightyOne = AdSpanPayload.sentences((0 until 81).map { w("w$it", it * 0.1, 0.05) })
        assertEquals(listOf(80, 1), eightyOne.map { it.text.split(" ").size })

        val gap = AdSpanPayload.sentences(listOf(w("before", 0.0), w("after", 19.0)))
        assertEquals(listOf("before", "after"), gap.map { it.text })

        val long = AdSpanPayload.sentences((0 until 20).map { w("w$it", it * 1.0, 1.0) })
        assertEquals(18, long.first().text.split(" ").size)
    }

    @Test fun metadataIsStrippedAndClippedToBackendLimits() {
        val request = AdSpanPayload.request(
            "request-id-0123456789",
            "x".repeat(600),
            fixtureWords,
            EpisodeMetadata(
                showTitle = "S".repeat(700),
                showDescription = "<p>Hello   <b>world</b></p>" + "d".repeat(2_000),
                episodeTitle = "T",
                episodeDescription = "<br/>Notes"
            )
        )!!
        assertTrue(request.episodeId.startsWith("sha256:"))
        assertTrue(request.episodeId.length <= AdSpanPayload.MAX_EPISODE_ID_CHARS)
        assertTrue(request.episode.show.length <= AdSpanPayload.MAX_TITLE_CHARS)
        assertTrue(request.episode.showDescription.startsWith("Hello world d"))
        assertTrue(request.episode.showDescription.length <= AdSpanPayload.MAX_DESCRIPTION_CHARS)
        assertTrue(request.episode.showDescription.endsWith("…"))
        assertEquals("Notes", request.episode.description)
    }

    @Test fun requestIdIsStableAndValid() {
        val a = AdSpanPayload.requestId("feed|ep", "sha256:abc")
        assertEquals(a, AdSpanPayload.requestId("feed|ep", "sha256:abc"))
        assertNotEquals(a, AdSpanPayload.requestId("feed|ep", "sha256:abd"))
        assertNotEquals(a, AdSpanPayload.requestId("feed|other", "sha256:abc"))
        assertTrue(a.length in 16..160)
    }

    @Test fun fingerprintFollowsTheUploadedContent() {
        val base = AdSpanPayload.transcriptFingerprint(fixtureWords)
        assertEquals(base, AdSpanPayload.transcriptFingerprint(fixtureWords.toList()))
        val edited = fixtureWords.toMutableList().also { it[0] = it[0].copy(word = "That") }
        assertNotEquals(base, AdSpanPayload.transcriptFingerprint(edited))
        val shifted = fixtureWords.map { it.copy(start = it.start + 0.01, end = it.end + 0.01) }
        assertNotEquals(base, AdSpanPayload.transcriptFingerprint(shifted))
        assertTrue(base.startsWith("sha256:"))
    }

    private fun w(word: String, start: Double, length: Double = 0.5) = TimedWord(word, start, start + length)

    private fun normalize(element: JsonElement): Any? = when (element) {
        is JsonObject -> element.mapValues { normalize(it.value) }
        is JsonArray -> element.map(::normalize)
        is JsonPrimitive -> if (element.isString) {
            element.content
        } else {
            element.content.toDoubleOrNull()
                ?: element.content
        }
    }
}
