package com.barrandfarm.podwash.app

import com.barrandfarm.podwash.analysis.CommittedArtifacts
import com.barrandfarm.podwash.analysis.work.AnalysisStatus
import com.barrandfarm.podwash.cloud.CloudAdStatus
import com.barrandfarm.podwash.core.TimedWord
import com.barrandfarm.podwash.core.adspans.CloudConsentEvent
import com.barrandfarm.podwash.core.adspans.CloudConsentMachine
import com.barrandfarm.podwash.core.adspans.CloudConsentState
import com.barrandfarm.podwash.core.adspans.EpisodeMetadata
import com.barrandfarm.podwash.core.cleaning.CensorInterval
import com.barrandfarm.podwash.core.model.CloudFailureCategory
import com.barrandfarm.podwash.core.model.DownloadState
import com.barrandfarm.podwash.core.model.Episode
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.model.Podcast
import com.barrandfarm.podwash.core.queue.NetworkConditions
import com.barrandfarm.podwash.core.repository.ListeningStores
import com.barrandfarm.podwash.core.repository.memory.InMemoryEpisodeStateRepository
import com.barrandfarm.podwash.core.repository.memory.InMemoryHistoryRepository
import com.barrandfarm.podwash.core.repository.memory.InMemoryPodcastRepository
import com.barrandfarm.podwash.core.repository.memory.InMemoryQueueRepository
import com.barrandfarm.podwash.core.repository.memory.InMemorySessionRepository
import com.barrandfarm.podwash.data.db.DownloadEntity
import com.barrandfarm.podwash.data.db.DownloadStatus
import com.barrandfarm.podwash.data.download.DownloadRepository
import com.barrandfarm.podwash.data.listening.DataStoreListeningSettingsRepository
import com.barrandfarm.podwash.data.settings.AppSettings
import com.barrandfarm.podwash.data.settings.SettingsRepository
import com.barrandfarm.podwash.playback.PlaybackState
import com.barrandfarm.podwash.playback.library.PlaybackEpisode
import com.barrandfarm.podwash.playback.timer.SleepTimerRequest
import com.barrandfarm.podwash.playback.timer.SleepTimerState
import com.barrandfarm.podwash.ui.data.CatalogShow
import java.io.File
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

const val FEED_A = "https://a.example/feed.xml"
const val FEED_B = "https://b.example/feed.xml"

fun key(feed: String, id: String) = EpisodeKey(feed, id)

fun episode(feed: String, id: String, day: Int, title: String = "Episode $id") = Episode(
    key(feed, id),
    title,
    Instant.parse("2026-01-%02dT08:00:00Z".format(day)),
    audioUrl = "https://cdn.example/$id.mp3"
)

class FakeSettingsRepository(initial: AppSettings = AppSettings()) : SettingsRepository {
    val state = MutableStateFlow(initial)
    override val settings: Flow<AppSettings> = state
    override suspend fun current(): AppSettings = state.value
    override suspend fun update(transform: (AppSettings) -> AppSettings): AppSettings {
        state.update {
            transform(it).let { s -> s.copy(customWords = s.customWords.map { w -> w.trim().lowercase() }.distinct()) }
        }
        return state.value
    }
    override suspend fun addCustomWord(word: String) = update { it.copy(customWords = it.customWords + word) }
    override suspend fun removeCustomWord(word: String) =
        update { s -> s.copy(customWords = s.customWords.filterNot { it == word.trim().lowercase() }) }
}

/** In-memory `:core` stores whose listening settings follow [settings], as in the app. */
class TestStores(
    shows: List<Podcast> = emptyList(),
    catalog: List<Episode> = emptyList(),
    val settings: FakeSettingsRepository = FakeSettingsRepository()
) {
    val podcasts = InMemoryPodcastRepository(shows, catalog)
    val states = InMemoryEpisodeStateRepository()
    val queue = InMemoryQueueRepository()
    val history = InMemoryHistoryRepository()
    val session = InMemorySessionRepository()
    val stores =
        ListeningStores(podcasts, states, queue, history, session, DataStoreListeningSettingsRepository(settings))
}

