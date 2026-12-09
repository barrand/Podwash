//
//  TransferRelayClient.swift
//  PodWash
//
//  The server half of "Switch devices" (docs/specs/device-transfer.md §6,
//  contracts/transfer/relay.v1.json). Uses the same Firebase credentials and
//  gateway as cloud ad detection, but never requires ad detection consent: the
//  listener starts every transfer by hand.
//

import Foundation

/// A live code on the server, returned to the sender.
nonisolated struct TransferCode: Equatable, Sendable {
    let word: String
    let expiresAt: Date
    let ownerToken: String
}

nonisolated enum TransferRelayStatus: String, Equatable, Sendable {
    case waiting
    case downloaded
    case completed
    case expired
    case cancelled
}

nonisolated struct TransferStatusReport: Equatable, Sendable {
    let status: TransferRelayStatus
    let expiresAt: Date?
}

nonisolated enum TransferRelayError: Error, Equatable, Sendable {
    /// `404 {"detail": "No transfer with that word"}`: one answer for every miss.
    case notFound
    /// `429 {"detail": "Too many tries"}` for a receiver.
    case tooManyTries(retryAfter: TimeInterval?)
    /// `429 {"detail": "Too many transfers"}` for a sender.
    case tooManyTransfers(retryAfter: TimeInterval?)
    /// `413`: the document is over the size limit.
    case tooLarge
    /// `503`: no word is free right now.
    case noWordFree
    /// Firebase isn't set up in this build, or no gateway is configured.
    case notAvailable
    /// Firebase Auth or App Check failed, or the gateway rejected them.
    case credentials
    /// No connection, or the server could not be reached.
    case network
    /// Any other status, or a body that isn't what the contract says.
    case invalidResponse
}

