import Foundation
import SwiftUI

// Two-way folder sync (PROTOCOL.md §9). Mirrors android/.../sync/FolderSync.kt.

struct FolderOfferRequest: Codable { let folderId: String; let label: String; let mode: FolderMode }
struct FolderAcceptRequest: Codable { let mode: FolderMode }
struct IndexRequest: Codable { let since: Int64 }
struct IndexResponse: Codable { let seq: Int64; let entries: [FileEntry]; let more: Bool }
struct FetchRequest: Codable { let sha256: String; let offset: Int64; let length: Int }

struct SyncFolder: Codable, Identifiable, Hashable {
    let id: String
    var label: String
    /// Bookmark of the user-picked directory (security-scoped on macOS).
    var bookmark: Data
    var mode: FolderMode
    var peers: [String] = []
    var paused = false
    var createdAt = Date()
}

struct FolderInvite: Codable, Identifiable, Hashable {
    let folderId: String
    let label: String
    let mode: FolderMode
    let peerId: String
    let peerName: String
    var receivedAt = Date()
    var id: String { folderId + "|" + peerId }
}

struct FolderStatus: Equatable {
    enum Phase { case idle, scanning, syncing, error }
    var phase: Phase = .idle
    var files = 0
    var bytes: Int64 = 0
    var lastSync: Date?
    var pendingPeers: Set<String> = []
    var conflicts = 0
    var current: String?
    var message: String?
}

private struct FolderIndexFile: Codable {
    var entries: [FileEntry] = []
    var stamps: [LocalFile] = []
    var remoteSeq: [String: Int64] = [:]
}

extension FolderMode {
    var label: String {
        switch self {
        case .sendreceive: return "双向同步"
        case .sendonly: return "仅发送"
        case .receiveonly: return "仅接收"
        }
    }
}

/// Plain file-system access for one synced directory. Unlike Android SAF we can set mtimes,
/// so disk stamps normally equal the logical `modified`.
struct FolderFS: Sendable {
    let root: URL
    static let trash = ".prism-trash"

    func url(_ path: String) -> URL { root.appendingPathComponent(path, isDirectory: false) }

    func scan() -> [LocalFile] {
        let keys: [URLResourceKey] = [.isDirectoryKey, .isRegularFileKey, .fileSizeKey, .contentModificationDateKey]
        guard let e = FileManager.default.enumerator(at: root, includingPropertiesForKeys: keys, options: [.skipsPackageDescendants]) else { return [] }
        let base = root.standardizedFileURL.path.hasSuffix("/") ? root.standardizedFileURL.path : root.standardizedFileURL.path + "/"
        var out: [LocalFile] = []
        for case let u as URL in e {
            let full = u.standardizedFileURL.path
            guard full.hasPrefix(base) else { continue }
            let rel = String(full.dropFirst(base.count))
            let v = try? u.resourceValues(forKeys: Set(keys))
            guard let path = PathRules.clean(rel) else {
                if v?.isDirectory == true { e.skipDescendants() }
                continue
            }
            guard v?.isRegularFile == true else { continue }
            out.append(LocalFile(path: path, size: Int64(v?.fileSize ?? 0), modified: Self.ms(v?.contentModificationDate)))
        }
        return out
    }

    func stat(_ path: String) -> LocalFile? {
        guard let a = try? FileManager.default.attributesOfItem(atPath: url(path).path),
              (a[.type] as? FileAttributeType) == .typeRegular else { return nil }
        return LocalFile(path: path, size: (a[.size] as? NSNumber)?.int64Value ?? 0, modified: Self.ms(a[.modificationDate] as? Date))
    }

    func hash(_ path: String) -> String? { try? Hashing.sha256Hex(fileAt: url(path)).hash }

    func read(_ path: String, offset: Int64, length: Int) -> Data? {
        guard let h = try? FileHandle(forReadingFrom: url(path)) else { return nil }
        defer { try? h.close() }
        try? h.seek(toOffset: UInt64(offset))
        return (try? h.read(upToCount: length)) ?? Data()
    }

