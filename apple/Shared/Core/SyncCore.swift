import Foundation

// Platform-independent folder sync rules (PROTOCOL.md §9). Mirrors
// android/.../sync/SyncCore.kt; keep the two in step.

typealias VersionVector = [String: Int64]

enum VersionOrdering { case equal, before, after, concurrent }

enum Versions {
    /// Compares a against b: `.after` means a dominates b.
    static func compare(_ a: VersionVector, _ b: VersionVector) -> VersionOrdering {
        var aBigger = false, bBigger = false
        for k in Set(a.keys).union(b.keys) {
            let x = a[k] ?? 0, y = b[k] ?? 0
            if x > y { aBigger = true }
            if y > x { bBigger = true }
        }
        switch (aBigger, bBigger) {
        case (true, true): return .concurrent
        case (true, false): return .after
        case (false, true): return .before
        default: return .equal
        }
    }

    static func merge(_ a: VersionVector, _ b: VersionVector) -> VersionVector {
        a.merging(b) { max($0, $1) }
    }

    static func bump(_ v: VersionVector, _ device: String) -> VersionVector {
        var out = v
        out[device, default: 0] += 1
        return out
    }

    /// Device with the highest counter, ties broken by the larger id.
    static func lastWriter(_ v: VersionVector) -> String {
        v.max { l, r in l.value != r.value ? l.value < r.value : l.key < r.key }?.key ?? ""
    }
}

struct FileEntry: Codable, Hashable, Sendable {
    var path: String
    var sha256: String
    var size: Int64
    var modified: Int64
    var deleted: Bool = false
    var version: VersionVector = [:]
    var seq: Int64 = 0
}

enum FolderMode: String, Codable, Sendable { case sendreceive, sendonly, receiveonly }

enum SyncAction: Equatable {
    case none
    case record(FileEntry)
    case fetch(FileEntry)
    case delete(FileEntry)
    case conflict(winner: FileEntry, loser: FileEntry, remoteWins: Bool, conflictPath: String)
}

enum SyncRules {
    static func decide(local: FileEntry?, remote: FileEntry, selfId: String, mode: FolderMode) -> SyncAction {
        if mode == .sendonly { return .none }
        guard let local else { return remote.deleted ? .record(remote) : .fetch(remote) }
        switch Versions.compare(remote.version, local.version) {
        case .equal, .before: return .none
        case .after:
            if remote.deleted && local.deleted { return .record(remote) }
            if remote.deleted { return .delete(remote) }
            if !local.deleted && remote.sha256 == local.sha256 { return .record(remote) }
            return .fetch(remote)
        case .concurrent:
            return concurrent(local, remote, selfId)
        }
    }

    private static func concurrent(_ local: FileEntry, _ remote: FileEntry, _ selfId: String) -> SyncAction {
        let merged = Versions.merge(local.version, remote.version)
        if local.deleted == remote.deleted && (local.deleted || local.sha256 == remote.sha256) {
            var r = remote
            r.version = merged
            r.modified = max(local.modified, remote.modified)
            return .record(r)
        }
        let bumped = Versions.bump(merged, selfId)
        if local.deleted { var r = remote; r.version = bumped; return .fetch(r) }
        if remote.deleted { var l = local; l.version = bumped; return .record(l) }

        let remoteWins = remote.modified != local.modified
            ? remote.modified > local.modified
            : Versions.lastWriter(remote.version) > Versions.lastWriter(local.version)
        var winner = remoteWins ? remote : local
        winner.version = bumped
        let loser = remoteWins ? local : remote
        return .conflict(winner: winner, loser: loser, remoteWins: remoteWins,
                         conflictPath: conflictName(loser.path, modified: loser.modified,
                                                    device: Versions.lastWriter(loser.version)))
    }

    private static let stamp: DateFormatter = {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.timeZone = TimeZone(identifier: "UTC")
        f.dateFormat = "yyyyMMdd-HHmmss"
        return f
    }()

    static func conflictName(_ path: String, modified: Int64, device: String) -> String {
        let slash = path.lastIndex(of: "/")
        let dir = slash.map { String(path[...$0]) } ?? ""
        let name = slash.map { String(path[path.index(after: $0)...]) } ?? path
        var base = name, ext = ""
        if let dot = name.lastIndex(of: "."), dot > name.startIndex {
            base = String(name[..<dot]); ext = String(name[dot...])
        }
        let date = Date(timeIntervalSince1970: Double(modified) / 1000)
        return "\(dir)\(base).sync-conflict-\(stamp.string(from: date))-\(device.prefix(6))\(ext)"
    }
}

