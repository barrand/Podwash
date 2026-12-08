package com.barrandfarm.podwash.data.rss

import com.barrandfarm.podwash.data.Fixtures
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RssParserTest {
    private val parser = RssParser()

    private fun parse(xml: String) = parser.parse(xml.toByteArray())

    private fun feed(items: String, channelExtra: String = "") = """
        <?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"
             xmlns:content="http://purl.org/rss/1.0/modules/content/"
             xmlns:dc="http://purl.org/dc/elements/1.1/">
          <channel>
            <title>Show</title>
            $channelExtra
            $items
          </channel>
        </rss>
    """.trimIndent()

    @Test
    fun `sample feed matches the iOS golden parse`() {
        val parsed = parser.parse(Fixtures.bytes("feeds/sample_feed.xml"))
        val golden = Json.parseToJsonElement(Fixtures.text("feeds/sample_feed_expected.json")).jsonObject

        assertEquals(golden.string("title"), parsed.title)
        assertEquals(golden.string("artworkURL"), parsed.artworkUrl)
        assertEquals(golden.string("description"), parsed.description)
        val expected = golden["episodes"]!!.jsonArray.map { it.jsonObject }
        assertEquals(expected.size, parsed.episodes.size)
        expected.zip(parsed.episodes).forEachIndexed { index, (want, got) ->
            assertEquals(want.string("title"), got.title)
            assertEquals(Instant.parse(want.string("pubDate")).toEpochMilli(), got.pubDateEpochMs)
            assertEquals(want.string("artworkURL"), got.artworkUrl)
            assertEquals(want.string("showNotes"), got.showNotes)
            assertEquals("fixture-ep-00${index + 1}", got.id)
        }
        assertEquals("https://fixture.podwash.tests/audio/alpha.m4a", parsed.episodes[0].audioUrl)
        assertEquals(12345L, parsed.episodes[0].enclosureLengthBytes)
        assertEquals("audio/mp4", parsed.episodes[0].enclosureType)
        assertEquals("PodWash QA", parsed.author)
    }

    @Test
    fun `second iTunes fixture feed parses`() {
        val parsed = parser.parse(Fixtures.bytes("itunes/second_feed.xml"))
        assertEquals("Fixture Popular Beta Feed", parsed.title)
        assertEquals(listOf("fixture-ep-beta-001"), parsed.episodes.map { it.id })
        assertNull(parsed.artworkUrl)
    }

    @Test
    fun `valid feed without items is empty, not an error`() {
        val parsed = parse(feed(items = ""))
        assertEquals("Show", parsed.title)
        assertTrue(parsed.episodes.isEmpty())
    }

    @Test
    fun `truncated xml is malformed`() {
        val xml = feed(items = "<item><title>One</title>").substringBefore("</channel>")
        assertThrows(FeedParseException::class.java) { parse(xml) }
    }

    @Test
    fun `non xml body is malformed`() {
        assertThrows(FeedParseException::class.java) { parse("<html><body>Captive portal") }
        assertThrows(FeedParseException::class.java) { parse("") }
    }

    @Test
    fun `channel without title is malformed`() {
        val xml = """<rss version="2.0"><channel><description>x</description></channel></rss>"""
        assertThrows(FeedParseException::class.java) { parse(xml) }
    }

    @Test
    fun `episode identity falls back from guid to link to title and date`() {
        val parsed = parse(
            feed(
                """
                <item><title>A</title><guid> guid-a </guid><link>https://x/a</link>
                  <pubDate>Wed, 15 Jan 2026 08:00:00 +0000</pubDate></item>
                <item><title>B</title><link>https://x/b</link>
                  <pubDate>Wed, 15 Jan 2026 08:00:00 +0000</pubDate></item>
                <item><title>C</title><pubDate>Wed, 15 Jan 2026 08:00:00 +0000</pubDate></item>
                """
            )
        )
        val epochSeconds = Instant.parse("2026-01-15T08:00:00Z").epochSecond
        assertEquals(listOf("guid-a", "https://x/b", "C|$epochSeconds"), parsed.episodes.map { it.id })
        assertEquals("guid-a", parsed.episodes[0].guid)
        assertNull(parsed.episodes[1].guid)
    }

    @Test
    fun `parsing the same bytes twice yields the same ids`() {
        val bytes = Fixtures.bytes("feeds/sample_feed.xml")
        assertEquals(parser.parse(bytes).episodes.map { it.id }, parser.parse(bytes).episodes.map { it.id })
    }

    @Test
    fun `common publisher date variants parse`() {
        val cases = mapOf(
            "Wed, 15 Jan 2026 08:00:00 GMT" to "2026-01-15T08:00:00Z",
            "15 Jan 2026 08:00:00 +0000" to "2026-01-15T08:00:00Z",
            "Wed, 5 Jan 2026 08:00:00 -0500" to "2026-01-05T13:00:00Z",
            "Wed, 15 Jan 2026 08:00:00 PST" to "2026-01-15T16:00:00Z",
            "Wed, 15 Jan 2026 08:00 +0000" to "2026-01-15T08:00:00Z",
            "2026-01-15T08:00:00Z" to "2026-01-15T08:00:00Z",
            "2026-01-15T08:00:00.000+01:00" to "2026-01-15T07:00:00Z"
        )
        for ((raw, iso) in cases) {
            assertEquals(raw, Instant.parse(iso).toEpochMilli(), RssDates.parse(raw))
        }
        assertNull(RssDates.parse("someday"))
    }

    @Test
    fun `dc date is a fallback for pubDate and an undated item is kept`() {
        val parsed = parse(
            feed(
                """
                <item><title>Dated</title><guid>1</guid><dc:date>2026-01-15T08:00:00Z</dc:date></item>
                <item><title>Undated</title><guid>2</guid></item>
                """
            )
        )
        assertEquals(Instant.parse("2026-01-15T08:00:00Z").toEpochMilli(), parsed.episodes[0].pubDateEpochMs)
        assertNull(parsed.episodes[1].pubDateEpochMs)
    }

    @Test
    fun `items without a title are skipped`() {
        val parsed = parse(feed("<item><guid>1</guid></item><item><title>Kept</title><guid>2</guid></item>"))
        assertEquals(listOf("2"), parsed.episodes.map { it.id })
    }

    @Test
    fun `nested image title does not replace the channel title`() {
        val parsed = parse(
            feed(items = "", channelExtra = "<image><url>https://x/art.png</url><title>Logo</title></image>")
        )
        assertEquals("Show", parsed.title)
        assertEquals("https://x/art.png", parsed.artworkUrl)
    }

    @Test
    fun `itunes image wins over rss image and summary backs up description`() {
        val parsed = parse(
            feed(
                items = "",
                channelExtra = """
                    <image><url>https://x/rss.png</url></image>
                    <itunes:image href="https://x/itunes.png"/>
                    <itunes:summary>Summary text</itunes:summary>
                """
            )
        )
        assertEquals("https://x/itunes.png", parsed.artworkUrl)
        assertEquals("Summary text", parsed.description)
    }

    @Test
    fun `content encoded wins over description and html entities are tolerated`() {
        val parsed = parse(
            feed(
                """
                <item><title>Tom&nbsp;&amp;&nbsp;Jerry &mdash; Live</title><guid>1</guid>
                  <description>short</description>
                  <content:encoded><![CDATA[<p>long &amp; rich</p>]]></content:encoded>
                  <itunes:duration>1:02:03</itunes:duration></item>
                <item><title>Two</title><guid>2</guid><itunes:duration>754</itunes:duration></item>
                <item><title>Three</title><guid>3</guid><itunes:duration>12:34</itunes:duration></item>
                """
            )
        )
        assertEquals("Tom & Jerry — Live", parsed.episodes[0].title)
        assertEquals("<p>long &amp; rich</p>", parsed.episodes[0].showNotes)
        assertEquals(listOf(3723L, 754L, 754L), parsed.episodes.map { it.durationSeconds })
    }

    @Test
    fun `duplicate guids within one feed keep the first occurrence`() {
        val parsed =
            parse(feed("<item><title>A</title><guid>1</guid></item><item><title>B</title><guid>1</guid></item>"))
        assertEquals(listOf("A"), parsed.episodes.map { it.title })
    }

    private fun JsonObject.string(key: String): String? =
        this[key]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content
}