    /// Moves the verified temp file into place (old file to trash first) and sets its mtime.
    func write(_ path: String, from tmp: URL, modified: Int64) throws -> LocalFile {
        let dest = url(path)
        if FileManager.default.fileExists(atPath: dest.path) { try trash(path) }
        try FileManager.default.createDirectory(at: dest.deletingLastPathComponent(), withIntermediateDirectories: true)
        try FileManager.default.moveItem(at: tmp, to: dest)
        try? FileManager.default.setAttributes([.modificationDate: Date(timeIntervalSince1970: Double(modified) / 1000)], ofItemAtPath: dest.path)
        return stat(path) ?? LocalFile(path: path, size: 0, modified: modified)
    }

    func trash(_ path: String) throws {
        let src = url(path)
        guard FileManager.default.fileExists(atPath: src.path) else { return }
        let f = DateFormatter(); f.locale = Locale(identifier: "en_US_POSIX"); f.dateFormat = "yyyy-MM-dd"
        let dir = root.appendingPathComponent(Self.trash).appendingPathComponent(f.string(from: Date()))
            .appendingPathComponent((path as NSString).deletingLastPathComponent)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try FileManager.default.moveItem(at: src, to: uniqueURL(in: dir, name: src.lastPathComponent))
    }

    func rename(_ path: String, to newPath: String) throws {
        try FileManager.default.moveItem(at: url(path), to: url(newPath))
    }

    func purgeTrash(days: Int = 30) {
        let dir = root.appendingPathComponent(Self.trash)
        let f = DateFormatter(); f.locale = Locale(identifier: "en_US_POSIX"); f.dateFormat = "yyyy-MM-dd"
        let cutoff = f.string(from: Date().addingTimeInterval(-Double(days) * 86_400))
        for name in (try? FileManager.default.contentsOfDirectory(atPath: dir.path)) ?? [] where name < cutoff {
            try? FileManager.default.removeItem(at: dir.appendingPathComponent(name))
        }
    }

    static func ms(_ d: Date?) -> Int64 { Int64(((d ?? Date()).timeIntervalSince1970 * 1000).rounded()) }
}

@MainActor
final class FolderSync: ObservableObject {
    @Published private(set) var folders: [SyncFolder] = []
    @Published private(set) var invites: [FolderInvite] = []
    @Published private(set) var status: [String: FolderStatus] = [:]

    private let identity = DeviceIdentity.shared
    private let peers: PeerStore
    private let discovery: Discovery
    private let log: (HistoryEvent.Kind, String, String) -> Void
    private let dir: URL
    private var indexes: [String: FolderIndex] = [:]
    private var remoteSeq: [String: [String: Int64]] = [:]
    private var roots: [String: URL] = [:]
    private var running: Set<String> = []
    private var timer: Task<Void, Never>?

