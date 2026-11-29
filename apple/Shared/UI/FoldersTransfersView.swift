import SwiftUI
import UniformTypeIdentifiers

/// Folders (Resilio-style): camera backup is a send-only folder; received files are grouped per sender.
struct FoldersView: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var engine: TransferEngine
    @EnvironmentObject private var peers: PeerStore
    @State private var sendTarget: Peer?
    @State private var choosingPeer = false
    @State private var openedFolder: SyncFolder?
    @State private var picking: FolderPick?
    @EnvironmentObject private var folders: FolderSync

    private var receivedGroups: [(key: String, items: [ReceivedEntry])] {
        Dictionary(grouping: model.received, by: \.from).map { ($0.key, $0.value) }.sorted { $0.key < $1.key }
    }

    var body: some View {
        List {
            SyncFolderSections(opened: $openedFolder, picking: $picking)

            Section {
                HStack(spacing: 12) {
                    IconTile(symbol: "photo.stack.fill", color: .orange, size: 34)
                    VStack(alignment: .leading, spacing: 2) {
                        Text("相机胶卷").font(.body.weight(.medium))
                        Text("仅发送 · \(model.backupTarget?.name ?? "未选择设备")").font(.footnote).foregroundStyle(.secondary)
                        if engine.title == "相册备份" && engine.phase.isActive {
                            ProgressView(value: engine.fraction).tint(Prism.tint)
                        }
                    }
                    Spacer()
                    Text(cameraStatus).font(.footnote).foregroundStyle(.secondary)
                }
            } header: {
                Text("发送")
            }

            Section {
                if receivedGroups.isEmpty {
                    Text("收到的文件会按发送设备自动归到这里。").foregroundStyle(.secondary)
                } else {
                    ForEach(receivedGroups, id: \.key) { group in
                        HStack(spacing: 12) {
                            IconTile(symbol: "tray.and.arrow.down.fill", color: .teal, size: 34)
                            VStack(alignment: .leading, spacing: 2) {
                                Text(group.key).font(.body.weight(.medium))
                                Text("仅接收 · \(group.items.count) 项 · \(group.items.reduce(0) { $0 + $1.size }.byteString)")
                                    .font(.footnote).foregroundStyle(.secondary)
                            }
                            Spacer()
                            if let last = group.items.map(\.storedAt).max() {
                                Text(last.relative).font(.footnote).foregroundStyle(.secondary)
                            }
                        }
                    }
                }
            } header: {
                Text("接收")
            } footer: {
                #if os(iOS)
                Text("照片和视频存入“照片”App 的 Prism Sync 相簿，其他文件在“文件”App 的 Prism Sync 目录里。")
                #else
                Text("收到的文件保存在“下载 / Prism Sync”里。")
                #endif
            }

        }
        .navigationTitle("文件夹")
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                Menu {
                    Button("新建同步文件夹", systemImage: "arrow.triangle.2.circlepath") { picking = .new }
                    if !peers.peers.isEmpty {
                        Section("发送文件到") {
                            ForEach(peers.peers) { peer in
                                Button(peer.name, systemImage: peer.platform.symbol) { sendTarget = peer }
                            }
                        }
                    }
                } label: {
                    Label("添加", systemImage: "plus")
                }
            }
        }
        .sheet(item: $sendTarget) { SendSheet(peer: $0) }
        .sheet(item: $openedFolder) { FolderDetailSheet(folderId: $0.id) }
        // `picking` is cleared here, not in the binding: the binding's setter can run before
        // onCompletion, which then found no pending pick and silently dropped the chosen folder.
        .fileImporter(isPresented: Binding(get: { picking != nil }, set: { _ in }),
                      allowedContentTypes: [.folder], allowsMultipleSelection: false,
                      onCompletion: { result in
            let pick = picking
            picking = nil
            guard let pick else { return }
            switch result {
            case .failure(let error):
                model.log(.failed, "没能打开文件夹", error.localizedDescription)
            case .success(let urls):
                guard let url = urls.first else { return }
                switch pick {
                case .new:
                    do { openedFolder = try folders.create(url: url) }
                    catch { model.log(.failed, "没能添加同步文件夹", error.localizedDescription) }
                case .accept(let invite):
                    Task {
                        do { try await folders.accept(invite, url: url) }
                        catch { model.log(.failed, "没能接受「\(invite.label)」", error.localizedDescription) }
                    }
                }
            }
        }, onCancellation: { picking = nil })
    }

    private var cameraStatus: String {
        if engine.title == "相册备份" && engine.phase.isActive { return "\(Int(engine.fraction * 100))%" }
        if let last = model.lastBackup { return last.relative }
        return "未备份"
    }
}

