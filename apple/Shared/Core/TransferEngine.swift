import Foundation
#if os(iOS)
import UIKit
import BackgroundTasks
#endif

/// One file ready to be offered in a manifest.
struct PreparedItem {
    var meta: FileMeta
    /// Already-materialised file (e.g. exported while hashing). `nil` means call `materialize`.
    var file: URL?
    var isTemporary: Bool
    var materialize: () async throws -> URL
}

struct PreparedBatch {
    var items: [PreparedItem]
    /// Units of work (assets / files) this batch covers, for progress.
    var units: Int
    /// Items skipped without a manifest round-trip because the peer already confirmed them.
    var skipped: Int
    /// Items that could not even be prepared (e.g. iCloud download failed).
    var errors: [String] = []
}

/// Anything that can feed the engine: the photo library, a set of picked files, ...
protocol TransferSource: AnyObject {
    var title: String { get }
    func prepare() async throws -> Int                       // returns total units
    func nextBatch(confirmed: Set<String>) async throws -> PreparedBatch?
}

/// Hashes a peer has confirmed (`have` or `stored`), so later runs skip them locally.
final class ConfirmedStore {
    private(set) var hashes: Set<String>
    private let url: URL
    private var dirty = 0

    init(peerId: String) {
        let dir = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("PrismSync/confirmed", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        url = dir.appendingPathComponent("\(peerId).json")
        hashes = (try? JSONDecoder().decode(Set<String>.self, from: Data(contentsOf: url))) ?? []
    }

    func add(_ sha: String) {
        hashes.insert(sha)
        dirty += 1
        if dirty >= 25 { save() }
    }

    func save() {
        dirty = 0
        if let data = try? JSONEncoder().encode(hashes) { try? data.write(to: url, options: .atomic) }
    }

    static func reset(peerId: String) {
        let dir = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("PrismSync/confirmed", isDirectory: true)
        try? FileManager.default.removeItem(at: dir.appendingPathComponent("\(peerId).json"))
    }
}

@MainActor
final class TransferEngine: ObservableObject {
    enum Phase: Equatable {
        case idle, connecting, preparing, transferring, finished, failed(String)

        var isActive: Bool { self == .connecting || self == .preparing || self == .transferring }
    }

    @Published private(set) var phase: Phase = .idle
    @Published private(set) var title = ""
    @Published private(set) var peerName = ""
    @Published private(set) var totalUnits = 0
    @Published private(set) var doneUnits = 0
    @Published private(set) var sent = 0
    @Published private(set) var skipped = 0
    @Published private(set) var failed = 0
    @Published private(set) var bytesSent: Int64 = 0
    @Published private(set) var currentName = ""
    @Published private(set) var bytesPerSecond: Double = 0
    @Published private(set) var errors: [String] = []

    /// Called once per run when it ends (finished, failed or cancelled).
    var onFinish: ((TransferEngine) -> Void)?

    var fraction: Double { totalUnits == 0 ? 0 : min(1, Double(doneUnits) / Double(totalUnits)) }

    private var task: Task<Void, Never>?
    private var speedWindow: [(Date, Int64)] = []
    #if os(iOS)
    private var bgTask: BGContinuedProcessingTask?
    #endif

    func cancel() { task?.cancel() }

    func start(source: TransferSource, to peer: Peer, discovery: Discovery, peers: PeerStore) {
        guard !phase.isActive else { return }
        reset()
        title = source.title
        peerName = peer.name
        phase = .connecting
        beginBackgroundWork()
        task = Task { [weak self] in
            await self?.run(source: source, peer: peer, discovery: discovery, peers: peers)
            self?.endBackgroundWork()
            if let self { self.onFinish?(self) }
        }
    }

    private func reset() {
        totalUnits = 0; doneUnits = 0; sent = 0; skipped = 0; failed = 0
        bytesSent = 0; currentName = ""; bytesPerSecond = 0; errors = []; speedWindow = []
    }

