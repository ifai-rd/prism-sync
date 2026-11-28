import Foundation
import Network
import SwiftUI

struct HistoryEvent: Codable, Identifiable {
    enum Kind: String, Codable { case sent, received, backup, paired, failed, folder, conflict }
    var id = UUID()
    let date: Date
    let kind: Kind
    let title: String
    let detail: String
}

/// Owns the long-lived services and exposes app state to SwiftUI.
@MainActor
final class AppModel: ObservableObject {
    let identity = DeviceIdentity.shared
    let peers = PeerStore()
    let discovery = Discovery()
    let engine = TransferEngine()
    private(set) var folders: FolderSync!

    @Published private(set) var serverReady = false
    @Published private(set) var serverPort: Int = 0
    @Published private(set) var pairingCode: PairingCode?
    @Published var justPaired: Peer?
    @Published private(set) var history: [HistoryEvent] = []
    @Published private(set) var received: [ReceivedEntry] = []
    @Published var backupOptions = BackupOptions.load() {
        didSet { backupOptions.save() }
    }
    @Published var deviceName: String {
        didSet {
            identity.name = deviceName
            server?.updateService(makeService())
        }
    }

    private var server: HTTPServer?
    private var receiver: Receiver!
    private var started = false
    private var pairingTimer: Timer?

    init() {
        deviceName = DeviceIdentity.shared.name
        history = Self.loadHistory()
        receiver = Receiver(
            identity: identity,
            sink: DefaultSink(),
            peerLookup: { [weak self] id in await self?.peers.peer(id: id) },
            onEvent: { [weak self] event in await self?.handle(event) }
        )
        engine.onFinish = { [weak self] engine in self?.recordRun(engine) }
        folders = FolderSync(peers: peers, discovery: discovery) { [weak self] kind, title, detail in
            self?.log(kind, title, detail)
        }
        let folders = self.folders!
        let receiver = self.receiver!
        Task {
            await receiver.setFolderHandler { method, parts, body, peer in
                await folders.handle(method: method, parts: parts, body: body, peer: peer)
            }
        }
    }

    // MARK: lifecycle

    func start() {
        guard !started else { return }
        started = true
        discovery.start()
        startServer()
        folders.start()
        Task {
            await receiver.pruneIndex()
            await refreshReceived()
        }
    }

    /// Called when the app returns to the foreground (iOS suspends listeners in the background).
    func resume() {
        if server == nil || !serverReady { startServer() }
        discovery.start()
        Task { await folders.syncAll() }
    }

    private func startServer() {
        server?.stop()
        let receiver = self.receiver!
        let server = HTTPServer { req in await receiver.handle(req) }
        server.onStateChange = { [weak self, weak server] state in
            Task { @MainActor in
                guard let self else { return }
                switch state {
                case .ready:
                    self.serverReady = true
                    self.serverPort = Int(server?.port ?? 0)
                case .failed, .cancelled:
                    self.serverReady = false
                default: break
                }
            }
        }
        do {
            try server.start(preferredPort: PrismConstants.defaultPort, service: makeService())
            self.server = server
        } catch {
            serverReady = false
        }
    }

    private func makeService() -> NWListener.Service {
        var txt = NWTXTRecord()
        txt["id"] = identity.id
        txt["p"] = Platform.current.rawValue
        txt["v"] = String(PrismConstants.protocolVersion)
        return NWListener.Service(name: identity.name, type: PrismConstants.serviceType, domain: nil, txtRecord: txt)
    }

    // MARK: pairing

    /// Generates (or refreshes) the QR code shown on this device; auto-refreshes before expiry.
    func refreshPairingCode() async {
        let (secret, expires) = await receiver.newPairingSecret()
        pairingCode = PairingCode(id: identity.id, name: identity.name, platform: .current,
                                  hosts: LocalAddresses.ipv4(), port: serverPort == 0 ? Int(PrismConstants.defaultPort) : serverPort,
                                  secret: secret, expires: expires)
        pairingTimer?.invalidate()
        pairingTimer = Timer.scheduledTimer(withTimeInterval: 280, repeats: false) { [weak self] _ in
            Task { @MainActor in
                guard let self, self.pairingCode != nil else { return }
                await self.refreshPairingCode()
            }
        }
    }

