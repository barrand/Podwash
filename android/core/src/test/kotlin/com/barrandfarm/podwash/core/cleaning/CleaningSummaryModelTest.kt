package com.barrandfarm.podwash.core.cleaning

import com.barrandfarm.podwash.core.cleaning.SharedFixtures.contract
import com.barrandfarm.podwash.core.cleaning.SharedFixtures.intervals
import com.barrandfarm.podwash.core.cleaning.SharedFixtures.objects
import com.barrandfarm.podwash.core.cleaning.SharedFixtures.rule
import java.util.Locale
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Test

class CleaningSummaryModelTest {
    private val fixture = contract("cleaning/cleaning-summary.v1.json")
    private val tolerance = 0.001

    @Test fun pinnedIosFixture() {
        val rule = rule(fixture, "summary.pinned-ios-fixture")
        val path = rule.getJSONObject("given").getString("intervalsFile")
        val summary = CleaningSummaryModel.summary(intervals(JSONArray(SharedFixtures.repoFile(path))))
        val expect = rule.getJSONObject("expect")
        assertEquals(expect.getInt("profanitySectionCount"), summary.profanitySectionCount)
        assertEquals(expect.getInt("adSectionCount"), summary.adSectionCount)
        assertEquals(expect.getDouble("adDurationSeconds"), summary.adDurationSeconds, tolerance)
        assertEquals(expect.getString("formattedAdMinutes"), summary.formattedAdMinutes)
        assertEquals(expect.getString("accessibilityValue"), CleaningSummaryModel.accessibilityValue(summary))
        assertEquals(expect.getString("visibleLabel"), CleaningSummaryModel.visibleLabel(summary))
    }

    @Test fun sourceFilters() {
        for (case in objects(rule(fixture, "summary.source-filters").getJSONObject("given").getJSONArray("cases"))) {
            val summary = CleaningSummaryModel.summary(intervals(case.getJSONArray("intervals")))
            val label = case.toString()
            assertEquals(label, case.getInt("profanitySectionCount"), summary.profanitySectionCount)
            assertEquals(label, case.getInt("adSectionCount"), summary.adSectionCount)
            assertEquals(label, case.getDouble("adDurationSeconds"), summary.adDurationSeconds, tolerance)
            assertEquals(label, case.getString("accessibilityValue"), CleaningSummaryModel.accessibilityValue(summary))
            assertEquals(label, case.getString("visibleLabel"), CleaningSummaryModel.visibleLabel(summary))
        }
    }

    @Test fun minutesRoundHalfUpInEveryLocale() {
        val cases = objects(rule(fixture, "summary.minutes-round-half-up").getJSONObject("given").getJSONArray("cases"))
        val saved = Locale.getDefault()
        try {
            for (locale in listOf(Locale.US, Locale.GERMANY, Locale.forLanguageTag("ar-EG"))) {
                Locale.setDefault(locale)
                for (case in cases) {
                    assertEquals(
                        "$locale ${case.getDouble("seconds")}",
                        case.getString("text"),
                        CleaningSummaryModel.formattedAdMinutes(case.getDouble("seconds")),
                    )
                }
            }
        } finally {
            Locale.setDefault(saved)
        }
    }
}
