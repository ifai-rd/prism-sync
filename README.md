# Prism Sync

Local-network file sync for iPhone, Android and Mac. The first job it does well: **back up the iPhone photo library to an Android phone**, verified with SHA-256, never sending the same photo twice, resuming where it stopped.

- **No cloud, no account.** Devices find each other with Bonjour / DNS-SD and pair once by scanning a QR code.
- **Private.** Every request is signed (HMAC-SHA256) and every body is encrypted (AES-256-GCM) with keys derived from the one-time secret in the QR code.
- **Correct.** Content-addressed: the receiver tells the sender which hashes it already has; 4 MiB chunks; a file is only committed after its SHA-256 matches.
- **Native.** SwiftUI with Liquid Glass on iOS 26 / macOS 26, Jetpack Compose with Material You and a real liquid-glass tab bar on Android.

| | |
|---|---|
| Protocol | [`docs/PROTOCOL.md`](docs/PROTOCOL.md) |
| Design review (v2) | [`docs/design-v2.html`](docs/design-v2.html) |
| Apple app (iOS + macOS) | [`apple/`](apple) |
| Android app | [`android/`](android) |

## Build

### iOS / macOS (Xcode 26+)

```sh
brew install xcodegen
cd apple
xcodegen generate
open PrismSync.xcodeproj
```

Pick your team under *Signing & Capabilities* for the `PrismSync` (iOS) and `PrismSyncMac` targets, then run. Tests: `xcodebuild test -scheme PrismSyncMac`.

### Android (Android Studio, JDK 17+)

```sh
cd android
./gradlew :app:assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:testDebugUnitTest     # crypto interop vectors
```

Minimum Android 10 (API 29). Dynamic colour needs Android 12+.

## Using it

1. Install on both phones and connect them to the same Wi-Fi.
2. Android: open Prism Sync → **备份** → **显示配对二维码**. Leave "后台接收" on.
3. iPhone: **设备** → **扫码配对新设备**, scan the code.
4. iPhone: **备份** → **立即备份**. Photos land in `DCIM/Prism Sync/<iPhone name>/` with their original capture dates.

Run it again any time: only new photos are sent.

## Status

v0.1: pairing, discovery, photo backup (whole library / albums, originals and edits, Live Photo videos), one-off file sending in every direction, history. Two-way folder sync is planned for v1.1.

## Credits

The Android liquid-glass tab bar is adapted from [Kyant0/AndroidLiquidGlass](https://github.com/Kyant0/AndroidLiquidGlass) (Apache-2.0).
