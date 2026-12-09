//
//  TransferExporter.swift
//  PodWash
//
//  One-time iPhone → Android transfer file (docs/specs/ios-to-android-transfer.md).
//  Reads Core Data, SettingsStore and the preparation preferences; writes nothing.
//  Every timestamp is Unix epoch milliseconds — never JSONEncoder's default
//  reference-date seconds.
//

import CoreData
import Foundation

struct TransferExportFile: Codable, Equatable {
    var format = "podwash.transfer"
    var version = 1
    var exportedAt: Int64
    var source: Source
    var settings: Settings
    var podcasts: [Podcast]
    var episodes: [Episode]
    var queue: [QueueEntry]
    var history: [HistoryEntry]
    var nowPlaying: EpisodeRef?

    struct Source: Codable, Equatable {
        var platform = "ios"
        var appVersion: String
    }

    struct Settings: Codable, Equatable {
        var enabledWordCategories: [String]
        var customWords: [String]
        var cleaningAction: String
        var unrelatedContentEnabled: Bool
        var unrelatedContentAction: String
        var skipPreset: String
        var muteOverlay: String
        var defaultPlaybackSpeed: Float
        var smartAutoplayEnabled: Bool
        var autoDownloadEnabled: Bool
        var cloudProcessingWanted: Bool
    }

    struct Podcast: Codable, Equatable {
        var feedUrl: String
        var title: String
        var collectionId: Int64?
        var subscribedAt: Int64
        var isBinge: Bool
        var lastHeardAt: Int64?
        var cleaningEnabled: Bool
        var unrelatedContentEnabled: Bool
    }

    struct Episode: Codable, Equatable {
        var feedUrl: String
        var episodeId: String
        var positionSeconds: Double
        var isPlayed: Bool
        var dismissedFromAutoplay: Bool
        var wasDownloaded: Bool
        var preparation: String?
        var match: Match
    }

    struct Match: Codable, Equatable {
        var audioUrl: String?
        var title: String
        var pubDate: Int64
    }

    struct QueueEntry: Codable, Equatable {
        var feedUrl: String
        var episodeId: String
        var intent: String
    }

    struct HistoryEntry: Codable, Equatable {
        var feedUrl: String
        var episodeId: String
        var episodeTitle: String
        var showTitle: String
        var publishedAt: Int64
        var audioUrl: String?
        var completedAt: Int64?
        var completedRunId: String?
    }

    struct EpisodeRef: Codable, Equatable {
        var feedUrl: String
        var episodeId: String
    }
}

/// Counts for the export screen.
struct TransferExportSummary: Equatable {
    var shows: Int
    var historyEntries: Int
    var queued: Int
}

struct TransferExporter {
    let context: NSManagedObjectContext
    let settings: SettingsStore
    let preparation: EpisodePreparationPreferences

    func makeFile(now: Date = Date(), appVersion: String = TransferExporter.currentAppVersion) throws -> TransferExportFile {
        try context.performAndWait { try build(now: now, appVersion: appVersion) }
    }

    func export(now: Date = Date(), appVersion: String = TransferExporter.currentAppVersion) throws -> Data {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        return try encoder.encode(makeFile(now: now, appVersion: appVersion))
    }

    /// Writes the export to a temporary file named for today, ready for a share sheet.
    func writeTemporaryFile(now: Date = Date()) throws -> URL {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.dateFormat = "yyyy-MM-dd"
        let url = FileManager.default.temporaryDirectory
            .appendingPathComponent("PodWash-Transfer-\(formatter.string(from: now)).podwash.json")
        try export(now: now).write(to: url, options: .atomic)
        return url
    }

    func summary() throws -> TransferExportSummary {
        let file = try makeFile()
        return TransferExportSummary(shows: file.podcasts.count, historyEntries: file.history.count, queued: file.queue.count)
    }

    static var currentAppVersion: String {
        let info = Bundle.main.infoDictionary
        let short = info?["CFBundleShortVersionString"] as? String ?? "?"
        let build = info?["CFBundleVersion"] as? String ?? "?"
        return "\(short) (\(build))"
    }

    static func epochMs(_ date: Date) -> Int64 {
        Int64((date.timeIntervalSince1970 * 1000).rounded())
    }

    // MARK: - Building

