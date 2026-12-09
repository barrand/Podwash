//
//  TransferWords.swift
//  PodWash
//
//  The 6-letter words the transfer relay hands out (docs/specs/device-transfer.md
//  §6.2). `TransferWords.txt` is a byte copy of contracts/transfer/words.v1.txt;
//  TransferWordsTests fails if they differ.
//

import Foundation

private nonisolated final class TransferWordsBundleToken {}

nonisolated enum TransferWords {
    static let resourceName = "TransferWords"

    /// One lowercase word per line, in file order.
    static let all: [String] = {
        guard let data = bundledData(), let text = String(data: data, encoding: .utf8) else { return [] }
        return text
            .split(whereSeparator: \.isNewline)
            .map { $0.trimmingCharacters(in: .whitespaces).lowercased() }
            .filter { !$0.isEmpty }
    }()

    private static let lookup: Set<String> = Set(all)

    static func bundledData() -> Data? {
        let bundle = Bundle(for: TransferWordsBundleToken.self)
        guard let url = bundle.url(forResource: resourceName, withExtension: "txt") else { return nil }
        return try? Data(contentsOf: url)
    }

    /// Words are matched case-insensitively after trimming spaces (spec §6.1).
    static func normalize(_ text: String) -> String {
        text.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    }

    static func isWord(_ text: String) -> Bool {
        lookup.contains(normalize(text))
    }

    /// Matching list words once at least two letters are typed (spec §8 step 1).
    static func suggestions(for prefix: String, limit: Int = 5) -> [String] {
        let typed = normalize(prefix)
        guard typed.count >= 2 else { return [] }
        return Array(all.lazy.filter { $0.hasPrefix(typed) }.prefix(limit))
    }
}
