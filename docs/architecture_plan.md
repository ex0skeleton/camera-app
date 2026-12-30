# Architecture Plan: Color-Accurate Camera App for Nothing Phone (3a)

> [!IMPORTANT]
> **Critical Phase 0 Gate (Device Verification)**
> Public community reports for the **Nothing Phone (3a)** (Snapdragon 7s Gen 3) are mixed regarding whether third-party Camera2 access exposes `FULL` vs `LEVEL_3`, full `RAW_SENSOR` across all lenses, and auxiliary lens IDs (2x tele & ultrawide). Before writing the full pipeline, **Phase 0** runs a lightweight Camera2 Probe APK on your exact firmware to dump every supported hardware capability so every decision below is locked to real device limits.

---

## 1. Target Hardware Profile (Nothing Phone 3a)

| Component | Spec | Architectural Implication |
| :--- | :--- | :--- |
| **SoC / GPU** | Snapdragon 7s Gen 3 (4nm) / Adreno GPU | Plentiful power for real-time GLSL 3.2 color transforms, 4K HEVC encoding, and C++ RAW demosaicing. |
| **Main Rear** | 50 MP Samsung, f/1.88, 24mm, 1/1.57", PDAF, OIS | Primary high-quality sensor; supports optical stabilization. |
| **Telephoto Rear** | 50 MP Samsung, f/2.0, 50mm (2× optical), 1/2.74" | Needs its **own** color calibration profile (CCM + WB bias). |
| **Ultrawide Rear** | 8 MP Sony, f/2.2, 15mm, 120° FOV, 1/4.0" | Different sensor vendor (Sony vs Samsung) → distinct spectral response & noise profile. |
| **Front Camera** | 32 MP Samsung, f/2.2, 22mm, 1/3.44" | Stock caps front video at **1080p@30fps** (unlike 3a Pro's 4K). Crucial for mid-recording swap scaling. |
| **Rear Video** | 4K@30fps, 1080p@30/60fps, 1080p@120fps slow-mo | Encoder canvas must handle 4K rear ↔ 1080p front mismatch cleanly. |
| **Display** | 6.77" 10-bit AMOLED (2392×1080, HDR10+) | Viewfinder preview must explicitly manage `sRGB` vs `Display P3` color spaces so edits match reality. |
| **Stock Pipeline** | Nothing TrueLens Engine 3 + Ultra XDR | Likely source of warm/yellow AWB bias, lifted shadows ("foggy" look), and forced AI sharpening/denoise. |

---

## 2. Why Native Looks Yellowish / Foggy — And How We Beat It

A third-party Android camera app operates at the **Camera2 HAL boundary**, giving you two distinct ways to escape forced processing:

1. **Path A — RAW Bypass (`RAW_SENSOR` / Bayer DNG)** *(Best Quality, Zero AI)*
   - Captures un-demosaiced linear sensor data *before* the ISP applies aggressive tone mapping, Ultra XDR shadow lifting, plastic denoising, oversharpening, or warm AWB bake-in.
   - Our app owns the entire develop pipeline: black-level subtraction → demosaicing → calibrated CCM & white balance → tone curve → denoise/sharpen → encode.
2. **Path B — Minimal-ISP YUV/Surface Stream** *(Required for Video & Fallback Lenses)*
   - Explicitly disables vendor aesthetics on every `CaptureRequest`:
     - `CONTROL_EFFECT_MODE_OFF` & `CONTROL_SCENE_MODE_DISABLED`
     - `NOISE_REDUCTION_MODE_OFF` or `MINIMAL`
     - `EDGE_MODE_OFF` or `MINIMAL`
     - `TONEMAP_MODE_CONTRAST_CURVE` (custom linear/neutral curve instead of hazy auto-tone)
     - `COLOR_CORRECTION_MODE_TRANSFORM_MATRIX` (manual RGB gains + 3×3 matrix)
     - Optional `CONTROL_ENABLE_ZSL` toggle
3. **Path C — Opt-In Vendor AI (`CameraExtensionSession`)** *(Toggle Only)*
   - If the Phone (3a) exposes Camera2 Extensions (`EXTENSION_HDR`, `EXTENSION_NIGHT`, `EXTENSION_BOKEH`, `EXTENSION_FACE_RETOUCH`), expose them behind an explicit **off-by-default** toggle so you can still use vendor AI on the rare occasions you want it.

