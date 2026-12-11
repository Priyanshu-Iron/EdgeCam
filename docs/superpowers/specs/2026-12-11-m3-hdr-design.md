# M3: HDR mode

**Date:** 2026-12-11
**Status:** Proposed, awaiting review
**Parent:** `2026-10-06-edgecam-architecture-design.md` (umbrella; sections 4 to 10 are binding).
**Depends on:** `2026-12-11-m2-pipeline-design.md` (the `pipeline` library, its public API in section 5 and its algorithms in section 6; M2 is specified but not yet built, so M3 is designed against that specification and extends it), `2026-12-11-m1-calibration-design.md` section 6 (calibration store, schema 1), `2026-10-06-m0-probe-capture-design.md` section 5 (burst folder) and the measured facts in `docs/reports/M0-report.md`.

## 1. Goal

The first mode a person would use: point, press, get an HDR photo.

1. **Capture**: zero shutter lag (ZSL). A ring of identical, deliberately underexposed RAW16 frames runs behind the viewfinder; the shutter takes the newest of them, plus at most one longer exposure captured right after the press (bracketing).
2. **Processing**: the M2 pipeline on the phone, extended to fuse the long frame into the merged burst, to produce a gain map, and to rotate the result; reached through a thin JNI boundary (`pipeline-jni`) from a foreground service with a job queue saved to disk (`processing`).
3. **Output**: an Ultra HDR JPEG (an SDR JPEG with an embedded gain map, written with the platform `Bitmap`/`Gainmap` APIs) saved to the gallery; optionally the merged linear DNG.
4. **Camera UI**: the app opens on a full-screen camera; the M0/M1 developer screens move behind a gear. The visual design is settled in section 8.
5. **Measurement**: on the phone, shutter-to-result, shutter-to-shutter, stage timings and peak memory, and the umbrella's open question (section 10): whether the burst folder stays on the hot path. Section 9 fixes the rule that decides it.

