//
//  TransferCodecTests.swift
//  PodWashTests
//
//  Raw DEFLATE round trip and document rejection (docs/specs/device-transfer.md §2–§3).
//

import XCTest
@testable import PodWash

@MainActor
final class TransferCodecTests: XCTestCase {
    private func fixtureData() throws -> Data {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .appendingPathComponent("contracts/transfer/transfer.v1.json")
        return try Data(contentsOf: url)
    }

    private func sampleFile() -> TransferExportFile {
        TransferExportFile(
            exportedAt: 1_765_300_000_000,
            source: .init(appVersion: "test"),
            settings: .init(
                enabledWordCategories: ["fWord"],
                customWords: ["heck"],
                cleaningAction: "mute",
                unrelatedContentEnabled: true,
                unrelatedContentAction: "skip",
                skipPreset: "obvious",
                muteOverlay: "beep",
                defaultPlaybackSpeed: 1.25,
                smartAutoplayEnabled: true,
                autoDownloadEnabled: false,
                cloudProcessingWanted: false
            ),
            podcasts: [.init(
                feedUrl: "https://example.test/feed",
                title: "Show",
                collectionId: 7,
                subscribedAt: 1_700_000_000_000,
                isBinge: true,
                lastHeardAt: nil,
                cleaningEnabled: true,
                unrelatedContentEnabled: false
            )],
            episodes: [.init(
                feedUrl: "https://example.test/feed",
                episodeId: "e1",
                positionSeconds: 12.5,
                isPlayed: false,
                dismissedFromAutoplay: false,
                wasDownloaded: true,
                preparation: "explicit",
                match: .init(audioUrl: "https://example.test/e1.mp3", title: "One", pubDate: 1_764_000_000_000)
            )],
            queue: [.init(feedUrl: "https://example.test/feed", episodeId: "e1", intent: "replay")],
            history: [.init(
                feedUrl: "https://example.test/feed",
                episodeId: "e1",
                episodeTitle: "One",
                showTitle: "Show",
                publishedAt: 1_764_000_000_000,
                audioUrl: nil,
                completedAt: nil,
                completedRunId: nil
            )],
            nowPlaying: .init(feedUrl: "https://example.test/feed", episodeId: "e1")
        )
    }

    func testRoundTripThroughRawDeflate() throws {
        let wire = try TransferCodec.encode(sampleFile())
        let document = try TransferCodec.decode(wire)

        XCTAssertEqual(document.format, "podwash.transfer")
        XCTAssertEqual(document.version, 1)
        XCTAssertEqual(document.exportedAt, 1_765_300_000_000)
        XCTAssertEqual(document.settings?.defaultPlaybackSpeed, 1.25)
        XCTAssertEqual(document.settings?.enabledWordCategories, ["fWord"])
        XCTAssertEqual(document.allPodcasts.first?.collectionId, 7)
        XCTAssertEqual(document.allPodcasts.first?.subscribedAt, 1_700_000_000_000)
        XCTAssertNil(document.allPodcasts.first?.lastHeardAt)
        XCTAssertEqual(document.allEpisodes.first?.positionSeconds, 12.5)
        XCTAssertEqual(document.allEpisodes.first?.preparation, "explicit")
        XCTAssertEqual(document.allEpisodes.first?.match?.pubDate, 1_764_000_000_000)
        XCTAssertEqual(document.allQueue.first?.isReplay, true)
        XCTAssertNil(document.allHistory.first?.completedAt)
        XCTAssertEqual(document.nowPlaying, TransferDocument.EpisodeRef(feedUrl: "https://example.test/feed", episodeId: "e1"))
    }

    func testWireBytesAreRawDeflateWithoutZlibHeader() throws {
        let json = try TransferCodec.json(sampleFile())
        let wire = try TransferCodec.encode(sampleFile())
        XCTAssertLessThan(wire.count, json.count)
        // A zlib stream starts 0x78; raw DEFLATE of this document does not.
        XCTAssertNotEqual(wire.first, 0x78)
        XCTAssertEqual(try TransferCodec.inflate(wire), json)
    }

    func testFixtureDecodesAndIgnoresUnknownKeys() throws {
        let wire = try TransferCodec.deflate(fixtureData())
        let document = try TransferCodec.decode(wire)
        XCTAssertEqual(document.counts, TransferCounts(shows: 3, historyEntries: 3, queued: 4))
        XCTAssertEqual(document.allHistory.count, 3)
        XCTAssertNil(document.allHistory[1].audioUrl)
    }

    func testRejectsOtherFormatsAndNewerVersions() throws {
        let cases: [(String, TransferCodecError)] = [
            ("not json", .unreadable),
            (#"{"format":"other","version":1}"#, .unreadable),
            (#"{"version":1}"#, .unreadable),
            (#"{"format":"podwash.transfer"}"#, .unreadable),
            (#"{"format":"podwash.transfer","version":2}"#, .newerVersion),
        ]
        for (text, expected) in cases {
            XCTAssertThrowsError(try TransferCodec.decode(TransferCodec.deflate(Data(text.utf8))), text) { error in
                XCTAssertEqual(error as? TransferCodecError, expected, text)
            }
        }
    }

    func testRejectsBytesThatAreNotDeflate() {
        XCTAssertThrowsError(try TransferCodec.decode(Data([0xFF, 0x00, 0x13, 0x37]))) { error in
            XCTAssertEqual(error as? TransferCodecError, .unreadable)
        }
    }

    func testNewerVersionMessage() {
        XCTAssertEqual(TransferCodecError.newerVersion.message, "Update PodWash on this phone, then try again.")
    }
}
