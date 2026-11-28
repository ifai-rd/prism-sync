import Foundation
import Photos

/// Settings that affect where received files go.
enum ReceiveSettings {
    static var saveMediaToPhotos: Bool {
        get { UserDefaults.standard.object(forKey: "prism.saveToPhotos") as? Bool ?? true }
        set { UserDefaults.standard.set(newValue, forKey: "prism.saveToPhotos") }
    }

    static var inboxURL: URL {
        #if os(iOS)
        return FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
        #else
        if let path = UserDefaults.standard.string(forKey: "prism.inboxPath") { return URL(fileURLWithPath: path) }
        return FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("Prism Sync", isDirectory: true)
        #endif
    }
}

/// iOS: media into the photo library (album "Prism Sync"), everything else into Documents (visible in Files).
/// macOS: everything into ~/Downloads/Prism Sync/<sender>/.
struct DefaultSink: ReceiveSink {
    func store(file: URL, sha256: String, meta: CommitRequest, from peer: Peer) async throws -> String {
        #if os(iOS)
        if ReceiveSettings.saveMediaToPhotos, meta.kind == "image" || meta.kind == "video" {
            if let id = try? await saveToPhotos(file: file, meta: meta) { return "photos:\(id)" }
        }
        #endif
        var dir = ReceiveSettings.inboxURL.appendingPathComponent(sanitize(peer.name), isDirectory: true)
        if let rel = safeRelativePath(meta.rel) { dir.appendPathComponent(rel, isDirectory: true) }
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let target = uniqueURL(in: dir, name: meta.name)
        try FileManager.default.moveItem(at: file, to: target)
        var attrs: [FileAttributeKey: Any] = [:]
        if let m = meta.modified { attrs[.modificationDate] = Date(timeIntervalSince1970: Double(m) / 1000) }
        if let c = meta.created { attrs[.creationDate] = Date(timeIntervalSince1970: Double(c) / 1000) }
        if !attrs.isEmpty { try? FileManager.default.setAttributes(attrs, ofItemAtPath: target.path) }
        return target.path
    }

    func exists(location: String) -> Bool {
        if location.hasPrefix("photos:") {
            let id = String(location.dropFirst("photos:".count))
            return PHAsset.fetchAssets(withLocalIdentifiers: [id], options: nil).count > 0
        }
        return FileManager.default.fileExists(atPath: location)
    }

    private func sanitize(_ s: String) -> String {
        let cleaned = s.replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: ":", with: "_")
        return cleaned.isEmpty ? "Unknown" : cleaned
    }

    #if os(iOS)
    private func saveToPhotos(file: URL, meta: CommitRequest) async throws -> String {
        let status = await PHPhotoLibrary.requestAuthorization(for: .readWrite)
        guard status == .authorized || status == .limited else { throw PhotoError.denied }
        // PhotoKit wants a recognisable extension; the part file has none.
        let named = file.deletingLastPathComponent().appendingPathComponent("\(UUID().uuidString)-\(meta.name)")
        try FileManager.default.moveItem(at: file, to: named)
        var placeholderId: String?
        let album = Self.album()
        do {
            try await PHPhotoLibrary.shared().performChanges {
                let request = PHAssetCreationRequest.forAsset()
                let options = PHAssetResourceCreationOptions()
                options.shouldMoveFile = true
                options.originalFilename = meta.name
                request.addResource(with: meta.kind == "video" ? .video : .photo, fileURL: named, options: options)
                if let c = meta.created { request.creationDate = Date(timeIntervalSince1970: Double(c) / 1000) }
                placeholderId = request.placeholderForCreatedAsset?.localIdentifier
                if let album, let placeholder = request.placeholderForCreatedAsset {
                    PHAssetCollectionChangeRequest(for: album)?.addAssets([placeholder] as NSArray)
                }
            }
        } catch {
            // Put the file back so the caller can fall back to Documents.
            if FileManager.default.fileExists(atPath: named.path) { try? FileManager.default.moveItem(at: named, to: file) }
            throw error
        }
        guard let placeholderId else { throw PrismError.crypto }
        return placeholderId
    }

    private static func album() -> PHAssetCollection? {
        let options = PHFetchOptions()
        options.predicate = NSPredicate(format: "title == %@", "Prism Sync")
        if let existing = PHAssetCollection.fetchAssetCollections(with: .album, subtype: .any, options: options).firstObject {
            return existing
        }
        var id: String?
        try? PHPhotoLibrary.shared().performChangesAndWait {
            id = PHAssetCollectionChangeRequest.creationRequestForAssetCollection(withTitle: "Prism Sync")
                .placeholderForCreatedAssetCollection.localIdentifier
        }
        guard let id else { return nil }
        return PHAssetCollection.fetchAssetCollections(withLocalIdentifiers: [id], options: nil).firstObject
    }
    #endif
}
