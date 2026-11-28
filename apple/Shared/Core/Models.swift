import Foundation
import Security
#if os(iOS)
import UIKit
#endif

enum Platform: String, Codable {
    case ios, android, macos

    static var current: Platform {
        #if os(iOS)
        return .ios
        #else
        return .macos
        #endif
    }

    var symbol: String {
        switch self {
        case .ios: return "iphone"
        case .android: return "smartphone"
        case .macos: return "laptopcomputer"
        }
    }

    var label: String {
        switch self {
        case .ios: return "iPhone"
        case .android: return "Android"
        case .macos: return "Mac"
        }
    }
}

enum PrismConstants {
    static let serviceType = "_prismsync._tcp"
    static let defaultPort: UInt16 = 53530
    static let protocolVersion = 1
    static let chunkSize = 4 << 20
    static let manifestBatch = 500
    static let clockSkew: TimeInterval = 300
}

/// This install's identity (PROTOCOL.md §1).
final class DeviceIdentity {
    static let shared = DeviceIdentity()

    let id: String
    var name: String {
        didSet { UserDefaults.standard.set(name, forKey: "prism.deviceName") }
    }

    private init() {
        let defaults = UserDefaults.standard
        if let existing = defaults.string(forKey: "prism.deviceId") {
            id = existing
        } else {
            id = UUID().uuidString.lowercased()
            defaults.set(id, forKey: "prism.deviceId")
        }
        if let saved = defaults.string(forKey: "prism.deviceName"), !saved.isEmpty {
            name = saved
        } else {
            #if os(iOS)
            name = UIDevice.current.name
            #else
            name = Host.current().localizedName ?? "Mac"
            #endif
        }
    }
}

/// A paired device. `pairKey` never leaves the Keychain except in memory.
struct Peer: Codable, Identifiable, Hashable {
    let id: String
    var name: String
    var platform: Platform
    var pairKey: Data
    var lastHost: String?
    var lastPort: Int?
    var pairedAt: Date

    var keys: PairKeys { PairKeys(pairKey: pairKey) }
}

/// Persists peers as one Keychain item (JSON).
@MainActor
final class PeerStore: ObservableObject {
    @Published private(set) var peers: [Peer] = []

    private let account = "prism.peers.v1"
    private let service = "app.prismsync"

    init() { load() }

    func peer(id: String) -> Peer? { peers.first { $0.id == id } }

    func upsert(_ peer: Peer) {
        if let i = peers.firstIndex(where: { $0.id == peer.id }) { peers[i] = peer } else { peers.append(peer) }
        save()
    }

    func updateAddress(id: String, host: String, port: Int) {
        guard let i = peers.firstIndex(where: { $0.id == id }) else { return }
        if peers[i].lastHost == host && peers[i].lastPort == port { return }
        peers[i].lastHost = host
        peers[i].lastPort = port
        save()
    }

    func remove(id: String) {
        peers.removeAll { $0.id == id }
        save()
    }

    private func load() {
        var query = baseQuery
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        var out: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &out) == errSecSuccess, let data = out as? Data else { return }
        peers = (try? JSONDecoder().decode([Peer].self, from: data)) ?? []
    }

    private func save() {
        guard let data = try? JSONEncoder().encode(peers) else { return }
        let status = SecItemUpdate(baseQuery as CFDictionary, [kSecValueData as String: data] as CFDictionary)
        if status == errSecItemNotFound {
            var add = baseQuery
            add[kSecValueData as String] = data
            add[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
            SecItemAdd(add as CFDictionary, nil)
        }
    }

    private var baseQuery: [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: service,
         kSecAttrAccount as String: account]
    }
}

// MARK: - Wire models (PROTOCOL.md §5)

struct HelloResponse: Codable {
    let id: String
    let name: String
    let platform: Platform
    let v: Int
}

struct PairRequest: Codable {
    let id: String
    let name: String
    let platform: Platform
    let port: Int
    let time: Int
}

struct PairResponse: Codable {
    let id: String
    let name: String
    let platform: Platform
}

struct FileMeta: Codable, Hashable {
    var sha256: String
    var size: Int64
    var name: String
    var kind: String           // image | video | file
    var created: Int64?
    var modified: Int64?
    var album: String?
    var rel: String?
}

struct ManifestRequest: Codable {
    let session: String
    let files: [FileMeta]
}

struct ManifestItem: Codable {
    let sha256: String
    let state: String          // have | need
    let offset: Int64?
}

struct ManifestResponse: Codable {
    let items: [ManifestItem]
}

struct ChunkResponse: Codable {
    let received: Int64
}

struct CommitRequest: Codable {
    let name: String
    let size: Int64
    let kind: String
    let created: Int64?
    let modified: Int64?
    let album: String?
    let rel: String?
}

struct CommitResponse: Codable {
    let state: String
}

struct SessionEndRequest: Codable {
    let session: String
    let sent: Int
    let skipped: Int
    let failed: Int
}

struct ErrorBody: Codable {
    let error: String
    let offset: Int64?
}

/// The QR payload (PROTOCOL.md §3).
struct PairingCode {
    let id: String
    let name: String
    let platform: Platform
    let hosts: [String]
    let port: Int
    let secret: Data
    let expires: Int

    var url: String {
        var c = URLComponents()
        c.scheme = "prismsync"
        c.host = "pair"
        c.queryItems = [
            .init(name: "v", value: "1"),
            .init(name: "id", value: id),
            .init(name: "n", value: name),
            .init(name: "p", value: platform.rawValue),
            .init(name: "h", value: hosts.joined(separator: ",")),
            .init(name: "port", value: String(port)),
            .init(name: "s", value: B64URL.encode(secret)),
            .init(name: "e", value: String(expires)),
        ]
        return c.string ?? ""
    }

    init(id: String, name: String, platform: Platform, hosts: [String], port: Int, secret: Data, expires: Int) {
        self.id = id; self.name = name; self.platform = platform; self.hosts = hosts
        self.port = port; self.secret = secret; self.expires = expires
    }

    init(url string: String) throws {
        guard let c = URLComponents(string: string), c.scheme == "prismsync", c.host == "pair" else {
            throw PrismError.invalidPairingCode
        }
        var q: [String: String] = [:]
        for item in c.queryItems ?? [] { q[item.name] = item.value }
        guard q["v"] == "1", let id = q["id"], let p = q["p"].flatMap(Platform.init(rawValue:)),
              let portS = q["port"], let port = Int(portS), let s = q["s"].flatMap(B64URL.decode), s.count == 32,
              let e = q["e"].flatMap(Int.init) else { throw PrismError.invalidPairingCode }
        self.init(id: id, name: q["n"] ?? p.label, platform: p,
                  hosts: (q["h"] ?? "").split(separator: ",").map(String.init), port: port, secret: s, expires: e)
    }
}

extension Date {
    var millis: Int64 { Int64((timeIntervalSince1970 * 1000).rounded()) }
}

extension Int64 {
    var byteString: String { ByteCountFormatter.string(fromByteCount: self, countStyle: .file) }
}
