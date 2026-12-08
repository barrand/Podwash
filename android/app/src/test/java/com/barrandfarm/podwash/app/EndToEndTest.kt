package com.barrandfarm.podwash.app

import android.content.Context
import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.barrandfarm.podwash.analysis.AnalysisArtifactStore
import com.barrandfarm.podwash.analysis.AnalysisJob
import com.barrandfarm.podwash.analysis.AnalysisOutcome
import com.barrandfarm.podwash.analysis.AnalysisRequest
import com.barrandfarm.podwash.analysis.CommittedArtifacts
import com.barrandfarm.podwash.analysis.RecognizedChunk
import com.barrandfarm.podwash.analysis.RecognizerSession
import com.barrandfarm.podwash.analysis.SpeechRecognizerEngine
import com.barrandfarm.podwash.analysis.StorageProbe
import com.barrandfarm.podwash.analysis.WavPcmSource
import com.barrandfarm.podwash.analysis.work.AnalysisStatus
import com.barrandfarm.podwash.core.TimedWord
import com.barrandfarm.podwash.core.model.DownloadState
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.model.PreparationState
import com.barrandfarm.podwash.core.queue.NetworkConditions
import com.barrandfarm.podwash.data.PodWashData
import com.barrandfarm.podwash.data.db.PodWashDatabase
import com.barrandfarm.podwash.data.download.WorkManagerDownloadRepository
import com.barrandfarm.podwash.data.settings.AppSettings
import com.barrandfarm.podwash.playback.schedule.CensorAction
import com.barrandfarm.podwash.playback.schedule.CensorSpan
import com.barrandfarm.podwash.ui.data.CatalogShow
import com.barrandfarm.podwash.ui.data.Readiness
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * The whole preparation path on the JVM: the iOS fixture feed and a WAV served by MockWebServer,
 * subscribe through `:data`, an explicit download run by WorkManager with the app's worker
 * factory, analysis by `:analysis`'s `AnalysisJob` with a scripted recognizer into the real
 * artifact store, and the resulting censor spans read by a player through the app's
 * `PlaybackDependencies`.
 */
@RunWith(RobolectricTestRunner::class)
class EndToEndTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val server = MockWebServer()
    private val root = File(context.filesDir, "e2e").apply { deleteRecursively() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var db: PodWashDatabase
    private lateinit var data: PodWashData
    private lateinit var workManager: WorkManager

    @Before
    fun setUp() {
        val feed = File(System.getProperty("podwash.fixtures")!!, "feeds/sample_feed.xml").readText()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/feed.xml" -> MockResponse()
                    .setHeader("Content-Type", "application/rss+xml")
                    .setBody(feed.replace("https://fixture.podwash.tests/audio/", server.url("/audio/").toString()))
                request.path!!.startsWith("/audio/") -> MockResponse()
                    .setHeader("Content-Type", "audio/mp4")
                    .setBody(Buffer().write(silentWav(seconds = 3)))
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        db = Room.inMemoryDatabaseBuilder(context, PodWashDatabase::class.java).build()
        data = PodWashData(
            context,
            database = db,
            http = OkHttpClient(),
            filesDir = root,
            settingsRepository = FakeSettingsRepository(AppSettings(autoDownloadEnabled = false))
        )
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(
                SynchronousExecutor()
            ).setWorkerFactory(WorkerFactories.delegating(data)).build()
        )
        workManager = WorkManager.getInstance(context)
    }

    @After
    fun tearDown() {
        scope.cancel()
        server.shutdown()
        db.close()
    }

    @Test
    fun fixtureFeedToCensorSpansInThePlayer() = runBlocking {
        val analysis = JobAnalysisGateway(File(root, "analysis"), scope)
        val player = SpanReadingPlayer(scope)
        val graph = AppGraph(
            stores = data.listening,
            feeds = RepositoryFeedOps(data.feeds),
            directory = FakeCatalog(),
            downloads = data.downloads,
            settings = data.settings,
            analysis = analysis,
            player = player,
            network = { NetworkConditions.WIFI },
            scope = scope,
            buildId = "e2e"
        )
        player.spans = graph.playbackDependencies(null).censorSpans
        graph.onLaunch()

        val feedUrl = server.url("/feed.xml").toString()
        graph.ui.discover.subscribe(CatalogShow(feedUrl, "PodWash Fixture Feed", ""))
        val rows = waitFor { graph.ui.library.episodes(feedUrl).first().takeIf { it.size == 5 } }
        val alpha = rows.single { it.key.episodeId == "fixture-ep-001" }
        val key = EpisodeKey(feedUrl, "fixture-ep-001")

        graph.ui.actions.download(alpha.key)
        runDownload(key)
        waitFor { data.listening.states.state(key).takeIf { it.download == DownloadState.Downloaded } }

        waitFor { data.listening.states.state(key).takeIf { it.preparation == PreparationState.Ready } }
        assertTrue("damn" in analysis.lastWords)
        assertEquals(
            Readiness.ReadyOffline,
            waitFor {
                graph.ui.library.episodes(feedUrl).first().single { it.key == alpha.key }.readiness.takeIf {
                    it ==
                        Readiness.ReadyOffline
                }
            }
        )

        graph.ui.actions.play(alpha.key)
        val spans = waitFor { player.loadedSpans.value.takeIf { it.isNotEmpty() } }
        assertEquals(EpisodeIds.encode(key), player.played.single())
        val span = spans.single()
        assertEquals(CensorAction.MUTE, span.action)
        assertEquals(CensorSpan.SOURCE_PROFANITY, span.source)
        assertTrue("span covers the word: $span", span.startUs <= 1_000_000 && span.endUs >= 1_400_000)

        // The service resolves the same episode to the downloaded file.
        val playable = graph.library.episode(EpisodeIds.encode(key))!!
        assertTrue(playable.mediaUri, playable.mediaUri.startsWith("file:"))
    }

    private fun runDownload(key: EpisodeKey) {
        val name = WorkManagerDownloadRepository.workName(key)
        val driver = WorkManagerTestInitHelper.getTestDriver(context)!!
        val deadline = System.currentTimeMillis() + 20_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            val info = workManager.getWorkInfosForUniqueWork(name).get().singleOrNull()
            if (info?.state == WorkInfo.State.ENQUEUED) {
                driver.setAllConstraintsMet(info.id)
                driver.setInitialDelayMet(info.id)
            }
            if (info?.state?.isFinished == true) {
                assertEquals(WorkInfo.State.SUCCEEDED, info.state)
                return
            }
            check(System.currentTimeMillis() < deadline) { "download stuck in ${info?.state}" }
            Thread.sleep(20)
        }
    }

    private suspend fun <T : Any> waitFor(block: suspend () -> T?): T = withTimeout(20_000) {
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            block()?.let { return@withTimeout it }
            kotlinx.coroutines.delay(20)
        }
        @Suppress("UNREACHABLE_CODE")
        error("unreachable")
    }

    private fun silentWav(seconds: Int): ByteArray {
        val pcm = ByteArray(seconds * 32_000)
        val out = ByteArrayOutputStream()
        fun le32(v: Int) = out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array())
        fun le16(v: Int) =
            out.write(ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array())
        out.write("RIFF".toByteArray())
        le32(36 + pcm.size)
        out.write("WAVEfmt ".toByteArray())
        le32(16)
        le16(1)
        le16(1)
        le32(16_000)
        le32(32_000)
        le16(2)
        le16(16)
        out.write("data".toByteArray())
        le32(pcm.size)
        out.write(pcm)
        return out.toByteArray()
    }
}

