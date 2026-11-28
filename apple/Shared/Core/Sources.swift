import Foundation
import Photos

// MARK: - Backup options

enum VersionChoice: String, Codable, CaseIterable, Identifiable {
    case original, edited, both
    var id: String { rawValue }
    var label: String {
        switch self {
        case .original: return "仅原图"
        case .edited: return "仅编辑版"
        case .both: return "原图 + 编辑版"
        }
    }
}

struct BackupOptions: Codable, Equatable {
    var includeVideos = true
    var versions: VersionChoice = .both
    /// Empty = whole library.
    var albumIds: [String] = []
    var targetPeerId: String?

    static func load() -> BackupOptions {
        guard let data = UserDefaults.standard.data(forKey: "prism.backupOptions"),
              let o = try? JSONDecoder().decode(BackupOptions.self, from: data) else { return BackupOptions() }
        return o
    }

    func save() {
        if let data = try? JSONEncoder().encode(self) { UserDefaults.standard.set(data, forKey: "prism.backupOptions") }
    }
}

// MARK: - Hash cache (PROTOCOL.md §6)

/// `(assetId, resourceType, modificationDate) -> (sha256, size)` so unchanged assets are never re-exported or re-hashed.
final class HashCache {
    struct Entry: Codable { let sha: String; let size: Int64 }

    static let shared = HashCache()
    private var map: [String: Entry]
    private let url: URL
    private var dirty = 0
    private let lock = NSLock()

    private init() {
        let dir = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("PrismSync", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        url = dir.appendingPathComponent("hash-cache.json")
        map = (try? JSONDecoder().decode([String: Entry].self, from: Data(contentsOf: url))) ?? [:]
    }

    subscript(key: String) -> Entry? {
        get { lock.lock(); defer { lock.unlock() }; return map[key] }
        set {
            lock.lock(); map[key] = newValue; dirty += 1; let flush = dirty >= 100; lock.unlock()
            if flush { save() }
        }
    }

    func save() {
        lock.lock(); let snapshot = map; dirty = 0; lock.unlock()
        if let data = try? JSONEncoder().encode(snapshot) { try? data.write(to: url, options: .atomic) }
    }
}

// MARK: - Photo library

/// Feeds the engine from PhotoKit: whole library, chosen albums, or explicit assets.
final class PhotoLibrarySource: TransferSource {
    let title: String
    private let options: BackupOptions
    private let explicitIds: [String]?
    private var assets: [PHAsset] = []
    private var cursor = 0
    private static let batchSize = 40
    /// Exported files larger than this are deleted after hashing and re-exported only if the peer needs them.
    private static let keepLimit: Int64 = 64 << 20

    init(options: BackupOptions, title: String = "相册备份") {
        self.options = options
        self.explicitIds = nil
        self.title = title
    }

    init(assetIds: [String], title: String = "发送照片") {
        var o = BackupOptions()
        o.versions = .edited
        self.options = o
        self.explicitIds = assetIds
        self.title = title
    }

    static func requestAccess() async -> Bool {
        let status = await PHPhotoLibrary.requestAuthorization(for: .readWrite)
        return status == .authorized || status == .limited
    }

    func prepare() async throws -> Int {
        guard await Self.requestAccess() else { throw PhotoError.denied }
        let fetchOptions = PHFetchOptions()
        fetchOptions.sortDescriptors = [NSSortDescriptor(key: "creationDate", ascending: false)]
        if !options.includeVideos && explicitIds == nil {
            fetchOptions.predicate = NSPredicate(format: "mediaType == %d", PHAssetMediaType.image.rawValue)
        }
        var list: [PHAsset] = []
        var seen = Set<String>()
        func collect(_ result: PHFetchResult<PHAsset>) {
            result.enumerateObjects { asset, _, _ in
                if seen.insert(asset.localIdentifier).inserted { list.append(asset) }
            }
        }
        if let ids = explicitIds {
            collect(PHAsset.fetchAssets(withLocalIdentifiers: ids, options: nil))
        } else if options.albumIds.isEmpty {
            collect(PHAsset.fetchAssets(with: fetchOptions))
        } else {
            let albums = PHAssetCollection.fetchAssetCollections(withLocalIdentifiers: options.albumIds, options: nil)
            albums.enumerateObjects { album, _, _ in collect(PHAsset.fetchAssets(in: album, options: fetchOptions)) }
        }
        assets = list
        return list.count
    }

