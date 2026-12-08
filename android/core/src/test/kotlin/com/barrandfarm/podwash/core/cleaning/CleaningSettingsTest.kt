package com.barrandfarm.podwash.core.cleaning

import com.barrandfarm.podwash.core.adspans.ContentReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ports the pure parts of iOS `SettingsStoreTests` (ADR-010 AC1–AC4). */
class CleaningSettingsTest {
    @Test fun freshDefaultsAreThePrdProfile() {
        val settings = CleaningSettings()
        assertEquals(listOf("dWord", "fWord", "racialSlurs", "sWord"), settings.sortedEnabledCategoryIds)
        assertEquals(emptyList<String>(), settings.customWords)
        assertEquals(CensorAction.MUTE, settings.defaultAction)
        assertEquals(MuteOverlayMode.OFF, settings.muteOverlayMode)
        assertEquals(1.0f, settings.defaultPlaybackRate)
        assertFalse(settings.unrelatedContentEnabled)
        assertEquals(CensorAction.SKIP, settings.unrelatedContentAction)
        assertEquals(SkipPreset.OBVIOUS, settings.skipPreset)
    }

    @Test fun disablingSWordDropsExactlyItsFourSpecFormsWhenOnlyThoseAreSeeded() {
        val on = CleaningSettings()
        val off = on.withCategoryEnabled(WordCategories.S_WORD, false)
        assertTrue("shit" in on.activeNormalizedTargetSet())
        assertFalse("shit" in off.activeNormalizedTargetSet())
        val sOnly = WordMatcher.normalizedTargetSet(WordCategories.words(WordCategories.S_WORD)) -
            off.activeNormalizedTargetSet()
        assertEquals(on.activeNormalizedTargetSet().size - off.activeNormalizedTargetSet().size, sOnly.size)
        assertTrue(
            off.withCategoryEnabled(WordCategories.S_WORD, true).activeNormalizedTargetSet() ==
                on.activeNormalizedTargetSet()
        )
    }

    @Test fun disablingSlursRemovesOnlyThatCategory() {
        val on = CleaningSettings()
        val off = on.withCategoryEnabled(WordCategories.RACIAL_SLURS, false)
        val delta = on.activeNormalizedTargetSet() - off.activeNormalizedTargetSet()
        assertEquals(WordMatcher.normalizedTargetSet(WordCategories.words(WordCategories.RACIAL_SLURS)), delta)
    }

    @Test fun customWordsAreNormalizedDedupedAndSurviveCategoryChanges() {
        var settings = CleaningSettings().withCustomWordAdded("xyzzy!")
        assertEquals(listOf("xyzzy"), settings.customWords)
        assertSame(settings, settings.withCustomWordAdded("  XYZZY "))
        assertSame(settings, settings.withCustomWordAdded("$#!%"))
        settings = settings.withCustomWordAdded("plugh")
        assertEquals(listOf("xyzzy", "plugh"), settings.customWords)
        settings = settings.withCategoryEnabled(WordCategories.F_WORD, false)
        assertTrue("xyzzy" in settings.activeNormalizedTargetSet())
        settings = settings.withCustomWordRemoved("XYZZY!")
        assertEquals(listOf("plugh"), settings.customWords)
        assertFalse("xyzzy" in settings.activeNormalizedTargetSet())
        assertSame(settings, settings.withCustomWordRemoved("..."))
    }

    @Test fun customWordAlreadyInACategoryCollapsesInTheUnion() {
        val base = CleaningSettings()
        assertEquals(base.activeNormalizedTargetSet(), base.withCustomWordAdded("Damn!").activeNormalizedTargetSet())
    }

    @Test fun playbackRateSnapsToSupportedRates() {
        assertEquals(listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f), PlaybackRates.supported)
        assertEquals(2.0f, CleaningSettings().withPlaybackRate(2.0f).defaultPlaybackRate)
        assertEquals(1.25f, PlaybackRates.nearest(1.2f))
        assertEquals(0.75f, PlaybackRates.nearest(0.1f))
        assertEquals(3.0f, PlaybackRates.nearest(9f))
        assertEquals(2.0f, PlaybackRates.nearest(2.5f))
        assertEquals(1.0f, PlaybackRates.nearest(Float.NaN))
    }

    @Test fun sanitizedDropsUnknownValues() {
        val dirty = CleaningSettings(
            enabledCategoryIds = setOf("fWord", "retired"),
            customWords = listOf("Xyzzy!", "xyzzy", "$$"),
            defaultPlaybackRate = 1.1f
        )
        val clean = dirty.sanitized()
        assertEquals(setOf("fWord"), clean.enabledCategoryIds)
        assertEquals(listOf("xyzzy"), clean.customWords)
        assertEquals(1.0f, clean.defaultPlaybackRate)
    }

    @Test fun overlayModesUseTheIosRawValues() {
        assertEquals(listOf("off", "beep", "quack"), MuteOverlayMode.entries.map { it.rawValue })
        assertNull(MuteOverlayMode.OFF.assetId)
        assertEquals("beep", MuteOverlayMode.BEEP.assetId)
        assertEquals("quack", MuteOverlayMode.QUACK.assetId)
        assertEquals(MuteOverlayMode.QUACK, MuteOverlayMode.fromRaw("quack"))
        assertEquals(MuteOverlayMode.OFF, MuteOverlayMode.fromRaw("honk"))
        assertEquals(MuteOverlayMode.OFF, MuteOverlayMode.fromRaw(null))
    }

    @Test fun actionsAndPresetsUseTheIosRawValues() {
        assertEquals(CensorAction.SKIP, CensorAction.fromRaw("skip"))
        assertNull(CensorAction.fromRaw("Skip"))
        assertEquals(IntervalSource.UNRELATED_CONTENT, IntervalSource.fromRaw("unrelatedContent"))
        assertEquals(SkipPreset.MORE, SkipPreset.fromRaw("more"))
        assertEquals(SkipPreset.OBVIOUS, SkipPreset.fromRaw("unknown"))
    }

    @Test fun skipPresetsWidenInOrder() {
        assertEquals(setOf(ContentReason.PAID_AD, ContentReason.UNDERWRITING), SkipPreset.OBVIOUS.enabledReasons)
        assertTrue(SkipPreset.MORE.enabledReasons.containsAll(SkipPreset.OBVIOUS.enabledReasons))
        assertEquals(ContentReason.entries.toSet(), SkipPreset.MOST.enabledReasons)
        assertTrue(SkipPreset.OBVIOUS.removes(listOf(ContentReason.SIGNOFF, ContentReason.PAID_AD)))
        assertFalse(SkipPreset.MORE.removes(listOf(ContentReason.SIGNOFF)))
        assertTrue(SkipPreset.MOST.removes(listOf(ContentReason.SIGNOFF)))
    }
}
