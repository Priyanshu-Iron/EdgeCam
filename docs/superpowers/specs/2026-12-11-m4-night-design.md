# M4: Night mode

**Date:** 2026-12-11
**Status:** Proposed, awaiting review
**Parent:** `2026-10-06-edgecam-architecture-design.md` (umbrella; sections 4 to 10 are binding).
**Depends on:** `2026-12-11-m3-hdr-design.md` (camera UI, `ZslSession`, frame pool, `pipeline-jni`, `processing`, job queue, Ultra HDR output; M4 extends these and does not duplicate them), `2026-12-11-m2-pipeline-design.md` (align, merge, finish, `ModeParams`, the memory budget), `2026-12-11-m1-calibration-design.md` section 6 (noise model, hot pixels, shading gain) and the measured facts in `docs/reports/M0-report.md`. M2 and M3 are specified and partly built; M4 is designed against their specifications.

## 1. Goal

A Night mode that a person uses handheld or on a tripod in very low light: press, hold still for one to four seconds, get a bright, sharp, natural-looking night photo.

1. **Motion metering** (Liba et al. 2019, "Handheld Mobile Photography in Very Low Light", section 3): before the press, the camera measures how fast the image moves, from block-matching flow between viewfinder RAW frames and from the gyroscope, and decides whether the phone is on a tripod.
2. **Exposure schedule**: per-frame exposure is the longest that keeps motion blur under a pixel budget; the frame count fills a total capture-time budget, up to what the scene needs (section 6.2).
3. **Capture**: frames are taken after the press (positive shutter lag), with focus and white balance locked, on the standard exposure route.
4. **Blur rescue**: after capture, each frame's sharpness is measured (a noise-corrected band-pass energy); blurred frames are rejected or down-weighted in the M2 robust merge, and the reference is the sharpest frame.
5. **Night finish**: a night white balance, a scene-dependent brightness key, a black floor, chroma smoothing and shadow desaturation, then M2's exposure-fusion tone map; output through M3's Ultra HDR path.
6. **Measurement**: shutter-to-saved against the umbrella's "Night under 8 s", peak memory, tripod detection accuracy, keeper rate of handheld shots, and an offline evaluation on bursts already on the Mac.

Not in M4: configuration E or any vendor request tag (D6); learned models of any kind, including a learned white balance (D15); retuning the M2 merge (D14); a suggestion to switch to Night from HDR; Astro (M6) and super-resolution (M5); a benchmark against the stock camera or a GCam port (M7; the user session takes stock photos for visual reference only).

## 2. Facts this design rests on

| Fact (source) | Design consequence |
|---|---|
| Main RAW16 4096x3072 at 30 fps, minimum frame duration 33.3 ms, 25.2 MB per frame (M0; M3 section 2) | Viewfinder and metering frames come from M3's ZSL RAW stream; every limit is read at run time through `SensorLimits` |
| Standard exposure keys reach 0.25 s; configuration E (vendor tags, stock Pro-mode request) reaches 2 s on the main camera and 4 s on the ultrawide, with at most 4 requests in flight (M0; M1 D18) | Night uses the standard route only (D6); the per-frame cap is the advertised standard maximum, read at run time |
| ISO range advertised 100 to 25,600 (umbrella section 3) | Per-frame ISO never exceeds the advertised maximum; further brightness is digital gain in the finish (D9) |
| Stock night shots: ISO 36,096 to 64,000 at 1/13 to 1/5 s (M0 report) | Stock goes beyond the advertised ISO range, almost certainly by digital gain; its exposure times (77 to 200 ms) are the handheld range our schedule lands in (section 6.2 worked examples) |
| OIS works by default (measured image motion over gyro-predicted motion, RMS ratio 0.30 for the default configuration; `profile_overrides.json`, `ois.evidence.default.rmsRatio`); requesting OIS ON disables it | No request sets `LENS_OPTICAL_STABILIZATION_MODE`. Flow measures the stabilised image motion directly; the gyro fallback scales by the measured ratio read from the profile (D4) |
| Gyroscope logged at about 400 Hz with every burst (`burst.json` `gyro`); handheld bursts show 0.008 to 0.08 rad/s RMS (22 to 216 px/s unstabilised at a focal length of 2780 px); bursts captured lying still show 0.002 to 0.004 rad/s (pulled bursts, 2026-12-11) | Tripod detection by gyro speed with a threshold of 8 px/s, checked by a rule fixed in advance on the tripod session (D23) |
| RAW is denoised by the ISP (noise is correlated) and not shading-corrected; the M1 store carries the noise model (`a s + b`, noise shape, correlation factor), hot pixels with a dark-current rate, and the shading gain map (M0; M1 D6 to D9) | The sharpness noise floor and the merge use the calibrated model; hot pixels at 0.25 s and ISO 25,600 are predicted by the M1 rate model; shading gain is applied as in M2, which raises corner noise (section 15) |
| DNGs carry `FNumber` (180/100) and `ExposureTime`, `ISOSpeedRatings` (pulled DNG `2026-12-11_21-59-36/frame_00.dng`); `burst.json` frames carry no aperture | The night key needs the f-number (section 6.7): the folder loader reads it from the DNG, and `FrameEntry` gains `lensAperture` for the in-memory path |
| Low-light bursts on the Mac (`~/EdgeCamData/bursts`): `2026-12-11_21-59-36` (30 frames, 50 ms, ISO 25,600, handheld), `2026-12-11_21-17-27` and `2026-12-11_21-21-40` (10 frames each, 50 ms, ISO 25,600); handheld 30-frame bursts at 4 ms, ISO 25,600: `21-54-46`, `21-54-49`, `21-54-52` (OIS default), `21-54-55`, `21-54-58`, `21-55-00` (OIS requested on) | The offline evaluation (Task 8) and the real-data motion check (Task 3) use them; no new capture is needed before the phone tasks |
| `tools/edgecam_tools/shift.py` (M0) measures image shift between frames by correlation, independently of anything in M4 | Ground truth for checking the motion meter on real frames (Task 3) |
| Umbrella budgets: Night under 8 s; peak native memory under 1.5 GB; viewfinder 30 fps | "Night result" is measured as shutter-to-saved, capture included (D8) |
| M3: pipeline budget on the phone 768 MiB (`HdrParams.MEMORY_BUDGET_BYTES` = 805,306,368); frame pool of 17 RAW buffers; one `HdrJobRunner` for any params JSON; Ultra HDR writer; job records; `CameraUiLogic` | Night reuses all of these (D19 to D22) |

## 3. Decisions

Each decision: what, why, and the cost if it turns out wrong.

