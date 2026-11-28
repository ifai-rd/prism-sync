import Foundation

/// Talks to one paired peer (PROTOCOL.md §4–5).
final class PeerClient {
    let peer: Peer
    let host: String
    let port: Int
    private let keys: PairKeys
    private let identity = DeviceIdentity.shared
    private let session: URLSession

    init(peer: Peer, host: String, port: Int) {
        self.peer = peer
        self.host = host
        self.port = port
        self.keys = peer.keys
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 60
        config.httpMaximumConnectionsPerHost = 4
        config.waitsForConnectivity = false
        self.session = URLSession(configuration: config)
    }

    private var baseURL: String {
        host.contains(":") ? "http://[\(host)]:\(port)" : "http://\(host):\(port)"
    }

    // MARK: unauthenticated

    static func hello(host: String, port: Int) async throws -> HelloResponse {
        let base = host.contains(":") ? "http://[\(host)]:\(port)" : "http://\(host):\(port)"
        var req = URLRequest(url: URL(string: base + "/v1/hello")!)
        req.timeoutInterval = 4
        let (data, resp) = try await URLSession.shared.data(for: req)
        guard (resp as? HTTPURLResponse)?.statusCode == 200 else { throw PrismError.peerUnreachable }
        return try JSONDecoder().decode(HelloResponse.self, from: data)
    }

    /// Initiator side of pairing: we scanned `code`.
    static func pair(code: PairingCode, localPort: Int) async throws -> Peer {
        guard Int(Date().timeIntervalSince1970) <= code.expires else { throw PrismError.pairingExpired }
        let me = DeviceIdentity.shared
        let time = Int(Date().timeIntervalSince1970)
        let body = try JSONEncoder().encode(PairRequest(id: me.id, name: me.name, platform: .current, port: localPort, time: time))

        var lastError: Error = PrismError.peerUnreachable
        for host in code.hosts {
            let base = host.contains(":") ? "http://[\(host)]:\(code.port)" : "http://\(host):\(code.port)"
            var req = URLRequest(url: URL(string: base + "/v1/pair")!)
            req.httpMethod = "POST"
            req.timeoutInterval = 6
            req.httpBody = body
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
            req.setValue(PairingProof.initiator(secret: code.secret, initiatorId: me.id, time: time), forHTTPHeaderField: "X-Prism-Proof")
            do {
                let (data, resp) = try await URLSession.shared.data(for: req)
                guard let http = resp as? HTTPURLResponse else { continue }
                if http.statusCode == 410 { throw PrismError.pairingExpired }
                guard http.statusCode == 200 else { throw PrismError.badResponse(http.statusCode, String(data: data, encoding: .utf8)) }
                let info = try JSONDecoder().decode(PairResponse.self, from: data)
                let expected = PairingProof.responder(secret: code.secret, responderId: info.id, initiatorId: me.id)
                guard info.id.lowercased() == code.id.lowercased(),
                      let proof = http.value(forHTTPHeaderField: "X-Prism-Proof"),
                      PairingProof.equal(proof, expected) else { throw PrismError.crypto }
                let key = PairKeys.derivePairKey(secret: code.secret, idA: me.id, idB: info.id)
                return Peer(id: info.id.lowercased(), name: info.name, platform: info.platform, pairKey: key,
                            lastHost: host, lastPort: code.port, pairedAt: Date())
            } catch let e as PrismError {
                throw e
            } catch {
                lastError = error
            }
        }
        throw lastError
    }

    // MARK: sealed calls

    func call<Req: Encodable, Res: Decodable>(_ method: String, _ path: String, query: String = "", json: Req, as: Res.Type) async throws -> (Int, Res?, ErrorBody?) {
        try await call(method, path, query: query, plaintext: JSONEncoder().encode(json), as: Res.self)
    }

    func call<Res: Decodable>(_ method: String, _ path: String, query: String = "", plaintext: Data, as: Res.Type) async throws -> (Int, Res?, ErrorBody?) {
        let (status, plain) = try await exchange(method, path, query: query, plaintext: plaintext)
        if (200..<300).contains(status) {
            return (status, try JSONDecoder().decode(Res.self, from: plain), nil)
        }
        return (status, nil, try? JSONDecoder().decode(ErrorBody.self, from: plain))
    }

