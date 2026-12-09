//
//  TransferImporterTests.swift
//  PodWashTests
//
//  Imports contracts/transfer/transfer.v1.json against canned feeds and checks
//  the fixture's `expected` goldens (docs/specs/device-transfer.md §8, §11). The
//  canned feeds match the Android TransferImporterTest: alpha serves alpha-1 and
//  alpha-2, beta serves beta-new-guid (audio beta-1.mp3) and beta-2, and gone
//  fails with a network error.
//

import CoreData
import XCTest
@testable import PodWash

/// Serves canned RSS by feed URL; any other URL fails like a dropped connection.
private struct CannedFeedFetcher: FeedFetching {
    let bodies: [String: Data]

    func data(from url: URL) async throws -> Data {
        guard let body = bodies[url.absoluteString] else { throw RSSParserError.networkFailure }
        return body
    }
}

private final class DownloadRecorder {
    var episodeIDs: [String] = []
}

@MainActor
final class TransferImporterTests: XCTestCase {
    private let alpha = "https://fixture.podwash.tests/transfer/alpha"
    private let beta = "https://fixture.podwash.tests/transfer/beta"
    private let gone = "https://fixture.podwash.tests/transfer/gone"
    private let unsubscribed = "https://fixture.podwash.tests/transfer/unsubscribed"

    private var suiteName: String!
    private var defaults: UserDefaults!
    private var controller: PersistenceController!
    private var settings: SettingsStore!
    private var preferences: EpisodePreparationPreferencesStore!
    private var downloads: DownloadRecorder!

    override func setUp() {
        super.setUp()
        suiteName = "podwash.transfer.import.tests.\(UUID().uuidString)"
        defaults = UserDefaults(suiteName: suiteName)
        controller = PersistenceController.inMemory()
        settings = SettingsStore(userDefaults: defaults)
        preferences = EpisodePreparationPreferencesStore(defaults: defaults)
        downloads = DownloadRecorder()
    }

    override func tearDown() {
        defaults.removePersistentDomain(forName: suiteName)
        super.tearDown()
    }

    // MARK: - Fixture

    private func fixtureData() throws -> Data {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .appendingPathComponent("contracts/transfer/transfer.v1.json")
        return try Data(contentsOf: url)
    }

    private func fixture() throws -> TransferDocument {
        try TransferCodec.document(fromJSON: fixtureData())
    }

    private func expected() throws -> [String: Any] {
        let root = try XCTUnwrap(JSONSerialization.jsonObject(with: fixtureData()) as? [String: Any])
        return try XCTUnwrap(root["expected"] as? [String: Any])
    }

    private struct Item {
        let guid: String
        let title: String
        let pubDate: String
        let audio: String
    }

    private func feedXML(_ title: String, _ items: [Item]) -> Data {
        var xml = "<rss version=\"2.0\"><channel><title>\(title)</title>"
        for item in items {
            xml += "<item><title>\(item.title)</title><guid>\(item.guid)</guid><pubDate>\(item.pubDate)</pubDate>"
            xml += "<enclosure url=\"https://fixture.podwash.tests/audio/\(item.audio).mp3\" length=\"10\" type=\"audio/mpeg\"/></item>"
        }
        xml += "</channel></rss>"
        return Data(xml.utf8)
    }

    private var alphaFeed: Data {
        feedXML("Alpha Show", [
            Item(guid: "alpha-1", title: "Alpha One", pubDate: "Mon, 24 Nov 2025 16:00:00 +0000", audio: "alpha-1"),
            Item(guid: "alpha-2", title: "Alpha Two", pubDate: "Thu, 13 Nov 2025 02:13:20 +0000", audio: "alpha-2"),
        ])
    }

    private var betaFeed: Data {
        feedXML("Beta Show", [
            // The publisher changed this episode's GUID; the audio URL still matches.
            Item(guid: "beta-new-guid", title: "Beta One", pubDate: "Sun, 30 Nov 2025 10:53:20 +0000", audio: "beta-1"),
            Item(guid: "beta-2", title: "Beta Two", pubDate: "Mon, 01 Dec 2025 14:40:00 +0000", audio: "beta-2"),
        ])
    }

    private var goneFeed: Data {
        feedXML("Gone Show", [
            Item(guid: "gone-1", title: "Gone One", pubDate: "Mon, 24 Nov 2025 16:00:00 +0000", audio: "gone-1"),
        ])
    }