/** Says "hello damn world" at fixed times, whatever the audio. */
private class ScriptedRecognizer : SpeechRecognizerEngine {
    override val modelId = "scripted-1"

    override fun open(sampleRate: Int, startSeconds: Double): RecognizerSession = object : RecognizerSession {
        override fun accept(pcm: ByteArray, length: Int) = RecognizedChunk(emptyList(), utteranceEnded = false)
        override fun finish() =
            listOf(TimedWord("hello", 0.2, 0.6), TimedWord("damn", 1.0, 1.4), TimedWord("world", 1.6, 2.0))
        override fun close() = Unit
    }
}

/**
 * The production gateway enqueues `EpisodeAnalysisWorker`, which loads Vosk. This one runs the
 * same `AnalysisJob` with a scripted recognizer into a real `AnalysisArtifactStore`. The file is
 * the downloaded audio, which here is already a 16 kHz mono WAV.
 */
private class JobAnalysisGateway(directory: File, private val scope: CoroutineScope) : AnalysisGateway {
    private val store = AnalysisArtifactStore(directory)
    private val statuses = MutableStateFlow<Map<EpisodeKey, AnalysisStatus>>(emptyMap())
    var lastWords: Set<String> = emptySet()

    override suspend fun enqueue(key: EpisodeKey, audio: File, words: Set<String>, title: String?) {
        lastWords = words
        statuses.update { it + (key to AnalysisStatus.Queued) }
        scope.launch {
            statuses.update { it + (key to AnalysisStatus.Running(null, 1)) }
            val job = AnalysisJob(store, ScriptedRecognizer(), StorageProbe { 10L shl 30 })
            val outcome = job.run(AnalysisRequest(EpisodeIds.encode(key), WavPcmSource(audio), words))
            val status = when (outcome) {
                is AnalysisOutcome.Completed -> AnalysisStatus.Completed(
                    outcome.artifacts.words.size,
                    outcome.artifacts.intervals.size
                )
                else -> AnalysisStatus.Failed(outcome.toString())
            }
            statuses.update { it + (key to status) }
        }
    }

    override fun observe(key: EpisodeKey): Flow<AnalysisStatus> = statuses.map { it[key] ?: AnalysisStatus.None }
    override suspend fun result(key: EpisodeKey): CommittedArtifacts? = store.readCommitted(EpisodeIds.encode(key))
    override suspend fun cancel(key: EpisodeKey) = Unit
    override suspend fun delete(key: EpisodeKey) = Unit
}

/** A player that, like the playback service, subscribes to the loaded episode's censor spans. */
private class SpanReadingPlayer(private val scope: CoroutineScope) : PlaybackPort by FakePlayer() {
    lateinit var spans: com.barrandfarm.podwash.playback.library.CensorSpanSource
    val played = mutableListOf<String>()
    val loadedSpans = MutableStateFlow<List<CensorSpan>>(emptyList())

    override fun play(episodeId: String, startPositionMs: Long?) {
        played += episodeId
        scope.launch { spans.spans(episodeId).collect { loadedSpans.value = it } }
    }
}