/// Transfers: what's moving now, then a Resilio-style history feed.
struct TransfersView: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var engine: TransferEngine

    var body: some View {
        List {
            if engine.phase != .idle {
                Section("当前") {
                    VStack(alignment: .leading, spacing: 6) {
                        HStack {
                            Text("\(engine.title) → \(engine.peerName)").font(.body.weight(.medium))
                            Spacer()
                            if engine.phase.isActive {
                                Button("停止", role: .cancel) { engine.cancel() }.buttonStyle(.bordered)
                            }
                        }
                        Text(statusLine).font(.footnote).foregroundStyle(.secondary).lineLimit(2)
                        if engine.phase.isActive { ProgressView(value: engine.fraction).tint(Prism.tint) }
                    }
                    .padding(.vertical, 4)
                    ForEach(engine.errors.prefix(5), id: \.self) { Text($0).font(.footnote).foregroundStyle(.orange) }
                }
            }

            Section("历史") {
                if model.history.isEmpty {
                    Text("发送和接收的记录会出现在这里").foregroundStyle(.secondary)
                }
                ForEach(model.history) { event in
                    HStack(spacing: 12) {
                        IconTile(symbol: symbol(event.kind), color: color(event.kind))
                        VStack(alignment: .leading, spacing: 2) {
                            Text(event.title).font(.body.weight(.medium))
                            Text("\(event.detail) · \(event.date.relative)").font(.footnote).foregroundStyle(.secondary)
                        }
                    }
                }
            }
        }
        .navigationTitle("传输")
    }

    private var statusLine: String {
        switch engine.phase {
        case .connecting: return "正在连接…"
        case .preparing: return "正在读取并计算校验值…"
        case .transferring:
            return "\(engine.doneUnits)/\(engine.totalUnits) · \(Int64(engine.bytesPerSecond).byteString)/s · \(engine.currentName)"
        case .finished: return "完成：发送 \(engine.sent)，跳过 \(engine.skipped) 个重复，\(engine.bytesSent.byteString)"
        case .failed(let m): return m
        case .idle: return ""
        }
    }

    private func symbol(_ k: HistoryEvent.Kind) -> String {
        switch k {
        case .sent: return "paperplane.fill"
        case .received: return "tray.and.arrow.down.fill"
        case .backup: return "checkmark"
        case .paired: return "qrcode"
        case .failed: return "exclamationmark"
        case .folder: return "arrow.triangle.2.circlepath"
        case .conflict: return "doc.on.doc.fill"
        }
    }

    private func color(_ k: HistoryEvent.Kind) -> Color {
        switch k {
        case .sent: return Prism.tint
        case .received: return .teal
        case .backup: return Prism.ok
        case .paired: return .indigo
        case .failed: return .orange
        case .folder: return Prism.tint
        case .conflict: return .orange
        }
    }
}

/// Compact progress shown in the tab bar's bottom accessory (iOS 26) / menu bar (macOS).
struct TransferAccessory: View {
    @EnvironmentObject private var engine: TransferEngine

    var body: some View {
        HStack(spacing: 10) {
            ZStack {
                Circle().stroke(.secondary.opacity(0.25), lineWidth: 3)
                Circle().trim(from: 0, to: engine.fraction).stroke(Prism.tint, style: StrokeStyle(lineWidth: 3, lineCap: .round))
                    .rotationEffect(.degrees(-90))
            }
            .frame(width: 22, height: 22)
            VStack(alignment: .leading, spacing: 0) {
                Text("\(engine.title) → \(engine.peerName)").font(.subheadline.weight(.semibold)).lineLimit(1)
                Text("\(engine.doneUnits)/\(engine.totalUnits) · \(Int64(engine.bytesPerSecond).byteString)/s")
                    .font(.caption).foregroundStyle(.secondary).monospacedDigit()
            }
            Spacer()
            Button { engine.cancel() } label: { Image(systemName: "stop.fill") }
                .buttonStyle(.plain)
                .accessibilityLabel("停止")
        }
        .padding(.horizontal, 16)
    }
}
