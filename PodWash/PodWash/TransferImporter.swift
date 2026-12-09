//
//  TransferImporter.swift
//  PodWash
//
//  Imports a transfer document from another phone (docs/specs/device-transfer.md
//  §8). Subscribes to each show, then applies the listener state in one Core Data
//  save. Every write is an upsert or a union by key, so importing a document twice
//  has the same effect as importing it once. Nothing already here is removed.
//
//  Port of the Android receiver (android/.../data/transfer/TransferImporter.kt).
//

import CoreData
import Foundation

/// An episode as the transfer names it: `(feedUrl, episodeId)`.
nonisolated struct TransferEpisodeKey: Hashable, Sendable {
    let feedUrl: String
    let episodeId: String
}

nonisolated enum TransferFeedFailure: Equatable, Sendable {
    case network
    case malformedFeed
    case persistence
}

/// What an import did, for the result screen.
struct TransferImportReport: Equatable {
    /// Feeds that are subscribed after the import, in document order.
    var subscribed: [String]
    /// Feeds that could not be fetched, in document order. Their history still imported. Offer Retry.
    var failedFeeds: [String]
    var failureReasons: [String: TransferFeedFailure]
    var matchedEpisodes: Int
    /// Episodes found by audio URL or title + date after their id changed.
    var remapped: [TransferEpisodeKey: TransferEpisodeKey]
    /// Episodes of fetched feeds that the feed no longer lists.
    var unmatchedEpisodes: [TransferDocument.Episode]
    var queued: Int
    var historyImported: Int
    /// Matched, unplayed episodes that were downloaded on the other phone.
    var downloadRequests: [TransferEpisodeKey]
    var nowPlayingRestored: Bool
    /// Show the cloud consent prompt: the other phone had cloud ad detection on.
    var askCloudConsent: Bool
}

/// Listener intent that lives outside Core Data. The app routes it through its
/// preparation planner; tests record it.
struct TransferImportHooks {
    var requestExplicitPreparation: (String) -> Void = { _ in }
    var suppressAutomaticPreparation: (String) -> Void = { _ in }
    /// A listener download (spec §4.3 `wasDownloaded`), not an automatic one.
    var requestDownload: (String) -> Void = { _ in }
    /// Called after a successful import so live screens reload.
    var didApply: (TransferImportReport) -> Void = { _ in }

    /// Writes preparation intent straight to the preferences store (no live planner).
    static func preferences(
        _ store: EpisodePreparationPreferencesStore,
        requestDownload: @escaping (String) -> Void = { _ in }
    ) -> TransferImportHooks {
        TransferImportHooks(
            requestExplicitPreparation: { store.addExplicit($0) },
            suppressAutomaticPreparation: { id in
                store.removeExplicit(id)
                store.suppressAutomatic(id)
            },
            requestDownload: requestDownload
        )
    }
}

final class TransferImporter {
    static let dayMs: Int64 = 24 * 60 * 60 * 1000

    nonisolated(unsafe) private let context: NSManagedObjectContext
    private let podcastStore: PodcastStore
    private let settings: SettingsStore
    private let parser: RSSParser
    private let feedRefreshCoordinator: FeedRefreshCoordinator?
    private let hooks: TransferImportHooks
    private let maxConcurrentFeeds: Int

    init(
        context: NSManagedObjectContext,
        podcastStore: PodcastStore,
        settings: SettingsStore,
        parser: RSSParser = RSSParser(),
        feedRefreshCoordinator: FeedRefreshCoordinator? = nil,
        hooks: TransferImportHooks = TransferImportHooks(),
        maxConcurrentFeeds: Int = 4
    ) {
        self.context = context
        self.podcastStore = podcastStore
        self.settings = settings
        self.parser = parser
        self.feedRefreshCoordinator = feedRefreshCoordinator
        self.hooks = hooks
        self.maxConcurrentFeeds = max(1, maxConcurrentFeeds)
    }

    // Avoid MainActor/TaskLocal deinit crash (same pattern as QueueStore).
    nonisolated deinit {}

    /// The preview warns that the other phone's progress replaces what is here.
    var hasSubscriptions: Bool { podcastStore.subscriptionCount > 0 }

