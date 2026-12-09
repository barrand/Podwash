//
//  SendToDeviceView.swift
//  PodWash
//
//  Settings → Switch devices → Send to another device
//  (docs/specs/device-transfer.md §7). Uploads the library and shows one word.
//

import SwiftUI

/// Everything the two Switch devices screens need, built by the app shell.
struct DeviceTransferServices {
    let makeExporter: () -> TransferExporter
    let makeImporter: () -> TransferImporter
    let relay: TransferRelayClient
    /// False when Firebase isn't set up in this build.
    let isAvailable: () -> Bool
}

enum DeviceTransferCopy {
    static let unavailable = "Switching devices isn't available in this build."
    static let unreachable = "Couldn't reach PodWash. Check your connection and try again."
    static let sendRateLimited = "You've made several codes in a row. Try again in a few minutes."
    static let noWordFree = "No codes are free right now. Try again in a few minutes."
    static let privacy = "Your library is kept on PodWash's server for up to 15 minutes, until your other device imports it."
}

extension TransferRelayError {
    /// Sender copy (spec §7 Errors).
    var sendMessage: String {
        switch self {
        case .notAvailable: return DeviceTransferCopy.unavailable
        case .tooManyTransfers, .tooManyTries: return DeviceTransferCopy.sendRateLimited
        case .noWordFree: return DeviceTransferCopy.noWordFree
        case .tooLarge: return TransferCodecError.tooLarge.message
        case .notFound, .credentials, .network, .invalidResponse: return DeviceTransferCopy.unreachable
        }
    }
}

struct SendToDeviceView: View {
    /// A word lives 15 minutes (contracts/transfer/relay.v1.json `lifetimes.liveSeconds`).
    static let liveSeconds: TimeInterval = 900
    static let pollInterval: Duration = .seconds(3)

    let services: DeviceTransferServices

    @Environment(\.dismiss) private var dismiss

    private enum Phase: Equatable {
        case unavailable
        case uploading
        case live(TransferCode)
        case moved
        case expired
        case failed(String)
    }

    @State private var phase: Phase = .uploading
    @State private var counts: TransferCounts?
    @State private var otherDeviceImporting = false
    @State private var attempt = 0

    var body: some View {
        ScrollView {
            VStack(spacing: 20) {
                content
            }
            .padding(24)
            .frame(maxWidth: .infinity)
        }
        .navigationTitle("Send to another device")
        .navigationBarTitleDisplayMode(.inline)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("sendToDeviceRoot")
        .task(id: attempt) { await makeCode() }
        .task(id: liveWord) { await pollStatus() }
    }

    @ViewBuilder
    private var content: some View {
        switch phase {
        case .unavailable:
            message(DeviceTransferCopy.unavailable, symbol: "exclamationmark.triangle")
        case .uploading:
            ProgressView()
            Text("Getting a code…")
                .foregroundStyle(.secondary)
                .accessibilityIdentifier("sendToDeviceUploading")
        case let .live(code):
            liveContent(code)
        case .moved:
            Image(systemName: "checkmark.circle.fill")
                .font(.system(size: 56))
                .foregroundStyle(BrandTheme.primary)
                .accessibilityHidden(true)
            Text("Moved")
                .font(.title2.weight(.bold))
                .accessibilityIdentifier("sendToDeviceMoved")
            Text("Your library is on your other device. The copy on the server is deleted.")
                .multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
            Button("Done") { dismiss() }
                .buttonStyle(BrandPrimaryButtonStyle())
                .accessibilityIdentifier("sendToDeviceDone")
        case .expired:
            message("This code expired.", symbol: "clock.badge.exclamationmark")
            Button("Get a new code") { attempt += 1 }
                .buttonStyle(BrandPrimaryButtonStyle())
                .accessibilityIdentifier("sendToDeviceNewCode")
        case let .failed(text):
            message(text, symbol: "exclamationmark.triangle")
            Button("Try again") { attempt += 1 }
                .buttonStyle(BrandPrimaryButtonStyle())
                .accessibilityIdentifier("sendToDeviceRetry")
        }
    }