    private func importer(serving bodies: [String: Data]? = nil) -> TransferImporter {
        let recorder = downloads!
        return TransferImporter(
            context: controller.viewContext,
            podcastStore: PodcastStore(context: controller.viewContext, retaining: controller),
            settings: settings,
            parser: RSSParser(fetcher: CannedFeedFetcher(bodies: bodies ?? [alpha: alphaFeed, beta: betaFeed])),
            hooks: .preferences(preferences, requestDownload: { recorder.episodeIDs.append($0) })
        )
    }

    // MARK: - Goldens

    func testFixtureImportMatchesContractGoldens() async throws {
        let expected = try expected()
        let report = try await importer().importDocument(fixture())

        XCTAssertEqual(report.subscribed, expected["subscribed"] as? [String])
        XCTAssertEqual(report.failedFeeds, expected["failedFeeds"] as? [String])
        XCTAssertEqual(report.failureReasons[gone], .network)
        XCTAssertEqual(report.matchedEpisodes, (expected["matchedEpisodes"] as? NSNumber)?.intValue)
        let remapped = try XCTUnwrap(expected["remapped"] as? [String: String])
        XCTAssertEqual(
            report.remapped,
            Dictionary(uniqueKeysWithValues: remapped.map {
                (TransferEpisodeKey(feedUrl: beta, episodeId: $0.key), TransferEpisodeKey(feedUrl: beta, episodeId: $0.value))
            })
        )
        XCTAssertEqual(report.unmatchedEpisodes.map(\.episodeId), expected["unmatchedEpisodes"] as? [String])
        XCTAssertEqual(report.historyImported, (expected["historyRows"] as? NSNumber)?.intValue)
        XCTAssertEqual(report.downloadRequests.map(\.episodeId), expected["downloadRequests"] as? [String])
        XCTAssertEqual(downloads.episodeIDs, expected["downloadRequests"] as? [String])
        XCTAssertTrue(report.nowPlayingRestored)
        XCTAssertEqual(report.askCloudConsent, expected["askCloudConsent"] as? Bool)

        let queue = QueueStore(context: controller.viewContext).entries().map {
            [$0.episodeID, $0.replayFeedURL == nil ? "PLAY" : "REPLAY"]
        }
        XCTAssertEqual(queue, expected["queue"] as? [[String]])
        XCTAssertEqual(try rows("CDQueueEntry", sortedBy: "sortIndex").map { int($0, "sortIndex") }, [0, 1, 2])
    }

    func testListenerStateLandsOnMatchedEpisodes() async throws {
        _ = try await importer().importDocument(fixture())

        let a = try XCTUnwrap(podcast(alpha))
        XCTAssertEqual(a.value(forKey: "subscribedAt") as? Date, Date(timeIntervalSince1970: 1_700_000_000))
        XCTAssertTrue(bool(a, "isBinge"))
        XCTAssertEqual(a.value(forKey: "lastHeardAt") as? Date, Date(timeIntervalSince1970: 1_765_100_000))
        XCTAssertEqual((a.value(forKey: "collectionId") as? NSNumber)?.int64Value, 111)
        XCTAssertTrue(bool(a, "channelCleaningEnabled"))
        XCTAssertFalse(bool(try XCTUnwrap(podcast(beta)), "channelCleaningEnabled"))
        XCTAssertNil(try podcast(gone))

        let one = try XCTUnwrap(episode("alpha-1"))
        XCTAssertEqual(double(one, "playbackPosition"), 1234.5)
        XCTAssertFalse(bool(one, "isPlayed"))
        XCTAssertTrue(preferences.preferences.explicitEpisodeIDs.contains("alpha-1"))

        let two = try XCTUnwrap(episode("alpha-2"))
        XCTAssertTrue(bool(two, "isPlayed"))
        XCTAssertTrue(bool(two, "dismissedFromAutoplay"))

        XCTAssertEqual(double(try XCTUnwrap(episode("beta-new-guid")), "playbackPosition"), 60)
        XCTAssertNil(try episode("beta-old-guid"))
        XCTAssertTrue(preferences.preferences.automaticallySuppressedEpisodeIDs.contains("beta-2"))

        let history = ListeningHistoryStore(context: controller.viewContext)
        XCTAssertEqual(
            history.entry(for: .init(feedURL: try url(alpha), episodeID: "alpha-2"))?.completedAt,
            Date(timeIntervalSince1970: 1_765_000_000)
        )
        let beta0 = try XCTUnwrap(history.entry(for: .init(feedURL: try url(beta), episodeID: "beta-0")))
        XCTAssertNil(beta0.completedAt)
        // History of an unsubscribed show is kept as is.
        XCTAssertEqual(
            history.entry(for: .init(feedURL: try url(unsubscribed), episodeID: "old-1"))?.episode.title,
            "Old Show Finale"
        )

        let session = NowPlayingSessionStore(context: controller.viewContext)
        XCTAssertEqual(session.activeEpisodeID(), "alpha-1")
        XCTAssertEqual(session.activeFeedURL()?.absoluteString, alpha)
        XCTAssertNil(session.playbackRunID())
    }

