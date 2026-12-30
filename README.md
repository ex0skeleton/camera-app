<div align="center">

<img src="assets/camwiz_logo.png" alt="CamWiz Logo" width="112" />

# CamWiz — Nothing Phone (3a)

Color-accurate Android camera app with **zero forced AI processing**, **user-controlled post-processing**, and **mid-recording Rear ↔ Front camera swapping** (1080p matched canvas).

<p>
  <a href="https://github.com/ex0skeleton/camera-app/raw/main/releases/CamWiz-v0.1.1-probe-debug.apk">
    <img src="https://img.shields.io/badge/DOWNLOAD%20APK-v0.1.1--probe-A93C82?style=for-the-badge&logo=android&logoColor=white" alt="Download Latest CamWiz APK" />
  </a>
  <a href="https://github.com/ex0skeleton/camera-app/releases">
    <img src="https://img.shields.io/github/downloads/ex0skeleton/camera-app/total?style=for-the-badge&color=171422&label=Release%20Downloads&logo=github" alt="Release Downloads" />
  </a>
  <a href="https://github.com/ex0skeleton/camera-app/actions">
    <img src="https://img.shields.io/github/actions/workflow/status/ex0skeleton/camera-app/release.yml?style=for-the-badge&color=171422&label=Release%20CI" alt="Release CI Status" />
  </a>
</p>

**[⬇️ Direct Download: CamWiz-v0.1.1-probe-debug.apk](https://github.com/ex0skeleton/camera-app/raw/main/releases/CamWiz-v0.1.1-probe-debug.apk)** · [GitHub Releases](https://github.com/ex0skeleton/camera-app/releases) · [GitHub Packages](https://github.com/ex0skeleton/camera-app/packages)

</div>

---

## Current Phase: Phase 0 — CamWiz Hardware Probe (`v0.1.1-probe`)

### What's Fixed in `v0.1.1-probe`
- Rebranded to **CamWiz** (`com.camwiz.probe`) with a soothing purple-berry-coral gradient theme & cartoonish white camera icon.
- **Fixed Android 17 (SDK 37) crash:** null-guarded `availablePhysicalCameraRequestKeys` and all Camera2 key/extension list getters, plus per-camera error isolation.
- **Fixed top status-bar overlap:** added edge-to-edge `WindowInsets` padding (system bars + display cutout).
- **Fixed console scrolling & text selection:** switched to `NestedScrollView` with visible scrollbar, smart auto-scroll (stops fighting when you scroll up), and clean long-press selection + quick `COPY` / `↓ END` bar.
- **Exports always work:** `SAVE JSON`, `SAVE TXT`, `SHARE JSON`, and `COPY TXT` now also export a valid fallback debug report even if an unexpected error occurs.

### How to Install & Run on Your Phone
1. Tap **[Download CamWiz-v0.1.1-probe-debug.apk](https://github.com/ex0skeleton/camera-app/raw/main/releases/CamWiz-v0.1.1-probe-debug.apk)** above and install it *(you can uninstall the old `TrueColor Probe` app first)*.
2. Open **CamWiz** and tap **RUN FULL PROBE + LIVE TESTS**.
3. Grant **Camera** and **Microphone** permissions when prompted.
4. Wait ~5–15 seconds for all live tests to finish.
5. Tap **SAVE JSON** (saves to `Downloads/CamWiz_CameraProbe_<timestamp>.json`) or **SHARE JSON**, and send back the `.json` file!

## Early Findings From Nothing Phone (3a) (`A059 / Asteroids`, Android 17)
- Standard `cameraIdList`: `[0, 1]`
- Hidden/Aux camera IDs **accessible**: `[2, 3, 4]`
- Concurrent Rear + Front **declared**: `[["1"], ["0", "1"]]`

## GitHub Packages (Maven Artifact)
Each release tag (`v*`) publishes the built APK as a Maven package to GitHub Packages via GitHub Actions:
- **Coordinates:** `com.camwiz:camwiz-probe:<version>@apk`
- **Repository:** `https://maven.pkg.github.com/ex0skeleton/camera-app`

## Build From Source
```bash
./gradlew assembleDebug
# Output: app/build/outputs/apk/debug/app-debug.apk
```

See [docs/architecture_plan.md](docs/architecture_plan.md) for the full multi-phase architecture.
