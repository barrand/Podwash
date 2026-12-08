package com.barrandfarm.podwash.data.rss

import android.util.Xml
import java.io.ByteArrayInputStream
import java.io.IOException
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException

/**
 * RSS 2.0 + iTunes parser on the platform pull parser (ADR-004 port).
 *
 * Namespace processing is off, as on iOS: tags are matched by their written
 * prefix (`itunes:image`, `content:encoded`), which tolerates feeds that use a
 * prefix without declaring it. Fields are read only when they are direct
 * children of `channel` or `item`, so `<image><title>` cannot replace the show
 * title.
 */
class RssParser(private val newParser: () -> XmlPullParser = { Xml.newPullParser() }) {
    fun parse(bytes: ByteArray): ParsedFeed {
        if (bytes.isEmpty()) throw FeedParseException("Empty feed body")
        val parser = newParser()
        try {
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            try {
                // Entity definitions below need DOCTYPE processing off.
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            } catch (_: XmlPullParserException) {
                // Not supported; defineHtmlEntities then gives up quietly.
            }
            parser.setInput(ByteArrayInputStream(bytes), null)
            defineHtmlEntities(parser)
            return read(parser)
        } catch (e: XmlPullParserException) {
            throw FeedParseException("Malformed feed XML: ${e.message}", e)
        } catch (e: IOException) {
            throw FeedParseException("Unreadable feed: ${e.message}", e)
        }
    }

    private class ItemBuilder {
        var title: String? = null
        var guid: String? = null
        var link: String? = null
        var pubDate: String? = null
        var dcDate: String? = null
        var artworkUrl: String? = null
        var description: String? = null
        var contentEncoded: String? = null
        var audioUrl: String? = null
        var enclosureLength: Long? = null
        var enclosureType: String? = null
        var duration: String? = null
    }

    private fun read(parser: XmlPullParser): ParsedFeed {
        val path = ArrayList<String>()
        val text = StringBuilder()
        var sawRss = false
        var channelTitle: String? = null
        var channelLink: String? = null
        var channelDescription: String? = null
        var channelSummary: String? = null
        var channelAuthor: String? = null
        var channelItunesImage: String? = null
        var channelRssImage: String? = null
        val items = ArrayList<ItemBuilder>()
        var item: ItemBuilder? = null

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val name = parser.name
                    val parent = path.lastOrNull()
                    path.add(name)
                    text.setLength(0)
                    if (path.size == 1) sawRss = true
                    when {
                        name == "item" && parent == "channel" -> item = ItemBuilder()
                        isImageTag(name) && parser.getAttributeValue(null, "href") != null -> {
                            val href = parser.getAttributeValue(null, "href").trim()
                            if (parent == "item") {
                                item?.artworkUrl = href
                            } else if (parent == "channel") {
                                channelItunesImage = href
                            }
                        }
                        name == "enclosure" && parent == "item" -> item?.apply {
                            audioUrl = parser.getAttributeValue(null, "url")?.trim()?.ifEmpty { null }
                            enclosureLength = parser.getAttributeValue(null, "length")?.trim()?.toLongOrNull()
                                ?.takeIf { it > 0 }
                            enclosureType = parser.getAttributeValue(null, "type")?.trim()?.ifEmpty { null }
                        }
                    }
                }
                XmlPullParser.TEXT -> text.append(parser.text)
                XmlPullParser.END_TAG -> {
                    val name = path.removeAt(path.lastIndex)
                    val parent = path.lastOrNull()
                    val value = text.toString().trim().ifEmpty { null }
                    when (parent) {
                        "channel" -> when (name) {
                            "title" -> channelTitle = value
                            "link" -> channelLink = value
                            "description" -> channelDescription = value
                            "itunes:summary" -> channelSummary = value
                            "itunes:author" -> channelAuthor = value
                            "item" -> item?.let { items.add(it) }.also { item = null }
                        }
                        "image" -> if (name == "url" && path.getOrNull(path.size - 2) == "channel") {
                            channelRssImage = value
                        }
                        "item" -> item?.apply {
                            when (name) {
                                "title" -> title = value
                                "guid" -> guid = value
                                "link" -> link = value
                                "pubDate" -> pubDate = value
                                "dc:date" -> dcDate = value
                                "description" -> description = value
                                "content:encoded" -> contentEncoded = value
                                "itunes:duration" -> duration = value
                            }
                        }
                    }
                    text.setLength(0)
                }
            }
            event = parser.next()
        }

        if (!sawRss) throw FeedParseException("No root element")
        if (path.isNotEmpty()) throw FeedParseException("Truncated feed: <${path.last()}> is not closed")
        val title = channelTitle ?: throw FeedParseException("Channel has no title")
        val seen = HashSet<String>()
        val episodes = items.mapNotNull { build(it) }.filter { seen.add(it.id) }
        return ParsedFeed(
            title = title,
            artworkUrl = channelItunesImage ?: channelRssImage,
            description = channelDescription ?: channelSummary,
            author = channelAuthor,
            link = channelLink,
            episodes = episodes
        )
    }

    private fun build(item: ItemBuilder): ParsedEpisode? {
        val title = item.title ?: return null
        val date = RssDates.parse(item.pubDate) ?: RssDates.parse(item.dcDate)
        val id = item.guid ?: item.link ?: "$title|${date?.div(1000) ?: ""}"
        return ParsedEpisode(
            id = id,
            guid = item.guid,
            title = title,
            pubDateEpochMs = date,
            artworkUrl = item.artworkUrl,
            showNotes = item.contentEncoded ?: item.description,
            audioUrl = item.audioUrl,
            enclosureLengthBytes = item.enclosureLength,
            enclosureType = item.enclosureType,
            durationSeconds = parseDuration(item.duration),
            link = item.link
        )
    }

    private fun isImageTag(name: String) = name == "image" || name.endsWith(":image")

    companion object {
        /** `HH:MM:SS`, `MM:SS`, or whole seconds (fractional seconds dropped). */
        fun parseDuration(raw: String?): Long? {
            val parts = raw?.trim()?.split(':')?.takeIf { it.size in 1..3 } ?: return null
            var total = 0L
            for (part in parts) {
                val value = part.trim().substringBefore('.').toLongOrNull() ?: return null
                if (value < 0) return null
                total = total * 60 + value
            }
            return total
        }

        private val htmlEntities = mapOf(
            "nbsp" to " ", "ndash" to "–", "mdash" to "—", "hellip" to "…",
            "lsquo" to "‘", "rsquo" to "’", "ldquo" to "“", "rdquo" to "”",
            "copy" to "©", "reg" to "®", "trade" to "™", "eacute" to "é",
            "bull" to "•", "middot" to "·", "laquo" to "«", "raquo" to "»"
        )

        /** HTML entities often leak into un-CDATA'd titles; a strict parser rejects them. */
        private fun defineHtmlEntities(parser: XmlPullParser) {
            for ((name, value) in htmlEntities) {
                try {
                    parser.defineEntityReplacementText(name, value)
                } catch (_: XmlPullParserException) {
                    return
                } catch (_: UnsupportedOperationException) {
                    return
                } catch (_: IllegalStateException) {
                    return
                }
            }
        }
    }
}
