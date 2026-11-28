import Foundation
import CryptoKit
import Security

/// base64url without padding (RFC 4648 §5), as used everywhere in the protocol.
enum B64URL {
    static func encode(_ data: Data) -> String {
        data.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    static func decode(_ string: String) -> Data? {
        var s = string.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        while s.count % 4 != 0 { s += "=" }
        return Data(base64Encoded: s)
    }
}

extension Data {
    var hexString: String { map { String(format: "%02x", $0) }.joined() }

    static func random(count: Int) -> Data {
        var data = Data(count: count)
        let status = data.withUnsafeMutableBytes { SecRandomCopyBytes(kSecRandomDefault, count, $0.baseAddress!) }
        precondition(status == errSecSuccess, "SecRandomCopyBytes failed")
        return data
    }
}

extension SymmetricKey {
    var data: Data { withUnsafeBytes { Data($0) } }
}

/// Keys derived from a pairing (PROTOCOL.md §3).
struct PairKeys {
    let auth: SymmetricKey
    let enc: SymmetricKey

    init(pairKey: Data) {
        let ikm = SymmetricKey(data: pairKey)
        auth = HKDF<SHA256>.deriveKey(inputKeyMaterial: ikm, salt: Data(), info: Data("prism-auth".utf8), outputByteCount: 32)
        enc = HKDF<SHA256>.deriveKey(inputKeyMaterial: ikm, salt: Data(), info: Data("prism-enc".utf8), outputByteCount: 32)
    }

    static func derivePairKey(secret: Data, idA: String, idB: String) -> Data {
        let ids = [idA.lowercased(), idB.lowercased()].sorted().joined(separator: "|")
        return HKDF<SHA256>.deriveKey(
            inputKeyMaterial: SymmetricKey(data: secret),
            salt: Data(ids.utf8),
            info: Data("prism-pair-v1".utf8),
            outputByteCount: 32
        ).data
    }

    // MARK: sealing

    func seal(_ plaintext: Data, path: String) throws -> Data {
        let box = try AES.GCM.seal(plaintext, using: enc, nonce: AES.GCM.Nonce(), authenticating: Data(path.utf8))
        guard let combined = box.combined else { throw PrismError.crypto }
        return combined
    }

    func open(_ sealed: Data, path: String) throws -> Data {
        guard sealed.count >= 28 else { throw PrismError.crypto }
        let box = try AES.GCM.SealedBox(combined: sealed)
        return try AES.GCM.open(box, using: enc, authenticating: Data(path.utf8))
    }

    // MARK: signatures

    func sign(_ canonical: String) -> String {
        B64URL.encode(Data(HMAC<SHA256>.authenticationCode(for: Data(canonical.utf8), using: auth)))
    }

    func verify(_ canonical: String, signature: String) -> Bool {
        guard let sig = B64URL.decode(signature) else { return false }
        return HMAC<SHA256>.isValidAuthenticationCode(sig, authenticating: Data(canonical.utf8), using: auth)
    }

    static func requestCanonical(method: String, pathWithQuery: String, time: String, nonce: String, body: Data) -> String {
        "\(method)\n\(pathWithQuery)\n\(time)\n\(nonce)\n\(Hashing.sha256Hex(body))"
    }

    static func responseCanonical(requestNonce: String, status: Int, body: Data) -> String {
        "resp\n\(requestNonce)\n\(status)\n\(Hashing.sha256Hex(body))"
    }
}

enum PairingProof {
    static func initiator(secret: Data, initiatorId: String, time: Int) -> String {
        mac(secret, "pair\n\(initiatorId)\n\(time)")
    }

    static func responder(secret: Data, responderId: String, initiatorId: String) -> String {
        mac(secret, "paired\n\(responderId)\n\(initiatorId)")
    }

    static func mac(_ secret: Data, _ message: String) -> String {
        B64URL.encode(Data(HMAC<SHA256>.authenticationCode(for: Data(message.utf8), using: SymmetricKey(data: secret))))
    }

    /// Constant-time comparison of two base64url strings.
    static func equal(_ a: String, _ b: String) -> Bool {
        let x = Array(a.utf8), y = Array(b.utf8)
        guard x.count == y.count else { return false }
        var diff: UInt8 = 0
        for i in 0..<x.count { diff |= x[i] ^ y[i] }
        return diff == 0
    }
}

enum Hashing {
    static func sha256Hex(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    /// Streams a file through SHA-256 in 1 MiB reads.
    static func sha256Hex(fileAt url: URL) throws -> (hash: String, size: Int64) {
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        var hasher = SHA256()
        var size: Int64 = 0
        while true {
            let chunk = try autoreleasepool { try handle.read(upToCount: 1 << 20) } ?? Data()
            if chunk.isEmpty { break }
            size += Int64(chunk.count)
            hasher.update(data: chunk)
        }
        return (hasher.finalize().map { String(format: "%02x", $0) }.joined(), size)
    }
}

enum PrismError: LocalizedError {
    case crypto
    case badResponse(Int, String?)
    case unauthorized
    case peerUnreachable
    case hashMismatch
    case invalidPairingCode
    case pairingExpired
    case cancelled

    var errorDescription: String? {
        switch self {
        case .crypto: return "加密数据校验失败"
        case .badResponse(let code, let msg): return "对方返回错误 \(code)\(msg.map { "：\($0)" } ?? "")"
        case .unauthorized: return "对方不认识这台设备，请重新配对"
        case .peerUnreachable: return "找不到对方设备，请确认两台设备在同一 Wi-Fi 下且对方 App 已打开"
        case .hashMismatch: return "文件校验失败（SHA-256 不一致）"
        case .invalidPairingCode: return "这不是 Prism Sync 的配对码"
        case .pairingExpired: return "配对码已过期，请让对方刷新后再扫"
        case .cancelled: return "已取消"
        }
    }
}