Not in M3: Night, Astro and super-resolution modes (M4 to M6); any learned model (decision D4); exposure beyond the standard 0.25 s route (configuration E is not used); the front camera; video; a gallery of our own (the system gallery opens results); a radix-4 FFT for the merge (a follow-up only if section 9's measurement shows the merge alone breaks the budget).

## 2. Facts this design rests on

| Fact (source) | Design consequence |
|---|---|
| Main camera (resolved at run time by `CameraRoles`: largest back sensor) RAW16 4096x3072 at 30 fps, min frame duration 33.3 ms, white 1023, black 64, CFA GBRG (M0 report, `burst.json`) | ZSL frames are RAW16 at the largest RAW size; the ring frame duration is the RAW stream's minimum frame duration read from `StreamConfigurationMap`, never a constant; 25.2 MB per frame sets the memory plan (section 9) |
| Sustained repeating RAW16 at 30 fps alongside a preview stream: not measured (M0 measured bursts) | Measured in Task 15; the ZSL selector tolerates a slower ring by waiting for post-shutter frames (section 6.2) |
| OIS works by default; requesting `LENS_OPTICAL_STABILIZATION_MODE = ON` disables it (M0, commit ea51d9d; M2 section 2) | No M3 request sets that key |
| RAW is denoised by the ISP, noise is correlated; the noise model comes from the M1 calibration (M0 `rawIsClean`, M1 D6) | ZSL requests use the calibration captures' RAW-affecting controls (noise reduction, edge enhancement, hot pixel correction off) so the calibrated model applies (D6) |
| Lens shading: the M1 store decides; the per-frame HAL map is never used (M2 D11, section 6.6) | The in-memory path sends no shading maps; the lens shading map mode is off in ZSL requests |
| In-sensor HDR and dual gain: inconclusive (M0) | Umbrella fallback "HDR uses bracketing only" (D1) |
| Configuration E queueing limit `maxRequestsInFlight <= 4` (M1 D18) | Not entered: every M3 exposure is at most twice the RAW minimum frame duration, well inside the standard route |
| Full-resolution RAW does not work (M0) | Nothing in M3 |
| Ultra HDR (JPEG_R) advertised by the HAL up to 4096x3072 (umbrella section 3) | Not used: the HAL's JPEG_R is its own processing. EdgeCam builds its gain map itself and encodes with the platform API |
| Phone runs API 37; `Bitmap.setGainmap` and Ultra HDR JPEG encoding exist from API 34; the `mediaProcessing` foreground service type from API 35 | Platform gain map encoding (D14) and the service type (D17) need no compatibility shims on this phone; `minSdk 33` builds fall back as section 11 says |
| M2 pipeline: `runPipeline(BurstInput&&, const Calibration*, const ModeParams&)`, no global state, never throws, `Status` codes, tracked memory budget, report JSON; refuses mixed exposures; merge estimated at 2 to 4 s on the phone for 15 frames (M2 sections 5, 8, 14) | M3 extends the API (section 5.1) rather than wrapping it; the default HDR burst is 8 base frames plus one long frame |
| Umbrella budgets: HDR result under 4 s, shutter-to-shutter under 1 s, viewfinder 30 fps, peak native memory under 1.5 GB | Measured in Task 16 and reported as verdicts, never assumed |
| Umbrella M3 tooling column lists "LiteRT, model training setup" | Considered and declined for M3 (D4) |

## 3. Decisions

Each decision: what, why, and the cost if it turns out wrong.

| # | Decision | Why | Cost if wrong |
|---|---|---|---|
| D1 | HDR capture is a ZSL ring of identical underexposed RAW16 frames (HDR+, Hasinoff et al. 2016) plus at most one long frame captured after the shutter press | HDR+ keeps highlights by underexposing and recovers shadows by merging many frames; one longer frame adds shadow signal cheaply. M0 found no usable in-sensor HDR, so bracketing is the umbrella's named fallback | If the long frame ghosts or costs too much latency, `HdrSettings.bracket = false` gives pure HDR+; the report shows both |
| D2 | The long frame is fused per pixel by inverse-variance weighting (Hasinoff, Durand and Freeman 2010, "Noise-optimal capture for high dynamic range photography"; Granados et al. 2010), after alignment with the M2 aligner. Clipped quads and quads whose difference exceeds `motionSigma` standard deviations (smoothed over 3x3 quads) get no long-frame weight | Published, noise-optimal for linear sensors, and it reuses the calibrated noise model; the motion test is a standard consistency check | Per-pixel fusion is less robust than the tile Wiener merge: seams can appear at motion boundaries. The ghosting test (Task 2) and the reviewed photos catch it; the setting `bracket.enabled` turns it off |
| D3 | The exposure ratio between long and base frames is measured from the data (median of `long / base` over well-exposed pixels); the nominal `t x ISO` ratio is the fallback when fewer than 1000 pixels qualify | ISO linearity is not verified on this sensor; a 5% ratio error is a visible tone step | A flare-biased median could mis-scale; a warning is written when measured and nominal differ by more than 10% |
| D4 | Metering is rule-based Kotlin on RAW statistics (section 6.1). No LiteRT or other model in M3, although the umbrella lists LiteRT as M3 tooling | There is no training set; rules are testable on the Mac; nothing in the M3 outcome needs a model | Exposure choices may be worse than a learned AE (HDR+ uses one). `HdrMetering` is the only consumer of statistics, so a model can replace it later |
| D5 | Underexposure is capped at 3 stops (base exposure at least 1/8 of the "normal" exposure) | Matches M2's `maxAutoGain = 8`; beyond that, shadow noise dominates even after merging 8 frames | Extreme scenes (sun in frame) clip highlights; visible in the report's photos |
| D6 | ZSL repeating request: `TEMPLATE_PREVIEW`; `CONTROL_MODE_AUTO` with `CONTROL_AE_MODE_OFF` and our exposure, ISO and frame duration; AWB auto; AF continuous-picture; noise reduction, edge enhancement and hot pixel correction off; lens shading map mode off; OIS key never set. The viewfinder is brightened with `CONTROL_POST_RAW_SENSITIVITY_BOOST` inside the advertised range | The RAW then matches the calibration conditions; the boost is the documented Camera2 control for brightening processed outputs when AE is off | Preview is noisier than a stock camera's. If the HAL ignores the boost, the viewfinder is darker than the photo; a chip says so |
| D7 | The ring holds `baseFrames` frames (8 by default); the frame pool holds `2 x baseFrames + 1` RAW buffers (ring plus one shot of `baseFrames` + 1 long): 17 buffers, 428 MB by default. The shutter is enabled only when the pool can cover another shot | Bounds memory (section 9) and still allows two shots in quick succession | A third quick shot waits for the first job's pipeline. The developer setting allows up to 15 base frames (31 buffers, 781 MB), which leaves little of the 1.5 GB budget; Task 16 measures only the default |
| D8 | The reference frame is the sharpest of the 3 base frames nearest the shutter time (new `BurstInput::shutterTimestampNs`; 0 keeps M2's "first 3") | ZSL means the photo is the moment of the press | None beyond M2's |
| D9 | Two hot paths behind one input type: in-memory (frames passed through JNI) and burst folder (DNGs written, then loaded by the pipeline). In-memory is the default until Task 16 measures both and applies the rule in D10 | Umbrella section 4 trade-off; writing about 226 MB of DNGs probably costs more than a second | The default flips with one constant (`HdrSettings.DEFAULT_HOT_PATH`) |
| D10 | Rule: the burst folder stays on the hot path if, over at least 5 shots per path of the same scene, the median shutter-to-saved time of the folder path is at most 4.0 s and exceeds the in-memory median by at most 0.5 s. Otherwise in-memory is the default, and the burst folder is written only when "Keep input burst" (developer) is on | Keeps the umbrella's preferred contract (rule 1) when it is affordable; a fixed rule prevents choosing after the fact | A noisy measurement could pick the slower path by up to 0.5 s; the report shows both distributions |
| D11 | JNI boundary: metadata as the `burst.json` schema (JSON string), colour info as JSON, parameters as the CLI's `--params` JSON, pixels as direct `ByteBuffer`s; two phases (`prepare` copies, `run` processes) on an opaque handle; outputs copied into caller-provided direct buffers | Reuses parsers already tested by the folder path; frames go back to the pool as soon as they are copied; no `jnigraphics` | A JSON parse of a few ms and one extra copy (about 0.1 s for 9 frames); measured in the stage timings |
| D12 | `libedgecam_jni.so` is built by M2's `android-arm64` CMake preset (`ANDROID_STL=c++_static`) from a Gradle `Exec` task and packaged from `jniLibs`; no AGP `externalNativeBuild` | Reuses the Halide cross-compilation route M2 verifies; one `.so`, no `libc++_shared.so` | Gradle builds need `source tools/env.sh`; native rebuilds are driven by CMake, not AGP |
| D13 | The same JNI source is also built as a host `libedgecam_jni.dylib`, and the `pipeline-jni` module's JVM tests load it on the Mac | The Kotlin/C++ marshalling is verified without the phone | Host and Android JNI could differ in a platform detail; Task 15 runs the same test on the phone |
| D14 | Ultra HDR through `Bitmap` + `Gainmap` + `Bitmap.compress(JPEG, 95)`: single-channel gain map at 1/4 resolution per axis, `ratioMin = 1`, `ratioMax = maxBoost` (default 4, two stops of headroom), gamma 1, `epsilonSdr = epsilonHdr = 1/64`, `minDisplayRatioForHdrTransition = 1`, `displayRatioForFullHdr = maxBoost` | The brief: platform APIs, no vendor code; the platform writes the container (Ultra HDR XMP and, on newer releases, ISO 21496-1 metadata) | Platform encoder differences; every saved file is inspected (D16) and the job record says whether it is Ultra HDR; SDR JPEG is the fallback |
| D15 | The HDR rendition is defined by `boost = clamp((L + e) / (S + e), 1, maxBoost)` per 4x4 block, `L` the scene luminance after the brightness gain (1 = SDR white) and `S` the displayed linear luminance of the SDR result | Restores highlight contrast that the SDR tone map compressed, never darkens anything, and needs no second tone map | Shadows lifted by the SDR tone map stay lifted in HDR; block-level boosts can halo at sharp highlight edges (visible in review) |
| D16 | Orientation is applied by rotating the pixels natively; EXIF `Orientation` is 1. A minimal EXIF block is written by our own splicer right after the JPEG's SOI. Every saved file is inspected by our own parser (MPF image count, gain map XMP or ISO 21496-1 marker) | `ExifInterface` rewrites the file and may drop the gain map image; MPF offsets are relative to the MPF header, so inserting a segment before it keeps them valid | Our EXIF is minimal (no GPS, no maker notes) |
| D17 | Foreground service of type `mediaProcessing` (API 35 and up; `dataSync` below), one worker, one JSON file per job written atomically | `mediaProcessing` is the type made for this work; one file per job survives a crash at any point | None material on API 37 |
| D18 | Recovery after the process dies: folder jobs are re-queued (at most 2 attempts); in-memory jobs are marked failed with the reason "input was in memory when the app stopped" | Honest about what is lost | A shot can be lost if the process dies within its 3 to 4 s window on the in-memory path |
| D19 | Calibration: the app passes the validated M1 store for the shooting camera. Missing, invalid or refused (`kCalibrationMismatch`, schema) means the job is run explicitly uncalibrated (HAL noise profile, M2 D12), and both the job record and a viewfinder chip say so | A photo is still produced; nothing is picked up or substituted silently | Uncalibrated merges over- or under-denoise; the chip is the user's signal to calibrate |
| D20 | `kBudgetExceeded` is retried once with the frame count the pipeline reports as fitting; the retry reruns the same prepared job, it does not re-prepare (amended in M3 Task 5, ruling P1: the bridge refuses through `checkPipelineInput` before `runPipeline` consumes the burst, so a refused job keeps its frames) | The failure is predictable from M2's estimate and cheap to recover | One retry adds a second run's checks, not a second prepare |
| D21 | Pipeline memory budget on the phone: 768 MiB (805,306,368 bytes) | Pool 428 MB + pipeline + about 100 MB of output bitmaps stays under the umbrella's 1.5 GB | A future larger default burst would be refused; the estimate says by how much |
| D22 | `ZslSession` is a new class, not an extension of `CameraSessionController` | The controller's contract is single bursts with a waiting queue; changing it risks M0/M1 behaviour that is already tested on the phone | Some duplicated Camera2 plumbing (open, error mapping) |
| D23 | The in-memory path builds `DngColorInfo` from `CameraCharacteristics` with `DngCreator`'s conventions (8-pixel crop margin; `UniqueCameraModel` = model-manufacturer-brand, as in the pulled DNG `motorola edge 70-motorola-motorola`); Task 15 checks equality with the folder path on the phone | Both paths must give the pipeline the same input | A mismatch would change colour between paths; the phone test catches it |
| D24 | ZSL exposure per frame is at most the RAW minimum frame duration (33.3 ms here); the long frame at most twice that. A scene that needs more is shot at the maximum ISO and marked "exposure limited" | Keeps the viewfinder at full rate and handheld blur low; long exposures are Night mode's job (M4) | Very dark scenes look noisy in HDR mode; the chip says so |
| D25 | Metering runs on every 4th ring frame; a new plan replaces the current one only when it differs by more than 1/3 stop and at least 500 ms have passed since the last change | Keeps the ring's frames consistent so the shutter usually finds 8 matching frames | Slow reaction (up to 0.5 s) to sudden light changes |
| D26 | The camera UI shows only modes that exist (HDR in M3); developer screens (Probe, Capture, Calibrate, and a new Processing tab) sit behind a gear; portrait lock with icons that rotate | No fake buttons; the developer screens stay reachable without cluttering the camera | Users looking for Night find nothing until M4 |

## 4. Structure

```
settings.gradle.kts          include(":core", ":camera", ":pipeline-jni", ":processing", ":app")

core/                        (pure JVM, tests on the Mac)
  hdr/       SensorLimits, RawMeter, HdrMetering, HdrPlan, HdrTuning, HdrSettings(+Store), HdrParams,
             ZslSelector, FramePool, ZslRing, Orientation, PreviewSize, ZoomLabel
  color/     DngColorInfo, DngColor
  jobs/      JobRecord, JobStore, JobQueue, JobRunner, MemoryInputRegistry
  jpeg/      ExifSplicer, ExifFields, UltraHdrInspector, UltraHdrInfo
  BurstManifest.kt           FrameEntry gains `bracketRole` (optional; schema stays 1)
camera/
  FrameEntries.kt            capture result to FrameEntry (extracted from BurstCapturer, no behaviour change)
  hdr/       SensorLimitsReader, DngColorReader, ZslSession, HdrCamera, ZslHdrCamera, Shot, HdrBurstWriter
pipeline/                    (C++; M2 project)
  include/edgecam/pipeline.h FrameRole, shutterTimestampNs, BracketParams, GainMapParams, GainMapOutput, estimate overload
  include/edgecam/io.h       burstInputFromManifest, dngColorInfoFromJson/ToJson
  include/edgecam/params.h   applyParamsJson (moved from the CLI)
  include/edgecam/output.h   RgbaImage, toRotatedRgba, rotateGainMap
  src/bracket.{h,cpp}        long-frame normalisation, alignment, ratio, fusion driver
  src/gain_map.{h,cpp}       gain map driver
  generators/bracket_generator.cpp   hl_bracket_fuse
  generators/gain_map_generator.cpp  hl_gain_map
  jni/CMakeLists.txt         edgecam_bridge (static), edgecam_jni (shared)
  jni/bridge.{h,cpp}         JNI-free job object: prepare, run, result JSON, copies (host-tested)
  jni/jni_entry.cpp          JNI functions only
pipeline-jni/                (Android library, Kotlin)
  NativePipeline.kt, PipelineJob.kt, PipelineResult.kt
processing/                  (Android library)
  ProcessingHub, ProcessingService, HdrJobRunner, PipelineGateway, UltraHdrWriter, MediaSaver, ShotInput
app/
  camera/    CameraScreen, CameraViewModel, CameraUiLogic, ShutterButton, ThumbnailButton, ModeDial, StatusChips, LensToggle
  ui/        EdgeCamTheme
  DeveloperScreen.kt, ProcessingScreen.kt; MainActivity opens the camera
tools/
  pull.sh --jobs, edgecam_tools/m3_timing.py, m3_report.py
```

Module dependencies: `app -> camera, processing`; `processing -> pipeline-jni, core`; `camera -> core`; `pipeline-jni` depends only on `kotlinx-serialization-json`. `processing` exposes `pipeline-jni` and `core` as `api` dependencies. Capture (`camera`) never calls `processing` or `pipeline-jni` (umbrella rule 3): the app's view model hands a `Shot` to `ProcessingHub`, which queues a job.

Phone storage (all under `getExternalFilesDir(null)`, so `adb` reaches it): `jobs/<jobId>.json`, `hdr-inputs/<folder>/` (folder-path inputs, deleted after success unless kept), `bursts/` (kept input bursts are moved here, so `pull.sh --bursts` finds them), `hdr_settings.json`, `calibration/store/<cameraId>/` (M1). Results go to MediaStore `Pictures/EdgeCam/`.

## 5. Interfaces

### 5.1 Pipeline additions (C++)

```cpp
namespace edgecam {
enum class FrameRole { kBase, kLong };
struct FrameMetadata { /* M2 fields */ FrameRole role = FrameRole::kBase; };
struct BurstInput    { /* M2 fields */ int64_t shutterTimestampNs = 0; };   // 0: reference from the first 3 base frames (M2)

struct BracketParams { bool enabled = true; double clipFraction = 0.9; double motionSigma = 3.0;
                       double ratioTolerance = 0.1; double minRatio = 1.5; };
struct GainMapParams { bool enabled = true; double maxBoost = 4.0; int downscale = 4; double epsilon = 1.0 / 64; };
struct ModeParams    { /* M2 fields */ BracketParams bracket; GainMapParams gainMap; };

struct GainMapOutput { int width = 0, height = 0; std::vector<uint8_t> values;      // row-major, one channel
                       double ratioMin = 1, ratioMax = 4, gamma = 1, epsilonSdr = 1.0 / 64, epsilonHdr = 1.0 / 64; };
struct PipelineOutput { /* M2 fields */ std::optional<GainMapOutput> gainMap; };

struct PeakStages { size_t a = 0, b = 0, c = 0; };
PeakStages estimatePeakStages(int width, int height, int baseFrames, int longFrames, const ModeParams& params);
size_t estimatePeakBytes(int width, int height, int baseFrames, int longFrames, const ModeParams& params);  // max of the stages
// M2's 4-argument estimatePeakBytes stays and equals the overload with longFrames = 0.
}
```

`io.h` additions:

```cpp
/** Parses a burst.json document (M0 schema 1 plus the optional per-frame "bracketRole": "base" | "long") into out,
 *  without pixels. Every frame must be complete, not dropped, and in ascending timestamp order. */
Status burstInputFromManifest(const std::string& burstJson, const DngColorInfo& color, BurstInput* out);
Status dngColorInfoFromJson(const std::string& json, DngColorInfo* out);
std::string dngColorInfoToJson(const DngColorInfo& color);
```

`loadBurstFolder` (M2) reads `bracketRole`; `maxFrames` counts base frames only; long frames are always loaded.

`params.h`: `Status applyParamsJson(const std::string& json, ModeParams* params);` merges by field name (`{"bracket": {"enabled": false}}`), `kInvalidInput` "unknown parameter <dotted.name>" for unknown fields. Moved from the CLI; `pipeline-cli --params` keeps its behaviour and exit code 2.

`output.h`:

```cpp
struct RgbaImage { int width = 0, height = 0; std::vector<uint8_t> rgba; };      // A = 255
RgbaImage toRotatedRgba(const FinishedOutput& image, int degreesClockwise);       // 0, 90, 180, 270
GainMapOutput rotateGainMap(const GainMapOutput& map, int degreesClockwise);
uint8_t gainMapValue(double sceneL, double sdrS, double maxBoost, double epsilon); // section 6.5
```

Rotation convention (clockwise, as JPEG orientation is meant): 90 gives `out(x, y) = in(y, H - 1 - x)` with output `H x W`; 180 gives `out(x, y) = in(W - 1 - x, H - 1 - y)`; 270 gives `out(x, y) = in(W - 1 - y, x)`.

`runPipeline` changes (section 6.3): base and long frames are checked separately; the M2 error "mixed exposures are not supported in M2" becomes "base frames have mixed exposures"; new errors "at most one long frame" and "long frame ratio below <minRatio>"; with `shutterTimestampNs` set and more base frames than `maxFrames`, the base frames nearest the shutter are kept.

Report additions (M2 section 6.8 keys stay): `referenceRule` (`"first3"` or `"nearestShutter3"`), `bracket` (`present`, `used` (false when `bracket.enabled` is off), `longIndex`, `nominalRatio`, `measuredRatio`, `ratioUsed`, `ratioSource` `"measured"` or `"nominal"`, `longWeightFraction` (pixels with long weight above 0.5), `clippedFraction`, `motionRejectedFraction`), `gainMap` (`enabled`, `width`, `height`, `maxBoost`, `fractionBoosted` (blocks with a gain map value above 0)), `timingsMs.bracketAlign`, `timingsMs.bracketFuse`, `timingsMs.gainMap`.

Report notes (M3 Task 3): `burst.framesAvailable` (M2 6.8) counts base frames only, on success and on early errors: a long frame is not a merge candidate. `burst.buildFingerprint` is added. `referenceRule` is null until the checks have decided it. `bracket` is `{"present": false}` alone without a long frame; with one, `longIndex` and `nominalRatio` always, the fusion keys (and `realigned`, `alignPasses`, `converged`) null when bracketing is off (`used: false`). `timingsMs.bracketAlign` and `bracketFuse` are always written, 0 when bracketing did not run; the ratio measurements are timed in `bracketFuse`. A zero exposure or ISO on the long frame or the base frames is refused ("long frame ratio undefined: exposure and ISO must be positive"), since it makes the nominal ratio infinite. Uncalibrated, a fused long frame needs its own HAL noise profile. `bracket.present` and `longIndex` are set as soon as the roles are split, so a burst with a long frame that fails a later check still reports it (`nominalRatio` once computed). `bracket.seeded` says the first normalisation used the zero-field measurement (6.3 step 6.3). `hotPixels.corrected` stays the base frames' count of positions (the M2 unit); a fused long frame's positions, corrected at its own ISO and exposure, are `hotPixels.correctedLong` (absent otherwise). With a fused long frame, a budget refusal also says whether the run would fit with bracketing off ("with bracketing off it would fit (estimated peak <n> bytes)" or "would not fit either"). When the re-alignment cap stops the loop with the last measurement more than 2% from the ratio `l'` was normalised with, the report says `converged: false` and the warning "exposure ratio did not converge: measured <m> after <k> alignment passes, aligned with <r>" is added.

### 5.2 Bridge and JNI

`pipeline/jni/bridge.h` (no JNI types; host-tested):

```cpp
namespace edgecam::bridge {
struct Job;                                     // owns BurstInput, PipelineOutput, RgbaImage, rotated GainMapOutput, timings
std::unique_ptr<Job> prepareFromMemory(const std::string& manifestJson, const std::string& colorJson,
                                       const std::vector<const uint8_t*>& frames, size_t frameBytes, int64_t shutterNs);
std::unique_ptr<Job> prepareFromFolder(const std::string& folder, int64_t shutterNs);   // loads at most 64 base frames
void run(Job& job, const std::string& calibrationDir /* "" = uncalibrated */, const std::string& paramsJson, int rotationDegrees);
std::string resultJson(const Job& job);         // section 5.2 schema; valid after prepare (status only) and after run
std::string inputSummaryJson(const Job& job);   // {"frames": n, "longFrames": n, "width", "height", "cfa", "color": {...}}
bool copyRgba(const Job& job, uint8_t* dst, size_t capacity, int rowBytes);
bool copyGainMap(const Job& job, uint8_t* dst, size_t capacity, int rowBytes);
std::string writeLinearDng(const Job& job, const std::string& path);   // "" on success, else the message
}
```

A failed prepare still returns a `Job` whose `resultJson` carries the error; `run` on such a job does nothing.

Amendment (M3 Task 5, rulings P1 and P15): `pipeline.h` gains `Status checkPipelineInput(const BurstInput&, const Calibration*, const ModeParams&, std::string* reportJson = nullptr)`, every refusal `runPipeline` makes before it consumes the burst (sizes, roles, exposures, parameters, ratio, calibration schema and identity, HAL profiles, budget) without consuming it. `bridge::run` checks rotation, parameters and the calibration load, then calls it; any of these refusals leaves the burst in the `Job`, so `run` may be called again on the same job (for example with fewer frames or uncalibrated); a `checkPipelineInput` refusal carries its report. Once `runPipeline` has taken the burst, a further `run` does nothing. Calibration load errors are reported as `"calibration: " + message`, so the runner can tell them apart and fall back to uncalibrated (D19). `Job` is defined in `bridge.h` (so that `std::unique_ptr<Job>` can delete it); `bridge.h` adds `version()` and a `prepareFromMemory` overload taking one size per frame, which the JNI layer uses with each buffer's capacity (error "frame size <n> bytes, expected <m> (frame <i>)"). A JNI handle of 0 means the job could not be allocated; `resultJson(0)` reports `internal` "no job (out of memory)".

`resultJson`:

```json
{"status": {"code": "ok", "message": ""},
 "finished": {"width": 3056, "height": 4080},
 "gainMap": {"width": 764, "height": 1020, "ratioMin": 1, "ratioMax": 4, "gamma": 1, "epsilonSdr": 0.015625, "epsilonHdr": 0.015625},
 "linearAvailable": false, "rotationDegrees": 90,
 "timingsMs": {"prepare": 0, "pipeline": 0, "rotate": 0},
 "report": { "...": "M2 report object with the section 5.1 additions" }}
```

Status codes as strings: `ok`, `invalidInput`, `unsupportedCalibrationSchema`, `calibrationMismatch`, `budgetExceeded`, `internal`. `finished`, `gainMap` and `report` are `null` when absent.

Kotlin (`pipeline-jni`, package `com.edgecam.pipelinejni`):

```kotlin
object NativePipeline {
    fun load(libraryPath: String? = null)            // System.load(path) on the host, System.loadLibrary("edgecam_jni") on Android
    external fun version(): String
    external fun prepareMemory(manifestJson: String, colorJson: String, frames: Array<ByteBuffer>, shutterNs: Long): Long
    external fun prepareFolder(folder: String, shutterNs: Long): Long
    external fun run(handle: Long, calibrationDir: String, paramsJson: String, rotationDegrees: Int)
    external fun resultJson(handle: Long): String
    external fun inputSummaryJson(handle: Long): String
    external fun copyRgba(handle: Long, dst: ByteBuffer, rowBytes: Int): Boolean
    external fun copyGainMap(handle: Long, dst: ByteBuffer, rowBytes: Int): Boolean
    external fun writeLinearDng(handle: Long, path: String): String
    external fun release(handle: Long)
}
class PipelineJob internal constructor(handle: Long) : Closeable   // idempotent close; methods throw IllegalStateException after close
object PipelineJobs { fun prepareMemory(...): PipelineJob; fun prepareFolder(...): PipelineJob }   // require direct, native-order buffers of equal size
@Serializable data class PipelineResult(...)                          // parsed resultJson
```

No C++ exception crosses JNI (every entry point catches and converts to a status; `std::bad_alloc` becomes `internal` "out of memory"). A handle is a `Job*`; `release` deletes it; `PipelineJob` guarantees a single release.

### 5.3 Kotlin core types (selected)

```kotlin
data class SensorLimits(val exposureMinNs: Long, val exposureMaxNs: Long, val isoMin: Int, val isoMax: Int,
                        val rawMinFrameDurationNs: Long, val boostSupported: Boolean, val boostMin: Int, val boostMax: Int)
data class MeteringStats(val p99Max: Double, val clippedFraction: Double, val geoMeanMid: Double)
data class ExposurePart(val exposureNs: Long, val iso: Int)
data class HdrPlan(val base: ExposurePart, val long: ExposurePart?, val frameDurationNs: Long, val longFrameDurationNs: Long?,
                   val autoProduct: Double, val underexposureStops: Double, val previewBoost: Int,
                   val viewfinderDarker: Boolean, val exposureLimited: Boolean)
@Serializable data class HdrSettings(val baseFrames: Int = 8, val bracket: Boolean = true, val keepRaw: Boolean = false,
                   val keepInputBurst: Boolean = false, val hotPath: HotPath = DEFAULT_HOT_PATH, val maxBoost: Double = 4.0)
```

Job record: section 10. `DngColorInfo` uses exactly the JSON keys of `dngColorInfoFromJson`: `colorMatrix1`, `colorMatrix2`, `forwardMatrix1`, `forwardMatrix2` (9 numbers or null), `calibrationIlluminant1`, `calibrationIlluminant2`, `defaultCropOrigin` `[x, y]`, `defaultCropSize` `[w, h]`, `make`, `model`, `uniqueCameraModel`.

## 6. Algorithms

### 6.1 Metering (`RawMeter`, `HdrMetering`)

**Start.** A session starts at `HdrTuning.initialExposureNs` (10 ms, capped at the frame duration) and the minimum ISO; the first metered frame sets the plan with `plan` directly, later ones go through `update`.

**Statistics** from one RAW16 ring frame: quads at raw `(2 s i, 2 s j)`, `s = sampleStep = 8` (49,152 quads on the main camera). Each of the four values minus its CFA position's black (the frame's dynamic black), divided by `white - mean(black)`, clamped at 0. Per quad: `max` and `mid` (mean of the four). Outputs: `p99Max` (99th percentile of `max`, nearest rank), `clippedFraction` (quads with `max >= 0.98`), `geoMeanMid = exp(mean ln(max(mid, 1e-4)))`.

**Plan**, with the current exposure `E0 = t0 x iso0` (ns x ISO) and `HdrTuning` defaults:

1. `E_auto = E0 x targetMid / geoMeanMid`, `targetMid = 0.12`.
2. `E_hi = E0 x 0.5` if `clippedFraction > 0.01`, else `E0 x 0.85 / max(p99Max, 1e-4)`.
3. `E_short = clamp(min(E_auto, E_hi), E_auto / 2^3, E_auto)` (D5).
4. Split: `tCap = rawMinFrameDurationNs` (clamped to `exposureMaxNs`); `t = clamp(E_short / isoMin, exposureMinNs, tCap)`; `iso = clamp(round(E_short / t), isoMin, isoMax)`. `exposureLimited` when the unclamped ISO exceeds `isoMax`. `E_act = t x iso`.
5. Long frame: `under = E_auto / E_act`. If `under >= 2` and bracketing is on: `ratio = clamp(2^ceil(log2 under), 2, 8)`, `E_long = E_act x ratio`, split as in step 4 with `tCap = 2 x rawMinFrameDurationNs` (D24); keep it only if `E_long,act / E_act >= 1.5`. Long frame duration `max(rawMinFrameDurationNs, t_long)`.
6. Preview boost: `need = 100 x E_auto / E_act`; `previewBoost = clamp(round(need), boostMin, boostMax)` when supported, else 100; `viewfinderDarker` when unsupported and `need > 126`, or when `need > boostMax x 2^(1/3)`.
7. Hysteresis (D25): `update` returns a new plan only if `|log2(E_act,new / E_act,current)| > 1/3` and at least 500 ms have passed since the last change; otherwise the current plan stays.

Worked examples (limits: exposure 18,500 ns to 250 ms, ISO 100 to 25,600, min frame duration 33,333,333 ns, boost 100 to 3199):

| Case | Input | Plan |
|---|---|---|
| Even light | `t0` 10 ms, ISO 100, mid 0.06, p99 0.5, clipped 0 | `E_auto` 2e9, `E_hi` 1.7e9; base 17 ms ISO 100; no long frame; boost 118 |
| Bright window | same `t0`, mid 0.03, p99 1.0, clipped 0.05 | `E_auto` 4e9, `E_hi` 5e8; base 5 ms ISO 100; long 40 ms ISO 100 (ratio 8); boost 800 |
| Dark room | `t0` 33,333,333 ns, ISO 6400, mid 0.001, p99 0.01, clipped 0 | base 33,333,333 ns ISO 25,600, exposure limited; long 66,666,666 ns ISO 25,600 (ratio 2.0); boost 3000 |

### 6.2 ZSL ring and frame selection

- `ZslSession` streams: the preview `Surface` (largest 4:3 `PRIVATE` size up to 1920x1440, `PreviewSize.choose`) and a `RAW_SENSOR` `ImageReader` at the largest RAW size (`BurstCapturer.streamSize`), `maxImages = 4`.
- Each RAW image is copied (rows compacted, native byte order) into a buffer from `ZslRing.bufferForNext()` on the camera thread and the image closed at once; the capture result is paired by sensor timestamp (`FramePairing`), giving a `FrameEntry` (`FrameEntries.fromResult`) and the `TotalCaptureResult` (kept for `DngCreator` on the folder path). Every 4th frame is metered on the same thread before the next copy.
- The ring keeps the newest `baseFrames` entries; when the pool is empty the oldest ring entry's buffer is reused.
- **Shutter** at `shutterNs = SystemClock.elapsedRealtimeNanos()` (the sensor timestamp base is REALTIME, umbrella section 3):
  1. If the plan has a long frame, one RAW-only capture request with the long exposure is submitted at once (tagged), its buffer taken from the pool.
  2. `ZslSelector.select(ring, shutterNs, frames = baseFrames, minFrames = 3)`: the target exposure is that of the newest complete ring frame at or before `shutterNs`; matching frames (exposure and ISO within 1%) at or before `shutterNs`, newest first, up to `frames`. With fewer than 3, `Wait`: the camera adds matching frames that arrive after the shutter until it has 3 or 1 s passes, then proceeds with what it has (at least 1, else the shot fails "no frames").
  3. The long frame waits at most 1.5 s; if it does not arrive the shot proceeds without it and records the warning "long frame did not arrive".
  4. The selected buffers are detached from the ring (they leave it; the ring refills from the pool) and become the `Shot`: frames in timestamp order (base, then long), the manifest (`BurstManifest` with `bracketRole`, `file = null`), `DngColorInfo`, the plan, `ringFps` (median frame interval over the last 30 ring frames), the rotation (section 6.6) and warnings.
- Shutter enabled iff `pool.free >= baseFrames + 1` (D7).

### 6.3 Bracketed pipeline (`runPipeline`)

Order, extending the stage order of M2 (spec section 6; plan Task 11):

1. Checks: base frames by M2's rules among themselves; at most one long frame; nominal ratio `r_nom = (t_l iso_l) / (t_b iso_b) >= minRatio`; budget against `estimatePeakBytes(W, H, nBase, nLong, params)`.
2. Base selection: if `nBase > maxFrames`, keep the `maxFrames` base frames nearest `shutterTimestampNs` (or the first, if it is 0).
3. Hot pixels on every frame (M2 6.2), with each frame's own ISO and exposure.
4. Reference: sharpest of the 3 base frames nearest the shutter (D8), else M2.
5. Align and merge the base frames exactly as M2 (6.4, 6.5). The reference pyramid is kept. Base frames are released; the long frame is kept.
6. If a long frame is present and `bracket.enabled`:
   1. Normalise: `l'(x, y) = clamp(round((l - black_l,p) / r_nom + black_ref,p), 0, 65535)` as `uint16` (so the aligner compares like with like); the original long frame is kept until fusion.
   2. Align `l'` against the reference pyramid with M2's aligner (one field). The aligner gets the base frame's noise model, not `l'`'s lower one, which keeps the zero-bias threshold conservative.
   3. Ratio (D3): over every 4th quad, pixels where the merged base `m >= 0.02 (white - black)` and the aligned original long `l <= 0.8 (white - black)`: `measured = median(l / m)`. At least 1000 samples, else `r = r_nom` and the warning "too few pixels to measure the exposure ratio". If `|measured / r_nom - 1| > ratioTolerance`, warning "exposure ratio measured <m>, nominal <n>". Amendment (M3 Task 2 fix round): a `l'` normalised with the wrong ratio is uniformly darker or brighter than the reference, which pulls tiles along the gradient and the measured median towards the normalisation ratio (actual 3.4 against nominal 4 reads 3.60, inside the tolerance); so while the measurement differs from the ratio `l'` was normalised with by more than 2%, `l'` is normalised again with the measurement, aligned again and the ratio measured again (at most 3 times). The last measurement is used, the warning names it, and the report says `realigned: true` (and the number of alignment passes). Seed (M3 Task 3 review m1): before the first alignment the ratio is measured once, as above, with a zero offset field (no motion assumed; no extra tracked memory). If that differs from `r_nom` by more than `ratioTolerance`, it is the first normalisation ratio instead of `r_nom` (report `seeded: true`), and the loop above runs from there. Without it a `l'` much brighter than the reference (actual / nominal above about 1.35) aligns wrongly; the `l <= 0.8 (white - black)` cut then keeps darker long-frame positions than the merged ones and biases the median low, and each re-alignment moves only a few percent, so the loop stopped 5% to 27% short (actual 6 against nominal 4 read 5.34). Clipping and the quad selection alone are not the cause: with correct correspondence the measurement is within 0.2% even with 43% of long quads clipped.
   4. Fuse (`hl_bracket_fuse`), per CFA plane pixel, with `o` the tile offset of the L0 tile whose centre is nearest (tile `(round(u / 8), round(v / 8))`), `l` the long frame at `(x, y) + 2 o` minus its black (edges clamped):
      - `ls = l / r`; `v_l = sigma2_long,p(max(l, 0)) / r^2`; `v_m = sigma2_base,p(max(m, 0)) / nBase` (the noise model of section 7 of M2 at each frame's ISO and exposure).
      - Clip: if any raw value of the long frame's 2x2 quad is at least `clipFraction x white`, the quad's long weight is 0.
      - Motion: per quad `d_q = mean(ls - m)` and `v_q = mean(v_l + v_m) / 4`; over the 3x3 quads around it `D = mean(d_q)`, `V = mean(v_q) / 9`; `z = |D| / sqrt(V)`; confidence `c = 1` for `z <= motionSigma`, `0` for `z >= 2 motionSigma`, linear between.
      - `w = c x (1 / v_l) / (1 / v_l + 1 / v_m)`; `fused = (1 - w) m + w ls`. In base units, so the M2 finish needs no change.
   5. Report `bracket` keys; release the long frame and `l'`.
7. Finish (M2 6.6) and gain map (6.5).

### 6.4 Memory (stages)

As M2 section 8, `P = W H`, with `L` long frames (0 or 1):

| Stage | Live tracked buffers | Main camera, 8 base + 1 long |
|---|---|---|
| A: align and merge | M2's stage A with `N` replaced by `N + L` (frames, the reference and one alternate pyramid, `N + L` offset fields, merged) | 296,332,872 |
| B: finish | M2's stage B, plus the gain map `ceil(cropW / downscale) x ceil(cropH / downscale)` bytes when enabled | 583,444,240 (M2's 582,664,960 + 779,280) |
| C: bracket | merged `4P`, long frame `2P` and one offset field `F = 257 x 193 x 8` throughout; then the largest of: an alignment pass (reference pyramid `R` + normalised long `2P` + the long pyramid while it is built, `R` + its `/2` intermediate inside L2, or after `l'` is released the long pyramid `R` + the aligner's temporaries); a ratio measurement (`R` + its samples `8 x P / 4`); fusion (both pyramids released after alignment: fused `4P` + per-row weight statistics `3 x (H / 2) x 4`) | 126,244,360 |

`estimatePeakBytes` is the maximum of the three. Amendment (M3 Task 3, ruling P2): stage C was first written as `4P + 2P + 2P + 2R + F` = 116,997,640, which left out the fused image the fusion writes beside the merged one and counted `l'` and both pyramids as live together with it. The pipeline releases `l'` and its pyramid after each alignment pass and the reference pyramid after the last one, keeps no weight plane (the weight statistics are reductions), and counts the aligner's temporaries (`alignTransientBytes`, the M2 bound) and the ratio samples. Passes (at most 4: 1 + 3 re-alignments) run one at a time and free their buffers in between, so one pass is the peak of all. At 4096 x 3072 (`P = 12,582,912`, `R = 7,968,768`): alignment pass `6P + F + R + 2P + R + P / 32` = 117,390,856; measurement `6P + F + R + 2P` = 109,028,872; fusion `10P + F + 3 x 1536 x 4` = 125,829,120 + 396,808 + 18,432 = **126,244,360**, the stage C figure. Stage C is 0 when there is no long frame or `bracket.enabled` is false; then the long frame is dropped at selection and stage A counts `N` frames, not `N + 1`. The reference pyramid stays tracked through the base merge (inside stage A's two pyramids). The bridge's RGBA image (`4 x 4080 x 3056` = 49,873,920 bytes) is allocated after `runPipeline` returns, outside the tracked budget; D21 leaves room for it.

### 6.5 Gain map

At the finish's crop, before rotation, on blocks of `downscale x downscale` pixels (partial blocks at the right and bottom edges average what they contain; size `ceil(cropW / 4) x ceil(cropH / 4)`, 1020x764 on the main camera):

- `L` = block mean of `gain x Y_lin` (M2 6.6 steps 5 and 6: linear colour-corrected luminance times the brightness gain; 1 is SDR white).
- `S` = block mean of the displayed luminance of the final 8-bit SDR pixels: `0.2126 R + 0.7152 G + 0.0722 B` after the inverse sRGB curve.
- `gainMapValue(L, S) = round(255 x log2(clamp((L + e) / (S + e), 1, maxBoost)) / log2(maxBoost))`, `e = epsilon`.

Examples (`maxBoost` 4, `e` 1/64): `L + e = 1`, `S + e = 0.25` gives 255; `L + e = 0.5`, `S + e = 0.25` gives 128; `L <= S` gives 0; `L + e = 8`, `S + e = 1` gives 255 (clamped).

The platform applies `HDR = (SDR + e) x 2^(log2(maxBoost) x value / 255 x weight) - e` per channel, so where the boost is not clamped and the display has full headroom, the HDR luminance equals `L`.

Implementation notes (M3 Task 4, rulings P3 and P4): `hl_gain_map` reads the finish's full-size `Y` from before the brightness gain, with the gain and the crop origin as inputs, so no cropped copy of `Y` is made; `toneAndOutput` gains an overload taking `GainMapParams` that computes the map after `hl_finish_output`, once the linear RGB and the collapsed fusion are released, while `Y` and the 8-bit output are alive (the M2 signature stays, with the gain map off). The map's bytes are tracked while it is computed. `srgb_inverse` is a 256-entry table; the block sums are in float. Report `gainMap`: `enabled` is the parameter, `maxBoost` null when disabled, `width`, `height` and `fractionBoosted` null until a map is produced (none without a finished image). `timingsMs.gainMap` is not part of `timingsMs.toneMap`.

### 6.6 Orientation

`Orientation.roundToQuadrant(d)`: `OrientationEventListener` degrees to the nearest multiple of 90 (45 rounds up; unknown gives 0). Output rotation for a back camera `(sensorOrientation + device) mod 360`, front `(sensorOrientation - device + 360) mod 360` (Android's documented JPEG rotation formula); `SENSOR_ORIENTATION` is read from the characteristics. Icons rotate by `(360 - device) mod 360`.

### 6.7 Ultra HDR file

1. `PipelineJob.copyRgba` into a direct buffer, `Bitmap.createBitmap(w, h, ARGB_8888).copyPixelsFromBuffer` (byte order R, G, B, A); the gain map likewise into an `ALPHA_8` bitmap using its `rowBytes`.
2. `Gainmap(gainBitmap)` with D14's values; `bitmap.gainmap = it`; `compress(JPEG, 95)`.
3. `ExifSplicer.insert(jpeg, fields)`: APP1 `Exif\0\0` + little-endian TIFF directly after SOI: IFD0 `Make`, `Model`, `Orientation` 1, `Software` "EdgeCam <versionName>", `DateTime`, pointer to the Exif IFD with `ExposureTime` (`ns / gcd`, `1e9 / gcd`), `FNumber` and `FocalLength` (x100 rationals from the lens characteristics), `PhotographicSensitivity` (clamped to 65535), `DateTimeOriginal`, `ExifVersion` "0232". It refuses a JPEG that already has an Exif APP1.
4. `UltraHdrInspector.inspect`: walks the markers; `mpfImages` from the APP2 `MPF\0` index; `hasHdrgmXmp` (an APP1 XMP packet containing `hdrgm:Version`); `hasIso21496` (an APP2 starting `urn:iso:std:iso:ts:21496:-1`); `isUltraHdr = mpfImages >= 2 && (hasHdrgmXmp || hasIso21496)`.
5. Saved with MediaStore (`Pictures/EdgeCam/EdgeCam_<yyyyMMdd_HHmmss_SSS>.jpg`, `IS_PENDING` until written). If `isUltraHdr` is false the file is still saved (it is a valid SDR JPEG) and the job records `ultraHdr: false`.
6. With "RAW" on: `writeLinearDng` to a cache file, then MediaStore `image/x-adobe-dng` with the same base name.

## 7. Capture and processing flow

```
shutter press (UI thread)          t = 0
  ZslHdrCamera.shoot               long request queued; ZSL frames selected; long frame arrives (~0.3 s)
  -> Shot                          shutterReadyNs when pool can cover another shot
  CameraViewModel                  in-memory: ProcessingHub.submitMemory(shot)
                                   folder:    HdrBurstWriter writes hdr-inputs/<folder> (DngWriter), releases frames,
                                              ProcessingHub.submitFolder(folder)
ProcessingHub                      JobRecord QUEUED written; ProcessingService started (foreground)
JobQueue worker -> HdrJobRunner    RUNNING; prepare (copy or load) -> frames released -> run -> copy RGBA + gain map
                                   -> Ultra HDR encode -> EXIF -> inspect -> MediaStore -> DONE (timings, report)
```

Timings (`JobTimings`, all `elapsedRealtimeNanos`): `shutterNs`, `longFrameNs`, `framesReadyNs`, `burstWrittenNs` (folder path), `queuedNs`, `startedNs`, `preparedNs`, `pipelineDoneNs`, `encodedNs`, `savedNs`, `shutterReadyNs`. Derived: shutter-to-saved `savedNs - shutterNs` (the umbrella's "HDR result", budget 4 s); shutter-to-shutter `shutterReadyNs - shutterNs` (budget 1 s); capture, burst write, queue wait, prepare, pipeline, encode and save as consecutive differences.

## 8. Camera UI visual design

**Direction.** A quiet instrument: black, white and one warm accent. The photo is the only colourful thing on screen. Every element on the camera screen either takes a photo, says something true about the photo about to be taken, or opens one; nothing decorative, nothing that does not work yet.

**Layout** (portrait, locked; edge-to-edge with system bar insets):

```
+----------------------------------+  status bar inset
| [RAW]        HDR 8+1        (gear)|  top bar, 56 dp
| (Uncalibrated) (Viewfinder dark)  |  chips row, overlays viewfinder top, 28 dp chips
|                                  |
|          viewfinder 3:4          |  full width, 4:3 sensor aspect in portrait
|            [ reticle ]           |
|                                  |
+----------------------------------+
|              • HDR               |  mode dial, 40 dp
|  (thumb)     (( O ))     [0.7x]  |  controls, 120 dp: 52 dp thumbnail, 76 dp shutter, 52 dp lens toggle
+----------------------------------+  navigation bar inset
```

**Colour.** Background `#000000`; control surface `#0E0E0E`; primary text `#F2F2F2`; secondary text `#9E9E9E`; accent "signal amber" `#FFB547` (active toggles, the active mode dot, capture and processing progress); warning chips: amber 1 dp outline on `#1F1F1F` at 85% opacity; error: `#FF6B5E` text on `#1F1F1F`. Contrast of primary text on the surfaces is above 15:1, amber on black above 10:1.

**Type.** The system sans (Roboto on this phone). Top bar label 14 sp medium with tabular figures (`tnum`); chips 12 sp medium; mode dial 14 sp semibold, uppercase, letter spacing 1.5 sp; lens toggle 13 sp medium.

**Controls.**

| Control | Look and behaviour |
|---|---|
| Shutter | 76 dp: 3 dp white ring, 62 dp white disc. Ready: as described. Press: disc scales to 0.9 in 80 ms and back in 120 ms, haptic `CONFIRM`. Capturing (from press to frames ready): disc at 50% opacity with an amber arc sweeping the ring. Blocked (pool cannot cover a shot): disc `#5A5A5A`, a small indeterminate spinner; a press gives haptic `REJECT` and does nothing. Unavailable (camera error): outline only, disabled |
| Thumbnail | 52 dp circle with the last saved photo (MediaStore thumbnail). While jobs are queued or running: an amber indeterminate arc around it (1.2 s per turn) and a count badge when more than one. Tap opens the photo in the system gallery (`ACTION_VIEW`), which displays Ultra HDR |
| Lens toggle | Shown only when `CameraRoles` resolves an ultrawide. Label computed from focal length over sensor width relative to the main camera (`ZoomLabel`: "1x" and "0.7x" on this phone). Switching reopens the session |
| RAW | Text pill. Off: secondary text, no fill. On: amber text and 1 dp amber outline. Saves the merged DNG next to the JPEG |
| Plan label | "HDR 8+1" (base frames plus the long frame) or "HDR 8"; updates with the metering plan |
| Mode dial | One entry, "HDR", with a 4 dp amber dot under it. Later milestones add entries; nothing is shown before it works |
| Gear | Opens the developer screen (tabs Probe, Capture, Calibrate, Processing). The camera session is closed first so those tabs can use the camera (`CameraGate`) |
| Chips | Text always says what is true: "Uncalibrated", "Viewfinder darker than photo", "Dark scene: exposure limited", "Phone is hot", "Last photo failed". At most two visible, then "+n" |
| Reticle | Tap to focus: 64 dp corner brackets, white, scale-in 150 ms, fade after 1 s; sets the AF region and triggers AF, then returns to continuous |
| Shutter moment | The viewfinder dims to 60% black for 100 ms at the press (no white flash: the frames were already taken) |

**Motion.** Icons and labels rotate with the device (250 ms, fast-out-slow-in); the layout does not. No other animation.

**Accessibility.** Every control at least 48 dp; content descriptions ("Take HDR photo", "Shutter unavailable: processing the previous photo", "Open last photo", "Switch to ultrawide, 0.7x", "Save RAW DNG, on", "Developer tools"); chips are text, so no state is carried by colour alone; the volume keys also trigger the shutter.

**State machine** (`CameraUiLogic`, pure Kotlin): shutter `Ready | Capturing | Blocked(reason) | Unavailable(message)`; chips; thumbnail `None | Processing(count) | Done(uri) | Failed(message)`; plan label; icon rotation. The view model feeds it camera, pool, job, thermal and orientation events.

## 9. Budgets and the hot-path measurement

| Budget (umbrella section 7) | How it is measured in Task 16 |
|---|---|
| HDR result under 4 s | Median and 90th percentile of shutter-to-saved over 10 shots per path |
| Shutter-to-shutter under 1 s | Median of `shutterReadyNs - shutterNs` for shots taken with an empty queue, and separately for a second shot taken right after a first |
| Viewfinder 30 fps | Median `ringFps` |
| Peak native memory under 1.5 GB | `VmHWM` from `/proc/self/status` recorded at each job's end (`peakRssBytes`) |

Expected (unverified until Task 16): capture about 0.3 s (long frame through an 8-deep pipeline), prepare about 0.1 s in memory or 1 to 2 s on the folder path (writing and reading 226 MB of DNGs), pipeline 1.5 to 3 s for 8 + 1 frames (M2 section 14), encode 0.3 to 0.5 s.

**Hot-path decision (D10).** Shoot at least 5 (planned 10) shots per path of the same static, high-contrast scene, queue empty before each. `T_mem` and `T_folder` are median shutter-to-saved times. Folder path stays the default iff `T_folder <= 4.0 s` and `T_folder - T_mem <= 0.5 s`; else in-memory is the default and the burst folder is written only with "Keep input burst". Fewer than 5 shots on either path: "inconclusive", default unchanged. `tools/m3_report.py` computes the verdict; Task 16 sets `HdrSettings.DEFAULT_HOT_PATH` accordingly and closes umbrella section 10's first item in the report.

If the pipeline stage alone exceeds 4 s, the report says so plainly with the stage breakdown; the levers (fewer base frames, a radix-4 FFT for the merge) are named, and none is applied inside M3 without a new measurement.

## 10. Job queue on disk

`jobs/<jobId>.json`, written atomically (temporary file then move) at every state change. `jobId` = `yyyyMMdd-HHmmss-SSS` from wall time, with `-2`, `-3` appended on collision.

| Key | Meaning |
|---|---|
| `schemaVersion` | 1 |
| `jobId`, `createdAtMs`, `mode` (`"hdr"`), `state` (`queued`, `running`, `done`, `failed`), `attempts` | |
| `cameraId`, `hotPath` (`memory`, `folder`), `input` (`{"kind": "memory"}` or `{"kind": "folder", "folder": path}`) | |
| `paramsJson`, `rotationDegrees`, `keepRaw`, `keepInputBurst`, `calibrationDir` (null = uncalibrated), `fNumber`, `focalLengthMm` (for EXIF) | Inputs to the run |
| `calibration` | Outcome: `"store"`, `"none"`, or `"refused: <message>; processed uncalibrated"` |
| `outputUri`, `rawUri`, `ultraHdr`, `framesUsed`, `longFrame`, `ringFps`, `peakRssBytes`, `thermalStatus` | Results |
| `warnings`, `error` | Plain sentences |
| `timings` | Section 7 |
| `pipelineReport` | The pipeline's report object |

Recovery at start (D18): `queued` or `running` folder jobs whose folder exists and with `attempts < 2` go back to `queued`; folder missing gives `failed` "input folder missing"; `running` with `attempts >= 2` gives `failed` "stopped twice while processing"; memory jobs whose input is not in this process give `failed` "input was in memory when the app stopped". Done and failed records beyond the newest 200 are deleted. One worker runs jobs in `createdAtMs` order; the service stops itself when the queue is empty.

## 11. Failure handling

| Failure | Behaviour |
|---|---|
| No RAW capability or no RAW_SENSOR size on the chosen camera | HDR unavailable on that camera; shutter `Unavailable("This camera has no RAW stream")` |
| Session with preview + RAW cannot be configured | Shutter `Unavailable` with the Camera2 error; reported in Task 15 |
| `CONTROL_POST_RAW_SENSITIVITY_BOOST` not available or range too small | Chip "Viewfinder darker than photo" |
| Ring slower than expected | Selector waits for post-shutter frames (section 6.2); `ringFps` recorded |
| Long frame does not arrive within 1.5 s | Shot without it; warning |
| No matching frame after 1 s | Shot fails "no frames"; shutter back to `Ready` |
| Pool cannot cover a shot | Shutter `Blocked("Processing previous photo")` |
| Storage below the shot's size plus 10% (folder path) | Shot refused with the numbers (`BurstStore.requireSpace`) |
| Calibration missing, invalid, unsupported schema or refused by the pipeline | Run uncalibrated explicitly; record and chip (D19) |
| `kBudgetExceeded` | One retry with the reported fitting frame count; warning "reduced to N frames" (D20) |
| `kInvalidInput`, `kInternal` | Job `failed` with the pipeline's message; frames released; chip "Last photo failed" |
| Encoded file is not Ultra HDR | Saved as SDR; `ultraHdr: false` |
| MediaStore insert fails | Job `failed` with the exception message |
| Process death | Section 10 recovery |
| API below 34 (not this phone) | Gain map skipped (`gainMap.enabled = false`), SDR JPEG; below 35 the service uses `dataSync` |

## 12. Testing

| Level | Covers | Where |
|---|---|---|
| Host C++ (`ctest -L unit`) | Manifest and colour JSON parsing; params JSON; base/long checks and messages; shutter-nearest selection and reference; bracket normalisation, ratio measurement, fusion noise, clip and motion behaviour, alignment of a shifted long frame; stage estimates; gain map values, sizes and generator against a C++ reference; rotation and RGBA; bridge memory and folder paths bit-identical; bridge errors; determinism | Mac |
| JVM (`pipeline-jni`) | The host `libedgecam_jni.dylib` through `NativePipeline`: prepare, run, result JSON, copies, rotation, errors, double close | Mac |
| JVM (`core`) | Metering statistics and the three worked plans, hysteresis; settings and params JSON; colour info mapping; ZSL selection; pool and ring accounting; orientation; preview size; zoom label; job store, queue order, persistence and recovery; EXIF splice and MPF offset preservation; Ultra HDR inspection | Mac |
| JVM (`processing`, `app`) | `HdrJobRunner` with fakes (release-before-run, retries, uncalibrated fallback, SDR fallback, RAW, folder cleanup); `CameraUiLogic` state machine | Mac |
| Python | Timing derivation, summaries, the D10 verdict, report rendering | Mac |
| Instrumented | ZSL ring fills and rate; bracketed shot; in-memory colour info equals folder path; Ultra HDR encode gives a decodable gain map; the `.so` runs a synthetic burst | Phone (Task 15) |
| Shooting session | Budgets, hot-path verdict, Ultra HDR validity, visual review | Phone (Task 16) |

## 13. What the user does

Only in Tasks 15 and 16, with the phone on USB; no equipment.

1. Task 15: keep the phone connected and unlocked while the instrumented tests run (about 5 minutes), pointing at anything.
2. Task 16: push the calibration if the store changed; shoot 10 photos of one high-contrast scene (a window with sky and a dim room) in the default path, switch the developer "Hot path" setting, shoot 10 more of the same scene; take two quick pairs of shots; turn on RAW and shoot 2; take screenshots of the camera in Ready, Capturing, Blocked and with a chip; open three results in Google Photos on the phone and say whether the HDR highlights look brighter than the SDR version.

## 14. Acceptance

M3 is done when:

1. All host C++ tests (`host` and `host-debug`), all JVM tests (`core`, `pipeline-jni`, `processing`, `app`) and the Python tests pass; `./gradlew :app:assembleDebug` builds an APK containing `lib/arm64-v8a/libedgecam_jni.so`.
2. Task 15's instrumented tests pass on the phone, or each failure is recorded with its measured value and a named fallback.
3. `docs/reports/M3-report.md` exists, generated by `tools/m3_report.py` from the pulled job records: per path, shot count, shutter-to-saved median and 90th percentile, shutter-to-shutter, stage breakdown, `ringFps`, peak memory, Ultra HDR validity count, calibration state; a verdict line per umbrella budget (`met`, `missed by X`, or `not measured`); the hot-path verdict with the rule; and the visual review notes.
4. `HdrSettings.DEFAULT_HOT_PATH` equals the report's verdict.

Work then stops for review before M4.

## 15. Risks

- **Sustained RAW repeating at 30 fps with preview.** Unmeasured. If the HAL throttles or fails, ZSL degrades to post-shutter capture (shutter lag of up to `baseFrames / fps`); Task 15 measures it.
- **Merge time on the phone.** M2 estimates 2 to 4 s for 15 frames; 8 + 1 frames should be about half, but the 4 s budget is tight. The report shows the stage breakdown and names the levers.
- **Viewfinder brightness.** The boost control may be ignored or limited by this HAL; then the viewfinder is dark in HDR scenes. The chip is honest about it; a GPU preview gain is the fallback for a later milestone.
- **Platform Ultra HDR encoding.** Behaviour can change with system updates; the per-file inspection records it.
- **Fusion artefacts.** Inverse-variance fusion with a motion test can leave seams on moving subjects at quad scale; the ghosting test and visual review catch it; bracketing can be switched off.
- **Memory.** Pool, pipeline and bitmaps total about 1.1 GB by design; Halide temporaries and the Java heap are unmeasured until Task 16.
- **Thermal.** Repeated shooting heats the phone; `thermalStatus` is recorded per job, and no throttling logic is added in M3.