*(Quick physical sanity check during testing: rule out smudges/micro-scratches on the lens glass and ensure Android's Night Light / Reading Mode or warm display color preset isn't tinting playback.)*

---

## 3. High-Level System Architecture

Use **direct Camera2 API** (not CameraX alone), because CameraX abstracts away the low-level EGL texture routing, custom `CaptureRequest` matrices, RAW buffer scheduling, and persistent-encoder mid-recording camera swaps.

```mermaid
flowchart TD
    UI["UI Layer (Jetpack Compose)\nMinimal Viewfinder, Manual Dials, Scopes, Studio"]
    VM["CaptureOrchestrator / ViewModel\n(Kotlin Coroutines + StateFlow)"]

    subgraph CamEngine["Camera2 Hardware Engine"]
        Probe["Capability Probe\n(IDs, RAW, Concurrent, Extensions)"]
        Session["CameraDevice & Session Manager\n(Single / Logical / Concurrent)"]
        Req["CaptureRequest Builder\n(Manual 3A, Minimal ISP, CCM/WB)"]
    end

    subgraph ColorEngine["Color Accuracy Engine (GLSL + C++)"]
        Cal["Per-Lens Calibration Profiles\n(3x3 CCM, WB Bias, Black Level)"]
        Scopes["Live Scopes Compute\n(Histogram, RGB Parade, Zebras, Peaking)"]
        Shaders["OpenGL ES 3.2 Shader Pipeline\n(Linear Light → Matrix → Tone Curve → LUT)"]
    end

    subgraph StillPipe["Still Capture Pipeline"]
        RawCap["ImageReader (RAW_SENSOR)"]
        YuvCap["ImageReader (YUV_420_888)"]
        ExtCap["Extension Session (Optional AI)"]
        CppIsp["C++20 NDK RAW Engine\n(RCD Demosaic, Optional Burst Stack)"]
    end

    subgraph VideoPipe["Continuous Video Engine"]
        Tex["SurfaceTexture (OES)\n+ Last-Frame Freeze Buffer"]
        Comp["EGL/GLES 3.2 Compositor\n(Rotation, Mirror, Scale, Color Grade)"]
        VEnc["Persistent MediaCodec\n(H.265/HEVC High Bitrate)"]
        AEnc["Continuous AudioRecord\n+ MediaCodec AAC"]
        Mux["MediaMuxer\n(Single Monotonic Clock)"]
    end

    subgraph Storage["Storage & Non-Destructive Studio"]
        Store["MediaStore (DNG / HEIF / JPEG / MP4)"]
        Sidecar["Sidecar JSON Recipes\n(Room DB + Edit Params)"]
        Studio["Post-Processing Studio\n(Shared Shader / C++ Engine)"]
    end

    UI --> VM
    VM --> CamEngine
    Probe --> Session
    Session --> Req
    CamEngine --> ColorEngine
    ColorEngine --> Scopes
    Scopes --> UI

    Session --> RawCap & YuvCap & ExtCap
    RawCap --> CppIsp --> Store
    YuvCap --> Shaders --> Store
    ExtCap --> Store

    Session --> Tex --> Comp
    Cal --> Shaders
    Shaders --> Comp
    Comp --> VEnc --> Mux
    AEnc --> Mux
    Mux --> Store

    Store --> Sidecar --> Studio
    Studio --> Shaders
    Studio --> CppIsp
```

---

## 4. Deep Dive Into Core Subsystems

### 4.1 Color Accuracy Engine (Fixing Yellow Cast & Fog)
Most "yellowish" results come from two stacked errors: **warm AWB bias** (CCT drift) and **green-yellow tint drift** (G/M axis), compounded by **raised black levels** that look foggy/washed out.

- **Linear Working Space:** Convert sensor/YUV input to linear RGB *before* applying white balance gains, exposure, or color matrices.
- **Per-Lens Calibration Profiles:** Separate calibration table per physical lens (`main`, `tele_2x`, `ultrawide`, `front`):
  - 3×3 Color Correction Matrix (`CCM`)
  - Neutral RGB gain offsets (kills systematic yellow/green bias)
  - Black-level floor offset (removes the foggy lifted veil)
  - Optional lens shading / vignette map
