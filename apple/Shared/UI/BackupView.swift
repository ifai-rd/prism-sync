import SwiftUI
import Photos

/// Design v2 backup screen: your photos fill the top, a clear-glass status capsule floats over them,
/// settings live in a plain grouped list below (no glass in the content layer).
struct BackupView: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var engine: TransferEngine
    @EnvironmentObject private var peers: PeerStore
    @EnvironmentObject private var discovery: Discovery
    @State private var recent: [PHAsset] = []
    @State private var backedUp: Set<String> = []
    @State private var libraryCount: Int?
    @State private var authorized = true
    @State private var showAlbums = false
    @State private var showPairing = false

    private var isBackupRun: Bool { engine.title == "相册备份" }

    var body: some View {
        List {
            Section {
                header
                    .listRowInsets(EdgeInsets())
                    .listRowBackground(Color.clear)
            }

            if peers.peers.isEmpty {
                Section {
                    Button { showPairing = true } label: {
                        Label("先配对一台设备", systemImage: "qrcode.viewfinder")
                    }
                } footer: {
                    Text("在安卓手机上打开 Prism Sync，点“显示配对二维码”，再用这台设备扫一下。")
                }
            } else {
                Section("备份到") {
                    Picker(selection: Binding(get: { model.backupTarget?.id ?? "" },
                                              set: { model.backupOptions.targetPeerId = $0 })) {
                        ForEach(peers.peers) { peer in
                            Text(peer.name).tag(peer.id)
                        }
                    } label: {
                        HStack(spacing: 12) {
                            if let target = model.backupTarget { PlatformAvatar(platform: target.platform, size: 30) }
                            Text("设备")
                        }
                    }
                }

                Section {
                    Button { showAlbums = true } label: {
                        LabeledContent("相簿", value: model.backupOptions.albumIds.isEmpty ? "整个图库" : "\(model.backupOptions.albumIds.count) 个相簿")
                    }
                    .tint(.primary)
                    Toggle("包含视频", isOn: $model.backupOptions.includeVideos)
                    Picker("原图与编辑版", selection: $model.backupOptions.versions) {
                        ForEach(VersionChoice.allCases) { Text($0.label).tag($0) }
                    }
                } header: {
                    Text("备份范围")
                } footer: {
                    Text("每张照片都用 SHA-256 校验。对方已经有的照片不会重复发送，中断后会从断点继续。")
                }
                .disabled(engine.phase.isActive)

                if isBackupRun, !engine.errors.isEmpty {
                    Section("未能备份 \(engine.errors.count) 项") {
                        ForEach(engine.errors.prefix(8), id: \.self) { Text($0).font(.footnote).foregroundStyle(.secondary) }
                    }
                }
            }
        }
        .navigationTitle("备份")
        #if os(iOS)
        .toolbarTitleDisplayMode(.inlineLarge)
        #endif
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                if engine.phase.isActive && isBackupRun {
                    Button("停止", systemImage: "stop.fill") { engine.cancel() }
                } else {
                    Button("立即备份", systemImage: "arrow.up") { model.startBackup() }
                        .buttonStyle(.glassProminent)
                        .disabled(model.backupTarget == nil)
                }
            }
        }
        .task { await reload() }
        .onChange(of: model.backupOptions) { _, _ in Task { await reload() } }
        .onChange(of: engine.doneUnits) { _, _ in refreshBackedUp() }
        .onChange(of: engine.phase) { _, _ in refreshBackedUp() }
        .sheet(isPresented: $showAlbums) { AlbumPicker(selection: $model.backupOptions.albumIds) }
        .sheet(isPresented: $showPairing) { PairingSheet() }
        .sensoryFeedback(.success, trigger: engine.phase == .finished)
    }

    // MARK: header: photo mosaic + clear glass capsule

    private var header: some View {
        ZStack(alignment: .bottom) {
            mosaic
                .overlay {
                    // ~35% dimming under clear glass, per HIG, plus a soft top fade.
                    LinearGradient(colors: [.black.opacity(0.25), .clear, .clear, .black.opacity(0.45)],
                                   startPoint: .top, endPoint: .bottom)
                }
                .clipShape(.rect(cornerRadius: 28))

            statusCapsule
                .padding(12)
        }
        .frame(height: 340)
        .padding(.top, 4)
    }

    private var mosaic: some View {
        GeometryReader { geo in
            let side = (geo.size.width - 6) / 4
            LazyVGrid(columns: Array(repeating: GridItem(.fixed(side), spacing: 2), count: 4), spacing: 2) {
                ForEach(recent, id: \.localIdentifier) { asset in
                    AssetThumbnail(asset: asset, side: side)
                        .saturation(backedUp.contains(asset.localIdentifier) ? 1 : 0.35)
                        .overlay(alignment: .bottomTrailing) {
                            if backedUp.contains(asset.localIdentifier) {
                                Image(systemName: "checkmark.circle.fill")
                                    .symbolRenderingMode(.palette)
                                    .foregroundStyle(.white, Prism.ok)
                                    .font(.system(size: 15))
                                    .padding(4)
                                    .transition(.scale.combined(with: .opacity))
                            }
                        }
                }
            }
            .animation(.spring(duration: 0.4), value: backedUp)
        }
        .background(Color.secondary.opacity(0.15))
        .overlay {
            if recent.isEmpty {
                ContentUnavailableView(authorized ? "图库里还没有照片" : "需要照片访问权限",
                                       systemImage: "photo.on.rectangle",
                                       description: Text(authorized ? "" : "到“设置 > 隐私 > 照片”里允许 Prism Sync 访问所有照片"))
            }
        }
    }

    private var statusCapsule: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(alignment: .firstTextBaseline) {
                Text(primaryLine)
                    .font(.system(.title2, design: .rounded, weight: .bold))
                    .contentTransition(.numericText())
                Spacer()
                if isBackupRun, engine.phase == .transferring {
                    Text("\(Int64(engine.bytesPerSecond).byteString)/s").font(.footnote.monospacedDigit())
                }
            }
            Text(secondaryLine).font(.footnote).lineLimit(1)
            if isBackupRun && engine.phase.isActive {
                ProgressView(value: engine.fraction).tint(.white)
            }
        }
        .foregroundStyle(.white)
        .padding(.horizontal, 16)
        .padding(.vertical, 12)
        .glassEffect(.clear, in: .rect(cornerRadius: 24))
    }

    private var primaryLine: String {
        if isBackupRun && engine.phase.isActive && engine.totalUnits > 0 {
            return "\(engine.doneUnits.formatted()) / \(engine.totalUnits.formatted())"
        }
        if let count = libraryCount { return "\(count.formatted()) 项" }
        return "相册备份"
    }

    private var secondaryLine: String {
        guard let target = model.backupTarget else { return "还没有配对的设备" }
        if isBackupRun {
            switch engine.phase {
            case .connecting: return "正在连接 \(target.name)…"
            case .preparing: return "正在读取图库…"
            case .transferring: return "正在备份到 \(target.name) · 已传 \(engine.sent) · 跳过 \(engine.skipped)"
            case .finished: return "已完成 · 新增 \(engine.sent) 项 · 跳过 \(engine.skipped) 项重复"
            case .failed(let msg): return msg
            case .idle: break
            }
        }
        let online = discovery.isOnline(target.id) ? "在线" : "离线"
        if let last = model.lastBackup { return "\(target.name) · \(online) · 上次备份 \(last.relative)" }
        return "\(target.name) · \(online) · 还没有备份过"
    }

    // MARK: data

    private func reload() async {
        let status = PHPhotoLibrary.authorizationStatus(for: .readWrite)
        if status == .notDetermined { authorized = await PhotoLibrarySource.requestAccess() }
        else { authorized = status == .authorized || status == .limited }
        guard authorized else { return }
        let options = model.backupOptions
        recent = PhotoLibrarySource.recentAssets(limit: 24)
        libraryCount = await Task.detached { PhotoLibrarySource.count(options: options) }.value
        refreshBackedUp()
    }

    private func refreshBackedUp() {
        guard let target = model.backupTarget else { backedUp = []; return }
        let confirmed = ConfirmedStore(peerId: target.id).hashes
        let versions = model.backupOptions.versions
        backedUp = Set(recent.filter { PhotoLibrarySource.isBackedUp($0, versions: versions, confirmed: confirmed) }.map(\.localIdentifier))
    }
}

