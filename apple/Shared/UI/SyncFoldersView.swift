import SwiftUI

enum FolderPick: Equatable {
    case new
    case accept(FolderInvite)
}

/// Invites and synced folders, shown at the top of the Folders list.
struct SyncFolderSections: View {
    @EnvironmentObject private var folders: FolderSync
    @EnvironmentObject private var peers: PeerStore
    @Binding var opened: SyncFolder?
    @Binding var picking: FolderPick?

    var body: some View {
        if !folders.invites.isEmpty {
            Section("邀请") {
                ForEach(folders.invites) { invite in
                    HStack(spacing: 12) {
                        IconTile(symbol: "folder.badge.plus", color: Prism.tint, size: 34)
                        VStack(alignment: .leading, spacing: 2) {
                            Text("「\(invite.label)」").font(.body.weight(.medium))
                            Text("\(invite.peerName) 邀请你\(invite.mode.label)").font(.footnote).foregroundStyle(.secondary)
                        }
                        Spacer()
                        Button("忽略") { folders.dismiss(invite) }.buttonStyle(.borderless)
                        Button("接受") { picking = .accept(invite) }.buttonStyle(.glassProminent)
                    }
                }
            }
        }

        Section {
            if folders.folders.isEmpty {
                Button { picking = .new } label: {
                    HStack(spacing: 12) {
                        IconTile(symbol: "plus", color: Prism.tint, size: 34)
                        VStack(alignment: .leading, spacing: 2) {
                            Text("新建同步文件夹").font(.body.weight(.medium)).foregroundStyle(.primary)
                            Text("选一个文件夹，再邀请其他设备。新增、修改和删除都会保持一致。")
                                .font(.footnote).foregroundStyle(.secondary)
                        }
                    }
                }
            }
            ForEach(folders.folders) { folder in
                Button { opened = folder } label: { FolderRow(folder: folder) }
                    .buttonStyle(.plain)
            }
        } header: {
            Text("同步文件夹")
        } footer: {
            #if os(iOS)
            if !folders.folders.isEmpty { Text("iPhone 上只在 App 打开时同步；Mac 和 Android 会在后台持续同步。") }
            #endif
        }
    }
}

private struct FolderRow: View {
    @EnvironmentObject private var folders: FolderSync
    @EnvironmentObject private var peers: PeerStore
    let folder: SyncFolder

    var body: some View {
        let st = folders.status[folder.id] ?? FolderStatus()
        HStack(spacing: 12) {
            IconTile(symbol: "folder.fill", color: folder.paused ? .gray : Prism.tint, size: 34)
            VStack(alignment: .leading, spacing: 2) {
                Text(folder.label).font(.body.weight(.medium))
                Text(subtitle(st)).font(.footnote).foregroundStyle(.secondary).lineLimit(2)
            }
            Spacer()
            badge(st)
        }
        .contentShape(Rectangle())
    }

    private func subtitle(_ st: FolderStatus) -> String {
        let names = folder.peers.compactMap { peers.peer(id: $0)?.name }
        let who = names.isEmpty ? "还没有邀请设备" : "与 " + names.joined(separator: "、")
        return who + " · " + folderStatusText(folder, st)
    }

    @ViewBuilder private func badge(_ st: FolderStatus) -> some View {
        if folder.paused {
            Image(systemName: "pause.circle").foregroundStyle(.secondary)
        } else {
            switch st.phase {
            case .scanning, .syncing: ProgressView().controlSize(.small)
            case .error: Image(systemName: "exclamationmark.triangle.fill").foregroundStyle(.orange)
            case .idle:
                if st.lastSync != nil && st.pendingPeers.isEmpty {
                    Image(systemName: "checkmark.circle.fill").foregroundStyle(Prism.ok)
                }
            }
        }
    }
}

func folderStatusText(_ folder: SyncFolder, _ st: FolderStatus) -> String {
    if folder.paused { return "已暂停" }
    switch st.phase {
    case .error: return st.message ?? "同步出错"
    case .scanning: return "正在检查改动…"
    case .syncing: return "正在同步" + (st.current.map { " · " + ($0 as NSString).lastPathComponent } ?? "")
    case .idle:
        guard let last = st.lastSync else { return folder.mode.label }
        return "\(st.files) 个文件 · \(st.bytes.byteString) · \(last.relative)同步"
    }
}

