import SwiftUI
import PhotosUI
import UniformTypeIdentifiers

/// Devices: AirDrop-style radar on top, a plain list below. Glass only in the toolbar.
struct DevicesView: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var peers: PeerStore
    @EnvironmentObject private var discovery: Discovery
    @State private var showPairing = false
    @State private var sendTarget: Peer?
    @State private var confirmUnpair: Peer?

    private var unpairedNearby: [NearbyDevice] {
        discovery.nearby.filter { d in !peers.peers.contains { $0.id == d.id } }
    }

    var body: some View {
        List {
            Section {
                RadarView(me: model.deviceName,
                          devices: peers.peers.map { RadarView.Dot(id: $0.id, name: $0.name, platform: $0.platform, online: discovery.isOnline($0.id)) }
                            + unpairedNearby.map { RadarView.Dot(id: $0.id, name: $0.name, platform: $0.platform, online: true, unpaired: true) },
                          onTap: { id in if let p = peers.peer(id: id) { sendTarget = p } else { showPairing = true } })
                    .frame(height: 300)
                    .listRowInsets(EdgeInsets())
                    .listRowBackground(Color.clear)
            }

            Section {
                Button { showPairing = true } label: {
                    Label { Text("扫码配对新设备") } icon: { IconTile(symbol: "qrcode.viewfinder", color: Prism.tint) }
                }
                .tint(.primary)
            } footer: {
                Text("两台设备需在同一 Wi-Fi 下。点雷达上的设备可以直接发送文件。")
            }

            if !peers.peers.isEmpty {
                Section("已配对") {
                    ForEach(peers.peers) { peer in
                        let online = discovery.isOnline(peer.id)
                        HStack(spacing: 12) {
                            PlatformAvatar(platform: peer.platform, size: 36, dimmed: !online)
                            VStack(alignment: .leading, spacing: 2) {
                                Text(peer.name).font(.body.weight(.medium))
                                Text("\(peer.platform.label) · \(online ? (peer.lastHost ?? "在线") : "离线")")
                                    .font(.footnote).foregroundStyle(.secondary)
                            }
                            Spacer()
                            StatusDot(online: online)
                        }
                        .contentShape(.rect)
                        .onTapGesture { sendTarget = peer }
                        .contextMenu {
                            Button("发送文件或照片", systemImage: "paperplane") { sendTarget = peer }
                            Button("设为备份目标", systemImage: "photo.stack") { model.backupOptions.targetPeerId = peer.id }
                            Button("重置备份记录", systemImage: "arrow.counterclockwise") { model.resetBackupRecord(for: peer) }
                            Button("取消配对", systemImage: "trash", role: .destructive) { confirmUnpair = peer }
                        }
                        .swipeActions {
                            Button("取消配对", role: .destructive) { confirmUnpair = peer }
                        }
                    }
                }
            }

            Section("这台设备") {
                LabeledContent("名称") {
                    TextField("名称", text: $model.deviceName).multilineTextAlignment(.trailing)
                }
                LabeledContent("接收服务", value: model.serverReady ? "运行中 · 端口 \(model.serverPort)" : "未启动")
            }
        }
        .navigationTitle("设备")
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                Button("配对", systemImage: "qrcode.viewfinder") { showPairing = true }
            }
        }
        .sheet(isPresented: $showPairing) { PairingSheet() }
        .sheet(item: $sendTarget) { SendSheet(peer: $0) }
        .confirmationDialog("取消与 \(confirmUnpair?.name ?? "") 的配对？", isPresented: Binding(get: { confirmUnpair != nil }, set: { if !$0 { confirmUnpair = nil } }),
                            titleVisibility: .visible) {
            Button("取消配对", role: .destructive) { if let p = confirmUnpair { model.unpair(p) } }
        } message: {
            Text("已经传过去的文件不会被删除。之后需要重新扫码才能再次传输。")
        }
    }
}

/// AirDrop-like radar: you in the middle, devices on rings around you.
struct RadarView: View {
    struct Dot: Identifiable {
        let id: String
        let name: String
        let platform: Platform
        let online: Bool
        var unpaired = false
    }

    let me: String
    let devices: [Dot]
    let onTap: (String) -> Void
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var pulse = false