    func nextBatch(confirmed: Set<String>) async throws -> PreparedBatch? {
        guard cursor < assets.count else {
            HashCache.shared.save()
            return nil
        }
        let slice = assets[cursor..<min(cursor + Self.batchSize, assets.count)]
        cursor += slice.count

        var batch = PreparedBatch(items: [], units: slice.count, skipped: 0)
        for asset in slice {
            try Task.checkCancellation()
            for (resource, name) in Self.resources(for: asset, versions: options.versions) {
                let key = "\(asset.localIdentifier)|\(resource.type.rawValue)|\(asset.modificationDate?.timeIntervalSince1970 ?? 0)"
                var meta = FileMeta(sha256: "", size: 0, name: name,
                                    kind: Self.isVideo(resource.type) ? "video" : "image",
                                    created: asset.creationDate?.millis, modified: asset.modificationDate?.millis,
                                    album: nil, rel: nil)
                do {
                    if let cached = HashCache.shared[key] {
                        if confirmed.contains(cached.sha) { batch.skipped += 1; continue }
                        meta.sha256 = cached.sha
                        meta.size = cached.size
                        batch.items.append(PreparedItem(meta: meta, file: nil, isTemporary: true,
                                                        materialize: { try await Self.export(resource) }))
                        continue
                    }
                    let url = try await Self.export(resource)
                    let (hash, size) = try Hashing.sha256Hex(fileAt: url)
                    HashCache.shared[key] = .init(sha: hash, size: size)
                    meta.sha256 = hash
                    meta.size = size
                    if confirmed.contains(hash) {
                        try? FileManager.default.removeItem(at: url)
                        batch.skipped += 1
                        continue
                    }
                    if size > Self.keepLimit {
                        try? FileManager.default.removeItem(at: url)
                        batch.items.append(PreparedItem(meta: meta, file: nil, isTemporary: true,
                                                        materialize: { try await Self.export(resource) }))
                    } else {
                        batch.items.append(PreparedItem(meta: meta, file: url, isTemporary: true, materialize: { url }))
                    }
                } catch is CancellationError {
                    throw CancellationError()
                } catch {
                    batch.errors.append("\(name)：\(error.localizedDescription)")
                }
            }
        }
        return batch
    }

    /// Which resources to send for an asset, with the file name to use on the receiver.
    static func resources(for asset: PHAsset, versions: VersionChoice) -> [(PHAssetResource, String)] {
        let all = PHAssetResource.assetResources(for: asset)
        let originals = all.filter { [.photo, .video, .pairedVideo, .audio].contains($0.type) }
        let edited = all.filter { [.fullSizePhoto, .fullSizeVideo, .fullSizePairedVideo].contains($0.type) }
        let base = ((originals.first ?? all.first)?.originalFilename as NSString?)?.deletingPathExtension ?? "IMG"

        func renamed(_ r: PHAssetResource) -> (PHAssetResource, String) {
            let ext = (r.originalFilename as NSString).pathExtension
            return (r, ext.isEmpty ? "\(base)_edited" : "\(base)_edited.\(ext)")
        }

        switch versions {
        case .original:
            return originals.map { ($0, $0.originalFilename) }
        case .edited:
            if edited.isEmpty { return originals.map { ($0, $0.originalFilename) } }
            return edited.map(renamed)
        case .both:
            return originals.map { ($0, $0.originalFilename) } + edited.map(renamed)
        }
    }

    /// True when every resource of `asset` has a cached hash that the peer has confirmed.
    static func isBackedUp(_ asset: PHAsset, versions: VersionChoice, confirmed: Set<String>) -> Bool {
        let resources = resources(for: asset, versions: versions)
        guard !resources.isEmpty else { return false }
        return resources.allSatisfy { resource, _ in
            let key = "\(asset.localIdentifier)|\(resource.type.rawValue)|\(asset.modificationDate?.timeIntervalSince1970 ?? 0)"
            guard let entry = HashCache.shared[key] else { return false }
            return confirmed.contains(entry.sha)
        }
    }

    static func recentAssets(limit: Int) -> [PHAsset] {
        let options = PHFetchOptions()
        options.sortDescriptors = [NSSortDescriptor(key: "creationDate", ascending: false)]
        options.fetchLimit = limit
        var out: [PHAsset] = []
        PHAsset.fetchAssets(with: options).enumerateObjects { asset, _, _ in out.append(asset) }
        return out
    }

    static func isVideo(_ type: PHAssetResourceType) -> Bool {
        [.video, .pairedVideo, .fullSizeVideo, .fullSizePairedVideo].contains(type)
    }

