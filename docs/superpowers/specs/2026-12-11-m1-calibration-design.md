# M1: per-unit calibration

**Date:** 2026-12-11
**Status:** Proposed, awaiting review
**Parent:** `2026-10-06-edgecam-architecture-design.md` (umbrella). Builds on `2026-10-06-m0-probe-capture-design.md` and the measured facts in `docs/reports/M0-report.md`.
**Consumer:** `2026-12-11-m2-pipeline-design.md`. Section 6 of this document (the calibration store) is the contract between the two; the M2 spec repeats only what it consumes and points here.

## 1. Goal

Measure this one phone's sensor as it actually behaves and store the result where the pipeline can use it:

1. A noise model (variance against signal, per ISO and colour channel) fitted to what the RAW stream really contains, with a correction for spatially correlated noise, because M0 found the RAW is denoised by the ISP.
2. A hot pixel map with each pixel's dark excess as a function of exposure and ISO.
3. A lens shading check that settles whether the RAW already has shading applied, and, if it does not, a flat-field gain map.
4. A calibration store: versioned JSON plus binary maps, keyed by camera ID, exported and imported over adb, readable by the app (Kotlin), the PC tools (Python) and the pipeline (C++). The C++ loader refuses any schema version other than its own.
5. An M1 report.

Not in M1: colour checks (skipped and reported as skipped until a ColorChecker is available), the gray card check, any align or merge code (M2), JNI (M3).

## 2. Measured facts this design rests on

From `docs/reports/M0-report.md`, `~/EdgeCamData/profile/device_profile.json` and the pulled bursts in `~/EdgeCamData/bursts/`:

| Fact | Value | Consequence here |
|---|---|---|
| Main camera RAW | 4096x3072 RAW16, 10-bit, white 1023, black 64, CFA GBRG; dynamic black reported per frame (about 64.6 to 64.9) | Store keeps per-channel arrays in CFA position order; signal is always measured above the frame's dynamic black level |
| Burst rate | RAW16 at 30 fps, no drops | Calibration sets are ordinary bursts |
| Long exposure | Works to 2.0 s (main, `1999888448` ns) and 4 s (ultrawide) only through the stock Pro-mode vendor route, configuration E; longer undetermined; the standard keys stop at about 0.25 s | Dark ladder steps above the standard maximum use configuration E; the top step is the measured longest working exposure, never more |
| RAW is denoised | `rawIsClean = does_not_work`. Temporal variance over HAL `NOISE_PROFILE` prediction: 0.07 (ISO 100, PC), 0.17 (ISO 400, PC), 0.47 (ISO 1600), 0.88 (ISO 6400), about 1.0 (ISO 12800 and 25600). One-pixel neighbour correlations of frame differences are all under 0.012 | The noise model is fitted to measurements; the HAL profile is recorded beside it as `halRatio` but never used when a calibration exists. The correlation correction is measured as a noise power shape, not assumed |
| Long exposure queueing | With configuration E, when 7 or more requests of 1.5 s or longer are queued at once the HAL fails 5 of them; groups of at most 4 in flight succeed (2 s x 8 verified with groups of 6, 4, 3 and 1; commit f435373). `CaptureSettings.maxRequestsInFlight` enforces this. Untested above 2 s | Every configuration E capture in M1 sets `maxRequestsInFlight = 4` (decision D18) |
| Full-resolution RAW | Not available | Nothing in M1 |
| OIS | Measured as working by default (measured over predicted RMS shift 0.30, verdict rule revised in commit ea51d9d); requesting OIS ON disables it (slope 0.91) | Calibration captures never set `LENS_OPTICAL_STABILIZATION_MODE`. Nothing else: flats and darks are insensitive to motion |
| Lens shading | Advertised `lensShadingApplied = TRUE`. But the M0 flat set measured a RAW corner-to-centre ratio of 0.25 to 0.28 (`shadingApplied: false` in the evidence), and the HAL's own map for that same flat scene has corner gains of 3.2 to 3.8. Bursts now carry the preview shading map in `shading_NN.bin` and no DNG gain map. The saved map varies with the scene: about 1.05 at the corners for dark and low-light scenes, 2.9 for the OIS scene, 3.8 for the flat field | See section 5.4 and decision D7: the advertised flag and the measurement disagree, so M1 measures it, and the store records the answer the pipeline follows |
| HAL hot pixel correction | Undetermined (`frame metadata missing`; one 3-frame 2 s burst at ISO 1600 was saved) | M1's dark ladder captures a hot-pixel-mode comparison and re-decides the verdict on the PC |
| Stock night shots | ISO 36,096 to 64,000 at 1/13 to 1/5 s | Above the advertised ISO range (100 to 25,600). M1 calibrates the advertised range only; a burst above it uses the top entry and the pipeline reports the clamp |

## 3. Decisions