    init(peers: PeerStore, discovery: Discovery, log: @escaping (HistoryEvent.Kind, String, String) -> Void) {
        self.peers = peers
        self.discovery = discovery
        self.log = log
        dir = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("PrismSync/folders", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        folders = Self.read([SyncFolder].self, dir.appendingPathComponent("folders.json")) ?? []
        invites = Self.read([FolderInvite].self, dir.appendingPathComponent("invites.json")) ?? []
    }

    // MARK: lifecycle

    func start() {
        guard timer == nil else { return }
        timer = Task { [weak self] in
            while !Task.isCancelled {
                await self?.syncAll()
                try? await Task.sleep(for: .seconds(60))
            }
        }
    }

    func stop() { timer?.cancel(); timer = nil }

    func syncAll() async {
        for f in folders where !f.paused { await syncFolder(f.id) }
    }

    func syncNow(_ id: String) { Task { await syncFolder(id) } }

    // MARK: user actions

    #if os(macOS)
    private static let bookmarkOptions: URL.BookmarkCreationOptions = [.withSecurityScope]
    private static let resolveOptions: URL.BookmarkResolutionOptions = [.withSecurityScope]
    #else
    private static let bookmarkOptions: URL.BookmarkCreationOptions = []
    private static let resolveOptions: URL.BookmarkResolutionOptions = []
    #endif

    /// `url` comes from a folder picker; access is security-scoped until we bookmark it.
    @discardableResult
    func create(url: URL, mode: FolderMode = .sendreceive) throws -> SyncFolder {
        let f = SyncFolder(id: UUID().uuidString.lowercased(), label: url.lastPathComponent, bookmark: try bookmark(url), mode: mode)
        folders.append(f)
        saveFolders()
        syncNow(f.id)
        return f
    }

    func share(_ folder: SyncFolder, with peer: Peer, mode: FolderMode = .sendreceive) async throws {
        guard let client = await client(peer) else { throw PrismError.peerUnreachable }
        let (status, value, err) = try await client.call("POST", "/v1/folders/offer",
            json: FolderOfferRequest(folderId: folder.id, label: folder.label, mode: mode), as: CommitResponse.self)
        guard value != nil else { throw PrismError.badResponse(status, err?.error) }
        update(folder.id) { if !$0.peers.contains(peer.id) { $0.peers.append(peer.id) } }
        log(.folder, "已邀请 \(peer.name) 同步「\(folder.label)」", "对方接受后开始同步")
    }

    func accept(_ invite: FolderInvite, url: URL) async throws {
        if folders.contains(where: { $0.id == invite.folderId }) {
            update(invite.folderId) { if !$0.peers.contains(invite.peerId) { $0.peers.append(invite.peerId) } }
        } else {
            folders.append(SyncFolder(id: invite.folderId, label: invite.label, bookmark: try bookmark(url),
                                      mode: invite.mode, peers: [invite.peerId]))
            saveFolders()
        }
        dismiss(invite)
        if let peer = peers.peer(id: invite.peerId), let client = await client(peer) {
            _ = try? await client.call("POST", "/v1/folders/\(invite.folderId)/accept",
                                       json: FolderAcceptRequest(mode: invite.mode), as: CommitResponse.self)
        }
        log(.folder, "开始同步「\(invite.label)」", "与 \(invite.peerName)")
        syncNow(invite.folderId)
    }

    func dismiss(_ invite: FolderInvite) {
        invites.removeAll { $0.id == invite.id }
        saveInvites()
    }

    func setPaused(_ id: String, _ paused: Bool) { update(id) { $0.paused = paused } }
    func setMode(_ id: String, _ mode: FolderMode) { update(id) { $0.mode = mode } }

    func remove(_ folder: SyncFolder) async {
        folders.removeAll { $0.id == folder.id }
        saveFolders()
        indexes[folder.id] = nil
        remoteSeq[folder.id] = nil
        roots.removeValue(forKey: folder.id)?.stopAccessingSecurityScopedResource()
        status[folder.id] = nil
        try? FileManager.default.removeItem(at: dir.appendingPathComponent("\(folder.id).json"))
        for id in folder.peers {
            if let p = peers.peer(id: id), let c = await client(p) {
                _ = try? await c.exchange("POST", "/v1/folders/\(folder.id)/leave", plaintext: Data("{}".utf8))
            }
        }
    }

    // MARK: server side

    func handle(method: String, parts: [String], body: Data, peer: Peer) async -> (Int, Data)? {
        guard method == "POST" else { return nil }
        if parts == ["v1", "folders", "offer"] {
            guard let o = try? JSONDecoder().decode(FolderOfferRequest.self, from: body) else { return err(400, "bad_request") }
            if folders.contains(where: { $0.id == o.folderId }) {
                update(o.folderId) { if !$0.peers.contains(peer.id) { $0.peers.append(peer.id) } }
                syncNow(o.folderId)
            } else {
                invites.removeAll { $0.folderId == o.folderId && $0.peerId == peer.id }
                invites.append(FolderInvite(folderId: o.folderId, label: o.label, mode: o.mode, peerId: peer.id, peerName: peer.name))
                saveInvites()
                log(.folder, "\(peer.name) 邀请你同步「\(o.label)」", "在「文件夹」里选择保存位置即可开始")
            }
            return ok(CommitResponse(state: "ok"))
        }
        guard parts.count == 4 else { return nil }
        let folderId = parts[2]
        guard let folder = folders.first(where: { $0.id == folderId }), folder.peers.contains(peer.id) else {
            return err(404, "unknown_folder")
        }
        switch parts[3] {
        case "accept", "poke":
            syncNow(folderId)
            return ok(CommitResponse(state: "ok"))
        case "leave":
            update(folderId) { $0.peers.removeAll { $0 == peer.id } }
            return ok(CommitResponse(state: "ok"))
        case "index":
            guard let req = try? JSONDecoder().decode(IndexRequest.self, from: body),
                  let idx = index(folder) else { return err(400, "bad_request") }
            let page = idx.since(req.since, limit: Self.indexPage)
            let more = page.count == Self.indexPage
            return ok(IndexResponse(seq: more ? page.last!.seq : idx.seq, entries: page, more: more))
        case "fetch":
            guard let req = try? JSONDecoder().decode(FetchRequest.self, from: body),
                  let idx = index(folder), let fs = fs(folder) else { return err(400, "bad_request") }
            guard let entry = idx.live(sha256: req.sha256.lowercased()) else { return err(404, "not_found") }
            let stamp = idx.stamp(entry.path)
            let length = max(0, min(req.length, PrismConstants.chunkSize))
            let data = await Task.detached { () -> Data? in
                guard stamp != nil, fs.stat(entry.path) == stamp else { return nil }
                return fs.read(entry.path, offset: req.offset, length: length)
            }.value
            guard let data else {
                syncNow(folderId)
                return err(409, "changed")
            }
            return (200, data)
        default:
            return nil
        }
    }

    // MARK: sync

    private func syncFolder(_ id: String) async {
        guard !running.contains(id), let folder = folders.first(where: { $0.id == id }), !folder.paused,
              let idx = index(folder), let fs = fs(folder) else { return }
        running.insert(id)
        defer { running.remove(id); save(id) }
        setStatus(id) { $0.phase = .scanning; $0.message = nil }
        do {
            let files = await Task.detached { fs.scan() }.value
            let toHash = idx.needsHash(files)
            var hashes: [String: String] = [:]
            for f in toHash {
                setStatus(id) { $0.current = f.path }
                if let h = await Task.detached(operation: { fs.hash(f.path) }).value { hashes[f.path] = h }
            }
            let changed = idx.applyScan(files, hashes: hashes, mode: folder.mode)
            if !changed.isEmpty && folder.mode != .receiveonly { poke(folder) }

            var pending = Set<String>()
            if folder.mode != .sendonly {
                for peerId in folder.peers {
                    guard let peer = peers.peer(id: peerId) else { continue }
                    guard let client = await client(peer) else { pending.insert(peerId); continue }
                    try await pull(folder, idx, fs, peer, client)
                }
            }
            await Task.detached { fs.purgeTrash() }.value
            let live = idx.all.filter { !$0.deleted }
            setStatus(id) {
                $0.phase = .idle; $0.files = live.count; $0.bytes = live.reduce(0) { $0 + $1.size }
                $0.lastSync = Date(); $0.pendingPeers = pending; $0.current = nil
            }
        } catch {
            setStatus(id) { $0.phase = .error; $0.message = error.localizedDescription; $0.current = nil }
        }
    }

    private func pull(_ folder: SyncFolder, _ idx: FolderIndex, _ fs: FolderFS, _ peer: Peer, _ client: PeerClient) async throws {
        while true {
            let since = remoteSeq[folder.id]?[peer.id] ?? 0
            let (status, value, err) = try await client.call("POST", "/v1/folders/\(folder.id)/index",
                                                             json: IndexRequest(since: since), as: IndexResponse.self)
            guard let page = value else {
                if status == 404 { return }
                throw PrismError.badResponse(status, err?.error)
            }
            setStatus(folder.id) { $0.phase = .syncing }
            for remote in page.entries {
                guard let path = PathRules.clean(remote.path) else { continue }
                var r = remote
                r.path = path
                try await apply(folder, idx, fs, client, r)
            }
            remoteSeq[folder.id, default: [:]][peer.id] = page.seq
            save(folder.id)
            if !page.more { return }
        }
    }

    private func apply(_ folder: SyncFolder, _ idx: FolderIndex, _ fs: FolderFS, _ client: PeerClient, _ remote: FileEntry) async throws {
        let local = idx[remote.path]
        if let local, !local.deleted, fs.stat(remote.path) != idx.stamp(remote.path) {
            throw SyncError.changedLocally(remote.path)
        }
        switch SyncRules.decide(local: local, remote: remote, selfId: identity.id, mode: folder.mode) {
        case .none:
            break
        case .record(let e):
            idx.applyRemote(e, disk: idx.stamp(e.path))
        case .delete(let e):
            try fs.trash(e.path)
            idx.applyRemote(e, disk: nil)
        case .fetch(let e):
            let tmp = try await download(folder, client, e)
            let disk = try fs.write(e.path, from: tmp, modified: e.modified)
            idx.applyRemote(e, disk: disk)
        case .conflict(let winner, let loser, let remoteWins, let conflictPath):
            if remoteWins {
                try fs.rename(loser.path, to: conflictPath)
                let tmp = try await download(folder, client, winner)
                let disk = try fs.write(winner.path, from: tmp, modified: winner.modified)
                idx.applyRemote(winner, disk: disk)
            } else {
                let tmp = try await download(folder, client, loser)
                _ = try fs.write(conflictPath, from: tmp, modified: loser.modified)
                idx.applyRemote(winner, disk: idx.stamp(winner.path))
            }
            setStatus(folder.id) { $0.conflicts += 1 }
            log(.conflict, "「\(folder.label)」有冲突", "\(loser.path) 两边都改过，已保留两份")
        }
    }

    private func download(_ folder: SyncFolder, _ client: PeerClient, _ entry: FileEntry) async throws -> URL {
        setStatus(folder.id) { $0.current = entry.path }
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("fetch-\(entry.sha256).part")
        if !FileManager.default.fileExists(atPath: tmp.path) { FileManager.default.createFile(atPath: tmp.path, contents: nil) }
        let h = try FileHandle(forWritingTo: tmp)
        var offset = Int64(try h.seekToEnd())
        if offset > entry.size { try h.truncate(atOffset: 0); offset = 0 }
        do {
            while offset < entry.size {
                let len = Int(min(Int64(PrismConstants.chunkSize), entry.size - offset))
                let req = try JSONEncoder().encode(FetchRequest(sha256: entry.sha256, offset: offset, length: len))
                let (status, data) = try await client.exchange("POST", "/v1/folders/\(folder.id)/fetch", plaintext: req)
                guard status == 200, !data.isEmpty else {
                    let e = try? JSONDecoder().decode(ErrorBody.self, from: data)
                    throw PrismError.badResponse(status, e?.error ?? "empty")
                }
                try h.write(contentsOf: data)
                offset += Int64(data.count)
            }
            try h.close()
        } catch {
            try? h.close()
            throw error
        }
        let hash = try await Task.detached { try Hashing.sha256Hex(fileAt: tmp).hash }.value
        guard hash == entry.sha256 else {
            try? FileManager.default.removeItem(at: tmp)
            throw PrismError.hashMismatch
        }
        return tmp
    }

    private func poke(_ folder: SyncFolder) {
        for id in folder.peers where discovery.isOnline(id) {
            guard let p = peers.peer(id: id) else { continue }
            Task { if let c = await client(p) { _ = try? await c.exchange("POST", "/v1/folders/\(folder.id)/poke", plaintext: Data("{}".utf8)) } }
        }
    }

    // MARK: helpers

    enum SyncError: LocalizedError {
        case changedLocally(String)
        case folderUnavailable
        var errorDescription: String? {
            switch self {
            case .changedLocally(let p): return "「\(p)」刚被修改，下一轮再同步"
            case .folderUnavailable: return "无法访问这个文件夹，请重新选择"
            }
        }
    }

    private func client(_ peer: Peer) async -> PeerClient? {
        guard let a = await discovery.resolve(peer) else { return nil }
        return PeerClient(peer: peer, host: a.host, port: a.port)
    }

    private func bookmark(_ url: URL) throws -> Data {
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        return try url.bookmarkData(options: Self.bookmarkOptions, includingResourceValuesForKeys: nil, relativeTo: nil)
    }

    private func fs(_ folder: SyncFolder) -> FolderFS? {
        if let root = roots[folder.id] { return FolderFS(root: root) }
        var stale = false
        guard let url = try? URL(resolvingBookmarkData: folder.bookmark, options: Self.resolveOptions,
                                 relativeTo: nil, bookmarkDataIsStale: &stale) else {
            setStatus(folder.id) { $0.phase = .error; $0.message = SyncError.folderUnavailable.errorDescription }
            return nil
        }
        _ = url.startAccessingSecurityScopedResource()
        if stale, let fresh = try? url.bookmarkData(options: Self.bookmarkOptions, includingResourceValuesForKeys: nil, relativeTo: nil) {
            update(folder.id) { $0.bookmark = fresh }
        }
        roots[folder.id] = url
        return FolderFS(root: url)
    }

    private func index(_ folder: SyncFolder) -> FolderIndex? {
        if let idx = indexes[folder.id] { return idx }
        let file = Self.read(FolderIndexFile.self, dir.appendingPathComponent("\(folder.id).json")) ?? FolderIndexFile()
        let idx = FolderIndex(selfId: identity.id, entries: file.entries, stamps: file.stamps)
        indexes[folder.id] = idx
        remoteSeq[folder.id] = file.remoteSeq
        return idx
    }

    private func save(_ id: String) {
        guard let idx = indexes[id] else { return }
        let file = FolderIndexFile(entries: idx.all, stamps: idx.allStamps, remoteSeq: remoteSeq[id] ?? [:])
        if let data = try? JSONEncoder().encode(file) {
            try? data.write(to: dir.appendingPathComponent("\(id).json"), options: .atomic)
        }
    }

    private func update(_ id: String, _ change: (inout SyncFolder) -> Void) {
        guard let i = folders.firstIndex(where: { $0.id == id }) else { return }
        change(&folders[i])
        saveFolders()
    }

    private func setStatus(_ id: String, _ change: (inout FolderStatus) -> Void) {
        var s = status[id] ?? FolderStatus()
        change(&s)
        status[id] = s
    }

    private func saveFolders() {
        if let d = try? JSONEncoder().encode(folders) { try? d.write(to: dir.appendingPathComponent("folders.json"), options: .atomic) }
    }

    private func saveInvites() {
        if let d = try? JSONEncoder().encode(invites) { try? d.write(to: dir.appendingPathComponent("invites.json"), options: .atomic) }
    }

    private func ok<T: Encodable>(_ v: T) -> (Int, Data) { (200, (try? JSONEncoder().encode(v)) ?? Data()) }
    private func err(_ status: Int, _ e: String) -> (Int, Data) {
        (status, (try? JSONEncoder().encode(ErrorBody(error: e, offset: nil))) ?? Data())
    }

    private static func read<T: Decodable>(_ type: T.Type, _ url: URL) -> T? {
        guard let d = try? Data(contentsOf: url) else { return nil }
        return try? JSONDecoder().decode(T.self, from: d)
    }

    static let indexPage = 2000
}