/** Records requests; [complete] stands in for the download worker finishing. */
class FakeDownloads(private val stores: ListeningStores, private val directory: File? = null) : DownloadRepository {
    data class Enqueued(val key: EpisodeKey, val automatic: Boolean, val requireUnmetered: Boolean)

    val enqueued = mutableListOf<Enqueued>()
    val removed = mutableListOf<EpisodeKey>()
    val cancelled = mutableListOf<EpisodeKey>()
    var reconciled = 0
    private val files = HashMap<EpisodeKey, File>()
    private val records = MutableStateFlow<Map<EpisodeKey, DownloadEntity>>(emptyMap())

    override fun observe(key: EpisodeKey): Flow<DownloadEntity?> = records.map { it[key] }
    override fun observeAll(): Flow<List<DownloadEntity>> = records.map { it.values.toList() }

    override suspend fun enqueue(
        key: EpisodeKey,
        automatic: Boolean,
        requireUnmeteredForAutomatic: Boolean,
        expectedSha256: String?
    ): DownloadEntity {
        val episode = stores.podcasts.episode(key) ?: throw IllegalArgumentException("Unknown episode $key")
        val url = episode.audioUrl ?: throw IllegalArgumentException("No enclosure")
        val existing = records.value[key]
        if (existing != null) {
            // As in :data: a listener request takes over an automatic transfer.
            val taken = if (!automatic) existing.copy(automatic = false, requireUnmetered = false) else existing
            records.update { it + (key to taken) }
            return taken
        }
        enqueued += Enqueued(key, automatic, automatic && requireUnmeteredForAutomatic)
        stores.states.update(key) { it.copy(download = DownloadState.Downloading(null)) }
        val record =
            DownloadEntity(
                key.feedUrl,
                key.episodeId,
                url,
                DownloadStatus.Queued.name,
                null,
                requireUnmetered = automatic && requireUnmeteredForAutomatic,
                automatic = automatic,
                createdAt = 0,
                updatedAt = 0
            )
        records.update { it + (key to record) }
        return record
    }

    suspend fun complete(key: EpisodeKey): File {
        val file = File(directory ?: File(System.getProperty("java.io.tmpdir")), "fake-${key.episodeId}.mp3")
        files[key] = file
        records.update { r -> r[key]?.let { r + (key to it.copy(status = DownloadStatus.Completed.name)) } ?: r }
        stores.states.update(key) { it.copy(download = DownloadState.Downloaded) }
        return file
    }

    suspend fun fail(key: EpisodeKey) {
        records.update { r -> r[key]?.let { r + (key to it.copy(status = DownloadStatus.Failed.name)) } ?: r }
        stores.states.update(key) { it.copy(download = DownloadState.Failed("network")) }
    }

    fun record(key: EpisodeKey): DownloadEntity? = records.value[key]

    override suspend fun cancel(key: EpisodeKey) {
        cancelled += key
        records.update { it - key }
        stores.states.update(key) { it.copy(download = DownloadState.NotDownloaded) }
    }

    override suspend fun retry(key: EpisodeKey): DownloadEntity? = null

    override suspend fun remove(key: EpisodeKey) {
        removed += key
        files.remove(key)
        records.update { it - key }
        stores.states.update(key) { it.copy(download = DownloadState.NotDownloaded) }
    }

    override suspend fun localFile(key: EpisodeKey): File? = files[key]

    override suspend fun reconcile() {
        reconciled++
    }

    override suspend fun onFeedRemoved(feedUrl: String) = Unit
}

class FakeAnalysis : AnalysisGateway {
    data class Request(val key: EpisodeKey, val audio: File, val words: Set<String>, val title: String?)

