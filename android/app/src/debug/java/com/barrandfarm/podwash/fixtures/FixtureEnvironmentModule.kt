package com.barrandfarm.podwash.fixtures

import android.content.Context
import com.barrandfarm.podwash.data.db.PodWashDatabase
import com.barrandfarm.podwash.di.AppEnvironmentOverride
import com.barrandfarm.podwash.testing.FixtureClock
import com.barrandfarm.podwash.testing.FixtureLaunch
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.ElementsIntoSet
import java.io.File
import java.util.Properties

/**
 * The fixture launch this debug process runs under, if any (android/testing/README.md).
 *
 * The app graph is built when the process starts, before any launch intent arrives, so the
 * launch is read from `files/fixture-launch.properties` (`podwash.fixture.scenario`,
 * `podwash.fixture.runId`), written by the test harness before it starts the app. JVM tests
 * set [override] instead. Release and internal builds do not compile this source set.
 */
object DebugFixtureProcess {
    const val LAUNCH_FILE = "fixture-launch.properties"

    @Volatile var override: FixtureLaunch? = null

    fun launch(context: Context): FixtureLaunch? = override ?: run {
        val file = File(context.filesDir, LAUNCH_FILE)
        if (!file.isFile) return@run null
        val properties = Properties().apply { file.inputStream().use(::load) }
        FixtureLaunch.from({ properties.getProperty(it) })
    }

    /** The storage a fixture launch uses: its own database, files and a fixed clock. */
    fun environment(context: Context, launch: FixtureLaunch): AppEnvironmentOverride {
        val clock = FixtureClock()
        return AppEnvironmentOverride(
            databaseName = launch.databaseName(PodWashDatabase.FILE_NAME),
            filesRoot = launch.dataDirectory(context.filesDir),
            clockMillis = clock::nowEpochMillis
        )
    }
}

@Module
@InstallIn(SingletonComponent::class)
object FixtureEnvironmentModule {
    @Provides
    @ElementsIntoSet
    fun fixtureEnvironment(@ApplicationContext context: Context): Set<AppEnvironmentOverride> =
        DebugFixtureProcess.launch(context)?.let { setOf(DebugFixtureProcess.environment(context, it)) } ?: emptySet()
}
