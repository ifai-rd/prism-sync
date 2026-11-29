import SwiftUI

@main
struct PrismSyncApp: App {
    @StateObject private var model = AppModel()
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            RootView()
                .environmentObject(model)
                .environmentObject(model.peers)
                .environmentObject(model.discovery)
                .environmentObject(model.engine)
                .environmentObject(model.folders)
                .tint(Prism.tint)
                .onAppear { model.start() }
                // The pairing QR is a prismsync://pair URL, so scanning it with the system Camera opens us here.
                .onOpenURL { url in
                    guard url.scheme == "prismsync", url.host == "pair" else { return }
                    Task {
                        do { _ = try await model.pair(scanned: url.absoluteString) }
                        catch { model.log(.failed, "配对失败", error.localizedDescription) }
                    }
                }
        }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active { model.resume() }
        }
    }
}

enum AppTab: Hashable { case backup, folders, devices, transfers }

/// Native iOS 26 tab bar: it renders as a floating Liquid Glass capsule automatically.
struct RootView: View {
    @EnvironmentObject private var engine: TransferEngine
    @State private var tab: AppTab = .backup

    var body: some View {
        TabView(selection: $tab) {
            Tab("备份", systemImage: "photo.on.rectangle.angled", value: AppTab.backup) {
                NavigationStack { BackupView() }
            }
            Tab("文件夹", systemImage: "folder", value: AppTab.folders) {
                NavigationStack { FoldersView() }
            }
            Tab("设备", systemImage: "dot.radiowaves.left.and.right", value: AppTab.devices) {
                NavigationStack { DevicesView() }
            }
            Tab("传输", systemImage: "arrow.up.arrow.down", value: AppTab.transfers) {
                NavigationStack { TransfersView() }
            }
            .badge(engine.phase.isActive ? Text("\(Int(engine.fraction * 100))%") : nil)
        }
        .tabBarMinimizeBehavior(.onScrollDown)
    }
}
