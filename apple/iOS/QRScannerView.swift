import AVFoundation
import SwiftUI
import VisionKit

/// Live QR scanning with VisionKit's DataScanner.
struct QRScannerView: UIViewControllerRepresentable {
    let onCode: (String) -> Void

    /// False on the Simulator, on devices without a camera, and when camera access is denied.
    /// `isAvailable` is also false before the user was ever asked, so "not determined" counts as
    /// available: the scanner asks for access itself (see makeUIViewController).
    @MainActor static var available: Bool {
        guard DataScannerViewController.isSupported else { return false }
        return DataScannerViewController.isAvailable
            || AVCaptureDevice.authorizationStatus(for: .video) == .notDetermined
    }

    func makeUIViewController(context: Context) -> DataScannerViewController {
        let vc = DataScannerViewController(
            recognizedDataTypes: [.barcode(symbologies: [.qr])],
            qualityLevel: .balanced,
            recognizesMultipleItems: false,
            isHighFrameRateTrackingEnabled: false,
            isHighlightingEnabled: true
        )
        vc.delegate = context.coordinator
        if AVCaptureDevice.authorizationStatus(for: .video) == .notDetermined {
            AVCaptureDevice.requestAccess(for: .video) { granted in
                guard granted else { return }
                DispatchQueue.main.async { try? vc.startScanning() }
            }
        } else {
            try? vc.startScanning()
        }
        return vc
    }

    func updateUIViewController(_ vc: DataScannerViewController, context: Context) {}

    static func dismantleUIViewController(_ vc: DataScannerViewController, coordinator: Coordinator) {
        vc.stopScanning()
    }

    func makeCoordinator() -> Coordinator { Coordinator(onCode: onCode) }

    final class Coordinator: NSObject, DataScannerViewControllerDelegate {
        let onCode: (String) -> Void
        init(onCode: @escaping (String) -> Void) { self.onCode = onCode }

        func dataScanner(_ scanner: DataScannerViewController, didAdd items: [RecognizedItem], allItems: [RecognizedItem]) {
            for item in items {
                if case .barcode(let code) = item, let value = code.payloadStringValue, value.hasPrefix("prismsync://") {
                    UINotificationFeedbackGenerator().notificationOccurred(.success)
                    onCode(value)
                    return
                }
            }
        }
    }
}