/// Square thumbnail from PhotoKit.
struct AssetThumbnail: View {
    let asset: PHAsset
    let side: CGFloat
    @State private var image: Image?
    @Environment(\.displayScale) private var scale

    var body: some View {
        ZStack {
            Color.secondary.opacity(0.12)
            image?.resizable().scaledToFill()
        }
        .frame(width: side, height: side)
        .clipped()
        .task(id: asset.localIdentifier) {
            let options = PHImageRequestOptions()
            options.deliveryMode = .opportunistic
            options.isNetworkAccessAllowed = true
            let target = CGSize(width: side * scale, height: side * scale)
            PHImageManager.default().requestImage(for: asset, targetSize: target, contentMode: .aspectFill, options: options) { img, _ in
                guard let img else { return }
                #if os(iOS)
                image = Image(uiImage: img)
                #else
                image = Image(nsImage: img)
                #endif
            }
        }
    }
}

struct AlbumPicker: View {
    @Binding var selection: [String]
    @Environment(\.dismiss) private var dismiss
    @State private var albums: [(id: String, title: String, count: Int)] = []

    var body: some View {
        NavigationStack {
            List {
                Section {
                    Button { selection = [] } label: {
                        HStack { Text("整个图库"); Spacer(); if selection.isEmpty { Image(systemName: "checkmark").foregroundStyle(Prism.tint) } }
                    }
                }
                Section("相簿") {
                    ForEach(albums, id: \.id) { album in
                        Button {
                            if let i = selection.firstIndex(of: album.id) { selection.remove(at: i) } else { selection.append(album.id) }
                        } label: {
                            HStack {
                                Text(album.title)
                                Spacer()
                                Text("\(album.count)").foregroundStyle(.secondary)
                                if selection.contains(album.id) { Image(systemName: "checkmark").foregroundStyle(Prism.tint) }
                            }
                        }
                    }
                }
            }
            .tint(.primary)
            .navigationTitle("选择相簿")
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("完成") { dismiss() } } }
            .task {
                _ = await PhotoLibrarySource.requestAccess()
                albums = PhotoLibrarySource.albums()
            }
        }
        #if os(macOS)
        .frame(minWidth: 380, minHeight: 460)
        #endif
    }
}
