package com.barrandfarm.podwash.ui.data

import java.time.Instant
import java.time.LocalDate
import java.util.Locale
import kotlin.math.roundToInt

/** Episodes are identified per feed: the same episode id in two feeds is two episodes. */
data class EpisodeKey(val feedUrl: String, val episodeId: String)

data class Show(
    val feedUrl: String,
    val title: String,
    val author: String = "",
    val artworkUrl: String? = null,
    val episodeCount: Int = 0,
    val refreshFailed: Boolean = false
)

/** Listener-facing readiness (queue-screen-ux-redesign §2, exact state mapping). */
sealed interface Readiness {
    data object NotDownloaded : Readiness
    data object WaitingToDownload : Readiness
    data class Downloading(val progress: Double?) : Readiness
    data object DownloadedNotPrepared : Readiness
    data object WaitingToPrepare : Readiness
    data object Preparing : Readiness
    data object CheckingAds : Readiness
    data object ReadyOffline : Readiness
    data class AdCheckDelayed(val retryAt: Instant?) : Readiness
    data object DownloadFailed : Readiness
    data object PreparationFailed : Readiness
}

/** Completed cleaning summary (ADR-025). */
data class CleaningSummary(val mutedWordCount: Int, val adCount: Int, val adDurationSeconds: Double) {
    val formattedAdMinutes: String
        get() {
            val minutes = (adDurationSeconds / 60.0 * 10).roundToInt() / 10.0
            return String.format(Locale.US, "%.1f min", minutes)
        }
}

data class Episode(
    val key: EpisodeKey,
    val title: String,
    val showTitle: String,
    val publishedOn: LocalDate? = null,
    val durationSeconds: Double = 0.0,
    val isPlayed: Boolean = false,
    val readiness: Readiness = Readiness.NotDownloaded,
    val cleaningSummary: CleaningSummary? = null,
    val hasTranscript: Boolean = false,
    val inUpNext: Boolean = false,
    val hasLocalAudio: Boolean = false,
    /** A verified local file exists but no cleaning result can be promised. */
    val canPlayOriginal: Boolean = false,
    /** Local profanity processing is done; only the cloud ad check failed or is delayed. */
    val canPlayWithoutAdSkipping: Boolean = false,
    /** An explicit request owns cancellable download or preparation work. */
    val isCancellable: Boolean = false
)

/** Searchable catalog entry from Discover (iTunes top charts / search). */
data class CatalogShow(
    val feedUrl: String,
    val title: String,
    val author: String,
    val artworkUrl: String? = null,
    /** iTunes collection id, stored with the subscription. */
    val collectionId: Long? = null
)

/** A labeled span on the seek bar in seconds. */
data class TimeSpan(val start: Double, val end: Double)

sealed interface AnalysisChrome {
    /** Cleaning is off or there is no analysis for this episode. */
    data object Off : AnalysisChrome

    /** Analysis is running; [progress] is processedEnd / duration in 0..1. */
    data class InFlight(val progress: Double) : AnalysisChrome
    data object Complete : AnalysisChrome
}

sealed interface SleepTimer {
    data object Off : SleepTimer
    data class Minutes(val minutes: Int, val remainingSeconds: Int) : SleepTimer
    data object EndOfEpisode : SleepTimer
}

data class NowPlaying(
    val key: EpisodeKey,
    val title: String,
    val showTitle: String,
    val artworkUrl: String? = null,
    val positionSeconds: Double = 0.0,
    val durationSeconds: Double = 0.0,
    val isPlaying: Boolean = false,
    val speed: Float = 1.0f,
    val sleepTimer: SleepTimer = SleepTimer.Off,
    val analysis: AnalysisChrome = AnalysisChrome.Off,
    val muteSpans: List<TimeSpan> = emptyList(),
    val adSpans: List<TimeSpan> = emptyList(),
    val hasTranscript: Boolean = false,
    val upNextCount: Int = 0,
    /** Seconds of ad the player just skipped; shows "Skipped ~Ns, tap to play" until it passes. */
    val skippedAdSeconds: Double? = null
)

enum class WordKind { Spoken, Muted, SkippedAd }

data class TranscriptWord(val text: String, val start: Double, val end: Double, val kind: WordKind = WordKind.Spoken)

sealed interface TranscriptContent {
    data object Loading : TranscriptContent

    /** No saved transcript exists for this episode yet. */
    data object Unavailable : TranscriptContent
    data class Ready(val words: List<TranscriptWord>) : TranscriptContent
}

enum class CensorMode { Mute, Skip }

/** Sound during muted words; Off is silent. */
enum class MuteOverlay { Off, Beep, Quack }

enum class AdRemovalPreset { Obvious, More, Most }

data class WordCategory(val id: String, val title: String, val enabled: Boolean)

data class SettingsState(
    val categories: List<WordCategory> = emptyList(),
    val customWords: List<String> = emptyList(),
    val censorMode: CensorMode = CensorMode.Mute,
    val overlay: MuteOverlay = MuteOverlay.Off,
    val defaultSpeed: Float = 1.0f,
    val skipAds: Boolean = false,
    val adsAction: CensorMode = CensorMode.Skip,
    val adPreset: AdRemovalPreset = AdRemovalPreset.Obvious,
    val cloudAdDetection: Boolean = false,
    val smartAutoplay: Boolean = true,
    /** Keep the next two choices prepared; automatic downloads use Wi-Fi only. */
    val keepEpisodesReady: Boolean = true,
    val buildId: String = ""
)

/** [completedOn] is null for legacy played episodes with no recorded date. */
data class HistoryEntry(val episode: Episode, val completedOn: LocalDate?)

enum class ActivityKind { FeedRefresh, Download, Analysis, AdCheck }

data class ActivityItem(
    val id: String,
    val kind: ActivityKind,
    val title: String,
    val detail: String,
    val progress: Double? = null
)

enum class FailureReason { NoAudio, Download, Local, Cloud }

data class PreparationFailure(
    val id: String,
    val key: EpisodeKey?,
    val reason: FailureReason,
    /** Episode title. */
    val title: String,
    /** Error code shown for support, e.g. PW-PREP-DOWNLOAD. */
    val code: String,
    val canPlayOriginal: Boolean = false
) {
    val canRetry: Boolean get() = reason != FailureReason.NoAudio
}

/** Result of a fallible UI-initiated load such as Discover search. */
sealed interface LoadResult<out T> {
    data class Success<T>(val value: T) : LoadResult<T>
    data class Failure(val message: String) : LoadResult<Nothing>
}
