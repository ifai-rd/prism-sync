import Foundation
import Network

struct NearbyDevice: Identifiable, Hashable {
    let id: String
    let name: String
    let platform: Platform
    let endpoint: NWEndpoint

    static func == (a: NearbyDevice, b: NearbyDevice) -> Bool { a.id == b.id && a.name == b.name }
    func hash(into h: inout Hasher) { h.combine(id) }
}

/// Browses `_prismsync._tcp` and resolves services to IPv4 host:port (PROTOCOL.md §2).
@MainActor
final class Discovery: ObservableObject {
    @Published private(set) var nearby: [NearbyDevice] = []

    private var browser: NWBrowser?
    private let queue = DispatchQueue(label: "app.prismsync.discovery")

    func start() {
        guard browser == nil else { return }
        let params = NWParameters.tcp
        params.includePeerToPeer = false
        let browser = NWBrowser(for: .bonjourWithTXTRecord(type: PrismConstants.serviceType, domain: nil), using: params)
        browser.browseResultsChangedHandler = { [weak self] results, _ in
            let me = DeviceIdentity.shared.id
            let devices: [NearbyDevice] = results.compactMap { result in
                guard case let .bonjour(txt) = result.metadata,
                      let id = txt["id"]?.lowercased(), id != me,
                      case let .service(name, _, _, _) = result.endpoint else { return nil }
                return NearbyDevice(id: id, name: name, platform: Platform(rawValue: txt["p"] ?? "") ?? .android, endpoint: result.endpoint)
            }
            Task { @MainActor in
                var seen = Set<String>()
                self?.nearby = devices.filter { seen.insert($0.id).inserted }.sorted { $0.name < $1.name }
            }
        }
        browser.stateUpdateHandler = { [weak self] state in
            if case .failed = state {
                Task { @MainActor in
                    self?.browser?.cancel()
                    self?.browser = nil
                    try? await Task.sleep(for: .seconds(2))
                    self?.start()
                }
            }
        }
        browser.start(queue: queue)
        self.browser = browser
    }

    func stop() {
        browser?.cancel()
        browser = nil
    }

    func isOnline(_ peerId: String) -> Bool { nearby.contains { $0.id == peerId } }

    /// Resolves a peer to a reachable host:port: Bonjour first, then the address saved at pairing time.
    /// Each candidate is probed with /v1/hello, because Bonjour can hand back an address this device
    /// cannot route to (VPN, several interfaces, a virtual network) and then the saved one must win.
    func resolve(_ peer: Peer) async -> (host: String, port: Int)? {
        if let device = nearby.first(where: { $0.id == peer.id }),
           let address = await Self.resolve(endpoint: device.endpoint, queue: queue),
           await Self.answers(peer, host: address.host, port: address.port) {
            return address
        }
        if let host = peer.lastHost, let port = peer.lastPort,
           await Self.answers(peer, host: host, port: port) {
            return (host, port)
        }
        return nil
    }

    private static func answers(_ peer: Peer, host: String, port: Int) async -> Bool {
        guard let hello = try? await PeerClient.hello(host: host, port: port) else { return false }
        return hello.id.lowercased() == peer.id.lowercased()
    }

    private static func resolve(endpoint: NWEndpoint, queue: DispatchQueue) async -> (host: String, port: Int)? {
        await withCheckedContinuation { continuation in
            let params = NWParameters.tcp
            if let ip = params.defaultProtocolStack.internetProtocol as? NWProtocolIP.Options {
                ip.version = .v4
            }
            let connection = NWConnection(to: endpoint, using: params)
            var finished = false
            let finish: ((String, Int)?) -> Void = { value in
                guard !finished else { return }
                finished = true
                connection.cancel()
                continuation.resume(returning: value)
            }
            connection.stateUpdateHandler = { state in
                switch state {
                case .ready:
                    if case let .hostPort(host, port)? = connection.currentPath?.remoteEndpoint {
                        var h = "\(host)"
                        if let pct = h.firstIndex(of: "%") { h = String(h[..<pct]) }
                        finish((h, Int(port.rawValue)))
                    } else {
                        finish(nil)
                    }
                case .failed, .cancelled:
                    finish(nil)
                default:
                    break
                }
            }
            connection.start(queue: queue)
            queue.asyncAfter(deadline: .now() + 5) { finish(nil) }
        }
    }
}

/// Local IPv4 addresses, Wi-Fi/Ethernet first, for the pairing QR code.
enum LocalAddresses {
    static func ipv4() -> [String] {
        var result: [(String, String)] = []
        var ifaddr: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifaddr) == 0, let first = ifaddr else { return [] }
        defer { freeifaddrs(ifaddr) }
        for ptr in sequence(first: first, next: { $0.pointee.ifa_next }) {
            let flags = Int32(ptr.pointee.ifa_flags)
            guard let addr = ptr.pointee.ifa_addr, addr.pointee.sa_family == UInt8(AF_INET),
                  (flags & (IFF_UP | IFF_RUNNING | IFF_LOOPBACK)) == (IFF_UP | IFF_RUNNING) else { continue }
            let name = String(cString: ptr.pointee.ifa_name)
            guard name.hasPrefix("en") || name.hasPrefix("bridge") else { continue }
            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            if getnameinfo(addr, socklen_t(addr.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 {
                result.append((name, String(cString: host)))
            }
        }
        return result.sorted { $0.0 < $1.0 }.map { $0.1 }
    }
}
