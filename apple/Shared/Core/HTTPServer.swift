import Foundation
import Network

/// A deliberately small HTTP/1.1 server on Network.framework.
/// Bodies are bounded (≤ 8 MiB) because the protocol sends files in 4 MiB chunks.
final class HTTPServer {
    struct Request {
        let method: String
        let target: String               // path + query, exactly as received
        let path: String
        let query: [String: String]
        let headers: [String: String]    // lowercased names
        let body: Data
        let remoteHost: String?

        func header(_ name: String) -> String? { headers[name.lowercased()] }
    }

    struct Response {
        var status: Int
        var headers: [String: String] = [:]
        var body: Data = Data()

        static func json<T: Encodable>(_ status: Int, _ value: T) -> Response {
            Response(status: status, headers: ["Content-Type": "application/json"],
                     body: (try? JSONEncoder().encode(value)) ?? Data())
        }
    }

    typealias Handler = (Request) async -> Response

    private static let maxHeader = 64 * 1024
    private static let maxBody = 8 * 1024 * 1024

    private let queue = DispatchQueue(label: "app.prismsync.http")
    private var listener: NWListener?
    private let handler: Handler
    private(set) var port: UInt16 = 0
    var onStateChange: ((NWListener.State) -> Void)?

    init(handler: @escaping Handler) {
        self.handler = handler
    }

    /// Starts listening on `preferredPort` (falls back to any free port) and advertises `service`.
    func start(preferredPort: UInt16, service: NWListener.Service?) throws {
        let listener: NWListener
        do {
            listener = try makeListener(port: NWEndpoint.Port(rawValue: preferredPort)!)
        } catch {
            listener = try makeListener(port: .any)
        }
        listener.service = service
        listener.newConnectionHandler = { [weak self] connection in self?.accept(connection) }
        listener.stateUpdateHandler = { [weak self, weak listener] state in
            if case .ready = state, let p = listener?.port?.rawValue { self?.port = p }
            self?.onStateChange?(state)
        }
        listener.start(queue: queue)
        self.listener = listener
    }

    func updateService(_ service: NWListener.Service?) {
        listener?.service = service
    }

    func stop() {
        listener?.cancel()
        listener = nil
    }

    private func makeListener(port: NWEndpoint.Port) throws -> NWListener {
        let params = NWParameters.tcp
        params.allowLocalEndpointReuse = true
        params.includePeerToPeer = false
        return try NWListener(using: params, on: port)
    }

    // MARK: connections

    private func accept(_ connection: NWConnection) {
        connection.start(queue: queue)
        read(connection, buffer: Data())
    }

    private func read(_ connection: NWConnection, buffer: Data) {
        if let request = parse(buffer, connection: connection) {
            switch request {
            case .complete(let req, let rest):
                Task {
                    let response = await self.handler(req)
                    let keepAlive = (req.header("connection")?.lowercased() != "close")
                    self.write(response, to: connection, keepAlive: keepAlive) {
                        if keepAlive { self.read(connection, buffer: rest) } else { connection.cancel() }
                    }
                }
                return
            case .error(let status):
                write(Response(status: status), to: connection, keepAlive: false) { connection.cancel() }
                return
            case .needMore:
                break
            }
        }
        connection.receive(minimumIncompleteLength: 1, maximumLength: 1 << 20) { [weak self] data, _, isComplete, error in
            guard let self else { return }
            if let data, !data.isEmpty {
                var next = buffer
                next.append(data)
                self.read(connection, buffer: next)
            } else if isComplete || error != nil {
                connection.cancel()
            } else {
                self.read(connection, buffer: buffer)
            }
        }
    }

    private enum ParseResult {
        case complete(Request, rest: Data)
        case needMore
        case error(Int)
    }

    private func parse(_ buffer: Data, connection: NWConnection) -> ParseResult? {
        guard !buffer.isEmpty else { return nil }
        guard let headerEnd = buffer.range(of: Data("\r\n\r\n".utf8)) else {
            return buffer.count > Self.maxHeader ? .error(431) : .needMore
        }
        let headData = buffer.subdata(in: buffer.startIndex..<headerEnd.lowerBound)
        guard let head = String(data: headData, encoding: .utf8) else { return .error(400) }
        var lines = head.components(separatedBy: "\r\n")
        let requestLine = lines.removeFirst().split(separator: " ", omittingEmptySubsequences: true)
        guard requestLine.count >= 2 else { return .error(400) }

        var headers: [String: String] = [:]
        for line in lines {
            guard let colon = line.firstIndex(of: ":") else { continue }
            let name = line[..<colon].trimmingCharacters(in: .whitespaces).lowercased()
            let value = line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
            headers[name] = value
        }
        let length = Int(headers["content-length"] ?? "0") ?? -1
        guard length >= 0 else { return .error(400) }
        guard length <= Self.maxBody else { return .error(413) }

        let bodyStart = headerEnd.upperBound
        let available = buffer.endIndex - bodyStart
        guard available >= length else { return .needMore }
        let body = buffer.subdata(in: bodyStart..<(bodyStart + length))
        let rest = buffer.subdata(in: (bodyStart + length)..<buffer.endIndex)

        let target = String(requestLine[1])
        let comps = URLComponents(string: "http://x" + target)
        var query: [String: String] = [:]
        for item in comps?.queryItems ?? [] { query[item.name] = item.value ?? "" }

        var remote: String?
        if case .hostPort(let host, _) = connection.endpoint {
            switch host {
            case .ipv4(let a): remote = "\(a)"
            case .ipv6(let a): remote = "\(a)"
            case .name(let n, _): remote = n
            @unknown default: remote = nil
            }
        }

        let req = Request(method: String(requestLine[0]).uppercased(), target: target,
                          path: comps?.percentEncodedPath ?? target, query: query,
                          headers: headers, body: body, remoteHost: remote)
        return .complete(req, rest: rest)
    }

    private func write(_ response: Response, to connection: NWConnection, keepAlive: Bool, then: @escaping () -> Void) {
        var head = "HTTP/1.1 \(response.status) \(Self.reason(response.status))\r\n"
        var headers = response.headers
        headers["Content-Length"] = String(response.body.count)
        headers["Connection"] = keepAlive ? "keep-alive" : "close"
        headers["Server"] = "PrismSync/1"
        for (k, v) in headers { head += "\(k): \(v)\r\n" }
        head += "\r\n"
        var out = Data(head.utf8)
        out.append(response.body)
        connection.send(content: out, completion: .contentProcessed { _ in then() })
    }

    private static func reason(_ status: Int) -> String {
        switch status {
        case 200: return "OK"
        case 204: return "No Content"
        case 400: return "Bad Request"
        case 401: return "Unauthorized"
        case 403: return "Forbidden"
        case 404: return "Not Found"
        case 409: return "Conflict"
        case 410: return "Gone"
        case 413: return "Payload Too Large"
        case 422: return "Unprocessable Entity"
        case 426: return "Upgrade Required"
        case 431: return "Request Header Fields Too Large"
        default: return status < 400 ? "OK" : "Error"
        }
    }
}