    var body: some View {
        GeometryReader { geo in
            let center = CGPoint(x: geo.size.width / 2, y: geo.size.height / 2)
            let radius = min(geo.size.width, geo.size.height) * 0.38
            ZStack {
                rings(center: center, radius: radius)
                meBadge.position(center)

                ForEach(Array(devices.prefix(6).enumerated()), id: \.element.id) { index, dot in
                    dotView(dot)
                        .position(dotPosition(index: index, center: center, radius: radius))
                        .onTapGesture { onTap(dot.id) }
                }
            }
        }
        .onAppear {
            guard !reduceMotion else { return }
            withAnimation(.easeOut(duration: 2.4).repeatForever(autoreverses: false)) { pulse = true }
        }
        .overlay(alignment: .bottom) {
            if devices.isEmpty {
                Text("附近还没有设备").font(.footnote).foregroundStyle(.secondary).padding(.bottom, 6)
            }
        }
    }

    private func rings(center: CGPoint, radius: CGFloat) -> some View {
        ZStack {
            ForEach([1.15, 0.8, 0.45], id: \.self) { (f: CGFloat) in
                Circle()
                    .stroke(Prism.tint.opacity(0.16), lineWidth: 1)
                    .frame(width: radius * 2 * f, height: radius * 2 * f)
                    .position(center)
            }
            let pulseSize: CGFloat = pulse ? radius * 2.3 : 70
            Circle()
                .stroke(Prism.tint.opacity(pulse ? 0 : 0.35), lineWidth: 2)
                .frame(width: pulseSize, height: pulseSize)
                .position(center)
        }
    }

    private var meBadge: some View {
        let gradient = LinearGradient(colors: [Color(red: 0.35, green: 0.78, blue: 0.98), Prism.tint],
                                      startPoint: .topLeading, endPoint: .bottomTrailing)
        return Text("我")
            .font(.title3.bold())
            .foregroundStyle(.white)
            .frame(width: 68, height: 68)
            .background(gradient, in: .circle)
            .shadow(color: Prism.tint.opacity(0.35), radius: 12, y: 6)
    }

    private func dotView(_ dot: Dot) -> some View {
        let label: String = dot.unpaired ? "\(dot.name)（未配对）" : dot.name
        let style: HierarchicalShapeStyle = dot.online ? .primary : .secondary
        return VStack(spacing: 4) {
            PlatformAvatar(platform: dot.platform, size: 52, dimmed: !dot.online)
            Text(label)
                .font(.caption.weight(.medium))
                .lineLimit(1)
                .frame(maxWidth: 110)
                .foregroundStyle(style)
        }
    }

    private func dotPosition(index: Int, center: CGPoint, radius: CGFloat) -> CGPoint {
        let count = Double(min(devices.count, 6))
        let degrees: Double = -150.0 + Double(index) * (300.0 / max(count, 1))
        let angle: Double = degrees * .pi / 180
        return CGPoint(x: center.x + radius * CGFloat(cos(angle)), y: center.y + radius * CGFloat(sin(angle)))
    }
}

