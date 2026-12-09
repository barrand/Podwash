//
//  TransferExporterTests.swift
//  PodWashTests
//
//  Seeds a store from contracts/transfer/transfer.v1.json, exports it, and
//  compares the result with the same file (spec §8). The Android importer test
//  imports that file, so both sides agree on one golden.
//

import CoreData
import XCTest
@testable import PodWash

@MainActor
final class TransferExporterTests: XCTestCase {
    private var suiteName: String!
    private var defaults: UserDefaults!

    override func setUp() {
        super.setUp()
        suiteName = "podwash.transfer.tests.\(UUID().uuidString)"
        defaults = UserDefaults(suiteName: suiteName)
    }

    override func tearDown() {
        defaults.removePersistentDomain(forName: suiteName)
        super.tearDown()
    }

    private func fixtureData() throws -> Data {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .appendingPathComponent("contracts/transfer/transfer.v1.json")
        return try Data(contentsOf: url)
    }

    func testExportMatchesContractFixture() throws {
        let fixture = try XCTUnwrap(JSONSerialization.jsonObject(with: fixtureData()) as? [String: Any])
        let controller = PersistenceController.inMemory()
        let context = controller.viewContext
        let settings = SettingsStore(userDefaults: defaults)
        var preferences = EpisodePreparationPreferences()
        try seed(context: context, settings: settings, preferences: &preferences, from: fixture)
        try controller.save()

        let exporter = TransferExporter(context: context, settings: settings, preparation: preferences)
        let data = try exporter.export(now: Date(timeIntervalSince1970: 1_765_300_000), appVersion: "fixture")
        let exported = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])

        var expected = fixture
        expected.removeValue(forKey: "expected")
        XCTAssertEqual(normalized(exported) as NSDictionary, normalized(expected) as NSDictionary)
    }

    func testDatesAreUnixMillisecondsNotReferenceDateSeconds() throws {
        let controller = PersistenceController.inMemory()
        let context = controller.viewContext
        let podcast = NSEntityDescription.insertNewObject(forEntityName: "CDPodcast", into: context)
        podcast.setValue("https://example.test/feed", forKey: "feedURLString")
        podcast.setValue(Date(timeIntervalSince1970: 1_700_000_000.123), forKey: "subscribedAt")
        try controller.save()

        let file = try TransferExporter(
            context: context,
            settings: SettingsStore(userDefaults: defaults),
            preparation: EpisodePreparationPreferences()
        ).makeFile(now: Date(timeIntervalSince1970: 1_765_000_000), appVersion: "t")

        XCTAssertEqual(file.exportedAt, 1_765_000_000_000)
        XCTAssertEqual(file.podcasts.first?.subscribedAt, 1_700_000_000_123)
    }

    func testDefaultEpisodesAndOrphanRowsAreLeftOut() throws {
        let controller = PersistenceController.inMemory()
        let context = controller.viewContext
        let podcast = NSEntityDescription.insertNewObject(forEntityName: "CDPodcast", into: context)
        podcast.setValue("https://example.test/feed", forKey: "feedURLString")
        let untouched = NSEntityDescription.insertNewObject(forEntityName: "CDEpisode", into: context)
        untouched.setValue("untouched", forKey: "id")
        untouched.setValue(Date(), forKey: "pubDate")
        untouched.setValue(podcast, forKey: "podcast")
        let orphan = NSEntityDescription.insertNewObject(forEntityName: "CDEpisode", into: context)
        orphan.setValue("orphan", forKey: "id")
        orphan.setValue(Date(), forKey: "pubDate")
        orphan.setValue(30.0, forKey: "playbackPosition")
        let legacy = NSEntityDescription.insertNewObject(forEntityName: "CDPodcast", into: context)
        legacy.setValue("", forKey: "feedURLString")
        try controller.save()

        let file = try TransferExporter(
            context: context,
            settings: SettingsStore(userDefaults: defaults),
            preparation: EpisodePreparationPreferences()
        ).makeFile()

        XCTAssertEqual(file.podcasts.map(\.feedUrl), ["https://example.test/feed"])
        XCTAssertTrue(file.episodes.isEmpty)
    }

    // MARK: - Seeding from the fixture

    private func seed(
        context: NSManagedObjectContext,
        settings: SettingsStore,
        preferences: inout EpisodePreparationPreferences,
        from fixture: [String: Any]
    ) throws {
        let s = try XCTUnwrap(fixture["settings"] as? [String: Any])
        let categories = Set(try XCTUnwrap(s["enabledWordCategories"] as? [String]))
        for id in Set(settings.enabledCategoryIDs).union(categories) {
            settings.setCategoryEnabled(id, categories.contains(id))
        }
        for word in try XCTUnwrap(s["customWords"] as? [String]) { settings.addCustomWord(word) }
        settings.defaultCleaningAction = try XCTUnwrap(SettingsCleaningAction(rawValue: s["cleaningAction"] as? String ?? ""))
        settings.unrelatedContentEnabled = s["unrelatedContentEnabled"] as? Bool ?? false
        settings.unrelatedContentAction = try XCTUnwrap(SettingsCleaningAction(rawValue: s["unrelatedContentAction"] as? String ?? ""))
        settings.skipPreset = try XCTUnwrap(SkipPreset(rawValue: s["skipPreset"] as? String ?? ""))
        settings.muteOverlayMode = try XCTUnwrap(MuteOverlayMode(rawValue: s["muteOverlay"] as? String ?? ""))
        settings.defaultPlaybackRate = (s["defaultPlaybackSpeed"] as? NSNumber)?.floatValue ?? 1
        settings.smartAutoplayEnabled = s["smartAutoplayEnabled"] as? Bool ?? true
        settings.autoDownloadEnabled = s["autoDownloadEnabled"] as? Bool ?? true
        let cloud = s["cloudProcessingWanted"] as? Bool ?? false
        settings.cloudTranscriptProcessingEnabled = cloud
        settings.cloudTranscriptProcessingConsentGranted = cloud

        var podcasts: [String: NSManagedObject] = [:]
        for p in try XCTUnwrap(fixture["podcasts"] as? [[String: Any]]) {
            let row = NSEntityDescription.insertNewObject(forEntityName: "CDPodcast", into: context)
            let feed = try XCTUnwrap(p["feedUrl"] as? String)
            row.setValue(feed, forKey: "feedURLString")
            row.setValue(p["title"] as? String ?? "", forKey: "title")
            row.setValue(p["collectionId"] as? NSNumber, forKey: "collectionId")
            row.setValue(date(p["subscribedAt"]), forKey: "subscribedAt")
            row.setValue(p["isBinge"] as? Bool ?? false, forKey: "isBinge")
            row.setValue(date(p["lastHeardAt"]), forKey: "lastHeardAt")
            row.setValue(p["cleaningEnabled"] as? Bool ?? true, forKey: "channelCleaningEnabled")
            row.setValue(p["unrelatedContentEnabled"] as? Bool ?? true, forKey: "channelUnrelatedContentEnabled")
            podcasts[feed] = row
        }

        for e in try XCTUnwrap(fixture["episodes"] as? [[String: Any]]) {
            let row = NSEntityDescription.insertNewObject(forEntityName: "CDEpisode", into: context)
            let id = try XCTUnwrap(e["episodeId"] as? String)
            let match = try XCTUnwrap(e["match"] as? [String: Any])
            row.setValue(id, forKey: "id")
            row.setValue(match["title"] as? String ?? "", forKey: "title")
            row.setValue(date(match["pubDate"]), forKey: "pubDate")
            row.setValue(match["audioUrl"] as? String, forKey: "audioURLString")
            row.setValue((e["positionSeconds"] as? NSNumber)?.doubleValue ?? 0, forKey: "playbackPosition")
            row.setValue(e["isPlayed"] as? Bool ?? false, forKey: "isPlayed")
            row.setValue(e["dismissedFromAutoplay"] as? Bool ?? false, forKey: "dismissedFromAutoplay")
            row.setValue((e["wasDownloaded"] as? Bool ?? false) ? "downloaded" : "notDownloaded", forKey: "downloadStateRaw")
            row.setValue(podcasts[e["feedUrl"] as? String ?? ""], forKey: "podcast")
            switch e["preparation"] as? String {
            case "explicit": preferences.explicitEpisodeIDs.insert(id)
            case "suppressed": preferences.automaticallySuppressedEpisodeIDs.insert(id)
            default: break
            }
        }

        for (index, q) in try XCTUnwrap(fixture["queue"] as? [[String: Any]]).enumerated() {
            let row = NSEntityDescription.insertNewObject(forEntityName: "CDQueueEntry", into: context)
            row.setValue(q["episodeId"] as? String ?? "", forKey: "episodeID")
            row.setValue(Int32(index), forKey: "sortIndex")
            if q["intent"] as? String == "replay" {
                row.setValue(q["feedUrl"] as? String, forKey: "replayFeedURLString")
            }
        }

        for h in try XCTUnwrap(fixture["history"] as? [[String: Any]]) {
            let row = NSEntityDescription.insertNewObject(forEntityName: "CDListeningEntry", into: context)
            row.setValue(h["feedUrl"] as? String ?? "", forKey: "feedURLString")
            row.setValue(h["episodeId"] as? String ?? "", forKey: "episodeID")
            row.setValue(h["episodeTitle"] as? String ?? "", forKey: "episodeTitle")
            row.setValue(h["showTitle"] as? String ?? "", forKey: "showTitle")
            row.setValue(date(h["publishedAt"]), forKey: "publicationDate")
            row.setValue(h["audioUrl"] as? String, forKey: "audioURLString")
            row.setValue(date(h["completedAt"]), forKey: "completedAt")
            row.setValue(h["completedRunId"] as? String, forKey: "completedRunID")
        }

        if let now = fixture["nowPlaying"] as? [String: Any] {
            let row = NSEntityDescription.insertNewObject(forEntityName: "CDNowPlayingSession", into: context)
            row.setValue(now["episodeId"] as? String ?? "", forKey: "activeEpisodeID")
            row.setValue(now["feedUrl"] as? String, forKey: "activeFeedURLString")
        }
    }

    private func date(_ value: Any?) -> Date? {
        (value as? NSNumber).map { Date(timeIntervalSince1970: $0.doubleValue / 1000) }
    }

    /// Drops nulls and sorts unordered collections, so the comparison checks content only.
    /// Queue order is meaningful and is kept.
    private func normalized(_ object: [String: Any]) -> [String: Any] {
        var result: [String: Any] = [:]
        for (key, value) in object {
            if value is NSNull { continue }
            switch value {
            case let nested as [String: Any]:
                result[key] = normalized(nested)
            case let rows as [[String: Any]] where key != "queue":
                result[key] = rows.map(normalized).sorted { canonical($0) < canonical($1) }
            case let rows as [[String: Any]]:
                result[key] = rows.map(normalized)
            case let strings as [String] where key == "enabledWordCategories":
                result[key] = strings.sorted()
            default:
                result[key] = value
            }
        }
        return result
    }

    private func canonical(_ object: [String: Any]) -> String {
        let data = try? JSONSerialization.data(withJSONObject: object, options: [.sortedKeys])
        return data.flatMap { String(data: $0, encoding: .utf8) } ?? ""
    }
}
