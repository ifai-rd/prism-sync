import Foundation

/// Where committed files end up. Implemented per platform.
protocol ReceiveSink: Sendable {
    /// Move the verified `file` into its final place and return a location string for the index.
    func store(file: URL, sha256: String, meta: CommitRequest, from peer: Peer) async throws -> String
    /// Whether a previously stored location still exists (used to prune the index).
    func exists(location: String) -> Bool
}

enum ReceiveEvent {
    case paired(Peer)
    case fileStored(name: String, size: Int64, from: String)
    case sessionEnded(from: String, sent: Int, skipped: Int, failed: Int)
}

struct ReceivedEntry: Codable {
    let sha256: String
    let name: String
    let size: Int64
    let location: String
    let from: String
    let storedAt: Date
}

/// Receiving side of the protocol (PROTOCOL.md §4–5).
actor Receiver {
    private let identity: DeviceIdentity
    private let sink: ReceiveSink
    private let peerLookup: @Sendable (String) async -> Peer?
    private let onEvent: @Sendable (ReceiveEvent) async -> Void

    private var nonces: [String: Date] = [:]
    private var index: [String: ReceivedEntry] = [:]
    private var pairing: (secret: Data, expires: Int, used: Bool)?
    /// Handles `/v1/folders/...` (PROTOCOL.md §9); returns nil for paths it does not own.
    private var folderHandler: (@Sendable (String, [String], Data, Peer) async -> (Int, Data)?)?

    func setFolderHandler(_ handler: @escaping @Sendable (String, [String], Data, Peer) async -> (Int, Data)?) {
        folderHandler = handler
    }
    private let partsDir: URL
    private let indexURL: URL

    init(identity: DeviceIdentity, sink: ReceiveSink,
         peerLookup: @escaping @Sendable (String) async -> Peer?,
         onEvent: @escaping @Sendable (ReceiveEvent) async -> Void) {
        self.identity = identity
        self.sink = sink
        self.peerLookup = peerLookup
        self.onEvent = onEvent
        let support = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("PrismSync", isDirectory: true)
        partsDir = support.appendingPathComponent("parts", isDirectory: true)
        indexURL = support.appendingPathComponent("received-index.json")
        try? FileManager.default.createDirectory(at: partsDir, withIntermediateDirectories: true)
        if let data = try? Data(contentsOf: indexURL),
           let entries = try? JSONDecoder().decode([ReceivedEntry].self, from: data) {
            index = Dictionary(entries.map { ($0.sha256, $0) }, uniquingKeysWith: { a, _ in a })
        }
    }

    func pruneIndex() {
        let before = index.count
        index = index.filter { sink.exists(location: $0.value.location) }
        if index.count != before { saveIndex() }
    }

    func recentEntries(limit: Int = 200) -> [ReceivedEntry] {
        Array(index.values.sorted { $0.storedAt > $1.storedAt }.prefix(limit))
    }

    /// Creates a fresh single-use pairing secret (PROTOCOL.md §3).
    func newPairingSecret(ttl: TimeInterval = 300) -> (secret: Data, expires: Int) {
        let secret = Data.random(count: 32)
        let expires = Int(Date().timeIntervalSince1970 + ttl)
        pairing = (secret, expires, false)
        return (secret, expires)
    }

    // MARK: routing

    func handle(_ req: HTTPServer.Request) async -> HTTPServer.Response {
        switch (req.method, req.path) {
        case ("GET", "/v1/hello"):
            return .json(200, HelloResponse(id: identity.id, name: identity.name, platform: .current, v: PrismConstants.protocolVersion))
        case ("POST", "/v1/pair"):
            return await handlePair(req)
        default:
            break
        }
        guard req.path.hasPrefix("/v1/") else {
            return .json(req.path.hasPrefix("/v") ? 426 : 404, ErrorBody(error: "unsupported_version", offset: nil))
        }
        return await handleAuthenticated(req)
    }

    private func handlePair(_ req: HTTPServer.Request) async -> HTTPServer.Response {
        guard var pairing, !pairing.used, Int(Date().timeIntervalSince1970) <= pairing.expires else {
            return .json(410, ErrorBody(error: "pairing_code_expired", offset: nil))
        }
        guard let body = try? JSONDecoder().decode(PairRequest.self, from: req.body),
              abs(Double(body.time) - Date().timeIntervalSince1970) <= PrismConstants.clockSkew,
              let proof = req.header("x-prism-proof"),
              PairingProof.equal(proof, PairingProof.initiator(secret: pairing.secret, initiatorId: body.id, time: body.time))
        else {
            return .json(401, ErrorBody(error: "bad_proof", offset: nil))
        }
        pairing.used = true
        self.pairing = pairing

        let key = PairKeys.derivePairKey(secret: pairing.secret, idA: body.id, idB: identity.id)
        let peer = Peer(id: body.id.lowercased(), name: body.name, platform: body.platform, pairKey: key,
                        lastHost: req.remoteHost, lastPort: body.port, pairedAt: Date())
        await onEvent(.paired(peer))

        var response = HTTPServer.Response.json(200, PairResponse(id: identity.id, name: identity.name, platform: .current))
        response.headers["X-Prism-Proof"] = PairingProof.responder(secret: pairing.secret, responderId: identity.id, initiatorId: body.id)
        return response
    }

    private func handleAuthenticated(_ req: HTTPServer.Request) async -> HTTPServer.Response {
        guard let deviceId = req.header("x-prism-device")?.lowercased(),
              let peer = await peerLookup(deviceId) else {
            return .json(401, ErrorBody(error: "unknown_device", offset: nil))
        }
        let keys = peer.keys
        guard let time = req.header("x-prism-time"), let t = Double(time),
              abs(t - Date().timeIntervalSince1970) <= PrismConstants.clockSkew,
              let nonce = req.header("x-prism-nonce"), nonce.count >= 16,
              let sig = req.header("x-prism-sig"),
              keys.verify(PairKeys.requestCanonical(method: req.method, pathWithQuery: req.target, time: time, nonce: nonce, body: req.body), signature: sig)
        else {
            return .json(401, ErrorBody(error: "bad_signature", offset: nil))
        }
        let now = Date()
        nonces = nonces.filter { now.timeIntervalSince($0.value) < 600 }
        guard nonces[nonce] == nil else { return .json(401, ErrorBody(error: "replay", offset: nil)) }
        nonces[nonce] = now

        let plaintext: Data
        do { plaintext = req.body.isEmpty ? Data() : try keys.open(req.body, path: req.path) } catch {
            return .json(400, ErrorBody(error: "bad_seal", offset: nil))
        }

        let parts = req.path.split(separator: "/").map(String.init)
        let status: Int
        let out: Data
        if parts.count > 1, parts[1] == "folders", let handler = folderHandler,
           let handled = await handler(req.method, parts, plaintext, peer) {
            (status, out) = handled
        } else {
            let (code, value): (Int, Encodable) = await route(req, body: plaintext, peer: peer)
            status = code
            out = (try? JSONEncoder().encode(AnyEncodable(value))) ?? Data()
        }
        let sealed = (try? keys.seal(out, path: req.path)) ?? Data()
        var response = HTTPServer.Response(status: status, headers: ["Content-Type": "application/x-prism-sealed"], body: sealed)
        response.headers["X-Prism-Sig"] = keys.sign(PairKeys.responseCanonical(requestNonce: nonce, status: status, body: sealed))
        return response
    }

    private func route(_ req: HTTPServer.Request, body: Data, peer: Peer) async -> (Int, Encodable) {
        let parts = req.path.split(separator: "/").map(String.init)   // ["v1", "blob", sha, ("commit")]
        let second = parts.count > 1 ? parts[1] : ""
        switch (req.method, parts.count, second) {
        case ("POST", 2, "manifest"):
            guard let m = try? JSONDecoder().decode(ManifestRequest.self, from: body), m.files.count <= PrismConstants.manifestBatch else {
                return (400, ErrorBody(error: "bad_manifest", offset: nil))
            }
            let items = m.files.map { f -> ManifestItem in
                let sha = f.sha256.lowercased()
                if index[sha] != nil { return ManifestItem(sha256: sha, state: "have", offset: nil) }
                return ManifestItem(sha256: sha, state: "need", offset: partLength(sha))
            }
            return (200, ManifestResponse(items: items))

        case ("PUT", 3, "blob"):
            let sha = parts[2].lowercased()
            guard Self.isSHA(sha), let offset = Int64(req.query["offset"] ?? "") else {
                return (400, ErrorBody(error: "bad_request", offset: nil))
            }
            let current = partLength(sha)
            guard offset == current else { return (409, ErrorBody(error: "offset_mismatch", offset: current)) }
            do {
                let url = partURL(sha)
                if !FileManager.default.fileExists(atPath: url.path) { FileManager.default.createFile(atPath: url.path, contents: nil) }
                let handle = try FileHandle(forWritingTo: url)
                try handle.seekToEnd()
                try handle.write(contentsOf: body)
                try handle.close()
            } catch {
                return (500, ErrorBody(error: "write_failed", offset: nil))
            }
            return (200, ChunkResponse(received: current + Int64(body.count)))

        case ("POST", 4, "blob") where parts[3] == "commit":
            let sha = parts[2].lowercased()
            guard Self.isSHA(sha), let meta = try? JSONDecoder().decode(CommitRequest.self, from: body) else {
                return (400, ErrorBody(error: "bad_request", offset: nil))
            }
            if index[sha] != nil { return (200, CommitResponse(state: "stored")) }
            let url = partURL(sha)
            guard partLength(sha) == meta.size else { return (409, ErrorBody(error: "incomplete", offset: partLength(sha))) }
            guard let (hash, _) = try? Hashing.sha256Hex(fileAt: url), hash == sha else {
                try? FileManager.default.removeItem(at: url)
                return (422, ErrorBody(error: "hash_mismatch", offset: nil))
            }
            do {
                let location = try await sink.store(file: url, sha256: sha, meta: meta, from: peer)
                index[sha] = ReceivedEntry(sha256: sha, name: meta.name, size: meta.size, location: location, from: peer.name, storedAt: Date())
                saveIndex()
                try? FileManager.default.removeItem(at: url)
                await onEvent(.fileStored(name: meta.name, size: meta.size, from: peer.name))
                return (200, CommitResponse(state: "stored"))
            } catch {
                return (500, ErrorBody(error: "store_failed: \(error.localizedDescription)", offset: nil))
            }

        case ("POST", 3, "session") where parts[2] == "end":
            if let end = try? JSONDecoder().decode(SessionEndRequest.self, from: body) {
                await onEvent(.sessionEnded(from: peer.name, sent: end.sent, skipped: end.skipped, failed: end.failed))
            }
            return (200, CommitResponse(state: "ok"))

        default:
            return (404, ErrorBody(error: "not_found", offset: nil))
        }
    }

    // MARK: helpers

    private func partURL(_ sha: String) -> URL { partsDir.appendingPathComponent("\(sha).part") }

    private func partLength(_ sha: String) -> Int64 {
        let attrs = try? FileManager.default.attributesOfItem(atPath: partURL(sha).path)
        return (attrs?[.size] as? NSNumber)?.int64Value ?? 0
    }

    private func saveIndex() {
        if let data = try? JSONEncoder().encode(Array(index.values)) {
            try? data.write(to: indexURL, options: .atomic)
        }
    }

    private static func isSHA(_ s: String) -> Bool {
        s.count == 64 && s.allSatisfy { $0.isHexDigit }
    }
}

struct AnyEncodable: Encodable {
    let value: Encodable
    init(_ value: Encodable) { self.value = value }
    func encode(to encoder: Encoder) throws { try value.encode(to: encoder) }
}

/// Picks a non-clashing file name inside `dir`: "a.jpg", "a (2).jpg", ...
func uniqueURL(in dir: URL, name: String) -> URL {
    let safe = name.replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: ":", with: "_")
    var url = dir.appendingPathComponent(safe)
    let base = (safe as NSString).deletingPathExtension
    let ext = (safe as NSString).pathExtension
    var n = 2
    while FileManager.default.fileExists(atPath: url.path) {
        url = dir.appendingPathComponent(ext.isEmpty ? "\(base) (\(n))" : "\(base) (\(n)).\(ext)")
        n += 1
    }
    return url
}

/// Sanitises a relative folder from a peer so it can't escape the destination.
func safeRelativePath(_ rel: String?) -> String? {
    guard let rel, !rel.isEmpty else { return nil }
    let parts = rel.split(separator: "/").map(String.init).filter { !$0.isEmpty && $0 != "." && $0 != ".." }
    return parts.isEmpty ? nil : parts.joined(separator: "/")
}
