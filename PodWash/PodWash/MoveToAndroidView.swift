//
//  MoveToAndroidView.swift
//  PodWash
//
//  Settings → Move to Android: one export file for PodWash on Android
//  (docs/specs/ios-to-android-transfer.md §6).
//

import SwiftUI

struct MoveToAndroidView: View {
    let makeExporter: () -> TransferExporter

    @State private var summary: TransferExportSummary?
    @State private var fileURL: URL?
    @State private var errorText: String?

    var body: some View {
        List {
            Section {
                Text("Export your shows, progress, Up Next, history and settings to one file. Then open it in PodWash on Android under Settings → Import from iPhone.")
                if let summary {
                    Text(Self.countsLine(summary))
                        .font(.subheadline)
                        .accessibilityIdentifier("moveToAndroidCounts")
                }
            }

            Section {
                if let fileURL {
                    ShareLink(item: fileURL) {
                        Label("Export", systemImage: "square.and.arrow.up")
                    }
                    .accessibilityIdentifier("moveToAndroidExport")
                } else if let errorText {
                    Text(errorText).foregroundStyle(.red)
                } else {
                    ProgressView()
                }
            } footer: {
                Text("The file includes your listening history and isn't encrypted. Send it to yourself with Google Drive, Files or email. Downloads aren't included; Android downloads them again.")
            }

            Section("On Android") {
                Text("1. Install PodWash and open Settings.")
                Text("2. Tap Import from iPhone and choose this file.")
                Text("3. Turn on cloud ad detection again if you use it. Android asks for your consent separately.")
            }
        }
        .navigationTitle("Move to Android")
        .navigationBarTitleDisplayMode(.inline)
        .task {
            do {
                let exporter = makeExporter()
                summary = try exporter.summary()
                fileURL = try exporter.writeTemporaryFile()
            } catch {
                errorText = "Couldn't create the export file. \(error.localizedDescription)"
            }
        }
    }

    static func countsLine(_ s: TransferExportSummary) -> String {
        func count(_ n: Int, _ one: String, _ many: String) -> String { "\(n) \(n == 1 ? one : many)" }
        return [
            count(s.shows, "show", "shows"),
            count(s.historyEntries, "history entry", "history entries"),
            "\(s.queued) in Up Next"
        ].joined(separator: " · ")
    }
}