nonisolated struct TransferRelayClient: Sendable {
    static let ownerHeader = "X-Transfer-Owner"

    private struct CreatedBody: Decodable {
        let word: String
        let expiresAt: Int64
        let ownerToken: String

        enum CodingKeys: String, CodingKey {
            case word
            case expiresAt = "expires_at"
            case ownerToken = "owner_token"
        }
    }

    private struct StatusBody: Decodable {
        let status: String
        let expiresAt: Int64?

        enum CodingKeys: String, CodingKey {
            case status
            case expiresAt = "expires_at"
        }
    }

    private struct ErrorBody: Decodable {
        let detail: String?
    }

    private let endpoint: URL?
    private let credentials: any CloudCredentialProviding
    private let session: URLSession

    init(
        endpoint: URL?,
        credentials: any CloudCredentialProviding = FirebaseCloudCredentials(),
        session: URLSession = .shared
    ) {
        self.endpoint = endpoint
        self.credentials = credentials
        self.session = session
    }

    /// The production gateway that cloud ad detection uses. Consent is not consulted.
    @MainActor
    static func applicationDefault() -> TransferRelayClient {
        TransferRelayClient(endpoint: CloudAdDetectionConfiguration.applicationDefault(consentGranted: { true }).endpoint)
    }

    /// Words are matched case-insensitively after trimming spaces (spec §6.1).
    static func normalizedWord(_ word: String) -> String {
        word.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    }

    // MARK: - Sender

    /// `POST /v1/transfers` with the DEFLATE bytes.
    func create(payload: Data) async throws -> TransferCode {
        var request = try await makeRequest(method: "POST", path: ["v1", "transfers"])
        request.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
        request.httpBody = payload
        let (data, http) = try await send(request)
        guard http.statusCode == 200 else { throw Self.error(for: http, data: data, sending: true) }
        guard let body = try? JSONDecoder().decode(CreatedBody.self, from: data),
              !body.word.isEmpty, !body.ownerToken.isEmpty
        else { throw TransferRelayError.invalidResponse }
        return TransferCode(
            word: Self.normalizedWord(body.word),
            expiresAt: Self.date(epochMs: body.expiresAt),
            ownerToken: body.ownerToken
        )
    }

    /// `GET /v1/transfers/{word}/status` with the owner token.
    func status(word: String, ownerToken: String) async throws -> TransferStatusReport {
        var request = try await makeRequest(method: "GET", path: ["v1", "transfers", Self.normalizedWord(word), "status"])
        request.setValue(ownerToken, forHTTPHeaderField: Self.ownerHeader)
        let (data, http) = try await send(request)
        guard http.statusCode == 200 else { throw Self.error(for: http, data: data, sending: true) }
        guard let body = try? JSONDecoder().decode(StatusBody.self, from: data),
              let status = TransferRelayStatus(rawValue: body.status)
        else { throw TransferRelayError.invalidResponse }
        return TransferStatusReport(status: status, expiresAt: body.expiresAt.map(Self.date(epochMs:)))
    }

    /// `DELETE /v1/transfers/{word}` with the owner token.
    func cancel(word: String, ownerToken: String) async throws {
        var request = try await makeRequest(method: "DELETE", path: ["v1", "transfers", Self.normalizedWord(word)])
        request.setValue(ownerToken, forHTTPHeaderField: Self.ownerHeader)
        let (data, http) = try await send(request)
        guard (200..<300).contains(http.statusCode) else { throw Self.error(for: http, data: data, sending: true) }
    }

    // MARK: - Receiver

    /// `GET /v1/transfers/{word}`: the DEFLATE bytes.
    func fetch(word: String) async throws -> Data {
        let request = try await makeRequest(method: "GET", path: ["v1", "transfers", Self.normalizedWord(word)])
        let (data, http) = try await send(request)
        guard http.statusCode == 200 else { throw Self.error(for: http, data: data, sending: false) }
        return data
    }

    /// `POST /v1/transfers/{word}/complete`: deletes the copy on the server.
    func complete(word: String) async throws {
        let request = try await makeRequest(method: "POST", path: ["v1", "transfers", Self.normalizedWord(word), "complete"])
        let (data, http) = try await send(request)
        guard (200..<300).contains(http.statusCode) else { throw Self.error(for: http, data: data, sending: false) }
    }

    // MARK: - Plumbing

    private func makeRequest(method: String, path: [String]) async throws -> URLRequest {
        guard let endpoint else { throw TransferRelayError.notAvailable }
        var url = endpoint
        for component in path { url = url.appendingPathComponent(component) }
        var request = URLRequest(url: url)
        request.httpMethod = method
        request.timeoutInterval = 60
        let headers: [String: String]
        do {
            headers = try await credentials.authorizationHeaders()
        } catch CloudAdDetectionError.firebaseNotConfigured {
            throw TransferRelayError.notAvailable
        } catch CloudAdDetectionError.unavailable {
            throw TransferRelayError.notAvailable
        } catch is URLError {
            throw TransferRelayError.network
        } catch {
            throw TransferRelayError.credentials
        }
        for (name, value) in headers {
            request.setValue(value, forHTTPHeaderField: name)
        }
        return request
    }

    private func send(_ request: URLRequest) async throws -> (Data, HTTPURLResponse) {
        do {
            let (data, response) = try await session.data(for: request)
            guard let http = response as? HTTPURLResponse else { throw TransferRelayError.network }
            return (data, http)
        } catch let error as TransferRelayError {
            throw error
        } catch {
            throw TransferRelayError.network
        }
    }

    static func error(for http: HTTPURLResponse, data: Data, sending: Bool) -> TransferRelayError {
        let detail = (try? JSONDecoder().decode(ErrorBody.self, from: data))?.detail
        switch http.statusCode {
        case 404:
            return .notFound
        case 429:
            let retryAfter = http.value(forHTTPHeaderField: "Retry-After")
                .flatMap { TimeInterval($0.trimmingCharacters(in: .whitespaces)) }
            switch detail {
            case "Too many tries": return .tooManyTries(retryAfter: retryAfter)
            case "Too many transfers": return .tooManyTransfers(retryAfter: retryAfter)
            default: return sending ? .tooManyTransfers(retryAfter: retryAfter) : .tooManyTries(retryAfter: retryAfter)
            }
        case 413:
            return .tooLarge
        case 503:
            return .noWordFree
        case 401, 403:
            return .credentials
        default:
            return .invalidResponse
        }
    }

    private static func date(epochMs: Int64) -> Date {
        Date(timeIntervalSince1970: TimeInterval(epochMs) / 1000)
    }
}
