import SwiftUI
import CoreImage.CIFilterBuiltins

/// Design v2: native surfaces, the photos carry the colour, one action tint.
enum Prism {
    static let tint = Color(red: 0.039, green: 0.486, blue: 1.0)      // #0A7CFF
    static let ok = Color(red: 0.122, green: 0.722, blue: 0.361)      // #1FB85C backed up / online
    static let warn = Color.orange
}

struct StatusDot: View {
    var online: Bool
    var body: some View {
        Circle()
            .fill(online ? Prism.ok : Color.secondary.opacity(0.45))
            .frame(width: 9, height: 9)
            .accessibilityLabel(online ? "在线" : "离线")
    }
}

/// Rounded-square icon used in list rows (Settings / Files style).
struct IconTile: View {
    var symbol: String
    var color: Color
    var size: CGFloat = 30

    var body: some View {
        Image(systemName: symbol)
            .font(.system(size: size * 0.5, weight: .semibold))
            .foregroundStyle(.white)
            .frame(width: size, height: size)
            .background(color.gradient, in: .rect(cornerRadius: size * 0.26))
    }
}

struct PlatformAvatar: View {
    var platform: Platform
    var size: CGFloat = 40
    var dimmed = false

    var body: some View {
        Image(systemName: platform.symbol)
            .font(.system(size: size * 0.42, weight: .semibold))
            .foregroundStyle(.white)
            .frame(width: size, height: size)
            .background(gradient, in: .circle)
            .opacity(dimmed ? 0.45 : 1)
    }

    private var gradient: LinearGradient {
        let colors: [Color] = switch platform {
        case .android: [Color(red: 0.24, green: 0.86, blue: 0.52), Color(red: 0.06, green: 0.62, blue: 0.35)]
        case .ios: [Color(white: 0.40), Color(white: 0.11)]
        case .macos: [Color(red: 0.35, green: 0.78, blue: 0.98), Prism.tint]
        }
        return LinearGradient(colors: colors, startPoint: .topLeading, endPoint: .bottomTrailing)
    }
}

/// QR code via CoreImage (no dependencies).
struct QRCodeView: View {
    let text: String

    var body: some View {
        Group {
            if let image = Self.render(text) {
                Image(decorative: image, scale: 1).interpolation(.none).resizable().scaledToFit()
            } else {
                Color.white
            }
        }
        .padding(14)
        .background(.white, in: .rect(cornerRadius: 22))
    }

    static func render(_ text: String) -> CGImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(text.utf8)
        filter.correctionLevel = "M"
        guard let output = filter.outputImage?.transformed(by: CGAffineTransform(scaleX: 10, y: 10)) else { return nil }
        return CIContext().createCGImage(output, from: output.extent)
    }
}

extension Date {
    var relative: String {
        let f = RelativeDateTimeFormatter()
        f.locale = Locale(identifier: "zh_CN")
        f.unitsStyle = .short
        return f.localizedString(for: self, relativeTo: Date())
    }
}