    private func run(source: TransferSource, peer: Peer, discovery: Discovery, peers: PeerStore) async {
        guard let address = await discovery.resolve(peer) else {
            phase = .failed(PrismError.peerUnreachable.localizedDescription)
            return
        }
        peers.updateAddress(id: peer.id, host: address.host, port: address.port)
        let client = PeerClient(peer: peer, host: address.host, port: address.port)
        let confirmed = ConfirmedStore(peerId: peer.id)
        let session = UUID().uuidString.lowercased()
        defer { confirmed.save() }

        do {
            phase = .preparing
            totalUnits = try await source.prepare()
            phase = .transferring

            while let batch = try await source.nextBatch(confirmed: confirmed.hashes) {
                try Task.checkCancellation()
                skipped += batch.skipped
                failed += batch.errors.count
                errors += batch.errors
                var states: [String: ManifestItem] = [:]
                for slice in batch.items.chunked(PrismConstants.manifestBatch) {
                    for item in try await client.manifest(session: session, files: slice.map(\.meta)) {
                        states[item.sha256] = item
                    }
                }
                for item in batch.items {
                    try Task.checkCancellation()
                    let sha = item.meta.sha256
                    guard let state = states[sha], state.state == "need" else {
                        confirmed.add(sha)
                        skipped += 1
                        cleanup(item)
                        continue
                    }
                    currentName = item.meta.name
                    do {
                        let file: URL
                        if let existing = item.file { file = existing } else { file = try await item.materialize() }
                        try await client.upload(file: file, meta: item.meta, from: state.offset ?? 0) { [weak self] delta in
                            self?.account(bytes: delta)
                        }
                        confirmed.add(sha)
                        sent += 1
                        if item.file == nil || item.isTemporary { try? FileManager.default.removeItem(at: file) }
                    } catch let error as PrismError where error.isFatal {
                        throw error
                    } catch is CancellationError {
                        throw CancellationError()
                    } catch {
                        failed += 1
                        errors.append("\(item.meta.name)：\(error.localizedDescription)")
                    }
                    cleanup(item)
                    updateBackgroundProgress()
                }
                doneUnits += batch.units
                updateBackgroundProgress()
            }
            await client.endSession(SessionEndRequest(session: session, sent: sent, skipped: skipped, failed: failed))
            currentName = ""
            phase = .finished
        } catch is CancellationError {
            phase = .failed(PrismError.cancelled.localizedDescription)
        } catch {
            phase = .failed(error.localizedDescription)
        }
    }

    private func cleanup(_ item: PreparedItem) {
        if item.isTemporary, let file = item.file { try? FileManager.default.removeItem(at: file) }
    }

    private func account(bytes: Int64) {
        bytesSent += bytes
        let now = Date()
        speedWindow.append((now, bytesSent))
        speedWindow.removeAll { now.timeIntervalSince($0.0) > 5 }
        if let first = speedWindow.first, now.timeIntervalSince(first.0) > 0.5 {
            bytesPerSecond = Double(bytesSent - first.1) / now.timeIntervalSince(first.0)
        }
    }

    // MARK: background execution (iOS 26 BGContinuedProcessingTask)

    private func beginBackgroundWork() {
        #if os(iOS)
        UIApplication.shared.isIdleTimerDisabled = true
        let identifier = "app.prismsync.ios.transfer.\(UUID().uuidString.prefix(8))"
        BGTaskScheduler.shared.register(forTaskWithIdentifier: identifier, using: nil) { [weak self] task in
            guard let task = task as? BGContinuedProcessingTask else { task.setTaskCompleted(success: false); return }
            Task { @MainActor in
                self?.bgTask = task
                task.expirationHandler = { [weak self] in Task { @MainActor in self?.cancel() } }
                self?.updateBackgroundProgress()
            }
        }
        let request = BGContinuedProcessingTaskRequest(identifier: identifier, title: "Prism Sync 正在传输", subtitle: "准备中…")
        request.strategy = .fail
        try? BGTaskScheduler.shared.submit(request)
        #endif
    }

    private func updateBackgroundProgress() {
        #if os(iOS)
        guard let bgTask else { return }
        bgTask.progress.totalUnitCount = Int64(max(totalUnits, 1))
        bgTask.progress.completedUnitCount = Int64(doneUnits)
        bgTask.updateTitle("正在发送到 \(peerName)", subtitle: "已发送 \(sent) · 跳过 \(skipped) · \(bytesSent.byteString)")
        #endif
    }

    private func endBackgroundWork() {
        #if os(iOS)
        UIApplication.shared.isIdleTimerDisabled = false
        bgTask?.setTaskCompleted(success: phase == .finished)
        bgTask = nil
        #endif
    }
}

extension PrismError {
    /// Errors that make continuing pointless (peer gone / not trusted).
    var isFatal: Bool {
        switch self {
        case .unauthorized, .peerUnreachable, .cancelled: return true
        default: return false
        }
    }
}

extension Array {
    func chunked(_ size: Int) -> [ArraySlice<Element>] {
        stride(from: 0, to: count, by: size).map { self[$0..<Swift.min($0 + size, count)] }
    }
}
