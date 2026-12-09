//
//  TransferRelayClientTests.swift
//  PodWashTests
//
//  The relay client against a stub URLProtocol, with paths, status codes and
//  detail strings read from contracts/transfer/relay.v1.json.
//

import XCTest
@testable import PodWash

private struct RelayCredentialsStub: CloudCredentialProviding {
    func authorizationHeaders() async throws -> [String: String] {
        ["Authorization": "Bearer fixture", "X-Firebase-AppCheck": "fixture-app-check"]
    }
}

private struct UnconfiguredCredentialsStub: CloudCredentialProviding {
    func authorizationHeaders() async throws -> [String: String] {
        throw CloudAdDetectionError.firebaseNotConfigured
    }
}

private final class RelayURLProtocol: URLProtocol {
    nonisolated(unsafe) static var handler: ((URLRequest) throws -> (HTTPURLResponse, Data))?

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        do {
            guard let handler = Self.handler else { throw URLError(.unknown) }
            let (response, data) = try handler(request)
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            client?.urlProtocol(self, didLoad: data)
            client?.urlProtocolDidFinishLoading(self)
        } catch {
            client?.urlProtocol(self, didFailWithError: error)
        }
    }

    override func stopLoading() {}

    static func bodyData(from request: URLRequest) throws -> Data {
        if let body = request.httpBody { return body }
        guard let stream = request.httpBodyStream else { return Data() }
        stream.open()
        defer { stream.close() }
        var result = Data()
        var buffer = [UInt8](repeating: 0, count: 4_096)
        while stream.hasBytesAvailable {
            let count = stream.read(&buffer, maxLength: buffer.count)
            if count < 0 { throw stream.streamError ?? URLError(.cannotDecodeContentData) }
            if count == 0 { break }
            result.append(buffer, count: count)
        }
        return result
    }
}

/// Runs on the URL loading thread, so it lives outside the main-actor test class.
private func relayReply(
    _ request: URLRequest,
    _ status: Int,
    _ body: Data = Data(),
    headers: [String: String] = [:]
) throws -> (HTTPURLResponse, Data) {
    guard let url = request.url,
          let response = HTTPURLResponse(url: url, statusCode: status, httpVersion: "HTTP/1.1", headerFields: headers)
    else { throw URLError(.badURL) }
    return (response, body)
}

@MainActor
final class TransferRelayClientTests: XCTestCase {
    private let endpoint = URL(string: "https://fixture.podwash.tests")!

    override func tearDown() {
        RelayURLProtocol.handler = nil
        super.tearDown()
    }

    // MARK: - Contract