    static func export(_ resource: PHAssetResource) async throws -> URL {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("prism-export", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let url = dir.appendingPathComponent("\(UUID().uuidString)-\(resource.originalFilename)")
        let options = PHAssetResourceRequestOptions()
        options.isNetworkAccessAllowed = true
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            PHAssetResourceManager.default().writeData(for: resource, toFile: url, options: options) { error in
                if let error { continuation.resume(throwing: error) } else { continuation.resume() }
            }
        }
        return url
    }

    /// Number of assets the current options cover (for the backup screen).
    static func count(options: BackupOptions) -> Int {
        let fetchOptions = PHFetchOptions()
        if !options.includeVideos {
            fetchOptions.predicate = NSPredicate(format: "mediaType == %d", PHAssetMediaType.image.rawValue)
        }
        if options.albumIds.isEmpty { return PHAsset.fetchAssets(with: fetchOptions).count }
        var total = 0
        PHAssetCollection.fetchAssetCollections(withLocalIdentifiers: options.albumIds, options: nil)
            .enumerateObjects { album, _, _ in total += PHAsset.fetchAssets(in: album, options: fetchOptions).count }
        return total
    }

    static func albums() -> [(id: String, title: String, count: Int)] {
        var out: [(String, String, Int)] = []
        for type in [PHAssetCollectionType.smartAlbum, .album] {
            PHAssetCollection.fetchAssetCollections(with: type, subtype: .any, options: nil).enumerateObjects { c, _, _ in
                let n = PHAsset.fetchAssets(in: c, options: nil).count
                if n > 0 { out.append((c.localIdentifier, c.localizedTitle ?? "相簿", n)) }
            }
        }
        return out.map { (id: $0.0, title: $0.1, count: $0.2) }
    }
}

enum PhotoError: LocalizedError {
    case denied
    var errorDescription: String? { "没有照片访问权限，请到“设置 > 隐私 > 照片”里允许 Prism Sync 访问所有照片" }
}

// MARK: - Picked files / folders

/// Sends user-picked files; folders are walked recursively and keep their relative paths.
final class FileListSource: TransferSource {
    let title: String
    private let roots: [URL]
    private var files: [(url: URL, rel: String?)] = []
    private var cursor = 0
    private var scoped: [URL] = []

    init(urls: [URL], title: String = "发送文件") {
        self.roots = urls
        self.title = title
    }

    deinit { scoped.forEach { $0.stopAccessingSecurityScopedResource() } }

    func prepare() async throws -> Int {
        for root in roots {
            if root.startAccessingSecurityScopedResource() { scoped.append(root) }
            var isDir: ObjCBool = false
            guard FileManager.default.fileExists(atPath: root.path, isDirectory: &isDir) else { continue }
            if isDir.boolValue {
                let base = root.lastPathComponent
                let enumerator = FileManager.default.enumerator(at: root, includingPropertiesForKeys: [.isRegularFileKey],
                                                                options: [.skipsHiddenFiles])
                while let url = enumerator?.nextObject() as? URL {
                    guard (try? url.resourceValues(forKeys: [.isRegularFileKey]))?.isRegularFile == true else { continue }
                    let relDir = url.deletingLastPathComponent().path.replacingOccurrences(of: root.path, with: "")
                    let rel = (base + relDir).trimmingCharacters(in: CharacterSet(charactersIn: "/"))
                    files.append((url, rel))
                }
            } else {
                files.append((root, nil))
            }
        }
        return files.count
    }

    func nextBatch(confirmed: Set<String>) async throws -> PreparedBatch? {
        guard cursor < files.count else { return nil }
        let slice = files[cursor..<min(cursor + 100, files.count)]
        cursor += slice.count
        var batch = PreparedBatch(items: [], units: slice.count, skipped: 0)
        for (url, rel) in slice {
            try Task.checkCancellation()
            do {
                let (hash, size) = try Hashing.sha256Hex(fileAt: url)
                let values = try? url.resourceValues(forKeys: [.creationDateKey, .contentModificationDateKey])
                let ext = url.pathExtension.lowercased()
                let kind = ["jpg", "jpeg", "heic", "png", "gif", "webp", "dng", "raw"].contains(ext) ? "image"
                    : ["mov", "mp4", "m4v", "hevc"].contains(ext) ? "video" : "file"
                let meta = FileMeta(sha256: hash, size: size, name: url.lastPathComponent, kind: kind,
                                    created: values?.creationDate?.millis, modified: values?.contentModificationDate?.millis,
                                    album: nil, rel: rel)
                batch.items.append(PreparedItem(meta: meta, file: url, isTemporary: false, materialize: { url }))
            } catch {
                batch.errors.append("\(url.lastPathComponent)：\(error.localizedDescription)")
            }
        }
        return batch
    }
}
