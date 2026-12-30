<div align="center">

<img src="assets/camwiz_logo.png" alt="CamWiz Logo" width="112" />

# CamWiz — Nothing Phone (3a)

Color-accurate Android camera app with **zero forced AI processing**, **user-controlled post-processing**, and **zero-gap Rear ↔ Front camera swapping** (1080p matched canvas).

<p>
  <a href="https://github.com/ex0skeleton/camera-app/raw/main/releases/CamWiz-v0.1.2-probe-debug.apk">
    <img src="https://img.shields.io/badge/DOWNLOAD%20APK-v0.1.2--probe-DC3A4B?style=for-the-badge&logo=android&logoColor=white" alt="Download Latest CamWiz APK" />
  </a>
  <a href="https://github.com/ex0skeleton/camera-app/releases">
    <img src="https://img.shields.io/github/downloads/ex0skeleton/camera-app/total?style=for-the-badge&color=121212&label=Release%20Downloads&logo=github" alt="Release Downloads" />
  </a>
  <a href="https://github.com/ex0skeleton/camera-app/actions">
    <img src="https://img.shields.io/github/actions/workflow/status/ex0skeleton/camera-app/release.yml?style=for-the-badge&color=121212&label=Release%20CI" alt="Release CI Status" />
  </a>
</p>

**[⬇️ Direct Download: CamWiz-v0.1.2-probe-debug.apk](https://github.com/ex0skeleton/camera-app/raw/main/releases/CamWiz-v0.1.2-probe-debug.apk)** · [GitHub Releases](https://github.com/ex0skeleton/camera-app/releases) · [GitHub Packages](https://github.com/ex0skeleton/camera-app/packages)

</div>

---

## Phase 0 Complete — Verified on Nothing Phone (3a) (`A059 / Android 17`)

**Result: `26 passed · 0 warnings · 0 errors`** — Full report in [docs/phone3a_probe_findings.md](docs/phone3a_probe_findings.md).

- **All 5 camera IDs are `LEVEL_3`:** `0` (Main), `1` (Front), `2` (Hidden UW 0.6×), `3` (Hidden Tele 2×), `4` (Hidden Logical 0.6–10×).
- **100% ISP-Bypass Confirmed** on all 5 IDs (`NR=OFF`, `Edge=OFF`, manual `CCM`, linear `Tonemap`).
- **Live `RAW_SENSOR` + `DngCreator`** confirmed on all 5 IDs.
- **Zero-Gap Concurrent Rear + Front (`0 + 1` at `1080p`)** confirmed live! (Hot-swap fallback: `382 ms`.)
- **HEVC Main10 / HDR10 / HDR10+** up to `100 Mbps`, `1080p@120fps` & `4K@30fps`.
- **`UNPROCESSED` 48 kHz stereo audio** supported.

## What Changed in `v0.1.2-probe`
- Warmer, richer **reddish gradient CamWiz logo** (keeping the playful white cartoonish camera icon).
- **Strictly monochrome Black / White / Grey in-app UI** (zero chromatic color inside the app).

## Build From Source
```bash
./gradlew assembleDebug
# Output: app/build/outputs/apk/debug/app-debug.apk
```

See [docs/architecture_plan.md](docs/architecture_plan.md) for the full multi-phase architecture.