    private func contract() throws -> [String: Any] {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .appendingPathComponent("contracts/transfer/relay.v1.json")
        return try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any])
    }

    private func path(_ name: String, word: String = "castle") throws -> (method: String, path: String) {
        let paths = try XCTUnwrap(contract()["paths"] as? [String: [String: String]])
        let entry = try XCTUnwrap(paths[name])
        return (
            try XCTUnwrap(entry["method"]),
            try XCTUnwrap(entry["path"]).replacingOccurrences(of: "{word}", with: word)
        )
    }

    private func response(_ name: String) throws -> [String: Any] {
        let responses = try XCTUnwrap(contract()["responses"] as? [String: [String: Any]])
        return try XCTUnwrap(responses[name])
    }

    private func status(_ name: String) throws -> Int {
        try XCTUnwrap((response(name)["httpStatus"] as? NSNumber)?.intValue)
    }

    /// The contract's error body for `name`: `{"detail": "…"}`.
    private func errorBody(_ name: String) throws -> Data {
        let detail = try XCTUnwrap(response(name)["detail"] as? String)
        return try JSONSerialization.data(withJSONObject: ["detail": detail])
    }

    private func client(credentials: any CloudCredentialProviding = RelayCredentialsStub()) -> TransferRelayClient {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [RelayURLProtocol.self]
        return TransferRelayClient(endpoint: endpoint, credentials: credentials, session: URLSession(configuration: configuration))
    }

    private func assertThrows<T>(
        _ expected: TransferRelayError,
        _ body: () async throws -> T,
        file: StaticString = #filePath,
        line: UInt = #line
    ) async {
        do {
            _ = try await body()
            XCTFail("expected \(expected)", file: file, line: line)
        } catch {
            XCTAssertEqual(error as? TransferRelayError, expected, file: file, line: line)
        }
    }

    // MARK: - Sender

    func testCreateUploadsDeflateBytesAndReturnsTheCode() async throws {
        let create = try path("create")
        let created = try response("created")
        let example = try XCTUnwrap(created["example"] as? [String: Any])
        let payload = Data([0x01, 0x02, 0x03, 0x04])
        RelayURLProtocol.handler = { request in
            XCTAssertEqual(request.httpMethod, create.method)
            XCTAssertEqual(request.url?.path, create.path)
            XCTAssertEqual(request.value(forHTTPHeaderField: "Content-Type"), "application/octet-stream")
            XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer fixture")
            XCTAssertEqual(request.value(forHTTPHeaderField: "X-Firebase-AppCheck"), "fixture-app-check")
            XCTAssertEqual(try RelayURLProtocol.bodyData(from: request), payload)
            return try relayReply(request, 200, JSONSerialization.data(withJSONObject: example))
        }

        let code = try await client().create(payload: payload)

        XCTAssertEqual(code.word, example["word"] as? String)
        XCTAssertEqual(code.ownerToken, example["owner_token"] as? String)
        let expiresAt = try XCTUnwrap((example["expires_at"] as? NSNumber)?.doubleValue)
        XCTAssertEqual(code.expiresAt, Date(timeIntervalSince1970: expiresAt / 1000))
    }

    func testCreateErrorsAreTyped() async throws {
        let cases: [(String, TransferRelayError, [String: String])] = [
            ("tooManyTransfers", .tooManyTransfers(retryAfter: 120), ["Retry-After": "120"]),
            ("tooLarge", .tooLarge, [:]),
            ("noWordFree", .noWordFree, [:]),
        ]
        for (name, expected, headers) in cases {
            let code = try status(name)
            let body = try errorBody(name)
            RelayURLProtocol.handler = { request in try relayReply(request, code, body, headers: headers) }
            await assertThrows(expected) { try await self.client().create(payload: Data([0x00])) }
        }
    }

    func testStatusSendsOwnerTokenAndDecodesEveryValue() async throws {
        let statusPath = try path("status")
        let values = try XCTUnwrap(response("status")["values"] as? [String])
        for value in values {
            RelayURLProtocol.handler = { request in
                XCTAssertEqual(request.httpMethod, statusPath.method)
                XCTAssertEqual(request.url?.path, statusPath.path)
                XCTAssertEqual(request.value(forHTTPHeaderField: "X-Transfer-Owner"), "owner-token")
                let json: [String: Any] = ["status": value, "expires_at": 1_765_200_900_000]
                let body = try JSONSerialization.data(withJSONObject: json)
                return try relayReply(request, 200, body)
            }
            let report = try await client().status(word: "castle", ownerToken: "owner-token")
            XCTAssertEqual(report.status.rawValue, value)
            XCTAssertEqual(report.expiresAt, Date(timeIntervalSince1970: 1_765_200_900))
        }
    }

    func testCancelSendsDeleteWithOwnerToken() async throws {
        let cancel = try path("cancel")
        let cancelled = try status("cancelled")
        RelayURLProtocol.handler = { request in
            XCTAssertEqual(request.httpMethod, cancel.method)
            XCTAssertEqual(request.url?.path, cancel.path)
            XCTAssertEqual(request.value(forHTTPHeaderField: "X-Transfer-Owner"), "owner-token")
            return try relayReply(request, cancelled)
        }
        try await client().cancel(word: "castle", ownerToken: "owner-token")
    }

    // MARK: - Receiver

    func testFetchNormalizesTheWordAndReturnsBytes() async throws {
        let fetch = try path("fetch")
        let payload = Data([0xCA, 0xFE])
        RelayURLProtocol.handler = { request in
            XCTAssertEqual(request.httpMethod, fetch.method)
            XCTAssertEqual(request.url?.path, fetch.path)
            return try relayReply(request, 200, payload)
        }
        let data = try await client().fetch(word: "  Castle \n")
        XCTAssertEqual(data, payload)
    }

    func testFetchErrorsAreTyped() async throws {
        let cases: [(String, TransferRelayError, [String: String])] = [
            ("notFound", .notFound, [:]),
            ("tooManyTries", .tooManyTries(retryAfter: 900), ["Retry-After": "900"]),
            ("tooManyTries", .tooManyTries(retryAfter: nil), [:]),
        ]
        for (name, expected, headers) in cases {
            let code = try status(name)
            let body = try errorBody(name)
            RelayURLProtocol.handler = { request in try relayReply(request, code, body, headers: headers) }
            await assertThrows(expected) { try await self.client().fetch(word: "castle") }
        }
    }

    func testCompletePostsToCompletePath() async throws {
        let complete = try path("complete")
        let completed = try status("completed")
        RelayURLProtocol.handler = { request in
            XCTAssertEqual(request.httpMethod, complete.method)
            XCTAssertEqual(request.url?.path, complete.path)
            return try relayReply(request, completed)
        }
        try await client().complete(word: "CASTLE")

        let notFound = try status("notFound")
        let body = try errorBody("notFound")
        RelayURLProtocol.handler = { request in try relayReply(request, notFound, body) }
        await assertThrows(.notFound) { try await self.client().complete(word: "castle") }
    }

    func testNetworkAndCredentialFailuresAreTyped() async throws {
        RelayURLProtocol.handler = { _ in throw URLError(.notConnectedToInternet) }
        await assertThrows(.network) { try await self.client().fetch(word: "castle") }

        await assertThrows(.notAvailable) {
            try await self.client(credentials: UnconfiguredCredentialsStub()).create(payload: Data([0x00]))
        }

        let unconfigured = TransferRelayClient(endpoint: nil, credentials: RelayCredentialsStub())
        await assertThrows(.notAvailable) { try await unconfigured.fetch(word: "castle") }
    }

    func testWordIsLowercasedAndTrimmed() {
        XCTAssertEqual(TransferRelayClient.normalizedWord("  CaStLe\t"), "castle")
    }
}
