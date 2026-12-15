# THROW

**Pick it. Throw it. Share it.**

Fast, private, end-to-end encrypted peer-to-peer file sharing for Android. Transfer full-resolution photos, large videos (500 MB – 1 GB+), PDFs, and media links directly between phones with zero accounts and zero cloud file storage.

note : Copyright (c) 2026 Shivanshu Bhashkar. All rights reserved
---

## Core Modes

### 1. Nearby (Offline P2P — Crimson Theme)
- **Zero-Internet Direct Transfer**: Powered by **Google Nearby Connections** (`Strategy.P2P_POINT_TO_POINT`, `ConnectionType.DISRUPTIVE`), discovering nearby devices via Bluetooth + Wi-Fi Direct without manual Bluetooth pairing dialogs.
- **Large File Streaming**: Streams videos, photos, PDFs, and multi-file queues directly to `MediaStore` (`Downloads/THROW`) using pending entries until byte-count and SHA-256 verification succeed.
- **Background Minimize & Resume**: Minimize active Nearby transfers and resume from the Home banner or persistent `ThrowTransferKeepAliveService` notification.

### 2. Air Gesture Share
- **Quick Settings Tile & Overlay**: Toggle Air Gesture Mode from Android's Quick Settings tile (`THROW`) using on-device CameraX + **MediaPipe Hand Landmarker** (`Open → Close` palm to Throw, `Fist → Open` to Receive).
- **Multi-Source Content Resolution**:
  - Gallery single photos/videos via `MediaStoreMatcher` and multi-selected items (`ACTION_SEND_MULTIPLE`) via `ThrowShareBridgeActivity` into the native Kotlin floating overlay without switching into the main app UI.
  - PDF documents via `PdfDocumentMatcher` and `ContentResolver` streaming.
  - YouTube / Shorts links (including share-sheet link capture) and Spotify track search handoffs.
- **Dedicated In-App Viewer**: Opens received images, videos (muted by default with playback controls), and multi-page PDFs inside `ThrowMediaViewerActivity`.

### 3. THROW Anywhere (Global WebRTC P2P — Blue Theme)
- **8-Character Single-Use Codes**: Generates cryptographically random `XXXX-XXXX` codes (32-character unambiguous alphabet excluding `O`, `0`, `I`, `1`) with 10-minute expiry, rate limiting, and atomic single-receiver locks.
- **Direct WebRTC DataChannel**: Streams chunked files peer-to-peer across Wi-Fi and mobile data with STUN + configurable TURN fallback (`Settings → THROW Anywhere`).
- **Deep Linking (`throwsb.vercel.app`)**: Shareable links (`https://throwsb.vercel.app/join/WE4C-DCLW` / `throw://join/WE4C-DCLW`) launch directly into **Far Away → Receive** and connect automatically.

---

## End-to-End Encryption & Privacy

- **Ephemeral ECDH P-256 + HKDF-SHA256 + AES-256-GCM**: Implemented in `ThrowE2eeCrypto` across **Nearby**, **Air Gesture Share**, and **THROW Anywhere** control packets and binary file streams (in addition to WebRTC DTLS).
- **Integrity Verification**: Per-transfer streaming SHA-256 hash and exact byte-count checks (`ThrowDownloadsIO`); failed or interrupted transfers automatically abort pending `MediaStore` records.
- **On-Device Vision**: Camera frames for gesture recognition stay 100% on-device with no recording, face recognition, or frame uploads.
- **Zero File Cloud Storage**: The signaling backend exchanges only room metadata and SDP/ICE messages; encrypted file bytes travel directly between devices.

---

## Repository Structure

```text
throw/
├── App.tsx                       # Root navigation, Animated theme & deep linking
├── src/
│   ├── screens/                  # Home, Nearby Send/Receive, Anywhere Send/Receive,
│   │                             # Air Gesture, History, Settings, Setup Guide
│   ├── components/               # Reanimated progress, atmosphere backdrop, icons
│   ├── native/                   # JS bridges (ThrowNearby, ThrowAnywhere, ThrowSystemGesture)
│   ├── theme/                    # Light/Dark Crimson (Nearby) & Blue (Far Away) palettes
│   └── utils/                    # Formatting & deep-link parser
├── android/
│   └── app/src/main/java/com/throwapp/
│       ├── ThrowNearbyModule.kt          # Offline Nearby Connections P2P engine
│       ├── ThrowTransferKeepAliveService.kt # Background transfer foreground service
│       ├── anywhere/                     # WebRTC PeerConnection, DataChannel & HTTP signaling
│       ├── crypto/                       # ECDH P-256 AES-256-GCM + MediaStore I/O
│       ├── gesture/                      # Temporal smoother & hand pose classifier
│       └── systemgesture/                # Quick Tile, Accessibility, MediaResolver & Kotlin Overlay UI
├── backend/                      # Hostinger / Node.js + MongoDB signaling REST API
│   ├── src/                      # server.js, db.js (MongoStore + TTL indexes), codeGen.js
│   └── tests/signaling.test.js   # Node test suite
└── website/                      # Static landing page & /join deep-link portal for Vercel
```

---

## Development & Deployment

### Prerequisites
- Node.js `>= 20.19`
- JDK 21 & Android SDK (`compileSdk 35`, `targetSdk 35`, `minSdk 24`)

### 1. Android App (React Native + Kotlin)
```bash
npm install
npx tsc --noEmit
cd android && ./gradlew assembleRelease --no-daemon
```
Output APK: `android/app/build/outputs/apk/release/app-release.apk`

### 2. Signaling Backend (`backend/` — Hostinger + MongoDB)
```bash
cd backend
npm install
npm audit --omit=dev
npm test
npm start
```
Required environment variables in production:
```env
NODE_ENV=production
TRUST_PROXY=true
MONGODB_URI=mongodb+srv://<user>:<password>@<cluster>/?retryWrites=true&w=majority
MONGODB_DB_NAME=throw_anywhere
```
Health endpoint for UptimeRobot / monitoring: `GET /health`

### 3. Static Landing & Deep-Link Site (`website/` — Vercel)
Deploy `website/` with Root Directory set to `website` (no build command needed):
- `/` — Landing page & share-code launcher
- `/join/:code` — Mobile share-link handoff (`throw://join/<code>`)
- `/.well-known/assetlinks.json` — Android App Links verification for `com.throwapp`
