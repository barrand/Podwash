package com.barrandfarm.podwash.cloud

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import com.barrandfarm.podwash.core.adspans.CloudConsentEvent
import com.barrandfarm.podwash.core.adspans.CloudConsentMachine
import com.barrandfarm.podwash.core.adspans.CloudConsentState
import com.barrandfarm.podwash.core.adspans.CloudConsentStatus
import com.barrandfarm.podwash.core.adspans.CloudConsentTransition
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
import okio.FileSystem
import okio.Path.Companion.toPath

/** Read side of consent, so the engine can be tested without DataStore. */
interface ConsentSource {
    suspend fun current(): CloudConsentState
    fun updates(): Flow<CloudConsentState>
}

/**
 * DataStore-backed consent that survives relaunch. Reads that fail (I/O or corruption) give
 * [CloudConsentStatus.NOT_ASKED]: an unreadable file can never authorize an upload.
 *
 * DataStore allows one instance per file per process; [CloudAdDetection.create] owns it.
 */
class CloudConsentStore(private val dataStore: DataStore<Preferences>) : ConsentSource {
    val state: Flow<CloudConsentState> = dataStore.data
        .catch { error -> if (error is IOException) emit(emptyPreferences()) else throw error }
        .map(::decode)
        .distinctUntilChanged()

    override suspend fun current(): CloudConsentState = state.first()

    override fun updates(): Flow<CloudConsentState> = state

    /** Applies [event] atomically and returns what changed. */
    suspend fun dispatch(event: CloudConsentEvent): CloudConsentTransition {
        var transition: CloudConsentTransition? = null
        dataStore.edit { prefs ->
            val result = CloudConsentMachine.reduce(decode(prefs), event)
            if (result.changed) {
                prefs[STATUS] = result.state.status.rawValue
                prefs[REVISION] = result.state.revision
            }
            transition = result
        }
        return checkNotNull(transition)
    }

    private fun decode(prefs: Preferences) = CloudConsentState(
        status = CloudConsentStatus.fromRaw(prefs[STATUS]),
        revision = prefs[REVISION] ?: 0L
    )

    companion object {
        const val FILE_NAME = "cloud_consent"
        private val STATUS = stringPreferencesKey("cloud_consent_status")
        private val REVISION = longPreferencesKey("cloud_consent_revision")

        /** One instance per process: DataStore forbids two stores on one file. */
        fun create(context: Context, scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob())) =
            create(scope) { context.applicationContext.preferencesDataStoreFile(FILE_NAME) }

        fun create(scope: CoroutineScope, file: () -> File) = CloudConsentStore(
            // Okio storage (as in :data): its atomic replace also works on Windows test hosts.
            // An unreadable file is replaced by empty preferences, which read as NOT_ASKED.
            DataStoreFactory.create(
                storage = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer) { file().absolutePath.toPath() },
                corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                scope = scope
            )
        )
    }
}
