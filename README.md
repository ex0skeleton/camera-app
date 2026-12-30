<div align="center">

<img src="assets/camwiz_logo.png" alt="CamWiz Logo" width="112" />

# CamWiz — Nothing Phone (3a)

Color-accurate Android camera app with **zero forced AI processing**, **user-controlled post-processing**, and **zero-gap Rear ↔ Front camera swapping** (1080p matched canvas).

<p>
  <a href="https://github.com/ex0skeleton/camera-app/raw/main/releases/CamWiz-v0.2.0-debug.apk">
    <img src="https://img.shields.io/badge/DOWNLOAD%20APK-v0.2.0-DC3A4B?style=for-the-badge&logo=android&logoColor=white" alt="Download Latest CamWiz APK" />
  </a>
  <a href="https://github.com/ex0skeleton/camera-app/releases">
    <img src="https://img.shields.io/github/downloads/ex0skeleton/camera-app/total?style=for-the-badge&color=121212&label=Release%20Downloads&logo=github" alt="Release Downloads" />
  </a>
  <a href="https://github.com/ex0skeleton/camera-app/actions">
    <img src="https://img.shields.io/github/actions/workflow/status/ex0skeleton/camera-app/release.yml?style=for-the-badge&color=121212&label=Release%20CI" alt="Release CI Status" />
  </a>
</p>

**[⬇️ Direct Download: CamWiz-v0.2.0-debug.apk](https://github.com/ex0skeleton/camera-app/raw/main/releases/CamWiz-v0.2.0-debug.apk)** · [GitHub Releases](https://github.com/ex0skeleton/camera-app/releases) · [GitHub Packages](https://github.com/ex0skeleton/camera-app/packages)

</div>

---

## Current Release: Phase 1 (`v0.2.0`) — Live Camera + Zero-Gap Video Swap

Upgrades seamlessly right over `v0.1.2-probe` (keeps the same single **CamWiz** app icon!). Strictly **Black / White / Grey** in-app UI with the warm redder cartoonish launcher logo.

### What's Included in Phase 1
- **All 5 Lenses Unlocked:** Direct Camera2 access to **`0.6×` (UW ID 2)**, **`1×` (Main ID 0)**, **`2×` (Tele ID 3)**, and **`Front` (Selfie ID 1)**.
- **Zero-Gap Concurrent Rear ↔ Front Video Swap (`1080p@30fps`):**
  - Keeps **Main (`0`) + Front (`1`)** open simultaneously inside a dual-OES **OpenGL ES 3.0 / EGL compositor** — tapping **Swap** cuts between Rear & Front in **1 frame (`INSTANT 0ms`)** with continuous audio!
  - Switching to **`0.6×` / `2×`** mid-recording uses a seamless **freeze-frame hot-swap** (no black flash, no audio gap, 1 valid MP4).
- **Persistent High-Bitrate Video Engine:** `HEVC` (H.265) or `H.264` at `20 / 30 / 50 Mbps`, explicit `BT.709` color tagging (fixes washed-out playback), continuous **`UNPROCESSED` 48 kHz stereo AAC 256 kbps** audio, upright baked pixels (`orientationHint = 0`) saved to `Movies/CamWiz/`.
- **`CLEAN` (ISP-Bypass) vs `AUTO` Toggle:** Disables forced vendor denoising (`NR=OFF`), oversharpening (`Edge=OFF`), scene/effects, and applies a neutral sRGB tone curve + configurable **anti-fog black point (`OFF / 1.4% / 3.0%`)**.
- **`RAW (DNG)` / `RAW+JPG` / `JPG` Still Capture:** Full-resolution Adobe-compliant `.dng` + `Q96` JPEG saved directly to `DCIM/CamWiz/`.
- **Pro UX Basics:** Tap-to-focus reticle, pinch-to-zoom, gallery thumbnail preview, monochrome Settings bottom sheet, and 1-tap access to the **Phase 0 Hardware Probe**.

### What's Next (Phase 2)
- Manual **ISO, Shutter Speed, Focus, EV, Kelvin White Balance + Green/Magenta Tint**
- **One-tap Gray-Card WB calibration** + **per-lens 3×3 Color Correction Matrix (CCM)** to eliminate the yellow cast permanently
- Live **RGB Parade / Histogram / Zebras / Focus Peaking**
- Custom **`.cube` 3D LUT** support

## Phase 0 Verified Hardware Profile (`Nothing Phone 3a / A059 / Android 17`)
Result: **`26 passed · 0 warnings · 0 errors`** — see [docs/phone3a_probe_findings.md](docs/phone3a_probe_findings.md) and [docs/architecture_plan.md](docs/architecture_plan.md).

## Build From Source
```bash
./gradlew assembleDebug
# Output: app/build/outputs/apk/debug/app-debug.apk
```
