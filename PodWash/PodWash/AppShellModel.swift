//
//  AppShellModel.swift
//  PodWash
//
//  Slice 23 — Production composition root + mini-player session (ADR-015 §4).
//  Slice 24 — Production analysis wiring (ADR-020 §5–§8).
//

import AVFoundation
import CoreData
import Foundation

struct QueueUndoSnapshot: Equatable {
    let episodeID: String
    let previousQueueEntries: [QueuedEpisode]
    let previousPlayedState: Bool
    let previousPlaybackPosition: TimeInterval
    let marksPlayed: Bool
    var historyUndo: ListeningHistoryStore.MarkUndo? = nil
}

enum PlayedEpisodeActionState: Equatable {
    case replayNow
    case prepare(requiresDownload: Bool)
    case preparing(String)
    case failed(String)
    case blocked(activeEpisodeTitle: String)
}

enum FeedRefreshViewState: Equatable {
    case idle
    case refreshing
    case complete(FeedRefreshSummary)
    case partialFailure(FeedRefreshSummary)
}

enum EpisodePlayContext: Equatable {
    case library
    case queue
    case history
}

@MainActor @Observable
final class AppShellModel {
    enum AnalysisRecoveryState: Equatable {
        case notNeeded
        case refreshAvailable
        case missingArtifacts
        case inProgress
    }

    enum PlaybackReadiness: Equatable {
        case ready
        case preparing
        case failed
    }

    private struct RestoredAnalysisContext {
        let episode: Episode
        let podcastTitle: String
        let feedURL: URL?
        let audioURL: URL
    }

    /// A value-only handoff for consent-triggered downloads. Never retain a UIKit
    /// controller, IndexPath, or callback across sheet presentation/dismissal.
    private struct PendingPreparationConsent {
        let episodeID: String
        let feedURL: URL?
        enum Kind { case explicit, replay }
        let kind: Kind
    }
    private struct ActivePlaybackContext {
        let episode: Episode
        let podcastTitle: String
        let feedURL: URL?
        let sourceURL: URL
        let localCandidate: URL?
        let remoteCandidate: URL?
    }
    let persistence: PersistenceController
    let podcastStore: PodcastStore
    let queueStore: QueueStore
    let resumeStore: ResumePositionStore
    let listeningHistory: ListeningHistoryStore
    private(set) var historyEntries: [ListeningHistoryEntry] = []
    private var playbackRunID = UUID().uuidString
    private var playbackRunEnded = false
    private var unsubscribingFeeds: Set<URL> = []
    let nowPlayingSessionStore: NowPlayingSessionStore
    let cleaningStore: CleaningToggleStore
    let downloadManager: DownloadManager
    let settingsStore: SettingsStore
    let remoteCommands: RemoteCommandCoordinator
    let audioSessionManager: any AudioSessionManaging
    @ObservationIgnored private let feedRefreshCoordinator: FeedRefreshCoordinator
    private(set) var feedRefreshState: FeedRefreshViewState = .idle
    var feedRefreshService: FeedRefreshCoordinator { feedRefreshCoordinator }

    /// Shared by play path and LibraryPodcastDetailView / AnalysisUIViewModel.
    private(set) var episodeAnalyzer: any EpisodeAnalyzing
    @ObservationIgnored private let serialEpisodeAnalyzer: SerialEpisodeAnalyzer

    /// Multiplexes analyzer progress to shell + episode-row view models.
    private(set) var analysisProgressRelay: AnalysisProgressRelay

    /// Terminal analysis snapshot used for completed seek-bar paint.
    private(set) var playbackAnalysisSnapshot: AnalysisProgressSnapshot?

    /// Episode currently driving the mini-player session.
    private(set) var nowPlayingEpisodeID: String?

    /// The only listener-facing gate for transport and seek controls.
    private(set) var playbackReadiness: PlaybackReadiness = .ready
    var isPreparingPlayback: Bool { playbackReadiness == .preparing }

    /// Listener-facing active-work copy for the mini and full player.
    var preparationStatusText: String {
        foregroundPreparationJob.map { EpisodeRowPresentationMapper.map($0).statusText }
            ?? EpisodeRowPresentationMapper.map(.preparing).statusText
    }
    var preparationFailureStatusText: String? {
        guard let job = foregroundPreparationJob,
              let reason = job.resolvedFailureReason else { return nil }
        return PreparationIssuePresentationMapper.map(PreparationIssue(
            episodeID: job.episodeID,
            episodeTitle: job.title,
            reason: reason,
            hasVerifiedLocalAudio: downloadManager.verifiedLocalFileURL(for: job.episodeID) != nil,
            downloadDiagnostic: downloadManager.lastFailureDiagnostic(for: job.episodeID)
        )).shortStatus
    }
    var canPresentNowPlayingPreparationIssue: Bool {
        foregroundPreparationJob?.resolvedFailureReason != nil
    }
    var canMarkNowPlayingAsPlayed: Bool {
        guard let episodeID = nowPlayingEpisodeID else { return false }
        return !resumeStore.isPlayed(episodeID)
    }
    private(set) var analysisRecoveryState: AnalysisRecoveryState = .notNeeded
    private var restoredAnalysisContext: RestoredAnalysisContext?
    private var stagedRefreshIntervals: ([CensorInterval], [CensorInterval], UnrelatedContentOptions, URL)?

    private var playbackPreparationTask: Task<Void, Never>?
    private var playbackPreparationRequestID = 0

    /// Listener-selected Queue target which is being prepared while the current
    /// episode continues playing. A generation prevents late work from taking
    /// over after another row is selected.

    /// Compatibility state for the cloud-ad-detection disclosure.
    var isCloudTranscriptConsentPresented = false
    private var pendingPreparationConsent: PendingPreparationConsent?
    private var activePlaybackContext: ActivePlaybackContext?

    /// Observes deferred NoCache transcript backfill so episode/full-player affordances refresh.
    /// `nonisolated(unsafe)`: removed from `nonisolated deinit` without a MainActor hop.
    private nonisolated(unsafe) var transcriptBackfillObserver: NSObjectProtocol?
    private nonisolated(unsafe) var skipPresetObserver: NSObjectProtocol?

    /// Test-only: forwarded to `preparePlayback` so AC4/AC5 avoid live ASR.
    var injectedTranscriptForTesting: [TimedWord]? = nil

    /// Test-only override for downloads directory (local-file gate).
    var downloadsDirectoryForTesting: URL? = nil

    /// Test-only fixture-branch override (AC8).
    /// - `nil` (production / UITest): use `FixtureLibrary.isEnabled || isEmptyEnabled`
    /// - `true`: Library fixture mode — skip `preparePlayback` regardless of cleaning
    /// - `false`: force non-fixture play path
    var fixtureLibraryModeForTesting: Bool? = nil

    /// Effective Library-fixture gate used by `playEpisode` and default analyzer choice.
    var isFixtureLibraryMode: Bool {
        fixtureLibraryModeForTesting
            ?? (FixtureLibrary.isEnabled
                || FixtureLibrary.isEmptyEnabled
                || FixtureTranscript.isAnyEnabled
                || FixtureMuteMarkers.isAnyEnabled
                || FixturePrerollAdBands.isAnyEnabled)
    }

    /// Applied playback intervals for seek-bar ad/mute paint (ADR-023 / ADR-026 / task-031).
    /// Matches `presentTranscript(for:)` precedence so transcript and player chrome
    /// never diverge on recognized ad spans.
    var nowPlayingMuteIntervals: [CensorInterval] {
        guard let episodeID = nowPlayingEpisodeID else { return [] }
        return presentationIntervals(for: episodeID)
    }

    private(set) var engine: PlaybackEngine?
    private(set) var playbackCoordinator: PlaybackCoordinator?
    private(set) var queueCoordinator: QueueCoordinator?
    /// Not observation-tracked: releasing via `@Observable` setter trips
    /// `swift_task_deinitOnExecutorImpl` on `LibraryEpisodePlayer` (Slice 31 unit teardown).
    @ObservationIgnored private var episodePlayer: LibraryEpisodePlayer?

    /// Drives mini-player visibility (true after a successful episode play start).
    private(set) var isMiniPlayerVisible: Bool = false
    /// Full controls presentation (sheet).
    var isFullPlayerPresented: Bool = false
    var episodeActionError: String?

    /// Idempotency gate for cold-start / relaunch restore (ADR-027 §5).
    private var didAttemptNowPlayingRestore = false

    /// Bumped after playback prepare when a transcript file exists — refreshes episode-row affordance.
    private(set) var transcriptAffordanceGeneration = 0
    /// Bumped when listener-visible episode history or replay availability changes.
    private(set) var episodeListRevision = 0
    private var replayPreparationGeneration = 0
    private(set) var replayPreparationEpisodeID: String?
    private(set) var replayReadyEpisodeID: String?

    /// Transcript sheet presentation (Slice 26). Non-nil when the sheet should show.
    var transcriptSheetEpisodeID: String? = nil
    /// Non-nil while the shared terminal-preparation recovery sheet is visible.
    var preparationIssueEpisodeID: String? = nil
    /// View model for the open transcript sheet (built on present).
    private(set) var transcriptSheetViewModel: TranscriptViewModel?
    /// Resume / open-time playhead frozen for the presentation (ADR-028 §4).
    private(set) var transcriptSheetOpenPlaybackPosition: TimeInterval = 0

    /// Live engine for follow-along when the open transcript is the now-playing episode.
    private var transcriptSheetIsArchived = false
    var transcriptSheetPlaybackEngine: PlaybackEngine? {
        guard !transcriptSheetIsArchived, let episodeID = transcriptSheetEpisodeID,
              episodeID == nowPlayingEpisodeID
        else { return nil }
        return engine
    }

    private let transcriptCache: TranscriptCache
    private let intervalCache: IntervalCache
    private let artifactStore: EpisodeAnalysisArtifactStore

    private(set) var nowPlayingEpisodeTitle: String = "Now playing"
    private(set) var nowPlayingPodcastTitle: String = ""
    /// Feed URL for the active now-playing episode (smart order / binge).
    private(set) var nowPlayingFeedURL: URL?

    /// Active binge context for smart autoplay (ADR-029).
    private var activeBingeFeedURL: URL?

    /// Explicit Observation dependency for Core Data, downloads, and WarmPlanner.
    private(set) var queuePresentationRevision = 0
    private(set) var episodeUndoMessage: String?
    private var episodeUndoAction: (() -> Void)?
    private var episodeUndoCommit: (() -> Void)?
    private var episodeUndoTask: Task<Void, Never>?
    private var readyPlayGeneration = 0
    @ObservationIgnored private var downloadStateHandlerID: UUID?

    private var dismissedActivityFailureIDs: Set<String> = []
    private var activeFeedRefreshCount = 0

    var backgroundActivity: BackgroundActivityPresentation? {
        _ = queuePresentationRevision
        let owned = warmPlanner?.ownedEpisodeIDs ?? []
        return BackgroundActivityResolver.resolve(
            foreground: foregroundPreparationJob,
            ownedJobs: (warmPlanner?.allJobs ?? []).filter { owned.contains($0.episodeID) },
            downloads: downloadManager.downloadingProgress.map { id, progress in
                ActivityDownload(episodeID: id, title: playbackEpisodeLookup(id: id)?.episode.title ?? "Episode", progress: progress)
            },
            isRefreshingFeeds: activeFeedRefreshCount > 0,
            dismissedFailureIDs: dismissedActivityFailureIDs
        )
    }

    func dismissBackgroundActivityIssue() {
        if let id = backgroundActivity?.failureID { dismissedActivityFailureIDs.insert(id) }
    }

    /// Shared snapshot for the Queue tab.
    var queuePresentation: QueuePresentation {
        _ = queuePresentationRevision
        let plan = upcomingPlaybackPlan()
        let candidateIDs = Set(plan.manualEpisodeIDs).union(plan.autoplay.map(\.episodeID))
        var metadata: [String: QueueEpisodeMetadata] = [:]
        var availability: [String: EpisodeAvailability] = [:]
        for id in candidateIDs {
            if let entry = queuedHistoryEntry(id) {
                metadata[id] = QueueEpisodeMetadata(episodeID: id, title: entry.episode.title,
                    podcastTitle: entry.showTitle, publicationDate: entry.episode.pubDate, isPlayed: true)
                if let episode = historySource(entry.id) {
                    availability[id] = episodeAvailability(for: id, lookup: (episode, entry.showTitle, entry.id.feedURL))
                }
                continue
            }
            guard let lookup = playbackEpisodeLookup(id: id) else { continue }
            metadata[id] = QueueEpisodeMetadata(
                episodeID: id,
                title: lookup.episode.title,
                podcastTitle: lookup.podcastTitle,
                publicationDate: lookup.episode.pubDate,
                isPlayed: resumeStore.isPlayed(id)
            )
            availability[id] = episodeAvailability(for: id, lookup: lookup)
        }
        return QueuePresentationBuilder.build(QueuePresentationInput(
            manualQueueIDs: plan.manualEpisodeIDs,
            autoplay: plan.autoplay,
            isSmartAutoplayEnabled: settingsStore.smartAutoplayEnabled,
            metadataByEpisodeID: metadata,
            availabilityByEpisodeID: availability
        ))
    }

    private func episodeAvailability(
        for episodeID: String,
        lookup: (episode: Episode, podcastTitle: String, feedURL: URL)
    ) -> EpisodeAvailability {
        let foreground = foregroundPreparationJob?.episodeID == episodeID
            ? foregroundPreparationJob
            : nil
        return EpisodeAvailabilityResolver.resolve(EpisodeAvailabilityInput(
            downloadState: downloadManager.state(for: episodeID),
            hasVerifiedLocalFile: downloadManager.verifiedLocalFileURL(for: episodeID) != nil,
            isAnalysisReady: warmPlanner?.isAnalysisReady(episodeID: episodeID, feedURL: lookup.feedURL) ?? false,
            durableJob: warmPlanner?.job(for: episodeID),
            foregroundJob: foreground,
            hasActiveWorkOwner: warmPlanner?.hasExplicitPreparation(episodeID: episodeID) == true
                || warmPlanner?.hasAutomaticPreparation(episodeID: episodeID) == true
                || replayPreparationEpisodeID == episodeID,
            requiresFreshPreparation: replayPreparationEpisodeID == episodeID
                && warmPlanner?.job(for: episodeID)?.stage != .ready
        ))
    }
    /// The now-playing analysis uses the same listener-facing state as warm jobs.
    private(set) var foregroundPreparationJob: AnalysisJob?

    var presentedPreparationIssue: PreparationIssue? {
        guard let episodeID = preparationIssueEpisodeID,
              let lookup = playbackEpisodeLookup(id: episodeID)
        else { return nil }
        let job = foregroundPreparationJob?.episodeID == episodeID
            ? foregroundPreparationJob
            : warmPlanner?.job(for: episodeID)
        guard let reason = job?.resolvedFailureReason else { return nil }
        return PreparationIssue(
            episodeID: episodeID,
            episodeTitle: lookup.episode.title,
            reason: reason,
            hasVerifiedLocalAudio: downloadManager.verifiedLocalFileURL(for: episodeID) != nil,
            downloadDiagnostic: downloadManager.lastFailureDiagnostic(for: episodeID)
        )
    }

    /// True while waiting on analysis before auto-advancing (rare miss path).
    private(set) var isPreparingNextEpisode = false
    private(set) var preparingNextAnnouncement: String?

    @ObservationIgnored private var warmPlanner: WarmPlanner?
    private var didStartPreparationForCurrentSession = false

