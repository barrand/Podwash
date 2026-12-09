//
//  TransferWordsTests.swift
//  PodWashTests
//
//  The bundled word list must be a byte copy of contracts/transfer/words.v1.txt
//  (docs/specs/device-transfer.md §6.2).
//

import XCTest
@testable import PodWash

final class TransferWordsTests: XCTestCase {
    private func contractData() throws -> Data {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .appendingPathComponent("contracts/transfer/words.v1.txt")
        return try Data(contentsOf: url)
    }

    func testBundledListEqualsContract() throws {
        let bundled = try XCTUnwrap(TransferWords.bundledData(), "TransferWords.txt is missing from the app bundle")
        XCTAssertEqual(bundled, try contractData())
    }

    func testEveryWordIsSixLowercaseLetters() {
        XCTAssertEqual(TransferWords.all.count, 992)
        XCTAssertEqual(Set(TransferWords.all).count, TransferWords.all.count)
        let letters = CharacterSet(charactersIn: "abcdefghijklmnopqrstuvwxyz")
        for word in TransferWords.all {
            XCTAssertEqual(word.count, 6, word)
            XCTAssertTrue(word.unicodeScalars.allSatisfy { letters.contains($0) }, word)
        }
    }

    func testIsWordTrimsAndIgnoresCase() throws {
        let first = try XCTUnwrap(TransferWords.all.first)
        XCTAssertTrue(TransferWords.isWord(first))
        XCTAssertTrue(TransferWords.isWord("  \(first.uppercased()) "))
        XCTAssertFalse(TransferWords.isWord("zzzzzq"))
        XCTAssertFalse(TransferWords.isWord(""))
    }

    func testSuggestionsStartAfterTwoLetters() throws {
        let first = try XCTUnwrap(TransferWords.all.first)
        XCTAssertTrue(TransferWords.suggestions(for: String(first.prefix(1))).isEmpty)
        let suggestions = TransferWords.suggestions(for: String(first.prefix(2)).uppercased())
        XCTAssertFalse(suggestions.isEmpty)
        XCTAssertLessThanOrEqual(suggestions.count, 5)
        XCTAssertTrue(suggestions.allSatisfy { $0.hasPrefix(String(first.prefix(2))) })
        XCTAssertEqual(TransferWords.suggestions(for: first), [first])
    }
}
