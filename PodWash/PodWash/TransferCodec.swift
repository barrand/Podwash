//
//  TransferCodec.swift
//  PodWash
//
//  The device transfer document on the wire (docs/specs/device-transfer.md §2–§4):
//  UTF-8 JSON, raw DEFLATE. `NSData.compressed(using: .zlib)` writes raw DEFLATE
//  (RFC 1951) with no zlib header, which is what Android's `nowrap` reads.
//

import Foundation

/// The transfer document as a receiver reads it. Every key except `format` and
/// `version` is optional: a missing one keeps this phone's own value, and unknown
/// keys (such as the contract fixture's `expected`) are ignored.
nonisolated struct TransferDocument: Decodable, Equatable, Sendable {
    var format: String
    var version: Int
    var exportedAt: Int64?
    var source: Source?
    var settings: Settings?
    var podcasts: [Podcast]?
    var episodes: [Episode]?
    var queue: [QueueEntry]?
    var history: [HistoryEntry]?
    var nowPlaying: EpisodeRef?

    var allPodcasts: [Podcast] { podcasts ?? [] }
    var allEpisodes: [Episode] { episodes ?? [] }
    var allQueue: [QueueEntry] { queue ?? [] }
    var allHistory: [HistoryEntry] { history ?? [] }

    nonisolated struct Source: Decodable, Equatable, Sendable {
        var platform: String?
        var appVersion: String?
    }

    nonisolated struct Settings: Decodable, Equatable, Sendable {
        var enabledWordCategories: [String]?
        var customWords: [String]?
        var cleaningAction: String?
        var unrelatedContentEnabled: Bool?
        var unrelatedContentAction: String?
        var skipPreset: String?
        var muteOverlay: String?
        var defaultPlaybackSpeed: Double?
        var smartAutoplayEnabled: Bool?
        var autoDownloadEnabled: Bool?
        /// The sender had cloud ad detection on with consent. Never written as consent.
        var cloudProcessingWanted: Bool?
    }

    nonisolated struct Podcast: Decodable, Equatable, Sendable {
        var feedUrl: String
        var title: String?
        var collectionId: Int64?
        var subscribedAt: Int64?
        var isBinge: Bool?
        var lastHeardAt: Int64?
        var cleaningEnabled: Bool?
        /// iOS per-show ad toggle; Android senders omit it and the receiver keeps its own.
        var unrelatedContentEnabled: Bool?
    }

    nonisolated struct Episode: Decodable, Equatable, Sendable {
        var feedUrl: String
        var episodeId: String
        var positionSeconds: Double?
        var isPlayed: Bool?
        var dismissedFromAutoplay: Bool?
        var wasDownloaded: Bool?
        /// `explicit` | `suppressed` | absent.
        var preparation: String?
        var match: Match?
    }

    nonisolated struct Match: Decodable, Equatable, Sendable {
        var audioUrl: String?
        var title: String?
        var pubDate: Int64?
    }

    nonisolated struct QueueEntry: Decodable, Equatable, Sendable {
        var feedUrl: String
        var episodeId: String
        var intent: String?

        var isReplay: Bool { intent?.lowercased() == "replay" }
    }

    nonisolated struct HistoryEntry: Decodable, Equatable, Sendable {
        var feedUrl: String
        var episodeId: String
        var episodeTitle: String?
        var showTitle: String?
        var publishedAt: Int64?
        var audioUrl: String?
        var completedAt: Int64?
        var completedRunId: String?
    }

    nonisolated struct EpisodeRef: Decodable, Equatable, Sendable {
        var feedUrl: String
        var episodeId: String
    }
}

/// Counts for the send screen and the receiver's preview.
nonisolated struct TransferCounts: Equatable, Sendable {
    var shows: Int
    var historyEntries: Int
    var queued: Int

    /// "42 shows · 1,318 history entries · 7 in Up Next" (spec §7).
    var line: String {
        func count(_ n: Int, _ one: String, _ many: String) -> String {
            "\(n.formatted()) \(n == 1 ? one : many)"
        }
        return [
            count(shows, "show", "shows"),
            count(historyEntries, "history entry", "history entries"),
            "\(queued.formatted()) in Up Next",
        ].joined(separator: " · ")
    }
}

extension TransferDocument {
    nonisolated var counts: TransferCounts {
        TransferCounts(
            shows: allPodcasts.filter { !$0.feedUrl.isEmpty }.count,
            historyEntries: allHistory.count,
            queued: allQueue.count
        )
    }
}

enum TransferCodecError: Error, Equatable {
    /// Not a PodWash transfer: bad DEFLATE, bad JSON, or another `format`.
    case unreadable
    /// Written by a newer PodWash than this one.
    case newerVersion
    /// More than the 4 MiB the server accepts.
    case tooLarge

    var message: String {
        switch self {
        case .unreadable: return "This transfer couldn't be read. Make a new code on your other phone and try again."
        case .newerVersion: return "Update PodWash on this phone, then try again."
        case .tooLarge: return "Your library is too large to send."
        }
    }
}

enum TransferCodec {
    static let format = "podwash.transfer"
    static let maxVersion = 1
    /// The relay's limit after compression (contracts/transfer/relay.v1.json `payload.maxBytes`).
    static let maxCompressedBytes = 4_194_304

    // MARK: - JSON

    static func json(_ file: TransferExportFile) throws -> Data {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        return try encoder.encode(file)
    }

    /// Rejects other formats and newer versions before decoding the sections.
    static func document(fromJSON data: Data) throws -> TransferDocument {
        struct Header: Decodable {
            var format: String?
            var version: Int?
        }
        let decoder = JSONDecoder()
        guard let header = try? decoder.decode(Header.self, from: data),
              header.format == format,
              let version = header.version
        else { throw TransferCodecError.unreadable }
        guard version <= maxVersion else { throw TransferCodecError.newerVersion }
        do {
            return try decoder.decode(TransferDocument.self, from: data)
        } catch {
            throw TransferCodecError.unreadable
        }
    }

    // MARK: - Wire (raw DEFLATE)

    static func encode(_ file: TransferExportFile) throws -> Data {
        let compressed = try deflate(json(file))
        guard compressed.count <= maxCompressedBytes else { throw TransferCodecError.tooLarge }
        return compressed
    }

    static func decode(_ wire: Data) throws -> TransferDocument {
        try document(fromJSON: inflate(wire))
    }

    static func deflate(_ data: Data) throws -> Data {
        try (data as NSData).compressed(using: .zlib) as Data
    }

    static func inflate(_ data: Data) throws -> Data {
        do {
            return try (data as NSData).decompressed(using: .zlib) as Data
        } catch {
            throw TransferCodecError.unreadable
        }
    }
}