    init(
        persistence: PersistenceController,
        remoteCommands: RemoteCommandCoordinator,
        audioSessionManager: (any AudioSessionManaging)? = nil,
        episodeAnalyzer: (any EpisodeAnalyzing)? = nil,
        settingsStore: SettingsStore? = nil,
        fixtureLibraryModeForTesting: Bool? = nil,
        downloadManager: DownloadManager? = nil,
        transcriptCache: TranscriptCache = .applicationSupport,
        intervalCache: IntervalCache = .applicationSupport,
        artifactStore: EpisodeAnalysisArtifactStore = .applicationSupport,
        analysisJobStore: AnalysisJobStore = AnalysisJobStore(),
        preparationPreferencesStore: EpisodePreparationPreferencesStore = EpisodePreparationPreferencesStore(),
        feedRefreshCoordinator: FeedRefreshCoordinator? = nil
    ) {
        self.persistence = persistence
        self.remoteCommands = remoteCommands
        self.audioSessionManager = audioSessionManager ?? AudioSessionManager()
        self.fixtureLibraryModeForTesting = fixtureLibraryModeForTesting
        self.settingsStore = settingsStore ?? SettingsStore()
        self.transcriptCache = transcriptCache
        self.intervalCache = intervalCache
        self.artifactStore = artifactStore
        let resolvedAnalyzer = episodeAnalyzer
            ?? Self.makeDefaultAnalyzer(fixtureLibraryMode: fixtureLibraryModeForTesting)
        self.episodeAnalyzer = resolvedAnalyzer
        self.serialEpisodeAnalyzer = SerialEpisodeAnalyzer(resolvedAnalyzer)
        self.analysisProgressRelay = AnalysisProgressRelay.install(on: resolvedAnalyzer)

        let context = persistence.viewContext
        podcastStore = PodcastStore(context: context, retaining: persistence)
        self.feedRefreshCoordinator = feedRefreshCoordinator ?? FeedRefreshCoordinator(store: podcastStore)
        queueStore = QueueStore(context: context)
        resumeStore = ResumePositionStore(context: context)
        nowPlayingSessionStore = NowPlayingSessionStore(context: context)
        listeningHistory = ListeningHistoryStore(context: context)
        cleaningStore = CleaningToggleStore(context: context)
        try? cleaningStore.migrateAllChannelsCleaningAndUnrelatedOnIfNeeded()
        if let downloadManager {
            self.downloadManager = downloadManager
        } else {
            let downloadStateStore = DownloadStateStore(context: context)
            self.downloadManager = DownloadManager(
                downloadsDirectory: DownloadPaths.productionDownloadsDirectory,
                stateStore: InMemoryDownloadStateStore(backing: downloadStateStore)
            )
        }
        do { try listeningHistory.importPlayedEpisodes() }
        catch {
            context.rollback()
            PlaybackDiagnostics.error("Listening history import failed")
        }
        historyEntries = listeningHistory.entries()
        CarPlayDependencies.register(self)

        warmPlanner = WarmPlanner(
            downloadManager: self.downloadManager,
            analyzer: serialEpisodeAnalyzer,
            settingsStore: self.settingsStore,
            intervalCache: intervalCache,
            cleaningStore: cleaningStore,
            podcastStore: podcastStore,
            jobStore: analysisJobStore,
            preferencesStore: preparationPreferencesStore
        )
        warmPlanner?.historyLookup = { [weak self] id in
            guard let self else { return nil }
            if let feed = self.queueStore.entry(for: id)?.replayFeedURL,
               self.historySource(.init(feedURL: feed, episodeID: id)) == nil { return nil }
            return self.playbackEpisodeLookup(id: id)
        }
        warmPlanner?.beforeReplacingAudio = { [weak self] episodeID, feedURL in
            guard let self else { return }
            let key = ListeningHistoryEntry.ID(feedURL: feedURL, episodeID: episodeID)
            guard self.listeningHistory.entry(for: key) != nil, self.historySource(key) != nil else { return }
            try self.archiveTranscript(episodeID: episodeID, feedURL: feedURL)
            self.purgeReplayAnalysis(episodeID: episodeID)
        }
        warmPlanner?.onJobsChanged = { [weak self] in self?.handlePreparationJobsChanged() }
        if !isFixtureLibraryMode {
            let currentID = nowPlayingSessionStore.activeEpisodeID()
            warmPlanner?.reaim(currentEpisodeID: currentID, playbackPlan: upcomingPlaybackPlan(currentEpisodeID: currentID))
        }
        warmPlanner?.reconcilePersistedJobs(requestedEpisodeIDs: warmPlanner?.ownedEpisodeIDs ?? [])
        downloadStateHandlerID = self.downloadManager.addStateChangeHandler { [weak self] in
            self?.refreshQueuePresentation()
            self?.episodeListRevision &+= 1
        }

        transcriptBackfillObserver = NotificationCenter.default.addObserver(
            forName: .podwashTranscriptBackfillDidStore,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.transcriptAffordanceGeneration += 1
                self?.episodeListRevision &+= 1
            }
        }
        skipPresetObserver = NotificationCenter.default.addObserver(
            forName: .podwashSkipPresetDidChange,
            object: self.settingsStore,
            queue: .main
        ) { [weak self] _ in
            Task { @MainActor [weak self] in
                guard let self else { return }
                self.warmPlanner?.refreshForSettingsChange()
                if let context = self.activePlaybackContext {
                    self.restoreCachedPlaybackAnalysis(
                        episode: context.episode,
                        feedURL: context.feedURL,
                        audioURL: context.sourceURL
                    )
                }
            }
        }
        // Catalog and paused playback have already been restored by RootView
        // before this detached refresh starts; it never blocks first paint.
        // Fixture launches must not start automatic refresh or speculative
        // preparation. They own their catalog/download state explicitly, and
        // background activity would make UI assertions order-dependent.
        if !isFixtureLibraryMode {
            Task { [weak self] in await self?.refreshFeedsIfNeeded() }
        }
        removeStalePlayedDownloads()
    }

    func refreshFeedsIfNeeded() async {
        await refreshAllFeeds(force: false)
    }

    func refreshAllFeeds() async {
        await refreshAllFeeds(force: true)
    }

    private func refreshAllFeeds(force: Bool) async {
        activeFeedRefreshCount += 1
        defer { activeFeedRefreshCount -= 1 }
        feedRefreshState = .refreshing
        let summary = FeedRefreshSummary(await feedRefreshCoordinator.refreshAll(force: force))
        feedRefreshState = summary.failed > 0 ? .partialFailure(summary) : .complete(summary)
        episodeListRevision &+= 1
        scheduleWarmForComingUp()
        removeStalePlayedDownloads()
    }

    func refreshFeed(_ feedURL: URL, force: Bool = false) async {
        activeFeedRefreshCount += 1
        defer { activeFeedRefreshCount -= 1 }
        feedRefreshState = .refreshing
        let result = await feedRefreshCoordinator.refresh(feedURL: feedURL, force: force)
        let summary = FeedRefreshSummary([feedURL: result])
        feedRefreshState = result == .failed ? .partialFailure(summary) : .complete(summary)
        episodeListRevision &+= 1
        scheduleWarmForComingUp()
        removeStalePlayedDownloads()
    }

    func sceneDidBecomeActive() async {
        // Fixture catalogs are already seeded. A scene activation must not
        // refresh them and acquire speculative owners behind a first-download test.
        guard !isFixtureLibraryMode else { return }
        await refreshFeedsIfNeeded()
    }

    /// Factory used when `episodeAnalyzer` init arg is nil (AC2 / production).
    static func makeDefaultAnalyzer(
        fixtureLibraryMode: Bool? = nil
    ) -> any EpisodeAnalyzing {
        ProductionAnalyzerFactory.makeAnalyzer(
            fixtureLibraryMode: fixtureLibraryMode
        )
    }

    // Avoid MainActor/TaskLocal deinit crash under SWIFT_DEFAULT_ACTOR_ISOLATION.
    nonisolated deinit {
        if let downloadStateHandlerID {
            let manager = downloadManager
            DispatchQueue.main.async { manager.removeStateChangeHandler(downloadStateHandlerID) }
        }
        if let transcriptBackfillObserver {
            NotificationCenter.default.removeObserver(transcriptBackfillObserver)
        }
        if let skipPresetObserver {
            NotificationCenter.default.removeObserver(skipPresetObserver)
        }
    }

    var carPlayEpisodePlayer: (any EpisodePlaying)? { self }

    /// Player chrome no longer publishes in-flight / bucket segment colors (ADR-030).
    /// Always `nil` so AC4/AC5 can assert no `ready/processing/pending` paint path.
    var miniPlayerTimelineColors: [TimelineSegmentColor]? { nil }

    /// Full-player timeline colors — same nil contract as mini (ADR-030).
    var fullPlayerTimelineColors: [TimelineSegmentColor]? { nil }

    /// Completed analysis adds ad/mute paint; cleaning-off playback remains unannotated.
    var isPlayerSeekBarAnalysisComplete: Bool {
        guard let snapshot = playbackAnalysisSnapshot else { return false }
        return snapshot.processedEnd >= snapshot.episodeDuration
    }

    var canShowPlayerSeekBar: Bool { playbackReadiness == .ready }

    /// Episode duration for seek bar math — prefers analysis snapshot (120 s fixture) over asset.
    var superSeekDuration: Double {
        if let snapshot = playbackAnalysisSnapshot, snapshot.episodeDuration > 0 {
            return snapshot.episodeDuration
        }
        return engine?.duration ?? 0
    }

    func seekReadyPlayback(to seconds: Double) {
        PodWashAnalytics.action("Playback.seek")
        applyStagedRefreshIfNeeded()
        let duration = engine?.duration ?? seconds
        engine?.seek(to: min(max(0, seconds), duration))
        // Seek-while-paused must still land in ResumePositionStore (ADR-027 flush budget).
        if engine?.isPlaying != true {
            flushPlaybackPosition()
        }
    }

    func seek(by delta: Double) {
        // Prefer the engine's observable clock — AVPlayer may still report 0/NaN while
        // the item loads, which would wipe a paused restore / pinned seek target.
        let current = engine?.currentTime ?? 0
        seekReadyPlayback(to: current + delta)
    }

    /// Library / detail entry: resolve audio, prepare engine + coordinators, show mini-player paused.
    /// Playback starts when the user taps `miniPlayerPlayPause` (AC4).
    /// Synchronous when a playable URL is already available; download-before-play defers
    /// the session until a local file exists when channel cleaning is on (task-012).
    func playEpisode(_ episode: Episode, podcastTitle: String, feedURL: URL? = nil) {
        readyPlayGeneration &+= 1
        queueCoordinator?.cancelPendingAdvance()
        PodWashAnalytics.episodePlaybackChanged(
            "started",
            episodeTitle: episode.title,
            podcastTitle: podcastTitle
        )
        PlaybackDiagnostics.logEpisodeTap(episodeID: episode.id, title: episode.title)

        if nowPlayingEpisodeID == episode.id, isPreparingPlayback {
            PlaybackDiagnostics.info(
                "playEpisode ignored — already preparing episodeID=\(episode.id)"
            )
            return
        }
        let localCandidate = resolvedLocalFileURL(for: episode.id)
        let remoteCandidate = episode.audioURL
        // Non-row autoplay/restoration callers may stream only with cleaning off.
        // Explicit row commands use the strictly local Ready handler.
        guard localCandidate != nil || !cleaningApplies(for: episode, feedURL: feedURL)
            || isFixtureLibraryMode else { return }
        guard let audioURL = resolveAudioURL(for: episode) else {
            PlaybackDiagnostics.logAudioURLResolution(
                episodeID: episode.id,
                localURL: localCandidate,
                remoteURL: remoteCandidate,
                chosen: nil
            )
            PlaybackDiagnostics.error(
                "playEpisode aborted — no playable URL episodeID=\(episode.id) "
                    + "downloadState=\(downloadStateLabel(for: episode.id))"
            )
            return
        }

        beginPlaybackSession(
            episode: episode,
            podcastTitle: podcastTitle,
            feedURL: feedURL,
            audioURL: audioURL,
            localCandidate: localCandidate,
            remoteCandidate: remoteCandidate
        )
    }

    private func beginPlaybackSession(
        episode: Episode,
        podcastTitle: String,
        feedURL: URL?,
        audioURL: URL,
        localCandidate: URL?,
        remoteCandidate: URL?,
        startAnalysis: Bool = true,
        preparedEngine: PlaybackEngine? = nil,
        preparedCoordinator: PlaybackCoordinator? = nil,
        continuingRun: String? = nil,
        flushPreviousPosition: Bool = true
    ) {
        analysisRecoveryState = .notNeeded
        restoredAnalysisContext = nil
        stagedRefreshIntervals = nil
        PlaybackDiagnostics.logAudioURLResolution(
            episodeID: episode.id,
            localURL: localCandidate,
            remoteURL: remoteCandidate,
            chosen: audioURL
        )

        invalidatePlaybackPreparation()
        clearPlaybackAnalysisProgress()

        // Tear down the prior session before installing a new engine. LibraryEpisodePlayer
        // holds PlaybackEngine strongly; releasing it from nonisolated deinit while the
        // @Observable engine property is still being replaced SIGABRTs (NowPlayingSession).
        if flushPreviousPosition { flushPlaybackPosition() }
        engine?.onPlaybackEnded = nil
        if let engine {
            audioSessionManager.unbind(engine)
        }
        engine?.pause()
        engine?.onUnrelatedContentSkip = nil
        engine?.onSeekCompleted = nil
        remoteCommands.bind(nil)
        playbackCoordinator = nil
        queueCoordinator = nil
        episodePlayer = nil
        engine = nil

        let newEngine = preparedEngine ?? PlaybackEngine(
            url: audioURL,
            title: episode.title,
            artist: podcastTitle,
            audioSessionConfigurator: audioSessionManager
        )
        let coordinator = preparedCoordinator ?? PlaybackCoordinator(
            pipeline: serialEpisodeAnalyzer,
            engine: newEngine,
            settingsStore: settingsStore
        )

        let player = LibraryEpisodePlayer(engine: newEngine)
        // Use AppShellModel as EpisodePlaying so auto-advance loads a full cleaned session.
        let queue = QueueCoordinator(
            queue: queueStore,
            player: self,
            resume: resumeStore,
            sessionStore: nowPlayingSessionStore
        )
        queue.bindCurrentEpisode(episode.id)
        queue.resolveNext = { [weak self] endedID, manualIDs in
            self?.resolveUpcomingAdvance(endedEpisodeID: endedID, manualQueueIDs: manualIDs) ?? .none
        }
        queue.onReplayAdvance = { [weak self] entry in
            self?.stageLocalPlayback(entry.episodeID, context: .history, mode: .prepared, queuedReplay: entry)
        }
        queue.onAdvanceWaiting = { [weak self] title in
            guard let self else { return }
            self.isPreparingNextEpisode = true
            self.preparingNextAnnouncement = "Preparing \(title)"
        }
        queue.onEpisodeMarkedPlayed = { [weak self] episodeID in
            self?.handleEpisodeMarkedPlayed(episodeID)
        }

        playbackRunID = continuingRun ?? UUID().uuidString
        playbackRunEnded = false
        newEngine.onPlaybackEnded = { [weak self, weak newEngine] in
            guard let self, let newEngine, self.engine === newEngine else { return }
            self.handleEnginePlaybackEnded()
        }
        newEngine.onSystemPause = { [weak self] in
            self?.flushPlaybackPosition()
        }
        newEngine.onMediaServicesReset = { [weak self] in
            self?.recoverFromMediaServicesReset()
        }

        engine = newEngine
        playbackCoordinator = coordinator
        episodePlayer = player
        queueCoordinator = queue
        remoteCommands.bind(newEngine)
        audioSessionManager.bind(newEngine)

        nowPlayingEpisodeID = episode.id
        nowPlayingEpisodeTitle = episode.title
        nowPlayingPodcastTitle = podcastTitle
        nowPlayingFeedURL = feedURL
        activePlaybackContext = ActivePlaybackContext(
            episode: episode,
            podcastTitle: podcastTitle,
            feedURL: feedURL,
            sourceURL: audioURL,
            localCandidate: localCandidate,
            remoteCandidate: remoteCandidate
        )
        isMiniPlayerVisible = true
        refreshQueuePresentation()
        try? nowPlayingSessionStore.setPlaybackRun(episodeID: episode.id, feedURL: feedURL, runID: playbackRunID)
        if let feedURL {
            try? podcastStore.touchLastHeard(feedURL: feedURL)
            if podcastStore.isBinge(feedURL: feedURL) {
                activeBingeFeedURL = feedURL
            } else if activeBingeFeedURL == feedURL {
                activeBingeFeedURL = nil
            }
        }
        // A new session waits for its first Play action before beginning background
        // preparation. A restored session is handled separately after its durable
        // playback state has been rebuilt.
        didStartPreparationForCurrentSession = false
        PlaybackDiagnostics.info(
            "playEpisode session ready episodeID=\(episode.id) miniPlayer=visible paused=true"
        )
        // Leave paused so AC4's play-button tap yields "playing".

        let resumePosition = resumeStore.position(for: episode.id)
        if resumePosition > 0, startAnalysis {
            engine?.restorePausedPosition(resumePosition)
        }

        // Cold-start restore must stay paused without kicking prepare → play races (ADR-027).
        if !startAnalysis {
            PlaybackDiagnostics.info("playEpisode skip prepare — restore path")
            playbackReadiness = .ready
            return
        }

        // Fixture Library play skips analysis even when cleaning is on (AC8),
        // except when a player-timeline / progressive / mute-marker UITest fixture is active.
        if isFixtureLibraryMode,
           !FixtureLibraryAnalysisTimeline.isEnabled,
           !FixtureTranscript.isNoCacheEnabled,
           !FixtureMuteMarkers.isAnyEnabled,
           !FixturePrerollAdBands.isAnyEnabled {
            PlaybackDiagnostics.info("playEpisode skip prepare — fixture library mode")
            playbackReadiness = .ready
            newEngine.play()
            return
        }

        let cleaningApplies = cleaningApplies(for: episode, feedURL: feedURL)
        let isLocalFile = isLocalFileURL(audioURL)
        guard cleaningApplies, isLocalFile else {
            PlaybackDiagnostics.info(
                "playEpisode skip prepare cleaning=\(cleaningApplies) localFile=\(isLocalFile)"
            )
            playbackReadiness = .ready
            newEngine.play()
            return
        }

        let targetWords = settingsStore.activeNormalizedTargetSet()
        let action = settingsStore.censorAction()
        let channelUnrelated = channelUnrelatedContentEnabled(forFeedURL: feedURL)
        let unrelated = UnrelatedContentOptions(
            enabled: channelUnrelated
                && (settingsStore.unrelatedContentEnabled || cleaningApplies),
            action: settingsStore.unrelatedCensorAction(),
            preset: settingsStore.skipPreset
        )
        let injected = injectedTranscriptForTesting
            ?? (FixtureTranscript.isNoCacheEnabled ? FixtureTranscript.makeTranscript() : nil)

        playbackReadiness = .preparing
        let requestID = playbackPreparationRequestID
        foregroundPreparationJob = AnalysisJob(
            episodeID: episode.id,
            title: episode.title,
            stage: .transcribing,
            estimate: AnalysisJobEstimate(secondsRemaining: nil, progress: nil),
            updatedAt: Date(),
            retryAfter: nil,
            detail: nil
        )
        PlaybackDiagnostics.logPreparePlaybackStart(
            episodeID: episode.id,
            cleaning: cleaningApplies,
            localFile: isLocalFile
        )
        playbackPreparationTask = Task { @MainActor [weak self, weak coordinator] in
            guard let self, let coordinator, self.isCurrentPlaybackPreparation(requestID, episodeID: episode.id) else { return }
            let cloudObserverID: UUID?
            if let pipeline = self.episodeAnalyzer as? AnalysisPipeline {
                cloudObserverID = pipeline.addCloudAdDetectionObserver(started: { [weak self] in
                    Task { @MainActor in
                        guard let self, self.isCurrentPlaybackPreparation(requestID, episodeID: episode.id) else { return }
                        self.updateForegroundPreparation(
                            episodeID: episode.id,
                            stage: .checkingAds
                        )
                    }
                }, finished: { [weak self] outcome in
                    Task { @MainActor in
                        guard case let .failed(category) = outcome else { return }
                        guard let self, self.isCurrentPlaybackPreparation(requestID, episodeID: episode.id) else { return }
                        self.updateForegroundPreparation(
                            episodeID: episode.id,
                            stage: Self.isRetryableCloudFailure(category) ? .adCheckDelayed : .needsAttention,
                            detail: Self.foregroundDetail(for: category),
                            cloudFailure: category,
                            failureReason: Self.isRetryableCloudFailure(category) ? nil : .cloud(category)
                        )
                    }
                })
            } else {
                cloudObserverID = nil
            }
            defer {
                if let cloudObserverID, let pipeline = self.episodeAnalyzer as? AnalysisPipeline {
                    pipeline.removeCloudAdDetectionObserver(cloudObserverID)
                }
            }
            defer {
                if self.isCurrentPlaybackPreparation(requestID, episodeID: episode.id) {
                    self.playbackPreparationTask = nil
                    self.isPreparingNextEpisode = false
                    self.preparingNextAnnouncement = nil
                }
                if self.transcriptExists(for: episode.id) {
                    self.transcriptAffordanceGeneration += 1
                }
            }
            do {
                try await coordinator.preparePlayback(
                    episode: EpisodeIdentity(id: episode.id),
                    audioURL: audioURL,
                    targetWords: targetWords,
                    action: action,
                    unrelatedContent: unrelated,
                    injectedTranscript: injected,
                    segmentationContext: SegmentationContext(
                        showTitle: podcastTitle,
                        showDescription: feedURL.flatMap { podcastStore.feedDescription(feedURL: $0) } ?? "",
                        episodeTitle: episode.title,
                        episodeDescription: episode.showNotes ?? ""
                    )
                )
                guard self.isCurrentPlaybackPreparation(requestID, episodeID: episode.id), !Task.isCancelled else { return }
                let (playbackIntervals, analysisUnion) = self.reconcilePlaybackIntervals(
                    profanityAction: action,
                    unrelatedContent: unrelated,
                    pipelineIntervals: coordinator.cachedIntervals,
                    analysisUnion: coordinator.lastAnalysisUnion
                )
                if playbackIntervals != coordinator.cachedIntervals {
                    await coordinator.applyReconciledIntervals(
                        playbackIntervals,
                        profanityAction: action,
                        unrelatedContent: unrelated
                    )
                }
                if let pipeline = self.episodeAnalyzer as? AnalysisPipeline,
                   case let .failed(category)? = pipeline.lastCloudAdDetectionOutcome {
                    self.playbackReadiness = .failed
                    self.updateForegroundPreparation(
                        episodeID: episode.id,
                        stage: Self.isRetryableCloudFailure(category) ? .adCheckDelayed : .needsAttention,
                        detail: Self.foregroundDetail(for: category),
                        cloudFailure: category,
                        failureReason: Self.isRetryableCloudFailure(category) ? nil : .cloud(category)
                    )
                    return
                }
                PlaybackDiagnostics.logPreparePlaybackEnd(
                    episodeID: episode.id,
                    intervals: playbackIntervals,
                    union: analysisUnion,
                    error: nil
                )
                await self.publishTerminalPlaybackAnalysisSnapshot(
                    intervals: playbackIntervals,
                    analysisUnion: analysisUnion,
                    unrelatedContent: unrelated,
                    audioURL: audioURL
                )
                if !self.settingsStore.canUseCloudTranscriptProcessing {
                    self.updateForegroundPreparation(
                        episodeID: episode.id,
                        stage: .ready,
                        detail: "Ad checks are off"
                    )
                } else if let pipeline = self.episodeAnalyzer as? AnalysisPipeline,
                   case let .failed(category)? = pipeline.lastCloudAdDetectionOutcome {
                    self.updateForegroundPreparation(
                        episodeID: episode.id,
                        stage: Self.isRetryableCloudFailure(category) ? .adCheckDelayed : .needsAttention,
                        detail: Self.foregroundDetail(for: category),
                        cloudFailure: category,
                        failureReason: Self.isRetryableCloudFailure(category) ? nil : .cloud(category)
                    )
                } else {
                    self.updateForegroundPreparation(episodeID: episode.id, stage: .ready)
                }
                self.playbackReadiness = .ready
                self.engine?.play()
                self.startQueuePreparationIfNeeded()
            } catch {
                guard self.isCurrentPlaybackPreparation(requestID, episodeID: episode.id), !Task.isCancelled else { return }
                PlaybackDiagnostics.logPreparePlaybackEnd(
                    episodeID: episode.id,
                    intervals: coordinator.cachedIntervals,
                    union: coordinator.lastAnalysisUnion,
                    error: error
                )
                PlaybackDiagnostics.error(
                    "Analysis did not finish — playback remains blocked until preparation succeeds."
                )
                self.playbackReadiness = .failed
                if let pipeline = self.episodeAnalyzer as? AnalysisPipeline,
                   case let .failed(category)? = pipeline.lastCloudAdDetectionOutcome {
                    self.updateForegroundPreparation(
                        episodeID: episode.id,
                        stage: Self.isRetryableCloudFailure(category) ? .adCheckDelayed : .needsAttention,
                        detail: Self.foregroundDetail(for: category),
                        cloudFailure: category,
                        failureReason: Self.isRetryableCloudFailure(category) ? nil : .cloud(category)
                    )
                } else {
                    self.updateForegroundPreparation(
                        episodeID: episode.id,
                        stage: .needsAttention,
                        detail: "Local preparation failed",
                        failureReason: .localPreparationFailed
                    )
                }
            }
        }
    }

    /// Accept the disclosure and resume the play request that triggered it.
    func enableCloudTranscriptProcessing() {
        settingsStore.cloudTranscriptProcessingConsentPrompted = true
        settingsStore.cloudTranscriptProcessingConsentGranted = true
        settingsStore.cloudTranscriptProcessingEnabled = true
        settingsStore.unrelatedContentEnabled = true
        isCloudTranscriptConsentPresented = false
        resumePendingPreparationConsent()
    }

    /// Continue the explicit preparation request with local-only cleaning.
    func declineCloudTranscriptProcessing() {
        settingsStore.cloudTranscriptProcessingConsentPrompted = true
        settingsStore.cloudTranscriptProcessingConsentGranted = false
        settingsStore.cloudTranscriptProcessingEnabled = false
        settingsStore.unrelatedContentEnabled = false
        isCloudTranscriptConsentPresented = false
        resumePendingPreparationConsent()
    }

    private func resumePendingPreparationConsent() {
        let download = pendingPreparationConsent
        pendingPreparationConsent = nil
        if let download {
            completePendingPreparationConsent(download)
        }
    }

    /// Shows first-use disclosure before a manual download. The deferred work is
    /// represented only by episode data, avoiding a stale table-controller callback.
    @discardableResult
    func requestCloudConsentBeforeDownload(for episode: Episode, forceReplay: Bool = false) -> Bool {
        guard !settingsStore.cloudTranscriptProcessingConsentPrompted,
              episode.audioURL != nil || downloadManager.verifiedLocalFileURL(for: episode.id) != nil
        else { return false }
        if pendingPreparationConsent != nil { return true }
        pendingPreparationConsent = PendingPreparationConsent(
            episodeID: episode.id,
            feedURL: playbackEpisodeLookup(id: episode.id)?.feedURL,
            kind: (forceReplay || resumeStore.isPlayed(episode.id)) ? .replay : .explicit
        )
        isCloudTranscriptConsentPresented = true
        return true
    }

    private func completePendingPreparationConsent(_ pending: PendingPreparationConsent) {
        guard let lookup = playbackEpisodeLookup(id: pending.episodeID),
              pending.feedURL == nil || pending.feedURL == lookup.feedURL else { return }
        if pending.kind == .replay {
            prepareReplay(episodeID: pending.episodeID)
            return
        }
        requestEpisodeDownload(pending.episodeID)
    }

    func toggleMiniPlayerPlayPause() {
        let willPlay = !(engine?.isPlaybackRequested ?? false)
        PlaybackDiagnostics.logMiniPlayerToggle(
            willPlay: willPlay,
            enginePresent: engine != nil
        )
        guard let engine else {
            PlaybackDiagnostics.warning("miniPlayer toggle ignored — engine nil")
            return
        }
        if engine.isPlaybackRequested {
            PodWashAnalytics.action("Playback.paused")
            engine.pause()
            flushPlaybackPosition()
        } else if analysisRecoveryState == .missingArtifacts {
            PodWashAnalytics.action("Playback.playRequested")
            startRestoredRecoveryIfNeeded()
        } else if analysisRecoveryState == .refreshAvailable {
            applyStagedRefreshIfNeeded()
            engine.play()
            startQueuePreparationIfNeeded()
            startRestoredRecoveryIfNeeded()
        } else if playbackReadiness == .preparing {
            PlaybackDiagnostics.info("miniPlayer play ignored — preparation is active")
        } else if playbackReadiness == .failed {
            PlaybackDiagnostics.info("miniPlayer play ignored — preparation needs attention")
        } else {
            PodWashAnalytics.action("Playback.playRequested")
            applyStagedRefreshIfNeeded()
            engine.play()
            startQueuePreparationIfNeeded()
        }
    }

    /// Starts playback only after the terminal preparation state is ready.
    func startPlaybackWhenReady() {
        guard playbackReadiness == .ready else {
            PlaybackDiagnostics.info("playback blocked — preparation is not ready")
            return
        }
        engine?.play()
        startQueuePreparationIfNeeded()
    }

    func expandFullPlayer() {
        guard engine != nil else { return }
        PodWashAnalytics.action("Playback.playerExpanded")
        isFullPlayerPresented = true
    }

    /// Affordance gate — complete transcript file on disk (ADR-022).
    func transcriptExists(for episodeID: String) -> Bool {
        transcriptCache.exists(episodeID: episodeID)
    }

    /// Channel-row cleaning summary from IntervalCache hit (ADR-025). Nil on miss.
    func cleaningSummary(for episodeID: String) -> EpisodeCleaningSummary? {
        let targetWords = settingsStore.activeNormalizedTargetSet()
        guard intervalCache.isAnalysisCompleted(episodeID: episodeID, targetWords: targetWords, preset: settingsStore.skipPreset),
              let intervals = intervalCache.load(
                  episodeID: episodeID,
                  targetWords: targetWords,
                  preset: settingsStore.skipPreset
              )
        else {
            return nil
        }
        return CleaningSummaryModel.summary(from: intervals)
    }

    /// Whether the now-playing episode has a cached transcript (full-player affordance).
    var nowPlayingTranscriptExists: Bool {
        // Observe generation so the full-player overlay refreshes after backfill
        // (disk `exists` alone is not an @Observable dependency).
        _ = transcriptAffordanceGeneration
        guard let episodeID = nowPlayingEpisodeID else { return false }
        return transcriptExists(for: episodeID)
    }

    /// Present the transcript sheet for an episode (row or full-player entry).
    func presentTranscript(for episodeID: String, archived: [TimedWord]? = nil) {
        guard let words = archived ?? transcriptCache.load(episodeID: episodeID), !words.isEmpty else {
            return
        }

        transcriptSheetIsArchived = archived != nil
        let intervals: [CensorInterval]
        if archived != nil {
            intervals = []
        } else if nowPlayingEpisodeID == episodeID {
            intervals = presentationIntervals(for: episodeID)
        } else if let fromDisk = intervalCache.load(
            episodeID: episodeID,
            targetWords: settingsStore.activeNormalizedTargetSet(),
            preset: settingsStore.skipPreset
        ) {
            intervals = fromDisk
        } else {
            intervals = []
        }

        // The resume store is only flushed at lifecycle boundaries. When this is
        // the episode currently playing, use the engine's live clock so opening
        // the transcript lands at the word being heard rather than an old save.
        let position: TimeInterval
        if archived != nil {
            position = 0
        } else if nowPlayingEpisodeID == episodeID, let engine {
            position = engine.currentTime
        } else {
            position = resumeStore.position(for: episodeID)
        }
        transcriptSheetViewModel = TranscriptViewModel.make(
            transcript: words,
            intervals: intervals,
            playbackPosition: position
        )
        transcriptSheetOpenPlaybackPosition = position
        transcriptSheetEpisodeID = episodeID
    }

    func presentTranscriptForNowPlaying() {
        guard let episodeID = nowPlayingEpisodeID else { return }
        presentTranscript(for: episodeID)
    }

    func dismissTranscript() {
        transcriptSheetEpisodeID = nil
        transcriptSheetIsArchived = false
        transcriptSheetViewModel = nil
        transcriptSheetOpenPlaybackPosition = 0
    }

    func stopAndDismissPlayer() {
        if preparationIssueEpisodeID == nowPlayingEpisodeID { dismissPreparationIssue() }
        readyPlayGeneration &+= 1
        invalidatePlaybackPreparation()
        flushPlaybackPosition()
        if let engine {
            audioSessionManager.unbind(engine)
            engine.clearNowPlayingInfo()
        }
        engine?.pause()
        engine?.onUnrelatedContentSkip = nil
        engine?.onSeekCompleted = nil
        remoteCommands.bind(nil)
        isFullPlayerPresented = false
        isMiniPlayerVisible = false
        // Drop coordinators before the player/engine so retain graphs unwind cleanly
        // (QueueCoordinator holds EpisodePlaying; LibraryEpisodePlayer holds engine).
        playbackCoordinator = nil
        queueCoordinator = nil
        // Clear the ObservationIgnored player first, then the @Observable engine, so
        // LibraryEpisodePlayer's nonisolated deinit does not race an Observable setter.
        episodePlayer = nil
        engine = nil
        nowPlayingEpisodeID = nil
        nowPlayingEpisodeTitle = "Now playing"
        nowPlayingPodcastTitle = ""
        nowPlayingFeedURL = nil
        activePlaybackContext = nil
        foregroundPreparationJob = nil
        warmPlanner?.cancel()
        clearPlaybackAnalysisProgress()
        // Durable session id is intentionally retained (ADR-027 intake).
    }

    /// Removes a subscription and every device-local artifact belonging to it.
    /// This is async because active URLSession downloads must settle before their
    /// Core Data episode rows are removed.
    func unsubscribe(feedURL: URL) async {
        guard !unsubscribingFeeds.contains(feedURL),
              let feed = podcastStore.subscription(forFeedURL: feedURL) else { return }
        unsubscribingFeeds.insert(feedURL)
        defer {
            unsubscribingFeeds.remove(feedURL)
            episodeListRevision &+= 1
        }
        let podcastTitle = feed.title
        let historical = historyEntries.filter { $0.id.feedURL == feedURL }
        let catalogIDs = Set(feed.episodes.map(\.id).filter { !$0.isEmpty })
        let episodeIDs = catalogIDs.union(historical.compactMap {
            guard podcastStore.episodeLookup(id: $0.episode.id) == nil,
                  listeningHistory.entries(episodeID: $0.episode.id).count == 1 else { return nil }
            return $0.episode.id
        })
        for entry in historical {
            try? transcriptCache.historyArchive.remove(episodeID: entry.id.accessibilityID)
        }
        if let id = replayPreparationEpisodeID, episodeIDs.contains(id) {
            replayPreparationEpisodeID = nil
            replayReadyEpisodeID = nil
        }
        if nowPlayingSessionStore.activeFeedURL() == feedURL {
            try? nowPlayingSessionStore.clear()
        }
        let episodeIDSet = episodeIDs
        if let pending = pendingPreparationConsent,
           pending.feedURL == feedURL || (pending.feedURL == nil && episodeIDSet.contains(pending.episodeID)) {
            pendingPreparationConsent = nil
            isCloudTranscriptConsentPresented = false
        }

        let isPlayingTarget = nowPlayingFeedURL.map { $0 == feedURL }
            ?? (nowPlayingEpisodeID.map(episodeIDSet.contains) == true)
        if isPlayingTarget {
            stopAndDismissPlayer()
            try? nowPlayingSessionStore.clear()
        }
        if transcriptSheetEpisodeID.map(episodeIDSet.contains) == true {
            dismissTranscript()
        }
        if preparationIssueEpisodeID.map(episodeIDSet.contains) == true {
            dismissPreparationIssue()
        }

        for episodeID in episodeIDs {
            try? queueStore.remove(episodeID)
            warmPlanner?.retireEpisode(episodeID: episodeID)
        }
        await warmPlanner?.quiesce()
        refreshQueuePresentation()

        for episodeID in episodeIDs {
            await discardAllLocalEpisodeData(episodeID: episodeID)
        }

        for id in episodeIDs.subtracting(catalogIDs) {
            try? resumeStore.clearDetachedEpisode(id)
        }
        _ = try? podcastStore.unsubscribe(feedURL: feedURL)
        PodWashAnalytics.subscriptionChanged("unsubscribed", podcastTitle: podcastTitle)
        scheduleWarmForComingUp()
        refreshQueuePresentation()
    }

    /// Removes only the audio download; a listener can still revisit the episode's
    /// transcript and prior preparation until they explicitly prepare a fresh replay.
    func removeDownloadedAudio(episodeID: String) {
        Task { [weak self] in
            guard let self else { return }
            await self.downloadManager.cancel(episodeID: episodeID)
            try? self.downloadManager.removeAudio(episodeID: episodeID)
            self.episodeListRevision &+= 1
            self.refreshQueuePresentation()
        }
    }

    private func purgeAnalysisArtifacts(episodeID: String) {
        if transcriptSheetEpisodeID == episodeID {
            dismissTranscript()
        }
        if preparationIssueEpisodeID == episodeID {
            dismissPreparationIssue()
        }
        try? transcriptCache.remove(episodeID: episodeID)
        try? intervalCache.remove(episodeID: episodeID)
        try? artifactStore.remove(episodeID: episodeID)
        transcriptAffordanceGeneration &+= 1
        episodeListRevision &+= 1
    }

    private func discardAllLocalEpisodeData(episodeID: String) async {
        await downloadManager.cancel(episodeID: episodeID)
        try? downloadManager.removeAudio(episodeID: episodeID)
        purgeAnalysisArtifacts(episodeID: episodeID)
    }

    func playedEpisodeActionState(for episodeID: String) -> PlayedEpisodeActionState {
        guard let lookup = playbackEpisodeLookup(id: episodeID) else {
            return .prepare(requiresDownload: true)
        }

        if replayPreparationEpisodeID == episodeID {
            if let job = warmPlanner?.job(for: episodeID) {
                switch job.stage {
                case .ready:
                    return .replayNow
                case .needsAttention:
                    return .failed("Preparation failed")
                case .queued, .downloading, .transcribing, .checkingAds, .adCheckDelayed:
                    return .preparing(EpisodeRowPresentationMapper.map(job).statusText)
                }
            }
            return .preparing("Waiting to prepare")
        }

        if let activeID = replayPreparationEpisodeID,
           let activeJob = warmPlanner?.job(for: activeID),
           activeJob.stage != .ready,
           activeJob.stage != .needsAttention {
            let title = playbackEpisodeLookup(id: activeID)?.episode.title ?? "another episode"
            return .blocked(activeEpisodeTitle: title)
        }

        if warmPlanner?.isReadyOffline(episodeID: episodeID, feedURL: lookup.feedURL) == true {
            return .replayNow
        }
        return .prepare(requiresDownload: downloadManager.localFileURL(for: episodeID) == nil)
    }

    func prepareReplay(episodeID: String) {
        guard (nowPlayingEpisodeID != episodeID || playbackRunEnded),
              let initialSource = playbackEpisodeLookup(id: episodeID) else { return }
        if replayPreparationEpisodeID == episodeID { return }
        if let activeID = replayPreparationEpisodeID,
           let activeJob = warmPlanner?.job(for: activeID),
           activeJob.stage != .ready,
           activeJob.stage != .needsAttention {
            return
        }

        if let retiredID = replayPreparationEpisodeID {
            warmPlanner?.removeJob(episodeID: retiredID)
        }
        if nowPlayingEpisodeID == episodeID { stopAndDismissPlayer() }
        replayPreparationGeneration &+= 1
        let generation = replayPreparationGeneration
        replayPreparationEpisodeID = episodeID
        replayReadyEpisodeID = nil
        // Quiesce the prior worker before replacing analysis for the replay.
        episodeListRevision &+= 1

        Task { [weak self] in
            guard let self else { return }
            await self.warmPlanner?.quiesce()
            guard self.replayPreparationEpisodeID == episodeID,
                  self.replayPreparationGeneration == generation else { return }
            await self.downloadManager.cancel(episodeID: episodeID)
            guard self.replayPreparationEpisodeID == episodeID,
                  self.replayPreparationGeneration == generation,
                  let source = self.playbackEpisodeLookup(id: episodeID),
                  source.feedURL == initialSource.feedURL else { return }
            do { try self.archiveTranscript(episodeID: episodeID, feedURL: source.feedURL) }
            catch {
                self.replayPreparationEpisodeID = nil
                self.episodeActionError = "Could not preserve the saved transcript. Please try again."
                self.episodeListRevision &+= 1
                self.scheduleWarmForComingUp()
                return
            }
            self.purgeReplayAnalysis(episodeID: episodeID)
            if self.downloadManager.localFileURL(for: episodeID) == nil {
                try? self.downloadManager.removeAudio(episodeID: episodeID)
            }
            self.warmPlanner?.removeJob(episodeID: episodeID)
            self.scheduleWarmForComingUp()
            self.refreshQueuePresentation()
        }
    }

    func retryReplayPreparation(episodeID: String) {
        guard replayPreparationEpisodeID == episodeID else { return }
        warmPlanner?.resetJobForRetry(episodeID: episodeID)
        replayReadyEpisodeID = nil
        episodeListRevision &+= 1
        scheduleWarmForComingUp()
    }

    func replayFromBeginning(episodeID: String) {
        guard playedEpisodeActionState(for: episodeID) == .replayNow else { return }
        playReadyEpisode(episodeID, context: .history)
    }

    /// Mini-player Next control: advances to the first episode in manual Up Next.
    /// The interrupted episode remains resumable instead of being dismissed from autoplay.
    func skipToNextUp() {
        guard let episodeID = nowPlayingEpisodeID else { return }
        playbackRunEnded = true
        PodWashAnalytics.action("Playback.skipToNext")
        let position = engine?.currentTime
        queueCoordinator?.handleSkipToNext(
            episodeID: episodeID,
            currentPosition: position
        )
    }

    func setBinge(_ enabled: Bool, feedURL: URL) {
        PodWashAnalytics.featureStateChanged("binge", isEnabled: enabled)
        try? podcastStore.setBinge(enabled, feedURL: feedURL)
        if !enabled, activeBingeFeedURL == feedURL {
            activeBingeFeedURL = nil
        }
        if enabled, nowPlayingFeedURL == feedURL {
            activeBingeFeedURL = feedURL
        }
        scheduleWarmForComingUp()
    }

    func isBinge(feedURL: URL) -> Bool {
        podcastStore.isBinge(feedURL: feedURL)
    }


    func playbackEpisodeLookup(id: String) -> (episode: Episode, podcastTitle: String, feedURL: URL)? {
        if let live = podcastStore.episodeLookup(id: id) {
            return unsubscribingFeeds.contains(live.feedURL) ? nil : live
        }
        let matches = listeningHistory.entries(episodeID: id)
        guard matches.count == 1, let entry = matches.first,
              !unsubscribingFeeds.contains(entry.id.feedURL),
              podcastStore.isSubscribed(feedURL: entry.id.feedURL) else { return nil }
        return (entry.episode, entry.showTitle, entry.id.feedURL)
    }

    func carPlayReplayEpisode(id: String, feedURL: URL) -> Episode? {
        historySource(.init(feedURL: feedURL, episodeID: id))
    }

    private func historySource(_ key: ListeningHistoryEntry.ID) -> Episode? {
        guard !unsubscribingFeeds.contains(key.feedURL),
              podcastStore.isSubscribed(feedURL: key.feedURL),
              let source = playbackEpisodeLookup(id: key.episodeID), source.feedURL == key.feedURL,
              listeningHistory.entries(episodeID: key.episodeID).allSatisfy({ $0.id == key })
        else { return nil }
        return source.episode
    }

    private func archiveTranscript(episodeID: String, feedURL: URL) throws {
        let key = ListeningHistoryEntry.ID(feedURL: feedURL, episodeID: episodeID)
        guard listeningHistory.entry(for: key) != nil, historySource(key) != nil,
              let words = transcriptCache.load(episodeID: episodeID), !words.isEmpty else { return }
        try transcriptCache.historyArchive.store(words, episodeID: key.accessibilityID)
    }

    private func purgeReplayAnalysis(episodeID: String) {
        try? transcriptCache.remove(episodeID: episodeID)
        try? intervalCache.remove(episodeID: episodeID)
        try? artifactStore.remove(episodeID: episodeID)
        transcriptAffordanceGeneration &+= 1
        episodeListRevision &+= 1
    }

    private func queuedHistoryEntry(_ id: String) -> ListeningHistoryEntry? {
        guard let feed = queueStore.entry(for: id)?.replayFeedURL else { return nil }
        let key = ListeningHistoryEntry.ID(feedURL: feed, episodeID: id)
        if let entry = listeningHistory.entry(for: key) { return entry }
        if let source = playbackEpisodeLookup(id: id), source.feedURL == feed {
            return .init(id: key, episode: source.episode, showTitle: source.podcastTitle, completedAt: nil)
        }
        let episode = Episode(id: id, title: "Episode unavailable", pubDate: .distantPast,
                              artworkURL: nil, showNotes: nil, audioURL: nil)
        return .init(id: key, episode: episode, showTitle: "", completedAt: nil)
    }

    func queueRowSnapshot(_ id: String) -> EpisodeRowSnapshot? {
        if let entry = queuedHistoryEntry(id) { return historyRowSnapshot(entry) }
        return playbackEpisodeLookup(id: id).map { episodeRowSnapshot($0.episode, context: .queue) }
    }

    func queueRowBindings(_ id: String) -> EpisodeRowBindings {
        guard let entry = queuedHistoryEntry(id) else { return episodeRowBindings(id, context: .queue) }
        let history = historyRowBindings(entry)
        var primary = history.primary
        primary.play = { [weak self] in
            guard let self, let queued = self.queueStore.entry(for: id), queued.replayFeedURL == entry.id.feedURL else { return }
            self.stageLocalPlayback(id, context: .queue, mode: .prepared, queuedReplay: queued)
        }
        return .init(primary: primary, perform: history.perform)
    }

    func historyRowSnapshot(_ entry: ListeningHistoryEntry) -> EpisodeRowSnapshot {
        _ = episodeListRevision
        _ = transcriptAffordanceGeneration
        let id = entry.episode.id
        let archive = transcriptCache.historyArchive.exists(episodeID: entry.id.accessibilityID)
        let resolved = historySource(entry.id)
        guard let episode = resolved,
              episode.audioURL != nil || downloadManager.verifiedLocalFileURL(for: id) != nil else {
            let status = !podcastStore.isSubscribed(feedURL: entry.id.feedURL)
                ? "Show unsubscribed" : resolved == nil ? "Episode unavailable" : "Audio unavailable"
            var menu: [EpisodeMenuAction] = []
            if archive || (resolved != nil && transcriptExists(for: id)) { menu.append(.transcript) }
            if queueStore.entry(for: id)?.replayFeedURL == entry.id.feedURL { menu.append(.removeFromUpNext) }
            return EpisodeRowSnapshot(episodeID: id, title: entry.episode.title,
                presentation: .init(status: .notDownloaded, statusText: status, symbolName: "info.circle",
                                    tint: .secondary, primaryControl: .waiting, accessibilityValue: status,
                                    failureReason: nil),
                context: .history(podcastTitle: entry.showTitle), cleaningSummary: nil,
                menu: menu)
        }
        let row = episodeRowSnapshot(episode, context: .history)
        var menu = row.menu.filter {
            $0 != .markPlayed && $0 != .removeDownload &&
            (nowPlayingEpisodeID != id || ($0 != .addToUpNext && $0 != .moveToTop))
        }
        if archive && !menu.contains(.transcript) { menu.append(.transcript) }
        let presentation: EpisodeRowPresentation
        if nowPlayingEpisodeID == id && !playbackRunEnded && row.presentation.primaryControl != .play {
            presentation = .init(status: .notDownloaded, statusText: "Currently playing",
                symbolName: "play.circle", tint: .secondary, primaryControl: .waiting,
                accessibilityValue: "Currently playing", failureReason: nil)
        } else {
            presentation = row.presentation
        }
        return .init(episodeID: id, title: entry.episode.title, presentation: presentation,
                     context: .history(podcastTitle: entry.showTitle), cleaningSummary: row.cleaningSummary,
                     menu: menu)
    }

    func historyRowBindings(_ entry: ListeningHistoryEntry) -> EpisodeRowBindings {
        let key = entry.id
        let id = key.episodeID
        return EpisodeRowBindings(primary: EpisodeRowActions(
            download: { [weak self] in
                guard let self, self.historySource(key) != nil else { return }
                self.requestEpisodeDownload(id, forceReplay: true)
            },
            prepare: { [weak self] in
                guard let self, self.historySource(key) != nil else { return }
                self.requestEpisodeDownload(id, forceReplay: true)
            },
            retry: { [weak self] in
                guard let self, self.historySource(key) != nil else { return }
                if self.replayPreparationEpisodeID == id { self.retryReplayPreparation(episodeID: id) }
                else { self.requestEpisodeDownload(id, forceReplay: true) }
            },
            play: { [weak self] in
                guard let self, self.historySource(key) != nil else { return }
                let queued = self.queueStore.entry(for: id)
                self.stageLocalPlayback(id, context: .history, mode: .prepared,
                                        queuedReplay: queued?.replayFeedURL == key.feedURL ? queued : nil)
            }), perform: { [weak self] action in
                guard let self, self.historyRowSnapshot(entry).menu.contains(action) else { return }
                if action == .transcript {
                    if self.historySource(key) != nil,
                       let words = self.transcriptCache.load(episodeID: id), !words.isEmpty {
                        self.presentTranscript(for: id)
                    } else if let words = self.transcriptCache.historyArchive.load(episodeID: key.accessibilityID) {
                        self.presentTranscript(for: id, archived: words)
                    } else {
                        try? self.transcriptCache.historyArchive.remove(episodeID: key.accessibilityID)
                        if self.historySource(key) != nil { try? self.transcriptCache.remove(episodeID: id) }
                        self.episodeActionError = "This transcript is no longer available."
                        self.episodeListRevision &+= 1
                    }
                } else if action == .removeFromUpNext,
                          self.queueStore.entry(for: id)?.replayFeedURL == key.feedURL {
                    let snapshot = self.removeFromUpNextWithUndo(episodeID: id)
                    self.offerEpisodeUndo("Removed from Up Next") { self.restoreQueueMutation(snapshot) }
                } else if action == .addToUpNext || action == .moveToTop {
                    self.addToUpNext(id, replayFeedURL: key.feedURL)
                } else if self.historySource(key) != nil {
                    if action == .playOriginalAudio || action == .playWithoutAdSkipping {
                        self.stageLocalPlayback(id, context: .history,
                            mode: action == .playOriginalAudio ? .original : .withoutAdSkipping)
                        return
                    }
                    self.episodeRowBindings(id, context: .history).perform(action)
                }
            })
    }

    private func handleEnginePlaybackEnded() {
        guard !playbackRunEnded, let episodeID = nowPlayingEpisodeID else { return }
        playbackRunEnded = true
        PodWashAnalytics.episodePlaybackChanged(
            "completed",
            episodeTitle: nowPlayingEpisodeTitle,
            podcastTitle: nowPlayingPodcastTitle
        )
        let duration = engine?.duration
        var saved = false
        if let active = activePlaybackContext, let feedURL = active.feedURL {
            do {
                guard try listeningHistory.recordCompletion(
                    episode: active.episode, feedURL: feedURL, showTitle: active.podcastTitle,
                    runID: playbackRunID, at: Date(), updateProgress: {
                        try resumeStore.stageCompletion(for: episodeID, duration: duration)
                    }
                ) else { return }
                saved = true
                historyEntries = listeningHistory.entries()
            } catch {
                PlaybackDiagnostics.error("Listening history completion could not be saved")
            }
        }
        episodeListRevision &+= 1
        queueCoordinator?.handlePlaybackEnded(episodeID: episodeID, duration: duration, completionSaved: saved)
    }

    private func handleEpisodeMarkedPlayed(_ episodeID: String) {
        removeDownloadedAudioAndPreparation(episodeID: episodeID)
    }

    /// Explicit row actions never change queue membership. The planner owns the
    /// serial download/analysis pipeline; this method only establishes intent.
    func episodeRowSnapshot(_ episode: Episode, context: EpisodePlayContext) -> EpisodeRowSnapshot {
        _ = episodeListRevision
        let lookup = playbackEpisodeLookup(id: episode.id)
        let availability = lookup.map { episodeAvailability(for: episode.id, lookup: $0) }
            ?? EpisodeAvailabilityResolver.resolve(EpisodeAvailabilityInput(
                downloadState: .notDownloaded, hasVerifiedLocalFile: false,
                isAnalysisReady: false, durableJob: nil, foregroundJob: nil))
        let played = resumeStore.isPlayed(episode.id)
        let menu = EpisodeMenuPolicy.actions(EpisodeMenuFacts(
            isQueued: queueStore.queueEpisodeIDs().contains(episode.id), isPlayed: played,
            hasLocalAudio: availability.hasLocalAudio,
            hasExplicitOwner: (replayPreparationEpisodeID == episode.id
                    && warmPlanner?.job(for: episode.id)?.stage != .ready
                    && warmPlanner?.job(for: episode.id)?.stage != .needsAttention)
                || warmPlanner?.hasExplicitPreparation(episodeID: episode.id) == true
                || warmPlanner?.hasAutomaticPreparation(episodeID: episode.id) == true,
            hasTranscript: transcriptExists(for: episode.id),
            hasLocalCleaning: intervalCache.loadRecord(episodeID: episode.id,
                targetWords: settingsStore.activeNormalizedTargetSet(),
                preset: settingsStore.skipPreset) != nil,
            readiness: availability.readiness,
            cloudFailure: warmPlanner?.job(for: episode.id)?.cloudFailure,
            protectsLocalAudio: nowPlayingEpisodeID == episode.id))
        return EpisodeRowSnapshot(episodeID: episode.id, title: episode.title,
            presentation: EpisodeRowPresentationMapper.map(availability),
            context: context == .queue ? .queue(podcastTitle: lookup?.podcastTitle ?? "Podcast")
                : .library(publicationDate: episode.pubDate, isPlayed: played),
            cleaningSummary: cleaningSummary(for: episode.id), menu: menu)
    }

    func episodeRowBindings(_ episodeID: String, context: EpisodePlayContext) -> EpisodeRowBindings {
        EpisodeRowBindings(primary: EpisodeRowActions(
            download: { [weak self] in self?.requestEpisodeDownload(episodeID) },
            prepare: { [weak self] in self?.prepareDownloadedEpisode(episodeID) },
            retry: { [weak self] in self?.retryEpisodePreparation(episodeID) },
            play: { [weak self] in
                guard let self else { return }
                if context == .queue, let entry = self.queueStore.entry(for: episodeID), entry.replayFeedURL != nil {
                    self.stageLocalPlayback(episodeID, context: context, mode: .prepared, queuedReplay: entry)
                } else {
                    self.playReadyEpisode(episodeID, context: context)
                }
            }),
            perform: { [weak self] action in
                guard let self, let episode = self.playbackEpisodeLookup(id: episodeID)?.episode,
                      self.episodeRowSnapshot(episode, context: context).menu.contains(action) else { return }
                switch action {
                case .addToUpNext: self.addToUpNext(episodeID)
                case .moveToTop: self.moveUpNextToTop(episodeID: episodeID)
                case .removeFromUpNext:
                    let snapshot = self.removeFromUpNextWithUndo(episodeID: episodeID)
                    self.offerEpisodeUndo("Removed from Up Next") { self.restoreQueueMutation(snapshot) }
                case .markPlayed:
                    let snapshot = self.markPlayedWithUndo(episodeID: episodeID)
                    self.offerEpisodeUndo("Marked as played", action: { self.restoreQueueMutation(snapshot) },
                                          commit: { self.commitQueueMutation(snapshot) })
                case .cancelDownload, .cancelPreparation: self.cancelEpisodePreparation(episodeID)
                case .retry: self.retryEpisodePreparation(episodeID)
                case .viewPreparationIssue: self.presentPreparationIssue(episodeID: episodeID)
                case .playWithoutAdSkipping: self.stageLocalPlayback(episodeID, context: context, mode: .withoutAdSkipping)
                case .playOriginalAudio: self.stageLocalPlayback(episodeID, context: context, mode: .original)
                case .transcript: self.presentTranscript(for: episodeID)
                case .removeDownload: self.removeEpisodeDownload(episodeID)
                }
            })
    }

    func offerEpisodeUndo(_ message: String, action: @escaping () -> Void,
                          commit: @escaping () -> Void = {}) {
        episodeUndoTask?.cancel()
        let previousCommit = episodeUndoCommit
        episodeUndoCommit = nil
        previousCommit?()
        episodeUndoMessage = message
        episodeUndoAction = action
        episodeUndoCommit = commit
        episodeUndoTask = Task { @MainActor [weak self] in
            try? await Task.sleep(for: .seconds(5))
            guard !Task.isCancelled, let self else { return }
            let commit = self.episodeUndoCommit
            self.episodeUndoMessage = nil
            self.episodeUndoAction = nil
            self.episodeUndoCommit = nil
            commit?()
        }
    }

    func undoEpisodeMutation() {
        episodeUndoTask?.cancel()
        let action = episodeUndoAction
        episodeUndoMessage = nil
        episodeUndoAction = nil
        episodeUndoCommit = nil
        action?()
    }

    func requestEpisodeDownload(_ episodeID: String, forceReplay: Bool = false) {
        guard let lookup = playbackEpisodeLookup(id: episodeID) else { return }
        if requestCloudConsentBeforeDownload(for: lookup.episode, forceReplay: forceReplay) { return }
        if forceReplay || resumeStore.isPlayed(episodeID) {
            prepareReplay(episodeID: episodeID)
            return
        }
        warmPlanner?.requestExplicitPreparation(episodeID: episodeID)
        refreshQueuePresentation()
        episodeListRevision &+= 1
    }

    func prepareDownloadedEpisode(_ episodeID: String) {
        guard downloadManager.localFileURL(for: episodeID) != nil else {
            requestEpisodeDownload(episodeID)
            return
        }
        requestEpisodeDownload(episodeID)
    }

    func retryEpisodePreparation(_ episodeID: String) {
        PodWashAnalytics.action("Preparation.retry")
        if replayPreparationEpisodeID == episodeID {
            retryReplayPreparation(episodeID: episodeID)
            return
        }
        if nowPlayingEpisodeID == episodeID, let context = activePlaybackContext {
            dismissPreparationIssue()
            invalidatePlaybackPreparation()
            beginPlaybackSession(
                episode: context.episode,
                podcastTitle: context.podcastTitle,
                feedURL: context.feedURL,
                audioURL: context.sourceURL,
                localCandidate: downloadManager.verifiedLocalFileURL(for: episodeID),
                remoteCandidate: context.remoteCandidate
            )
            return
        }
        dismissPreparationIssue()
        warmPlanner?.resetJobForRetry(episodeID: episodeID)
        requestEpisodeDownload(episodeID)
    }

    func presentPreparationIssue(episodeID: String) {
        guard let job = foregroundPreparationJob?.episodeID == episodeID
                ? foregroundPreparationJob
                : warmPlanner?.job(for: episodeID),
              job.resolvedFailureReason != nil
        else { return }
        preparationIssueEpisodeID = episodeID
        PodWashAnalytics.action("Preparation.issueViewed")
    }

    func dismissPreparationIssue() {
        preparationIssueEpisodeID = nil
    }

    func playOriginalAudioFromPreparationIssue() {
        guard let issue = presentedPreparationIssue,
              PreparationIssuePresentationMapper.map(issue).allowsOriginalPlayback
        else { return }
        stageLocalPlayback(issue.episodeID, context: .library, mode: .original)
        dismissPreparationIssue()
        PodWashAnalytics.action("Preparation.playOriginal")
    }

    /// Ready-only playback: a stale tap is a harmless no-op and can never turn
    /// into a remote stream or a hidden preparation request.
    func playReadyEpisode(_ episodeID: String, context: EpisodePlayContext) {
        stageLocalPlayback(episodeID, context: context, mode: .prepared)
    }

    private enum LocalPlaybackMode { case prepared, withoutAdSkipping, original }

    private func acceptsLocalPlayback(_ episodeID: String, mode: LocalPlaybackMode) -> Bool {
        guard let episode = playbackEpisodeLookup(id: episodeID)?.episode else { return false }
        if mode == .prepared { return isReadyOffline(episodeID) }
        let menu = episodeRowSnapshot(episode, context: .library).menu
        return menu.contains(mode == .withoutAdSkipping ? .playWithoutAdSkipping : .playOriginalAudio)
    }

    private func stageLocalPlayback(_ episodeID: String, context: EpisodePlayContext, mode: LocalPlaybackMode,
                                    queuedReplay: QueuedEpisode? = nil) {
        guard acceptsLocalPlayback(episodeID, mode: mode),
              let lookup = playbackEpisodeLookup(id: episodeID),
              let localURL = downloadManager.verifiedLocalFileURL(for: episodeID)
        else { return }
        if let queuedReplay, queuedReplay.replayFeedURL != lookup.feedURL { return }
        if nowPlayingEpisodeID == episodeID, mode == .prepared, context != .history {
            if engine?.isPlaybackRequested == false { toggleMiniPlayerPlayPause() }
            return
        }
        readyPlayGeneration &+= 1
        let generation = readyPlayGeneration
        let fileStamp = try? localURL.resourceValues(forKeys: [.fileSizeKey, .contentModificationDateKey])
        let candidate = PlaybackEngine(url: localURL, title: lookup.episode.title,
            artist: lookup.podcastTitle, audioSessionConfigurator: audioSessionManager)
        let coordinator = PlaybackCoordinator(pipeline: serialEpisodeAnalyzer, engine: candidate,
                                               settingsStore: settingsStore)
        let cleaningOn = mode != .original && cleaningStore.isChannelCleaningEnabled(forFeedURL: lookup.feedURL)
        let targets = settingsStore.activeNormalizedTargetSet()
        let profanityAction = settingsStore.censorAction()
        let unrelated = UnrelatedContentOptions(enabled: cleaningOn && mode == .prepared
            && settingsStore.unrelatedContentEnabled
            && cleaningStore.isChannelUnrelatedContentEnabled(forFeedURL: lookup.feedURL),
            action: settingsStore.unrelatedCensorAction(),
            preset: settingsStore.skipPreset)
        let stored = cleaningOn ? intervalCache.loadRecord(episodeID: episodeID,
            targetWords: targets,
            preset: settingsStore.skipPreset)?.intervals ?? [] : []
        let intervals = mode == .withoutAdSkipping ? stored.filter { $0.source == .profanity } : stored
        Task { @MainActor [weak self] in
            guard let self else { return }
            await coordinator.applyReconciledIntervals(intervals,
                profanityAction: profanityAction, unrelatedContent: unrelated)
            let duration = (try? await AVURLAsset(url: PlaybackEngine.playableFileURL(for: localURL)).load(.duration))?.seconds ?? 0
            let currentStamp = try? localURL.resourceValues(forKeys: [.fileSizeKey, .contentModificationDateKey])
            guard generation == self.readyPlayGeneration, self.acceptsLocalPlayback(episodeID, mode: mode),
                  self.playbackEpisodeLookup(id: episodeID)?.feedURL == lookup.feedURL,
                  fileStamp?.fileSize == currentStamp?.fileSize,
                  fileStamp?.contentModificationDate == currentStamp?.contentModificationDate,
                  self.settingsStore.activeNormalizedTargetSet() == targets,
                  self.settingsStore.censorAction() == profanityAction,
                  (mode != .prepared || unrelated == UnrelatedContentOptions(
                    enabled: cleaningOn && self.settingsStore.unrelatedContentEnabled
                        && self.cleaningStore.isChannelUnrelatedContentEnabled(forFeedURL: lookup.feedURL),
                    action: self.settingsStore.unrelatedCensorAction(),
                    preset: self.settingsStore.skipPreset)),
                  (mode == .original || self.cleaningStore.isChannelCleaningEnabled(forFeedURL: lookup.feedURL) == cleaningOn),
                  self.downloadManager.verifiedLocalFileURL(for: episodeID) == localURL else { return }
            let replayRun = UUID().uuidString
            if let queuedReplay {
                guard self.queueStore.entry(for: episodeID) == queuedReplay,
                      let feed = queuedReplay.replayFeedURL,
                      self.historySource(.init(feedURL: feed, episodeID: episodeID)) != nil else { return }
                do {
                    try self.resumeStore.resetForReplay(episodeID, save: false)
                    if context == .queue {
                        try self.queueStore.prepareForImmediatePlayback(selectedEpisodeID: episodeID,
                            replacingCurrentEpisodeID: self.playbackRunEnded ? nil : self.nowPlayingEpisodeID,
                            save: false)
                    } else {
                        try self.queueStore.remove(episodeID, save: false)
                    }
                    try self.nowPlayingSessionStore.setPlaybackRun(episodeID: episodeID, feedURL: feed,
                                                                   runID: replayRun, save: false)
                    try self.persistence.save()
                } catch {
                    self.persistence.viewContext.rollback()
                    self.episodeActionError = "Could not start the queued replay. Please try again."
                    return
                }
            } else if context == .queue {
                do {
                    try self.queueStore.prepareForImmediatePlayback(selectedEpisodeID: episodeID,
                        replacingCurrentEpisodeID: self.nowPlayingEpisodeID)
                } catch {
                    self.episodeActionError = "Could not update Up Next. Your current episode is still playing. Please try again."
                    return
                }
            }
            if queuedReplay == nil, context == .history || self.resumeStore.isPlayed(episodeID) {
                do { try self.resumeStore.resetForReplay(episodeID) }
                catch {
                    self.persistence.viewContext.rollback()
                    self.episodeActionError = "Could not reset playback for this replay. Please try again."
                    return
                }
            }
            if self.replayPreparationEpisodeID == episodeID {
                self.replayPreparationEpisodeID = nil
                self.replayReadyEpisodeID = nil
                self.warmPlanner?.removeJob(episodeID: episodeID)
            }
            self.beginPlaybackSession(episode: lookup.episode, podcastTitle: lookup.podcastTitle,
                feedURL: lookup.feedURL, audioURL: localURL, localCandidate: localURL,
                remoteCandidate: lookup.episode.audioURL, startAnalysis: false,
                preparedEngine: candidate, preparedCoordinator: coordinator,
                continuingRun: queuedReplay == nil ? nil : replayRun,
                flushPreviousPosition: self.nowPlayingEpisodeID != episodeID || context != .history)
            if cleaningOn, duration.isFinite, duration > 0 {
                self.playbackAnalysisSnapshot = AnalysisTimelineModel.completeSnapshot(duration: duration,
                    intervals: coordinator.appliedPlaybackIntervals,
                    adRangeIntervals: AnalysisPipeline.adRangePaintIntervals(
                        playbackIntervals: coordinator.appliedPlaybackIntervals,
                        analysisUnion: intervals, unrelatedContentEnabled: unrelated.enabled))
            }
            let position = self.resumeStore.position(for: episodeID)
            if position > 0 { candidate.restorePausedPosition(position) }
            candidate.play()
            self.scheduleWarmForComingUp()
        }
    }

    func cancelEpisodePreparation(_ episodeID: String) {
        if pendingPreparationConsent?.episodeID == episodeID {
            pendingPreparationConsent = nil
            isCloudTranscriptConsentPresented = false
        }
        if replayPreparationEpisodeID == episodeID {
            replayPreparationEpisodeID = nil
            replayReadyEpisodeID = nil
        }
        warmPlanner?.cancelPreparation(episodeID: episodeID)
        refreshQueuePresentation()
        episodeListRevision &+= 1
    }

    func removeEpisodeDownload(_ episodeID: String) {
        guard episodeID != nowPlayingEpisodeID, episodeID != replayPreparationEpisodeID else { return }
        if preparationIssueEpisodeID == episodeID { dismissPreparationIssue() }
        readyPlayGeneration &+= 1
        cancelEpisodePreparation(episodeID)
        warmPlanner?.suppressAutomaticPreparation(episodeID: episodeID)
        Task { @MainActor [weak self] in
            guard let self else { return }
            await self.warmPlanner?.quiesce()
            await self.downloadManager.cancel(episodeID: episodeID)
            guard episodeID != self.nowPlayingEpisodeID, episodeID != self.replayPreparationEpisodeID else {
                self.scheduleWarmForComingUp()
                return
            }
            try? self.downloadManager.removeAudio(episodeID: episodeID)
            self.warmPlanner?.removeJob(episodeID: episodeID)
            self.scheduleWarmForComingUp()
            self.episodeListRevision &+= 1
        }
        refreshQueuePresentation()
        episodeListRevision &+= 1
    }

    func addToUpNext(_ episodeID: String, replayFeedURL: URL? = nil) {
        guard let lookup = playbackEpisodeLookup(id: episodeID) else { return }
        let replayFeed = replayFeedURL ?? (resumeStore.isPlayed(episodeID) ? lookup.feedURL : nil)
        if let replayFeed {
            guard episodeID != nowPlayingEpisodeID,
                  let episode = historySource(.init(feedURL: replayFeed, episodeID: episodeID)),
                  episode.audioURL != nil || downloadManager.verifiedLocalFileURL(for: episodeID) != nil
            else { return }
        }
        try? queueStore.playNext(episodeID, replayFeedURL: replayFeed)
        queueCoordinator?.cancelPendingAdvance()
        scheduleWarmForComingUp()
        refreshQueuePresentation()
    }

    func moveUpNext(episodeID: String, to index: Int) {
        PodWashAnalytics.action("Queue.reordered")
        try? queueStore.move(episodeID, toIndex: index)
        queueCoordinator?.cancelPendingAdvance()
        scheduleWarmForComingUp()
        refreshQueuePresentation()
    }

    func moveUpNextToTop(episodeID: String) {
        moveUpNext(episodeID: episodeID, to: 0)
    }

    func removeFromUpNext(episodeID: String) {
        PodWashAnalytics.action("Queue.removed")
        try? queueStore.remove(episodeID)
        queueCoordinator?.cancelPendingAdvance()
        scheduleWarmForComingUp()
        refreshQueuePresentation()
    }

    func removeDownloadedAudioAndPreparation(episodeID: String) {
        if preparationIssueEpisodeID == episodeID { dismissPreparationIssue() }
        try? queueStore.remove(episodeID)
        warmPlanner?.removeJob(episodeID: episodeID)
        removeDownloadedAudio(episodeID: episodeID)
        scheduleWarmForComingUp()
        refreshQueuePresentation()
    }

    func removeFromUpNextWithUndo(episodeID: String) -> QueueUndoSnapshot {
        let snapshot = QueueUndoSnapshot(
            episodeID: episodeID,
            previousQueueEntries: queueStore.entries(),
            previousPlayedState: resumeStore.isPlayed(episodeID),
            previousPlaybackPosition: resumeStore.position(for: episodeID),
            marksPlayed: false
        )
        removeFromUpNext(episodeID: episodeID)
        return snapshot
    }

    func markPlayedWithUndo(episodeID: String) -> QueueUndoSnapshot {
        PodWashAnalytics.action("Queue.markedPlayed")
        var snapshot = QueueUndoSnapshot(
            episodeID: episodeID,
            previousQueueEntries: queueStore.entries(),
            previousPlayedState: resumeStore.isPlayed(episodeID),
            previousPlaybackPosition: resumeStore.position(for: episodeID),
            marksPlayed: true
        )
        try? resumeStore.setPlayed(true, for: episodeID)
        if let source = playbackEpisodeLookup(id: episodeID) {
            do {
                snapshot.historyUndo = try listeningHistory.recordMarkPlayed(
                    episode: source.episode, feedURL: source.feedURL, showTitle: source.podcastTitle, at: Date())
                historyEntries = listeningHistory.entries()
            } catch {
                PlaybackDiagnostics.error("Listening history mark played could not be saved")
            }
        }
        try? queueStore.remove(episodeID)
        scheduleWarmForComingUp()
        refreshQueuePresentation()
        return snapshot
    }

    func markNowPlayingAsPlayed() {
        guard let episodeID = nowPlayingEpisodeID, !resumeStore.isPlayed(episodeID) else { return }
        let snapshot = markPlayedWithUndo(episodeID: episodeID)
        offerEpisodeUndo(
            "Marked as played",
            action: { self.restoreQueueMutation(snapshot) },
            commit: { self.commitQueueMutation(snapshot) }
        )
    }

    func restoreQueueMutation(_ snapshot: QueueUndoSnapshot) {
        if let undo = snapshot.historyUndo {
            do {
                try listeningHistory.undoMarkPlayed(undo)
                historyEntries = listeningHistory.entries()
            } catch {
                PlaybackDiagnostics.error("Listening history undo could not be saved")
            }
        }
        if snapshot.marksPlayed, resumeStore.isPlayed(snapshot.episodeID) {
            try? resumeStore.setPlayed(snapshot.previousPlayedState, for: snapshot.episodeID)
        }
        let previousQueueIDs = snapshot.previousQueueEntries.map(\.episodeID)
        if let oldIndex = previousQueueIDs.firstIndex(of: snapshot.episodeID) {
            var current = queueStore.queueEpisodeIDs().filter { $0 != snapshot.episodeID }
            let successors = previousQueueIDs.dropFirst(oldIndex + 1)
            let predecessors = previousQueueIDs.prefix(oldIndex).reversed()
            let insertion = successors.compactMap { current.firstIndex(of: $0) }.first
                ?? predecessors.compactMap { current.firstIndex(of: $0).map { $0 + 1 } }.first
                ?? min(oldIndex, current.count)
            current.insert(snapshot.episodeID, at: insertion)
            try? restoreQueueOrder(current, previous: snapshot.previousQueueEntries)
        }
        didStartPreparationForCurrentSession = true
        scheduleWarmForComingUp()
        refreshQueuePresentation()
    }

    /// Called after the five-second Undo window for a manual Mark as Played.
    func commitQueueMutation(_ snapshot: QueueUndoSnapshot) {
        guard snapshot.marksPlayed,
              resumeStore.isPlayed(snapshot.episodeID),
              nowPlayingEpisodeID != snapshot.episodeID,
              replayPreparationEpisodeID != snapshot.episodeID,
              warmPlanner?.hasExplicitPreparation(episodeID: snapshot.episodeID) != true
        else { return }
        removeDownloadedAudioAndPreparation(episodeID: snapshot.episodeID)
    }

    private func removeStalePlayedDownloads() {
        let protected = Set([nowPlayingEpisodeID, replayPreparationEpisodeID].compactMap { $0 })
            .union(queueStore.entries().filter { $0.replayFeedURL != nil }.map(\.episodeID))
        let staleIDs = podcastStore.smartOrderShows()
            .flatMap(\.episodes)
            .filter { $0.isPlayed && !protected.contains($0.id) }
            .map(\.id)
        for episodeID in staleIDs where downloadManager.localFileURL(for: episodeID) != nil {
            removeDownloadedAudioAndPreparation(episodeID: episodeID)
        }
    }

    /// Clears manual Up Next while retaining completed downloads. Returns the
    /// exact prior order so the Queue tab can offer a short Undo window.
    @discardableResult
    func clearUpNext() -> [QueuedEpisode] {
        PodWashAnalytics.action("Queue.cleared")
        let entries = queueStore.entries()
        try? queueStore.clear()
        queueCoordinator?.cancelPendingAdvance()
        scheduleWarmForComingUp()
        return entries
    }

    func restoreUpNext(_ entries: [QueuedEpisode]) {
        let current = queueStore.queueEpisodeIDs()
        let previous = entries.map(\.episodeID).filter { !current.contains($0) }
        try? restoreQueueOrder(previous + current, previous: entries)
        didStartPreparationForCurrentSession = true
        scheduleWarmForComingUp()
        refreshQueuePresentation()
    }

    // MARK: - Switch devices (docs/specs/device-transfer.md §8)

    /// The receiver for "Get from another device". Preparation intent and the
    /// re-downloads go through the live planner so its in-memory state stays current.
    func makeTransferImporter() -> TransferImporter {
        TransferImporter(
            context: persistence.viewContext,
            podcastStore: podcastStore,
            settings: settingsStore,
            feedRefreshCoordinator: feedRefreshCoordinator,
            hooks: TransferImportHooks(
                requestExplicitPreparation: { [weak self] id in
                    self?.warmPlanner?.requestExplicitPreparation(episodeID: id)
                },
                suppressAutomaticPreparation: { [weak self] id in
                    self?.warmPlanner?.suppressAutomaticPreparation(episodeID: id)
                },
                // A listener download, so the "keep two ready" window doesn't cancel it.
                requestDownload: { [weak self] id in
                    self?.warmPlanner?.requestExplicitPreparation(episodeID: id)
                },
                didApply: { [weak self] report in
                    self?.transferImportDidApply(report)
                }
            )
        )
    }

    private func transferImportDidApply(_ report: TransferImportReport) {
        historyEntries = listeningHistory.entries()
        if report.nowPlayingRestored, nowPlayingEpisodeID == nil {
            didAttemptNowPlayingRestore = false
            restoreNowPlayingSessionIfNeeded()
        }
        scheduleWarmForComingUp()
        refreshQueuePresentation()
        episodeListRevision &+= 1
    }

    private func restoreQueueOrder(_ ids: [String], previous: [QueuedEpisode]) throws {
        let entries = queueStore.entries() + previous
        try queueStore.restoreEntries(ids.compactMap { id in
            entries.first { entry in
                guard entry.episodeID == id else { return false }
                guard let feed = entry.replayFeedURL else { return true }
                return historySource(.init(feedURL: feed, episodeID: id)) != nil
            }
        })
    }

    private func isReadyOffline(_ episodeID: String) -> Bool {
        guard let lookup = playbackEpisodeLookup(id: episodeID) else { return false }
        if replayPreparationEpisodeID == episodeID,
           warmPlanner?.job(for: episodeID)?.stage != .ready { return false }
        return warmPlanner?.isReadyOffline(episodeID: episodeID, feedURL: lookup.feedURL) == true
    }

    private func scheduleWarmForComingUp() {
        warmPlanner?.reaim(
            replayEpisodeID: replayPreparationEpisodeID,
            currentEpisodeID: nowPlayingEpisodeID,
            playbackPlan: upcomingPlaybackPlan()
        )
    }

    func episodePreparationSettingsChanged() {
        readyPlayGeneration &+= 1
        if !settingsStore.smartAutoplayEnabled { queueCoordinator?.cancelPendingAdvance() }
        scheduleWarmForComingUp()
        episodeListRevision &+= 1
        refreshQueuePresentation()
    }

    func seedFixtureRowReadiness() {
        guard FixtureRuntime.isFixtureLaunch, !FixtureDownload.isEnabled else { return }
        for summary in podcastStore.allSubscriptions() {
            guard let feed = podcastStore.subscription(forFeedURL: summary.feedURL) else { continue }
            for episode in feed.episodes {
                guard let source = resolveAudioURL(for: episode), source.isFileURL else { continue }
                try? downloadManager.installFixtureAudio(episodeID: episode.id, source: source)
                if FixtureTranscript.isNoCacheEnabled {
                    try? intervalCache.remove(episodeID: episode.id)
                } else if intervalCache.loadRecord(episodeID: episode.id,
                    targetWords: settingsStore.activeNormalizedTargetSet(),
                    preset: settingsStore.skipPreset) == nil {
                    try? intervalCache.store([], episodeID: episode.id,
                        targetWords: settingsStore.activeNormalizedTargetSet(),
                        preset: settingsStore.skipPreset)
                }
            }
        }
        episodeListRevision &+= 1
    }

    private func handlePreparationJobsChanged() {
        refreshQueuePresentation()
        episodeListRevision &+= 1
        queueCoordinator?.resumePendingAdvanceIfPossible()
        if let episodeID = preparationIssueEpisodeID,
           foregroundPreparationJob?.episodeID != episodeID,
           warmPlanner?.job(for: episodeID)?.resolvedFailureReason == nil {
            preparationIssueEpisodeID = nil
        }
        guard let episodeID = replayPreparationEpisodeID,
              let job = warmPlanner?.job(for: episodeID)
        else { return }
        if job.stage == .ready {
            replayReadyEpisodeID = episodeID
        }
        if (job.stage == .ready || job.stage == .needsAttention), transcriptExists(for: episodeID) {
            if let source = playbackEpisodeLookup(id: episodeID),
               let words = transcriptCache.load(episodeID: episodeID), !words.isEmpty {
                let key = ListeningHistoryEntry.ID(feedURL: source.feedURL, episodeID: episodeID)
                try? transcriptCache.historyArchive.remove(episodeID: key.accessibilityID)
            }
            transcriptAffordanceGeneration &+= 1
        }
    }

    private func refreshQueuePresentation() {
        queuePresentationRevision &+= 1
    }

    private func startQueuePreparationIfNeeded() {
        guard !didStartPreparationForCurrentSession else { return }
        didStartPreparationForCurrentSession = true
        scheduleWarmForComingUp()
    }

    /// Requeue the current preparation selection immediately, bypassing its scheduled retry.
    func retryPreparation(episodeID: String) {
        PodWashAnalytics.action("Preparation.retry")
        warmPlanner?.resetJobForRetry(episodeID: episodeID)
        if var job = foregroundPreparationJob, job.episodeID == episodeID {
            job.stage = .queued
            job.estimate = AnalysisJobEstimate(secondsRemaining: nil, progress: nil)
            job.updatedAt = Date()
            job.retryAfter = nil
            job.detail = nil
            job.cloudFailure = nil
            job.failureReason = nil
            job.retryCount = 0
            foregroundPreparationJob = job
        }
        scheduleWarmForComingUp()
    }

    private func updateForegroundPreparation(
        episodeID: String,
        stage: AnalysisJobStage,
        detail: String? = nil,
        cloudFailure: CloudAdDetectionFailureCategory? = nil,
        failureReason: PreparationFailureReason? = nil
    ) {
        guard var job = foregroundPreparationJob, job.episodeID == episodeID else { return }
        job.stage = stage
        job.detail = detail
        job.cloudFailure = cloudFailure
        job.failureReason = failureReason
        job.updatedAt = Date()
        foregroundPreparationJob = job
        if preparationIssueEpisodeID == episodeID, failureReason == nil {
            preparationIssueEpisodeID = nil
        }
        episodeListRevision &+= 1
        refreshQueuePresentation()
    }

    private static func isRetryableCloudFailure(_ category: CloudAdDetectionFailureCategory) -> Bool {
        switch category {
        case .network, .rateLimited, .serviceUnavailable, .timeout: return true
        case .disabled, .configuration, .firebaseAuth, .appCheck, .credentials, .unauthorized, .invalidResponse: return false
        }
    }

    private static func foregroundDetail(for category: CloudAdDetectionFailureCategory) -> String {
        switch category {
        case .disabled: return "Cloud ad checks are off"
        case .configuration, .firebaseAuth, .appCheck, .credentials, .unauthorized: return "Ad checks need attention"
        case .invalidResponse: return "Ad check returned an invalid result"
        case .network, .rateLimited, .serviceUnavailable, .timeout: return "Retrying automatically"
        }
    }

    func playWithAds(episodeID: String) {
        stageLocalPlayback(episodeID, context: .library, mode: .withoutAdSkipping)
    }

    func playOriginalAudio(episodeID: String) {
        stageLocalPlayback(episodeID, context: .library, mode: .original)
    }

    private func upcomingPlaybackPlan(currentEpisodeID: String? = nil) -> UpcomingSelectionPolicy.PlaybackPlan {
        let currentID = currentEpisodeID ?? nowPlayingEpisodeID
        let manual = queueStore.entries().filter { entry in
            entry.episodeID != currentID && (entry.replayFeedURL != nil || !resumeStore.isPlayed(entry.episodeID))
        }.map(\.episodeID)
        let order = SmartOrderEngine(activeBingeFeedURL: activeBingeFeedURL)
        let forecast = order.peek(
            count: UpcomingSelectionPolicy.readyTarget,
            shows: podcastStore.smartOrderShows(),
            currentEpisodeID: currentID,
            currentFeedURL: currentID.flatMap { playbackEpisodeLookup(id: $0)?.feedURL } ?? nowPlayingFeedURL,
            excludingEpisodeIDs: Set(manual)
        )
        return UpcomingSelectionPolicy().playbackPlan(
            manualQueueIDs: manual,
            autoplay: forecast,
            smartAutoplayEnabled: settingsStore.smartAutoplayEnabled
        )
    }

    private func resolveUpcomingAdvance(
        endedEpisodeID: String,
        manualQueueIDs: [String]
    ) -> QueueAdvanceResolution {
        let plan = upcomingPlaybackPlan(currentEpisodeID: endedEpisodeID)
        for id in manualQueueIDs where plan.manualEpisodeIDs.contains(id) {
            if let entry = queueStore.entry(for: id), let feed = entry.replayFeedURL {
                if historySource(.init(feedURL: feed, episodeID: id)) != nil, isReadyOffline(id) {
                    return .replay(entry)
                }
                continue
            }
            if isReadyForSeamlessPlay(id) { return .play(episodeID: id, consumesManualQueueEntry: true) }
        }
        for item in plan.autoplay where isReadyForSeamlessPlay(item.episodeID) {
            activeBingeFeedURL = SmartOrderEngine.activeBingeURL(afterPlaying: item)
            return .play(episodeID: item.episodeID, consumesManualQueueEntry: false)
        }
        if let title = plan.manualEpisodeIDs.compactMap({ id -> String? in
            if let entry = queueStore.entry(for: id), let feed = entry.replayFeedURL {
                guard historySource(.init(feedURL: feed, episodeID: id)) != nil,
                      warmPlanner?.job(for: id)?.stage != .needsAttention else { return nil }
            }
            return playbackEpisodeLookup(id: id)?.episode.title
        }).first
            ?? plan.autoplay.first?.episodeTitle {
            return .waiting(title: title)
        }
        return .none
    }

    private func isReadyForSeamlessPlay(_ episodeID: String) -> Bool {
        guard let lookup = playbackEpisodeLookup(id: episodeID) else { return false }
        return warmPlanner?.isReadyForSeamlessPlay(episodeID: episodeID, feedURL: lookup.feedURL) == true
    }

    /// Cold-start / post-relaunch: rebuild paused mini session from durable stores.
    /// Idempotent: no-op if already restored / no durable id / episode missing.
    func restoreNowPlayingSessionIfNeeded() {
        if didAttemptNowPlayingRestore { return }
        didAttemptNowPlayingRestore = true

        if isMiniPlayerVisible, nowPlayingEpisodeID != nil { return }

        guard let id = nowPlayingSessionStore.activeEpisodeID(), !id.isEmpty else { return }

        let expectedFeed = nowPlayingSessionStore.activeFeedURL()
        let restoredRun = nowPlayingSessionStore.playbackRunID()
        let lookup = expectedFeed == nil ? podcastStore.episodeLookup(id: id) : playbackEpisodeLookup(id: id)
        guard let lookup,
              expectedFeed == nil || lookup.feedURL == expectedFeed else {
            try? nowPlayingSessionStore.clear()
            return
        }

        let localCandidate = resolvedLocalFileURL(for: lookup.episode.id)
        let remoteCandidate = lookup.episode.audioURL
        guard let audioURL = resolveAudioURL(for: lookup.episode) else {
            try? nowPlayingSessionStore.clear()
            return
        }

        beginPlaybackSession(
            episode: lookup.episode,
            podcastTitle: lookup.podcastTitle,
            feedURL: lookup.feedURL,
            audioURL: audioURL,
            localCandidate: localCandidate,
            remoteCandidate: remoteCandidate,
            startAnalysis: false,
            continuingRun: restoredRun
        )

        // A relaunch intentionally does not re-run analysis, but the player chrome and
        // engine still need the completed cache restored. Without this, a previously
        // analyzed episode is playable after launch with an empty seek bar.
        restoreCachedPlaybackAnalysis(
            episode: lookup.episode,
            feedURL: lookup.feedURL,
            audioURL: audioURL
        )

        let position = resumeStore.position(for: id)
        if position > 0 {
            // Prefer restorePausedPosition — do not call pause() afterward (refreshCurrentTime
            // would wipe an in-flight seek). beginPlaybackSession already left transport paused.
            engine?.restorePausedPosition(position)
        }
        restoredAnalysisContext = RestoredAnalysisContext(
            episode: lookup.episode,
            podcastTitle: lookup.podcastTitle,
            feedURL: lookup.feedURL,
            audioURL: audioURL
        )
        let hasExact = intervalCache.isAnalysisCompleted(
            episodeID: lookup.episode.id,
            targetWords: settingsStore.activeNormalizedTargetSet(),
            preset: settingsStore.skipPreset
        )
        analysisRecoveryState = !cleaningApplies(for: lookup.episode, feedURL: lookup.feedURL)
            ? .notNeeded
            : (hasExact ? .notNeeded : (artifactStore.load(episodeID: lookup.episode.id) == nil ? .missingArtifacts : .refreshAvailable))
        resumeNextUpPreparationAfterRestore()
        // Pause-not-play: never call play() / startPlaybackWhenReady on this path.
    }

    /// A restored listener session may quietly continue preparing its next items so
    /// the next transition is seamless. This never touches the active episode and
    /// only permits new background downloads when the listener has enabled the
    /// explicit Auto-download new episodes preference.
    private func resumeNextUpPreparationAfterRestore() {
        guard settingsStore.autoDownloadEnabled else {
            PlaybackDiagnostics.info("restored session leaves next-up downloads idle — auto-download disabled")
            return
        }
        guard nowPlayingEpisodeID != nil else { return }
        didStartPreparationForCurrentSession = true
        scheduleWarmForComingUp()
    }

    /// Starts analysis only after a listener interaction with a cold-restored session.
    /// It deliberately retains the existing engine and queue binding.
    private func startRestoredRecoveryIfNeeded() {
        guard analysisRecoveryState == .refreshAvailable || analysisRecoveryState == .missingArtifacts,
              let context = restoredAnalysisContext,
              let coordinator = playbackCoordinator
        else { return }
        let hadPriorResult = analysisRecoveryState == .refreshAvailable
        analysisRecoveryState = .inProgress
        if !hadPriorResult { playbackReadiness = .preparing }
        foregroundPreparationJob = AnalysisJob(
            episodeID: context.episode.id,
            title: context.episode.title,
            stage: .transcribing,
            estimate: AnalysisJobEstimate(secondsRemaining: nil, progress: nil),
            updatedAt: Date(), retryAfter: nil, detail: nil
        )
        let targets = settingsStore.activeNormalizedTargetSet()
        let action = settingsStore.censorAction()
        let unrelated = UnrelatedContentOptions(
            enabled: channelUnrelatedContentEnabled(forFeedURL: context.feedURL),
            action: settingsStore.unrelatedCensorAction(),
            preset: settingsStore.skipPreset
        )
        Task { @MainActor [weak self, weak coordinator] in
            guard let self, let coordinator else { return }
            defer {
                if !hadPriorResult, self.playbackReadiness == .preparing {
                    self.playbackReadiness = .failed
                }
                if self.transcriptExists(for: context.episode.id) {
                    self.transcriptAffordanceGeneration += 1
                }
            }
            do {
                if hadPriorResult {
                    let intervals = try await self.serialEpisodeAnalyzer.analyze(
                        episode: EpisodeIdentity(id: context.episode.id),
                        audioURL: context.audioURL,
                        targetWords: targets,
                        injectedTranscript: self.injectedTranscriptForTesting,
                        profanityAction: action,
                        unrelatedContent: unrelated
                    )
                    let union = (self.episodeAnalyzer as? AnalysisPipeline)?.lastAnalysisUnion ?? intervals
                    self.stagedRefreshIntervals = (intervals, union, unrelated, context.audioURL)
                    self.updateForegroundPreparation(episodeID: context.episode.id, stage: .ready)
                    self.analysisRecoveryState = .notNeeded
                } else {
                    try await coordinator.preparePlayback(
                        episode: EpisodeIdentity(id: context.episode.id),
                        audioURL: context.audioURL,
                        targetWords: targets,
                        action: action,
                        unrelatedContent: unrelated,
                        injectedTranscript: self.injectedTranscriptForTesting,
                        segmentationContext: SegmentationContext(
                            showTitle: context.podcastTitle,
                            showDescription: context.feedURL.flatMap { self.podcastStore.feedDescription(feedURL: $0) } ?? "",
                            episodeTitle: context.episode.title,
                            episodeDescription: context.episode.showNotes ?? ""
                        )
                    )
                    await self.publishTerminalPlaybackAnalysisSnapshot(
                        intervals: coordinator.cachedIntervals,
                        analysisUnion: coordinator.lastAnalysisUnion,
                        unrelatedContent: unrelated,
                        audioURL: context.audioURL
                    )
                    self.updateForegroundPreparation(episodeID: context.episode.id, stage: .ready)
                    self.analysisRecoveryState = .notNeeded
                    self.playbackReadiness = .ready
                    self.engine?.play()
                }
            } catch {
                if !hadPriorResult { self.playbackReadiness = .failed }
                self.analysisRecoveryState = hadPriorResult ? .refreshAvailable : .missingArtifacts
                if let pipeline = self.episodeAnalyzer as? AnalysisPipeline,
                   case let .failed(category)? = pipeline.lastCloudAdDetectionOutcome {
                    self.updateForegroundPreparation(
                        episodeID: context.episode.id,
                        stage: Self.isRetryableCloudFailure(category) ? .adCheckDelayed : .needsAttention,
                        detail: Self.foregroundDetail(for: category),
                        cloudFailure: category,
                        failureReason: Self.isRetryableCloudFailure(category) ? nil : .cloud(category)
                    )
                } else {
                    self.updateForegroundPreparation(
                        episodeID: context.episode.id,
                        stage: .needsAttention,
                        detail: "Local preparation failed",
                        failureReason: .localPreparationFailed
                    )
                }
            }
        }
    }

    private func applyStagedRefreshIfNeeded() {
        guard let staged = stagedRefreshIntervals,
              let coordinator = playbackCoordinator
        else { return }
        stagedRefreshIntervals = nil
        Task { @MainActor [weak self, weak coordinator] in
            guard let self, let coordinator else { return }
            await coordinator.applyReconciledIntervals(
                staged.0,
                profanityAction: self.settingsStore.censorAction(),
                unrelatedContent: staged.2
            )
            await self.publishTerminalPlaybackAnalysisSnapshot(
                intervals: staged.0,
                analysisUnion: staged.1,
                unrelatedContent: staged.2,
                audioURL: staged.3
            )
        }
    }

    /// Reapplies current derived results, or the durable prior ad result, without
    /// starting ASR/cloud work during cold restoration.
    private func restoreCachedPlaybackAnalysis(
        episode: Episode,
        feedURL: URL?,
        audioURL: URL
    ) {
        guard cleaningApplies(for: episode, feedURL: feedURL) else { return }

        let targetWords = settingsStore.activeNormalizedTargetSet()
        let exactRecord = intervalCache.loadRecord(
            episodeID: episode.id,
            targetWords: targetWords,
            preset: settingsStore.skipPreset
        ).flatMap { $0.analysisCompleted ? $0 : nil }

        let action = settingsStore.censorAction()
        let unrelated = UnrelatedContentOptions(
            enabled: channelUnrelatedContentEnabled(forFeedURL: feedURL)
                && (settingsStore.unrelatedContentEnabled || cleaningApplies(for: episode, feedURL: feedURL)),
            action: settingsStore.unrelatedCensorAction(),
            preset: settingsStore.skipPreset
        )
        let union: [CensorInterval]
        if let exactRecord {
            union = exactRecord.intervals
        } else if let artifact = artifactStore.load(episodeID: episode.id) {
            let adIntervals = artifact.adSpans.filter { settingsStore.skipPreset.removes($0) }.map {
                CensorInterval(start: $0.start, end: $0.end, action: unrelated.action, source: .unrelatedContent)
            }
            let profanity = transcriptCache.load(episodeID: episode.id).map {
                IntervalBuilder.buildIntervals(from: $0, targetSet: targetWords, action: action)
            } ?? []
            union = (profanity + adIntervals).sorted { $0.start < $1.start }
            // Preset changes are a local projection of the canonical typed
            // artifact. Persist the new derived union without ASR or network work.
            try? intervalCache.store(
                union,
                episodeID: episode.id,
                targetWords: targetWords,
                preset: settingsStore.skipPreset,
                analysisCompleted: true
            )
        } else {
            return
        }
        let playbackIntervals = AnalysisPipeline.projectPlaybackIntervals(
            union: union,
            profanityAction: action,
            unrelatedContent: unrelated
        )

        Task { @MainActor [weak self, weak coordinator = playbackCoordinator] in
            guard let self, let coordinator,
                  self.nowPlayingEpisodeID == episode.id
            else { return }
            await coordinator.applyReconciledIntervals(
                playbackIntervals,
                profanityAction: action,
                unrelatedContent: unrelated
            )
            await self.publishTerminalPlaybackAnalysisSnapshot(
                intervals: playbackIntervals,
                analysisUnion: union,
                unrelatedContent: unrelated,
                audioURL: audioURL
            )
        }
    }

    /// Writes `ResumePositionStore` from the live engine clock for the active id.
    func flushPlaybackPosition() {
        let episodeID = nowPlayingEpisodeID ?? nowPlayingSessionStore.activeEpisodeID()
        guard let episodeID, let engine else { return }
        let seconds = engine.currentTime
        try? resumeStore.setPosition(seconds, for: episodeID)
    }

    /// Rebuilds invalid AVFoundation objects after the media server restarts. This path is
    /// deliberately paused and reuses the existing cleaning schedule; it never re-analyzes.
    private func recoverFromMediaServicesReset() {
        guard let context = activePlaybackContext,
              nowPlayingEpisodeID == context.episode.id,
              let oldEngine = engine
        else { return }

        let position = oldEngine.currentTime.isFinite
            ? oldEngine.currentTime
            : resumeStore.position(for: context.episode.id)
        let intervals = playbackCoordinator?.appliedPlaybackIntervals ?? []
        let snapshot = playbackAnalysisSnapshot
        try? resumeStore.setPosition(position, for: context.episode.id)
        PlaybackDiagnostics.info("audioSession media reset rebuild episodeID=\(context.episode.id)")

        beginPlaybackSession(
            episode: context.episode,
            podcastTitle: context.podcastTitle,
            feedURL: context.feedURL,
            audioURL: context.sourceURL,
            localCandidate: context.localCandidate,
            remoteCandidate: context.remoteCandidate,
            startAnalysis: false,
            continuingRun: playbackRunID
        )
        engine?.restorePausedPosition(position)
        playbackAnalysisSnapshot = snapshot
        guard let coordinator = playbackCoordinator else {
            playbackReadiness = .failed
            return
        }
        Task { @MainActor [weak self, weak coordinator] in
            guard let self, let coordinator,
                  self.nowPlayingEpisodeID == context.episode.id
            else { return }
            await coordinator.applyReconciledIntervals(intervals)
        }
    }

    private func clearPlaybackAnalysisProgress() {
        playbackReadiness = .ready
        playbackAnalysisSnapshot = nil
    }

    private func invalidatePlaybackPreparation() {
        playbackPreparationRequestID &+= 1
        playbackPreparationTask?.cancel()
        playbackPreparationTask = nil
    }

    private func isCurrentPlaybackPreparation(_ requestID: Int, episodeID: String) -> Bool {
        requestID == playbackPreparationRequestID && nowPlayingEpisodeID == episodeID
    }

    /// Pins the terminal colored timeline for player chrome after analysis completes.
    private func publishTerminalPlaybackAnalysisSnapshot(
        intervals: [CensorInterval],
        analysisUnion: [CensorInterval],
        unrelatedContent: UnrelatedContentOptions,
        audioURL: URL
    ) async {
        let duration = await resolvedEpisodeDuration(audioURL: audioURL)
        guard duration > 0 else { return }
        playbackAnalysisSnapshot = AnalysisTimelineModel.completeSnapshot(
            duration: duration,
            intervals: intervals,
            adRangeIntervals: AnalysisPipeline.adRangePaintIntervals(
                playbackIntervals: intervals,
                analysisUnion: analysisUnion,
                unrelatedContentEnabled: unrelatedContent.enabled
            )
        )
    }

    /// Intervals for transcript skipped-ad rows and mini/full seek-bar ad bands.
    /// Prefers applied schedule, then coordinator cache, then persisted analysis union.
    private func presentationIntervals(for episodeID: String) -> [CensorInterval] {
        if let coordinator = playbackCoordinator, nowPlayingEpisodeID == episodeID {
            let applied = coordinator.appliedPlaybackIntervals
            if !applied.isEmpty {
                return applied
            }
            if !coordinator.cachedIntervals.isEmpty {
                return coordinator.cachedIntervals
            }
        }
        if let fromDisk = intervalCache.load(
            episodeID: episodeID,
            targetWords: settingsStore.activeNormalizedTargetSet(),
            preset: settingsStore.skipPreset
        ) {
            return fromDisk
        }
        if let artifact = artifactStore.load(episodeID: episodeID) {
            let profanity = transcriptCache.load(episodeID: episodeID).map {
                IntervalBuilder.buildIntervals(
                    from: $0,
                    targetSet: settingsStore.activeNormalizedTargetSet(),
                    action: settingsStore.censorAction()
                )
            } ?? []
            let adIntervals = artifact.adSpans.filter { settingsStore.skipPreset.removes($0) }.map {
                CensorInterval(
                    start: $0.start,
                    end: $0.end,
                    action: settingsStore.unrelatedCensorAction(),
                    source: .unrelatedContent
                )
            }
            return profanity + adIntervals
        }
        return []
    }

    /// Re-project analyze union when playback analyze omitted unrelated (legacy 4-arg spies).
    private func reconcilePlaybackIntervals(
        profanityAction: CensorAction,
        unrelatedContent: UnrelatedContentOptions,
        pipelineIntervals: [CensorInterval],
        analysisUnion: [CensorInterval]
    ) -> (playbackIntervals: [CensorInterval], analysisUnion: [CensorInterval]) {
        guard unrelatedContent.enabled,
              analysisUnion.contains(where: { $0.source == .unrelatedContent })
        else {
            return (pipelineIntervals, analysisUnion)
        }

        let projected = AnalysisPipeline.projectPlaybackIntervals(
            union: analysisUnion,
            profanityAction: profanityAction,
            unrelatedContent: unrelatedContent
        )
        return (projected, analysisUnion)
    }

    private func resolvedEpisodeDuration(audioURL: URL) async -> Double {
        if FixturePrerollAdBands.isAnyEnabled {
            return FixturePrerollAdBands.episodeDuration
        }
        if let engine, engine.duration > 0 {
            return engine.duration
        }
        // Match PlaybackEngine remapping — downloads may be WAVE/MP3 bytes under `.m4a`.
        let playableURL = PlaybackEngine.playableFileURL(for: audioURL)
        if let headerDuration = PlaybackEngine.waveFileDuration(for: playableURL), headerDuration > 0 {
            return headerDuration
        }
        let asset = AVURLAsset(url: playableURL)
        do {
            let loaded = try await asset.load(.duration)
            let seconds = loaded.seconds
            guard seconds.isFinite, seconds > 0 else {
                return engine?.duration ?? 0
            }
            return seconds
        } catch {
            return engine?.duration ?? 0
        }
    }

    private func resolveAudioURL(for episode: Episode) -> URL? {
        if FixtureTranscript.isAnyEnabled {
            // Transcript fixtures seed a non-zero resume position. Use the
            // 120-second fixture for every transcript mode so actual playback
            // cannot immediately finish, retire the session, and make the
            // full-player transcript affordance disappear before it is read.
            return FixtureTranscript.scrollFollowAudioURL() ?? FixtureAudio.bundledURL()
        }
        if FixturePrerollAdBands.isAnyEnabled {
            return FixturePrerollAdBands.bundledURL()
        }
        if FixtureMuteMarkers.isAnyEnabled {
            return FixtureMuteMarkers.bundledURL()
        }
        if isFixtureLibraryMode, !FixtureDownload.isEnabled {
            return FixtureAudio.bundledURL()
        }
        if let localURL = resolvedLocalFileURL(for: episode.id) {
            return localURL
        }
        return episode.audioURL
    }

    private func resolvedLocalFileURL(for episodeID: String) -> URL? {
        if let testDirectory = downloadsDirectoryForTesting {
            return try? DownloadPaths.migrateLegacyLocalFileIfNeeded(
                episodeID: episodeID,
                downloadsDirectory: testDirectory
            )
        }
        return downloadManager.localFileURL(for: episodeID)
    }

    private func isLocalFileURL(_ url: URL) -> Bool {
        url.isFileURL && FileManager.default.fileExists(atPath: url.path)
    }

    private func cleaningApplies(for episode: Episode, feedURL: URL?) -> Bool {
        channelCleaningEnabled(forFeedURL: feedURL)
    }

    private func channelCleaningEnabled(forFeedURL feedURL: URL?) -> Bool {
        if let feedURL {
            return cleaningStore.isChannelCleaningEnabled(forFeedURL: feedURL)
        }
        return cleaningStore.isChannelCleaningEnabled
    }

    private func channelUnrelatedContentEnabled(forFeedURL feedURL: URL?) -> Bool {
        if let feedURL {
            return cleaningStore.isChannelUnrelatedContentEnabled(forFeedURL: feedURL)
        }
        return cleaningStore.isChannelUnrelatedContentEnabled
    }

    private func downloadStateLabel(for episodeID: String) -> String {
        switch downloadManager.state(for: episodeID) {
        case .notDownloaded: return "notDownloaded"
        case .downloading(let progress): return String(format: "downloading(%.2f)", progress)
        case .downloaded: return "downloaded"
        case .failed: return "failed"
        }
    }
}

// MARK: - CarPlay (ADR-016)

extension AppShellModel: CarPlayDependencyProviding {}

extension AppShellModel: EpisodePlaying {
    func play(episodeID: String) {
        if let entry = queueStore.entry(for: episodeID), entry.replayFeedURL != nil {
            stageLocalPlayback(episodeID, context: .queue, mode: .prepared, queuedReplay: entry)
            return
        }
        guard let source = playbackEpisodeLookup(id: episodeID) else { return }
        playEpisode(source.episode, podcastTitle: source.podcastTitle, feedURL: source.feedURL)
        startPlaybackWhenReady()
    }

    func pause() {
        engine?.pause()
        flushPlaybackPosition()
    }

    func seek(to seconds: TimeInterval) {
        engine?.seek(to: seconds)
    }
}
