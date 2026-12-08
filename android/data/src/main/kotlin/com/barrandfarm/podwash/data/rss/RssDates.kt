package com.barrandfarm.podwash.data.rss

import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoField
import java.util.Locale

/** RFC 822 dates as publishers actually write them, plus ISO 8601 (`dc:date`). */
object RssDates {
    private val zoneOffsets = mapOf(
        "UT" to "+0000", "UTC" to "+0000", "GMT" to "+0000", "Z" to "+0000",
        "EST" to "-0500", "EDT" to "-0400", "CST" to "-0600", "CDT" to "-0500",
        "MST" to "-0700", "MDT" to "-0600", "PST" to "-0800", "PDT" to "-0700",
        "BST" to "+0100", "CET" to "+0100", "CEST" to "+0200", "AEST" to "+1000",
    )

    // [EEE, ]d MMM yyyy HH:mm[:ss] Z
    private val rfc822: DateTimeFormatter = DateTimeFormatterBuilder()
        .parseCaseInsensitive()
        .optionalStart().appendPattern("EEE, ").optionalEnd()
        .appendPattern("d MMM ")
        .appendValueReduced(ChronoField.YEAR, 2, 4, 1970)
        .appendPattern(" HH:mm")
        .optionalStart().appendPattern(":ss").optionalEnd()
        .appendPattern(" xx")
        .toFormatter(Locale.US)

    fun parse(raw: String?): Long? {
        val text = raw?.trim()?.replace(Regex("\\s+"), " ")?.takeIf { it.isNotEmpty() } ?: return null
        parseRfc822(text)?.let { return it }
        return try {
            OffsetDateTime.parse(text, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {
            try {
                ZonedDateTime.parse(text, DateTimeFormatter.ISO_DATE_TIME.withZone(ZoneOffset.UTC))
                    .toInstant().toEpochMilli()
            } catch (_: DateTimeParseException) {
                null
            }
        }
    }

    private fun parseRfc822(text: String): Long? {
        val parts = text.split(' ')
        val zone = parts.last()
        val normalizedZone = zoneOffsets[zone.uppercase(Locale.US)]
            ?: zone.takeIf { it.matches(Regex("[+-]\\d{4}")) }
            ?: zone.takeIf { it.matches(Regex("[+-]\\d{2}:\\d{2}")) }?.replace(":", "")
            ?: return null
        // Some feeds use a weekday that disagrees with the date; ignore it.
        val body = parts.dropLast(1).joinToString(" ").substringAfter(", ")
        return try {
            ZonedDateTime.parse("$body $normalizedZone", rfc822).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {
            null
        }
    }
}