    /// - Parameters:
    ///   - onlyFeeds: retry just these feeds. Settings and history are not applied
    ///     again, and only these feeds' shows, episodes, queue entries and now
    ///     playing are.
    ///   - onProgress: (feeds done, feeds total) while subscribing.
    func importDocument(
        _ document: TransferDocument,
        onlyFeeds: Set<String>? = nil,
        onProgress: (Int, Int) -> Void = { _, _ in }
    ) async throws -> TransferImportReport {
        let inScope: (String) -> Bool = { feed in onlyFeeds.map { $0.contains(feed) } ?? true }
        var seenFeeds = Set<String>()
        let podcasts = document.allPodcasts.filter {
            !$0.feedUrl.isEmpty && inScope($0.feedUrl) && seenFeeds.insert($0.feedUrl).inserted
        }

        let failures = await subscribeAll(podcasts.map(\.feedUrl), onProgress: onProgress)
        let subscribed = podcasts.map(\.feedUrl).filter { failures[$0] == nil }
        let subscribedSet = Set(subscribed)

        var report = TransferImportReport(
            subscribed: subscribed,
            failedFeeds: podcasts.map(\.feedUrl).filter { failures[$0] != nil },
            failureReasons: failures,
            matchedEpisodes: 0,
            remapped: [:],
            unmatchedEpisodes: [],
            queued: 0,
            historyImported: 0,
            downloadRequests: [],
            nowPlayingRestored: false,
            askCloudConsent: false
        )
        var explicitIDs: [String] = []
        var suppressedIDs: [String] = []

        do {
            applyPodcasts(podcasts.filter { subscribedSet.contains($0.feedUrl) })
            let matcher = TransferEpisodeMatcher(context: context, subscribed: subscribedSet)

            var matchedKeys: [TransferEpisodeKey: TransferEpisodeKey] = [:]
            for episode in document.allEpisodes where inScope(episode.feedUrl) && subscribedSet.contains(episode.feedUrl) {
                guard let row = matcher.match(feedUrl: episode.feedUrl, episodeId: episode.episodeId, hints: episode.match),
                      let id = row.id, !id.isEmpty
                else {
                    report.unmatchedEpisodes.append(episode)
                    continue
                }
                let key = TransferEpisodeKey(feedUrl: episode.feedUrl, episodeId: id)
                matchedKeys[TransferEpisodeKey(feedUrl: episode.feedUrl, episodeId: episode.episodeId)] = key
                let position = episode.positionSeconds ?? 0
                row.playbackPosition = position.isFinite ? max(0, position) : 0
                row.isPlayed = episode.isPlayed ?? false
                row.dismissedFromAutoplay = episode.dismissedFromAutoplay ?? false
                switch episode.preparation?.lowercased() {
                case "explicit": explicitIDs.append(id)
                case "suppressed": suppressedIDs.append(id)
                default: break
                }
                if episode.wasDownloaded == true, episode.isPlayed != true, !report.downloadRequests.contains(key) {
                    report.downloadRequests.append(key)
                }
            }
            report.matchedEpisodes = matchedKeys.count
            report.remapped = matchedKeys.filter { $0.key != $0.value }

            if onlyFeeds == nil {
                report.historyImported = try applyHistory(document.allHistory, matcher: matcher)
            }
            report.queued = try applyQueue(
                document.allQueue.filter { inScope($0.feedUrl) },
                matcher: matcher,
                matchedKeys: matchedKeys
            )
            report.nowPlayingRestored = try applyNowPlaying(
                document.nowPlaying.flatMap { inScope($0.feedUrl) ? $0 : nil },
                matcher: matcher,
                matchedKeys: matchedKeys
            )
            if context.hasChanges { try context.save() }
        } catch {
            context.rollback()
            throw error
        }

        if onlyFeeds == nil, let sent = document.settings {
            applySettings(sent)
            report.askCloudConsent = sent.cloudProcessingWanted == true && !settings.canUseCloudTranscriptProcessing
        }

        for id in explicitIDs { hooks.requestExplicitPreparation(id) }
        for id in suppressedIDs { hooks.suppressAutomaticPreparation(id) }
        for key in report.downloadRequests { hooks.requestDownload(key.episodeId) }
        hooks.didApply(report)
        return report
    }

    // MARK: - Subscribing

