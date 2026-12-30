<div align="center">

# TrueColor Camera — Nothing Phone (3a)

Custom Android camera app focused on **color accuracy**, **zero forced AI processing**, **user-controlled post-processing**, and **mid-recording Rear ↔ Front camera swapping** (1080p matched canvas).

<p>
  <a href="https://github.com/ex0skeleton/camera-app/raw/main/releases/TrueColorProbe-v0.1.0-probe-debug.apk">
    <img src="https://img.shields.io/badge/DOWNLOAD%20APK-v0.1.0--probe-D71921?style=for-the-badge&logo=android&logoColor=white" alt="Download Latest APK" />
  </a>
  <a href="https://github.com/ex0skeleton/camera-app/releases">
    <img src="https://img.shields.io/github/downloads/ex0skeleton/camera-app/total?style=for-the-badge&color=151519&label=Release%20Downloads&logo=github" alt="Release Downloads" />
  </a>
  <a href="https://github.com/ex0skeleton/camera-app/actions">
    <img src="https://img.shields.io/github/actions/workflow/status/ex0skeleton/camera-app/release.yml?style=for-the-badge&color=151519&label=Release%20CI" alt="Release CI Status" />
  </a>
</p>

**[⬇️ Direct Download (Working Now): TrueColorProbe-v0.1.0-probe-debug.apk](https://github.com/ex0skeleton/camera-app/raw/main/releases/TrueColorProbe-v0.1.0-probe-debug.apk)** · [GitHub Releases](https://github.com/ex0skeleton/camera-app/releases) · [GitHub Packages](https://github.com/ex0skeleton/camera-app/packages)

</div>

---

## Current Phase: Phase 0 — Camera2 Hardware Probe

Before building the full camera engine, install **TrueColor Probe** on your Nothing Phone (3a) to capture every hardware capability, hidden auxiliary lens ID, RAW/DNG support, ISP-bypass behavior, concurrent dual-camera support, hot-swap latency, and hardware encoder limit on your exact firmware.

### What the Probe Checks
- **Device / Display / Thermal / Props:** SoC, Android version, HDR/Wide-Color display info, battery temp, thermal status, and Qualcomm/Nothing camera system properties (`vendor.camera.aux.packagelist`, etc.).
- **Camera Discovery:** Standard `cameraIdList`, probed hidden/aux IDs (`0..24`), logical multi-camera `physicalCameraIds`, and `concurrentCameraIds`.
- **Static `CameraCharacteristics`:** Hardware level (`LIMITED` / `FULL` / `LEVEL_3`), capabilities, sensor dimensions, CFA, black/white levels, color matrices (`ColorTransform1/2`, `ForwardMatrix1/2`, `CalibrationTransform1/2`), OIS/EIS, zoom ratio, 10-bit dynamic range/color profiles (per-format), `StreamConfigurationMap`, high-speed video, `CameraExtensionCharacteristics`, and **all vendor-specific keys**.
- **Live Open & Bypass Tests:**
  - Opens every accessible camera ID sequentially and grabs a live auto `CaptureResult` snapshot.
  - Tests whether `NOISE_REDUCTION_MODE_OFF`, `EDGE_MODE_OFF`, manual `COLOR_CORRECTION_MODE_TRANSFORM_MATRIX`, and linear `TONEMAP_MODE_CONTRAST_CURVE` are actually honored.
  - Tests live `RAW_SENSOR` capture and `DngCreator` readiness.
  - Measures real-world **Rear → Front hot-swap latency (ms)**.
  - Tests **concurrent dual-camera open (Rear + Front 1080p)**.
- **MediaCodec & Audio:** Hardware AVC/HEVC/AV1 encoders (incl. HEVC Main10 10-bit), bitrate ranges, FPS at 1080p/4K, `EncoderProfiles`/`CamcorderProfile`, input mics, and `UNPROCESSED` audio support.
- **Crash Logging:** Captures uncaught exceptions into `last_crash.txt` and attaches them to the next exported report.

### How to Install & Run on Your Phone
1. Tap the **[Download APK](https://github.com/ex0skeleton/camera-app/raw/main/releases/TrueColorProbe-v0.1.0-probe-debug.apk)** button above and install it (allow "Install unknown apps" if prompted).
2. Open **TrueColor Probe** and tap **RUN FULL PROBE + LIVE TESTS**.
3. Grant **Camera** and **Microphone** permissions when asked.
4. Wait ~5–15 seconds for all live tests to finish.
5. Tap **SAVE JSON** (saves to `Downloads/Nothing3a_CameraProbe_<timestamp>.json`) or **SHARE JSON**.
6. Send back the `.json` file (and optionally `.txt`) to lock in the exact Phase 1+ design.

## GitHub Packages (Maven Artifact)
Each release tag (`v*`) also publishes the built APK as a Maven package to GitHub Packages via GitHub Actions:
- **Coordinates:** `com.truecolor:truecolor-probe:<version>@apk`
- **Repository:** `https://maven.pkg.github.com/ex0skeleton/camera-app`

## Build From Source
```bash
./gradlew assembleDebug
# Output: app/build/outputs/apk/debug/app-debug.apk
```

See [docs/architecture_plan.md](docs/architecture_plan.md) for the full multi-phase architecture.