    func stopShowingPairingCode() {
        pairingTimer?.invalidate()
        pairingCode = nil
    }

    /// We scanned someone else's QR code.
    func pair(scanned text: String) async throws -> Peer {
        let code = try PairingCode(url: text)
        let peer = try await PeerClient.pair(code: code, localPort: serverPort)
        peers.upsert(peer)
        log(.paired, "已与 \(peer.name) 配对", peer.platform.label)
        return peer
    }

    func unpair(_ peer: Peer) {
        peers.remove(id: peer.id)
        ConfirmedStore.reset(peerId: peer.id)
        if backupOptions.targetPeerId == peer.id { backupOptions.targetPeerId = nil }
    }

    // MARK: transfers

    var backupTarget: Peer? {
        if let id = backupOptions.targetPeerId, let p = peers.peer(id: id) { return p }
        return peers.peers.first { $0.platform == .android } ?? peers.peers.first
    }

    func startBackup() {
        guard let peer = backupTarget else { return }
        engine.start(source: PhotoLibrarySource(options: backupOptions), to: peer, discovery: discovery, peers: peers)
    }

    func send(files: [URL], to peer: Peer) {
        engine.start(source: FileListSource(urls: files), to: peer, discovery: discovery, peers: peers)
    }

    func send(assetIds: [String], to peer: Peer) {
        engine.start(source: PhotoLibrarySource(assetIds: assetIds), to: peer, discovery: discovery, peers: peers)
    }

    /// Forget which photos a peer has so the next backup re-checks everything (the receiver still dedups).
    func resetBackupRecord(for peer: Peer) {
        ConfirmedStore.reset(peerId: peer.id)
        log(.backup, "已重置备份记录", peer.name)
    }

    // MARK: events & history

    private func handle(_ event: ReceiveEvent) async {
        switch event {
        case .paired(let peer):
            peers.upsert(peer)
            justPaired = peer
            log(.paired, "已与 \(peer.name) 配对", peer.platform.label)
            if pairingCode != nil { await refreshPairingCode() }
        case .fileStored:
            await refreshReceived()
        case .sessionEnded(let from, let sent, let skipped, let failed):
            guard sent + failed > 0 else { return }
            log(failed > 0 ? .failed : .received, "收到 \(sent) 个文件",
                "来自 \(from)\(skipped > 0 ? " · 跳过 \(skipped) 个重复" : "")\(failed > 0 ? " · \(failed) 个失败" : "")")
        }
    }

    private func refreshReceived() async {
        received = await receiver.recentEntries()
    }

    private func recordRun(_ engine: TransferEngine) {
        switch engine.phase {
        case .finished:
            let isBackup = engine.title == "相册备份"
            log(isBackup ? .backup : .sent,
                isBackup ? "备份完成：新增 \(engine.sent) 项" : "已发送 \(engine.sent) 个文件",
                "到 \(engine.peerName) · 跳过 \(engine.skipped) 个重复 · \(engine.bytesSent.byteString)\(engine.failed > 0 ? " · \(engine.failed) 个失败" : "")")
            if isBackup { UserDefaults.standard.set(Date(), forKey: "prism.lastBackup") }
        case .failed(let message):
            log(.failed, "\(engine.title)中断", message)
        default:
            break
        }
    }

    var lastBackup: Date? { UserDefaults.standard.object(forKey: "prism.lastBackup") as? Date }

    func log(_ kind: HistoryEvent.Kind, _ title: String, _ detail: String) {
        history.insert(HistoryEvent(date: Date(), kind: kind, title: title, detail: detail), at: 0)
        if history.count > 300 { history.removeLast(history.count - 300) }
        if let data = try? JSONEncoder().encode(history) { UserDefaults.standard.set(data, forKey: "prism.history") }
    }

    private static func loadHistory() -> [HistoryEvent] {
        guard let data = UserDefaults.standard.data(forKey: "prism.history") else { return [] }
        return (try? JSONDecoder().decode([HistoryEvent].self, from: data)) ?? []
    }
}
