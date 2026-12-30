<p align="center">
  <img src="fastlane/metadata/android/en-US/images/icon.png" alt="Open Cam by Jawad Icon" width="128" height="128" />
</p>

<h1 align="center">Open Cam by Jawad</h1>

<p align="center">
  <strong>Enhanced Open Camera v1.57 for Android</strong> — featuring Front-Camera Video &amp; Photo Mirroring, Native Camera2 API BeReal Dual Photo, and Xiaomi-style Dual Video.
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Base-Open%20Camera%20v1.57-1E88E5?style=for-the-badge&logo=android&logoColor=white" alt="Base Open Camera v1.57" />
  <img src="https://img.shields.io/badge/Android-SDK%2023%E2%80%9336-3DDC84?style=for-the-badge&logo=android&logoColor=white" alt="Android SDK 23-36" />
  <img src="https://img.shields.io/badge/Camera2%20API-Native-FF9800?style=for-the-badge" alt="Camera2 API" />
  <img src="https://img.shields.io/badge/License-GPL--3.0-blue?style=for-the-badge" alt="GPL-3.0" />
</p>

---

## ✨ Key Features

All original **Open Camera v1.57** settings, controls, and quality remain untouched — with the following enhancements built cleanly on top:

| Feature | Description |
| :--- | :--- |
| 🪞 **Front-Camera Video Mirror** | Real-time OpenGL ES 2.0 mirroring for Camera2 (`VideoMirrorGLBridge`) and hardware `MediaCodec` post-processing fallback (`VideoMirrorProcessor`) for Camera1 / high-speed modes. Enabled by default with a 1-tap toggle in Popup & Video Settings. |
| ⏱️ **Accurate Video Timestamps** | Aligns sensor `CLOCK_BOOTTIME` timestamps onto `CLOCK_MONOTONIC` (`System.nanoTime()`) so mirrored videos always report exact duration in Android Gallery. |
| 📸 **Front-Camera Photo Mirror** | Enabled by default for natural selfie orientation, configurable anytime in Photo Settings. |
| 🖼️ **Native BeReal Dual Photo** | Runs **directly inside Open Camera's own viewfinder & `CameraController2` pipeline** — preserving Open Camera's exact Camera2 look, Exposure/ISO/Shutter, DRO/HDR, WB, Focus, Zoom, and Flash. Supports **Jeda 3d** (3-second auto countdown) and **Jeda Manual** (full manual control on camera 2), stitched into a single BeReal PiP photo with a clean black border. |
| 🎬 **Xiaomi-Style Dual Video** | Dedicated `DualCameraActivity` with real-time OpenGL ES 2.0 dual-camera compositing: **Split Vertical**, **Split Horizontal**, and **PiP** layouts, live layout switching, camera swap, pause/resume, audio recording, front mirror, and EV/Zoom/WB/Flash/AE Lock/Tap-to-Focus controls. |

---

## 📱 How to Use the New Modes

1. **BeReal Foto (Native Open Camera API)**
   - Tap the **BeReal** (PiP camera) icon on the top toolbar of Open Camera.
   - Choose **`Jeda 3d`** (automatic 3-second countdown after camera switch) or **`Jeda Manual`** (freely adjust exposure/focus/zoom before taking shot 2).
   - Capture Shot 1 → camera switches automatically → capture Shot 2 → saved as a single `*_BEREAL.jpg` in your Gallery.
2. **Dual Video (Xiaomi Style)**
   - Tap the **Dual Video** (split-screen) icon next to the BeReal button.
   - Switch between **Split Screen** and **PiP**, swap primary/secondary cameras, adjust exposure/zoom/WB, and record with synchronized audio.
3. **Front Camera Mirror Toggle**
   - Enabled by default for both photos and videos. Toggle anytime from the quick **Popup Menu** or **Settings → Video / Photo Settings**.

---

## 🏗️ Architecture Highlights

- **`VideoMirrorGLBridge.java`** — Real-time OpenGL ES 2.0 surface bridge with `TimestampAligner` for zero-reencode Camera2 front-camera video mirroring.
- **`VideoMirrorProcessor.java`** — Hardware-accelerated `MediaCodec` + `MediaMuxer` fallback with lossless audio passthrough for Camera1 / high-speed video.
- **`MainActivity.java` + `ImageSaver.java`** — Native BeReal capture coordinator that intercepts Open Camera's own post-processed shots and stitches them via `DualCameraActivity.compositeBeRealBitmaps(...)`.
- **`DualCameraActivity.java` + `DualCameraGLRenderer.java`** — Adreno-safe EGL/GLES2 dual-camera compositor for concurrent Dual Video and simultaneous BeReal capture.

---

## 🛠️ Building from Source

### Prerequisites
- **JDK 17**
- **Android SDK** (Compile SDK 36, Build Tools 36.0.0)

### 1. Configure Local SDK Path
Create `local.properties` in the project root (already gitignored):

```properties
sdk.dir=/path/to/Android/Sdk
```

### 2. Optional: Configure Release Signing
Copy `keystore.properties.example` to `keystore.properties` (already gitignored) and fill in your keystore credentials, or pass `KEYSTORE_FILE`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, and `KEY_PASSWORD` as environment variables.

### 3. Build & Test

```bash
# Run unit tests
./gradlew testDebugUnitTest

# Build debug APK
./gradlew assembleDebug

# Build signed release APK (requires keystore.properties or env vars)
./gradlew assembleRelease
```

---

## 📄 License & Attribution

This project is based on **[Open Camera](https://opencamera.org.uk/)** by **Mark Harman** and is distributed under the **GNU General Public License v3.0 (GPL-3.0)** — see [gpl-3.0.txt](gpl-3.0.txt) for details.