    private func subscribeAll(
        _ feeds: [String],
        onProgress: (Int, Int) -> Void
    ) async -> [String: TransferFeedFailure] {
        var failures: [String: TransferFeedFailure] = [:]
        var next = 0
        var done = 0
        onProgress(0, feeds.count)
        await withTaskGroup(of: (String, TransferFeedFailure?).self) { group in
            while next < feeds.count, next < maxConcurrentFeeds {
                let feed = feeds[next]
                next += 1
                group.addTask { (feed, await self.subscribe(feedUrl: feed)) }
            }
            while let result = await group.next() {
                done += 1
                onProgress(done, feeds.count)
                // A show that was already subscribed stays usable even when this refresh failed.
                if let failure = result.1, !isSubscribed(result.0) {
                    failures[result.0] = failure
                }
                if next < feeds.count {
                    let feed = feeds[next]
                    next += 1
                    group.addTask { (feed, await self.subscribe(feedUrl: feed)) }
                }
            }
        }
        return failures
    }

    /// Fetches the feed fresh. A new show is subscribed; a show already here gets
    /// the same non-destructive merge as a feed refresh.
    private func subscribe(feedUrl: String) async -> TransferFeedFailure? {
        guard let url = URL(string: feedUrl) else { return .malformedFeed }
        do {
            let feed = try await parser.parse(url: url)
            if podcastStore.isSubscribed(feedURL: url) {
                try podcastStore.mergeRefreshedFeed(feed, feedURL: url)
            } else {
                try podcastStore.save(feed, feedURL: url)
            }
            await feedRefreshCoordinator?.recordSuccessfulValidation(feedURL: url)
            return nil
        } catch let error as RSSParserError {
            return error == .networkFailure ? .network : .malformedFeed
        } catch {
            return .persistence
        }
    }

    private func isSubscribed(_ feedUrl: String) -> Bool {
        guard let url = URL(string: feedUrl) else { return false }
        return podcastStore.isSubscribed(feedURL: url)
    }

    // MARK: - Applying state

    private func applyPodcasts(_ podcasts: [TransferDocument.Podcast]) {
        for sent in podcasts {
            guard let row = fetchPodcast(sent.feedUrl) else { continue }
            // Subscribing stamped "now"; keep whichever subscription is older.
            if let subscribedAt = sent.subscribedAt {
                let sentDate = Self.date(epochMs: subscribedAt)
                if let current = row.subscribedAt {
                    if sentDate < current { row.subscribedAt = sentDate }
                } else {
                    row.subscribedAt = sentDate
                }
            }
            if row.collectionId == nil, let collectionId = sent.collectionId {
                row.collectionId = NSNumber(value: collectionId)
            }
            if let isBinge = sent.isBinge { row.isBinge = isBinge }
            if let lastHeardAt = sent.lastHeardAt {
                let sentDate = Self.date(epochMs: lastHeardAt)
                if let current = row.lastHeardAt {
                    if sentDate > current { row.lastHeardAt = sentDate }
                } else {
                    row.lastHeardAt = sentDate
                }
            }
            if let cleaning = sent.cleaningEnabled { row.channelCleaningEnabled = cleaning }
            if let unrelated = sent.unrelatedContentEnabled { row.channelUnrelatedContentEnabled = unrelated }
        }
    }

    /// Union by key; on a clash the later completion wins (an undated row loses to a dated one).
    private func applyHistory(_ entries: [TransferDocument.HistoryEntry], matcher: TransferEpisodeMatcher) throws -> Int {
        var count = 0
        for sent in entries where !sent.feedUrl.isEmpty && !sent.episodeId.isEmpty {
            let hints = TransferDocument.Match(audioUrl: sent.audioUrl, title: sent.episodeTitle, pubDate: sent.publishedAt)
            var episodeID = sent.episodeId
            if let id = matcher.match(feedUrl: sent.feedUrl, episodeId: sent.episodeId, hints: hints)?.id, !id.isEmpty {
                episodeID = id
            }
            let existing = try fetchHistory(feedUrl: sent.feedUrl, episodeId: episodeID)
            if let existing {
                let current = existing.completedAt.map(TransferExporter.epochMs) ?? Int64.min
                if current >= (sent.completedAt ?? Int64.min) {
                    count += 1
                    continue
                }
            }
            let row: CDListeningEntry
            if let existing {
                row = existing
            } else {
                guard let entity = NSEntityDescription.entity(forEntityName: "CDListeningEntry", in: context) else {
                    throw TransferImportError.storeUnavailable
                }
                row = CDListeningEntry(entity: entity, insertInto: context)
            }
            row.feedURLString = sent.feedUrl
            row.episodeID = episodeID
            row.episodeTitle = sent.episodeTitle ?? existing?.episodeTitle ?? ""
            row.showTitle = sent.showTitle ?? existing?.showTitle ?? ""
            row.publicationDate = sent.publishedAt.map(Self.date(epochMs:))
                ?? existing?.publicationDate
                ?? Date(timeIntervalSince1970: 0)
            row.audioURLString = sent.audioUrl
            row.completedAt = sent.completedAt.map(Self.date(epochMs:))
            row.completedRunID = sent.completedRunId
            count += 1
        }
        return count
    }

