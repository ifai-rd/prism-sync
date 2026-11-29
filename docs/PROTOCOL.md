# Prism Sync Protocol v1

Prism Sync moves files (first of all: the iPhone photo library) between iOS, Android and macOS devices on the same local network. There is no server and no cloud. This document is the contract that the Swift (`apple/`) and Kotlin (`android/`) implementations follow.

Design goals, in order:

1. **Never lose or corrupt a photo.** Every file is verified end-to-end with SHA-256 before it is committed on the receiver.
2. **Never send the same bytes twice.** Content-addressed storage plus a manifest diff: the receiver says which hashes it already has.
3. **Survive interruptions.** Files move in chunks; an interrupted file resumes at the last confirmed offset.
4. **Private by default.** Devices pair once by scanning a QR code; after that every request is authenticated (HMAC-SHA256) and every body is encrypted (AES-256-GCM).
5. **Simple enough to implement natively twice.** Plain HTTP/1.1 + JSON, primitives that ship with CryptoKit and `javax.crypto`.

## 1. Identity

Each install generates a random UUID v4 `deviceId` once and keeps it. `deviceName` is user-editable (defaults to the device's name). `platform` is one of `ios`, `android`, `macos`.

## 2. Discovery (DNS-SD / Bonjour / NSD)

Every device that is ready to receive advertises:

| Field | Value |
|---|---|
| Service type | `_prismsync._tcp` |
| Instance name | `deviceName` (may be uniquified by the OS) |
| Port | listening TCP port, default `53530`, any free port if taken |
| TXT `id` | `deviceId` |
| TXT `p` | `platform` |
| TXT `v` | `1` |

DNS-SD was chosen over raw UDP multicast because it works on iOS without the restricted `com.apple.developer.networking.multicast` entitlement (only `NSLocalNetworkUsageDescription` + `NSBonjourServices`), and Android's `NsdManager` speaks it natively.

Peers are matched by TXT `id`, never by instance name. If discovery fails (client isolation on guest Wi-Fi, etc.), clients fall back to the last known `host:port` stored at pairing time.

## 3. Pairing (QR code)

Any device can show a pairing QR code; the other scans it. The QR encodes a URL:

```
prismsync://pair?v=1&id=<deviceId>&n=<name>&p=<platform>&h=<ip>[,<ip>...]&port=<port>&s=<secret>&e=<expiresUnix>
```

* `s` is 32 random bytes, base64url without padding. It is single-use and expires after `e` (default: 5 minutes). The showing device regenerates it after each successful pairing.
* `n` is percent-encoded UTF-8.

The scanning device (**initiator**) calls the showing device (**responder**):

```
POST /v1/pair
X-Prism-Proof: base64url(HMAC-SHA256(secret, "pair\n" + initiatorId + "\n" + time))
Content-Type: application/json

{ "id": "<initiatorId>", "name": "...", "platform": "ios", "port": 53530, "time": 1764340000 }
```

The responder checks the token is current and unused, `|now - time| <= 300`, and the proof. On success both sides derive the long-term pair key:

```
ids      = sort([initiatorId, responderId]) joined with "|"
pairKey  = HKDF-SHA256(ikm = secret, salt = UTF8(ids), info = "prism-pair-v1", L = 32)
authKey  = HKDF-SHA256(ikm = pairKey, salt = "", info = "prism-auth", L = 32)
encKey   = HKDF-SHA256(ikm = pairKey, salt = "", info = "prism-enc",  L = 32)
```

The responder answers `200 {"id","name","platform"}` with header `X-Prism-Proof: base64url(HMAC-SHA256(secret, "paired\n" + responderId + "\n" + initiatorId))` so the initiator knows it talked to the right device. Both store `{peerId, name, platform, pairKey, lastHost, lastPort}` in secure storage (iOS Keychain / Android EncryptedSharedPreferences backed by Keystore). The secret travels only inside the QR code, i.e. over the camera, never over the network.

Unpairing is local: delete the record. Requests from an unknown `deviceId` get `401`.

## 4. Authenticated, sealed requests

Every request after pairing carries:

| Header | Value |
|---|---|
| `X-Prism-Device` | sender `deviceId` |
| `X-Prism-Time` | unix seconds; receiver rejects if off by more than 300 s |
| `X-Prism-Nonce` | 16 random bytes, base64url; receiver rejects a nonce seen in the last 10 minutes |
| `X-Prism-Sig` | base64url(HMAC-SHA256(authKey, canonical)) |

```
canonical = METHOD + "\n" + pathWithQuery + "\n" + time + "\n" + nonce + "\n" + hex(SHA-256(body))
```

`body` is the bytes on the wire (i.e. already sealed). Bodies in both directions are **sealed**:

```
sealed = nonce12 || AES-256-GCM(encKey, nonce12, plaintext, aad = UTF8(path without query)) || tag16
Content-Type: application/x-prism-sealed
```

Responses carry `X-Prism-Sig = base64url(HMAC-SHA256(authKey, "resp\n" + requestNonce + "\n" + status + "\n" + hex(SHA-256(body))))`; clients reject responses with a missing or bad signature. Error bodies are sealed JSON `{"error": "...", ...}`.

HTTPS was considered (LocalSend uses self-signed TLS). It was not used because iOS cannot mint a self-signed certificate without bundling an X.509 encoder, and the QR code already gives us a shared secret, which is exactly what PSK-style authentication needs.

## 5. Endpoints

| Method & path | Auth | Purpose |
|---|---|---|
| `GET /v1/hello` | none | `{"id","name","platform","v":1}` - reachability probe |
| `POST /v1/pair` | proof | see §3 |
| `POST /v1/manifest` | sealed | diff a batch of files |
| `PUT /v1/blob/{sha256}?offset={n}` | sealed | upload one chunk |
| `POST /v1/blob/{sha256}/commit` | sealed | verify and store a finished file |
| `POST /v1/session/end` | sealed | sender finished a run (receiver may show a summary) |

### 5.1 Manifest

Request:

```json
{
  "session": "uuid",
  "files": [
    {
      "sha256": "hex", "size": 2483012, "name": "IMG_0042.HEIC",
      "kind": "image",            // image | video | file
      "created": 1764300000123,   // ms, capture date when known
      "modified": 1764300000123,  // ms
      "album": "Camera Roll",     // optional
      "rel": "Trips/2025"         // optional relative folder for generic files
    }
  ]
}
```

At most 500 files per manifest. Response, in the same order:

```json
{ "items": [ { "sha256": "hex", "state": "have" }, { "sha256": "hex", "state": "need", "offset": 0 }, { "sha256": "hex", "state": "need", "offset": 8388608 } ] }
```

* `have`: the receiver already stores these exact bytes (any name, any sender). Skip.
* `need` with `offset > 0`: a partial upload exists; resume there.

### 5.2 Chunks

```
PUT /v1/blob/{sha256}?offset=8388608
body = sealed(chunk)          // plaintext chunk ≤ 4 MiB
```

The receiver appends to `{sha256}.part` only if `offset` equals the current part length; otherwise `409 {"offset": <current>}` and the sender continues from there. Success: `200 {"received": <new length>}`. Chunks for different files may be sent in parallel (default 2 files in flight); chunks of one file are sequential.

### 5.3 Commit

```json
POST /v1/blob/{sha256}/commit
{ "name": "IMG_0042.HEIC", "size": 2483012, "kind": "image", "created": 1764300000123, "modified": 1764300000123, "album": "Camera Roll", "rel": null }
```

The receiver checks the part length equals `size`, computes SHA-256 of the part, and:

* match: moves it into place, records `sha256 -> location` in its index, answers `200 {"state":"stored"}`;
* mismatch: deletes the part, answers `422 {"error":"hash_mismatch"}`; the sender restarts the file from 0 (once; a second failure is reported to the user).

Where files land:

| Receiver | images / videos | other files |
|---|---|---|
| Android | `DCIM/Prism Sync/<sender name>/` via MediaStore (date taken = `created`) | `Download/Prism Sync/<sender name>/<rel>/` |
| iOS | Photo library album "Prism Sync" (optional) and app Documents (visible in Files) | app Documents `/<sender name>/<rel>/` |
| macOS | `~/Downloads/Prism Sync/<sender name>/` (configurable) | same |

Name collisions with different content get ` (2)`, ` (3)`, ... appended.

## 6. Hashing and dedup

**Algorithm: SHA-256.** BLAKE3 is 3-5x faster on a CPU, but SHA-256 runs at well over 1 GB/s with the ARMv8 SHA extensions on every supported phone and Mac, far above Wi-Fi throughput, and it ships in CryptoKit and `MessageDigest`, so neither app needs a native crypto dependency. It is also the hash LocalSend uses, which keeps a future compatibility bridge simple.

**Sender-side cache.** Hashing a 20k-photo library is the slowest part of a first backup, so the sender caches `(assetLocalIdentifier, resourceType, modificationDate) -> (sha256, size)` (iOS) or `(path, size, mtime) -> sha256` (Android/macOS). An unchanged asset is never re-exported or re-hashed. The sender also keeps a per-peer set of hashes the peer confirmed (`have` or `stored`) so later runs only send new photos into the manifest.

**Receiver index.** A small SQLite/JSON index `sha256 -> {path, size, storedAt, from}`. On startup the receiver drops index rows whose file no longer exists, so if the user deletes a backed-up photo it can be sent again.

**Live Photos and edited photos.** iOS sends the original resources: the still (`.HEIC`/`.JPG`) and, for Live Photos, the paired video (`.MOV`) with the same base name. If an asset was edited, the current rendered version is sent as well as the original by default (setting: originals only / edited only / both).

## 7. Run flow (iPhone photo backup to Android)

1. iPhone resolves the Android peer (Bonjour by `id`, else last host) and `GET /v1/hello`.
2. Asset enumeration (newest first), filtered by "since last backup" / albums chosen.
3. Pipeline in batches of 50 assets: export resource to temp file (`PHAssetResourceManager`, network access allowed for iCloud-optimised libraries) → stream-hash → `POST /v1/manifest` → upload `need` items in 4 MiB sealed chunks → commit → delete temp.
4. `POST /v1/session/end {session, sent, skipped, failed}`.
5. Progress, ETA and per-item failures are shown; the run continues as a `BGContinuedProcessingTask` on iOS 26 when the user leaves the app.

## 8. Versioning

`v` in TXT and `/v1/` in paths. A device must refuse unknown major versions with `426` and a message telling the user to update.

## 9. Folder sync (v1.1)

Resilio-style folders on top of device pairing. A folder is a directory kept identical across some paired devices. Photo backup (§7) stays a separate push flow; folder sync is **pull-based**, like Syncthing: each device publishes an index of its folder and fetches what it is missing.

### 9.1 Folders and modes

| Field | Meaning |
|---|---|
| `folderId` | UUID v4, chosen by the device that created the folder |
| `label` | display name, e.g. "工作文档" |
| mode (per device) | `sendreceive` (two-way), `sendonly` (publishes local changes, ignores remote ones), `receiveonly` (applies remote changes, never publishes its own) |

Sharing: the owner sends `POST /v1/folders/offer {folderId, label, mode}` where `mode` is the mode suggested for the recipient. The recipient's user picks a local directory and accepts; the recipient then answers with `POST /v1/folders/{folderId}/accept {mode}`. Either side can leave at any time locally (`POST /v1/folders/{folderId}/leave`, best effort).

### 9.2 Index

Each device keeps, per folder, an index of files (directories are implicit; empty directories are not synced):

```json
{ "path": "合同/2026/报价.pdf", "sha256": "hex", "size": 48213, "modified": 1764340000123,
  "deleted": false, "version": { "<deviceId>": 3, "<otherId>": 1 }, "seq": 418 }
```

* `path` is relative, `/`-separated, Unicode NFC. Paths containing `..`, starting with `/`, or matching the ignore list are never published or accepted.
* `version` is a version vector: when a device changes a file locally it increments its own counter. Deletions are tombstones (`deleted: true`, `sha256` of the last content, `size: 0`).
* `seq` is the publishing device's local sequence number, increased every time any entry in its index changes (locally or by applying a remote change). It lets peers ask for "everything since N".

Local changes are detected by rescanning (every 60 s while active, and on demand): an entry whose size or mtime changed is re-hashed; same hash means only the mtime is updated, no new version.

Default ignore list: `.prism*`, `.DS_Store`, `Thumbs.db`, `desktop.ini`, `*.tmp`, `~$*`, `.~*`.

### 9.3 Exchange

```
POST /v1/folders/{folderId}/index      { "since": 0 }
-> { "seq": 418, "entries": [ ... ], "more": false }          // at most 2000 entries, ordered by seq
```

The requester stores the highest `seq` it has applied per (peer, folder) and asks again with `since` = that value. After a local change a device sends `POST /v1/folders/{folderId}/poke {}` to online members so they pull promptly.

### 9.4 Applying a remote entry R against the local entry L

| Case | Action |
|---|---|
| no L, R live | fetch R |
| no L, R deleted | store the tombstone |
| R.version dominates L.version | R deleted → move local file to trash; R.sha256 == L.sha256 → adopt R's version only; otherwise fetch R |
| L dominates or equal | nothing |
| concurrent, same sha256 and liveness | merge versions (element-wise max) |
| concurrent, one side deleted | the live side wins (no data loss) |
| concurrent, different content | **conflict**: the entry with the later `modified` wins (tie: larger deviceId of the last writer). The losing content is kept next to it as `name.sync-conflict-YYYYMMDD-HHMMSS-<first 6 of deviceId>.ext`, and the winner's version is merged with the loser's and bumped by the resolving device so every member converges |

A device in `sendonly` mode skips this table; `receiveonly` devices never bump their own counter, so their local edits are overwritten by the next remote change.

### 9.5 Fetching content

```
POST /v1/folders/{folderId}/fetch      { "sha256": "hex", "offset": 0, "length": 4194304 }
-> 200 sealed raw bytes (not JSON)      | 404 {"error":"not_found"} | 409 {"error":"changed"}
```

The serving device looks the hash up in its live index entries and answers 409 if the file changed on disk since it was indexed. The fetching device writes chunks to a temporary file outside the folder, verifies SHA-256, then moves it into place (creating parent directories) and sets the mtime to `modified`. A file replaced or deleted by sync is first moved to `<folder>/.prism-trash/<date>/<path>` and kept for 30 days.

## Appendix: test vectors

Both implementations must reproduce these (checked by `android/app/src/test/.../CryptoTest.kt`, `apple/Tests/CryptoTests.swift`, and an independent Python script):

| Input | Output |
|---|---|
| `derivePairKey(secret = 0x07 × 32, "aaaa", "bbbb")` | `2b808ba015dd1835ddebe36f5efb042d84e11d11e5191e28a2741159850cbc77` |
| `sign(authKey(pairKey = 0x01 × 32), "GET\n/v1/hello\n1\nn\n" + sha256hex(""))` | `G6Zl0iVo54t-9gqsj6xmlexgGsZFmusddh_POC1sMG0` |
| `PairingProof.initiator(secret = 0x09 × 32, "dev", 1700000000)` | `HkHEVrAdHPY3q1hv1ST8zh8TALPEDDx1AulzGX8YvBU` |
| HKDF, RFC 5869 test case 3 (empty salt) | `8da4e775…96c8` (salt omitted ≡ 32 zero bytes) |