/// Mode, members and controls for one synced folder.
struct FolderDetailSheet: View {
    @EnvironmentObject private var folders: FolderSync
    @EnvironmentObject private var peers: PeerStore
    @EnvironmentObject private var discovery: Discovery
    @Environment(\.dismiss) private var dismiss
    let folderId: String
    @State private var sharing: String?
    @State private var error: String?
    @State private var confirmRemove = false

    var body: some View {
        NavigationStack {
            if let folder = folders.folders.first(where: { $0.id == folderId }) {
                content(folder)
            } else {
                ContentUnavailableView("文件夹已移除", systemImage: "folder")
            }
        }
        #if os(macOS)
        .frame(minWidth: 440, minHeight: 520)
        #endif
    }

    private func content(_ folder: SyncFolder) -> some View {
        let st = folders.status[folder.id] ?? FolderStatus()
        return List {
            Section {
                HStack(spacing: 14) {
                    IconTile(symbol: "folder.fill", color: Prism.tint, size: 52)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(folder.label).font(.title2.bold())
                        Text(folderStatusText(folder, st)).font(.subheadline).foregroundStyle(.secondary)
                    }
                }
                .padding(.vertical, 4)
            }

            Section {
                Picker("模式", selection: Binding(get: { folder.mode }, set: { folders.setMode(folder.id, $0) })) {
                    ForEach([FolderMode.sendreceive, .sendonly, .receiveonly], id: \.self) { Text($0.label).tag($0) }
                }
                .pickerStyle(.segmented)
            } footer: {
                switch folder.mode {
                case .sendreceive: Text("两边的新增、修改和删除都会同步。两边同时改了同一个文件时会保留两份。")
                case .sendonly: Text("只把这台设备的改动发出去，不接收别人的改动。")
                case .receiveonly: Text("只接收别人的改动。这里的本地修改会在下次有新版本时被覆盖。")
                }
            }

            Section("设备") {
                if peers.peers.isEmpty {
                    Text("还没有配对的设备。先在“设备”页扫码配对。").foregroundStyle(.secondary)
                }
                ForEach(peers.peers) { peer in
                    let member = folder.peers.contains(peer.id)
                    let online = discovery.isOnline(peer.id)
                    HStack(spacing: 12) {
                        PlatformAvatar(platform: peer.platform, size: 36)
                            .opacity(online ? 1 : 0.5)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(peer.name).font(.body.weight(.medium))
                            Text(member ? (st.pendingPeers.contains(peer.id) ? "已加入 · 离线" : "已加入 · \(online ? "在线" : "离线")")
                                        : "\(peer.platform.label) · \(online ? "在线" : "离线")")
                                .font(.footnote).foregroundStyle(.secondary)
                        }
                        Spacer()
                        if member {
                            Image(systemName: "checkmark.circle.fill").foregroundStyle(Prism.ok)
                        } else if sharing == peer.id {
                            ProgressView().controlSize(.small)
                        } else {
                            Button("邀请") { invite(folder, peer) }
                                .buttonStyle(.bordered)
                                .disabled(!online)
                        }
                    }
                }
                if let error { Text(error).font(.footnote).foregroundStyle(.orange) }
            }

            Section {
                Button("立即同步", systemImage: "arrow.triangle.2.circlepath") { folders.syncNow(folder.id) }
                    .disabled(folder.paused)
                Button(folder.paused ? "继续同步" : "暂停同步", systemImage: folder.paused ? "play.fill" : "pause.fill") {
                    folders.setPaused(folder.id, !folder.paused)
                }
                Button("停止同步此文件夹", systemImage: "xmark.circle", role: .destructive) { confirmRemove = true }
            } footer: {
                Text("停止同步不会删除任何文件。被同步替换或删除的文件会先放进文件夹里的 .prism-trash，保留 30 天。")
            }
        }
        .navigationTitle("同步文件夹")
        #if os(iOS)
        .navigationBarTitleDisplayMode(.inline)
        #endif
        .toolbar {
            ToolbarItem(placement: .confirmationAction) { Button("完成") { dismiss() } }
        }
        .confirmationDialog("停止同步「\(folder.label)」？", isPresented: $confirmRemove, titleVisibility: .visible) {
            Button("停止同步", role: .destructive) {
                Task { await folders.remove(folder); dismiss() }
            }
        } message: {
            Text("文件会留在原处，其他设备上的副本也不受影响。")
        }
    }

    private func invite(_ folder: SyncFolder, _ peer: Peer) {
        sharing = peer.id
        error = nil
        Task {
            do { try await folders.share(folder, with: peer) } catch { self.error = error.localizedDescription }
            sharing = nil
        }
    }
}