    func testSettingsMapAndConsentIsNeverGranted() async throws {
        _ = try await importer().importDocument(fixture())

        XCTAssertEqual(settings.enabledCategoryIDs, ["dWord", "fWord", "godsName"])
        XCTAssertEqual(settings.customWords, ["heck", "gosh"])
        XCTAssertEqual(settings.defaultCleaningAction, .skip)
        XCTAssertTrue(settings.unrelatedContentEnabled)
        XCTAssertEqual(settings.unrelatedContentAction, .mute)
        XCTAssertEqual(settings.skipPreset, .more)
        XCTAssertEqual(settings.muteOverlayMode, .quack)
        XCTAssertEqual(settings.defaultPlaybackRate, 1.5)
        XCTAssertFalse(settings.smartAutoplayEnabled)
        XCTAssertTrue(settings.autoDownloadEnabled)
        XCTAssertFalse(settings.cloudTranscriptProcessingConsentGranted)
        XCTAssertFalse(settings.cloudTranscriptProcessingEnabled)
    }

    func testPlaybackSpeedSnapsToSupportedRate() async throws {
        let document = try TransferCodec.document(fromJSON: Data("""
        {"format":"podwash.transfer","version":1,"settings":{"defaultPlaybackSpeed":1.6}}
        """.utf8))
        _ = try await importer().importDocument(document)
        XCTAssertEqual(settings.defaultPlaybackRate, 1.5)
    }

    func testImportingTwiceChangesNothing() async throws {
        _ = try await importer().importDocument(fixture())
        let first = try snapshot()
        let again = try await importer().importDocument(fixture())
        XCTAssertEqual(try snapshot(), first)
        XCTAssertEqual(again.queued, 0)
        XCTAssertFalse(again.nowPlayingRestored)
    }

    func testExistingQueueIsKeptAndImportedEntriesAppended() async throws {
        var withoutQueue = try fixture()
        withoutQueue.queue = []
        withoutQueue.nowPlaying = nil
        _ = try await importer().importDocument(withoutQueue)
        try QueueStore(context: controller.viewContext).add("beta-2")

        _ = try await importer().importDocument(fixture())

        XCTAssertEqual(
            QueueStore(context: controller.viewContext).queueEpisodeIDs(),
            ["beta-2", "alpha-1", "beta-new-guid", "alpha-2"]
        )
    }

    func testRetryingFailedFeedImportsOnlyThatFeed() async throws {
        let first = try await importer().importDocument(fixture())
        XCTAssertEqual(first.failedFeeds, [gone])
        XCTAssertEqual(downloads.episodeIDs, ["alpha-1"])

        // Progress made since the first import must survive the retry.
        try ResumePositionStore(context: controller.viewContext).setPosition(1500, for: "alpha-1")

        let retry = try await importer(serving: [alpha: alphaFeed, beta: betaFeed, gone: goneFeed])
            .importDocument(fixture(), onlyFeeds: Set(first.failedFeeds))

        XCTAssertEqual(retry.subscribed, [gone])
        XCTAssertTrue(retry.failedFeeds.isEmpty)
        XCTAssertEqual(double(try XCTUnwrap(episode("gone-1")), "playbackPosition"), 42)
        XCTAssertEqual(retry.downloadRequests, [TransferEpisodeKey(feedUrl: gone, episodeId: "gone-1")])
        XCTAssertEqual(downloads.episodeIDs, ["alpha-1", "gone-1"])
        XCTAssertEqual(double(try XCTUnwrap(episode("alpha-1")), "playbackPosition"), 1500)
        XCTAssertEqual(retry.historyImported, 0)
    }

    func testFailedRefreshOfAShowAlreadyHereIsNotAFailure() async throws {
        _ = try await importer(serving: [alpha: alphaFeed, beta: betaFeed, gone: goneFeed]).importDocument(fixture())
        let again = try await importer(serving: [:]).importDocument(fixture())
        XCTAssertEqual(again.subscribed, [alpha, beta, gone])
        XCTAssertTrue(again.failedFeeds.isEmpty)
    }

