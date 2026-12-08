package com.barrandfarm.podwash.data.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import okio.FileSystem
import okio.Path.Companion.toPath

interface SettingsRepository {
    val settings: Flow<AppSettings>
    suspend fun current(): AppSettings
    /** Atomic read-modify-write; values are normalized before they are stored. */
    suspend fun update(transform: (AppSettings) -> AppSettings): AppSettings
    suspend fun addCustomWord(word: String): AppSettings
    suspend fun removeCustomWord(word: String): AppSettings
}

/** Preferences DataStore. Unknown or corrupt values fall back to defaults instead of failing. */
class DataStoreSettingsRepository(private val store: DataStore<Preferences>) : SettingsRepository {

    override val settings: Flow<AppSettings> = store.data
        .catch { if (it is IOException) emit(emptyPreferences()) else throw it }
        .map(::read)
        .distinctUntilChanged()

    override suspend fun current(): AppSettings = settings.first()

    override suspend fun update(transform: (AppSettings) -> AppSettings): AppSettings {
        var result = AppSettings()
        store.edit { prefs ->
            result = normalize(transform(read(prefs)))
            write(prefs, result)
        }
        return result
    }

    override suspend fun addCustomWord(word: String) =
        update { it.copy(customWords = it.customWords + word) }

    override suspend fun removeCustomWord(word: String): AppSettings {
        val target = normalizeWord(word)
        return update { s -> s.copy(customWords = s.customWords.filterNot { it == target }) }
    }

    private fun read(p: Preferences): AppSettings {
        val d = AppSettings()
        return normalize(
            AppSettings(
                enabledWordCategories = p[Keys.categories] ?: d.enabledWordCategories,
                customWords = p[Keys.customWords]?.let(::decodeWords) ?: d.customWords,
                cleaningAction = enumOr(p[Keys.cleaningAction], d.cleaningAction),
                unrelatedContentEnabled = p[Keys.unrelatedEnabled] ?: d.unrelatedContentEnabled,
                unrelatedContentAction = enumOr(p[Keys.unrelatedAction], d.unrelatedContentAction),
                skipPreset = enumOr(p[Keys.skipPreset], d.skipPreset),
                muteOverlay = enumOr(p[Keys.muteOverlay], d.muteOverlay),
                defaultPlaybackSpeed = p[Keys.speed] ?: d.defaultPlaybackSpeed,
                smartAutoplayEnabled = p[Keys.smartAutoplay] ?: d.smartAutoplayEnabled,
                autoDownloadEnabled = p[Keys.autoDownload] ?: d.autoDownloadEnabled,
                autoDownloadRequiresWifi = p[Keys.autoDownloadWifi] ?: d.autoDownloadRequiresWifi,
                cloudProcessingEnabled = p[Keys.cloudEnabled] ?: d.cloudProcessingEnabled,
                cloudConsentPrompted = p[Keys.cloudPrompted] ?: d.cloudConsentPrompted,
                cloudConsentGranted = p[Keys.cloudGranted] ?: d.cloudConsentGranted,
                automaticPreparationNoticeDismissed = p[Keys.noticeDismissed] ?: d.automaticPreparationNoticeDismissed,
            ),
        )
    }

    private fun write(p: MutablePreferences, s: AppSettings) {
        p[Keys.categories] = s.enabledWordCategories
        p[Keys.customWords] = json.encodeToString(wordsSerializer, s.customWords)
        p[Keys.cleaningAction] = s.cleaningAction.name
        p[Keys.unrelatedEnabled] = s.unrelatedContentEnabled
        p[Keys.unrelatedAction] = s.unrelatedContentAction.name
        p[Keys.skipPreset] = s.skipPreset.name
        p[Keys.muteOverlay] = s.muteOverlay.name
        p[Keys.speed] = s.defaultPlaybackSpeed
        p[Keys.smartAutoplay] = s.smartAutoplayEnabled
        p[Keys.autoDownload] = s.autoDownloadEnabled
        p[Keys.autoDownloadWifi] = s.autoDownloadRequiresWifi
        p[Keys.cloudEnabled] = s.cloudProcessingEnabled
        p[Keys.cloudPrompted] = s.cloudConsentPrompted
        p[Keys.cloudGranted] = s.cloudConsentGranted
        p[Keys.noticeDismissed] = s.automaticPreparationNoticeDismissed
    }

    private fun normalize(s: AppSettings) = s.copy(
        enabledWordCategories = s.enabledWordCategories.intersect(AppSettings.ALL_WORD_CATEGORIES),
        customWords = s.customWords.map(::normalizeWord).filter { it.isNotEmpty() }.distinct(),
        defaultPlaybackSpeed = AppSettings.nearestSupportedSpeed(s.defaultPlaybackSpeed),
    )

    private fun decodeWords(raw: String): List<String>? =
        try {
            json.decodeFromString(wordsSerializer, raw)
        } catch (_: Exception) {
            null
        }

    private inline fun <reified E : Enum<E>> enumOr(raw: String?, fallback: E): E =
        enumValues<E>().firstOrNull { it.name == raw } ?: fallback

    private object Keys {
        val categories = stringSetPreferencesKey("enabledWordCategories")
        val customWords = stringPreferencesKey("customWords")
        val cleaningAction = stringPreferencesKey("cleaningAction")
        val unrelatedEnabled = booleanPreferencesKey("unrelatedContentEnabled")
        val unrelatedAction = stringPreferencesKey("unrelatedContentAction")
        val skipPreset = stringPreferencesKey("skipPreset")
        val muteOverlay = stringPreferencesKey("muteOverlay")
        val speed = floatPreferencesKey("defaultPlaybackSpeed")
        val smartAutoplay = booleanPreferencesKey("smartAutoplayEnabled")
        val autoDownload = booleanPreferencesKey("autoDownloadEnabled")
        val autoDownloadWifi = booleanPreferencesKey("autoDownloadRequiresWifi")
        val cloudEnabled = booleanPreferencesKey("cloudProcessingEnabled")
        val cloudPrompted = booleanPreferencesKey("cloudConsentPrompted")
        val cloudGranted = booleanPreferencesKey("cloudConsentGranted")
        val noticeDismissed = booleanPreferencesKey("automaticPreparationNoticeDismissed")
    }

    companion object {
        const val FILE_NAME = "podwash_settings"
        private val json = Json
        private val wordsSerializer = ListSerializer(String.serializer())

        fun normalizeWord(word: String) = word.trim().lowercase()

        /** One instance per process: DataStore forbids two stores on one file. */
        fun create(
            context: Context,
            scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
        ) = create(scope) { context.applicationContext.preferencesDataStoreFile(FILE_NAME) }

        fun create(scope: CoroutineScope, file: () -> File) = DataStoreSettingsRepository(
            // Okio storage: its atomic replace also works on Windows test hosts,
            // where the default file storage cannot rename over an existing file.
            DataStoreFactory.create(
                storage = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer) { file().absolutePath.toPath() },
                corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                scope = scope,
            ),
        )
    }
}