    /// One signed, sealed round trip; returns the status and the opened body.
    func exchange(_ method: String, _ path: String, query: String = "", plaintext: Data) async throws -> (Int, Data) {
        let target = query.isEmpty ? path : "\(path)?\(query)"
        let body = try keys.seal(plaintext, path: path)
        let time = String(Int(Date().timeIntervalSince1970))
        let nonce = B64URL.encode(.random(count: 16))

        var req = URLRequest(url: URL(string: baseURL + target)!)
        req.httpMethod = method
        req.httpBody = body
        req.setValue("application/x-prism-sealed", forHTTPHeaderField: "Content-Type")
        req.setValue(identity.id, forHTTPHeaderField: "X-Prism-Device")
        req.setValue(time, forHTTPHeaderField: "X-Prism-Time")
        req.setValue(nonce, forHTTPHeaderField: "X-Prism-Nonce")
        req.setValue(keys.sign(PairKeys.requestCanonical(method: method, pathWithQuery: target, time: time, nonce: nonce, body: body)),
                     forHTTPHeaderField: "X-Prism-Sig")

        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse else { throw PrismError.peerUnreachable }
        guard let sig = http.value(forHTTPHeaderField: "X-Prism-Sig"),
              keys.verify(PairKeys.responseCanonical(requestNonce: nonce, status: http.statusCode, body: data), signature: sig) else {
            if http.statusCode == 401 { throw PrismError.unauthorized }
            throw PrismError.badResponse(http.statusCode, String(data: data.prefix(200), encoding: .utf8))
        }
        return (http.statusCode, data.isEmpty ? Data() : try keys.open(data, path: path))
    }

    // MARK: transfer primitives

    func manifest(session: String, files: [FileMeta]) async throws -> [ManifestItem] {
        let (status, res, err) = try await call("POST", "/v1/manifest", json: ManifestRequest(session: session, files: files), as: ManifestResponse.self)
        guard let res else { throw PrismError.badResponse(status, err?.error) }
        return res.items
    }

    /// Uploads `file` (whose hash is `meta.sha256`) starting at `offset`, then commits it.
    /// `progress` receives the number of new bytes after each chunk.
    func upload(file: URL, meta: FileMeta, from offset: Int64, progress: (Int64) -> Void) async throws {
        var offset = offset
        var restarted = false
        let handle = try FileHandle(forReadingFrom: file)
        defer { try? handle.close() }

        while true {
            try Task.checkCancellation()
            if offset < meta.size {
                try handle.seek(toOffset: UInt64(offset))
                let chunk = try handle.read(upToCount: PrismConstants.chunkSize) ?? Data()
                let (status, res, err) = try await call("PUT", "/v1/blob/\(meta.sha256)", query: "offset=\(offset)", plaintext: chunk, as: ChunkResponse.self)
                if let res {
                    progress(res.received - offset)
                    offset = res.received
                } else if status == 409, let current = err?.offset {
                    offset = current      // receiver has a different view; continue from there
                } else {
                    throw PrismError.badResponse(status, err?.error)
                }
                continue
            }

            let commit = CommitRequest(name: meta.name, size: meta.size, kind: meta.kind, created: meta.created,
                                       modified: meta.modified, album: meta.album, rel: meta.rel)
            let (status, res, err) = try await call("POST", "/v1/blob/\(meta.sha256)/commit", json: commit, as: CommitResponse.self)
            if res != nil { return }
            if status == 422 && !restarted {
                restarted = true          // corrupted on the wire or on disk: one full retry
                offset = 0
                continue
            }
            if status == 409, let current = err?.offset { offset = current; continue }
            throw status == 422 ? PrismError.hashMismatch : PrismError.badResponse(status, err?.error)
        }
    }

    func endSession(_ end: SessionEndRequest) async {
        _ = try? await call("POST", "/v1/session/end", json: end, as: CommitResponse.self)
    }
}