    func testUnknownKeysAndCategoriesAreIgnored() async throws {
        let document = try TransferCodec.document(fromJSON: Data("""
        {"format":"podwash.transfer","version":1,"futureSection":{"a":1},
         "settings":{"enabledWordCategories":["fWord","futureCategory"],"skipPreset":"extreme"}}
        """.utf8))
        let report = try await importer().importDocument(document)
        XCTAssertTrue(report.subscribed.isEmpty)
        XCTAssertEqual(settings.enabledCategoryIDs, ["fWord"])
        XCTAssertEqual(settings.skipPreset, .obvious)
        XCTAssertFalse(report.askCloudConsent)
    }

    func testPreviewCountsTheDocument() throws {
        let counts = try fixture().counts
        XCTAssertEqual(counts, TransferCounts(shows: 3, historyEntries: 3, queued: 4))
        XCTAssertEqual(counts.line, "3 shows · 3 history entries · 4 in Up Next")
    }

    // MARK: - Reading the store (KVC, like TransferExporterTests)

    private func url(_ string: String) throws -> URL {
        try XCTUnwrap(URL(string: string))
    }

    private func rows(_ entity: String, sortedBy keys: String..., predicate: NSPredicate? = nil) throws -> [NSManagedObject] {
        let request = NSFetchRequest<NSManagedObject>(entityName: entity)
        request.sortDescriptors = keys.map { NSSortDescriptor(key: $0, ascending: true) }
        request.predicate = predicate
        return try controller.viewContext.fetch(request)
    }

    private func podcast(_ feed: String) throws -> NSManagedObject? {
        try rows("CDPodcast", predicate: NSPredicate(format: "feedURLString == %@", feed)).first
    }

    private func episode(_ id: String) throws -> NSManagedObject? {
        try rows("CDEpisode", predicate: NSPredicate(format: "id == %@", id)).first
    }

    private func bool(_ row: NSManagedObject, _ key: String) -> Bool {
        (row.value(forKey: key) as? NSNumber)?.boolValue ?? false
    }

    private func double(_ row: NSManagedObject, _ key: String) -> Double? {
        (row.value(forKey: key) as? NSNumber)?.doubleValue
    }

    private func int(_ row: NSManagedObject, _ key: String) -> Int? {
        (row.value(forKey: key) as? NSNumber)?.intValue
    }

    private func describe(_ row: NSManagedObject, _ keys: [String]) -> String {
        keys.map { key in row.value(forKey: key).map { "\($0)" } ?? "nil" }.joined(separator: "|")
    }

    /// Everything an import can write, as comparable text.
    private func snapshot() throws -> [String] {
        var lines: [String] = []
        lines += try rows("CDPodcast", sortedBy: "feedURLString").map {
            describe($0, ["feedURLString", "title", "subscribedAt", "isBinge", "lastHeardAt", "collectionId",
                          "channelCleaningEnabled", "channelUnrelatedContentEnabled"])
        }
        lines += try rows("CDEpisode", sortedBy: "id").map {
            describe($0, ["id", "playbackPosition", "isPlayed", "dismissedFromAutoplay", "audioURLString"])
        }
        lines += try rows("CDQueueEntry", sortedBy: "sortIndex").map {
            describe($0, ["episodeID", "sortIndex", "replayFeedURLString"])
        }
        lines += try rows("CDListeningEntry", sortedBy: "feedURLString", "episodeID").map {
            describe($0, ["feedURLString", "episodeID", "episodeTitle", "showTitle", "publicationDate",
                          "audioURLString", "completedAt", "completedRunID"])
        }
        lines += try rows("CDNowPlayingSession").map {
            describe($0, ["activeEpisodeID", "activeFeedURLString", "playbackRunID"])
        }
        lines.append([
            settings.enabledCategoryIDs.joined(separator: ","),
            settings.customWords.joined(separator: ","),
            settings.defaultCleaningAction.rawValue,
            "\(settings.unrelatedContentEnabled)",
            settings.unrelatedContentAction.rawValue,
            settings.skipPreset.rawValue,
            settings.muteOverlayMode.rawValue,
            "\(settings.defaultPlaybackRate)",
            "\(settings.smartAutoplayEnabled)",
            "\(settings.autoDownloadEnabled)",
            "\(settings.canUseCloudTranscriptProcessing)",
        ].joined(separator: "|"))
        lines.append(preferences.preferences.explicitEpisodeIDs.sorted().joined(separator: ","))
        lines.append(preferences.preferences.automaticallySuppressedEpisodeIDs.sorted().joined(separator: ","))
        return lines
    }
}
