# M2: align, merge and basic finish

**Date:** 2026-12-11
**Status:** Proposed, awaiting review
**Parent:** `2026-10-06-edgecam-architecture-design.md` (umbrella; sections 4 to 9 are binding).
**Depends on:** `2026-12-11-m1-calibration-design.md` section 6 (calibration store, schema 1, and the rules in 6.4 for using it) and the burst folder of `2026-10-06-m0-probe-capture-design.md` section 5.

## 1. Goal

A portable C++17/Halide library, `pipeline`, that turns a burst folder into:

1. a 16-bit linear DNG of the merged Bayer result, and
2. an 8-bit sRGB image (PNG and JPEG),

using HDR+-style tile alignment and robust frequency-domain temporal merging on Bayer data, followed by a basic finish; plus `pipeline-cli`, which runs it on a burst folder on the Mac, and an evaluation script that reports objective metrics on real bursts.

Built for two targets from one source: the host (`arm-64-osx`) and the phone (`arm-64-android`). Only the host build is run in M2; the Android build must compile and link, and its tests may optionally run on the phone over adb. JNI, the processing service and any phone-side use are M3.

Not in M2: exposure bracketing or HDR merging of different exposures (M3), motion metering and night tone mapping (M4), super-resolution (M5), chroma denoise, dehaze, chromatic aberration correction, hue-specific adjustments, lens distortion correction (the DNG's `OpcodeList3` warp is ignored and recorded), orientation (M3 rotates from the sensor orientation).

## 2. Facts this design rests on

| Fact (source) | Design consequence |
|---|---|
| Main RAW 4096x3072, 10-bit, white 1023, black 64, dynamic black about 64.6 to 64.9 per frame, CFA GBRG (`burst.json`, DNG tags) | Everything works on the four CFA planes (2048x1536 each); black is subtracted per frame and per CFA position from `dynamicBlackLevel` |
| RAW16 at 30 fps; bursts of up to 30 frames on disk (25.2 MB per frame) | Frame cap (default 15) and the memory budget in section 8 |
| RAW is denoised by the ISP; noise is correlated (M0 `rawIsClean`) | The merge's noise variance and its per-frequency shape come from the M1 calibration (`a`, `b`, `noiseShape`); the HAL `NOISE_PROFILE` is used only when the CLI is told to run without calibration, and the report says the result is uncalibrated |
| OIS works by default (measured over predicted RMS shift 0.30, rule revised in commit ea51d9d); requesting `LENS_OPTICAL_STABILIZATION_MODE = ON` disables it | Handheld bursts are assumed optically stabilised; alignment still runs on every tile (OIS does not remove hand rotation, rolling shutter or subject motion). The pipeline never captures, and no EdgeCam capture design may set `LENS_OPTICAL_STABILIZATION_MODE`; M3 inherits this |
| Configuration E long exposures: 7 or more queued requests of 1.5 s or longer make the HAL fail 5 of them; groups of at most 4 in flight succeed (2 s x 8 verified; untested above 2 s; commit f435373) | Not used by M2 (it reads finished bursts). Recorded so that M3/M4/M6 capture designs for Night and Astro stacking keep `maxRequestsInFlight <= 4` |
| Lens shading: contested (brief says applied; M0 flat field says not) | The finish applies the calibration's gain map only when the store says `rawShadingApplied == false` (M1 section 6.4); otherwise it skips and records why. The per-frame `shading_NN.bin` HAL map is never used, because it changes with the scene |
| Bursts carry `neutralPoint`, `colorGains`, `colorTransform` per frame; DNGs carry `ColorMatrix1/2`, `ForwardMatrix1/2`, `CalibrationIlluminant1/2` (21 = D65, 17 = A), `AsShotNeutral`, `DefaultCropOrigin (8, 8)`, `DefaultCropSize 4080x3056` | White balance and colour correction come from this metadata (section 6.6) |
| Real bursts already on the Mac in `~/EdgeCamData/bursts/`: a 30-frame night burst (ISO 25600, 50 ms, `2026-12-11_21-59-36`), six 30-frame handheld bursts (ISO 25600, 4 ms; three with OIS on, three with OIS off), 8-frame flat bursts at ISO 100 to 25600, 8-frame dark bursts at six ISOs | Real-data tests and the evaluation use them; synthetic bursts cover everything else. The HDR+ public dataset is not needed |

## 3. Decisions

| # | Decision | Reason |
|---|---|---|
| D1 | Toolchain on macOS: Halide 22 from Homebrew (`brew --prefix halide`), CMake and Ninja from the Android SDK CMake package, Apple clang for the host, the Android NDK from `~/EdgeCamTools/android-sdk/ndk/<version>` for arm64. C++17. GoogleTest, nlohmann/json and stb (`stb_image_write.h`) via FetchContent, each pinned by tag or commit and hash | Given in the brief; Homebrew provides the Halide 22.1 generator library for arm64 macOS; the SDK CMake satisfies Halide's minimum CMake |
| D2 | Halide generators are built for the host only, then AOT-compiled for `arm-64-osx` in the host build and for `arm-64-android` in the Android build. The Android build imports the host build's generators through Halide's generator package (`add_halide_generator(... PACKAGE_NAME EdgeCamHalideGenerators)`, `-DEdgeCamHalideGenerators_ROOT=pipeline/build/host`). One shared Halide runtime per target (`add_halide_runtime`), generators compiled without their own runtime | Halide 22's supported cross-compilation route; avoids duplicate runtime symbols |
| D3 | Manual Halide schedules only, written once per generator, parameterised by vector width; no autoscheduler | Reproducible builds and timings; the same schedule on both targets keeps behaviour identical |
| D4 | The library's input is in memory (`BurstInput`: one contiguous frame-major `uint16` buffer plus per-frame metadata); folder reading and output writing are a separate `io` component used by the CLI and tests | Umbrella section 5: input is frames plus metadata, calibration and parameters. M3's JNI fills the same struct without files |
| D5 | Minimal TIFF/DNG reader and writer of our own (uncompressed strips or tiles, 16-bit CFA), no libtiff | Android `DngCreator` writes plain uncompressed DNGs; our output is equally simple; no new native dependency for the phone |
| D6 | Algorithms follow Hasinoff et al. 2016 (HDR+) for alignment (4-level Gaussian pyramid of the 2x2-averaged Bayer image, tile search with L2 at coarse levels and L1 at the finest, three candidate initialisations from the coarser level) and merging (16x16 tiles per Bayer plane, overlapped by half with a raised cosine window, pairwise temporal Wiener shrinkage towards the reference in the DFT domain, then a spatial Wiener step). Demosaic is Malvar, He and Cutler 2004. Local tone mapping is exposure fusion (Mertens, Kautz and Van Reeth 2007) of two synthetic exposures, as HDR+ does. Clean-room from the papers only | Given in the brief; each step is published and testable on synthetic data |
| D7 | Integer offsets at every level, in units of the 2x2-averaged (grey) image, so every Bayer offset is even and the CFA phase is preserved | As in HDR+; sub-pixel residuals are absorbed by the Wiener shrinkage, and avoiding Bayer resampling keeps the merge exact for static scenes |
| D8 | Merge noise model: per tile and CFA plane, `sigma^2 = a_p s + b_p + dark_p` from the calibration (M1 section 6.4) at the reference tile's mean signal, multiplied per frequency by the calibration's `noiseShape` | The calibration measures the denoised RAW; `noiseShape` puts correlated noise power where it is |
| D9 | The 16-point 2D DFT is written in Halide as separable direct sums with a twiddle table; a radix-4 FFT is a later optimisation only if the measured merge time requires it | Correct first; the direct form costs about 14k multiply-adds per tile, which section 8 shows is affordable |
| D10 | White balance from the reference frame's `neutralPoint` (equal to the DNG `AsShotNeutral`); colour correction from the reference frame's `colorTransform` (the HAL's per-scene camera-to-linear-sRGB matrix). Fallback when `colorTransform` is absent: the DNG `ForwardMatrix1/2` interpolated by the neutral's correlated colour temperature, then the standard XYZ (D50) to linear sRGB matrix | The HAL matrix is per-scene and already matched to its own AWB; the DNG route is the documented fallback |
| D11 | The merged DNG holds the merged Bayer data before shading correction, scaled to 16 bits (black 0, white 65535); when the finish applied shading, the DNG carries the same gains as a standard `GainMap` opcode in `OpcodeList2` | Lossless for editors, and they reproduce the same shading correction |
| D12 | Without a calibration the CLI must be told so (`--no-calibration`); then the HAL `NOISE_PROFILE` is converted to `a`, `b` with a flat `noiseShape`, no hot pixel map and no shading, and the report marks the result uncalibrated. A calibration is never picked up implicitly | Umbrella: never guess, fall back and say so. M2 must run before the user's M1 session, on the provisional store or on nothing |
| D13 | Memory: tracked buffers have a budget of 1.2 GiB (default `memoryBudgetBytes`), leaving 0.3 GiB of the umbrella's 1.5 GB for Halide temporaries, code and the caller. The pipeline estimates its peak before starting and refuses with `kBudgetExceeded` rather than run out. Amendment (final review): the 0.3 GiB margin is not yet demonstrated. On the host, peak RSS minus the tracked peak measured 0.35–0.56 GB (section 14) | The phone limit is binding from M3; designing for it now avoids a rewrite |
| D14 | Frames: at most `maxFrames` (default 15) complete frames, the first ones in timestamp order; reference = the sharpest of the first 3; all frames must share exposure and ISO within 1% | HDR+ selects its reference from the first three frames; 15 frames x 25.2 MB fit the budget with room for the finish; mixed exposures are M3 |
| D15 | No global state in our code: no mutable statics, no singletons, all state in objects passed explicitly. The Halide runtime's process-wide thread pool is the one exception, documented and never configured from the library | Umbrella section 5; the phone and PC builds then behave the same, and two pipelines can run in one process |
| D16 | The library never throws across `runPipeline`; errors are `Status` values | JNI in M3 needs no exception translation |
| D17 | Evaluation metrics are objective and need no reference images: noise reduction on flat patches against the reference frame, alignment residual against the noise-predicted residual, wall time and peak resident memory on the host | The brief; the M7 benchmark comes later |

## 4. Structure

```
pipeline/
  CMakeLists.txt               targets below; options EDGECAM_BUILD_TESTS, EDGECAM_BUILD_CLI
  CMakePresets.json            host, host-debug, android-arm64
  cmake/Dependencies.cmake     GoogleTest, nlohmann/json, stb
  cmake/Halide.cmake           generator package, runtime, AOT libraries
  include/edgecam/
    calibration.h              from M1 (unchanged API)
    pipeline.h                 public API (section 5)
    io.h                       burst folder, DNG, PNG/JPEG
  src/
    calibration.cpp            from M1
    noise_model.{h,cpp}        calibration or HAL to per-plane variance and shape (section 7)
    hot_pixels.{h,cpp}         prediction and in-place correction
    memory.{h,cpp}             MemoryBudget, tracked Image<T>, the peak estimate
    reference.{h,cpp}          sharpness and reference choice
    align.{h,cpp}              pyramid driver over the Halide align generators
    merge.{h,cpp}              Halide merge driver
    finish.{h,cpp}             finish driver
    colour.{h,cpp}             white balance and matrices (D10)
    pipeline.cpp               runPipeline, report JSON
    tiff.{h,cpp}               TIFF/DNG reader and writer
    io.cpp                     burst folder loader, output writers
  generators/                  Halide generators (section 6)
  cli/main.cpp                 pipeline-cli
  tests/                       GoogleTest; tests/synthetic.{h,cpp} generates bursts
```

| Target | Kind | Built for |
|---|---|---|
| `edgecam_pipeline` | Static library: everything in `src/` and the AOT Halide libraries | Host and Android |
| `pipeline-cli` | Executable | Host and Android |
| `pipeline_tests` | GoogleTest executable; `ctest` labels `unit` and `realdata` | Host and Android |

Presets: `host` (RelWithDebInfo, `Halide_TARGET=arm-64-osx`, `build/host`), `host-debug` (Debug with AddressSanitizer and UndefinedBehaviorSanitizer, `build/host-debug`), `android-arm64` (NDK toolchain file, `ANDROID_ABI=arm64-v8a`, `ANDROID_PLATFORM=android-33`, `Halide_TARGET=arm-64-android`, `EdgeCamHalideGenerators_ROOT=${sourceDir}/build/host`, `build/android-arm64`). The Android preset requires the host preset to have been built.

## 5. Public API

```cpp
namespace edgecam {

enum class StatusCode { kOk, kInvalidInput, kUnsupportedCalibrationSchema, kCalibrationMismatch, kBudgetExceeded, kInternal };
struct Status { StatusCode code = StatusCode::kOk; std::string message; bool ok() const { return code == StatusCode::kOk; } };

enum class Cfa { kRGGB, kGRBG, kGBRG, kBGGR };

struct FrameMetadata {
    int64_t timestampNs = 0, exposureNs = 0;
    int iso = 0;
    std::array<float, 4> blackLevel{};                  // dynamic black, CFA position order
    int whiteLevel = 0;
    std::optional<std::array<double, 8>> halNoiseProfile;   // (S, O) pairs, CFA position order
    std::array<float, 3> neutral{};                     // neutralPoint (AsShotNeutral), camera R, G, B
    std::optional<std::array<float, 9>> colorTransform; // row-major, WB'd camera RGB to linear sRGB
};

struct DngColorInfo {                                   // from the reference frame's DNG
    std::optional<std::array<double, 9>> colorMatrix1, colorMatrix2, forwardMatrix1, forwardMatrix2;
    int calibrationIlluminant1 = 0, calibrationIlluminant2 = 0;
    std::array<int, 2> defaultCropOrigin{0, 0}, defaultCropSize{0, 0};   // (x, y), (width, height)
    std::string make, model, uniqueCameraModel;
};

struct BurstInput {
    std::string cameraId, model, buildFingerprint, sourceFolder;
    int width = 0, height = 0;
    Cfa cfa = Cfa::kRGGB;
    std::vector<uint16_t> pixels;                       // frames.size() * width * height, frame-major, row-major
    std::vector<FrameMetadata> frames;                  // timestamp order
    DngColorInfo color;
};

struct AlignParams { int searchRadiusCoarse = 4; int searchRadiusFine = 2; };
struct MergeParams { double temporalStrength = 8.0; double spatialStrength = 1.0; };
struct FinishParams {
    std::optional<double> brightness;                   // empty = auto (section 6.6 step 6)
    double maxAutoGain = 8.0, compression = 4.0, contrast = 0.2, sharpenAmount = 0.3, sharpenSigma = 1.0, shadingStrength = 1.0;
};
struct ModeParams {
    int maxFrames = 15;
    size_t memoryBudgetBytes = size_t(1288490189);      // 1.2 GiB
    AlignParams align; MergeParams merge; FinishParams finish;
    bool produceLinear = true, produceFinished = true;
};

struct LinearOutput {                                   // merged Bayer for the DNG
    int width = 0, height = 0;
    std::vector<uint16_t> pixels;                       // 0..65535, black 0
    std::optional<ShadingCalibration> appliedShading;   // set when the finish applied the gain map
};
struct FinishedOutput { int width = 0, height = 0; std::vector<uint8_t> rgb; };   // cropped, interleaved sRGB

struct PipelineOutput {
    Status status;
    std::optional<LinearOutput> linear;
    std::optional<FinishedOutput> finished;
    std::string reportJson;                             // section 6.8; present even on failure (with the error)
};

/** Takes ownership of the frames (they are corrected in place and released after the merge). calibration may be null
 *  (uncalibrated, D12). Never throws. */
PipelineOutput runPipeline(BurstInput&& burst, const Calibration* calibration, const ModeParams& params);

/** Peak tracked bytes for a burst of this size (section 8). */
size_t estimatePeakBytes(int width, int height, int frames, const ModeParams& params);
}
```

`io.h`:

```cpp
namespace edgecam {
/** Reads burst.json and the DNGs of the first maxFrames complete frames with files into out (no other frames are read). */
Status loadBurstFolder(const std::string& folder, int maxFrames, BurstInput* out);
Status writeLinearDng(const std::string& path, const BurstInput& burstMetadata, const FrameMetadata& reference, const LinearOutput& linear);
Status writePng(const std::string& path, const FinishedOutput& image);
Status writeJpeg(const std::string& path, const FinishedOutput& image, int quality);
}
```

`loadBurstFolder` keeps the frame metadata and `DngColorInfo` but not `pixels` of frames it skipped; `BurstInput` after `runPipeline` is moved-from.

Amendment (final fix wave):
- `BurstInput` gains `int framesAvailable = 0`: the number of usable frames in the source burst, which `loadBurstFolder` sets. 0 means `frames.size()`. It is reported as `burst.framesAvailable` (section 6.8).
- `loadBurstFolder` checks the first DNG's header against `burst.json` before it allocates the frame buffer.
- `statusCodeName(StatusCode)` is public, so the CLI and the library spell `error.code` the same way.
- `alignFrame` takes the noise model and the reference's mean black, which the zero-bias of section 6.4 needs.

## 6. Algorithms

Notation: frame `n`, raw pixel `(x, y)`, CFA position `p = 2 (y mod 2) + (x mod 2)`, plane coordinates `(u, v) = (x div 2, y div 2)`, plane size `W/2 x H/2` (2048x1536 on the main camera). The grey image `g(u, v)` is the mean of the four raw pixels of quad `(2u, 2v)` and has the plane size.

### 6.1 Selection and checks

1. `loadBurstFolder` takes frames with `complete` true, `dropped` false and a file, in timestamp order, up to `maxFrames`.
2. `runPipeline` checks: at least 1 frame; `pixels.size()` matches; every frame's exposure and ISO within 1% of the first (else `kInvalidInput` "mixed exposures are not supported in M2"); calibration identity and schema (M1 section 6.4; the loader already refused other schemas); uncalibrated runs need `halNoiseProfile` on the reference frame (else `kInvalidInput` "no calibration and no HAL noise profile"); `estimatePeakBytes <= memoryBudgetBytes` (else `kBudgetExceeded`, message gives both numbers and the largest frame count that fits).
   Amendment (Task 11): frames must also have even sizes of at least 16x16 (`kInvalidInput`), `shadingStrength` must be finite and >= 0 (`kInvalidInput`), and uncalibrated runs need `halNoiseProfile` on each of the first min(3, N) frames, because the check runs before the reference is chosen.
3. One frame: no alignment or merge; the finish runs on it (reported `framesMerged: 1`).

### 6.2 Hot pixels

For each calibration hot pixel that is hot at this burst's ISO and exposure (M1 section 6.4), every frame's value at that pixel is replaced by the mean of the middle two of its four same-colour neighbours at distance 2 (edge neighbours mirrored). In place, before anything else. Without a calibration, nothing is done (reported).

### 6.3 Reference frame

Sharpness of each of the first `min(3, N)` frames: mean of `(g(u+1, v) - g(u, v))^2 + (g(u, v+1) - g(u, v))^2` over the central half of the grey image. The reference is the sharpest; ties go to the earliest.

### 6.4 Alignment

Per alternate frame, against the reference, on grey images:

| Level | Size (main camera) | Made from | Tile | Stride | Distance | Search radius |
|---|---|---|---|---|---|---|
| L0 | 2048x1536 | grey | 16 | 8 | L1 (sum of absolute differences) | `searchRadiusFine` (2) |
| L1 | 1024x768 | L0, blur and decimate by 2 | 8 | 8 | L2 (sum of squared differences) | `searchRadiusCoarse` (4) |
| L2 | 256x192 | L1, twice | 8 | 8 | L2 | 4 |
| L3 | 64x48 | L2, twice | 8 | 8 | L2 | 4 |

- Blur before each decimation by 2: separable `[1 4 6 4 1] / 16`, edges clamped.
- Tile grids: at L1 to L3, tile `(i, j)` covers `[8i, 8i + 8) x [8j, 8j + 8)`, `i < ceil(width / 8)`. At L0 the grid is the merge grid: tile `(i, j)` covers `[8i - 8, 8i + 8) x [8j - 8, 8j + 8)` for `i = 0 .. W/16`, `j = 0 .. H/16` (257x193 on the main camera). Samples outside the image are clamped to the edge.
- Coarse to fine: L3 starts from offset 0. For each tile at a finer level, three candidates come from the coarser level: the coarser tile containing the tile's centre and its two nearest neighbours (horizontally and vertically, towards the centre's side), each offset multiplied by the level's downsampling factor (4, 4, 2). The candidate with the lowest distance at the finer level (radius 0) is the start; the search then covers the full square of the level's radius around it.
- Zero-bias (final review): after the L0 search, offset 0 is also scored; a tile keeps offset (0, 0) unless its best distance is lower than the zero distance by more than `0.15 x 256 x expected` (the residual normaliser below, at the tile's mean signal). This is what makes section 11's 'nothing better than zero → zero offsets' hold.
  Amendment (final fix wave): for a border tile, whose support is clamped, the threshold is multiplied by `sqrt(256 / n_eff)`, where `n_eff = (sum m)^2 / sum m^2` over the multiplicities `m` of the clamped samples (separable in x and y). The factor is 1 for every tile inside the image. The clamped row or column is counted up to 9 times, so the distance spreads about 2.3 times wider there, and without the factor about 1 % of the tiles of a static noise-only pair (all of them border tiles) wandered.
- Offsets are integers in grey pixels at L0; in raw pixels they are twice that.
- Output per frame: an offset field `(257 x 193 x 2)` int16, and the L0 distance per tile (mean absolute difference per pixel).

Alignment of one alternate frame needs only its own pyramid; pyramids are built and released one alternate at a time (section 8).

Alignment residual (reported, section 6.8): per tile, `residual = L0 mean absolute difference / expected`, where `expected = (2 / sqrt(pi)) * sigma_g`, `sigma_g^2 = F * sum_p sigma_p^2 / 16` evaluated at the tile's mean signal, `F` the calibration's `spatialCorrelationFactor` (1 uncalibrated). A perfectly aligned static tile has a ratio near 1.

### 6.5 Merge

On the four CFA planes. For merge tile `(i, j)` (the L0 grid) and plane `p`:

1. Window `w(t) = 0.5 - 0.5 cos(2 pi (t + 0.5) / 16)`, `t = 0..15`; 2D `w(t) w(s)`. With a stride of 8, the windows sum to exactly 1 everywhere.
2. For each frame `n`, the 16x16 plane patch at the tile's origin plus that frame's offset (zero for the reference), minus the frame's black for `p`, edges clamped; `T_n = DFT(w * patch)`, unnormalised, frequencies `k = (kx, ky)` in `-8..7`.
3. Signal `s` = mean of the reference patch (windowed mean, clamped at 0). Pixel variance `sigma^2 = a_p s + b_p + dark_p` (section 7). Per-frequency noise `N(k) = 36 sigma^2 S(j(k))`, where 36 is `(sum_t w(t)^2)^2`, `S` is the calibration's `noiseShape` and `j(k)` its radial bin (M1 section 6.5).
4. Temporal: for each alternate frame, `D = T_ref - T_n`, `A = |D|^2 / (|D|^2 + c N(k))` with `c = temporalStrength`, `T'_n = T_n + A D`. `T'_ref = T_ref`. `M = (1 / N) sum_n T'_n`.
5. Spatial: `M' = M |M|^2 / (|M|^2 + k_s f(k) N(k) / N)` with `k_s = spatialStrength` and `f(k) = |k| / 8` (0 at DC, 1 at the Nyquist frequency along an axis). This is our own simple frequency weighting; HDR+ describes the idea, not this formula. `k_s = 0` disables it.
6. Inverse DFT, divided by 256; the real part is the windowed merged patch; patches are summed into the output plane (overlap-add). The output is `float32`, DN above black, interleaved back into a `W x H` Bayer image.

**Amendment (Task 8, final review).** Step 2 becomes: "For each frame `n`, the 16x16 plane patch at the tile's origin plus that frame's offset (zero for the reference), minus the frame's black for `p`, edges clamped. `m_n` is the patch's plain (unwindowed) mean; it is removed before the window, as in M1 section 6.5, so that the bins of `noiseShape` mean the same here as where they were measured. `T_n = DFT(w * (patch - m_n))`, unnormalised, frequencies `k = (kx, ky)` in `-8..7`."
Step 4 gains: "Tile means are merged with the same pairwise rule as scalars: `d_n = m_ref - m_n`, `a_n = d_n^2 / (d_n^2 + c sigma^2 S(0) / 256)`, `m = (1 / N) sum_n (m_n + a_n d_n)` (`a_n = 0` when numerator and denominator are both 0, likewise for `A`). `sigma^2 S(0) / 256` approximates the variance of one frame's tile mean; because bin 0 of `noiseShape` is measured after mean removal it underestimates the noise power at DC for correlated noise (about 17 % on the provisional store), so means are rejected slightly more readily than the other frequencies. This replaces the DFT-domain DC merge of HDR+."
Step 5 gains: "The spatial step acts on `M` only; the tile mean `m` is not shrunk."
Step 6 becomes: "Inverse DFT of `M'`, divided by 256, plus `w(u) w(v) m`: the windowed merged patch. Patches are summed into the output plane (overlap-add) …" (rest unchanged).
Step 3's signal `s` is unchanged: the windowed mean `sum w w patch_ref / 64` of the reference patch before mean removal, clamped at 0.

Amendment (final fix wave): `noiseShape` values and `spatialCorrelationFactor` must be finite and greater than 0 in every ISO entry of the calibration. Otherwise `A` could fall outside [0, 1], so the run is refused with `kInvalidInput`.

The merge reads all frames of a tile at once from the frame-major input buffer; its Halide schedule computes tiles in rows in parallel and holds only per-tile spectra, never per-frame full-size intermediates.

### 6.6 Finish

Input: merged Bayer `m` (DN above black). Output: cropped 8-bit sRGB.

1. **Normalise**: `x = m / (white - black)`, using the reference frame's white and the mean of its four black levels.
2. **Shading**: if the calibration has `shading.status == "measured"` and `rawShadingApplied == false`, multiply by `gain_p(u, v)^shadingStrength`, bilinear on the grid (M1 section 6.3); otherwise skip and record the reason.
3. **White balance**: gains `(1 / neutral_R, 1 / neutral_G, 1 / neutral_B)` divided by the green gain, applied by CFA colour; then each value is clamped to at most 1 so clipped highlights stay neutral.
4. **Demosaic**: Malvar, He and Cutler 2004 (the published 5x5 filters for each missing colour at each CFA position), edges mirrored; output linear camera RGB, `float32`.
5. **Colour**: `colorTransform` (D10) applied per pixel; else the DNG fallback. Negative values clamped to 0.
6. **Brightness**: `Y = 0.2126 R + 0.7152 G + 0.0722 B`. Auto: `gain = clamp(0.18 / median(Y over 8x8 block means), 1, maxAutoGain)`; or `brightness` if given. Recorded.
7. **Local tone mapping** (exposure fusion): `short = srgb(clamp(gain Y, 0, 1))`, `long = srgb(clamp(compression gain Y, 0, 1))`; weights `exp(-(v - 0.5)^2 / (2 * 0.2^2))` per image, normalised to sum 1 (plus 1e-6); Laplacian pyramids of `short` and `long` blended with Gaussian pyramids of the weights, down to a smallest side of at most 32 pixels; collapse to `F`. Ratio `r = srgb_inverse(F) / max(gain Y, 1e-6)`; `RGB = clamp(RGB gain r, 0, 1)`. `compression = 1` gives `r` close to 1 (no local change).
8. **Encode and global tone**: sRGB OETF per channel, then `out = x + contrast (3x^2 - 2x^3 - x)`.
9. **Sharpen**: on `L = mean(R, G, B)` of the encoded image, `L' = L + amount (L - gauss_sigma(L))`; `RGB += L' - L`; clamp to [0, 1].
10. **Crop and quantise**: crop to `DefaultCropOrigin`/`DefaultCropSize` (4080x3056 at (8, 8)); `round(255 x)`. No dithering (deterministic output).

Pyramids use the same `[1 4 6 4 1] / 16` blur for down and up sampling.

### 6.7 Outputs

- **`merged.dng`**: 16-bit uncompressed CFA DNG, one IFD, full `W x H`, value `round(clamp(m / (white - black), 0, 1) x 65535)`, `BlackLevel 0`, `WhiteLevel 65535`, `CFAPattern` and repeat dim from the burst, `ColorMatrix1/2`, `ForwardMatrix1/2`, `CalibrationIlluminant1/2`, `AsShotNeutral` (reference frame), `DefaultCropOrigin/Size`, `Make`, `Model`, `UniqueCameraModel`, `Orientation 1`, `DNGVersion 1.4`, `DNGBackwardVersion 1.3`, `Software "EdgeCam pipeline <version>"`, `ExposureTime` and `ISOSpeedRatings` of the reference; `OpcodeList2` with one `GainMap` (opcode 9) per CFA position when shading was applied (`Top` and `Left` the CFA position offsets, `RowPitch` and `ColPitch` 2, the calibration grid with `MapSpacing` and `MapOrigin` in normalised image coordinates).
- **`final.png`**, **`final.jpg`** (quality 95): the finished image.
- **`report.json`**: section 6.8.

### 6.8 Report

`report.json` keys: `pipelineVersion`, `burst` (folder, `cameraId`, model, frames available, frames used with their indices, ISO, exposure), `referenceIndex`, `calibration` (`"none"` or `{source, createdAt, schemaVersion, warnings}`), `noiseModel` (`source`: `calibration` or `hal-noise-profile (uncalibrated)`, `isoUsed`, `clamped`), `hotPixels` (`corrected` count or `"no calibration"`), `shading` (`applied` bool, `reason`), `colour` (white balance gains, matrix source `colorTransform` or `dng-forward-matrix`), `brightnessGain`, `alignment` (per alternate frame: `medianResidualRatio`, `p90ResidualRatio`, `meanOffsetPx`, `maxOffsetPx`), `timingsMs` (load is the CLI's; `hotPixels`, `reference`, `align`, `merge`, `finishLinear`, `toneMap`, `finishOutput`, `total`), `trackedPeakBytes`, `estimatedPeakBytes`, `ignored` (`["shading_NN.bin HAL maps: scene-dependent", "DNG OpcodeList3 warp", "orientation"]`), `warnings`, and on failure `error` (`code`, `message`).

Amendment (final fix wave):
- **Units of the alignment offsets.** `meanOffsetPx` and `maxOffsetPx` are lengths `|offset|` in grey (plane) pixels, each 2 raw pixels. The search limit of section 14, ±340 raw, is ±170 grey px per axis.
- **`burst.framesAvailable`.** This is the number of usable frames in the burst: complete, not dropped, and with a file. `loadBurstFolder` records it in `BurstInput::framesAvailable` even when it loads fewer frames (`maxFrames`). `framesUsed` lists the frames actually used.
- **Shading without the finish.** When `produceFinished` is false (CLI `--no-finish`), `shading` is `{applied: false, reason: "finish not run"}`, because only the finish applies the gain map.
- **`error.code`.** It uses one vocabulary in the library and in `pipeline-cli`: lowerCamel, no `k` prefix (`invalidInput`, `unsupportedCalibrationSchema`, `calibrationMismatch`, `budgetExceeded`, `internal`). When the calibration loader refuses a store before the pipeline runs, the CLI reports the real cause: `calibrationMissing` (the folder or a file is absent), `calibrationCorrupt` (malformed JSON or binary) or `unsupportedCalibrationSchema`.

## 7. Using the calibration

Exactly M1 section 6.4, implemented in `noise_model.cpp`, `hot_pixels.cpp` and the finish:

| Item | Implementation |
|---|---|
| `a_p`, `b_p` at the burst ISO | Log-ISO interpolation, clamped outside the range (`clamped: true` in the report) |
| `dark_p(i, t)` | From `noise.darkCurrent` (zero when empty or when the burst exposure is at or below the entry's shortest) |
| Noise shape and correlation factor | Linear in the same interpolation weight |
| Hot pixels | The predicate with 5 sigma of the dark noise |
| Shading | Only when `measured` and `rawShadingApplied == false` |
| Identity | `cameraId`, model, width, height, CFA, white level must match; a different build fingerprint is a warning |
| Uncalibrated (D12) | `a_p = S_p (white - black)`, `b_p = O_p (white - black)^2` from the reference frame's `halNoiseProfile`; `noiseShape` all 1; factor 1 |

## 8. Memory and tile budget

Tracked buffers are allocated through a `MemoryBudget` that counts bytes, records the peak, and fails an allocation that would exceed the budget (`kBudgetExceeded`, no partial output). Halide-internal temporaries are bounded by the schedules (per-tile or per-row), not tracked, and covered by the 0.3 GiB margin (D13); the evaluation measures the real peak resident memory.

Main camera, `W x H = 4096 x 3072` (`P = W H = 12,582,912` pixels), `N` frames:

| Stage | Live tracked buffers | Bytes | N = 15 | N = 30 |
|---|---|---|---|---|
| A: align and merge | frames `2 N P`; reference and one alternate pyramid `2 x 2 (P / 4)(1 + 1/4 + 1/64 + 1/1024)`; offsets and distances `N x 257 x 193 x 8`; merged Bayer `4 P` | | 450 MB | 833 MB |
| B: finish | merged `4 P`; linear RGB `12 P`; `Y` `4 P`; two encoded exposures and two weights `16 P`, with their pyramids `x 4/3`; output `3 x 4080 x 3056`; linear output `2 P` when `produceLinear` | | 583 MB | 583 MB |

Frames are released when stage A ends. `estimatePeakBytes` returns `max(A, B)` from these formulas. Stage A grows by about 25.6 MB per frame. The default 15 frames peak at 583 MB tracked (stage B, with the linear output); 30 frames at 833 MB (stage A); the 1.2 GiB budget accepts up to 47 frames and refuses 48 or more.

Tile design summary: alignment and merge share one tile grid (16x16 grey or plane pixels, stride 8, 257x193 tiles); the merge's per-tile working set is `N x 4 planes x 256` complex values (about 245 KB at N = 30), held only while a tile row is processed. Compute per frame per tile is about 14k multiply-adds for the forward DFT (direct separable form), so the merge of 15 frames is about 41 G multiply-adds: a second or two on the host, the main candidate for the FFT optimisation in M3 if the phone's 4 s HDR budget needs it.

## 9. `pipeline-cli`

```
pipeline-cli <burst folder> --out <dir> (--calibration <camera folder> | --no-calibration)
             [--max-frames N] [--no-dng] [--no-finish] [--jpeg-quality Q] [--params <json file>]
```

`--params` overrides any `ModeParams` field by name (for example `{"merge": {"spatialStrength": 0}}`). Outputs `merged.dng`, `final.png`, `final.jpg` and `report.json` in `<dir>` (created). The CLI times its folder loading and adds it to the report. Exit codes: 0 success; 2 usage; 3 invalid burst (`kInvalidInput`, unreadable folder or DNG); 4 calibration refused (`kUnsupportedCalibrationSchema`, `kCalibrationMismatch`, or the loader's errors); 5 `kBudgetExceeded`; 1 anything else. The error message goes to standard error and into `report.json`. `--jpeg-quality` defaults to 95 (section 6.7).

Amendment (final fix wave): a failure to write an output file (`merged.dng`, `final.png`, `final.jpg`) exits 1 and adds the error to `report.json`. The writers return `kInternal` when a file cannot be created or written, and `kInvalidInput` only for a malformed image. Outputs written before the failure are left in place. The `error.code` spellings are those of section 6.8.

## 10. Evaluation (`tools/evaluate_pipeline.py`)

```
evaluate_pipeline.py --cli <pipeline-cli> --out <dir> --report docs/reports/M2-evaluation.md
                     (--calibration <camera folder> | --no-calibration) <burst folder> [...]
```

Per burst it runs the CLI under `/usr/bin/time -l` (macOS: wall time and "maximum resident set size" in bytes) and computes:

| Metric | Definition |
|---|---|
| Noise reduction | On the green plane at CFA position of the first G: `highpass_sigma(reference frame - black) / highpass_sigma(merged)`, where `highpass_sigma` is the standard deviation of a plane minus its 5x5 box mean, corrected by `sqrt(25 / 24)`; measured on the 32 flattest 64x64 patches (lowest high-pass energy relative to the noise model at their signal) and reported as the median. For flat-field bursts the central 512x512 is used instead. Shown with the ideal `sqrt(N)` |
| Alignment residual | From `report.json`: the median over alternate frames of `medianResidualRatio`, and the maximum `p90ResidualRatio` |
| Runtime | Wall time from `time -l`, and `timingsMs.total` |
| Peak memory | Maximum resident set size, and `trackedPeakBytes` |

The Markdown report has one row per burst and a header naming the calibration used; bursts without flat patches report "no flat patches".

## 11. Failure handling

| Failure | Behaviour |
|---|---|
| Burst folder unreadable, `burst.json` invalid, DNG not 16-bit CFA or size mismatch | `kInvalidInput` with the file name; CLI exit 3 |
| Fewer than 1 usable frame | `kInvalidInput` "no complete frames" |
| Mixed exposure or ISO | `kInvalidInput` |
| Calibration of another schema | Refused by the loader; CLI exit 4; never guessed |
| Calibration for another camera or sensor | `kCalibrationMismatch`; exit 4 |
| ISO outside the calibration | Runs; `clamped: true` and a warning |
| No calibration, no HAL profile | `kInvalidInput` |
| Budget exceeded | `kBudgetExceeded` before any work; exit 5 |
| Alignment finds nothing better than zero | Zero offsets; the Wiener shrinkage rejects mismatched content |
| `colorTransform` absent and no forward matrices | `kInvalidInput` "no colour matrix" |
| Internal error (Halide error code, allocation failure) | `kInternal` with the Halide error text; no output files written by the CLI |

## 12. Testing

| Level | Covers |
|---|---|
| Unit, host (`ctest -L unit`) | TIFF/DNG round trip and parsing of a DNG built byte by byte; burst folder loading, frame selection and every error; noise model interpolation, clamping, dark current and the HAL conversion; hot pixel prediction and correction; the memory estimate and budget refusal; reference selection; pyramid generator against a C++ reference; alignment recovers known integer shifts exactly (global and per-region) and is robust to noise; the DFT round trip and a delta's spectrum; merge of identical frames returns the reference (1e-3 DN); merge of pure noise lowers variance to between `1/N` and `2/N` without the spatial step; a moving object does not ghost; finish stages against hand-computed values (sRGB curve, white balance, matrix, Malvar against a C++ reference, crop size, shading flattening a vignette, tone mapping with compression 1 and 4); determinism (two runs bit-identical); `runPipeline` end to end on synthetic bursts; CLI exit codes |
| Real data, host (`ctest -L realdata`; skipped without `$EDGECAM_DATA`) | The night burst, a handheld burst and a flat burst run end to end with the provisional calibration and with `--no-calibration`; outputs open in Python (tifffile, Pillow); a flat burst's noise reduction is above 1.5 with 8 frames; the handheld burst's median residual ratio is at most 2 |
| Android | The `android-arm64` preset builds `pipeline_tests` and `pipeline-cli` as arm64 ELF executables; optionally the unit tests run on the phone with `adb shell` and pass |
| Python | `metrics.py` against synthetic arrays (high-pass sigma of white noise, flat patch choice, `time -l` parsing), and `evaluate_pipeline.py` end to end on a synthetic burst |

Synthetic bursts (`tests/synthetic.{h,cpp}` in C++, `tools/edgecam_tools/synth_burst.py` in Python) are built from a band-limited random scene with known per-frame integer shifts, optional moving regions, Gaussian noise of a chosen `a s + b`, and a matching calibration written with the M1 store format.

## 13. Acceptance

M2 is done when:

1. All unit tests pass in `host` and `host-debug` (no sanitizer reports); the `android-arm64` preset builds.
2. `pipeline-cli` runs on every pulled burst with the provisional M1 calibration (or the final one, if M1's user session is done) and with `--no-calibration`, writing a DNG that opens in Python and a PNG and JPEG of 4080x3056.
3. `docs/reports/M2-evaluation.md` exists, generated by `evaluate_pipeline.py` on the pulled bursts, with noise reduction, alignment residual, wall time and peak resident memory per burst; the 15-frame night burst's peak resident memory is under 1.5 GB on the host.
4. The report states plainly which calibration was used, whether shading was applied and why, and any burst whose metrics fall short of the real-data thresholds in section 12.

Work then stops for review before M3.

## 14. Risks

- **Halide cross-compilation details.** The generator-package route is Halide's documented way, but its exact CMake behaviour is verified in the first task with a trivial generator before any real one is written.
- **Merge time on the phone.** The direct DFT is about 41 G multiply-adds for 15 frames; fine on the host, perhaps 2 to 4 s on the phone. M3 measures it; a radix-4 FFT and fewer frames are the levers.
- **Correlated, denoised noise.** If the ISP's denoiser is strongly signal-dependent, `a s + b` with one shape per ISO will over- or under-shrink in places. The evaluation's noise reduction against `sqrt(N)` and visible ghosting show it; tuning is M4's job.
- **The shading decision.** If M1's user session says the RAW is already shaded, the provisional store (which says it is not) would have over-corrected corners in M2's test outputs. The report records which store and decision were used, so the M2 evaluation can be regenerated after M1.
- **Colour.** The HAL's `colorTransform` reflects its own tuning; without a ColorChecker no colour accuracy is claimed in M2.
- **Large offsets.** Four levels with radius 4 cover about ±340 raw pixels; faster hand motion fails gracefully (the shrinkage keeps the reference content) rather than ghosting.
- **Untracked memory (final review).** On the host, peak resident memory minus `trackedPeakBytes` measured 0.35–0.56 GB, and two runs of the same burst differed by up to 0.2 GB. D13 leaves only 0.3 GiB (322 MB) for everything untracked. At the default 1.2 GiB budget with tracked memory near the limit (30 frames, 833 MB tracked), the process would reach about 1.4 GB, close to the umbrella's 1.5 GB. No Halide `compute_root` intermediate is large enough to explain the gap. The suspects are allocator retention across the per-alternate pyramid allocate/free cycles, the Halide thread pool's stacks and per-thread tiles, and stb's in-memory PNG encode after `runPipeline` returns. **M3 must measure this on the phone and attribute it** (on the host with `footprint` or malloc zone statistics; on the phone with `dumpsys meminfo` or `/proc/self/status`). It must then either lower `memoryBudgetBytes` or remove the retention. Acceptance item 3 (the night burst under 1.5 GB) is still met on the host.
- **Linear DNG black level (final review, for M4).** The linear DNG has `BlackLevel 0` and clamps negative values at 0, so near black it loses the negative half of the noise. Low light will want a pedestal, for example `BlackLevel 4096` of 65535. That is a section 6.7 change for M4, not M2.