    val requests = mutableListOf<Request>()
    val deleted = mutableListOf<EpisodeKey>()
    val cancelled = mutableListOf<EpisodeKey>()
    private val statuses = MutableStateFlow<Map<EpisodeKey, AnalysisStatus>>(emptyMap())
    private val results = HashMap<EpisodeKey, CommittedArtifacts>()

    override suspend fun enqueue(key: EpisodeKey, audio: File, words: Set<String>, title: String?) {
        requests += Request(key, audio, words, title)
        statuses.update { it + (key to AnalysisStatus.Queued) }
    }

    override fun observe(key: EpisodeKey): Flow<AnalysisStatus> = statuses.map { it[key] ?: AnalysisStatus.None }

    override suspend fun result(key: EpisodeKey): CommittedArtifacts? = results[key]

    override suspend fun cancel(key: EpisodeKey) {
        cancelled += key
        statuses.update { it + (key to AnalysisStatus.Cancelled) }
    }

    override suspend fun delete(key: EpisodeKey) {
        deleted += key
        results.remove(key)
        statuses.update { it - key }
    }

    fun emit(key: EpisodeKey, status: AnalysisStatus) = statuses.update { it + (key to status) }

    fun commit(key: EpisodeKey, words: List<TimedWord>, intervals: List<CensorInterval>) {
        results[key] = CommittedArtifacts("fp", words, intervals, "fake-model", "words")
        emit(key, AnalysisStatus.Completed(words.size, intervals.size))
    }
}

/** A player that records commands and lets the test drive its state. */
class FakePlayer : PlaybackPort {
    val mutableState = MutableStateFlow(PlaybackState())
    override val state: StateFlow<PlaybackState> = mutableState.asStateFlow()
    val commands = mutableListOf<String>()
    val played = mutableListOf<Pair<String, Long?>>()

    override fun play(episodeId: String, startPositionMs: Long?) {
        played += episodeId to startPositionMs
        commands += "play"
        val key = EpisodeIds.decode(episodeId)!!
        mutableState.value = PlaybackState(
            episode = PlaybackEpisode(episodeId, key.episodeId, mediaUri = "file:///x"),
            positionMs = startPositionMs ?: 0,
            durationMs = 600_000,
            isPlaying = true,
            playWhenReady = true
        )
    }

    fun end() = mutableState.update { it.copy(positionMs = it.durationMs, isPlaying = false, ended = true) }

    override fun togglePlayPause() {
        commands += "toggle"
    }
    override fun pause() {
        commands += "pause"
        mutableState.update { it.copy(isPlaying = false, playWhenReady = false) }
    }
    override fun seekTo(positionMs: Long) {
        commands += "seek:$positionMs"
    }
    override fun skipToNext() {
        commands += "next"
    }
    override fun jumpBack() {
        commands += "back"
    }
    override fun jumpForward() {
        commands += "forward"
    }
    override fun setSpeed(speed: Float) {
        commands += "speed:$speed"
    }
    override fun replayLastSkip() {
        commands += "replayLastSkip"
    }
    override fun setSleepTimer(request: SleepTimerRequest) {
        commands += "sleep:$request"
        if (request ==
            SleepTimerRequest.EndOfEpisode
        ) {
            mutableState.update { it.copy(sleepTimer = SleepTimerState.EndOfEpisode) }
        }
    }
    override fun stop() {
        commands += "stop"
        mutableState.value = PlaybackState()
    }
}

class FakeFeedOps(private val podcasts: InMemoryPodcastRepository) : FeedOps {
    val calls = mutableListOf<String>()
    var failing: Set<String> = emptySet()
    override val authors: Flow<Map<String, String>> = MutableStateFlow(mapOf(FEED_A to "Author A"))

    override suspend fun subscribe(show: CatalogShow) {
        calls += "subscribe:${show.feedUrl}"
        podcasts.upsertPodcast(Podcast(show.feedUrl, show.title, show.artworkUrl))
    }

