package com.barrandfarm.podwash.data.settings

import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toPath
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SettingsRepositoryTest {
    @get:Rule val temp = TemporaryFolder()
    private val scopes = mutableListOf<CoroutineScope>()

    private fun newScope() = CoroutineScope(Dispatchers.IO + SupervisorJob()).also { scopes += it }

    private fun file() = File(temp.root, "settings.preferences_pb")

    private fun repository() = DataStoreSettingsRepository.create(newScope(), ::file)

    @After
    fun tearDown() = scopes.forEach { it.cancel() }

    @Test
    fun `fresh install has the iOS defaults`() = runBlocking {
        val s = repository().current()
        assertEquals(AppSettings(), s)
        assertEquals(setOf("dWord", "fWord", "racialSlurs", "sWord"), s.enabledWordCategories)
        assertEquals(CleaningAction.Mute, s.cleaningAction)
        assertEquals(MuteOverlay.Off, s.muteOverlay)
        assertEquals(1.0f, s.defaultPlaybackSpeed)
        assertTrue(s.smartAutoplayEnabled)
        assertTrue(s.autoDownloadEnabled)
        assertTrue(s.autoDownloadRequiresWifi)
        assertFalse(s.canUseCloudProcessing)
    }

    @Test
    fun `updates persist across instances`() = runBlocking {
        val first = repository()
        first.update {
            it.copy(
                enabledWordCategories = setOf("fWord", "godsName"),
                cleaningAction = CleaningAction.Skip,
                muteOverlay = MuteOverlay.Quack,
                defaultPlaybackSpeed = 1.5f,
                smartAutoplayEnabled = false,
                autoDownloadEnabled = false,
                autoDownloadRequiresWifi = false,
                skipPreset = SkipPreset.Most,
                unrelatedContentEnabled = true
            )
        }
        scopes.forEach { it.cancel() }
        val reread = repository().current()
        assertEquals(setOf("fWord", "godsName"), reread.enabledWordCategories)
        assertEquals(CleaningAction.Skip, reread.cleaningAction)
        assertEquals(MuteOverlay.Quack, reread.muteOverlay)
        assertEquals(1.5f, reread.defaultPlaybackSpeed)
        assertFalse(reread.smartAutoplayEnabled)
        assertFalse(reread.autoDownloadEnabled)
        assertFalse(reread.autoDownloadRequiresWifi)
        assertEquals(SkipPreset.Most, reread.skipPreset)
        assertTrue(reread.unrelatedContentEnabled)
    }

    @Test
    fun `custom words are normalized, unique and ordered`() = runBlocking {
        val repo = repository()
        repo.addCustomWord("  Heck ")
        repo.addCustomWord("darn")
        repo.addCustomWord("HECK")
        repo.addCustomWord("   ")
        assertEquals(listOf("heck", "darn"), repo.current().customWords)
        repo.removeCustomWord(" Heck")
        assertEquals(listOf("darn"), repo.current().customWords)
    }

    @Test
    fun `speed snaps to a supported rate and unknown categories are dropped`() = runBlocking {
        val repo = repository()
        assertEquals(2.0f, repo.update { it.copy(defaultPlaybackSpeed = 1.9f) }.defaultPlaybackSpeed)
        assertEquals(
            setOf("sWord"),
            repo.update { it.copy(enabledWordCategories = setOf("sWord", "bogus")) }.enabledWordCategories
        )
    }

    @Test
    fun `cloud processing needs both the toggle and explicit consent`() = runBlocking {
        val repo = repository()
        assertFalse(repo.update { it.copy(cloudProcessingEnabled = true) }.canUseCloudProcessing)
        assertTrue(
            repo.update {
                it.copy(cloudConsentPrompted = true, cloudConsentGranted = true)
            }.canUseCloudProcessing
        )
    }

    @Test
    fun `stored values from an unknown future build fall back to defaults`() = runBlocking {
        val scope = newScope()
        val raw = DataStoreFactory.create(
            storage = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer) { file().absolutePath.toPath() },
            scope = scope
        )
        raw.edit {
            it[stringPreferencesKey("cleaningAction")] = "Bleep"
            it[stringPreferencesKey("customWords")] = "not json"
            it[floatPreferencesKey("defaultPlaybackSpeed")] = Float.NaN
        }
        scope.cancel()
        val s = repository().current()
        assertEquals(CleaningAction.Mute, s.cleaningAction)
        assertTrue(s.customWords.isEmpty())
        assertEquals(1.0f, s.defaultPlaybackSpeed)
    }

    @Test
    fun `corrupt file resets to defaults`() = runBlocking {
        file().writeBytes(byteArrayOf(1, 2, 3, 4, 5))
        assertEquals(AppSettings(), repository().current())
    }

    @Test
    fun `settings flow emits changes`() = runBlocking {
        val repo = repository()
        val emissions = async { repo.settings.take(2).toList() }
        repo.settings.first()
        repo.update { it.copy(muteOverlay = MuteOverlay.Beep) }
        assertEquals(listOf(MuteOverlay.Off, MuteOverlay.Beep), emissions.await().map { it.muteOverlay })
    }
}