/// Shows this device's QR code, and on iOS offers the camera to scan the other device's code.
struct PairingSheet: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.dismiss) private var dismiss
    @State private var mode: Mode = Platform.current == .macos ? .show : .scan
    @State private var error: String?
    @State private var busy = false

    enum Mode { case scan, show }

    var body: some View {
        NavigationStack {
            VStack(spacing: 18) {
                #if os(iOS)
                Picker("", selection: $mode) {
                    Text("扫对方的码").tag(Mode.scan)
                    Text("显示我的码").tag(Mode.show)
                }
                .pickerStyle(.segmented)
                #endif

                if mode == .show { showCode } else { scanCode }

                if let error {
                    Label(error, systemImage: "exclamationmark.triangle.fill")
                        .font(.footnote).foregroundStyle(.orange)
                }
                Spacer(minLength: 0)
            }
            .padding()
            .navigationTitle("配对设备")
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("关闭", systemImage: "xmark") { dismiss() } } }
            .onChange(of: model.justPaired) { _, peer in if peer != nil { dismiss() } }
            .onDisappear { model.stopShowingPairingCode() }
        }
        .presentationDetents([.large])
        #if os(macOS)
        .frame(minWidth: 420, minHeight: 520)
        #endif
    }

    private var showCode: some View {
        VStack(spacing: 12) {
            if let code = model.pairingCode {
                QRCodeView(text: code.url)
                    .frame(width: 260, height: 260)
                    .shadow(color: .black.opacity(0.08), radius: 20, y: 8)
                Text("用另一台设备的 Prism Sync 扫这个码").font(.headline)
                TimelineView(.periodic(from: .now, by: 1)) { ctx in
                    let left = max(0, code.expires - Int(ctx.date.timeIntervalSince1970))
                    Text("一次性密钥 · \(left / 60):\(String(format: "%02d", left % 60)) 后自动刷新")
                        .font(.footnote).foregroundStyle(.secondary).monospacedDigit()
                }
                if code.hosts.isEmpty {
                    Text("没有检测到 Wi-Fi 地址，请确认已连接 Wi-Fi").font(.footnote).foregroundStyle(.orange)
                }
            } else {
                ProgressView().frame(width: 260, height: 260)
            }
        }
        .padding(.top, 12)
        .task { await model.refreshPairingCode() }
    }

    @ViewBuilder
    private var scanCode: some View {
        #if os(iOS)
        ZStack {
            if busy {
                ProgressView("正在配对…")
            } else if !QRScannerView.available {
                ContentUnavailableView("无法使用摄像头", systemImage: "camera.fill",
                    description: Text("可以切到“显示我的码”让对方扫，或者用系统相机扫对方的码，也能直接配对。"))
            } else {
                QRScannerView { text in
                    guard !busy else { return }
                    busy = true
                    Task {
                        do {
                            _ = try await model.pair(scanned: text)
                            dismiss()
                        } catch {
                            self.error = error.localizedDescription
                            busy = false
                        }
                    }
                }
            }
        }
        .frame(maxWidth: .infinity)
        .frame(height: 400)
        .clipShape(.rect(cornerRadius: 28))
        if QRScannerView.available {
            Text("对准另一台设备上 Prism Sync 显示的二维码").font(.footnote).foregroundStyle(.secondary)
        }
        #else
        EmptyView()
        #endif
    }
}

/// Pick photos or files and send them to one peer.
struct SendSheet: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var engine: TransferEngine
    @Environment(\.dismiss) private var dismiss
    let peer: Peer
    @State private var photoItems: [PhotosPickerItem] = []
    @State private var importing = false

    var body: some View {
        NavigationStack {
            List {
                Section {
                    HStack(spacing: 14) {
                        PlatformAvatar(platform: peer.platform, size: 52)
                        VStack(alignment: .leading) {
                            Text("发送到").font(.subheadline).foregroundStyle(.secondary)
                            Text(peer.name).font(.title2.bold())
                        }
                    }
                    .padding(.vertical, 4)
                }
                Section {
                    PhotosPicker(selection: $photoItems, matching: .any(of: [.images, .videos, .livePhotos]), photoLibrary: .shared()) {
                        Label { Text("选择照片和视频") } icon: { IconTile(symbol: "photo.on.rectangle", color: .orange) }
                    }
                    Button { importing = true } label: {
                        Label { Text("选择文件或文件夹") } icon: { IconTile(symbol: "folder.fill", color: Prism.tint) }
                    }
                } footer: {
                    Text("每个文件都会用 SHA-256 校验，对方已有的文件会自动跳过。")
                }
                .tint(.primary)
            }
            .navigationTitle("发送")
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("关闭", systemImage: "xmark") { dismiss() } } }
            .onChange(of: photoItems) { _, items in
                let ids = items.compactMap(\.itemIdentifier)
                guard !ids.isEmpty else { return }
                model.send(assetIds: ids, to: peer)
                dismiss()
            }
            .fileImporter(isPresented: $importing, allowedContentTypes: [.item, .folder], allowsMultipleSelection: true) { result in
                if case .success(let urls) = result, !urls.isEmpty {
                    model.send(files: urls, to: peer)
                    dismiss()
                }
            }
            .disabled(engine.phase.isActive)
        }
        .presentationDetents([.medium, .large])
        #if os(macOS)
        .frame(minWidth: 420, minHeight: 360)
        #endif
    }
}