    private func build(now: Date, appVersion: String) throws -> TransferExportFile {
        let podcastRows = try fetch("CDPodcast", sort: [NSSortDescriptor(key: "subscribedAt", ascending: true)])
            .filter { !string($0, "feedURLString").isEmpty }
        let podcasts = podcastRows.map(podcast)

        // Episode ids are unique across feeds on iOS, so the feed comes from the relationship.
        var feedForEpisode: [String: String] = [:]
        var episodes: [TransferExportFile.Episode] = []
        for row in try fetch("CDEpisode", sort: [NSSortDescriptor(key: "id", ascending: true)]) {
            guard let feed = (row.value(forKey: "podcast") as? NSManagedObject).map({ string($0, "feedURLString") }),
                  !feed.isEmpty else { continue }
            let id = string(row, "id")
            feedForEpisode[id] = feed
            if let episode = episode(row, feedUrl: feed) { episodes.append(episode) }
        }

        let queue = try fetch("CDQueueEntry", sort: [NSSortDescriptor(key: "sortIndex", ascending: true)])
            .compactMap { row -> TransferExportFile.QueueEntry? in
                let id = string(row, "episodeID")
                let replayFeed = row.value(forKey: "replayFeedURLString") as? String
                guard let feed = replayFeed ?? feedForEpisode[id] else { return nil }
                return .init(feedUrl: feed, episodeId: id, intent: replayFeed == nil ? "play" : "replay")
            }

        let history = try fetch("CDListeningEntry", sort: [
            NSSortDescriptor(key: "feedURLString", ascending: true),
            NSSortDescriptor(key: "episodeID", ascending: true)
        ]).map { row in
            TransferExportFile.HistoryEntry(
                feedUrl: string(row, "feedURLString"),
                episodeId: string(row, "episodeID"),
                episodeTitle: string(row, "episodeTitle"),
                showTitle: string(row, "showTitle"),
                publishedAt: Self.epochMs(row.value(forKey: "publicationDate") as? Date ?? Date(timeIntervalSince1970: 0)),
                audioUrl: row.value(forKey: "audioURLString") as? String,
                completedAt: (row.value(forKey: "completedAt") as? Date).map(Self.epochMs),
                completedRunId: row.value(forKey: "completedRunID") as? String
            )
        }

        let nowPlaying = try fetch("CDNowPlayingSession", sort: []).first.flatMap { row -> TransferExportFile.EpisodeRef? in
            let id = string(row, "activeEpisodeID")
            guard !id.isEmpty,
                  let feed = (row.value(forKey: "activeFeedURLString") as? String) ?? feedForEpisode[id] else { return nil }
            return .init(feedUrl: feed, episodeId: id)
        }

        return TransferExportFile(
            exportedAt: Self.epochMs(now),
            source: .init(appVersion: appVersion),
            settings: exportSettings(),
            podcasts: podcasts,
            episodes: episodes,
            queue: queue,
            history: history,
            nowPlaying: nowPlaying
        )
    }

    private func podcast(_ row: NSManagedObject) -> TransferExportFile.Podcast {
        TransferExportFile.Podcast(
            feedUrl: string(row, "feedURLString"),
            title: string(row, "title"),
            collectionId: (row.value(forKey: "collectionId") as? NSNumber)?.int64Value,
            subscribedAt: Self.epochMs(row.value(forKey: "subscribedAt") as? Date ?? Date(timeIntervalSince1970: 0)),
            isBinge: bool(row, "isBinge"),
            lastHeardAt: (row.value(forKey: "lastHeardAt") as? Date).map(Self.epochMs),
            cleaningEnabled: bool(row, "channelCleaningEnabled"),
            unrelatedContentEnabled: bool(row, "channelUnrelatedContentEnabled")
        )
    }

    /// Only episodes that differ from their defaults (spec §4.3).
    private func episode(_ row: NSManagedObject, feedUrl: String) -> TransferExportFile.Episode? {
        let id = string(row, "id")
        let position = (row.value(forKey: "playbackPosition") as? NSNumber)?.doubleValue ?? 0
        let played = bool(row, "isPlayed")
        let dismissed = bool(row, "dismissedFromAutoplay")
        let downloaded = string(row, "downloadStateRaw") == "downloaded"
        let prep: String? = preparation.explicitEpisodeIDs.contains(id) ? "explicit"
            : preparation.automaticallySuppressedEpisodeIDs.contains(id) ? "suppressed" : nil
        guard position > 0 || played || dismissed || downloaded || prep != nil else { return nil }
        return TransferExportFile.Episode(
            feedUrl: feedUrl,
            episodeId: id,
            positionSeconds: position,
            isPlayed: played,
            dismissedFromAutoplay: dismissed,
            wasDownloaded: downloaded,
            preparation: prep,
            match: .init(
                audioUrl: row.value(forKey: "audioURLString") as? String,
                title: string(row, "title"),
                pubDate: Self.epochMs(row.value(forKey: "pubDate") as? Date ?? Date(timeIntervalSince1970: 0))
            )
        )
    }

    private func exportSettings() -> TransferExportFile.Settings {
        TransferExportFile.Settings(
            enabledWordCategories: settings.enabledCategoryIDs.sorted(),
            customWords: settings.customWords,
            cleaningAction: settings.defaultCleaningAction.rawValue,
            unrelatedContentEnabled: settings.unrelatedContentEnabled,
            unrelatedContentAction: settings.unrelatedContentAction.rawValue,
            skipPreset: settings.skipPreset.rawValue,
            muteOverlay: settings.muteOverlayMode.rawValue,
            defaultPlaybackSpeed: settings.defaultPlaybackRate,
            smartAutoplayEnabled: settings.smartAutoplayEnabled,
            autoDownloadEnabled: settings.autoDownloadEnabled,
            // Consent itself never transfers; Android asks again (spec §4.1).
            cloudProcessingWanted: settings.canUseCloudTranscriptProcessing
        )
    }

    // MARK: - Core Data helpers (KVC keeps this independent of generated classes)

    private func fetch(_ entity: String, sort: [NSSortDescriptor]) throws -> [NSManagedObject] {
        let request = NSFetchRequest<NSManagedObject>(entityName: entity)
        request.sortDescriptors = sort
        return try context.fetch(request)
    }

    private func string(_ row: NSManagedObject, _ key: String) -> String {
        row.value(forKey: key) as? String ?? ""
    }

    private func bool(_ row: NSManagedObject, _ key: String) -> Bool {
        (row.value(forKey: key) as? NSNumber)?.boolValue ?? false
    }
}
