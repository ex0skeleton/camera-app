# Nothing Phone (3a) — Phase 0 Probe Findings

Source report: `CamWiz_CameraProbe_20261231_003321.json`  
Result: **`26 passed · 0 warnings · 0 errors`** (`8.7 s` total runtime)

## Device Profile
- **Model:** Nothing `A059` (`Asteroids` / `AsteroidsIND`)
- **SoC / Board:** Qualcomm `SM7635` (`volcano` / `qcom`)
- **OS:** Android 17 (`SDK 37`), Build `C5.0-261106-1007` (Security Patch `2026-11-01`)
- **Display:** `1080×2392`, Wide Color Gamut = `true`, HDR = `true` (types `2, 3, 4`)

## Discovered Cameras (ALL `LEVEL_3`!)

| ID | Discovery | Facing | Lens | Aperture | CFA | Sensor Array | ISO (Max Analog) | RAW_SENSOR / DNG | P010 10-bit | 1080p120 | ISP Bypass |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **`0`** | Standard | BACK | Main 1× (`5.56mm`) | `f/1.88` | `GRBG` | `4080×3072` (`8.16×6.14mm`) | `50–51200` (`3200`) | **Yes** (`25 MB`) | **Yes** | **Yes** | `NR/Edge/CCM/TM` **ALL ✓** |
| **`1`** | Standard | FRONT | Selfie (`2.68mm`) | `f/2.2` | `GBRG` | `3280×2464` (`4.20×3.15mm`) | `50–76800` (`6400`) | **Yes** (`16 MB`) | **Yes** | No | `NR/Edge/CCM/TM` **ALL ✓** |
| **`2`** | **Hidden Aux** | BACK | Ultrawide 0.6× (`1.64mm`) | `f/2.2` | `RGGB` | `3280×2464` (`3.67×2.76mm`) | `50–800` (`800`) | **Yes** (`16 MB`) | **Yes** | No | `NR/Edge/CCM/TM` **ALL ✓** |
| **`3`** | **Hidden Aux** | BACK | Telephoto 2× (`7.10mm`) | `f/2.0` | `GBRG` | `4112×3088` (`5.26×3.95mm`) | `50–128000` (`8000`) | **Yes** (`25 MB`) | **Yes** | **Yes** | `NR/Edge/CCM/TM` **ALL ✓** |
| **`4`** | **Hidden Logical** | BACK | Multi-Cam (`0, 2, 3`, `0.6–10×`) | `f/1.88` | `GRBG` | `4080×3072` | `50–51200` (`3200`) | **Yes** (`25 MB`) | **Yes** | **Yes** | `NR/Edge/CCM/TM` **ALL ✓** |

## Critical Wins for Phase 1 Architecture
1. **True Zero-Gap Concurrent Video Swap CONFIRMED:** Pair `["0", "1"]` opened simultaneously at **`1920×1080`**! That means **1-frame instant Rear ↔ Front swap** with zero blackout on our locked **1080p matched canvas**.
2. **Fast Hot-Swap Fallback CONFIRMED:** `382 ms` average Rear→Front (`close 100 ms`, `open 13 ms`, first frame `~382 ms`).
3. **100% ISP-Bypass Confirmed on EVERY Lens:** `NOISE_REDUCTION_MODE_OFF`, `EDGE_MODE_OFF`, `COLOR_CORRECTION_MODE_TRANSFORM_MATRIX`, and linear `TONEMAP_MODE_CONTRAST_CURVE` were all honored!
4. **Full RAW + DNG on ALL 5 IDs:** Every sensor returned valid `RAW_SENSOR` frames (`whiteLevel=1023`, `blackLevel=[64,64,64,64]`, `DngCreator` init OK).
5. **Hardware Encoders:**
   - `c2.qti.hevc.encoder` & `c2.qti.hevc.encoder.hdr` — **HEVC Main10 / HDR10 / HDR10+**, up to **100 Mbps**, `1080p@128fps`, `4K@32fps`!
   - `c2.qti.avc.encoder` — up to **100 Mbps**, `1080p@120fps`, `4K@30fps`.
   - `AV1` hardware encoder: not present.
6. **Audio:** `PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED = true`, `48 kHz` stereo built-in mics!
7. **Vendor Control Keys Discovered:**
   - `org.codeaurora.qcamera3.sessionParameters.AICameraMode`, `enableMFNR`, `EnableIdealRAW`, `EnableSHDR`, `EnableQHDR`, `EnableAutoHDR`
   - `com.nothing.camera.videoDCG.enable` (Dual Conversion Gain video!)
   - `com.nothing.camera.sessionParameters.isDualVideoMode`
   - `com.vidhance.stabilizer.smarteis.enabled` & `com.vidhance.ois.active.enabled`

## Key Calibration & Edge Notes
- Each sensor has a **different CFA pattern** (`GRBG` Main, `RGGB` UW, `GBRG` Tele & Front) and **very different WB gains** (e.g., auto blue gain `1.97` on Main vs `1.16` on Tele), confirming we MUST maintain **per-lens calibration profiles**!
- Only `NIGHT` is exposed via Camera2 `CameraExtensionCharacteristics` (on `0` & `1`).
- `REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES` and `COLOR_SPACE_PROFILES` returned `null` (10-bit video is accessed via `YCBCR_P010` + `HEVCProfileMain10`).
- `SENSOR_INFO_TIMESTAMP_SOURCE` is `REALTIME` on **all 5 cameras** — ideal for drift-free audio/video sync!