    override suspend fun unsubscribe(feedUrl: String) {
        calls += "unsubscribe:$feedUrl"
        podcasts.removePodcast(feedUrl)
    }

    override suspend fun refresh(feedUrl: String): Boolean {
        calls += "refresh:$feedUrl"
        return feedUrl !in failing
    }

    override suspend fun refreshAll(): Set<String> {
        calls += "refreshAll"
        return failing.intersect(podcasts.observePodcasts().first().map { it.feedUrl }.toSet())
    }
}

class FakeCatalog(var shows: List<CatalogShow> = emptyList(), var fail: Boolean = false) : Catalog {
    override suspend fun top(): List<CatalogShow> = if (fail) error("offline") else shows
    override suspend fun search(term: String): List<CatalogShow> =
        if (fail) error("offline") else shows.filter { it.title.contains(term, ignoreCase = true) }
}

fun testGraph(
    t: TestStores,
    scope: CoroutineScope,
    downloads: DownloadRepository = FakeDownloads(t.stores),
    analysis: AnalysisGateway = FakeAnalysis(),
    player: PlaybackPort = FakePlayer(),
    feeds: FeedOps = FakeFeedOps(t.podcasts),
    catalog: Catalog = FakeCatalog(),
    network: NetworkMonitor = NetworkMonitor { NetworkConditions.WIFI },
    cloud: CloudAds = NoCloudAds
) = AppGraph(t.stores, feeds, catalog, downloads, t.settings, analysis, player, network, scope, "test-build", cloud)

/**
 * Cloud ad detection without Firebase: consent follows `CloudConsentMachine` like the real
 * store, requests are recorded, and the test drives each episode's [CloudAdStatus]. Withdrawal
 * turns in-flight checks into `ConsentRequired`, as `CloudAdDetection` does.
 */
class FakeCloudAds(override val available: Boolean = true) : CloudAds {
    data class Request(val key: EpisodeKey, val words: List<TimedWord>, val metadata: EpisodeMetadata)

    val consentState = MutableStateFlow(CloudConsentState())
    val requests = mutableListOf<Request>()
    val invalidated = mutableListOf<EpisodeKey>()
    val statuses = MutableStateFlow<Map<EpisodeKey, CloudAdStatus>>(emptyMap())

    /** What [request] answers for a consented upload. */
    var onRequest: (EpisodeKey) -> CloudAdStatus = { CloudAdStatus.Queued }

    override val consent: Flow<CloudConsentState> = consentState
    override suspend fun currentConsent() = consentState.value
    override suspend fun accept() = dispatch(CloudConsentEvent.Accept)
    override suspend fun decline() = dispatch(CloudConsentEvent.Decline)
    override suspend fun withdraw() = dispatch(CloudConsentEvent.Withdraw)

    private fun dispatch(event: CloudConsentEvent) {
        val transition = CloudConsentMachine.reduce(consentState.value, event)
        consentState.value = transition.state
        if (transition.cancelInFlight) {
            statuses.update { map ->
                map.mapValues { (_, s) -> if (s.isInFlight) CloudAdStatus.ConsentRequired else s }
            }
        }
    }

    override suspend fun request(key: EpisodeKey, words: List<TimedWord>, metadata: EpisodeMetadata): CloudAdStatus {
        if (!available) return CloudAdStatus.Unavailable(CloudFailureCategory.CONFIGURATION)
        if (!consentState.value.canUpload) return CloudAdStatus.ConsentRequired
        requests += Request(key, words, metadata)
        val status = onRequest(key)
        set(key, status)
        return status
    }

    override fun status(key: EpisodeKey): Flow<CloudAdStatus> = statuses.map { it[key] ?: CloudAdStatus.Idle }

    override suspend fun invalidate(key: EpisodeKey) {
        invalidated += key
        statuses.update { it - key }
    }

    fun set(key: EpisodeKey, status: CloudAdStatus) = statuses.update { it + (key to status) }
}