| # | Decision | Why | Cost if wrong |
|---|---|---|---|
| D1 | Night frames are captured after the press (positive shutter lag), not taken from the ZSL ring | Night frames (up to 0.25 s) are longer than any viewfinder frame (33 ms); Liba et al. 2019 capture after the press for the same reason | The moment of the press is not the moment captured; the UI says "Hold still" with a countdown |
| D2 | The viewfinder and metering reuse M3's `ZslSession` (preview plus RAW repeating request) with a ring of one frame; M3's single long-frame request is generalised to a list of still requests (section 5.3) | One Camera2 session design for both modes; metering needs RAW frames, which the ZSL stream already delivers | The ring still copies every RAW frame (about 750 MB/s); if Task 12 measures a dropped viewfinder rate, metering moves to every 8th frame (`meterEveryNthFrame`) |
| D3 | Motion metering is our own coarse-to-fine block matching between two RAW thumbnails 4 frames apart (133 ms), on a 1/4-resolution grey image, with sub-pixel parabola fits, tiles gated by a texture test against the Immerkær (1996) noise estimate; the subject speed is the centre-weighted 90th percentile of tile speeds and the camera speed the weighted median | Liba et al. meter motion from flow between viewfinder frames with centre weighting; block matching is the simplest published flow that a JVM test can pin exactly | In very low light most tiles fail the texture test; then the gyro estimate is used (D4) and the record says so |
| D4 | The gyroscope gives the tripod decision and the fallback speed: `gyroSpeed x oisResidual`, where `oisResidual` is the profile's measured `ois.evidence.default.rmsRatio` when the OIS verdict is `works`, else 1.0 | The gyro is precise and cheap; OIS removes about 70% of hand motion on this phone, which only the measured ratio captures | A wrong ratio gives too long (blurred) or too short (noisy) frames when flow is invalid; blur rescue catches the first |
| D5 | Per-frame exposure `t = min(cap, blurBudgetPx / speed)` with `blurBudgetPx = 3` raw pixels; caps: handheld `min(333 ms, standard maximum)`, tripod `min(1 s, standard maximum)` | Liba et al. bound per-frame blur from the predicted motion and cap handheld frames at 1/3 s; 3 raw pixels at 4096 px width is below what the merge and sharpening make visible | Too large a budget gives soft photos (keeper rate shows it); too small gives noisy ones. One tuning value |
| D6 | No configuration E (vendor long exposure) in M4, also on a tripod | Within a 4 s capture budget, 15 standard frames of 0.25 s gather 3.75 s of light, at least 94% of any plan of 1 s frames (at most 4 s); configuration E puts vendor tags with `CONTROL_AE_MODE_ON` into a preview session whose behaviour and cadence were never measured (M0's E frame-time model is a timeout bound, `2t + 1 s`) | Longer frames would cut read noise on a tripod; on this ISP-denoised RAW at high ISO the gain is small, and M6 (Astro) measures configuration E cadence; a later revision can add it |
| D7 | Frame count `N = clamp(min(ceil(6 x deficit), floor(budget / interval), maxFrames), minFrames, maxFrames)` where `deficit = E_auto / E_frame` (light still missing per frame), budget 3.0 s handheld and 4.0 s on a tripod, `maxFrames` 15, `minFrames` 3 | A scene that one frame exposes well needs about 6 frames of merging (HDR+); darker scenes need proportionally more, until time or memory runs out (Liba et al.: frame count from a total time budget) | Bright night scenes get 12 frames where fewer would do (time cost about 0.4 s); the evaluation shows it |
| D8 | The umbrella's "Night under 8 s" is shutter-to-saved, capture included; capture is budgeted at 3 s handheld and 4 s on a tripod so that processing has at least 4 s | A user waits for the whole thing; the umbrella measures results, not stages | If processing 15 frames takes more than 4 to 5 s on the phone, the budget is missed; the report gives the stage breakdown and the levers (`maxFrames`, budgets) |
| D9 | Per-frame ISO is capped at the advertised maximum; the rest of the brightness is digital gain in the finish (`maxAutoGain` 64) | Camera2 clamps `SENSOR_SENSITIVITY` to the advertised range; digital gain after merging is no worse than the HAL's digital gain before it | If the sensor had analog gain above 25,600 reachable only by vendor tags, some SNR is lost; nothing in M0 suggests it |
| D10 | During capture the repeating request is paused; still requests use `CONTROL_AF_MODE_OFF` with `LENS_FOCUS_DISTANCE` from the newest ring frame's result, `CONTROL_AWB_LOCK` on, AE off, noise reduction, edge enhancement and hot pixel correction off, targets RAW and the preview surface | Focus hunting during a 2 s burst blurs frames; a locked white balance keeps `neutralPoint` consistent; the preview target keeps the viewfinder live at no cost | If the newest ring frame was mid-hunt, the whole shot is out of focus; tap-to-focus (M3) before the press is the remedy |
| D11 | Blur rescue: sharpness `S_n = max(E_n - noise_n, 0)`, `E_n` the mean squared band-pass (`g - blur5(g)`) of the grey image over the central half, `noise_n` its predicted value from the noise model; relative `r_n = S_n / max S`; weight `w_n = clamp((r_n - 0.5) / (0.8 - 0.5), 0, 1)`; frames with `w_n = 0` are rejected; at least 3 frames are kept; skipped when the scene has no detail above noise | Liba et al. and HDR+ pick sharp frames by gradient energy; correcting for noise makes the measure comparable across scenes; the band (4 to 16 raw pixel wavelengths) is where 3 to 10 pixel motion blur removes energy | Defocus or scene changes could be mistaken for blur; frames are only down-weighted, never altered; the report lists every frame's numbers |
| D12 | Down-weighting goes through the M2 merge: frame `n`'s temporal strength is `temporalStrength x w_n`, so the Wiener shrinkage pulls a weak frame towards the reference (section 6.5). This changes M2's `hl_merge` scalar input to a per-frame buffer | Reuses the published robust merge; a weight of 1 is bit-identical to M2 | None beyond M2's; weights 1 reproduce M2 exactly (tested) |
| D13 | The reference is the sharpest kept frame of the whole burst (`ReferenceRule::kSharpestAll`) | Night has no shutter moment to honour (D1); the sharpest reference carries the most detail | A reference far into the burst shifts the moment by up to 4 s; irrelevant for static night scenes |
| D14 | The merge parameters stay at M2's defaults; M4 adds only per-frame weights | The M2 risk list leaves merge tuning to M4, but there is no ground truth on the Mac to tune against; M7 has the charts | Night merges may under- or over-denoise; the offline evaluation reports noise reduction against `sqrt(N)` |
| D15 | Night white balance: the HAL neutral blended in log space with a shades-of-grey estimate (Finlayson and Trezzi 2004, Minkowski `p = 4`) computed on the merged Bayer, `blend = 0.5`; then 10% of the remaining cast is kept (`retainCast = 0.1`). No learned AWB | Liba et al. use a learned AWB (FFCC, Barron and Tsai 2017) that needs a labelled training set we do not have; shades of grey is published and runs on the much less noisy merged image; keeping a little cast is our choice, from the paper's observation that fully neutralised night scenes look unnatural | Mixed lighting (sodium plus LED) can push either estimate wrong; the report gives both neutrals and their angle; colour accuracy is not claimed before M7 |
| D16 | The brightness key depends on the scene's EV100, computed from the f-number, exposure, ISO and merged luminance under the saturation-based ISO assumption (ISO 12232): key 0.18 at EV 6 and above, 0.10 at EV 0 and below, linear between | Liba et al. render darker scenes darker so they still look like night; EV is a device-independent measure of scene light | ISO calibration error of about 1 EV shifts the key by at most 0.013; the visual review judges the look |
| D17 | Brightness gain `clamp(key / Lw, 1, 64)` with `Lw` the log-average luminance of Reinhard et al. 2002 over 8x8 block means | The published global key operator; the log average is less dominated by large dark areas than M2's median | Dark skies still pull `Lw` down and lift the sky; the black floor (D18) counters it |
| D18 | Night adjustments before M2's exposure fusion, in one Halide generator: a black floor (0.5th percentile of block luminance, at most 0.02), chroma smoothing (Gaussian, sigma 2 px, on the colour residual), and shadow desaturation to 60% below a knee of 0.08 (motivated by Thompson, Shirley and Ferwerda 2002: colour vision fades in dim light). Then fusion with compression 6, contrast 0.25, sharpening 0.2 | Merged night images keep chroma noise and lifted grey blacks; these three steps are simple, linear or pointwise, and testable against a C++ reference | Over-smoothed colour at fine coloured detail; crushed blacks in very dark scenes; each parameter is in the params JSON |
| D19 | Output is M3's Ultra HDR JPEG with the gain map on | Night scenes have light sources the SDR tone map compresses; the M3 path is tested | None beyond M3's |
| D20 | One frame pool for both modes, capacity `max(2 x hdrBaseFrames + 1, nightMaxFrames + 2)` (17 by default); the viewfinder plan uses the settings' `maxFrames`, and the Night shutter is enabled iff `pool.free >= plan.frames` | Same memory as M3 (428 MB); Night's 15 frames plus the one-frame ring fit | A second Night shot waits for the first job's prepare to release frames |
| D21 | Night stays inside M3's 768 MiB pipeline budget: worst case 734,439,184 bytes (section 6.8) | Pool, pipeline and bitmaps stay under 1.5 GB as in M3 | A larger `maxFrames` is refused by the estimate before any work |
| D22 | Night jobs run through M3's `HdrJobRunner` unchanged (it is mode-agnostic: params come from the record); the job record gets `mode: "night"` and a `nightPlan` object | No second runner to test; M3's retries, fallbacks and timings apply as they are | The class name is misleading; renaming is left to a later cleanup |
| D23 | Tripod rule, fixed now: with at least 5 tripod and 5 handheld shots, `p95` of tripod gyro speed below `p5` of handheld means separable; the threshold holds if it lies between them, else it becomes `sqrt(p95_tripod x p5_handheld)`; overlap means "tripod detection unreliable" and the threshold is not changed | Decides the one device-sensitive tuning value from data without choosing after the fact | A noisy session could move the threshold by a few px/s; the report shows both distributions |
| D24 | The motion meter, planner and gyro logic are pure Kotlin in `core` | `camera` must not depend on `pipeline-jni` (M3 rule); JVM tests pin them exactly | CPU time on the camera thread; Task 12 measures it |
| D25 | Switching between HDR and Night closes one camera controller and opens the other on the same preview surface (session reopened) | Keeps `ZslHdrCamera` and `ZslNightCamera` independent and each testable | About 0.3 to 0.5 s to switch modes |
| D26 | Gyro samples covering the capture are stored in the shot's manifest (`gyro`); the pipeline ignores them; the offline evaluation compares gyro-predicted blur with the measured sharpness | Lets the session data test whether blur rescue agrees with an independent signal | None; about 2,000 samples per shot |
| D27 | The camera UI gains a "NIGHT" entry left of "HDR", a plan label "NIGHT 12 × 1/8 s", a capture countdown "Hold still 1.4 s", and the chips "Tripod: longer frames" and "Motion: shorter frames" | No fake buttons (M3 D26); everything shown is a true statement about the next photo | None material |

## 4. Structure

```
core/
  CapturePlan.kt              interface CapturePlan (not sealed); HdrPlan implements it (M3 change)
  BurstManifest.kt            FrameEntry gains `lensAperture: Float? = null` (schema stays 1)
  night/   NightTuning, NightPlan, NightPlanner, NightSettings(+Store), NightParams, PoolSizing,
           MotionThumbnail, MotionMeter, MotionTuning, FlowEstimate, GyroMotion, MotionEstimator, MotionEstimate, OisResidual
  jobs/JobRecord.kt           gains `nightPlan: JsonElement? = null`
camera/
  hdr/ZslSession.kt           still requests generalised (section 5.3; M3 change); FrameEntries reads LENS_APERTURE
  night/   NightCamera (interface, state), ZslNightCamera, NightCaptureLogic
pipeline/
  include/edgecam/pipeline.h  ReferenceRule, BlurRescueParams, WhiteBalanceParams, NightToneParams, FrameMetadata.fNumber, PeakStages.r
  src/sharpness.{h,cpp}       sharpness, noise floor, blur rescue decision
  src/night_wb.{h,cpp}        shades-of-grey estimate and blend
  src/night_tone.{h,cpp}      EV, key, log-average gain, black floor, driver of hl_night_adjust
  generators/sharpness_generator.cpp   hl_band_energy
  generators/night_generator.cpp       hl_night_adjust
  generators/merge_generator.cpp       hl_merge takes per-frame strengths (M2 change)
  params/night.json           the Night parameter preset (CLI and evaluation)
app/
  camera/  CameraUiLogic (mode, progress, chips), CameraViewModel (night path), ModeDial (two entries), CaptureCountdown
  ProcessingScreen.kt         Night settings
tools/
  make_m4_motion_fixture.py, evaluate_night.py, m4_report.py, edgecam_tools/m4_night.py
```

Module rules are M3's: `app -> camera, processing`; `processing -> pipeline-jni, core`; `camera -> core`. No new module.

Phone storage adds `night_settings.json` beside `hdr_settings.json`. Kept input bursts go to `bursts/` as in M3.

## 5. Interfaces

### 5.1 Pipeline additions (C++)

```cpp
namespace edgecam {
enum class ReferenceRule { kAuto, kSharpestAll };   // kAuto = M2/M3 ("first3" or "nearestShutter3")

struct BlurRescueParams { bool enabled = false; double rejectBelow = 0.5; double fullAbove = 0.8; int minFrames = 3;
                          double floorWeight = 0.2; double minDetailRatio = 0.5; };
struct WhiteBalanceParams { std::string mode = "hal";            // "hal" (M2) or "night"
                            double blend = 0.5, minkowskiP = 4.0, retainCast = 0.1;
                            double minSignal = 0.002, maxSignal = 0.9, minBlockFraction = 0.01; };
struct NightToneParams { bool enabled = false; std::optional<double> key;   // empty = from EV (section 6.7)
                         double keyBright = 0.18, keyDark = 0.10, evBright = 6.0, evDark = 0.0;
                         double blackPercentile = 0.005, blackMax = 0.02;
                         double chromaSigma = 2.0, shadowSatMin = 0.6, shadowKnee = 0.08; };
// FinishParams gains:  std::string brightnessRule = "median";   // or "logAverage"
//                      WhiteBalanceParams whiteBalance; NightToneParams night;
// ModeParams gains:    ReferenceRule referenceRule = ReferenceRule::kAuto; BlurRescueParams blurRescue;
// FrameMetadata gains: std::optional<double> fNumber;          // DNG FNumber (folder), "lensAperture" (manifest)

struct PeakStages { size_t a = 0, b = 0, c = 0, r = 0; };       // r: sharpness stage (section 6.8); M3 change
}
```

Params JSON (through M3's `applyParamsJson`): `"referenceRule": "auto" | "sharpestAll"`, `"blurRescue": {...}`, `"finish": {"brightnessRule": "median" | "logAverage", "whiteBalance": {"mode": "night", ...}, "night": {"enabled": true, "key": null, ...}}`. Unknown names are refused as in M3.

`pipeline/params/night.json` is the Night preset; the app's `NightParams.paramsJson` produces the same object plus `maxFrames`, `memoryBudgetBytes` and `produceLinear`:

```json
{"referenceRule": "sharpestAll",
 "blurRescue": {"enabled": true},
 "bracket": {"enabled": false},
 "gainMap": {"enabled": true, "maxBoost": 4.0},
 "finish": {"brightnessRule": "logAverage", "maxAutoGain": 64, "compression": 6, "contrast": 0.25, "sharpenAmount": 0.2,
            "whiteBalance": {"mode": "night"}, "night": {"enabled": true}}}
```

Internal interfaces:

```cpp
// sharpness.h
struct FrameSharpness { int index = 0; double energy = 0, noise = 0, corrected = 0, relative = 0, weight = 1; bool rejected = false; };
struct BlurDecision { std::vector<FrameSharpness> frames; bool applied = false; std::string skippedReason; };
Status measureSharpness(const BurstInput& burst, int frame, const PlaneNoise& noise, double correlationFactor,
                        MemoryBudget& budget, FrameSharpness* out);          // energy and noise (section 6.4)
BlurDecision decideBlurRescue(std::vector<FrameSharpness> frames, const BlurRescueParams& params);
int sharpestReference(const BlurDecision& decision);   // step 4; position in decision.frames, -1 if none (Task 4)
// merge.h (M2 change): mergeFrames(..., const std::vector<float>& frameWeights /* size N, 1 = M2 */, Image<float>* out)
// night_wb.h
struct NightWb { std::array<double, 3> halNeutral{}, sogNeutral{}, finalNeutral{}, gains{};
                 double blockFraction = 0, angleDeg = 0, blendUsed = 0; std::string source; std::vector<std::string> warnings; };
NightWb nightWhiteBalance(const Image<float>& merged, Cfa cfa, double white, double black,
                          const std::array<float, 3>& halNeutral, const WhiteBalanceParams& params);
// night_tone.h
std::optional<double> sceneEv(const FrameMetadata& ref, double medianY);     // empty without fNumber
double nightKey(std::optional<double> ev, const NightToneParams& params);    // 0.14 midpoint without EV
double logAverage(const Image<float>& blockY, double delta = 1e-5);
double blackFloor(const Image<float>& blockY, double gain, const NightToneParams& params);
Status nightAdjust(const Image<float>& rgb, double gain, double floor, const NightToneParams& params,
                   MemoryBudget& budget, Image<float>* out);                 // hl_night_adjust
}
```

Report additions (M2 6.8 and M3 5.1 keys stay): `referenceRule` may be `"sharpestAll"`; `blurRescue` (`enabled`, `applied`, `skippedReason`, `frames`: list of `{index, energy, noise, corrected, relative, weight, rejected}`, `rejectedCount`, `framesMerged`); `whiteBalance` (`mode`, `source` `"hal"` or `"blend"`, `halNeutral`, `sogNeutral`, `finalNeutral`, `gains`, `blockFraction`, `angleDeg`); `night` (`enabled`, `ev` or null, `key`, `keySource` `"ev"`, `"given"` or `"default"`, `logAverage`, `brightnessGain`, `gainCapped`, `blackFloor`); `timingsMs.sharpness`, `timingsMs.nightAdjust`.

### 5.2 Kotlin core types (`com.edgecam.core.night`)

```kotlin
interface CapturePlan                                          // com.edgecam.core; plain (not sealed: implementers span packages); HdrPlan : CapturePlan (M3 change)

data class Thumbnail(val width: Int, val height: Int, val pixels: FloatArray, val timestampNs: Long)
object MotionThumbnail {
    /** Mean of each 4x4 raw block minus the mean of the four black levels; width/4 x height/4. */
    fun fromRaw16(buffer: ByteBuffer, width: Int, height: Int, black: FloatArray, timestampNs: Long): Thumbnail
}
data class MotionTuning(val tile: Int = 32, val levels: Int = 4, val radius: Int = 2, val textureRatio: Double = 2.0,
                        val matchSadFactor: Double = 2.5, val minValidFraction: Double = 0.1, val centreSigma: Double = 0.3,
                        val subjectPercentile: Double = 0.9, val historySize: Int = 6, val historyWindowNs: Long = 2_000_000_000,
                        val historyPercentile: Double = 0.75, val stillSpeedPxPerS: Double = 8.0,
                        val gyroWindowNs: Long = 1_000_000_000, val fallbackSpeedPxPerS: Double = 30.0, val minSpeedPxPerS: Double = 1.0,
                        val sigmaFloor: Double = 3.0, val distinctRatio: Double = 0.8, val offsetPenalty: Double = 0.5,
                        val neighbourTolerance: Double = 1.0, val neighbourAgreement: Int = 2,
                        val minKeptTiles: Int = 3)
data class FlowEstimate(val subjectSpeedPxPerS: Double, val globalSpeedPxPerS: Double, val validFraction: Double,
                        val noiseSigma: Double, val validTiles: Int, val tiles: Int)
class MotionMeter(private val tuning: MotionTuning = MotionTuning()) {
    /** Null when fewer than minValidFraction of tiles are valid. Speeds in raw pixels per second. The previous
     *  thumbnail's pyramid is cached (reused when it is the `current` of the last call) and buffers are reused (D24). */
    fun flow(previous: Thumbnail, current: Thumbnail): FlowEstimate?
    fun noiseSigma(t: Thumbnail): Double                         // Immerkær 1996
}
object GyroMotion {
    fun focalPx(focalMm: Float, sensorWidthMm: Float, pixelArrayWidth: Int): Double
    /** RMS over samples in [fromNs, toNs] of focalPx * sqrt(x^2 + y^2) + 0.5 * halfDiagonalPx * |z|; null without samples. */
    fun speedPxPerS(samples: List<GyroSample>, fromNs: Long, toNs: Long, focalPx: Double, halfDiagonalPx: Double): Double?
}
enum class MotionSource { FLOW, GYRO, NONE }
@Serializable data class MotionEstimate(val speedPxPerS: Double, val source: MotionSource, val still: Boolean,
                        val flowSubjectPxPerS: Double?, val flowGlobalPxPerS: Double?, val gyroPxPerS: Double?, val validFraction: Double)
class MotionEstimator(private val tuning: MotionTuning, private val oisResidual: Double) {
    fun update(flow: FlowEstimate?, flowTimestampNs: Long, gyroPxPerS: Double?): MotionEstimate
    fun current(): MotionEstimate
}
object OisResidual { fun fromProfile(profile: DeviceProfile?, cameraId: String): Pair<Double, String> }   // (factor, source note)

data class NightTuning(val targetMid: Double = 0.12, val highlightTarget: Double = 0.85, val clippedLimit: Double = 0.02,
                       val clippedStepDown: Double = 0.5, val maxUnderStops: Double = 1.0, val blurBudgetPx: Double = 3.0,
                       val minSpeedPxPerS: Double = 1.0, val handheldMaxExposureNs: Long = 333_333_333,
                       val tripodMaxExposureNs: Long = 1_000_000_000, val handheldBudgetNs: Long = 3_000_000_000,
                       val tripodBudgetNs: Long = 4_000_000_000, val equivalentFrames: Double = 6.0, val minFrames: Int = 3,
                       val maxFrames: Int = 15, val hysteresisStops: Double = 1.0 / 3, val minUpdateIntervalNs: Long = 500_000_000,
                       val meterEveryNthFrame: Int = 4)
@Serializable data class NightPlan(val frame: ExposurePart, val frames: Int, val frameDurationNs: Long, val captureNs: Long,
                       val tripod: Boolean, val motionLimited: Boolean, val exposureLimited: Boolean, val deficit: Double,
                       val autoProduct: Double, val motion: MotionEstimate,
                       val viewfinder: ExposurePart, val viewfinderFrameDurationNs: Long, val previewBoost: Int,
                       val viewfinderDarker: Boolean) : CapturePlan
class NightPlanner(private val limits: SensorLimits, private val tuning: NightTuning = NightTuning()) {
    fun plan(stats: MeteringStats, current: ExposurePart, motion: MotionEstimate, maxFrames: Int = tuning.maxFrames): NightPlan
    /** True when the viewfinder exposure should change (M3 hysteresis rule, on the viewfinder product). */
    fun viewfinderChanged(new: NightPlan, current: NightPlan, nowNs: Long, lastChangeNs: Long): Boolean
}
@Serializable data class NightSettings(val maxFrames: Int = 15, val handheldBudgetMs: Int = 3000, val tripodBudgetMs: Int = 4000,
                       val blurRescue: Boolean = true, val keepRaw: Boolean = false, val keepInputBurst: Boolean = false)
class NightSettingsStore(private val dir: File) { fun load(): NightSettings; fun save(settings: NightSettings) }
object NightParams { fun paramsJson(settings: NightSettings, keepRaw: Boolean, gainMapSupported: Boolean): String
                     fun tuning(settings: NightSettings): NightTuning }
```

`ExposurePart`, `MeteringStats`, `SensorLimits`, `RawMeter` are M3's. `ExposurePart` becomes `@Serializable` (M3 change, additive).

### 5.3 Camera (`camera`)

`ZslSession` (M3) is generalised; M3 behaviour is unchanged:

```kotlin
data class StillControls(val exposureNs: Long, val iso: Int, val frameDurationNs: Long, val focusDistanceDiopters: Float?,
                         val awbLock: Boolean, val includePreview: Boolean, val tag: String)
// ZslSession gains:
fun pauseRepeating()                                         // stopRepeating; ring commits stop
fun resumeRepeating()                                        // the current repeating request again
fun submitStills(controls: List<StillControls>, maxInFlight: Int?, sink: StillSink)
interface StillSink { fun bufferFor(tag: String, timestampNs: Long): ByteBuffer?; fun onFrame(tag: String, buffer: ByteBuffer, entry: FrameEntry, result: TotalCaptureResult) }
```

M3's long-frame request becomes `submitStills(listOf(longControls), null, sink)` with `focusDistanceDiopters = null` (AF stays continuous) and `awbLock = false`; its tests must still pass. A non-null `focusDistanceDiopters` sets `CONTROL_AF_MODE_OFF` and `LENS_FOCUS_DISTANCE`. Images whose request carries a tag go to the sink, never to the ring.

```kotlin
sealed interface NightCameraState {
    data object Closed : NightCameraState
    data class Previewing(val plan: NightPlan, val canShoot: Boolean, val ringFps: Double) : NightCameraState
    data class Capturing(val received: Int, val total: Int, val remainingNs: Long) : NightCameraState
    data class Failed(val message: String) : NightCameraState
}
interface NightCamera {
    val state: StateFlow<NightCameraState>
    val shutterReady: StateFlow<Boolean>                     // pool.free >= current plan.frames
    suspend fun open(cameraId: String, preview: Surface, settings: NightSettings)
    suspend fun shoot(deviceOrientation: Int): Shot          // throws CameraFailure("no frames") below minFrames
    suspend fun focusAt(xNorm: Float, yNorm: Float)
    fun close()
}
class ZslNightCamera(context: Context, private val pool: FramePool, private val gyro: GyroRecorder,
                     private val profile: DeviceProfile?) : NightCamera
```

`Shot` (M3) changes `plan: HdrPlan` to `plan: CapturePlan` and gains `mode: String` (`"hdr"` or `"night"`).

### 5.4 Jobs, processing and app

- `JobRecord` gains `nightPlan: JsonElement? = null` (schema stays 1); `mode` is `"night"` for Night jobs.
- `HdrJobRunner` is used unchanged for Night jobs.
- `CameraUiLogic` gains a mode (`HDR`, `NIGHT`), the events `ModeChanged(mode)`, `NightPlanChanged(plan)`, `CaptureProgress(received, total, remainingNs)`, and the state fields `mode`, `countdown: String?`, `captureFraction: Float?` (section 8).

## 6. Algorithms

### 6.1 Motion metering (`MotionThumbnail`, `MotionMeter`, `GyroMotion`, `MotionEstimator`)

**Thumbnail.** From one RAW16 ring frame: each thumbnail pixel is the mean of a 4x4 raw block (all CFA colours) minus the mean of the frame's four dynamic black levels. 1024x768 on the main camera. One thumbnail is kept between metered frames, with its pyramid (the next flow call reuses it, keyed on object identity: a thumbnail or its pixel array must not be mutated or reused after it has been passed to `flow`).

**Flow** between the previous thumbnail `A` (time `t_A`) and the current `B` (time `t_B`), only when `0 < t_B - t_A <= 500 ms`:

1. Pyramid of `levels` = 4 (L0 the thumbnail; each next level the 2x2 box mean, odd edges dropped).
2. L0 tile grid: `tile` = 32 px squares on a stride of 32 (`floor(w / 32) x floor(h / 32)`, 32x24 on the main camera). At level `l` a tile covers the same image region, side `max(32 >> l, 8)` centred on the same point (scaled by `2^-l`).
3. Coarse to fine: L3 starts at offset 0; at each finer level the start is twice the coarser offset; the search covers `[-radius, radius]^2` (`radius` 2) around the start; distance = mean absolute difference over the tile of the per-sample difference after removing the tile's mean difference (robust to brightness steps and flicker between frames), samples outside the image clamped; at levels above L0 the distance used for choosing gains `offsetPenalty` (0.5) x `gate` x `(|dx| + |dy|)` (offsets in that level's pixels, `gate` from step 5), which stops periodic textures and noise aliasing at coarse levels from pulling the search away from zero; ties go to the smaller `|dx| + |dy|`, then smaller `dy`, then smaller `dx`.
4. Sub-pixel at L0: per axis, with `s-`, `s0`, `s+` the distances at the best offset minus 1, at it and plus 1 along that axis, `delta = 0.5 (s- - s+) / (s- - 2 s0 + s+)` when the denominator is positive, clamped to `[-0.5, 0.5]`, else 0.
5. Noise: `sigma` of `B` by Immerkær (1996): `sigma = sqrt(pi / 2) / (6 (W - 2)(H - 2)) x sum |B * M|` over interior pixels, `M = [[1, -2, 1], [-2, 4, -2], [1, -2, 1]]`. `FlowEstimate.noiseSigma` reports this measured value. The validity gates (step 6) and the offset penalty use `gate = max(sigma, sigmaFloor)`, `sigmaFloor` = 3.0 (`MotionTuning.sigmaFloor`): on a clean, smooth thumbnail the measured sigma is ~0.3, which would reject well-matched tiles that are only sub-pixel mismatched or clamped at an edge.
6. Tile valid iff the gradient energy of `A` over the tile (`mean((A(x+1, y) - A(x, y))^2 + (A(x, y+1) - A(x, y))^2)`, inside the tile) is at least `textureRatio x 4 gate^2`, the best L0 distance is at most `matchSadFactor x gate`, the best L0 distance is strictly below `distinctRatio` (0.8) x the mean L0 distance over the `(2 radius + 1)^2` search window (a tile whose best match is not distinct from the others, as in noise-only tiles or a noise-free ramp whose distances are all 0, is invalid), and the final L0 offset is within `radius - 1` of the offset the coarser level gave (an offset on the search bound means the coarse level was wrong). The offset penalty limits global motion: the flow is usually null above about 540 px/s (about 16 thumbnail px per frame at 133 ms), and the gyro takes over; strongly periodic textures can alias low. The gyro cross-check (`MotionEstimator`) is the backstop for both.
6a. Spatial consistency: of the tiles valid by step 6, one is kept only if at least `neighbourAgreement` (2) of its valid 8-neighbours have a sub-pixel offset within `neighbourTolerance` (1.0) thumbnail px of its own (isolated false matches inflate the 90th-percentile subject speed). `minValidFraction` is tested on the count of step 6, before this step, and the estimate is null if fewer than `minKeptTiles` (3) tiles are left; `validFraction` and `validTiles` report the kept tiles. On the real shake-only bursts this brought median subject / median measured from 4.8 to 1.8.
7. Tile speed `v = 4 |(dx, dy)| / ((t_B - t_A) / 1e9)` raw pixels per second (4 raw pixels per thumbnail pixel). Weight `w = exp(-(cx^2 + cy^2) / (2 centreSigma^2))`, `(cx, cy)` the tile centre in `[-0.5, 0.5]` image coordinates.
8. Step-6 valid fraction (before step 6a) below `minValidFraction` (0.1), or fewer than `minKeptTiles` tiles kept by step 6a: no estimate (null). Else `subject` = weighted percentile 0.9 and `global` = weighted percentile 0.5 of valid tile speeds. Weighted percentile `q`: speeds sorted ascending; the first whose cumulative weight is at least `q x` total weight.

**Gyro.** `focalPx = focalMm x pixelArrayWidth / sensorWidthMm` (characteristics: `LENS_FOCAL_LENGTH`, `SENSOR_INFO_PHYSICAL_SIZE`, `SENSOR_INFO_PIXEL_ARRAY_SIZE`); 2780.0 on the main camera. Speed over `[now - 1 s, now]`: the RMS over samples of `focalPx sqrt(x^2 + y^2) + 0.5 halfDiagonalPx |z|` (device axes; rotation about the optical axis moves a point at radius `r` by `r |z|`, and half the half-diagonal stands for the mean radius). Bias is not removed (conservative).

**Estimate** (`MotionEstimator.update`, at every metered frame):

1. The flow history keeps the last `historySize` (6) non-null estimates no older than `historyWindowNs` (2 s); `predicted` = nearest-rank 75th percentile of their subject speeds.
2. `still` = gyro speed known and `<= stillSpeedPxPerS` (8), and (no current flow, or the current flow's global speed `<= stillSpeedPxPerS`).
3. Speed and source: flow history non-empty: `predicted`, `FLOW`. Else gyro known: `still ? minSpeedPxPerS : gyro x oisResidual`, `GYRO`. Else `fallbackSpeedPxPerS` (30), `NONE`.

`OisResidual.fromProfile`: the merged profile's `cameras[id].tests.ois` with verdict `works` and `evidence.default.rmsRatio` in `(0, 1.5]` gives that ratio and "profile"; otherwise 1.0 with "OIS not verified: gyro speed used unscaled".

### 6.2 Night plan (`NightPlanner.plan`)

With `E0 = t0 x iso0` (the viewfinder frame's exposure product), the stats of that frame (M3 `RawMeter`) and the motion estimate:

1. `E_auto = E0 x targetMid / geoMeanMid`.
2. `E_hi = E0 x clippedStepDown` if `clippedFraction > clippedLimit`, else `E0 x highlightTarget / max(p99Max, 1e-4)`.
3. `E_frame = clamp(min(E_auto, E_hi), E_auto / 2^maxUnderStops, E_auto)`.
4. `cap = min(still ? tripodMaxExposureNs : handheldMaxExposureNs, exposureMaxNs)`.
5. `tMotion = round(1e9 x blurBudgetPx / max(speed, minSpeedPxPerS))` ns; `tCap = clamp(min(cap, tMotion), exposureMinNs, cap)`.
6. `t = round(clamp(E_frame / isoMin, exposureMinNs, tCap))`; `isoExact = E_frame / t`; `iso = clamp(round(isoExact), isoMin, isoMax)`; `exposureLimited = round(isoExact) > isoMax`; `motionLimited = (t == tMotion && tMotion < cap)`.
7. `E_plan = t x min(isoExact, isoMax)`; `deficit = E_auto / E_plan`.
8. `frameDurationNs = max(t, rawMinFrameDurationNs)`; `budget = still ? tripodBudgetNs : handheldBudgetNs`; `nBudget = floor(budget / frameDurationNs)`; `nWanted = ceil(equivalentFrames x deficit - 1e-6)`; `frames = clamp(min(nWanted, nBudget, maxFrames), min(minFrames, maxFrames), maxFrames)` (`maxFrames` is the argument, which the camera caps at the free pool buffers); `captureNs = frames x frameDurationNs`.
9. Viewfinder: `t_vf = round(clamp(E_auto / isoMin, exposureMinNs, min(rawMinFrameDurationNs, exposureMaxNs)))`; `iso_vf = clamp(round(E_auto / t_vf), isoMin, isoMax)`; `need = 100 E_auto / (t_vf iso_vf)`; boost and `viewfinderDarker` exactly as M3 6.1 step 6; `viewfinderFrameDurationNs = rawMinFrameDurationNs`.

`viewfinderChanged` applies M3's hysteresis (more than 1/3 stop on `t_vf x iso_vf` and at least 500 ms since the last change). The shot's plan is recomputed at the press from the newest stats and motion, without hysteresis.

Worked examples (limits: exposure 18,500 ns to 250 ms, ISO 100 to 25,600, minimum frame duration 33,333,333 ns, boost 100 to 3199; default tuning):

| Case | Input (`t0`, ISO, p99, clipped, mid; speed, still) | Plan |
|---|---|---|
| Handheld street | 33,333,333 ns, 3,200, 0.3, 0, 0.01; 25 px/s, no | `t` 120,000,000 ns, ISO 5,333, 12 frames, capture 1.44 s, motion limited; viewfinder 33,333,333 ns ISO 25,600, boost 150 |
| Tripod, dark | 33,333,333 ns, 25,600, 0.05, 0, 0.002; 2 px/s, yes | `t` 250,000,000 ns, ISO 25,600, exposure limited, deficit 8.0, 15 frames (budget allows 16), capture 3.75 s; boost 3199, viewfinder darker |
| Dim interior | 10,000,000 ns, 100, 0.6, 0, 0.04; 40 px/s, no | `t` 15,000,000 ns, ISO 100, not motion limited, 12 frames at 33,333,333 ns, capture 399,999,996 ns; viewfinder 30,000,000 ns ISO 100, boost 100 |
| Fast motion, dark | as tripod dark; 300 px/s, no | `t` 10,000,000 ns, ISO 25,600, exposure and motion limited, 15 frames, capture 499,999,995 ns |
| Lights clipped | 33,333,333 ns, 6,400, 1.0, 0.05, 0.005; 20 px/s, no | `E_hi` = `E0 / 2` lies below `E_auto / 2`, so `E_frame = E_auto / 2`; `t` 150,000,000 ns, ISO 17,067, 12 frames, capture 1.8 s; boost 600 |

### 6.3 Capture (`ZslNightCamera.shoot`)

1. `shutterNs = elapsedRealtimeNanos()`. Plan recomputed (6.2) with `maxFrames = min(settings.maxFrames, pool.free)`; the shutter was enabled only with enough free buffers, so a reduction happens only by a race and gives the warning "reduced to <n> frames: buffers in use"; fewer than `minFrames` free fails with "no buffers".
2. `focus` = `LENS_FOCUS_DISTANCE` of the newest ring frame's result (null if the key is absent: then AF stays continuous and the warning "focus not locked" is recorded).
3. `pauseRepeating()`; `submitStills(frames x StillControls(t, iso, frameDurationNs, focus, awbLock = true, includePreview = true, tag = "night-<k>"), maxInFlight = null, sink)`. The sink takes a pool buffer per frame (`pool.acquire()`), copies rows compacted, and pairs results by timestamp (M3 `FramePairing`).
4. Progress: `Capturing(received, total, remainingNs = captureNs - (now - shutterNs))`, at least 0.
5. Wait until all frames arrive or `captureNs + 2 s` passes. Missing frames: proceed with what arrived if at least `minFrames` (warning "<k> of <N> frames arrived"), else release them and fail "no frames".
6. `resumeRepeating()` (AF continuous, AWB unlocked again).
7. `Shot(mode = "night")`: frames in timestamp order; manifest with `bracketRole = null`, `file = null`, `lensAperture` from each result, `gyro = gyro.samples(firstStart - 100 ms, lastEnd + 100 ms)` (D26), `RequestedSettings(frames, manual = true, t, iso, frameDurationNs, extraTags = {"mode": "night", "tripod", "motionSource", "speedPxPerS"})`; `plan`; rotation as M3; `framesReadyNs`; warnings.

No request sets `LENS_OPTICAL_STABILIZATION_MODE` or any vendor key.

### 6.4 Blur rescue (`sharpness.cpp`, `hl_band_energy`)

Per base frame `n` (after hot pixel correction), when `blurRescue.enabled` or `referenceRule == kSharpestAll`:

1. Grey image `g` (M2 notation: mean of the four raw values of each quad, minus each position's black), `float`, `W/2 x H/2`.
2. Band `b = g - K * g`, `K` the separable `[1 4 6 4 1] / 16` blur, edges clamped.
3. `energy = mean(b^2)` over the central half (`[W/8, 3W/8) x [H/8, 3H/8)` in grey coordinates, as M2 6.3).
4. `noise = 0.79351806640625 x F x sum_p (a_p s_p + b_p + dark_p) / 16`, with `s_p` the mean signal of plane `p` over the same region, `a, b, dark` the noise model at the frame's ISO and exposure (M2 section 7), `F` the correlation factor (1 uncalibrated). The constant is `1 - 2 K(0, 0) + sum K^2` for white noise.
5. `corrected = max(energy - noise, 0)`.

Decision (`decideBlurRescue`):

1. If `max corrected < minDetailRatio x noise` of that frame: `applied = false`, `skippedReason = "scene detail below noise"`, all weights 1.
2. `relative = corrected / max corrected`; `weight = clamp((relative - rejectBelow) / (fullAbove - rejectBelow), 0, 1)`; `rejected = weight == 0`.
3. If fewer than `min(minFrames, N)` frames have `weight > 0`: the sharpest `min(minFrames, N)` frames are kept; any of them with weight 0 gets `floorWeight` and `rejected = false`.
4. Reference (`kSharpestAll`): the kept frame with the largest `corrected` (ties: earliest); when rescue was skipped, the largest `energy`.

Rejected frames are not aligned or merged; `framesMerged` counts the kept frames.

Implementation notes (Task 4): the grey image is its own stage `hl_quad_grey_f32` (float, black subtracted per CFA position), and `hl_band_energy` takes it and outputs `b`; the driver sums `b^2` and the plane means in double. `FrameSharpness.index` is the manifest index (ruling N21). `loadBurstFolder` takes `fNumber` from the DNG's `FNumber` and falls back to the frame's `"lensAperture"` in `burst.json` when the DNG has none. Uncalibrated, blur rescue and `kSharpestAll` need `halNoiseProfile` on every used base frame, refused in the shared checks (ruling N5). The new parameters are validated: `0 <= rejectBelow < 1`, `rejectBelow < fullAbove <= 1`, `minFrames >= 1`, `0 < floorWeight <= 1`, `minDetailRatio >= 0` (ruling N22).

Implementation notes (Task 5): `runPipeline` runs the sharpness stage after hot pixels when `blurRescue.enabled` or `kSharpestAll`, each frame's noise floor from the noise model at its own ISO and exposure. With the rescue off the decision is still computed, then reported with every weight 1, none rejected, `applied = false`, `skippedReason = "disabled"`; `kSharpestAll` then ranks the kept frames by `corrected`, and by `energy` only when the decision's step 1 finds the detail below noise (the same rule as step 4 under the rescue). `sharpestReference` returns a position in the decision's frames, which `runPipeline` maps to the manifest index for `referenceIndex`. Eligibility is `rejected`, never the weight. Rejected frames are compacted out of the burst in place and their tracked bytes released (ruling N3; the vector keeps its capacity until the frames are freed after the merge, which the budget allows because the stage A estimate counts all N used frames). Under `kAuto` with the rescue the candidates are the first 3 (or nearest-shutter 3) kept frames; `kSharpestAll` builds only the reference's pyramid (ruling N4). `blurRescue.skippedReason` is `"not reached"` when a run stops before the decision. `timingsMs.sharpness` and `timingsMs.nightAdjust` are always written, 0 when not run (ruling N6). An unusable DNG `FNumber` (`0/0`, `0/1`, not one finite positive number) or a `lensAperture <= 0` is absent, not refused (a non-number `lensAperture` is still refused). Measured on the synthetic static burst (512x384, `a = 0.5`, `b = 4`, blur applied before noise): two frames blurred `k = 5` are rejected (relative about 0.08), yet the M2 merge with them has a 2% lower interior RMS error (3.65 against 3.73), since it rejects their high frequencies per frequency and still averages their low ones; at `k = 9` the rescue wins (3.73 against 3.80). The `rejectBelow` default is left as specified; the real-data evaluation (Task 8) should check it.

### 6.5 Per-frame merge weights

M2 6.5 step 4 becomes, for alternate frame `n` with weight `w_n`: `A = |D|^2 / (|D|^2 + c w_n N(k))`, `c = temporalStrength`. With `w_n = 1` this is M2 exactly. Smaller weights make `A` larger, pulling the frame's contribution towards the reference. `hl_merge`'s `Input<float> temporalStrength` becomes `Input<Buffer<float, 1>> frameStrength` (one entry per frame, the driver fills `temporalStrength x w_n`; the reference's entry is unused). The same `c_n` scales the tile-mean shrinkage (ruling N2). The products `c_n N(k)` and `c_n sigma^2 shape[0] / 256` are `strict_float`, so Halide does not contract them into FMAs and weights of 1 give M2's floats bit for bit (Task 5 review I1; pinned by a host golden from the M2 generator). `mergeFrames` refuses a `frameWeights` size other than the frame count or a weight not finite and `>= 0` (ruling N22).

### 6.6 Night white balance (`night_wb.cpp`)

On the merged Bayer (before shading), normalised by `white - black` of the reference:

1. Blocks of 8x8 quads (16x16 raw). Per block the channel means `R`, `G` (both green positions), `B`.
2. A block counts if `min(R, G, B) >= minSignal` and `max(R, G, B) <= maxSignal`.
3. If counted blocks are fewer than `minBlockFraction` of all blocks: `source = "hal"`, final neutral = HAL neutral, warning "night white balance: too few usable blocks, HAL white balance used".
4. Else `e_c = (mean over counted blocks of c^p)^(1/p)`, `p = minkowskiP`; `sog = (e_R / e_G, 1, e_B / e_G)`.
5. `final_c = exp((1 - blend) ln hal_c + blend ln sog_c)` (`hal` = the reference frame's `neutralPoint`).
6. Gains `g_c = (1 / final_c)^(1 - retainCast)`, divided by `g_G`; these replace M2's white balance gains (`ColourSetup.wbPerPosition` by CFA colour). The colour matrix stays M2's (D10 of M2).
7. `angleDeg` = angle between `hal` and `sog` as 3-vectors.

`mode == "hal"` keeps M2's behaviour and reports `source = "hal"`.

### 6.7 Night tone mapping (`night_tone.cpp`, `hl_night_adjust`)

Replaces M2 6.6 step 6 when `night.enabled`, and inserts step 6b; steps 7 to 10 then run with gain 1.

1. `Yb` = 8x8 block means of linear `Y = 0.2126 R + 0.7152 G + 0.0722 B` (after colour, before gain).
2. EV100: `ev = log2(f^2 / t) + log2(100 / iso) + log2(max(median(Yb), 1e-6) / 0.127)`, with the reference frame's f-number, exposure in seconds and ISO; 0.127 is 18% grey's raw level under saturation-based ISO. Without `fNumber`: no EV.
3. Key: `night.key` if given (`keySource "given"`); else from EV: `keyBright` at `ev >= evBright`, `keyDark` at `ev <= evDark`, linear between (`"ev"`); without EV the midpoint `(keyBright + keyDark) / 2` with the warning "no aperture: night key fixed at <k>" (`"default"`).
4. Gain (`brightnessRule == "logAverage"`): `Lw = exp(mean ln(1e-5 + Yb))`; `gain = clamp(key / Lw, 1, maxAutoGain)`; `gainCapped` and the warning "night brightness limited: gain <g> capped at <max>" when `key / Lw > maxAutoGain`.
5. Black floor: `floor = clamp(nearest-rank blackPercentile of gain x Yb, 0, blackMax)`.
6. `hl_night_adjust`, per pixel: `v = gain x RGB`; `v1 = max(v - floor, 0) / (1 - floor)`; `Y1 = lum(v1)`; `C = v1 - Y1`; `Cs` = separable Gaussian of `C` with sigma `chromaSigma` (radius `ceil(3 sigma)`, normalised taps, edges clamped; `Cs = C` when sigma is 0); `s = shadowSatMin + (1 - shadowSatMin) smoothstep(0, shadowKnee, Y1)`, `smoothstep(a, b, x) = u^2 (3 - 2u)`, `u = clamp((x - a) / (b - a), 0, 1)`; `out = max(Y1 + s Cs, 0)` per channel.
7. Steps 7 to 10 of M2 on `out` with gain 1 (`compression`, `contrast`, `sharpenAmount` from the preset); `brightnessGain` in the report is `gain`. The M3 gain map's scene luminance `L` is `lum(out)`.

Examples: `f = 2`, `t = 0.5 s`, ISO 100, `median(Yb) = 0.127` gives EV 3 and key 0.14; `f = 1.8`, `t = 0.05 s`, ISO 25,600, median 0.127 gives EV -1.98 and key 0.10. Uniform `Y = 0.01` with key 0.10 gives gain 9.990. One pixel `(0.02, 0.01, 0.01)` with gain 1, floor 0, sigma 0: `Y1 = 0.012126`, `s = 0.624784`, output R = 0.0170455.

### 6.8 Memory (stages)

As M3 6.4 with `P = W H`, `N` base frames, main camera, `N = 15`, `produceLinear` true:

| Stage | Live tracked buffers | Bytes |
|---|---|---|
| R: sharpness | frames `2 N P`; grey `P` (float, `P / 4` pixels); band `P` | 402,653,184 |
| A: align and merge | M2's stage A | 449,708,664 |
| B: finish | M2's stage B (582,664,960), gain map (779,280), night adjust output `12 P` (150,994,944) when `night.enabled` | 734,439,184 |
| C: bracket | 0 (Night has no long frame) | 0 |

Stage R counts every frame held, `2 (N + L) P + 2 P` with `L` the fused long frames (0 for Night), like stage A. `estimatePeakBytes` returns the maximum (734,439,184), under the 805,306,368-byte budget (D21). Halide temporaries of the chroma blur are per row and untracked (M2 D13 margin).

## 7. Capture and processing flow

```
press (UI thread)                     t = 0
  ZslNightCamera.shoot               plan at the press; repeating paused; N stills (t each); progress; repeating resumed
  -> Shot (mode "night")              framesReadyNs; shutter disabled until pool.free >= next plan's frames
  CameraViewModel                     JobRecord(mode "night", paramsJson = NightParams.paramsJson, nightPlan)
                                      in-memory or folder exactly as M3 (HdrSettings.hotPath)
ProcessingHub -> HdrJobRunner         prepare -> release frames -> run (night params) -> RGBA + gain map -> Ultra HDR -> EXIF -> MediaStore
```

Timings are M3's (`JobTimings`). Derived: Night result = `savedNs - shutterNs` (budget 8 s); capture = `framesReadyNs - shutterNs`, compared with `nightPlan.captureNs`; the other stages as M3.

## 8. Camera UI additions

The M3 visual design holds (colours, type, layout, motion, accessibility). Additions:

| Element | Look and behaviour |
|---|---|
| Mode dial | Two entries, "NIGHT" then "HDR", 24 dp apart; the active one primary text with the 4 dp amber dot, the other secondary text. Tap or horizontal swipe on the viewfinder switches (D25); the last mode is remembered in `SharedPreferences` "edgecam_ui", key `mode` |
| Plan label | Night: "NIGHT <N> × <exposure>", exposure `1/<round(1e9 / t)> s` below 1 s, else `<t> s` with one decimal; " · tripod" appended when `plan.tripod`. Example "NIGHT 12 × 1/8 s" |
| Chips (Night, in order) | "Uncalibrated", "Tripod: longer frames" (`tripod`), "Motion: shorter frames" (`motionLimited`), "Dark scene: exposure limited", "Viewfinder darker than photo", "Phone is hot", "Last photo failed"; at most two, then "+n" (M3 rule) |
| Shutter while capturing | The amber arc fills in proportion to `received / total`; the disc at 50% opacity; presses do nothing |
| Countdown | Centred on the viewfinder: "Hold still" (16 sp medium) over the remaining seconds with one decimal (28 sp, tabular), on a `#000000` 50% scrim pill; shown from the press until frames are ready; content description "Hold still, <s> seconds" announced once |
| Shutter content description | "Take Night photo, about <capture> seconds" |

`CameraUiLogic` rules added: `ModeChanged(m)` sets the mode, clears plan-derived chips and the countdown, and sets the shutter to `Blocked("Switching mode")` until the next `ShutterReady(true)`; `NightPlanChanged(plan)` updates the label and chips (ignored in HDR mode); `CaptureProgress(r, t, rem)` sets `captureFraction = r / t` and `countdown` to the formatted seconds (rounded up to 0.1 s); `ShotCaptured` and `ShotFailed` clear both.

## 9. Budgets, measurements and rules

| Item | Measured in | Rule |
|---|---|---|
| Night result under 8 s (umbrella) | Task 13: median and p90 of `savedNs - shutterNs` per setup (handheld, tripod) | `met` if the median is under 8,000 ms, else `missed by X ms` |
| Peak native memory under 1.5 GB | Task 12 (15 full-size synthetic frames on the phone) and Task 13 (`peakRssBytes` per job) | `met` if the maximum is under 1.5e9 bytes |
| Viewfinder 30 fps in Night | `ringFps` median | `met` at 29.5 or above |
| Capture time against plan | `framesReadyNs - shutterNs` against `nightPlan.captureNs` | Reported; more than 20% over is listed as a finding |
| Metering cost | Task 12: thumbnail plus flow time per metered frame | Median at most `meterEveryNthFrame x rawMinFrameDuration` (133 ms); else `meterEveryNthFrame` becomes 8 and the report says so |
| Tripod detection | Task 13: `nightPlan.motion.gyroPxPerS` and `tripod` per labelled shot | D23; also the detection rates (tripod shots detected, handheld shots not detected) |
| Keeper rate | Task 13: the user marks each handheld Night photo keep or not, at full size | Reported as k of n; no threshold in M4 (M7 compares) |
| Blur rescue | Task 13 and Task 8 | Rejected frames per shot; Spearman correlation between gyro-predicted blur and `relative` sharpness on bursts with gyro |

## 10. Job record additions

`mode: "night"`; `nightPlan`: the `NightPlan` serialised (frame, frames, frame duration, capture, tripod, motion-limited, exposure-limited, deficit, the `MotionEstimate`, viewfinder values). Everything else as M3 section 10, filled by M3's runner unchanged; the merged frame count is read from `pipelineReport.blurRescue.framesMerged` by the M4 report. `longFrame` is null for Night.

## 11. Failure handling

| Failure | Behaviour |
|---|---|
| Flow invalid (dark or flat scene) | Gyro speed times the OIS residual (`GYRO`); no gyro either: 30 px/s (`NONE`); recorded in `nightPlan.motion` |
| OIS not verified in the profile | Residual 1.0 (gyro speed unscaled), note in the record |
| Focus distance unavailable | AF stays continuous; warning "focus not locked" |
| Frames missing at the end of the wait | At least `minFrames`: proceed with a warning; else "no frames" and the frames are released |
| Pool cannot cover the plan | Shutter `Blocked("Processing previous photo")` |
| Scene detail below noise | Blur rescue skipped (`skippedReason`), all frames merged |
| No f-number | Night key 0.14, warning |
| Night white balance has too few blocks | HAL white balance, warning |
| Brightness gain capped | Warning in the report and the job; the photo is darker than the key |
| `kBudgetExceeded` | M3 D20 retry with fewer frames |
| Calibration missing or refused | M3 D19 (uncalibrated, chip); the sharpness noise floor then uses the HAL noise profile |

## 12. Testing

| Level | Covers | Where |
|---|---|---|
| JVM (`core`) | Night plan on the five worked examples, hysteresis, frames capped by the pool; settings and params JSON equal to `pipeline/params/night.json`; thumbnail; flow on synthetic shifts (integer, sub-pixel, noisy, flat, moving subject); Immerkær sigma; gyro speed and focal length; estimator history, still logic and fallbacks; OIS residual from a profile | Mac |
| JVM real data (skipped without `$EDGECAM_DATA`) | The motion meter on the OIS-default handheld bursts agrees with `shift.py`'s measured speed within a factor of 1.5 | Mac |
| Host C++ (`ctest -L unit`) | f-number from DNG and manifest; sharpness noise floor on white noise; blur rescue on synthetic blur; reference rule; merge weights (1 is bit-identical to M2; small weights pull towards the reference); night white balance; EV, key, log average, black floor; `hl_night_adjust` against a C++ reference; stage estimates; end-to-end Night on synthetic bursts; determinism | Mac |
| Host C++ real data (`ctest -L realdata`) | The Night preset on `2026-12-11_21-59-36` and `21-17-27`: status OK, EV and key reported, 4080x3056 output, `trackedPeakBytes <= estimatedPeakBytes` | Mac |
| Python | Motion fixture builder; `evaluate_night.py` on a synthetic burst; gyro blur and Spearman; M4 report: durations, budgets, keeper rate, tripod rule on all branches | Mac |
| JVM (`app`) | `CameraUiLogic` mode switching, Night label, chips, countdown and progress | Mac |
| Instrumented | Night metering runs and its cost; a forced-plan Night shot (frame count, exposure, locked focus, gyro coverage, pool accounting); no OIS or vendor keys; 15 full-size frames through the native pipeline with the Night preset (time and `VmHWM`) | Phone (Task 12) |
| Shooting session | Budgets, tripod rule, keeper rate, visual review | Phone with tripod (Task 13) |

## 13. What the user does

Only in Tasks 12 and 13.

1. Task 12: keep the phone connected and unlocked for about 5 minutes, lying on a table, pointing at anything.
2. Task 13 (about 30 minutes, after dark, tripod with phone clamp): push the calibration; choose a dim static scene (a street or a room lit by one small lamp); take 10 handheld Night photos, waiting for each to finish; mount the phone on the tripod and take 10 more of the same scene (check that "Tripod: longer frames" shows); take 3 handheld Night photos of a person walking slowly; with "Keep input burst" on, take 3 more handheld; take 3 handheld and 3 tripod photos with the stock camera's Night mode of the same scene; then, on the phone in Google Photos, mark each handheld EdgeCam Night photo as "keep" (sharp enough to keep at full size) or "not", and describe brightness, colour and noise against the stock photos in a few sentences.

## 14. Acceptance

M4 is done when:

1. All host C++ tests (`host` and `host-debug`), all JVM tests (`core`, `pipeline-jni`, `processing`, `app`) and the Python tests pass; `./gradlew :app:assembleDebug` builds.
2. `docs/reports/m4/offline-evaluation.md` exists (Task 8), generated from the bursts on the Mac, with HAL-preset and Night-preset rows per burst.
3. Task 12's instrumented tests pass on the phone, or each failure is recorded with its measured value and a named fallback.
4. `docs/reports/M4-report.md` exists, generated by `tools/m4_report.py` from the pulled job records, labels and notes: per setup the shot count, Night result median and p90, capture against plan, stage breakdown, peak memory, frames merged and rejected, calibration state; a verdict line per budget (`met`, `missed by X`, `not measured`); the tripod rule verdict; the keeper rate; the visual review notes.
5. `MotionTuning.stillSpeedPxPerS` equals what the tripod rule decided.

Work then stops for review before M5.

## 15. Risks

- **Phone processing time.** M2 estimated 2 to 4 s for a 15-frame merge; with 3 s of capture the 8 s budget is tight. Levers, named not applied: `maxFrames`, capture budgets, a faster merge.
- **Motion metering in the dark.** The viewfinder RAW at 33 ms is very noisy at night; flow may be invalid much of the time. The gyro fallback then depends on the OIS ratio measured in M0 on bright scenes.
- **Tripod false positives.** A phone braced on a wall can read as a tripod and get 0.25 s frames; blur rescue mitigates; the session measures detection.
- **Corner noise.** The M1 shading gain (corners about 3.5x) multiplies corner noise by the same factor; chroma smoothing hides part of it. `shadingStrength` below 1 for Night is a lever left for M7.
- **ISP-denoised RAW.** The noise floor for sharpness assumes the calibrated `a s + b` and shape; if the ISP denoises more in some frames, their sharpness drops and they are down-weighted for the wrong reason. The report lists per-frame numbers.
- **White balance under mixed light.** Shades of grey can be biased by large coloured surfaces; the 50% blend limits the damage; no accuracy claim before M7.
- **Memory.** Pool 428 MB plus the 734 MB worst-case pipeline peak plus bitmaps is about 1.3 GB by design; Task 12 measures it with 15 full-size frames.

## 16. M3 interfaces changed by M4

All changes are additive or generalise M3 behaviour without changing it; the M3 tests must still pass.

| M3 interface | Change |
|---|---|
| `Shot.plan: HdrPlan` | Becomes `plan: CapturePlan` (plain interface, not sealed, since sealed types cannot span packages; `HdrPlan` and `NightPlan` implement it); `Shot` gains `mode` |
| `ZslSession` long-frame request | Generalised to `submitStills` with a tagged-frame sink, plus `pauseRepeating`/`resumeRepeating` |
| `ExposurePart` | Gains `@Serializable` |
| `JobRecord` | Gains `nightPlan` |
| `FrameEntry` (M0/M3) | Gains `lensAperture`; `FrameEntries.fromResult` fills it |
| `PeakStages` | Gains `r` |
| `CameraUiLogic`, `CameraEvent`, `CameraUiState` | Gain the mode, Night plan, progress and countdown |
| `hl_merge` and `mergeFrames` (M2) | Scalar temporal strength becomes per-frame strengths; all ones equals M2 |
| `FrameMetadata` (M2) | Gains `fNumber` |
| `ModeParams`, `FinishParams` (M2) | Gain `referenceRule`, `blurRescue`, `brightnessRule`, `whiteBalance`, `night` |