| # | Decision | Reason |
|---|---|---|
| D1 | Calibration is split: the phone only captures (burst folders, as in M0) and checks the scene; all fitting happens in Python on the PC; the result is pushed back as a store | Fits are easier to test, rerun and inspect on the PC; the phone never holds a burst on the heap (M0's hot pixel test hit the heap limit); the burst folder stays the contract (umbrella rule 1) |
| D2 | Capture flows reuse M0's `ProbeTest`/`ProbeRunner` machinery (setup prompts, timeouts, thermal pause, resume). `ProbeRunner` is generalised to write to a `ResultStore` interface that both `ProfileStore` and a new `CalibrationRunStore` implement | One tested runner instead of two; the existing probe tests and their tests are unchanged |
| D3 | Noise model: `variance(signal) = a * signal + b` in DN², signal in DN above the frame's dynamic black, one `(a, b)` per CFA position per calibrated ISO; interpolated between ISOs in log ISO | The linear shot-plus-read form is what HDR+ and the DNG noise profile use; per-channel because the four planes measured slightly different variances in M0 (`variancePerPlane`); log ISO because the gain steps are geometric |
| D4 | ISOs calibrated: 100, 200, 400, 800, 1600, 3200, 6400, 12800, 25600, filtered at runtime to the advertised range | M0 showed the denoising strength changes sharply between 1600 (0.47) and 6400 (0.88); one-stop steps keep interpolation error small |
| D5 | Several signal levels per ISO from flat fields at three exposures (centre at 15%, 40% and 75% of range), with the lens vignetting supplying a continuous spread within each frame (corners at about a quarter of the centre), plus a dark set for the zero-signal point | Three exposures times the vignetting spread cover roughly 4% to 75% of range without a test chart; the dark point pins `b` |
| D6 | Correlated noise is described by a measured noise power shape: the mean power of temporal noise in 8 radial frequency bins of a 16x16 raised-cosine-windowed DFT tile, normalised to mean 1 (`noiseShape`), plus a scalar `spatialCorrelationFactor`, the variance of a 2x2 in-plane box mean over `sigma^2 / 4`. M2's merge uses `noiseShape` per frequency; the scalar is the summary used in reports and the evaluation's expected noise reduction | M2 merges in the frequency domain on exactly that tile (section 6.5 of the M2 spec). A scalar alone cannot express that denoising moves noise power between frequencies; the 8-bin shape can, at no cost in the merge |
| D7 | Lens shading is decided by measurement. The flat field gives the RAW corner-to-centre ratio; the HAL map saved with the same flat burst gives the HAL's own correction. RAW is "shading applied" if the RAW ratio is at least 0.85; "not applied" if it is below 0.6 or if applying the HAL map would bring it within 35% of flat; otherwise inconclusive. When not applied, the store carries a flat-field gain map, and M2 applies it. When applied or inconclusive, M2 skips shading and records why | The brief says the HAL applies shading; the advertised flag says so too; but M0's flat field says otherwise (ratio 0.25 to 0.28, with the HAL map at 3.2 to 3.8 for that scene). The standing rule is to verify every hardware value at runtime. The saved per-burst HAL map is not used as the correction because it changes with the scene (1.05 in low light), so it cannot be trusted as a lens property |
| D8 | The gain map is the flat field's own inverse, per CFA channel, normalised so each channel's centre is 1, on a 64x48 grid | Per-channel maps also correct colour shading; normalising each channel to its own centre keeps the white balance at the centre unchanged; 64x48 is fine enough for a smooth lens falloff and only 48 KB |
| D9 | Hot pixels are stored sparsely: per pixel an exposure-independent offset and a rate per second, both at ISO 100 equivalent; the pipeline predicts the excess for any ISO and exposure as `(iso / 100) * (offset + rate * t)` and treats the pixel as hot when the excess exceeds 5 sigma of the dark noise | A single binary mask cannot say whether a pixel is hot at 1/20 s and ISO 25600 and at 2 s and ISO 1600 alike; a rate model can, and thousands of 12-byte records are tiny |
| D10 | Dark ladder: ISOs 1600, 6400, 25600 (within range) at 100 ms, the standard maximum exposure, 1 s and the longest working exposure (configuration E above the standard maximum); 6 frames each. Plus 6 frames at ISO 1600, longest working exposure, with `HOT_PIXEL_MODE_HIGH_QUALITY` | Three ISOs and four exposures separate offset from rate; the extra set lets the PC decide the M0 `halHotPixelCorrection` question that the probe could not |
| D11 | Frames per set: 4 for dark noise and flats, 6 for the ladder | Variance is averaged over thousands of pixels per signal bin, so 4 frames suffice; the hot pixel temporal median needs more. Total phone storage per session stays under 3 GB (section 5.5) |
| D12 | Colour checks are skipped and recorded as skipped with the reason "no ColorChecker available" | The brief and umbrella section 6 |
| D13 | A provisional calibration is fitted from the M0 bursts already pulled (6 dark sets, 6 flat sets, one 3-frame 2 s dark burst), marked `"source": "m0-probe-bursts"` | M2 needs a real-data calibration before the user can run the M1 capture session; this keeps every M2 task independent of the user |
| D14 | One fixture store (`testdata/calibration_v1/0/`) is checked in and read by the Python, Kotlin and C++ tests | The three readers are pinned to one file, so a schema drift fails a test in the language that drifted |
| D15 | The C++ calibration loader is built in M1 as the first piece of the `pipeline/` CMake project (no Halide yet), with GoogleTest from FetchContent | The brief puts the loader in M1; building the CMake skeleton here lets M2 start from a working project |
| D16 | No new Python dependencies: NumPy, tifffile, Matplotlib and pytest only | The fits are least squares and FFTs, which NumPy covers |
| D17 | Import goes through an `incoming/` folder that the app validates before it replaces the stored calibration; export is a copy of the store folder | adb cannot rename atomically, and a half-pushed or wrong-schema store must never replace a good one |
| D18 | Every capture that uses configuration E (ladder steps above the standard maximum, the `darkHq` set, long flat exposures at low ISO) sets `maxRequestsInFlight = 4`; standard-route captures keep the default | Measured HAL limit (section 2); 4 is the largest group verified. Exposures above 2 s are never requested in M1, so the untested range is not entered |

## 4. Modules and files

| Unit | File | Responsibility |
|---|---|---|
| `core` | `probe/ResultStore.kt` | Interface `saveTest`, `savedTests`; `ProfileStore` implements it; `ProbeRunner` takes it |
| `core` | `calibration/CalibrationPlan.kt` | Which sets to capture: ISOs, exposures, routes, levels, frame counts, bytes needed |
| `core` | `calibration/ExposureSolver.kt` | Flat-field exposure for a target level; tolerance check |
| `core` | `calibration/CalibrationRun.kt` | `calibration_run.json` schema and `CalibrationRunStore` (a `ResultStore`) |
| `core` | `calibration/CalibrationFile.kt` | The calibration store JSON schema (section 6), Kotlin side |
| `core` | `calibration/CalibrationStore.kt` | Load and validate a store; import from `incoming/`; summary rows for the UI |
| `camera` | `calibration/DarkNoiseStep.kt`, `DarkLadderStep.kt`, `FlatFieldStep.kt`, `CalibrationSteps.kt` | The capture flows, as `ProbeTest`s |
| `app` | `CalibrationScreen.kt`, `CalibrationViewModel.kt`; `MainActivity.kt` gets a third tab "Calibrate" | Run the flows; show the stored calibration |
| `tools` | `edgecam_tools/cfa.py` | CFA plane split for full frames; Android channel order to CFA position |
| `tools` | `edgecam_tools/noise_fit.py` | Block statistics, binning, the fit, noise shape, correlation factor, dark current |
| `tools` | `edgecam_tools/hotpixels.py` | Detection, offset and rate fit, the HAL hot pixel verdict rule |
| `tools` | `edgecam_tools/shading.py` | Flat-field grid, corner-to-centre ratios, the D7 decision, gain map |
| `tools` | `edgecam_tools/calib_store.py` | Write, read and validate a store (the Python reference implementation of section 6) |
| `tools` | `calibrate.py` | CLI: calibration run folder(s) or M0 profile evidence to a store |
| `tools` | `m1_report.py` | `docs/reports/M1-report.md` and plots in `docs/reports/m1/` |
| `tools` | `make_calibration_fixture.py` | Regenerates `testdata/calibration_v1/0/` |
| `tools` | `pull.sh` (extended) | `--calibration-runs`, `--delete-pulled-runs`, `--push-calibration DIR`, `--pull-calibration` |
| `pipeline` | `CMakeLists.txt`, `CMakePresets.json`, `cmake/Dependencies.cmake` | The C++ project skeleton (host presets only in M1) |
| `pipeline` | `include/edgecam/calibration.h`, `src/calibration.cpp` | The C++ loader |
| `pipeline` | `tests/calibration_test.cpp` | Loader tests on the shared fixture |
| repo | `testdata/calibration_v1/0/` | The shared fixture store |

## 5. Capture flows (phone)

All flows run on the camera chosen in the Calibrate tab (main by default; the ultrawide is optional). Every capture uses `BurstCapturer` exactly as M0 does: manual exposure and ISO, frame duration equal to the exposure (or the configuration E frame time), noise reduction, edge enhancement and hot pixel correction off unless stated, no OIS request, `persist = true`, no preview stream. Each flow is a `ProbeTest`; its `TestResult` evidence lists every set (section 5.6) and is saved in the run's `calibration_run.json`. A set whose burst saves fewer frames than requested is kept if at least 3 frames have DNGs (status `partial`), retried once if fewer, and recorded `failed` with the reason after that. A flow's verdict is `works` if every planned set is `ok` or `partial`, `inconclusive` otherwise; the PC tools use whatever sets exist.

### 5.1 Dark noise (`darkNoise`)

Setup: "Cover the rear cameras completely, in a dark room. Keep them covered until asked." Check: one metering frame at the highest planned ISO and 10 ms; centre patch signal above 19 DN (M0's `IspVerdict.MAX_DARK_SIGNAL_DN`) prompts once more ("It is not dark enough. Cover the lens fully and dim the room."), then the flow ends `inconclusive` "dark frames are not dark". Sets: per ISO, 4 frames at 10 ms.

### 5.2 Dark ladder (`darkLadder`)

Same setup and check. Sets: per ladder ISO and ladder exposure (D10), 6 frames. Exposures at or below the advertised standard maximum use the standard keys; longer ones use configuration E from `longExposure.evidence.bestConfiguration`, always with `maxRequestsInFlight = 4` (D18) (only if that is `E`; otherwise they are dropped and recorded "no long exposure route"). Then 6 frames at ISO 1600 and the longest ladder exposure with `HOT_PIXEL_MODE_HIGH_QUALITY` (kind `darkHq`). Timeout: frames x (frame time + 3 s) + 120 s, at least 10 minutes, as M0's hot pixel test.

### 5.3 Flat field (`flatField`)

Setup: "Open a blank white page on a laptop screen at full brightness. Lay two sheets of white paper on the screen and hold the phone's camera flat against the paper. Keep it there until asked." For each ISO and each level in (0.15, 0.40, 0.75): meter one frame at a starting exposure (the previous level's exposure scaled, or 10 ms), solve the exposure with `ExposureSolver` (linear in exposure), clamp to the camera's minimum and to the longest working exposure (configuration E above the standard maximum), capture 4 frames, and re-meter the first saved frame's centre patch. A set whose centre level is outside `[0.6, 1.4] x target` is retried once with the corrected exposure; then it is kept with status `outOfRange` and its measured level (the PC fit still uses it, because the fit needs signal spread, not exact levels). If the shortest exposure is still too bright for the 0.15 level at the highest ISO, the flow prompts once "Too bright at ISO <n>. Lower the screen brightness or add a sheet of paper." and retries.

The flat burst at the lowest ISO with an `ok` 0.40 set doubles as the shading check (section 5.4).

### 5.4 Shading check (PC, from the flat field)

From the 0.40 set at the lowest ISO where it is `ok` (falling back to the next ISO up):

1. Per CFA channel, the temporal mean of the frames minus the dynamic black, block-averaged on a 64x48 grid over the plane.
2. `rawCornerToCentre[p]`: the mean of the four corner grid cells over the mean of the central 2x2 cells.
3. `halMapCornerToCentre[p]`: the same ratio for the HAL map in that burst's `shading_00.bin` (17x13x4 float32 in Android channel order R, G_even, G_odd, B, mapped to CFA positions by `cfa.android_to_cfa_position`).
4. Decision (D7), using the minimum over channels of the RAW ratio `r` and the matching product `r * g` with the HAL ratio `g`:
   - `r >= 0.85`: `rawShadingApplied = true`.
   - `r < 0.6`, or `|r * g - 1| <= 0.35`: `rawShadingApplied = false`.
   - otherwise `null` (inconclusive, reason "flat field neither flat nor matched by the HAL map").
5. Gain map (D8): `gain[gy][gx][p] = centre[p] / cell[gy][gx][p]`, after a 3x3 median over the grid to suppress dust. Written whenever the flat field was measured; the pipeline uses it only when `rawShadingApplied` is `false`.

On M0's data this gives `false`: `r` is 0.25 to 0.28 and `r * g` is about 0.9.

### 5.5 Storage and session plan

| Session | Sets | Frames | Bytes (25.2 MB per frame) | Phone time |
|---|---|---|---|---|
| Dark (5.1 and 5.2) | 9 + 12 + 1 | 36 + 72 + 6 | about 2.9 GB | about 6 min |
| Flat (5.3) | 27 | 108 | about 2.7 GB | about 5 min |

Each flow checks free space for its whole plan before capturing (`BurstStore.requireSpace`) and refuses with the amount needed. Between sessions the user may pull and delete runs with `tools/pull.sh --calibration-runs --delete-pulled-runs`.

### 5.6 Calibration run folder

```
files/calibration/runs/<runId>/          runId = yyyy-MM-dd_HH-mm-ss of the run start
  calibration_run.json
  bursts/<yyyy-MM-dd_HH-mm-ss>/          ordinary M0 burst folders (frame_NN.dng, shading_NN.bin, burst.json)
```

`calibration_run.json`: `schemaVersion` (1), `runId`, `cameraId`, `appVersion`, `model`, `buildFingerprint`, `createdAt`, and `steps`: a map from flow name to the M0 `TestResult` shape. Each flow's `evidence.sets` is a list of:

| Field | Meaning |
|---|---|
| `kind` | `dark`, `ladder`, `darkHq`, `flat` |
| `iso`, `exposureNs` | Requested |
| `route` | `standard` or `E` |
| `targetFraction`, `measuredFraction` | Flats only: requested and metered centre level as a fraction of `white - black` |
| `hotPixelMode` | 0 (off) or 2 (high quality) |
| `folder` | Burst folder name under `bursts/`, or null |
| `framesRequested`, `framesSaved` | Counts |
| `status` | `ok`, `partial`, `outOfRange`, `failed` |
| `reason` | Null or a sentence |

## 6. Calibration store (the M1 to M2 contract)

### 6.1 Layout

```
<store root>/<cameraId>/
  calibration.json
  hotpixels.bin          present when hotPixels.status == "measured"
  shading_gain.bin       present when shading.status == "measured"
```

Store roots: on the phone `files/calibration/store/`, with pushes arriving in `files/calibration/incoming/`; on the PC `$EDGECAM_DATA/calibration/store/` (from a calibration run) and `$EDGECAM_DATA/calibration/provisional/` (from M0 data). The pipeline is given the camera folder (`<store root>/<cameraId>`).

### 6.2 `calibration.json`, schema version 1

Arrays marked "[4]" are per CFA position in the order (row 0, col 0), (row 0, col 1), (row 1, col 0), (row 1, col 1): the same order as `RawStats.patchPlanes`. For GBRG that is G, B, R, G.

| Key | Type | Meaning |
|---|---|---|
| `schemaVersion` | int | 1. Every reader refuses any other value |
| `cameraId` | string | Camera2 ID |
| `createdAt` | string | ISO 8601 UTC |
| `toolVersion` | string | `calibrate.py` version |
| `source` | string | `calibration-run` or `m0-probe-bursts` |
| `runIds` | string[] | Calibration runs (or M0 burst folders) used |
| `device.model`, `device.buildFingerprint` | string | From the bursts |
| `sensor.width`, `sensor.height` | int | RAW frame size |
| `sensor.cfa` | string | `RGGB`, `GRBG`, `GBRG` or `BGGR` |
| `sensor.whiteLevel` | int | |
| `sensor.blackLevel` | number[4] | Static black level |
| `channelOrder` | string | Always `cfaPosition` |
| `noise.model` | string | Always `variance = a * signal + b` |
| `noise.isos` | object[] | Non-empty, sorted by `iso`, unique ISOs. Fields below |
| `noise.isos[].iso` | int | |
| `noise.isos[].exposureNs` | int | Exposure of the dark set |
| `noise.isos[].a`, `.b` | number[4] | Variance in DN² = `a * s + b`, `s` in DN above black; both >= 0 |
| `noise.isos[].signalRangeDn` | number[2] | Signal span of the fitted points |
| `noise.isos[].points` | int | Signal bins used |
| `noise.isos[].fitRmsRelative` | number | RMS of `(fit - measured) / measured` over the bins |
| `noise.isos[].fitQuality` | string | `good` (<= 0.10), `fair` (<= 0.20), `poor` |
| `noise.isos[].spatialCorrelationFactor` | number | Section 6.5 |
| `noise.isos[].noiseShape` | number[8] | Section 6.5; mean 1 over the 256 tile frequencies |
| `noise.isos[].halRatio` | number or null | Measured variance over the HAL `NOISE_PROFILE` prediction at the 0.40 level; informational |
| `noise.darkCurrent` | object[] | Possibly empty, sorted by `iso` |
| `noise.darkCurrent[].iso` | int | |
| `noise.darkCurrent[].exposuresNs` | int[] | Ascending, at least 2 |
| `noise.darkCurrent[].varianceDn2` | number[4][] | Dark temporal variance per exposure |
| `noise.darkCurrent[].meanOffsetDn` | number[4][] | Dark mean minus the frame's dynamic black, per exposure |
| `hotPixels.status` | string | `measured`, `skipped` or `inconclusive` |
| `hotPixels.reason` | string or null | |
| `hotPixels.file` | string or null | `hotpixels.bin` when measured |
| `hotPixels.count` | int | Records in the file (0 if none) |
| `hotPixels.detectionSigma` | number | 8.0 |
| `hotPixels.isos` | int[] | ISOs of the ladder used |
| `hotPixels.maxExposureNs` | int | Longest ladder exposure used |
| `shading.status` | string | `measured`, `skipped` or `inconclusive` |
| `shading.reason` | string or null | |
| `shading.rawShadingApplied` | bool or null | D7 |
| `shading.rawCornerToCentre` | number[4] or null | |
| `shading.halMapCornerToCentre` | number[4] or null | |
| `shading.iso` | int or null | ISO of the flat used |
| `shading.file` | string or null | `shading_gain.bin` when measured |
| `shading.gridWidth`, `shading.gridHeight` | int | At least 2 when measured (`calibrate.py` writes 64 and 48; the test fixture uses 4 and 3), else 0 |
| `halHotPixelCorrection.verdict` | string | `works`, `does_not_work`, `inconclusive` (M0 rule, section 7.3) |
| `halHotPixelCorrection.reason` | string or null | |
| `halHotPixelCorrection.offCount`, `.onCount` | int | |
| `colour.status` | string | `skipped` until a ColorChecker is available |
| `colour.reason` | string | "no ColorChecker available" |
| `skipped` | object[] | `{item, reason}` for every skipped or inconclusive item, so the report and the app can list them |

Unknown keys are ignored by every reader (additions that old readers can skip do not need a new version); a missing required key, a wrong type or a wrong array length is an error. Any change that alters the meaning of an existing key increments `schemaVersion`.

### 6.3 Binary files

All little-endian.

`hotpixels.bin`:

| Offset | Type | Value |
|---|---|---|
| 0 | 4 bytes | ASCII `ECHP` |
| 4 | uint32 | Format version 1 |
| 8 | uint32 | Record count, equal to `hotPixels.count` |
| 12 | records | Each 12 bytes: uint16 `x`, uint16 `y`, float32 `offsetDn100`, float32 `rateDnPerS100`. Sorted by `y`, then `x`; `x < width`, `y < height`; no duplicates |

`shading_gain.bin`:

| Offset | Type | Value |
|---|---|---|
| 0 | 4 bytes | ASCII `ECSG` |
| 4 | uint32 | Format version 1 |
| 8 | uint32 | `gridWidth` |
| 12 | uint32 | `gridHeight` |
| 16 | float32 | `gridHeight x gridWidth x 4` gains, index `((gy * gridWidth) + gx) * 4 + p`, `p` in CFA position order; all finite and > 0 |

Grid point `(gx, gy)` sits at plane coordinates `(gx * (planeWidth - 1) / (gridWidth - 1), gy * (planeHeight - 1) / (gridHeight - 1))`, with `planeWidth = width / 2`, `planeHeight = height / 2`. Gains between points are bilinear.

### 6.4 How the pipeline uses the store (normative for M2)

| Quantity | Rule |
|---|---|
| Pixel variance at ISO `i`, exposure `t`, CFA position `p`, signal `s` | `a_p(i) * s + b_p(i) + dark_p(i, t)` |
| `a_p(i)`, `b_p(i)` between calibrated ISOs `i0 < i < i1` | `u = (log2 i - log2 i0) / (log2 i1 - log2 i0)`; `a = exp((1 - u) ln a0 + u ln a1)` when both are > 0, otherwise linear in `u`; same for `b`. `noiseShape` and `spatialCorrelationFactor` linear in `u` |
| ISO outside the calibrated range | The nearest entry is used unchanged and the pipeline report records `noiseModelClamped` with both ISOs |
| `dark_p(i, t)` | 0 if `noise.darkCurrent` is empty. Otherwise take the entry with the nearest ISO in log2; interpolate `varianceDn2[p]` linearly in `t` (clamped to the entry's span), subtract the value at its shortest exposure, clamp at 0, and multiply by `(i / entry.iso)^2` |
| Hot pixel at ISO `i`, exposure `t` | Hot if `(i / 100) * (offsetDn100 + rateDnPerS100 * t_seconds) > 5 * sqrt(b_p(i) + dark_p(i, t))` |
| Shading | Apply `shading_gain.bin` only if `shading.status == "measured"` and `rawShadingApplied == false`. Otherwise skip and record the reason (`raw already shaded`, `shading inconclusive`, `shading skipped`) |
| Schema | `schemaVersion != 1`: refuse, error `UnsupportedCalibrationSchema`, message names the found and expected versions |
| Identity | `cameraId`, `device.model`, `sensor.width`, `sensor.height`, `sensor.cfa` and `sensor.whiteLevel` must equal the burst's; otherwise refuse, error `CalibrationMismatch`. A different `buildFingerprint` is only a warning: a system update does not change the sensor, and re-calibrating is the user's choice |

### 6.5 Noise shape and correlation factor, exact definitions

Computed per ISO from the temporal noise of the 0.40 flat set (the dark set if that is unavailable): per CFA plane, `n = (frame_k - frame_{k+1}) / sqrt(2)` for consecutive saved frames, which removes the scene and fixed pattern.

- Tiles: 16x16 plane pixels on a stride-16 grid over the central 50% of the plane; each tile has its mean removed.
- Window: `w(x) = 0.5 - 0.5 * cos(2 * pi * (x + 0.5) / 16)`, `x = 0..15`, applied in both directions. This is the M2 merge window.
- `N(k) = DFT2(w * n_tile)`, unnormalised, `k = (kx, ky)`, `kx, ky` in `-8..7`.
- Radial frequency `f(k) = sqrt(kx^2 + ky^2) / 16` cycles per sample; bin `j = min(7, floor(f / (sqrt(2) / 16)))`.
- `P(j)` = mean of `|N(k)|^2` over all tiles, planes and `k` in bin `j`.
- `noiseShape[j] = P(j) / (sum_x w(x)^2)^2 / sigma^2`, where `sigma^2` is the mean per-pixel variance of `n` over the same tiles. By Parseval this has mean 1 when averaged over the 256 frequencies (each bin weighted by its frequency count), and is 1 in every bin for white noise.
- `spatialCorrelationFactor = var(B) / (sigma^2 / 4)` where `B` is `n` averaged over non-overlapping 2x2 in-plane blocks. 1 for white noise; above 1 when neighbours are positively correlated.

### 6.6 Noise fit, exact procedure

Per ISO and CFA plane:

1. Inputs: the ISO's dark set and flat sets (any status except `failed`), frames with DNGs only, black = each frame's `dynamicBlackLevel[p]` (else `blackLevel[p]`).
2. Per set, blocks of 32x32 plane pixels over the whole plane. Per block: `s` = temporal mean minus black, averaged over the block; `v` = mean over the block's pixels of the unbiased temporal variance after removing each frame's whole-plane mean deviation (the existing `stats.temporal_variance_detrended` definition). Blocks containing any sample at or above 0.95 x white, or any pixel whose temporal mean is more than 8 robust sigma from the block median, are dropped.
3. Bins: 24 log-spaced signal bins from 1 DN to 0.9 x (white - black). Blocks with `s < 1` form the dark bin. Per bin, the median `v` and the mean `s`; bins with fewer than 8 blocks are dropped.
4. Fit: weighted least squares of `v = a s + b` with weights `1 / v^2` (relative error); if `a` or `b` comes out negative it is set to 0 and the other refitted.
5. `fitRmsRelative`, `fitQuality`, `signalRangeDn`, `points` as in section 6.2. A fit with fewer than 3 bins is not stored: the ISO is left out of `noise.isos` and listed in `skipped`.

Dark current: per ladder ISO and exposure, the mean temporal variance and the mean offset over the whole plane, after excluding hot pixel candidates (step 2's rule).

### 6.7 Hot pixel map, exact procedure

From the ladder sets and the dark noise sets (10 ms, every ISO); for `m0-probe-bursts`, from M0's six 10 ms dark sets and the one 3-frame 2 s burst at ISO 1600, which together give two exposures at ISO 1600:

1. Per set, per pixel: temporal median of the frames minus the frame black; excess = that minus its plane's median of temporal medians. Robust sigma per plane: `1.4826 x MAD` of the temporal medians.
2. A pixel is a candidate if its excess exceeds `detectionSigma` (8) robust sigmas in any set.
3. Per candidate: normalise each set's excess by `iso / 100`, then fit `excess100 = offsetDn100 + rateDnPerS100 * t_seconds` by least squares over the sets (offset only if a single exposure is available, rate 0). Negative offsets or rates are clamped to 0.
4. Records sorted by `(y, x)`.

## 7. PC tools

### 7.1 `calibrate.py`

```
calibrate.py --runs <run folder> [<run folder> ...] --out <store root>
calibrate.py --from-m0 <device_profile.json> --bursts <bursts root> --out <store root>
```

Reads the run manifests (or, with `--from-m0`, the folders named in `rawIsClean.evidence.darkBursts` and `flatBursts` and the 2 s dark burst found by scanning the bursts root for camera-0 bursts at ISO 1600 with an exposure above 1 s), fits sections 6.5 to 6.7, makes the shading decision, decides `halHotPixelCorrection` from the `darkHq` set against the ladder set at the same ISO and exposure (M0 rule: `works` if off >= 20 and off >= 2 x on; `does_not_work` if both >= 20 and within 20%; else `inconclusive`; "no high-quality-mode frames" when there is no `darkHq` set), writes `<out>/<cameraId>/` through `calib_store.write_store`, validates it with `calib_store.validate`, and prints one line per ISO plus the shading and hot pixel summaries. It also writes a profile override for `halHotPixelCorrection` (source `pc`) through `edgecam_tools.overrides.write_overrides` when the verdict is not `inconclusive`. Exit 1 if validation fails or no ISO could be fitted.

### 7.2 `m1_report.py`

```
m1_report.py <store camera folder> --out docs/reports/M1-report.md [--plots docs/reports/m1]
```

Sections: "Source" (runs, device, fingerprint), "Noise model" (one row per ISO: `a` and `b` per channel, fit quality, `halRatio`, `spatialCorrelationFactor`; a plot of binned variance against signal with the fit, one per ISO), "Correlated noise" (the 8-bin shapes), "Hot pixels" (count, a histogram of rates), "Lens shading" (the decision, both ratios, a plot of the gain map's centre row), "HAL hot pixel correction", "Skipped" (every `skipped` entry, colour always among them). If the store's `source` is `m0-probe-bursts`, the report's first line under the title is "Provisional: fitted from the M0 probe bursts, not from a calibration run."

### 7.3 `pull.sh` additions

| Option | Action |
|---|---|
| `--calibration-runs` | Copy `files/calibration/runs/<runId>` to `$EDGECAM_DATA/calibration/runs/` for each run not already present |
| `--delete-pulled-runs` | With `--calibration-runs`: after pulling, for each run whose local file count and total bytes match the phone's, delete it on the phone; print what was deleted |
| `--push-calibration DIR` | `DIR` is a store camera folder; validates it with `calib_store.validate` first, then copies it to `files/calibration/incoming/<cameraId>/` |
| `--pull-calibration` | Copy `files/calibration/store/` to `$EDGECAM_DATA/calibration/phone-store/` |

## 8. App

A third tab, "Calibrate":

- Camera picker (main and ultrawide).
- "Stored calibration" card: from `CalibrationStore.load`, after `importIncoming` runs on screen open. Shows schema version, created, source, ISOs, hot pixel count, shading decision, HAL hot pixel verdict, skipped items. Or "No calibration for camera <id>". Or "Calibration schema <n> is not supported (this app reads schema 1)". Or the import problems, one per line, with "The previous calibration was kept."
- "Dark session" and "Flat session" buttons, each starting a new run with the matching flows (dark: `darkNoise`, `darkLadder`; flat: `flatField`); "Continue" resumes the most recent unfinished run (flows already saved are skipped, as in the probe). Setup prompts, progress, thermal pause and storage refusal behave as on the Probe tab.
- After a run: "Run <runId> saved. Pull it with tools/pull.sh --calibration-runs."

## 9. Failure handling

| Failure | Behaviour |
|---|---|
| Lens not covered, room lit | `inconclusive` "dark frames are not dark" after one re-prompt |
| Flat too bright at the shortest exposure | One re-prompt; then that set is `outOfRange` |
| Flat too dim at the longest working exposure | Set `outOfRange` with the measured level; the fit uses it if it has signal spread |
| Long exposure route missing (`bestConfiguration` not `E`) | Ladder steps above the standard maximum dropped, recorded "no long exposure route" |
| Fewer frames saved than requested | `partial` if at least 3; retry once otherwise; then `failed` |
| Not enough free space | Flow refused before capture with the bytes needed |
| Camera error | `does_not_work` with the code, as in M0 |
| App killed | Saved flows are kept in `calibration_run.json`; "Continue" resumes |
| PC: an ISO has too few bins | Left out of `noise.isos`, listed in `skipped` |
| PC: no shading flat available | `shading.status = skipped`, reason "no flat field at 40%" |
| PC: no ladder | `hotPixels.status = skipped` |
| Pushed store invalid or wrong schema | Kept in `incoming/`, not moved; the old store stays; the app lists the problems |
| Pipeline given a different schema | Refuses with `UnsupportedCalibrationSchema` (C++), never guesses |

## 10. Testing

| Level | Runs on | Covers |
|---|---|---|
| Python unit | PC | CFA mapping for all four patterns; noise fit recovers known `a`, `b` from synthetic vignetted flats within 3%; noise shape is flat (within 0.1) for white noise and the correlation factor is 1.667 ± 0.05 for noise filtered by [1 2 1]/4 horizontally; hot pixel offset and rate recovered within 10% with no false positives; shading decision on all three branches; gain map recovers a known vignette within 2%; store write, read and validate round trip, plus each validation error |
| Python end to end | PC | `calibrate.py` on a synthetic run (small DNG frames written with tifffile) produces a store that validates and matches the synthetic truth |
| Python on real data | PC | `calibrate.py --from-m0` on the pulled M0 bursts produces a valid provisional store with `rawShadingApplied == false` and ISO 1600 `halRatio` within 0.15 of the M0 phone value 0.47 |
| Kotlin unit (`core`) | PC | `ProbeRunner` against a fake `ResultStore`; `CalibrationPlan` ISO filtering, ladder routes, byte estimate; `ExposureSolver`; `CalibrationRunStore` round trip; `CalibrationStore` loads the shared fixture, refuses schema 2, rejects each corruption, imports only valid stores |
| C++ unit | PC | The loader on the shared fixture, a schema 2 copy, a missing file, a truncated binary, a wrong array length, a wrong magic |
| Instrumented (`camera`) | Phone, no scene setup | Each flow's evidence is complete and its sets point at existing burst folders (auto-confirmed prompts; verdicts may be inconclusive) |
| On the phone with the user | Phone | Section 11 |

## 11. What the user does

About 20 minutes:

1. Dark session: in a dark room, cover the rear cameras completely (a folded opaque cloth under a finger works); start "Dark session"; keep the phone still and covered for about 6 minutes.
2. Flat session: laptop screen showing a white page at full brightness, two sheets of white paper on it, phone camera flat against the paper; start "Flat session"; about 5 minutes. Dim the screen or add paper if asked.
3. Plug in the phone; the agent pulls, fits, pushes and reports.

## 12. Acceptance

M1 is done when:

1. All Python, Kotlin and C++ tests pass.
2. A provisional store from the M0 data exists at `$EDGECAM_DATA/calibration/provisional/0/` and validates in all three readers.
3. A calibration run from the user's sessions exists on the PC, `calibrate.py` turns it into `$EDGECAM_DATA/calibration/store/0/`, it validates in all three readers, and the app shows it after `--push-calibration`.
4. `docs/reports/M1-report.md` exists, generated by `m1_report.py` from that store, and lists colour as skipped.
5. The `halHotPixelCorrection` verdict is no longer "frame metadata missing": it is either decided or inconclusive with a measured reason.

Work then stops for review before M2 runs on the final store (M2 can already run on the provisional one).

## 13. Risks

- **The shading question is contested.** The brief says the HAL applies shading; the advertised flag agrees; M0's flat field disagrees. If the flat setup itself is uneven (screen falloff), the decision could be wrong. The rule compares against the HAL's own map from the same burst to guard against that, and the report shows both numbers. If the user's session gives `inconclusive`, M2 skips shading and says so.
- **Denoising may be signal-dependent in a non-linear way**, so `a s + b` may fit poorly at low ISO (M0 ratios 0.07 to 0.17). The fit quality is stored per ISO; if it is `poor`, the report says so and M2's merge still runs, using the measured points' fit.
- **Configuration E frames may lose metadata or fail when too many are queued** (M0's hot pixel test failed this way; the cause was found to be 7 or more queued requests of 1.5 s or longer). Captures keep at most 4 in flight (D18), and sets still tolerate partial bursts down to 3 frames.
- **Laptop PWM flicker** in the flat field adds frame-to-frame brightness changes; the detrended variance removes whole-plane changes.
- **ISO above 25,600** (stock night range) is not calibrated; M2 clamps and reports.