- **One-Tap Neutral Calibration:** Point at a white/gray card (or neutral wall/paper) and tap *Sample WB*. The app computes exact `R/G/B` gains to neutralize both temperature (Kelvin) and tint (Green/Magenta), and lets you lock it for a whole shoot.
- **Anti-Fog Controls (Replacing Stock Dehaze):**
  - Explicit **Black Point** slider (0% to +8%) and **Local Contrast / Micro-contrast** slider instead of baked hazy HDR tone curves.
- **True-to-Output Scopes:**
  - Real-time **RGB Parade** / **Histogram** (computed on a downsampled GPU pass) so you can *verify* whites are equal R=G=B rather than trusting your eyes under changing ambient light.
  - **Zebras** (highlight clipping warning) and **Focus Peaking** (Sobel edge overlay).
- **Color-Managed Preview:** Match the viewfinder `EGLSurface` color space (`sRGB` or `Display P3`) and tag exported images/videos properly (`BT.709` full/limited range clearly declared—mis-tagged range is a common hidden cause of "foggy" Android video!).

### 4.2 Seamless Camera Swap While Recording (Front ↔ Rear & Lenses)
Naive Android apps fail here because:
- Rear shoots **4K@30fps** while Phone (3a)'s front shoots **1080p@30fps**.
- Rear and front have opposite rotation metadata (**90° vs 270°**).
- Stopping/restarting `MediaRecorder` breaks audio continuity and causes corrupted/mismatched MP4 concat headers.

**Our Solution: Persistent Encoder + EGL/GLES 3.2 Compositor**

```mermaid
sequenceDiagram
    participant U as User
    participant C as Orchestrator
    participant GL as EGL/GL Compositor
    participant Old as Rear Camera2
    participant New as Front Camera2
    participant Enc as Persistent MediaCodec + Muxer
    participant Mic as Continuous AudioRecord

    Note over Old,Mic: Recording active (single monotonic PTS clock)
    U->>C: Tap "Swap Camera"
    C->>GL: Freeze last rear frame (or start short crossfade)
    GL->>Enc: Keep feeding frames (no codec gap)
    Mic->>Enc: Keep streaming audio (zero interruption)
    C->>Old: Close old CaptureSession & CameraDevice
    C->>New: Open Front CameraDevice → new SurfaceTexture
    New-->>GL: First valid frame arrives
    GL->>GL: Apply Front rotation, mirror, aspect/scale matrix
    GL->>Enc: Resume live feed (matched to fixed canvas res)
    Note over GL,Enc: Output = 1 valid MP4, synced audio, fixed metadata
```

- **Two Runtime Strategies (auto-selected by Phase 0 Probe):**
  1. **Hot-Swap Mode (Guaranteed fallback):** Works on every device. Closes old camera while holding last frame in the GL texture buffer, opens new camera (~250–600 ms visual hold or quick dissolve). Audio never stops; encoder never restarts; single clean MP4.
  2. **Zero-Gap Concurrent Mode (If `getConcurrentCameraIds()` supports rear+front):** Both cameras stay open simultaneously (typically capped at 1080p/30 by ISP bandwidth). Swapping simply flips which `OES` texture ID the GL shader samples—**1-frame instant cut** (and unlocks optional PiP/dual-cam mode for free).
- **Resolution Matching (Locked: 1080p Matched Canvas):**
  - Lock the video encoder canvas to **1080p@30fps** so both rear and front cameras feed native-resolution frames with zero upscaling mismatch, lower thermals, and smaller files. (An optional 4K rear-only mode can still be offered when not swapping.)
- **Rear Lens Swapping (0.6× ↔ 1× ↔ 2×):** Uses `CONTROL_ZOOM_RATIO` on the logical multi-camera ID (if exposed smoothly without stutter) or routes through the same Hot-Swap compositor if exposed as separate physical IDs.
- **Stabilization Control:** Hardware OIS stays enabled; Gyro-EIS is a **toggle** (lets you avoid forced cropping or jittery "jelly" wobble when on a tripod or panning).

### 4.3 User-Controlled Post-Processing & Non-Destructive Studio
Instead of forcing one look forever, every photo can be shot clean and tuned later using the **exact same color engine**:

- **Capture Modes:**
  1. `RAW` — Saves sensor-native **DNG** + lightweight preview JPG. Zero vendor AI.
  2. `CLEAN` — Single-frame or optional multi-frame burst developed by **our** deterministic pipeline (no AI hallucination/plastic skin).
  3. `RAW + CLEAN` — Best of both: instant shareable photo + archival DNG.
  4. `AI (Vendor)` — Explicit opt-in toggle to vendor Camera2 Extensions when you want heavy night/HDR processing.
- **Non-Destructive Sidecar Recipe (JSON):**
  Every edited photo keeps its original DNG/source untouched and stores a tiny recipe:
  - White Balance (`kelvin`, `tint`)
  - Exposure, Contrast, Highlights, Shadows, **Black Point / Dehaze**
  - Custom Tone Curve points & 3D `.cube` LUT selection + intensity
  - Vibrance / Saturation, HSL color tweak (e.g., dial down yellow/orange cast selectively)
  - Chromatic / Luminance Denoise strength, Sharpening amount + radius
  - Lens Vignette / Distortion correction
- **Reusable Personal Presets:** Save your calibrated recipes (e.g., *"Neutral Daylight"*, *"Indoor Tungsten Fix"*, *"True Skin"*) and either apply them non-destructively at capture or batch-apply in the Studio.
- **Batch & Desktop Compatibility:** Because RAW saves standard Adobe-compliant **DNG**, you can also open the exact same files in **Lightroom, Darktable, or RawTherapee** if you ever want desktop editing.

### 4.4 Maximizing Raw Quality
- **Still Pipeline (C++20 NDK):**
  - Prefer high-quality **RCD** (Ratio Corrected Demosaicing) or **AHD** over fast bilinear demosaicing—eliminates color moiré and retains crisp micro-detail.
  - Optional **Deterministic Burst Stacking** (Phase 4): Align & merge 3–7 RAW frames in linear space for cleaner shadows & wider dynamic range *without* AI smudging or fake textures.
  - High-quality export options: `16-bit PNG`, `10-bit HEIF/AVIF` (if encoder supported), `JPEG Q95–Q98` (optional 4:4:4 chroma subsampling), or untouched `DNG`.
- **Video Pipeline:**
  - Configurable **HEVC (H.265) / H.264** bitrate (e.g., 40–100 Mbps for 4K, 20–40 Mbps for 1080p) far above stock compression limits.
  - Proper `MediaFormat` color keys (`COLOR_STANDARD_BT709`, `COLOR_TRANSFER_SDR_VIDEO`, explicit `COLOR_RANGE_LIMITED` vs `FULL`).
  - Optional **10-bit HLG / Log-like flat tone curve** in the GL shader for users who want to color-grade video externally (e.g., DaVinci Resolve).
  - Uncompressed/high-bitrate audio (48 kHz AAC 256–320 kbps, or optional PCM/WAV track option).

---

## 5. Tech Stack & Module Layout

| Layer | Choice | Why |
| :--- | :--- | :--- |
| **Language** | Kotlin + C++20 (NDK) | Kotlin for Android/Camera2/UI; C++20 for fast SIMD/NEON demosaicing, burst math, and color science. |
| **UI** | Jetpack Compose | Clean, high-contrast minimal UI with smooth gesture dials and zero layout lag. |
| **Camera API** | Direct `android.hardware.camera2` | Full control over `CaptureRequest` tags, physical IDs, RAW streams, and concurrent sessions. |
| **GPU / Video** | OpenGL ES 3.2 + EGL + `MediaCodec` / `MediaMuxer` | Best-in-class zero-copy interop with `SurfaceTexture` and `MediaCodec.createInputSurface()`. |
| **Persistence** | MediaStore + Room + JSON sidecars | Scoped-storage compliant, files visible in Gallery & pullable via USB; non-destructive recipes in app DB/sidecar. |
| **Concurrency** | Kotlin Coroutines + dedicated `HandlerThread`s | Keeps Camera2 callbacks, GL render thread, audio capture, and C++ RAW processing strictly lock-free and jank-free. |