    /// Replaces an empty queue; otherwise appends what is not queued yet. Entries
    /// whose episode did not match are dropped, except replays of an episode that
    /// is in History.
    private func applyQueue(
        _ entries: [TransferDocument.QueueEntry],
        matcher: TransferEpisodeMatcher,
        matchedKeys: [TransferEpisodeKey: TransferEpisodeKey]
    ) throws -> Int {
        let request = CDQueueEntry.fetchRequest()
        request.sortDescriptors = [NSSortDescriptor(key: "sortIndex", ascending: true)]
        let existing = try context.fetch(request)
        var taken = Set(existing.compactMap(\.episodeID))
        var order = (existing.map { Int($0.sortIndex) }.max() ?? -1) + 1
        var added = 0
        for sent in entries {
            let from = TransferEpisodeKey(feedUrl: sent.feedUrl, episodeId: sent.episodeId)
            let episodeID: String
            if let key = matchedKeys[from] {
                episodeID = key.episodeId
            } else if let id = matcher.match(feedUrl: sent.feedUrl, episodeId: sent.episodeId, hints: nil)?.id, !id.isEmpty {
                episodeID = id
            } else if sent.isReplay, try fetchHistory(feedUrl: sent.feedUrl, episodeId: sent.episodeId) != nil {
                episodeID = sent.episodeId
            } else {
                continue
            }
            guard taken.insert(episodeID).inserted else { continue }
            let entry = CDQueueEntry(context: context)
            entry.episodeID = episodeID
            entry.sortIndex = Int32(order)
            entry.replayFeedURLString = sent.isReplay ? sent.feedUrl : nil
            order += 1
            added += 1
        }
        return added
    }

    /// Restores the other phone's current episode only when nothing is playing here.
    private func applyNowPlaying(
        _ ref: TransferDocument.EpisodeRef?,
        matcher: TransferEpisodeMatcher,
        matchedKeys: [TransferEpisodeKey: TransferEpisodeKey]
    ) throws -> Bool {
        guard let ref else { return false }
        let request = CDNowPlayingSession.fetchRequest()
        request.fetchLimit = 1
        let session = try context.fetch(request).first
        if let current = session?.activeEpisodeID, !current.isEmpty { return false }
        let from = TransferEpisodeKey(feedUrl: ref.feedUrl, episodeId: ref.episodeId)
        guard let episodeID = matchedKeys[from]?.episodeId
            ?? matcher.match(feedUrl: ref.feedUrl, episodeId: ref.episodeId, hints: nil)?.id,
            !episodeID.isEmpty
        else { return false }
        let row = session ?? CDNowPlayingSession(context: context)
        row.activeEpisodeID = episodeID
        row.activeFeedURLString = ref.feedUrl
        // The playback run is not sent; playback starts a new one.
        row.playbackRunID = nil
        return true
    }