    @ViewBuilder
    private func liveContent(_ code: TransferCode) -> some View {
        Text("On your other device, open PodWash → Settings → Get from another device and enter")
            .multilineTextAlignment(.center)
            .fixedSize(horizontal: false, vertical: true)

        Text(code.word)
            .font(.system(size: 52, weight: .bold, design: .rounded))
            .textSelection(.enabled)
            .accessibilityIdentifier("transferWord")

        TimelineView(.periodic(from: .now, by: 1)) { context in
            let remaining = min(Self.liveSeconds, max(0, code.expiresAt.timeIntervalSince(context.date)))
            VStack(spacing: 6) {
                Text("Expires in \(Self.clock(remaining))")
                    .font(.subheadline.monospacedDigit())
                    .accessibilityIdentifier("transferExpiresIn")
                ProgressView(value: remaining, total: Self.liveSeconds)
                    .accessibilityLabel("Time left")
            }
        }

        if let counts {
            Text(counts.line)
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
                .accessibilityIdentifier("sendToDeviceCounts")
        }

        if otherDeviceImporting {
            HStack(spacing: 8) {
                ProgressView()
                Text("Your other device is importing…")
            }
            .accessibilityIdentifier("sendToDeviceImporting")
        }

        Text(DeviceTransferCopy.privacy)
            .font(.footnote)
            .foregroundStyle(.secondary)
            .multilineTextAlignment(.center)
            .fixedSize(horizontal: false, vertical: true)

        Button("Cancel code", role: .destructive) { cancel(code) }
            .buttonStyle(BrandSecondaryButtonStyle())
            .accessibilityIdentifier("sendToDeviceCancel")
    }

    private func message(_ text: String, symbol: String) -> some View {
        VStack(spacing: 12) {
            Image(systemName: symbol)
                .font(.system(size: 40))
                .foregroundStyle(.secondary)
                .accessibilityHidden(true)
            Text(text)
                .multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityIdentifier("sendToDeviceMessage")
        }
    }

    // MARK: - Actions

    private var liveWord: String? {
        if case let .live(code) = phase { return code.word }
        return nil
    }

    private func makeCode() async {
        guard services.isAvailable() else {
            phase = .unavailable
            return
        }
        phase = .uploading
        otherDeviceImporting = false
        do {
            let file = try services.makeExporter().makeFile()
            counts = TransferCounts(shows: file.podcasts.count, historyEntries: file.history.count, queued: file.queue.count)
            let payload = try TransferCodec.encode(file)
            let code = try await services.relay.create(payload: payload)
            phase = .live(code)
        } catch let error as TransferRelayError {
            phase = error == .notAvailable ? .unavailable : .failed(error.sendMessage)
        } catch let error as TransferCodecError {
            phase = .failed(error.message)
        } catch {
            phase = .failed("Couldn't read your library on this phone. Try again.")
        }
    }

    /// Polls while the screen is open; leaving the screen cancels this task.
    private func pollStatus() async {
        guard case let .live(code) = phase else { return }
        while !Task.isCancelled {
            do {
                try await Task.sleep(for: Self.pollInterval)
            } catch {
                return
            }
            guard phase == .live(code) else { return }
            if let report = try? await services.relay.status(word: code.word, ownerToken: code.ownerToken) {
                guard phase == .live(code) else { return }
                switch report.status {
                case .waiting:
                    break
                case .downloaded:
                    otherDeviceImporting = true
                case .completed:
                    phase = .moved
                    return
                case .expired, .cancelled:
                    phase = .expired
                    return
                }
            }
            if Date() >= code.expiresAt {
                phase = .expired
                return
            }
        }
    }

    /// Sends DELETE and closes the screen; the request finishes on its own.
    private func cancel(_ code: TransferCode) {
        let relay = services.relay
        Task { try? await relay.cancel(word: code.word, ownerToken: code.ownerToken) }
        dismiss()
    }

    static func clock(_ seconds: TimeInterval) -> String {
        let total = Int(seconds.rounded(.up))
        return String(format: "%02d:%02d", total / 60, total % 60)
    }
}
