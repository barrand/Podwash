//
//  GetFromDeviceView.swift
//  PodWash
//
//  Settings → Switch devices → Get from another device
//  (docs/specs/device-transfer.md §8). Type the word, preview, import.
//

import SwiftUI

extension TransferRelayError {
    /// Receiver copy (spec §8 step 2).
    var getMessage: String {
        switch self {
        case .notAvailable: return DeviceTransferCopy.unavailable
        case .notFound: return "No transfer with that word. Check the word on your other phone."
        case .tooManyTries, .tooManyTransfers: return "Too many tries. Wait 15 minutes, then try again."
        case .tooLarge, .noWordFree, .credentials, .network, .invalidResponse: return DeviceTransferCopy.unreachable
        }
    }
}

struct GetFromDeviceView: View {
    /// Wrong words the server allows per phone in 15 minutes (relay.v1.json `limits.wrongWordsPerPhone`).
    static let maxTries = 5
    static let notAWord = "That isn't one of PodWash's words. Check the spelling."

    let services: DeviceTransferServices
    let settings: SettingsStore

    @Environment(\.dismiss) private var dismiss

    private enum Phase {
        case entering
        case fetching
        case preview(TransferDocument)
        case importing(TransferDocument)
        case result(TransferDocument)
    }

    @State private var phase: Phase = .entering
    @State private var word = ""
    @State private var entryError: String?
    @State private var triesLeft = GetFromDeviceView.maxTries
    @State private var fetchedWord = ""
    @State private var importer: TransferImporter?
    @State private var hasSubscriptions = false
    @State private var progressDone = 0
    @State private var progressTotal = 0
    @State private var report: TransferImportReport?
    @State private var importError: String?
    @State private var isRetrying = false
    @State private var isConsentPresented = false
    @FocusState private var fieldFocused: Bool

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                if services.isAvailable() {
                    content
                } else {
                    Text(DeviceTransferCopy.unavailable)
                        .accessibilityIdentifier("getFromDeviceUnavailable")
                }
            }
            .padding(24)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .navigationTitle("Get from another device")
        .navigationBarTitleDisplayMode(.inline)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("getFromDeviceRoot")
        .sheet(isPresented: $isConsentPresented) {
            CloudAdDetectionConsentSheet(onEnable: enableCloudAdDetection, onNotNow: declineCloudAdDetection)
        }
    }

    @ViewBuilder
    private var content: some View {
        switch phase {
        case .entering:
            entry
        case .fetching:
            HStack(spacing: 10) {
                ProgressView()
                Text("Getting your library…")
            }
            .accessibilityIdentifier("getFromDeviceFetching")
        case let .preview(document):
            preview(document)
        case .importing:
            VStack(alignment: .leading, spacing: 10) {
                ProgressView(value: Double(progressDone), total: Double(max(progressTotal, 1)))
                Text(progressLine)
                    .accessibilityIdentifier("getFromDeviceProgress")
            }
        case let .result(document):
            result(document)
        }
    }

    private var progressLine: String {
        if progressTotal > 0, progressDone >= progressTotal { return "Applying your library…" }
        return "Adding shows (\(progressDone) of \(progressTotal))…"
    }

    // MARK: - Entering the word

    private var entry: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Enter the word shown on your other phone.")
            TextField("Word", text: $word)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .keyboardType(.asciiCapable)
                .submitLabel(.continue)
                .focused($fieldFocused)
                .onSubmit(submit)
                .onChange(of: word) { _, _ in entryError = nil }
                .padding(.vertical, 10)
                .padding(.horizontal, 12)
                .background(.quaternary.opacity(0.5), in: RoundedRectangle(cornerRadius: 10))
                .accessibilityIdentifier("transferWordField")

            let suggestions = TransferWords.suggestions(for: word)
            if !suggestions.isEmpty, !TransferWords.isWord(word) {
                VStack(alignment: .leading, spacing: 6) {
                    ForEach(suggestions, id: \.self) { suggestion in
                        Button(suggestion) {
                            word = suggestion
                            entryError = nil
                        }
                        .buttonStyle(.plain)
                        .padding(.vertical, 4)
                        .accessibilityIdentifier("transferWordSuggestion_\(suggestion)")
                    }
                }
            }

            if let entryError {
                Text(entryError)
                    .foregroundStyle(.red)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityIdentifier("transferWordError")
            }
            if triesLeft < Self.maxTries {
                Text(verbatim: triesLeft == 1 ? "1 try left" : "\(triesLeft) tries left")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .accessibilityIdentifier("transferTriesLeft")
            }

            Button("Continue", action: submit)
                .buttonStyle(BrandPrimaryButtonStyle())
                .disabled(TransferWords.normalize(word).isEmpty)
                .accessibilityIdentifier("transferWordContinue")
        }
        .onAppear { fieldFocused = true }
    }

    private func submit() {
        let typed = TransferWords.normalize(word)
        guard !typed.isEmpty else { return }
        // Checked locally: a typo never asks the server or uses up a try.
        guard TransferWords.isWord(typed) else {
            entryError = Self.notAWord
            return
        }
        entryError = nil
        phase = .fetching
        Task { await fetch(typed) }
    }

    private func fetch(_ typed: String) async {
        do {
            let wire = try await services.relay.fetch(word: typed)
            let document = try TransferCodec.decode(wire)
            let importer = services.makeImporter()
            self.importer = importer
            hasSubscriptions = importer.hasSubscriptions
            fetchedWord = typed
            phase = .preview(document)
        } catch let error as TransferRelayError {
            if error == .notFound { triesLeft = max(0, triesLeft - 1) }
            entryError = error.getMessage
            phase = .entering
        } catch let error as TransferCodecError {
            entryError = error.message
            phase = .entering
        } catch {
            entryError = DeviceTransferCopy.unreachable
            phase = .entering
        }
    }

    // MARK: - Preview and import

    private func preview(_ document: TransferDocument) -> some View {
        VStack(alignment: .leading, spacing: 14) {
            Text("Ready to import")
                .font(.headline)
            Text(document.counts.line)
                .accessibilityIdentifier("getFromDeviceCounts")
            if hasSubscriptions {
                Text("For episodes in the transfer, the other phone's progress replaces what is here. Nothing else is removed.")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityIdentifier("getFromDeviceReplaceNotice")
            }
            if let importError {
                Text(importError)
                    .foregroundStyle(.red)
                    .accessibilityIdentifier("getFromDeviceImportError")
            }
            Button("Import") { Task { await runImport(document) } }
                .buttonStyle(BrandPrimaryButtonStyle())
                .accessibilityIdentifier("getFromDeviceImport")
        }
    }

    private func runImport(_ document: TransferDocument) async {
        guard let importer else { return }
        phase = .importing(document)
        progressDone = 0
        progressTotal = document.counts.shows
        do {
            let report = try await importer.importDocument(document) { done, total in
                progressDone = done
                progressTotal = total
            }
            self.report = report
            importError = nil
            // The import counts even if this fails; the word then simply expires.
            try? await services.relay.complete(word: fetchedWord)
            phase = .result(document)
            if report.askCloudConsent { isConsentPresented = true }
        } catch {
            importError = "Couldn't save your library on this phone. Try again."
            phase = .preview(document)
        }
    }

    private func retryFailedShows(_ document: TransferDocument) async {
        guard let importer, let previous = report, !previous.failedFeeds.isEmpty else { return }
        isRetrying = true
        defer { isRetrying = false }
        guard let retry = try? await importer.importDocument(document, onlyFeeds: Set(previous.failedFeeds)) else { return }
        var merged = previous
        merged.subscribed += retry.subscribed.filter { !previous.subscribed.contains($0) }
        merged.failedFeeds = retry.failedFeeds
        merged.failureReasons = retry.failureReasons
        merged.matchedEpisodes += retry.matchedEpisodes
        merged.remapped.merge(retry.remapped) { _, new in new }
        merged.unmatchedEpisodes += retry.unmatchedEpisodes
        merged.queued += retry.queued
        merged.downloadRequests += retry.downloadRequests.filter { !previous.downloadRequests.contains($0) }
        merged.nowPlayingRestored = previous.nowPlayingRestored || retry.nowPlayingRestored
        report = merged
    }

    // MARK: - Result

    @ViewBuilder
    private func result(_ document: TransferDocument) -> some View {
        if let report {
            VStack(alignment: .leading, spacing: 14) {
                Label("Imported", systemImage: "checkmark.circle.fill")
                    .font(.title3.weight(.bold))
                    .foregroundStyle(BrandTheme.primary)
                    .accessibilityIdentifier("getFromDeviceImported")
                Text(Self.importedLine(report))
                    .accessibilityIdentifier("getFromDeviceResultCounts")
                if !report.downloadRequests.isEmpty {
                    Text(verbatim: Self.downloadsLine(report.downloadRequests.count))
                        .accessibilityIdentifier("getFromDeviceDownloads")
                }

                if !report.failedFeeds.isEmpty {
                    VStack(alignment: .leading, spacing: 6) {
                        Text("Couldn't add these shows. Their history is imported.")
                            .font(.headline)
                        ForEach(report.failedFeeds, id: \.self) { feed in
                            Text(Self.showTitle(feed, in: document))
                                .font(.subheadline)
                        }
                        Button {
                            Task { await retryFailedShows(document) }
                        } label: {
                            Text(verbatim: isRetrying ? "Retrying…" : "Retry")
                        }
                        .buttonStyle(BrandSecondaryButtonStyle())
                        .disabled(isRetrying)
                        .accessibilityIdentifier("getFromDeviceRetry")
                    }
                }

                if !report.unmatchedEpisodes.isEmpty {
                    VStack(alignment: .leading, spacing: 6) {
                        Text("These episodes are no longer in their feeds:")
                            .font(.headline)
                        ForEach(Self.unmatchedByShow(report, in: document), id: \.show) { group in
                            Text(group.show)
                                .font(.subheadline.weight(.semibold))
                            ForEach(group.titles, id: \.self) { title in
                                Text(title)
                                    .font(.subheadline)
                                    .foregroundStyle(.secondary)
                            }
                        }
                    }
                    .accessibilityIdentifier("getFromDeviceUnmatched")
                }

                Button("Done") { dismiss() }
                    .buttonStyle(BrandPrimaryButtonStyle())
                    .accessibilityIdentifier("getFromDeviceDone")
            }
        }
    }

    static func downloadsLine(_ n: Int) -> String {
        n == 1 ? "Downloading 1 episode again." : "Downloading \(n.formatted()) episodes again."
    }

    static func importedLine(_ report: TransferImportReport) -> String {
        func count(_ n: Int, _ one: String, _ many: String) -> String {
            "\(n.formatted()) \(n == 1 ? one : many)"
        }
        return [
            count(report.subscribed.count, "show", "shows"),
            count(report.matchedEpisodes, "episode's progress", "episodes' progress"),
            count(report.historyImported, "history entry", "history entries"),
            "\(report.queued.formatted()) added to Up Next",
        ].joined(separator: " · ")
    }

    static func showTitle(_ feed: String, in document: TransferDocument) -> String {
        let title = document.allPodcasts.first(where: { $0.feedUrl == feed })?.title ?? ""
        return title.isEmpty ? feed : title
    }

    struct UnmatchedGroup {
        let show: String
        let titles: [String]
    }

    static func unmatchedByShow(_ report: TransferImportReport, in document: TransferDocument) -> [UnmatchedGroup] {
        var order: [String] = []
        var titles: [String: [String]] = [:]
        for episode in report.unmatchedEpisodes {
            let show = showTitle(episode.feedUrl, in: document)
            if titles[show] == nil { order.append(show) }
            let title = episode.match?.title ?? ""
            titles[show, default: []].append(title.isEmpty ? episode.episodeId : title)
        }
        return order.map { UnmatchedGroup(show: $0, titles: titles[$0] ?? []) }
    }

    // MARK: - Cloud consent (spec §4.1: consent is asked again on this phone)

    private func enableCloudAdDetection() {
        settings.cloudTranscriptProcessingConsentPrompted = true
        settings.cloudTranscriptProcessingConsentGranted = true
        settings.cloudTranscriptProcessingEnabled = true
        settings.unrelatedContentEnabled = true
        PodWashAnalytics.featureStateChanged("cloudAdDetection", isEnabled: true)
        isConsentPresented = false
    }

    private func declineCloudAdDetection() {
        settings.cloudTranscriptProcessingConsentPrompted = true
        settings.cloudTranscriptProcessingConsentGranted = false
        settings.cloudTranscriptProcessingEnabled = false
        PodWashAnalytics.action("Settings.cloudAdDetectionDeclined")
        isConsentPresented = false
    }
}
