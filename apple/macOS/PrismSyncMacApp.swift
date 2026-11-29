import SwiftUI

@main
struct PrismSyncMacApp: App {
    @StateObject private var model = AppModel()

    var body: some Scene {
        Window("Prism Sync", id: "main") {
            MacRootView()
                .environmentObject(model)
                .environmentObject(model.peers)
                .environmentObject(model.discovery)
                .environmentObject(model.engine)
                .environmentObject(model.folders)
                .tint(Prism.tint)
                .frame(minWidth: 820, minHeight: 560)
                .onAppear { model.start() }
        }
        .windowToolbarStyle(.unified)

        // Menu bar status, like Resilio's tray icon.
        MenuBarExtra {
            MenuBarContent()
                .environmentObject(model)
                .environmentObject(model.peers)
                .environmentObject(model.discovery)
                .environmentObject(model.engine)
                .environmentObject(model.folders)
        } label: {
            Image(systemName: model.engine.phase.isActive ? "arrow.triangle.2.circlepath.circle.fill" : "arrow.triangle.2.circlepath.circle")
        }
        .menuBarExtraStyle(.window)
    }
}

enum MacSection: Hashable { case backup, folders, devices, transfers }

/// Sidebar is Liquid Glass automatically on macOS 26; detail panes use plain content surfaces.
struct MacRootView: View {
    @EnvironmentObject private var peers: PeerStore
    @EnvironmentObject private var discovery: Discovery
    @State private var section: MacSection? = .folders

    var body: some View {
        NavigationSplitView {
            List(selection: $section) {
                Section("Prism Sync") {
                    Label("文件夹", systemImage: "folder").tag(MacSection.folders)
                    Label("相册备份", systemImage: "photo.on.rectangle.angled").tag(MacSection.backup)
                    Label("传输", systemImage: "arrow.up.arrow.down").tag(MacSection.transfers)
                    Label("设备", systemImage: "dot.radiowaves.left.and.right").tag(MacSection.devices)
                }
                Section("设备") {
                    ForEach(peers.peers) { peer in
                        HStack {
                            StatusDot(online: discovery.isOnline(peer.id))
                            Text(peer.name)
                        }
                    }
                }
            }
            .navigationSplitViewColumnWidth(min: 200, ideal: 220)
        } detail: {
            NavigationStack {
                switch section ?? .folders {
                case .backup: BackupView()
                case .folders: FoldersView()
                case .devices: DevicesView()
                case .transfers: TransfersView()
                }
            }
        }
    }
}

struct MenuBarContent: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var engine: TransferEngine
    @EnvironmentObject private var peers: PeerStore
    @EnvironmentObject private var discovery: Discovery
    @Environment(\.openWindow) private var openWindow

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text("Prism Sync").font(.headline)
                Spacer()
                StatusDot(online: model.serverReady)
            }
            if engine.phase.isActive {
                TransferAccessory()
            } else if let last = model.history.first {
                Text("\(last.title) · \(last.date.relative)").font(.footnote).foregroundStyle(.secondary)
            }
            Divider()
            ForEach(peers.peers) { peer in
                HStack {
                    PlatformAvatar(platform: peer.platform, size: 24, dimmed: !discovery.isOnline(peer.id))
                    Text(peer.name)
                    Spacer()
                    StatusDot(online: discovery.isOnline(peer.id))
                }
            }
            if peers.peers.isEmpty { Text("还没有配对的设备").foregroundStyle(.secondary) }
            Divider()
            HStack {
                Button("打开主窗口") { openWindow(id: "main"); NSApp.activate() }
                Spacer()
                Button("退出") { NSApp.terminate(nil) }
            }
        }
        .padding(14)
        .frame(width: 300)
    }
}