```text
app/
├── probe/                 # Phase 0: Camera2 JSON capability dumper & diagnostics UI
├── camera/                # Camera2 session manager, lens switcher, 3A manual controller
├── video/                 # EGL compositor, AudioRecord, MediaCodec, MediaMuxer, swap controller
├── color/                 # CCM profiles, WB gray-card solver, GLSL shaders, .cube LUT parser, scopes
├── native/ (C++20 NDK)    # RAW unpacker, RCD demosaic, linear ISP pipeline, burst align/merge, DNG writer
├── studio/                # Non-destructive photo editor, recipe serializer, preset manager, exporters
├── ui/                    # Compose viewfinder, manual dials, lens bar, gallery, settings
└── data/                  # Room DB (recipes/presets/calibrations), MediaStore repository
```

---

## 6. Phased Implementation Roadmap

1. **Phase 0 — Device Capability Probe (1 day)**
   - Build & sideload a tiny diagnostic screen on your Phone (3a).
   - Export JSON report covering: `INFO_SUPPORTED_HARDWARE_LEVEL` per camera, exposed logical/physical IDs (Main/Tele/UW/Front), `RAW_SENSOR`/`RAW10` support, `getConcurrentCameraIds()`, max video sizes/FPS, available `CameraExtensionCharacteristics`, `NOISE_REDUCTION`/`EDGE`/`TONEMAP`/`COLOR_CORRECTION` modes, and `MediaCodec` HEVC/10-bit limits.
2. **Phase 1 — Core Viewfinder + Video with Mid-Recording Swap (MVP)**
   - Direct Camera2 preview through EGL/GLES 3.2 compositor.
   - Continuous audio + persistent `MediaCodec` H.265/H.264 encoder.
   - Working **Rear ↔ Front swap mid-recording** (Hot-Swap + Concurrent if supported) outputting a single synced MP4.
   - Manual resolution/bitrate/FPS controls + minimal ISP flags enabled.
3. **Phase 2 — Color Accuracy & Manual Pro Controls**
   - Manual ISO, Shutter Speed, Focus (with peaking), EV, Kelvin WB + Tint.
   - One-tap Gray-Card WB calibration + per-lens CCM/Black-Point profile editor.
   - Live RGB Parade / Histogram / Zebras + GLSL `.cube` LUT support.
   - Anti-fog tone curve + explicit `BT.709` range tagging.
4. **Phase 3 — RAW/DNG Capture & Custom C++ Develop Engine**
   - `RAW_SENSOR` capture (single frame + optional `RAW + JPG`) with `DngCreator` metadata.
   - C++20 NDK RCD demosaic + linear color matrix + calibrated export (16-bit PNG / HEIF / high-Q JPEG).
   - Pure *No-AI* photo workflow verified side-by-side against stock camera.
5. **Phase 4 — Non-Destructive Post-Processing Studio**
   - Built-in editor powered by the exact same GLSL/C++ engine.
   - Sidecar JSON recipes, custom presets, HSL yellow-cast fine-tuning, batch apply.
   - *(Optional)* Deterministic multi-frame RAW burst stacking (no AI).
6. **Phase 5 — Opt-In AI Toggle & Quality-of-Life Polish**
   - Optional `CameraExtensionSession` toggle (if exposed on Phone 3a).
   - Volume-key shutter, quick preset switcher, thermal/battery throttling warnings for long 4K recordings.

---

## 7. Key Verification & Testing Strategy

- **Color Accuracy Test:** Shoot a neutral white/gray card + colorful household objects in daylight, indoor LED, and tungsten against Nothing's stock camera; verify `R ≈ G ≈ B` on neutrals and inspect shadow lift (black floor) via RGB Parade.
- **Video Swap Stress Test:** Record a 5–10 minute clip while swapping Front ↔ Rear 15+ times; verify with `ffprobe` that there is 1 valid MP4, continuous timestamps, correct rotation flags, and zero audio drift.
- **Thermal / Frame-Drop Profiling:** Monitor dropped frame count, encoder queue latency, and skin temperature during sustained 4K@30fps recording with GL color grading enabled on Snapdragon 7s Gen 3.
- **Side-by-Side Detail & Noise Check:** Compare exported 100% crops of stock JPG vs our C++ RCD-demosaiced RAW to confirm elimination of AI smearing and oversharpening halos.