enum PathRules {
    static let defaultIgnores = [".prism*", ".DS_Store", "Thumbs.db", "desktop.ini", "*.tmp", "~$*", ".~*"]

    static func clean(_ raw: String, ignores: [String] = defaultIgnores) -> String? {
        let p = raw.replacingOccurrences(of: "\\", with: "/").precomposedStringWithCanonicalMapping
        if p.isEmpty || p.hasPrefix("/") || p.contains("\u{0}") { return nil }
        let parts = p.split(separator: "/", omittingEmptySubsequences: false).map(String.init)
        if parts.contains(where: { $0.isEmpty || $0 == "." || $0 == ".." }) { return nil }
        if parts.contains(where: { part in ignores.contains { glob($0, part) } }) { return nil }
        return p
    }

    static func glob(_ pattern: String, _ name: String) -> Bool {
        let rx = "^" + pattern.split(separator: "*", omittingEmptySubsequences: false)
            .map { NSRegularExpression.escapedPattern(for: String($0)) }
            .joined(separator: ".*") + "$"
        return name.range(of: rx, options: .regularExpression) != nil
    }
}

struct LocalFile: Codable, Hashable, Sendable { var path: String; var size: Int64; var modified: Int64 }

/// This device's index of one folder (§9.2).
final class FolderIndex {
    let selfId: String
    private var map: [String: FileEntry] = [:]
    /// Disk state of each live file when last hashed or written; see the Kotlin version for why
    /// this is kept apart from the entry's logical `modified`.
    private var stamps: [String: LocalFile] = [:]
    private(set) var seq: Int64

    init(selfId: String, entries: [FileEntry] = [], stamps: [LocalFile] = []) {
        self.selfId = selfId
        for e in entries { map[e.path] = e }
        for s in stamps { self.stamps[s.path] = s }
        seq = entries.map(\.seq).max() ?? 0
    }

    subscript(path: String) -> FileEntry? { map[path] }
    var all: [FileEntry] { Array(map.values) }
    var allStamps: [LocalFile] { Array(stamps.values) }

    func live(sha256: String) -> FileEntry? { map.values.first { !$0.deleted && $0.sha256 == sha256 } }
    func stamp(_ path: String) -> LocalFile? { stamps[path] }

    @discardableResult
    func applyRemote(_ entry: FileEntry, disk: LocalFile?) -> FileEntry {
        stamps[entry.path] = disk
        return put(entry)
    }

    func since(_ seq: Int64, limit: Int = 2000) -> [FileEntry] {
        Array(map.values.filter { $0.seq > seq }.sorted { $0.seq < $1.seq }.prefix(limit))
    }

    @discardableResult
    func put(_ entry: FileEntry) -> FileEntry {
        seq += 1
        var e = entry
        e.seq = seq
        map[e.path] = e
        return e
    }

    func needsHash(_ files: [LocalFile]) -> [LocalFile] {
        files.filter { f in
            guard let e = map[f.path] else { return true }
            return e.deleted || stamps[f.path] != f
        }
    }

    func applyScan(_ files: [LocalFile], hashes: [String: String], mode: FolderMode = .sendreceive) -> [FileEntry] {
        var changed: [FileEntry] = []
        var seen = Set<String>()
        let bump = mode != .receiveonly
        for f in files {
            seen.insert(f.path)
            let old = map[f.path]
            guard let hash = hashes[f.path] else { continue }
            stamps[f.path] = f
            if let old, !old.deleted, old.sha256 == hash { continue }   // touched only: no new version
            let v = old?.version ?? [:]
            changed.append(put(FileEntry(path: f.path, sha256: hash, size: f.size, modified: f.modified,
                                         deleted: false, version: bump ? Versions.bump(v, selfId) : v)))
        }
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        for e in map.values where !e.deleted && !seen.contains(e.path) {
            stamps[e.path] = nil
            var t = e
            t.deleted = true; t.size = 0; t.modified = now
            if bump { t.version = Versions.bump(e.version, selfId) }
            changed.append(put(t))
        }
        return changed
    }
}