    /// Cloud consent is never written: it stays explicit on this phone.
    private func applySettings(_ sent: TransferDocument.Settings) {
        if let categories = sent.enabledWordCategories {
            let wanted = Set(categories).intersection(WordCategories.allIDs)
            for id in WordCategories.allIDs where settings.isCategoryEnabled(id) != wanted.contains(id) {
                settings.setCategoryEnabled(id, wanted.contains(id))
            }
        }
        if let words = sent.customWords {
            let normalized = words.map(WordMatcher.normalize).filter { !$0.isEmpty }
            if settings.customWords != Self.unique(normalized) {
                for word in settings.customWords { settings.removeCustomWord(word) }
                for word in normalized { settings.addCustomWord(word) }
            }
        }
        if let action = sent.cleaningAction.flatMap(Self.cleaningAction) {
            settings.defaultCleaningAction = action
        }
        if let enabled = sent.unrelatedContentEnabled {
            settings.unrelatedContentEnabled = enabled
        }
        if let action = sent.unrelatedContentAction.flatMap(Self.cleaningAction) {
            settings.unrelatedContentAction = action
        }
        if let preset = sent.skipPreset.flatMap({ SkipPreset(rawValue: $0.lowercased()) }), settings.skipPreset != preset {
            settings.skipPreset = preset
        }
        if let overlay = sent.muteOverlay.flatMap({ MuteOverlayMode(rawValue: $0.lowercased()) }) {
            settings.muteOverlayMode = overlay
        }
        if let speed = sent.defaultPlaybackSpeed, speed.isFinite, speed > 0 {
            // SettingsStore snaps the rate to PlaybackEngine.supportedRates.
            settings.defaultPlaybackRate = Float(speed)
        }
        if let smart = sent.smartAutoplayEnabled {
            settings.smartAutoplayEnabled = smart
        }
        if let autoDownload = sent.autoDownloadEnabled {
            settings.autoDownloadEnabled = autoDownload
        }
    }

    // MARK: - Helpers

    private func fetchPodcast(_ feedUrl: String) -> CDPodcast? {
        let request = CDPodcast.fetchRequest()
        request.predicate = NSPredicate(format: "feedURLString == %@", feedUrl)
        request.fetchLimit = 1
        return try? context.fetch(request).first
    }

    private func fetchHistory(feedUrl: String, episodeId: String) throws -> CDListeningEntry? {
        let request = CDListeningEntry.fetchRequest()
        request.predicate = NSPredicate(format: "feedURLString == %@ AND episodeID == %@", feedUrl, episodeId)
        request.fetchLimit = 1
        return try context.fetch(request).first
    }

    private static func cleaningAction(_ raw: String) -> SettingsCleaningAction? {
        SettingsCleaningAction(rawValue: raw.lowercased())
    }

    private static func unique(_ words: [String]) -> [String] {
        var seen = Set<String>()
        return words.filter { seen.insert($0).inserted }
    }

    static func date(epochMs: Int64) -> Date {
        Date(timeIntervalSince1970: TimeInterval(epochMs) / 1000)
    }
}

enum TransferImportError: Error {
    case storeUnavailable
}

/// Finds a sent episode among a subscribed feed's episodes: by id, else by a
/// unique audio URL, else by a unique title published within a day (spec §4.3).
private final class TransferEpisodeMatcher {
    nonisolated(unsafe) private let context: NSManagedObjectContext
    private let subscribed: Set<String>
    private var episodesByFeed: [String: [CDEpisode]] = [:]

    init(context: NSManagedObjectContext, subscribed: Set<String>) {
        self.context = context
        self.subscribed = subscribed
    }

    nonisolated deinit {}

    func match(feedUrl: String, episodeId: String, hints: TransferDocument.Match?) -> CDEpisode? {
        guard subscribed.contains(feedUrl) else { return nil }
        let episodes = episodes(for: feedUrl)
        if let hit = episodes.first(where: { $0.id == episodeId }) { return hit }
        guard let hints else { return nil }
        if let audioUrl = hints.audioUrl, !audioUrl.trimmingCharacters(in: .whitespaces).isEmpty {
            let hits = episodes.filter { $0.audioURLString == audioUrl }
            if hits.count == 1 { return hits.first }
        }
        guard let title = hints.title?.trimmingCharacters(in: .whitespacesAndNewlines), !title.isEmpty,
              let pubDate = hints.pubDate
        else { return nil }
        let hits = episodes.filter { row in
            guard let rowDate = row.pubDate,
                  (row.title ?? "").trimmingCharacters(in: .whitespacesAndNewlines) == title
            else { return false }
            return abs(TransferExporter.epochMs(rowDate) - pubDate) <= TransferImporter.dayMs
        }
        return hits.count == 1 ? hits.first : nil
    }

    private func episodes(for feedUrl: String) -> [CDEpisode] {
        if let cached = episodesByFeed[feedUrl] { return cached }
        let request = CDPodcast.fetchRequest()
        request.predicate = NSPredicate(format: "feedURLString == %@", feedUrl)
        request.fetchLimit = 1
        let rows = (try? context.fetch(request).first)?.episodes?.array as? [CDEpisode] ?? []
        episodesByFeed[feedUrl] = rows
        return rows
    }
}
