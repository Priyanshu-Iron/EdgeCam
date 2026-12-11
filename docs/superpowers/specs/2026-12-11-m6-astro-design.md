# M6: Astro mode, heat-aware capture and sky mosaic

**Date:** 2026-12-11
**Status:** Proposed, awaiting review
**Parent:** `2026-10-06-edgecam-architecture-design.md` (umbrella; sections 4 to 10 are binding).
**Depends on:** `2026-12-11-m4-night-design.md` (tripod detection, `ZslSession` stills and pause/resume, night white balance and tone, `CapturePlan`, `CaptureProgress`; M6 extends these and does not duplicate them), `2026-12-11-m3-hdr-design.md` (camera UI, `pipeline-jni`, bridge, `processing`, job queue, Ultra HDR output, the 805,306,368-byte phone budget), `2026-12-11-m2-pipeline-design.md` (calibration use, finish, `applyParamsJson`, the memory budget, Halide rules), `2026-12-11-m1-calibration-design.md` sections 5.2 and 6 (dark ladder, `darkHq`, noise model, dark current, hot pixel model) and the measured facts in `docs/reports/M0-report.md`. M2 to M4 are specified and partly built; M6 is designed against their specifications and lists every change it needs from them in section 17. M6 does not depend on M5.

## 1. Goal

An Astro mode for a phone on a tripod under a dark sky: press once, wait one to eight minutes, get a photo of the stars with a sharp, clean foreground; optionally several such photos stitched into a wider sky mosaic.

1. **Planned capture**: the exposure route (standard keys, or configuration E vendor long exposure), frame length, ISO and co-adding are chosen by a published signal-to-noise figure (the CCD equation, Howell 2006, *Handbook of CCD Astronomy*, ch. 4) evaluated with the M1 calibration, the measured frame cadence of each route, and the sky brightness metered before the press. Frames never trail by more than one raw pixel.
2. **Heat-aware capture**: a state machine pauses capture or lengthens the gaps between frames when the platform thermal status, the thermal headroom, the battery temperature, or a sensor-local "dark-current thermometer" (the measured excess of known hot pixels against the M1 model) rise past thresholds fixed in this document.
3. **Frame calibration** (standard astronomical reduction, Howell 2006 ch. 4): each frame is corrected for hot pixels and dark current from the M1 model, scaled to the frame's measured dark-current ratio, and flat-fielded with the M1 gain map before it is registered.
4. **Star registration**: stars are detected and centroided (SExtractor's background mesh and windowed centroid, Bertin and Arnouts 1996); every frame's sky motion is a camera rotation (a homography `H = K R K^-1`) estimated from matched star centroids (Horn 1987 absolute orientation in RANSAC, Fischler and Bolles 1981), with triangle matching (Valdes et al. 1995) when prediction fails, and refined jointly with a focal scale and one radial distortion term (Brown and Lowe 2007 bundle adjustment). No tile alignment touches the stars.
5. **Stacking**: per-CFA-plane bicubic warping (Keys 1981) and a noise-model sigma-clipped mean (IRAF `imcombine` `ccdclip`), for two registrations: the sky (rotation) and the foreground (identity). A per-pixel consistency test between the two stacks gives the sky/foreground composite.
6. **Mosaic**: two to five panels in one row, each an Astro capture, registered by star matching with the earth's rotation between panels removed for the foreground, gain-compensated and feathered (Brown and Lowe 2007; Szeliski 2006).
7. **Measurement**: the M7 astro metrics (star count, median star FWHM, sky noise, hot pixels before and after, temperature over time) implemented in `tools/` Python and validated on synthetic star fields with known rotation, star count and FWHM; a cheap indoor pre-check with the lens covered (frame cadence, dark frames, a 30-minute heat ramp); one dark-sky session on a tripod.

Not in M6: tracking mounts or any equatorial model beyond the measured sky rotation; a learned sky segmentation (D18); dark frames shot by the user during the session (D13); star reduction, star colour enhancement or any "beautification"; a multi-row mosaic (D24); the three-way benchmark (M7; the session takes stock photos for reference only); retuning HDR, Night or the M2 merge.

## 2. Facts this design rests on

| Fact (source) | Design consequence |
|---|---|
| Configuration E (vendor tags `is_motcamera2`, `current_mode`, `is_pro_mode`, `exp_pri`, `iso_pri`, stock Pro-mode request with AE on and locked) reaches 2.0 s on the main camera (`maxWorkingExposureNs` 1,999,888,448) and 4 s on the ultrawide; the standard keys stop at 0.25 s (M0 report; profile `longExposure`) | Two routes, chosen per shot by D3; both limits read from the profile and characteristics at run time |
| With configuration E, 7 or more queued requests of 1.5 s or longer make the HAL fail 5 of them; groups of at most 4 in flight work (M1 D18; M2 section 2) | Every E request window is at most 4 in flight (D5) |
| E frame spacing measured by M0 is about twice the exposure: `frameGapNs` 1,046,656,041 at 0.5 s, 2,045,952,083 at 1 s, 4,046,911,875 at 2 s (profile `longExposure.evidence.E.steps`); the 3-frame 2 s burst `2026-12-11_21-53-50` shows gaps of 4.05 s and 4.48 s | E collects light about 49% of the time; the cadence is a measured input to the route choice (D3), refreshed by the pre-check's `astroCadence` test (D27) |
| Temperature sources readable by the app: `thermalStatus`, `thermalHeadroom`, `battery`, `sysfsThermal` (zone `thermal_zone0 (aoss-0)`); `hardwareProperties` refused (DEVICE_POWER); no vendor result tag carries a temperature (profile `temperatureAccess`) | Heat control uses status, headroom and battery, plus the dark-current thermometer (D9); the sysfs zone is logged but drives nothing because its location is unknown |
| `ThermalMonitor` samples every source once a second into a one-hour ring; `burst.json` carries `temperatures` | The astro log takes its temperature timeline from the ring (section 6.3) |
| Provisional calibration `$EDGECAM_DATA/calibration/provisional/0`: 7,586 hot pixel records fitted at ISO 1600 from 10 ms and 2 s frames; noise ISOs 100 to 25,600 (`a` 0.016 to 4.31, `b` 0.52 to 41.1); one dark-current entry (ISO 1600, 10 ms and 2 s, variance 0.80 to 0.94 DN²) | The hot pixel model and dark current are the dark-frame source (D13); E is planned only at ISOs with a dark-current entry at the E exposure (D4), so the provisional store allows E only at ISO 1600 until the M1 dark session adds 6400 and 25,600 |
| RAW is not shading-corrected (M1 D7; corners about 3.5x); the M1 gain map exists | Frames are flat-fielded before registration (D14) |
| RAW is denoised by the ISP; noise is `a s + b` per CFA position (M1 D3, D6) | The route figure and the clipping noise use the calibrated model, never the HAL profile when a calibration exists |
| `LENS_INTRINSIC_CALIBRATION` advertised `[2780, 2780, 2056, 1544, 0]` (main), `LENS_DISTORTION` all zeros (`docs/device-dumps/2026-10-06-dumpsys-media-camera.txt`) | Intrinsics are read at run time; distortion is estimated from the stars (D17) because the advertised zeros say nothing |
| Main RAW 4096x3072 (half diagonal 2,560 px), focal 2,780 px: one raw pixel is 74.2 arcsec; the sky moves at most `f ω (1 + (r/f)^2)` = 0.375 px/s at the RAW corner (`ω` = 7.2921159e-5 rad/s, the sidereal rate) | A sub-frame may span at most 2.669 s of wall time (D2); the 2 s E frame trails 0.75 px |
| M4: tripod detection by gyro speed (`MotionEstimate.still`, 8 px/s); `ZslSession` with stills, pause and resume; night white balance and `hl_night_adjust`; `CaptureProgress` | Astro reuses all of them (D20, D21) |
| M3: frame pool of 17 RAW buffers (428 MB) stays allocated; pipeline budget 805,306,368 bytes; foreground service and job queue | Astro processing streams frames from disk and stays inside the same budget (D16) |
| Umbrella: "No thermal shutdown in a 30 minute Astro session"; "Peak native memory under 1.5 GB"; fallback "No exposure beyond 0.25 s: Astro stacks 0.25 s frames; the report states the measured noise cost against the planned 16 to 20 s frames"; fallback "No temperature source beyond battery and thermal status: heat-aware capture uses those two plus dark-frame drift" | Both budgets are verdicts in the report (section 12); the planner computes the noise cost against a 16 s frame for every shot (section 6.1 step 9) |

## 3. Decisions

Each decision: what, why, and the cost if it turns out wrong.

| # | Decision | Why | Cost if wrong |
|---|---|---|---|
| D1 | "Mosaic" in the umbrella means a multi-panel sky mosaic: 2 to 5 Astro captures in one horizontal row, turned on the tripod between panels, stitched by star matching into one wider photo | In astrophotography "mosaic" names exactly this; the umbrella lists it beside Astro and heat-aware capture with no other definition; a Bayer "mosaic" is already the input of every mode, and drizzle is not a user-visible outcome | If the brief meant something else, the mosaic (Task 9 and part of Task 12) is extra work; everything else in M6 stands alone |
| D2 | A sub-frame may span at most `trailBudgetPx / (f ω (1 + (r/f)^2))` of wall time, `trailBudgetPx` = 1.0 raw pixel, `r` the RAW half diagonal, `ω` the sidereal rate | The sky's apparent speed is largest at the corner of a rectilinear image (`d(f tan θ)/dθ = f sec²θ`); a 1-pixel trail broadens a 3-pixel star by under 10% | Stars near the celestial equator in the corners are slightly elongated; the FWHM metric shows it |
| D3 | Route and ISO maximise the faint-star figure `M = g t / sqrt(p (a g k100 t + b + d(t)))` (`g` = ISO/100, `t` the frame exposure, `p` the measured frame period, `a`, `b`, `d` the calibrated noise at that ISO, `k100` the metered sky in DN/s at ISO 100) over the candidates of D4, subject to the sky using at most 15% of the range per frame; standard wins ties within 2% | This is the CCD equation for a source fainter than the sky, per square root of wall time, so it compares a 2 s frame at 49% duty with 0.25 s frames at full duty honestly. With the fixture calibration it picks E only under very dark skies (`k100` 0.05) and the standard route from `k100` 0.5 (section 6.1 examples) | If the calibrated `b` or the E cadence is wrong, the worse route is chosen near the crossover; Task 15 measures both routes on one field and applies rule R1 |
| D4 | Candidates: standard route at `t = min(standard max, trail limit)` and every calibrated ISO inside the advertised range; E at `t = min(profile maxWorkingExposureNs, trail limit)` and only the calibrated ISOs that have a `noise.darkCurrent` entry at that ISO reaching `0.99 t`; E only when the profile's `longExposure` verdict is `works` with `bestConfiguration` `E` and a cadence is known | The dark variance at the E exposure is needed in the figure and in the clipping noise, and it was measured on E frames; no ISO is used where the noise is guessed | Until the M1 dark session runs, E is limited to ISO 1600 (provisional store); the report shows the excluded candidates and why |
| D5 | E frames are requested one at a time with at most 4 in flight; standard frames come from one repeating RAW request at the standard maximum exposure, co-added on the phone into sub-frames of `k = floor(trailLimit / standardPeriod)` frames (at most 64) | The HAL limit (M1 D18); co-adding gives sub-frames as long as the trail limit allows without storing every 0.25 s frame (960 frames in 4 minutes would be 24 GB) | Co-adding loses the per-frame record; a frame with a passing car's light is averaged into its sub-frame and must be clipped at the sub-frame level |
| D6 | Sub-frames are written as plain sums: 16-bit uncompressed CFA DNGs from our own writer, `BlackLevel` = the sum of the frames' dynamic black levels, `WhiteLevel` = `k x white`; `burst.json` frame entries gain `coaddCount` | Exact and lossless (64 x 1023 = 65,472 fits 16 bits); `DngCreator` would write the single-frame black and white levels; the pipeline already takes black and white from `burst.json` per frame (M2 6.1) | A third-party editor that ignores `BlackLevel` rationals shows a lifted black; our pipeline is unaffected |
| D7 | Shot length is chosen in settings (1, 2, 4 or 8 minutes; default 4); sub-frames are capped at 256 and by free storage (with 10% margin); fewer than 8 sub-frames refuses the shot | Four minutes is the length published for phone astro capture (Kainz and Murthy 2019, Google AI blog, "Astrophotography with Night Sight on Pixel Phones") and turns the sky by 1.0°, which keeps the foreground composite clean; 8 minutes of standard sub-frames is about 4.8 GB on disk | Users wanting longer integrations shoot several shots; the stack cannot combine separate shots in M6 |
| D8 | Heat states RUN, THROTTLE, PAUSE, STOP. THROTTLE when thermal status >= MODERATE (2), headroom >= 0.85, battery >= 40.0 °C or ρ >= 2.0; PAUSE when status >= SEVERE (3), headroom >= 0.95, battery >= 42.0 °C or ρ >= 4.0; STOP when status >= CRITICAL (4) or paused more than 300 s in total. PAUSE ends after at least 30 s (doubling after each consecutive pause caused by ρ) when status <= LIGHT (1), headroom <= 0.85 and battery <= 40.0 °C, into THROTTLE; THROTTLE ends after 60 s with status <= 1, headroom <= 0.75, battery <= 38.5 °C and ρ <= 1.5 | Headroom is the platform's forecast as a fraction of SEVERE (Android `PowerManager.getThermalHeadroom`: 1.0 means SEVERE throttling), so 0.85 and 0.95 leave 15% and 5% margin; SEVERE is when the platform itself starts cutting performance, CRITICAL is one step before shutdown; battery charging is restricted from about 45 °C (JEITA guidelines), so 42 °C keeps 3 °C margin; ρ = 2 is one doubling of dark current, about +6 °C at the sensor (silicon dark current doubles every 6 to 7 °C, Widenhorn et al. 2002), ρ = 4 two doublings. Every resume threshold sits below its trigger (hysteresis) | Too cautious: shots take longer and the pause fraction shows it (pre-check, Task 14). Too lax: the phone heats towards CRITICAL, which STOP still catches before a shutdown |
| D9 | THROTTLE inserts an idle gap equal to one sub-frame period after every sub-frame (50% duty); PAUSE stops the repeating request and submits nothing; the camera session stays open; STOP ends the capture and keeps every sub-frame already written | Sensor readout and the ISP stream are the camera's heat sources and stop with the requests; reopening a session costs seconds and risks HAL state changes | Session open but idle still draws some power; the heat ramp (Task 14) measures whether PAUSE cools |
| D10 | The dark-current thermometer ρ: over the at most 256 hot pixel records with the largest rate whose predicted rate excess `k g rate100 t` is at least 20 DN, the median of `(v - m - k g offset100) / (k g rate100 t)`, `v` the sub-frame value and `m` the median of its four same-colour neighbours at distance 2; null with fewer than 20 usable records | The only temperature reading at the sensor itself; dark current rises exponentially with temperature, the offset term does not; the median of hundreds of ratios is robust to stars and noise. ρ is 1 at the temperature of the M1 dark session by construction | A calibration fitted at an unknown temperature makes ρ relative, not absolute; thresholds are on ρ, so a cold night simply never throttles on it |
| D11 | During capture the viewfinder stream is stopped; the screen shows the newest sub-frame (stretched thumbnail), progress, heat state and temperatures at window brightness 0.05 | Less heat and less light pollution for the photographer; the viewfinder at 0.25 s frames shows nothing useful during a long capture | The user cannot reframe during a shot; "Stop" ends it and keeps the frames |
| D12 | Processing of astro jobs is held while an astro capture is running and while thermal status is SEVERE or worse (`JobQueue` hold predicate) | Processing heats the phone and competes for storage bandwidth with sub-frame writes | Results appear only after the capture session; the user is told "Processing waits until capture ends" |
| D13 | Dark-frame subtraction uses a synthetic master dark from the M1 model, scaled by each sub-frame's ρ: hot pixels (predicted excess above 5 sigma of the dark noise, M1 6.4 with `k`) are replaced by the mean of the middle two of their four same-colour neighbours; warm pixels (between 1 and 5 sigma) have their predicted excess subtracted; each plane's predicted dark mean offset (`meanOffsetDn`, interpolated in `t`, minus its value at the shortest exposure, times `(iso / entry.iso) ρ k`) is subtracted. No dark frames are shot in the session | Dark scaling by a measured dark-current ratio is the standard way to use a master dark at a different temperature (dark-frame optimisation); a phone has no shutter, so a matched dark needs the user to cover the lens mid-session without moving the tripod | Pixels whose dark current is not linear in exposure or temperature keep residuals; the stack's clipping removes most of them in the sky (the sky moves across them) but not in the foreground; session warm pixels (D15) catch the rest |
| D14 | Each sub-frame is flat-fielded with the M1 gain map before registration (when the store says `rawShadingApplied == false`), and the finish then skips shading | Light frames are calibrated before registration in astronomical reduction because the sky moves across the fixed vignetting; flat-fielding after stacking would mix vignetting from different sensor positions into one sky point and bias the clipping | None beyond M1's shading risk; the noise model is multiplied by the gain squared so clipping stays correct |
| D15 | Session warm pixels: on the identity mean of the first min(N, 16) calibrated sub-frames, per CFA plane, a pixel more than 8 predicted sigma (of that mean) above the median of its 8 same-colour neighbours, with no same-colour neighbour above 4 sigma, is a session hot pixel and is replaced in every sub-frame | The M1 map was fitted at another temperature and ISO; isolation rejects stars, which cover several same-colour pixels | A very faint star exactly on one plane pixel in all 16 frames would be removed; the sky moves, so it does not stay on one pixel |
| D16 | Astro input is streamed from disk: a new `runAstro` reads rows of sub-frames through a frame source, never holding all frames; registration reads each sub-frame once; stacking reads row bands of every sub-frame per output strip, with the strip height set so that both hypotheses' samples fit `stripBudgetBytes` (256 MiB) | 96 sub-frames are 2.4 GB; the 805 MB budget holds only a band of all of them; DNG rows are contiguous so each band read is sequential | Band reads grow with rotation (`W sin θ` extra rows); at 8 minutes (2°) about 1.6x the frame data is read; processing time is reported |
| D17 | Sky registration model: a rotation of the camera, `x' = K D(R D^-1(K^-1 x))`, with `K` from `LENS_INTRINSIC_CALIBRATION` (else focal length and sensor size), refined jointly with one focal scale `s` and one radial term `k1` (`D`: `x_d = x_u (1 + k1 |x_u|^2)` in normalised coordinates) over all frames by Levenberg-Marquardt with a Huber loss (Brown and Lowe 2007); scale and `k1` stay fixed (1 and 0) when the largest star displacement is under 20 raw px. A frame whose median residual stays above 0.5 raw px gets a general homography (normalised DLT, Hartley 1997, in RANSAC) if that lowers its median residual by 30% | Stars are at infinity, so the sky motion is exactly a camera rotation (a constrained homography: 3 parameters per frame instead of 8, far better conditioned over a 73° field than a similarity, which is wrong away from the pole); the lens's real distortion is unknown (advertised zeros) and grows with displacement | A lens with strong higher-order distortion leaves edge residuals; the per-frame homography fallback and the residual report expose it |
| D18 | Sky and foreground are separated by a per-pixel consistency test: for each hypothesis (sky rotation, identity) the robust dispersion `q` of the warped samples about their median in predicted-sigma units; evidence `e = ln((q_fg + 0.05) / (q_sky + 0.05))` averaged over each quad, Gaussian-smoothed (sigma 8 grey px); sky weight `w = 1 / (1 + exp(-e / 0.15))`; `w = 0` where the sky stack covers fewer than a quarter of the frames | A likelihood-style comparison of two registration hypotheses under the calibrated noise model needs no learned model (Kainz and Murthy 2019 used a CNN we do not have). Where neither hypothesis sees moving structure the two stacks are equal, so the weight does not matter there | At the horizon, a band as wide as the sky's motion is given to the foreground (stars trail slightly there); a featureless dark sky over a lit foreground is handled; the synthetic test (E6) and the visual review judge it |
| D19 | Stacking is a sigma-clipped mean with the calibrated noise (`ccdclip`): per pixel and hypothesis, centre = median, `sigma^2 = n2 (a c + k b + k ρ dark) G^2` (`n2` = 0.66306 for bicubic-warped sky samples, 1 for identity; `G` the flat-field gain), reject `|x - c| > 3 sigma`, centre = mean of kept, repeat once; fewer than 5 samples: plain mean. The M2 robust merge is not used | Published rejection with a known noise model is robust for small N where data-derived sigma is not; M2's merge uses integer tile offsets (rotation needs sub-pixel offsets that vary across the frame) and its spatial Wiener step removes faint stars | A noise model that underestimates the true variance rejects good samples (the kept fraction is reported per pixel and as a mean) |
| D20 | The reference sub-frame is the middle one in time (`floor(N / 2)`) | It minimises the largest rotation any frame needs | The moment shown is the middle of the shot |
| D21 | Astro needs a tripod: the shutter is enabled only when M4's `MotionEstimate.still` has held for 2 s; sub-frames during which the gyro speed exceeded 3 x `stillSpeedPxPerS` are marked `moved` and excluded by the pipeline | A handheld astro shot cannot work; reusing M4's measured rule avoids a second threshold | A tripod in wind is rejected; the chip says "Needs a tripod" |
| D22 | Focus: AF off at `LENS_FOCUS_DISTANCE` = 0 dioptres (infinity) plus the settings' `focusDioptres` offset (default 0); the sky session applies rule R2 | The focus calibration is APPROXIMATE (umbrella section 3), so 0 may not be true infinity; a measured rule on stars decides the offset once | Until Task 15, stars may be slightly soft |
| D23 | Astro finish: the composite runs M2's finish with shading skipped (D14), M4's night white balance, M4's night tone with a fixed key 0.05 and chroma sigma 1.0, sharpening 0, M3's gain map; output Ultra HDR JPEG as M3 | Reuses tested code; a fixed key renders the sky dark but visible (sRGB about 63/255); sharpening haloes stars | A bright city sky stays bright (gain is never below 1); the key is one parameter |
| D24 | Mosaic: one row of 2 to 5 panels, 35% overlap target, guided by bias-corrected gyro yaw; panels are processed as ordinary astro jobs that also save a panel package; the mosaic job registers panels by triangle matching and rotations (refined jointly), removes the earth's rotation between panel times for the foreground using the rotation axis and rate each panel measured, projects onto a cylinder about the centre panel's vertical axis at half resolution (quad-binned RGB), compensates gains (Brown and Lowe 2007) and feathers (Szeliski 2006) | One row covers the Milky Way arch, the common use; half resolution keeps five panels and the canvas inside the budget (canvas at most 16 MP); measured pole and rate keep the foreground continuous although the sky turned between panels | A mosaic has a quarter of a single photo's pixels per panel area; a panel with an unreliable rotation axis registers the foreground by the sky rotation, with a warning |
| D25 | Standard is the fallback route whenever E is unavailable; every plan records the predicted noise cost against a 16 s, full-duty frame at the same ISO (the umbrella's planned 16 to 20 s frames) | The umbrella's named fallback requires the cost to be stated, not hidden | None |
| D26 | Python metrics are independent of the C++ pipeline: their own background mesh, matched filter, peaks and a least-squares Gaussian fit, in NumPy only | The metrics judge the pipeline; sharing code would let a shared bug pass | Two star detectors to maintain |
| D27 | The pre-check is two probe tests run with the lens covered indoors: `astroCadence` (frame periods of both routes, E ISO honoured, E dark variance against standard) and `astroHeatRamp` (30 minutes of the real capture loop on the standard route at the highest ISO, the hottest case, with heat control on) | Everything that does not need stars is measured before the dark-sky night, on the M1 dark-session setup; the profile then carries the measured cadence the planner reads (umbrella rule 2) | The heat ramp indoors at room temperature is warmer than a night outside; it is the pessimistic case |
| D28 | Thresholds for the synthetic end-to-end evaluation (section 10) are fixed now; one sweep is allowed (`kappa` in {2.5, 3.0, 3.5} x `layerSigmaGreyPx` in {4, 8, 16}), chosen by the number of thresholds met, ties to the defaults | Prevents tuning against the test after seeing it | A threshold set too strict is reported as failed, not moved |

## 4. Structure

```
core/
  BurstManifest.kt            FrameEntry gains `coaddCount: Int? = null` (schema stays 1)
  calibration/CalibratedNoise.kt, HotPixelRecords.kt     M1 store read for planning and the thermometer
  astro/   AstroTuning, AstroCadence (+ CadenceModel), AstroOptics, AstroPlanner, AstroPlan, RouteCandidate,
           AstroSettings(+Store), AstroParams, SkyMeter, HeatTuning, HeatController, DarkThermometer,
           CoAdder, SumDngWriter, AstroLog(+Store), MosaicRef, YawTracker
  jobs/JobRecord.kt           gains `astroPlan`, `astroInput`, `heat`, `dependsOn`
camera/
  astro/   AstroSession, AstroCaptureController, AstroCamera (interface, state), ZslAstroCamera, AstroIntrinsics
  probe/tests/AstroCadenceTest.kt, AstroHeatRampTest.kt
pipeline/
  include/edgecam/astro.h     AstroInput, FrameSource, AstroParams, MosaicParams, runAstro, runMosaic, estimates
  src/dng_rows.{h,cpp}        row-range reading of uncompressed DNG strips or tiles; folder frame source
  src/astro_calibrate.{h,cpp} ρ, hot/warm/dark correction, flat field, session hot pixels
  src/stars.{h,cpp}           background mesh, matched filter, peaks, windowed centroids
  src/register.{h,cpp}        rotation model, matching, RANSAC, triangles, LM refinement, homography fallback, pole
  src/stack.{h,cpp}           warp meshes, strip driver, ccdclip, layer evidence and composite
  src/mosaic.{h,cpp}          panel packages, pair matching, cylinder canvas, gains, feathering
  src/astro.cpp               runAstro, runMosaic, reports
  generators/astro_warp_generator.cpp    hl_astro_warp
  generators/star_filter_generator.cpp   hl_star_filter
  src/finish.{h,cpp}          M2 finish split into linearRgbFromBayer and toneAndOutput (M2 change)
  params/astro.json           the Astro preset
  tests/synthetic_sky.{h,cpp} star fields with known rotation, PSF and hot pixels
  jni/bridge.{h,cpp}          prepareAstroFolder, prepareMosaic, progressJson, writeAstroPanel (M3 change)
pipeline-jni/   NativePipeline gains the matching externals
processing/     AstroJobRunner; ProcessingHub dispatch by mode; JobQueue hold predicate and dependsOn
app/
  camera/  CameraUiLogic (ASTRO), AstroLabels, AstroCaptureOverlay, MosaicGuide; ModeDial three entries
  ProcessingScreen.kt         Astro settings
tools/
  edgecam_tools/synth_sky.py, astro_metrics.py, m6_astro.py
  astro_metrics.py, evaluate_astro.py, m6_report.py
```

Module rules are M3's. No new module. Phone storage adds `astro_settings.json`, `astro-inputs/<folder>/` (sub-frame DNGs, `burst.json`, `astro.json`; deleted after success unless kept, kept inputs move to `bursts/`) and `astro-panels/<mosaicId>/<panel>/` (panel packages; deleted after the mosaic succeeds unless kept).

## 5. Interfaces

### 5.1 Pipeline (C++)

```cpp
namespace edgecam {
// FrameMetadata (M2) gains: int coaddCount = 1;   // frames summed into this one; black and white are already sums

class FrameSource {                                  // rows of raw frames, row-major uint16
public:
    virtual ~FrameSource() = default;
    virtual Status readRows(int frame, int y0, int rows, uint16_t* dst) = 0;   // y0 >= 0, y0 + rows <= height
};
std::unique_ptr<FrameSource> memoryFrameSource(std::vector<uint16_t> pixels, int width, int height);   // tests

struct Intrinsics { double fx = 0, fy = 0, cx = 0, cy = 0; std::string source; };   // raw image coordinates
struct AstroInput {
    std::string cameraId, model, buildFingerprint, sourceFolder;
    int width = 0, height = 0; Cfa cfa = Cfa::kRGGB;
    std::vector<FrameMetadata> frames;               // sub-frames, timestamp order
    std::vector<bool> moved;                         // per sub-frame, from astro.json (D21)
    DngColorInfo color; Intrinsics intrinsics;
    std::unique_ptr<FrameSource> source;
};
Status loadAstroFolder(const std::string& folder, AstroInput* out);   // burst.json, astro.json, DNG row reader

struct AstroParams {
    bool enabled = false;
    double kappa = 3.0; int clipIterations = 2; int minFramesForClip = 5;
    int darkScaleMaxRecords = 256, darkScaleMinRecords = 20; double darkScaleMinPredictedDn = 20.0;
    double hotSigma = 5.0, warmSigma = 1.0;
    int sessionHotFrames = 16; double sessionHotSigma = 8.0, sessionHotNeighbourSigma = 4.0;
    int maxStars = 400; double detectSigma = 5.0, filterFwhmGreyPx = 1.5; int meshGreyPx = 64;
    double matchRadiusPx = 12.0, inlierPx = 1.5; int ransacIterations = 256, minMatches = 12; double minInlierFraction = 0.3;
    int triangleStars = 40;
    bool refineDistortion = true; double minDisplacementForRefinePx = 20.0, huberPx = 1.0;
    double homographyFallbackPx = 0.5, homographyImprovement = 0.3;
    int meshStepRawPx = 32; size_t stripBudgetBytes = 268435456;
    double layerSigmaGreyPx = 8.0, layerTemperature = 0.15, layerEpsilon = 0.05, minSkyCoverage = 0.25;
    int maxSubFrames = 256; int threads = 0;          // 0 = std::thread::hardware_concurrency()
};
// ModeParams (M2) gains: AstroParams astro;  FinishParams gains: bool shadingPreApplied = false;
struct MosaicParams { int maxCanvasPixels = 16000000; int matchStars = 60, minPairInliers = 15;
                      double gainSigmaN = 0.01, gainSigmaG = 0.1, siderealTolerance = 0.05; };

struct AstroProgress { std::atomic<int> stage{0}, done{0}, total{0}; };   // stage: 0 load, 1 calibrate+detect, 2 register, 3 stack, 4 finish
PipelineOutput runAstro(AstroInput&& input, const Calibration* calibration, const ModeParams& params, AstroProgress* progress);
size_t estimateAstroPeakBytes(int width, int height, int subFrames, const ModeParams& params);

struct PanelPackage { std::string dir; };            // merged.dng, panel.json, sky_weight.bin (section 6.11)
Status writePanelPackage(const std::string& dir, const PipelineOutput& astroOutput, const AstroInput& metadata);
PipelineOutput runMosaic(const std::vector<PanelPackage>& panels, const Calibration* calibration,
                         const ModeParams& params, const MosaicParams& mosaic, AstroProgress* progress);
size_t estimateMosaicPeakBytes(int panelWidth, int panelHeight, int panels, const ModeParams& params, const MosaicParams& mosaic);
}
```

`PipelineOutput` keeps its M2/M3 shape: `finished`, `gainMap`, `linear` (the composite as M2's merged Bayer, for `merged.dng`), `reportJson`. The astro report adds the `astro` object of section 11.

Internal interfaces:

```cpp
// astro_calibrate.h
struct HotPredict { double offsetDn = 0, rateDn = 0; };   // k g offset100, k g rate100 t
struct RhoEstimate { std::optional<double> rho; int used = 0; };
RhoEstimate darkScale(const uint16_t* frame, int width, int height, const std::array<float, 4>& black,
                      const HotPixelMap& map, const FrameMetadata& meta, const AstroParams& params);
struct CalibrationCounts { int hotReplaced = 0, warmSubtracted = 0, sessionReplaced = 0; };
void calibrateRows(std::vector<float>& rows /* DN above black, in place */, int y0, int rowCount, int width, Cfa cfa,
                   const FrameMetadata& meta, double rho, const PlaneNoise& noise, const HotPixelMap& map,
                   const std::vector<uint32_t>& sessionHot, const ShadingCalibration* flat, CalibrationCounts* counts);
// stars.h
struct Star { double x = 0, y = 0;       // raw pixel coordinates of the centroid
              double flux = 0, peak = 0, snr = 0, fwhmGreyPx = 0; bool saturated = false; };
std::vector<Star> detectStars(const Image<float>& grey, const Image<float>& noiseSigma, double saturationGrey,
                              const AstroParams& params, MemoryBudget& budget);
// register.h
struct Rotation { std::array<double, 9> r{1, 0, 0, 0, 1, 0, 0, 0, 1}; };
struct CameraModel { Intrinsics k; double scale = 1.0, k1 = 0.0; };
std::array<double, 2> project(const CameraModel& m, const std::array<double, 3>& ray);
std::array<double, 3> unproject(const CameraModel& m, double x, double y);
Rotation kabsch(const std::vector<std::array<double, 3>>& from, const std::vector<std::array<double, 3>>& to);
struct FrameRegistration { int index = 0; bool ok = false; std::string model;   // "rotation", "homography"
                           Rotation r; std::optional<std::array<double, 9>> h; int matches = 0, inliers = 0;
                           double medianResidualPx = 0, p90ResidualPx = 0; std::string failure; };
struct PoleEstimate { std::array<double, 3> axis{}; double rateRadPerS = 0, rateRatio = 0; bool reliable = false; };
struct Registration { CameraModel model; std::vector<FrameRegistration> frames; PoleEstimate pole; double totalRotationDeg = 0; };
Registration registerFrames(const std::vector<std::vector<Star>>& stars, const std::vector<int64_t>& midTimesNs,
                            int reference, const Intrinsics& k, int width, int height, const AstroParams& params);
std::vector<std::pair<int, int>> triangleMatch(const std::vector<Star>& a, const std::vector<Star>& b, int count);
// stack.h
struct ClipNoise { double a = 0, kb = 0, kDark = 0, n2 = 1; };   // sigma^2 = n2 (a c + kb + kDark) G^2
struct ClipResult { float mean = 0; uint16_t kept = 0; float q = 0; };
ClipResult clipPixel(float* samples, int n, const ClipNoise& noise, double gain, const AstroParams& params);
}
```

Halide generators: `hl_astro_warp` (inputs: one calibrated plane `Buffer<float, 2>`, the frame's mapping mesh `Buffer<float, 3>` of source raw coordinates at raw nodes every `meshStepRawPx`, the plane's CFA offset and the output strip's origin; output `Buffer<float, 2>`, NaN where any of the 16 taps falls outside the source plane); `hl_star_filter` (background-subtracted grey to the matched-filter significance image).

### 5.2 Kotlin core (`com.edgecam.core.astro`, `com.edgecam.core.calibration`)

```kotlin
data class HotPixelRecord(val x: Int, val y: Int, val offsetDn100: Float, val rateDnPerS100: Float)
object HotPixelRecords { fun read(file: File): List<HotPixelRecord> }          // ECHP v1 (M1 6.3); throws on a bad file
class CalibratedNoise(file: CalibrationFile) {
    val isos: List<Int>                                                       // calibrated, ascending
    fun ab(iso: Int): Pair<Double, Double>?                                    // mean over CFA positions; null if not calibrated
    fun darkVariance(iso: Int, exposureNs: Long): Double                       // M1 6.4 dark_p, mean over positions
    fun darkMeanOffset(iso: Int, exposureNs: Long): Double                     // same rule on meanOffsetDn, scaled by iso / entry.iso
    fun eIsos(exposureNs: Long): List<Int>                                     // D4: dark-current entry at that ISO reaching 0.99 t
}

enum class AstroRoute { STANDARD, E }
enum class RouteChoice { AUTO, STANDARD, E }
data class CadenceModel(val alpha: Double, val betaNs: Long) { fun periodNs(exposureNs: Long): Long }
data class AstroCadence(val standardPeriodNs: Long?, val e: CadenceModel?, val eMaxExposureNs: Long?, val source: String)
object AstroCadences { fun fromProfile(profile: DeviceProfile?, cameraId: String, rawMinFrameDurationNs: Long): AstroCadence
                       fun fit(points: List<Pair<Long, Long>>): CadenceModel? }   // least squares p = alpha t + beta
data class AstroOptics(val focalPx: Double, val halfDiagonalPx: Double)
data class AstroTuning(val trailBudgetPx: Double = 1.0, val siderealRadPerS: Double = 7.2921159e-5, val skyMaxFraction: Double = 0.15,
                       val maxCoadd: Int = 64, val minSubFrames: Int = 8, val maxSubFrames: Int = 256,
                       val standardPreference: Double = 0.98, val storageMargin: Double = 1.1, val referenceLongFrameNs: Long = 16_000_000_000)
@Serializable data class RouteCandidate(val route: AstroRoute, val iso: Int, val exposureNs: Long, val periodNs: Long,
                       val skyDn: Double, val varianceDn2: Double, val merit: Double, val allowed: Boolean, val reason: String?)
@Serializable data class MosaicRef(val id: String, val panel: Int, val panels: Int)
@Serializable data class AstroPlan(val route: AstroRoute, val frame: ExposurePart, val coadd: Int, val framePeriodNs: Long,
                       val subFramePeriodNs: Long, val subFrames: Int, val durationNs: Long, val trailLimitNs: Long,
                       val trailPxPerSubFrame: Double, val skyRateDnPerS100: Double, val merit: Double,
                       val costVsLongFrame: Double, val candidates: List<RouteCandidate>, val bytesNeeded: Long,
                       val forced: Boolean, val warnings: List<String>, val mosaic: MosaicRef? = null) : CapturePlan
class AstroPlanner(private val limits: SensorLimits, private val noise: CalibratedNoise?, private val cadence: AstroCadence,
                   private val optics: AstroOptics, private val white: Int, private val black: Double,
                   private val width: Int, private val height: Int, private val tuning: AstroTuning = AstroTuning()) {
    fun trailLimitNs(): Long
    fun plan(skyRateDnPerS100: Double, durationNs: Long, choice: RouteChoice, freeBytes: Long, mosaic: MosaicRef? = null): AstroPlan
}
object SkyMeter { fun rateDnPerS100(thumbnail: Thumbnail, exposureNs: Long, iso: Int): Double }   // median of M4 thumbnail pixels

@Serializable data class AstroSettings(val durationMin: Int = 4, val route: RouteChoice = RouteChoice.AUTO, val mosaicPanels: Int = 1,
                       val focusDioptres: Float = 0f, val keepInputBurst: Boolean = false, val keepRaw: Boolean = false)
class AstroSettingsStore(private val dir: File) { fun load(): AstroSettings; fun save(settings: AstroSettings) }
object AstroParams { fun paramsJson(settings: AstroSettings, keepRaw: Boolean, gainMapSupported: Boolean): String }

enum class HeatState { RUN, THROTTLE, PAUSE, STOP }
data class HeatTuning(val throttleStatus: Int = 2, val pauseStatus: Int = 3, val stopStatus: Int = 4, val calmStatus: Int = 1,
                      val throttleHeadroom: Double = 0.85, val pauseHeadroom: Double = 0.95, val resumeHeadroom: Double = 0.85,
                      val runHeadroom: Double = 0.75, val throttleBatteryC: Double = 40.0, val pauseBatteryC: Double = 42.0,
                      val resumeBatteryC: Double = 40.0, val runBatteryC: Double = 38.5, val throttleRho: Double = 2.0,
                      val pauseRho: Double = 4.0, val runRho: Double = 1.5, val minPauseNs: Long = 30_000_000_000,
                      val calmForRunNs: Long = 60_000_000_000, val maxPausedNs: Long = 300_000_000_000)
data class HeatInput(val nowNs: Long, val status: Int?, val headroom: Double?, val batteryC: Double?, val rho: Double?)
@Serializable data class HeatEvent(val atNs: Long, val from: HeatState, val to: HeatState, val reason: String)
class HeatController(private val tuning: HeatTuning = HeatTuning()) {
    val state: HeatState
    fun update(input: HeatInput): HeatState                 // records a HeatEvent on every change
    fun events(): List<HeatEvent>
    fun pausedNs(nowNs: Long): Long
    fun idleAfterSubFrameNs(subFramePeriodNs: Long): Long  // THROTTLE: subFramePeriodNs, else 0
}
data class RhoEstimate(val rho: Double?, val used: Int)
object DarkThermometer {
    fun select(records: List<HotPixelRecord>, maxRecords: Int = 256): List<HotPixelRecord>   // largest rate; ties y, x
    fun rho(sum: ShortArray, width: Int, height: Int, black: FloatArray, records: List<HotPixelRecord>,
            iso: Int, exposureNs: Long, coadd: Int, minPredictedDn: Double = 20.0, minRecords: Int = 20): RhoEstimate
}
class CoAdder(val width: Int, val height: Int, val maxCount: Int = 64) {
    val count: Int
    fun add(samples: ShortBuffer, black: FloatArray)       // unsigned 16-bit samples; black summed per CFA position
    fun sumBlack(): FloatArray
    fun drainTo(out: ShortArray)                            // the sums as unsigned 16-bit; resets
}
data class SumDngMeta(val width: Int, val height: Int, val cfa: String, val blackLevel: FloatArray, val whiteLevel: Int,
                      val color: DngColorInfo, val neutral: FloatArray, val exposureNs: Long, val iso: Int,
                      val fNumber: Float?, val software: String)
object SumDngWriter { fun write(out: File, pixels: ShortArray, meta: SumDngMeta) }
@Serializable data class SubFrameLog(val index: Int, val file: String, val firstTimestampNs: Long, val lastTimestampNs: Long,
                      val frames: Int, val rho: Double?, val rhoUsed: Int, val heat: HeatState, val moved: Boolean,
                      val gyroPxPerS: Double?)
@Serializable data class AstroLog(val schemaVersion: Int = 1, val plan: AstroPlan, val intrinsics: List<Double>, val intrinsicsSource: String,
                      val focusDioptres: Float, val subFrames: List<SubFrameLog>, val heatEvents: List<HeatEvent>,
                      val pausedNs: Long, val throttledNs: Long, val stoppedEarly: String?, val mosaic: MosaicRef?)
class YawTracker { fun calibrateBias(samples: List<GyroSample>); fun add(sample: GyroSample); val yawDeg: Double; fun reset() }
```

`ExposurePart`, `SensorLimits`, `Thumbnail`, `CapturePlan`, `DngColorInfo` are M3/M4 types.

### 5.3 Camera (`com.edgecam.camera.astro`)

```kotlin
sealed interface AstroCameraState {
    data object Closed : AstroCameraState
    data class Framing(val plan: AstroPlan?, val canShoot: Boolean, val blockedReason: String?, val skyRate: Double?) : AstroCameraState
    data class Capturing(val subFramesDone: Int, val subFramesPlanned: Int, val elapsedNs: Long, val heat: HeatState,
                         val batteryC: Double?, val rho: Double?, val preview: Bitmap?) : AstroCameraState
    data class Failed(val message: String) : AstroCameraState
}
data class AstroCapture(val folder: File, val plan: AstroPlan, val log: AstroLog, val warnings: List<String>)
interface AstroCamera {
    val state: StateFlow<AstroCameraState>
    suspend fun open(cameraId: String, preview: Surface, settings: AstroSettings, mosaic: MosaicRef?)
    suspend fun shoot(deviceOrientation: Int): AstroCapture          // returns when capture ends (planned, stopped or STOP)
    fun stop()                                                        // ends the capture early; frames kept
    fun close()
}
class ZslAstroCamera(context: Context, private val gyro: GyroRecorder, private val thermal: ThermalMonitor,
                     private val profile: DeviceProfile?, private val calibration: CalibrationFile?, private val calibrationDir: File?) : AstroCamera
```

`AstroSession` (one Camera2 session, RAW only, no preview): `startStandard(t, iso, frameDurationNs, focus, onFrame)`, `stopStandard()`, `submitE(t, iso, focus, maxInFlight = 4, onFrame)`; a test hook records every key set on every request. `AstroCaptureController` owns the co-adder, the writer thread, the thermometer, the heat controller and the log; it is pure Kotlin over a `FrameFeed` interface so that its logic has JVM tests with a fake feed.

### 5.4 Jobs, processing, app

- `JobRecord` gains `astroPlan: JsonElement? = null`, `astroInput: JsonElement? = null` (`{"folder", "mosaic": {id, panel, panels} | null, "panelDir": path | null}`), `heat: JsonElement? = null` (`pausedMs`, `throttledMs`, `maxStatus`, `maxBatteryC`, `maxRho`, `stoppedEarly`), `dependsOn: List<String> = emptyList()`; `mode` is `"astro"` or `"astro-mosaic"` (schema stays 1).
- `JobQueue` gains `holdReason: () -> String?` (a job does not start while it returns non-null) and runs a job with `dependsOn` only when all of them are `done` (any `failed`: section 13).
- `AstroJobRunner` (processing): prepare folder or mosaic, run with progress polling, encode and save through M3's `UltraHdrWriter`, `ExifSplicer`, `MediaSaver` unchanged; `ProcessingHub` sends `astro` and `astro-mosaic` jobs to it and every other mode to `HdrJobRunner`.
- Bridge (M3): `prepareAstroFolder(folder)`, `prepareMosaic(panelDirsJson)`, `progressJson(job)` (thread-safe: `{"stage", "done", "total"}`), `writeAstroPanel(job, dir)`; `run` dispatches on the prepared kind. `NativePipeline` gains the four externals; `PipelineJobs.prepareAstroFolder`, `prepareMosaic`.
- `CameraUiLogic` gains `ASTRO` in `CaptureMode` and the events `AstroFramingChanged(plan, canShoot, blockedReason)`, `AstroProgress(done, planned, elapsedNs, heat, batteryC, rho)`, `MosaicNext(panel, panels, targetYawDeg)`, `YawChanged(deg)`.

## 6. Algorithms

### 6.1 Astro plan (`AstroPlanner.plan`)

Inputs: `k100` (sky rate, DN/s at ISO 100), the shot duration `D`, the route choice, free bytes. `range = white - black`; `g(i) = i / 100`.

1. Trail limit: `T = round(1e9 x trailBudgetPx / (focalPx x siderealRadPerS x (1 + (halfDiagonalPx / focalPx)^2)))` ns.
2. Standard candidate exposure `t_s = min(exposureMaxNs, T)`; period `p_s = cadence.standardPeriodNs ?: max(t_s, rawMinFrameDurationNs)`; co-add `k = clamp(floor(T / p_s), 1, maxCoadd)`. ISOs: `noise.isos` within `[isoMin, isoMax]`.
3. E candidate (only when `cadence.e` and `cadence.eMaxExposureNs` are present): `t_e = min(eMaxExposureNs, T)`, `p_e = cadence.e.periodNs(t_e)`, `k = 1`; ISOs `noise.eIsos(t_e)` within the advertised range.
4. Per candidate: `sky = g k100 t` (DN per frame), `var = a sky + b + darkVariance(iso, t)`, `merit = g t / sqrt(p var)` (seconds in `t` and `p`); `allowed = sky <= skyMaxFraction x range`; a candidate not allowed has the reason "sky above 15% of range".
5. Choice `AUTO`: the best allowed standard candidate `S` and the best allowed E candidate `E` (highest merit; ties to the lower ISO); standard is chosen when there is no `E` or `merit(S) >= standardPreference x merit(E)`, else E. `STANDARD` or `E` forces that route's best candidate (`forced = true`); forcing E when no E candidate exists falls back to standard with the warning "long exposure route unavailable: <reason>". No allowed candidate at all: the candidate with the smallest `sky` is used with the warning "sky too bright for long frames".
6. Sub-frames: `subFramePeriod = k x p` (standard) or `p` (E); `n = min(floor(D / subFramePeriod), maxSubFrames, floor(freeBytes / (storageMargin x width x height x 2)))`; `n < minSubFrames` is refused by the camera with "not enough storage for an astro shot" or "shot too short" (the plan carries `subFrames = n` and a warning).
7. `trailPxPerSubFrame = subFrameSpan x focalPx x siderealRadPerS x (1 + (halfDiagonalPx / focalPx)^2)`, `subFrameSpan = (k - 1) p + t` (standard) or `t` (E), in seconds.
8. `bytesNeeded = n x width x height x 2`.
9. `costVsLongFrame = merit / merit_16`, `merit_16 = g t16 / sqrt(t16 (a g k100 t16 + b + darkVariance(iso, t16)))` with `t16 = referenceLongFrameNs` at the chosen ISO (dark variance clamped to the calibrated span: an underestimate of the long frame's noise, so the cost shown is never too small).
10. No calibration (`noise == null`): standard route only, ISO = `isoMax`, merit 0, warning "uncalibrated: route not optimised".

Worked examples. Fixture: limits exposure 18,500 ns to 250,000,000 ns, ISO 100 to 25,600, raw minimum frame duration 33,333,333 ns; RAW 4096x3072, white 1023, black 64 (`range` 959); `focalPx` 2780, `halfDiagonalPx` 2560; noise (all four positions equal) ISO 100 (0.016, 0.52), 400 (0.066, 0.79), 1600 (0.262, 0.80), 6400 (1.056, 4.05), 25600 (4.31, 41.1); dark current at ISO 1600, 6400 and 25600, exposures 10,000,000 and 2,000,000,000 ns, variances (0.80, 0.94), (4.05, 5.25), (41.1, 53.1); cadence standard 250,000,000 ns, E `alpha` 2.0003948780247165, `beta` 46,176,145 ns, `eMaxExposureNs` 1,999,888,448; `D` 240 s, ample storage.

| Case | `k100` | Plan |
|---|---|---|
| Very dark site | 0.05 | `T` 2,669,329,613 ns. E ISO 25,600 merit 19.908 against standard ISO 25,600 merit 17.053: E, `t` 1,999,888,448 ns, period 4,046,742,753 ns, 59 sub-frames, trail 0.749 px, 1,484,783,616 bytes |
| Dark rural | 0.5 | Standard ISO 25,600 merit 9.528 (E best: ISO 6400, 7.456; ISO 25,600 not allowed, sky 256.0 DN): standard, `t` 250,000,000 ns, `k` 10, sub-frame period 2.5 s, 96 sub-frames, trail 0.937 px, 2,415,919,104 bytes |
| Suburban | 5 | Standard ISO 6400 merit 3.398 (ISO 25,600 not allowed, sky 320 DN) |
| City | 50 | Standard ISO 400 merit 0.989 (ISO 1600 not allowed, sky 200 DN) |
| No E in the profile | 0.05 | Standard ISO 25,600, merit 17.053 |

`AstroCadences.fromProfile`: the `astroCadence` test (section 6.13) when its verdict is `works`: `standardPeriodNs` its `standard.periodNs`, `e` its fitted `alpha`, `betaNs`; else the `longExposure` evidence of configuration E: `fit` over its `steps` with verdict `works` (`requestedNs`, `frameGapNs`) (one step: `alpha = gap / t`, `beta = 0`); `eMaxExposureNs` = `longExposure.evidence.maxWorkingExposureNs` when `bestConfiguration == "E"` and the verdict is `works` and that value exceeds the standard maximum; `standardPeriodNs` null without the cadence test. On M0's steps the fit gives `alpha` 2.00039 and `beta` 46,176,145 ns.

`SkyMeter.rateDnPerS100`: the median of the M4 thumbnail (4x4 means minus black) divided by `exposureNs / 1e9 x iso / 100`, clamped at 0. Metering runs on every viewfinder frame at the standard maximum exposure and the highest ISO whose median stays below 25% of range (lower ISO steps of the calibrated list otherwise).

### 6.2 Capture (`ZslAstroCamera`, `AstroCaptureController`)

**Framing.** M4's `ZslSession` with the viewfinder at the standard maximum exposure, frame duration equal to it, AF off at the focus of D22, AWB auto, ring of one frame; every ring frame: thumbnail, `SkyMeter`, gyro speed (M4 `GyroMotion`), `MotionEstimator` (gyro only; flow is not run), the plan recomputed every 2 s. `canShoot` iff `still` has held for 2 s, calibration state known, and the plan has at least `minSubFrames`. Blocked reasons: "Needs a tripod", "Not enough storage", "Phone is hot" (thermal status >= SEVERE).

**Press.**

1. `shutterNs`; the plan recomputed with the newest sky rate and `freeBytes`; AWB locked on the newest ring frame's result (`neutralPoint` and `colorTransform` kept for the DNGs); `ZslSession` closed; `AstroSession` opened on the same camera (RAW only). The screen dims (D11).
2. Standard route: one repeating request (`CONTROL_MODE_OFF` or AE off, exposure `t`, ISO, frame duration `t`, AF off at the focus distance, noise reduction, edge enhancement, hot pixel correction and lens shading map off, no OIS key, no vendor key). Each image: its result paired by timestamp (M3 `FramePairing`), samples added to the `CoAdder` with the frame's dynamic black; after `k` frames the sum is handed to the writer thread (two accumulators alternate).
3. E route: `CaptureSettings`-equivalent requests built by M1's long exposure helper for configuration E at `t` and ISO (vendor tags as the profile's `tagsAccepted`), AF off at the focus distance, at most 4 in flight; each image is a sub-frame of `k = 1`.
4. Writer thread: `SumDngWriter` to `astro-inputs/<folder>/sub_NNN.dng` with `DngColorInfo` from `DngColorReader` (M3), `neutral` and exposure, ISO, f-number; `DarkThermometer.rho` on the sum; the `SubFrameLog` (with `moved` when the gyro speed over the sub-frame's span exceeded 3 x `stillSpeedPxPerS`); the `FrameEntry` (first frame's metadata, `coaddCount = k`, `dynamicBlackLevel` = summed black, `whiteLevel` = `k x white`, `file`).
5. After every sub-frame and at least once a second: `HeatController.update(HeatInput(now, newest thermalStatus, headroom, battery, newest ρ))`. RUN: continue. THROTTLE: after the sub-frame, idle `idleAfterSubFrameNs` (standard: `stopRepeating` during the idle). PAUSE: stop requests until the state leaves PAUSE. STOP: end.
6. End when `n` sub-frames are written, on `stop()`, on STOP, or on a camera error (frames kept; the error in the log). `burst.json` (`requested.extraTags`: `mode` "astro", `route`, `coadd`) and `astro.json` (`AstroLog`) are written atomically. The `AstroSession` closes; framing resumes on a new `ZslSession`.
7. `AstroCapture` goes to the view model, which writes the `JobRecord` (`mode "astro"`, `paramsJson` from `AstroParams`, `astroPlan`, `astroInput`, `heat`) and submits it with `ProcessingHub.submitFolder`.

Progress: `Capturing(subFramesDone, planned, elapsed, heat, battery, ρ, preview)`; the preview is the newest sum downsampled by 8 (quad means), stretched to its 1st and 99.5th percentiles.

### 6.3 Heat control (`HeatController`)

Per `update(input)`, with missing inputs ignored:

1. `hot(level)`: any of status >= the level's status, headroom >= its headroom, battery >= its battery, ρ >= its ρ (throttle or pause thresholds). `stop`: status >= `stopStatus`, or `pausedNs(now) > maxPausedNs`.
2. From any state: `stop` gives STOP (terminal). `hot(pause)` gives PAUSE.
3. RUN: `hot(throttle)` gives THROTTLE.
4. PAUSE to THROTTLE when `now - pauseStart >= minPause x 2^r` (`r` = the number of directly preceding pauses caused by ρ when this pause is also caused by ρ, else 0; reset when RUN is reached) and status <= `calmStatus`, headroom <= `resumeHeadroom`, battery <= `resumeBatteryC` (each when known).
5. THROTTLE to RUN when for `calmForRunNs` continuously status <= `calmStatus`, headroom <= `runHeadroom`, battery <= `runBatteryC`, ρ <= `runRho`.
6. Each change records `HeatEvent(now, from, to, reason)`; the reason names the first trigger, e.g. "battery 42.1 °C >= 42.0", "headroom 0.96 >= 0.95", "ρ 4.3 >= 4.0", "status 3 >= 3", "paused 301 s > 300 s", "calm".

The temperature timeline of the shot is `ThermalMonitor.samples(shutterNs, endNs)` written into `burst.json` `temperatures` (M0 field).

### 6.4 Dark thermometer (`DarkThermometer`, `darkScale` in C++)

`select`: records sorted by `rateDnPerS100` descending, then `y`, `x` ascending; the first `maxRecords`. Per selected record more than 2 px from the border: `pRate = k g rate100 t_s`, `pOff = k g offset100`; used if `pRate >= minPredictedDn`; `m` = median of the four same-colour neighbours at `(x +/- 2, y)`, `(x, y +/- 2)` (mean of the middle two); ratio `(v - black_p - m' - pOff) / pRate` where `m' = m - black_p` (both in DN above black). ρ = median of ratios (mean of the middle two for an even count) if at least `minRecords` are used, else null. Kotlin and C++ implement the same definition and are pinned to the same fixture values (Task 2, Task 4).

### 6.5 Frame calibration (`calibrateRows`)

For sub-frame `n` with `k` frames, ISO `i`, exposure `t`, ρ (from `darkScale`; 1 when null, with a warning once per shot):

1. `v = raw - black_p` (black from the frame entry, already summed).
2. Map pixels (M1 records): `E = k g (offset100 + ρ rate100 t)`; `sigma_d = sqrt(k (b_p + ρ dark_p(i, t)))`; `E > hotSigma sigma_d`: replaced by the mean of the middle two of its four same-colour neighbours at distance 2 (M2 6.2); `warmSigma sigma_d < E <= hotSigma sigma_d`: `v -= E`.
3. Session hot pixels (D15): replaced as in step 2.
4. Plane dark offset: `v -= k ρ darkMeanOffset_p(i, t)`.
5. Flat field (D14): `v *= G_p(u, v)` (M1 bilinear gain), recorded so that the clipping noise uses `G^2`.

Rows are calibrated as they are read; the replacement reads neighbours from the same row band (bands carry 2 extra rows above and below).

### 6.6 Star detection (`detectStars`, `hl_star_filter`)

On the grey image `g` (M2: mean of each quad, `W/2 x H/2`) of the calibrated sub-frame:

1. Background mesh of `meshGreyPx` (64) cells: per cell, values clipped iteratively at 3 sigma about the median (at most 5 iterations); background = `2.5 median - 1.5 mean` if `|mean - median| / sigma < 0.3`, else the median (Bertin and Arnouts 1996); a 3x3 median filter over the mesh; bicubic interpolation between cell centres. Noise per grey pixel from the calibrated model at the background level (`sigma_g^2 = sum_p sigma_p^2 / 16` with `G^2`).
2. Matched filter: Gaussian of FWHM `filterFwhmGreyPx` (1.5), radius `ceil(3 sigma)`, normalised to sum 1; significance `S = (g - B) * K / (sigma_g sqrt(sum K^2))`.
3. Peaks: `S >= detectSigma` (5) and strictly greater than its 8 neighbours (ties: the first in raster order wins), at least 4 grey px from the border.
4. Windowed centroid (SExtractor `XWIN`): Gaussian weight of sigma `max(0.5, fwhm / 2.3548)` with `fwhm` from the second moments in a 7x7 window, iterated to a shift below 1e-4 px or 16 iterations; centroid in grey coordinates converted to raw `x = 2u + 0.5`.
5. Flux = sum of `g - B` in a radius-3 aperture; `snr = flux / (sigma_g sqrt(29))`; `saturated` when any quad in the aperture has a raw value above 0.95 of white.
6. Keep the `maxStars` (400) highest-flux unsaturated stars with `snr >= 10` for registration; all detections are reported in counts.

### 6.7 Registration (`registerFrames`)

1. Rays: `unproject(m, x, y)`: normalised `xd = ((x - cx) / (s fx), (y - cy) / (s fy))`; undistort by solving `xu (1 + k1 |xu|^2) = xd` with 5 Newton steps; ray = `normalise(xu, 1)`. `project` is the inverse.
2. Order: reference first, then outward alternately (`ref + 1, ref - 1, ref + 2, ...`). Prediction for frame `n`: the rotation of its registered neighbour towards the reference, times the step rotation `R_nb R_nb2^T` when the next neighbour is registered too (constant angular velocity), else the neighbour's rotation.
3. Matching: reference stars projected through the prediction into frame `n`; mutual nearest neighbours within `matchRadiusPx` (12 raw px).
4. RANSAC: 2-match samples (pairs whose rays are at least 2° apart), rotation by `kabsch` (Horn 1987 via SVD with the determinant sign fixed), `ransacIterations` (256) samples from a generator seeded by the frame index (deterministic); inliers have reprojection error <= `inlierPx` (1.5); best by inlier count then by summed error; refit on inliers.
5. Accepted if inliers >= `minMatches` (12) and inliers / matches >= `minInlierFraction` (0.3). Otherwise `triangleMatch` between the reference's and the frame's `triangleStars` (40) brightest stars (Valdes et al. 1995: triangles of three stars described by side ratios `(b/a, c/a)` sorted; matched within 0.005; votes per star pair; pairs with at least 3 votes), then RANSAC as step 4; still failing: the frame is excluded ("no star match").
6. Global refinement (D17) when at least 3 frames are registered and the largest inlier displacement from the reference exceeds `minDisplacementForRefinePx`: Levenberg-Marquardt over every non-reference rotation (axis-angle increments), `s` (log) and `k1`, minimising the Huber (`huberPx`) sum of reprojection errors of all inlier matches; 30 iterations at most, stop when the relative cost decrease is below 1e-9.
7. Fallback (D17) per frame: median residual above `homographyFallbackPx` (0.5): normalised DLT homography in RANSAC (4-match samples, same seed rule) on the frame's matches; used if its median residual is at most `(1 - homographyImprovement)` of the rotation's.
8. Pole and rate: from the rotation-model frames, `w_n = log(R_n)` (axis-angle vectors); the axis is the unit principal direction of `{w_n}` (sign towards the positive `w` of the latest frame), the rate the least-squares slope of `|w_n|` signed by the axis against the frame mid time; `rateRatio = rate / siderealRadPerS`; `reliable` iff the total rotation is at least 0.2° and `|rateRatio - 1| <= 0.05`.

### 6.8 Warping and stacking (`hl_astro_warp`, `clipPixel`, strip driver)

1. Meshes: one per frame `n`, nodes at raw points `(32 j, 32 i)` (`meshStepRawPx`; plus a last row and column at `W - 1`, `H - 1`): the ray of the output point through the reference model, rotated by `R_n^T` (from the reference to frame `n`) or mapped by `H_n^-1`, projected into frame `n`; node value = the source raw point. For CFA position `p` with raw offset `(ox, oy)`, output plane pixel `(u, v)` reads the mesh bilinearly at `(2u + ox, 2v + oy)` and samples source plane coordinates `((X - ox) / 2, (Y - oy) / 2)`. Identity hypothesis: no mesh, samples read directly.
2. Bicubic (Keys 1981, `a = -0.5`) per plane; any tap outside the plane gives NaN (no sample).
3. Strip: output rows `[y0, y0 + rows)`; per frame the source band covering the strip's mesh nodes plus 3 rows, read through the frame source, calibrated (6.5), warped into the strip's sample buffer; both hypotheses' samples (`N` x `rows` x `W` floats each) must fit `stripBudgetBytes`, which sets `rows` (even, at least 2, at most 256).
4. `clipPixel` per pixel and hypothesis over the non-NaN samples: `n < minFramesForClip`: mean, `q` = 0.6745 (consistent by definition). Else: `c` = median; for `clipIterations` (2) passes: `sigma^2 = n2 (a_p max(c, 0) + k b_p + k ρ_mean dark_p) G^2`, keep `|x - c| <= kappa sigma`, `c` = mean of kept (when none kept, `c` = median and the loop ends); `q` = median of `|x - median| / sigma` over all samples. Output mean `c`, `kept`.
5. Layer evidence per quad: `e = mean over its four pixels of ln((q_fg + eps) / (q_sky + eps))`; sky coverage per quad = minimum over its pixels of non-NaN sky samples / `N`.

Rows of the two stacks, the sky coverage and `e` are kept (section 6.12); sample buffers are reused strip to strip.

### 6.9 Composite

1. `e` smoothed by a separable Gaussian of sigma `layerSigmaGreyPx` (8), edges clamped.
2. `w = 1 / (1 + exp(-e_s / layerTemperature))`; `w = 0` where sky coverage < `minSkyCoverage`.
3. Composite raw value = `w m_sky + (1 - w) m_fg` with `w` of the pixel's quad; where the sky stack has no samples, `m_fg`.
4. Report: `skyFraction` (quads with `w > 0.5`), `meanSkyWeight`, `uncoveredFraction`.

### 6.10 Astro finish

The composite (DN above black, flat-fielded) enters M2's finish as the merged Bayer with `shadingPreApplied = true` (shading step skipped, reported "applied per frame"), then the night white balance (M4 6.6), demosaic and colour (M2), M4's night tone with the preset's fixed key, M2's tone steps 7 to 10, M3's gain map. Normalisation uses `white - black` of a single frame times `k` (the composite is in sub-frame units). `pipeline/params/astro.json` is exactly:

```json
{"astro": {"enabled": true},
 "bracket": {"enabled": false},
 "gainMap": {"enabled": true, "maxBoost": 4.0},
 "finish": {"brightnessRule": "logAverage", "maxAutoGain": 64, "compression": 4, "contrast": 0.2, "sharpenAmount": 0.0,
            "whiteBalance": {"mode": "night"}, "night": {"enabled": true, "key": 0.05, "chromaSigma": 1.0}}}
```

### 6.11 Mosaic

**Panel package** (`writePanelPackage`, after a panel's `runAstro`): `merged.dng` (M2 linear output of the composite), `panel.json` (`referenceTimestampNs`, the refined `CameraModel`, `pole`, `whiteBalanceGains`, `colourMatrix`, `brightnessGain`, `width`, `height`, `cfa`), `sky_weight.bin` (`ECSW`, version 1, grey width and height, `uint8` `round(255 w)`).

**`runMosaic`:**

1. Panels sorted by panel index; the centre panel `c = floor(P / 2)` is the reference. Each panel: quad-binned linear RGB at grey resolution (`R`, `(G1 + G2) / 2`, `B` by CFA), white balance and colour matrix of the centre panel; its sky weight.
2. Stars on each panel's luminance `Y` (6.6 with the noise from the panel's own sky: MAD of `Y - B`); intrinsics halved (`fx / 2`, `(cx - 0.5) / 2`).
3. Neighbour pairs `(i, i + 1)`: `triangleMatch` on the `matchStars` (60) brightest, RANSAC rotation (6.7 step 4); fewer than `minPairInliers` (15) inliers: the panel chain breaks there (section 13).
4. Sky rotations `S_i` relative to the centre by chaining, refined jointly over all pair inliers (6.7 step 6, `s` and `k1` fixed to the panels' own).
5. Foreground rotations: the centre panel's pole when `reliable`, else the first reliable panel's; then `F_i = S_i Rot(axis, -rate (t_i - t_c))` (`Rot` about the pole axis in the centre panel's frame). No reliable pole: `F_i = S_i` and the warning "foreground may not line up between panels: sky rotation axis not measured".
6. Canvas: cylinder about the centre panel's camera `y` axis; azimuth `θ` and height `h = y / sqrt(x^2 + z^2)` of each ray; scale `fx / 2` px per radian and per unit height; bounds from every panel's border rays; scale reduced until the canvas has at most `maxCanvasPixels`.
7. Per canvas pixel and panel: `a` = panel pixel of `S_i^T` ray, `b` = of `F_i^T` ray (bilinear); `w_s = sky_weight(a)`, `w_f = 1 - sky_weight(b)`; panel value `(w_s RGB(a) + w_f RGB(b)) / (w_s + w_f)` (either point outside the panel drops its term; both outside: no contribution). Feather weight: `min(distance to the panel's nearest edge in panel pixels, 64) / 64` at `a`.
8. Gains (Brown and Lowe 2007 section 5): per panel `g_i` minimising `sum over overlapping pairs of N_ij ((g_i I_ij - g_j I_ji)^2 / sigmaN^2 + (1 - g_i)^2 / sigmaG^2)`, `I_ij` the mean luminance of panel `i` over its overlap with `j`; solved as a `P x P` linear system.
9. Blend: `sum_i f_i g_i v_i / sum_i f_i`; pixels with no panel are black and marked; the output is cropped to the largest axis-aligned rectangle whose rows are each at least 98% covered.
10. `toneAndOutput` (M2 steps 6 to 10 with M4's night adjustment and M3's gain map) with the Astro preset; rotation from the centre panel's job.

Report: `mosaic` (`panels`, `pairs`: `{i, j, matches, inliers, medianResidualPx}`, `rotationsDeg` (yaw, pitch, roll per panel), `gains`, `poleSource`, `canvas`: width, height, scale, crop, `seamResidualPx`: the median distance between a star's positions from the two panels of each overlap after stitching).

### 6.12 Memory (stages)

`P = W H` raw pixels, `N` sub-frames, main camera:

| Stage | Live tracked buffers | Main camera, N = 96 |
|---|---|---|
| D: calibrate and detect (per frame, frames streamed) | one frame `uint16` `2P`; calibrated grey (float, `P / 4` pixels) `P`; interpolated background `P`; noise `P`; filtered `P` (star lists and the 64-px meshes are untracked) | 75,497,472 |
| S: stack | two stacks `8P`; quad evidence `P`; quad sky coverage `P / 2`; strip samples at most `stripBudgetBytes`; meshes `N x (W/32 + 1) x (H/32 + 1) x 8` | 119,537,664 + 268,435,456 + 9,609,984 = 397,583,104 |
| F: finish | M2 stage B (merged `4P`, ..., linear output) plus the gain map: 583,444,240 | 583,444,240 |

`estimateAstroPeakBytes` returns the maximum (583,444,240 at N = 96; the mesh term grows with N: at 256 it is 25,626,624 and stage S, 413,599,744, stays below stage F). The fg stack is released before the composite is formed into the sky stack's buffer. Mosaic: stage M (panels `3 x 4 x P / 4` each plus sky weights `P / 4` each, the canvas `12 C` plus weights `4 C`) and stage T (`toneAndOutput` on `C` canvas pixels: about `40.4 C`); at `C` = 16,000,000 stage T is about 646 MB. Both stay under 805,306,368 bytes; a refusal names both numbers (`kBudgetExceeded`).

### 6.13 Pre-check probe tests (`AstroCadenceTest`, `AstroHeatRampTest`)

Setup prompt for both: "Cover the rear cameras completely, in a dark room, as for the dark calibration. Lay the phone flat and keep it covered until asked." Check: M1's dark check (centre patch below 19 DN at the highest ISO, 10 ms).

**`astroCadence`** (about 4 minutes): (a) standard route at the standard maximum exposure and the highest calibrated ISO, repeating, 24 frames: period = median timestamp difference; (b) E at 0.5 s, 1 s and the profile's longest working E exposure, ISO 1600, 6 frames each, at most 4 in flight: period per exposure, least-squares `alpha`, `beta`; (c) E at the longest exposure, ISOs 1600 and the highest calibrated, 4 frames each: reported ISO and dark variance; `isoHonoured` iff the variance ratio is within 30% of the calibration's `b` ratio (`b` plus dark variance at that exposure); (d) dark variance of E at 0.5 s against the standard route at 0.25 s, ISO 1600: `eDarkVarianceRatio`; at 1.6 or more the evidence says "E frames may be dark-subtracted by the HAL" (informational; the planner uses measured variances either way). Verdict `works` if (a) and (b) produced periods; evidence: `standard: {exposureNs, periodNs}`, `E: {points: [{exposureNs, periodNs}], alpha, betaNs, isoHonoured, eDarkVarianceRatio}`, `maxInFlightObserved`.

**`astroHeatRamp`** (30 minutes): the real `AstroCaptureController` on the standard route at the highest calibrated ISO, `k` from the trail limit, heat control on, every sub-frame written and deleted after ρ is computed except every 10th (kept for the PC); logs the heat timeline. Verdict `works` if 30 minutes elapse with status never >= CRITICAL and no camera error; `does_not_work` otherwise with the time and cause; evidence: per minute the maximum status and headroom, battery and sysfs temperature, ρ median, state; heat events; `pauseFraction`, `throttleFraction`; the kept sub-frames' folder.

## 7. Capture and processing flow

```
framing (ZslSession, 0.25 s viewfinder)    sky meter, tripod gate, plan every 2 s
press                                       plan at the press; ZslSession closed; AstroSession opened
  AstroCaptureController                    sub-frames (co-added or E) -> SumDngWriter -> astro-inputs/<folder>/
                                            rho per sub-frame; HeatController every sub-frame and every second
end (planned, Stop, or STOP)               burst.json + astro.json; framing resumes
  CameraViewModel                           JobRecord(mode "astro", astroPlan, astroInput, heat) -> ProcessingHub.submitFolder
  mosaic: after the last panel              JobRecord(mode "astro-mosaic", dependsOn = the panel jobs)
JobQueue (held while capturing or SEVERE)   AstroJobRunner: prepareAstroFolder -> runAstro (progress) -> panel package (mosaic)
                                            -> RGBA + gain map -> Ultra HDR -> EXIF -> MediaStore
```

Timings (`JobTimings`, M3): `shutterNs` (press), `framesReadyNs` (capture end), `queuedNs`, `startedNs`, `preparedNs`, `pipelineDoneNs`, `encodedNs`, `savedNs`. Derived: capture duration, hold time, processing (`savedNs - startedNs`).

## 8. Camera UI additions

The M3 visual design and the M4 additions hold.

| Element | Look and behaviour |
|---|---|
| Mode dial | Three entries "ASTRO", "NIGHT", "HDR", 24 dp apart, as M4 |
| Plan label | "ASTRO 4 min · 96 × 2.5 s" (standard: sub-frame period with one decimal) or "ASTRO 4 min · 59 × 2.0 s long" (E: frame exposure); " · panel 2/3" in a mosaic |
| Chips (Astro, in order) | "Uncalibrated", "Needs a tripod", "Long frames unavailable" (E excluded and not forced), "Sky too bright for long frames", "Phone is hot", "Not enough storage", "Last photo failed"; at most two, then "+n" |
| Capture overlay | Screen brightness 0.05; the viewfinder replaced by the newest sub-frame preview; a progress ring (amber) with "1:24 / 4:00" (tabular) and "38 of 96"; the heat line "Cooling: paused 0:30", "Cooling: slower frames" or nothing in RUN; "Battery 37.2 °C" and "Sensor ×1.3" (ρ, one decimal) in secondary text; a "Stop" text button (48 dp) |
| Mosaic guide | After a panel: "Panel 2 of 3: turn right about 47°", the live yaw from `YawTracker` ("turned 31°"), a horizontal bar filling towards the target; the shutter enables only when still (D21) |
| Processing note | While astro jobs are held: thumbnail badge plus the toast "Processing waits until capture ends" |
| Content descriptions | "Take Astro photo, about 4 minutes", "Stop Astro capture", "Turn right about 47 degrees" |

`YawTracker`: bias = mean gyro of the 2 s still window before the panel's capture ends; yaw integrates `(z - bias_z)` for portrait or `(y - bias_y)` for landscape (by the device orientation) from the end of a panel. Target yaw `= (1 - 0.35) x HFOV`, `HFOV = 2 atan(W / (2 fx))` along the panel's horizontal axis (72.8° for 4096 px at 2780 px in landscape, 57.8° for 3072 px in portrait).

## 9. Metrics (`tools/edgecam_tools/astro_metrics.py`)

The M7 metrics, implemented from their published definitions and NumPy only (D26). Input: a linear single-channel image (a Bayer frame becomes its grey quad-mean image; a finished JPEG or PNG becomes its luminance after the inverse sRGB curve), optional saturation level, optional foreground mask, optional plate scale.

1. **Background** (Bertin and Arnouts 1996): mesh of 32x32 px cells; per cell 3-sigma iterative clipping about the median (at most 5 passes); mode `2.5 median - 1.5 mean` if `|mean - median| / std < 0.3`, else the median; 3x3 median filter; bilinear between cell centres. Noise map likewise from the clipped standard deviations.
2. **Detection**: matched filter Gaussian (FWHM 2.0 px, radius `ceil(3 sigma)`), significance as 6.6 step 2 with the noise map; peaks `>= 5`, strict 8-neighbour maxima, at least 8 px from the border.
3. **Fit**: per peak, a circular Gaussian plus constant, `(A, x0, y0, sigma, C)`, by Levenberg-Marquardt on the 11x11 window (30 iterations); FWHM = 2.3548 sigma; failures (no convergence, `sigma <= 0`, centre moved more than 2 px) are dropped.
4. **Star**: fit FWHM in `[1.0, 12.0]` px, peak below 0.95 x saturation (when given), outside the foreground mask (when given). **Star count** = the number of stars.
5. **Median FWHM** over stars with fitted `A / noise >= 20`; reported in image pixels and, with a plate scale, in arcseconds.
6. **Sky noise**: 1.4826 x MAD of `image - background` over pixels farther than 3 x FWHM from every peak and outside the foreground mask; also relative to the background level.
7. **Hot pixels**: on a Bayer frame (mode `raw`), per CFA plane: pixel minus the median of its 8 same-colour neighbours above 8 x the plane noise, and every same-colour neighbour below 25% of that excess. On a finished image (mode `finished`): a significance peak `>= 8` whose fit FWHM is at most 2.0 px and whose linear `max(R, G, B) / min(R, G, B)` above background at the peak is at least 2.5. **Before** = mode `raw` on one input sub-frame; **after** = mode `raw` on the composite DNG and mode `finished` on the JPEG.
8. **Temperature over time**: from `astro.json` and `burst.json`: per source a series in seconds since the press, the heat state timeline, ρ per sub-frame; summary: maximum per source, slope over the first 10 minutes (°C per minute, least squares), seconds per heat state; a Matplotlib plot.

`tools/astro_metrics.py <dng|jpg|png> [--mode raw|finished] [--mask FILE] [--plate-scale ARCSEC] --out JSON`.

## 10. Synthetic acceptance (pre-registered)

**Star fields** (`tools/edgecam_tools/synth_sky.py`, and the C++ `tests/synthetic_sky` for unit tests): stars as unit vectors in the reference camera frame (uniform over the field, at least 12 px apart), fluxes log-uniform between given limits; frame `n` rotated about a given pole axis by `rate x (t_n - t_ref)`; projection with `fx = fy`, centre, optional `k1`; circular Gaussian PSF of given FWHM integrated over each raw pixel by 5x5 supersampling; sky level; optional foreground below a horizon `y > h0 + A sin(2 pi x / L)` that does not rotate (texture: smoothed noise plus point lights); hot pixels with known `(x, y, excess)`; one optional satellite trail (a line of given brightness in one frame); Bayer GBRG, black 64, white 1023, Gaussian noise with variance `a s + b`; written as a burst folder of sum DNGs (`coaddCount` 1) with `burst.json` and `astro.json` (intrinsics). Truth: per-frame star positions, rotations, the foreground mask, hot pixels.

**End-to-end scene** (`evaluate_astro.py --synthetic`): 1024x768 raw, `fx` 700, 24 sub-frames 4 s apart, pole axis `normalise(0, -0.6, 0.8)`, rate 0.25° per sub-frame (an exaggerated sky for test speed), 400 stars with single-frame peak SNR log-uniform 2 to 200, FWHM 3.0 raw px, sky 40 DN, noise `a` 1.056 and `b` 4.05 (ISO 6400 fixture), 30 hot pixels in a synthetic M1 map plus 10 not in it, foreground below `h0` = 560 with 3 lights, one satellite trail in sub-frame 7. A matching synthetic calibration store (M1 fixture writer) with the 30 map pixels.

| # | Threshold | Measured by |
|---|---|---|
| E1 | All 24 sub-frames registered; median residual <= 0.25 raw px; recovered rotation angles within 2e-4 rad of truth | report `astro.registration` against truth |
| E2 | Star count (Python, grey of `merged.dng`) at least 1.8 x the count on the reference sub-frame | `astro_metrics` |
| E3 | Median FWHM of the stack at most 1.12 x that of the reference sub-frame (stars with fit `A / noise >= 20` in both) | `astro_metrics` |
| E4 | Sky noise of the stack (sky region of the truth mask) at most 1.15 x `sigma_1 / sqrt(N_used)`, `sigma_1` the reference sub-frame's | `astro_metrics` |
| E5 | Hot pixels before (reference sub-frame, mode `raw`) at least 35; after (`merged.dng`, mode `raw`) 0 | `astro_metrics` |
| E6 | Of textured foreground quads (truth gradient above 5 sigma) at least 95% have `w < 0.5`; of sky quads at the stars' reference positions at least 95% have `w > 0.5` | the sky weight from the panel package against truth |
| E7 | Foreground RMS error against the noise-free truth at most 1.2 x `sigma_1 / sqrt(N_used)` | composite against truth |
| E8 | Along the satellite trail in the stack, the maximum deviation from the noise-free truth at most 3 x `sigma_1 / sqrt(N_used)` | composite against truth |
| E9 | Mosaic of 3 panels (yaw 0°, 35°, 70°; 0.5° of sky rotation between panels): relative yaw within 0.02°; seam residual median <= 0.5 canvas px; foreground horizon continuous within 1 canvas px across seams | `mosaic` report against truth |

The sweep of D28 is the only tuning allowed. Results go to `docs/reports/m6/synthetic-evaluation.md` with one verdict per row.

## 11. Report additions (`report.json` `astro`)

`route`, `coadd`, `subFrames` (`available`, `used`, `excluded`: `{index, reason}` for `moved`, `no star match`, `beyond maxSubFrames`), `referenceIndex`, `camera` (`fx`, `fy`, `cx`, `cy`, `source`, `scale`, `k1`, `refined`), `registration` (per frame `{index, model, matches, inliers, medianResidualPx, p90ResidualPx}`, `medianResidualPx`, `totalRotationDeg`, `pole` `{axis, rateRadPerS, rateRatio, reliable}`), `darkScale` (`rho` per frame, `median`, `nullCount`), `hotPixels` (`mapReplaced`, `warmSubtracted`, `sessionDetected`), `stack` (`kappa`, `meanKeptFraction`, `stripRows`, `n2`), `layers` (`skyFraction`, `meanSkyWeight`, `uncoveredFraction`), `timingsMs` (`load`, `calibrateDetect`, `register`, `stack`, `layers`, `finish`), `estimatedPeakBytes`, `trackedPeakBytes`.

## 12. Budgets, measurements and rules

| Item | Measured in | Rule |
|---|---|---|
| No thermal shutdown in a 30 minute Astro session (umbrella) | Task 14 (`astroHeatRamp`, 30 minutes) and Task 15 (at least 30 minutes of capture back to back) | `met` if both end with thermal status never at CRITICAL or above and no crash; else `missed` with the time and cause |
| Peak native memory under 1.5 GB (umbrella) | Task 14 (96 full-size synthetic sub-frames through `runAstro` on the phone) and Task 15 (`peakRssBytes` per job) | `met` if the maximum `VmHWM` is under 1.5e9 bytes |
| Fallback statement (umbrella) | Every job: `astroPlan.costVsLongFrame` | Reported per shot: "predicted SNR at <x>% of a 16 s frame" |
| R1 Route model | Task 15: the same field shot 2 minutes forced standard and 2 minutes forced E | Measured figure per route = `g t k / sigma_stack x sqrt(1 / D)` (sky noise in sub-frame DN, `D` the shot's capture seconds); `holds` if the measured ratio E/standard is within a factor 1.25 of the planner's predicted ratio at the measured sky rate; else `off by <x>`, and the report names the consequence (near the crossover the auto route may pick the worse one). No code change in M6 |
| R2 Focus | Task 15: three 1-minute shots at 0, 0.1 and 0.2 dioptres | The offset with the smallest median FWHM (Python) becomes `AstroSettings.focusDioptres`' default if its FWHM is at least 10% below that at 0; else 0 stays |
| R3 Sky rotation | Every session shot: `pole.rateRatio` | `consistent` if within [0.97, 1.03] for every shot of at least 2 minutes; else listed per shot |
| R4 Thermometer agreement | Task 14: phone ρ against the PC's ρ (the same definition in Python) on the kept dark sub-frames | `agrees` if the median absolute relative difference is at most 10% |
| R5 Mosaic | Task 15: one 3-panel mosaic | `registered` if every pair has at least 15 inliers and the seam residual median is at most 1.0 canvas px |
| R6 Metrics | Task 15: the main 4-minute shot, its reference sub-frame, and the stock camera's photo of the same field | A table of the five M7 metrics; no verdict (M7 compares) |
| Processing time | Every job: `savedNs - startedNs` | Reported against the capture duration; no budget |

## 13. Failure handling

| Failure | Behaviour |
|---|---|
| Not on a tripod | Shutter blocked "Needs a tripod" |
| No calibration | Standard route at the highest ISO, uncalibrated (HAL noise profile, M2 D12), chip; no ρ (heat control on system sources only) |
| E unavailable or no E ISO | Standard route; chip "Long frames unavailable" when it would have won; reason in the plan |
| Sky too bright | Smallest-sky candidate, warning, chip |
| Storage below `minSubFrames` sub-frames | Shutter blocked "Not enough storage" |
| Camera error mid-capture | Capture ends; frames kept; the job runs if at least `minSubFrames` were written, else the folder is deleted and the shot fails |
| STOP (CRITICAL or 300 s paused) | Capture ends; frames kept; warning "stopped: <reason>"; the job runs if at least `minSubFrames` |
| ρ null (too few usable records) | Heat control ignores ρ; calibration uses ρ = 1; warning once |
| Sub-frame `moved` | Excluded by the pipeline; counted |
| A frame does not register | Excluded ("no star match"); fewer than 3 registered frames: the job runs the identity stack only (foreground-style) with the warning "stars could not be registered: no sky alignment" |
| Too few stars in the reference (fewer than `minMatches`) | As the previous row |
| Rotation residual high | Per-frame homography fallback (D17); reported |
| Budget exceeded | `kBudgetExceeded`; one retry with `stripBudgetBytes` halved (stage S) — stage F cannot shrink, so a refusal there fails the job with both numbers |
| Mosaic pair below 15 inliers | The mosaic uses the longest chain of registered neighbours containing the centre if it has at least 2 panels, warning "panel <i> not matched"; else the mosaic job fails and the panels' own photos remain |
| A panel job failed | The mosaic job proceeds as the previous row without it |
| Pole unreliable | Foreground registered by the sky rotation, warning |
| Process death during capture | Sub-frames written so far are kept; at the next start an `astro-inputs` folder with `burst.json` missing is completed from `astro.json` when present (sub-frames listed there), else deleted; a recovered folder is queued as a job with the warning "capture interrupted" |

## 14. Testing

| Level | Covers | Where |
|---|---|---|
| JVM (`core`) | Planner worked examples, trail limit, candidates and reasons, forcing, storage cap, uncalibrated; cadence fit from M0's steps; `CalibratedNoise`; hot pixel records; ρ; heat state machine on every transition; co-adder sums and limits; sum DNG bytes against the shared fixture; settings and params JSON against `pipeline/params/astro.json`; astro log round trip; yaw tracker | Mac |
| Host C++ (`ctest -L unit`) | Row reader on strips and tiles; `coaddCount`; ρ on the shared fixture values; calibration of rows (hot, warm, dark offset, flat, session hot); star detection and centroids; `kabsch`, RANSAC, triangle matching, LM refinement with `k1`, homography fallback, pole and rate; warp exactness on quadratics; mesh error; `clipPixel`; layer evidence; `runAstro` end to end on synthetic fields; mosaic on synthetic panels; estimates and tracked peaks; determinism; M2/M3/M4 outputs unchanged | Mac |
| Host C++ real data (`ctest -L realdata`) | `runAstro` on the M0 2 s ISO 1600 dark burst (`2026-12-11_21-53-50`, 3 frames) with the provisional store: status OK, ρ in [0.8, 1.25], hot pixels after at most 5% of before | Mac |
| Python | Synthetic sky truth; every metric against known values; temperature timeline; evaluation thresholds; M6 report rules on all branches | Mac |
| JVM (`pipeline-jni`, `processing`, `app`) | Host JNI astro prepare and run; `AstroJobRunner` with fakes (hold, dependsOn, retries, panel package, mosaic); `CameraUiLogic` astro states, labels, chips, overlay text; `AstroCaptureController` with a fake feed (co-add, E window, heat actions, stop, moved) | Mac |
| Instrumented | `AstroSession` standard and E on the covered lens; no OIS key; vendor keys only on E; at most 4 in flight; co-added black; heat PAUSE stops requests; 96 full-size synthetic sub-frames through `runAstro` (time, `VmHWM`) | Phone (Task 14) |
| Pre-check | `astroCadence`, `astroHeatRamp` | Phone, lens covered (Task 14) |
| Session | Rules R1 to R6, budgets, mosaic, visual review | Phone, tripod, dark sky (Task 15) |

## 15. What the user does

Only in Tasks 14 and 15.

1. **Task 14, indoors, about 45 minutes, mostly unattended**: push the calibration; in a dark room, cover the rear cameras as for the M1 dark session (an opaque folded cloth held by a rubber band), lay the phone flat on a table, connect USB, leave it alone. The agent runs the instrumented tests (about 10 minutes), then `astroCadence` (about 4 minutes), then `astroHeatRamp` (30 minutes).
2. **Task 15, a clear moonless night away from street lights, tripod with phone clamp, about 60 minutes**: mount the phone in landscape aimed at a field with some foreground (trees, a roofline) in the lower third; open ASTRO and wait for the plan; take, back to back and without touching the phone between shots except to change settings: three 1-minute shots at focus 0, 0.1 and 0.2 dioptres (Developer → Processing → Astro), one 2-minute shot with the route forced to standard and one forced to long frames, one 4-minute shot on auto, one 3-panel mosaic with 4-minute panels following the guide, and one more 4-minute shot on auto; then one or two photos of the same field with the stock camera's night or astro mode on the tripod. Then plug in the phone (processing runs) and describe the results in a few sentences against the stock photos: star sharpness, how many stars, noise, foreground, colour, and anything odd at the horizon or the mosaic seams.

## 16. Acceptance

M6 is done when:

1. All host C++ tests (`host` and `host-debug`), all JVM tests (`core`, `pipeline-jni`, `processing`, `camera`, `app`) and the Python tests pass; `./gradlew :app:assembleDebug` builds.
2. `docs/reports/m6/synthetic-evaluation.md` exists with a verdict for E1 to E9 (Task 10).
3. `docs/reports/m6/precheck.md` exists (Task 14): instrumented tests, `astroCadence` (both routes' periods, `isoHonoured`, `eDarkVarianceRatio`), `astroHeatRamp` (verdict, temperature plot, pause and throttle fractions), R4, native timing and `VmHWM`.
4. `docs/reports/M6-report.md` exists, generated by `tools/m6_report.py`: per shot the plan, route, cost against a 16 s frame, sub-frames used, registration residual and R3, heat timeline, processing time, peak memory; the R1, R2, R5 verdicts; the R6 metrics table; the umbrella budget verdicts; the user's notes and result previews.
5. `AstroSettings.focusDioptres`' default equals what R2 decided.

Work then stops for review before M7.

## 17. Interfaces changed by M6

All changes are additive or generalise behaviour without changing it; the M1 to M5 tests must still pass.

| Owner | Interface | Change |
|---|---|---|
| M0/M3 | `FrameEntry` (`core`) | Gains `coaddCount: Int? = null` |
| M1 | Kotlin calibration (`core`) | Gains `HotPixelRecords.read` and `CalibratedNoise` (readers only; the store format is unchanged) |
| M2 | `FrameMetadata` | Gains `coaddCount` (1); `loadBurstFolder` and `burstInputFromManifest` read it; the noise model uses `a s + k b + k dark` (identical for `k = 1`) |
| M2 | `hot_pixels` | The prediction takes a dark scale ρ and `k` and exposes the warm band; ρ = 1, `k` = 1 and no warm subtraction reproduce M2 |
| M2 | Finish | Split into `linearRgbFromBayer` (steps 1 to 5) and `toneAndOutput` (steps 6 to 10), bit-identical; `FinishParams.shadingPreApplied` |
| M2 | TIFF/DNG | Row-range reading of uncompressed strips and tiles (`dng_rows`); `BlackLevel` as RATIONAL is read |
| M2 | `ModeParams`, `applyParamsJson`, CLI | `ModeParams.astro`; the dotted `astro.*` names; `pipeline-cli astro <folder>` and `pipeline-cli mosaic <panel dir>...` |
| M3 | Bridge, JNI, `NativePipeline`, `PipelineJobs` | `prepareAstroFolder`, `prepareMosaic`, `progressJson`, `writeAstroPanel` |
| M3 | `JobRecord`, `JobQueue`, `ProcessingHub` | `astroPlan`, `astroInput`, `heat`, `dependsOn`; hold predicate; dispatch to `AstroJobRunner` |
| M3/M4 | `ZslSession` | The repeating request accepts a frame duration up to the standard maximum exposure (M3 assumed the RAW minimum); AF off at a given focus distance for the repeating request |
| M4 | `CaptureMode`, `CameraUiLogic`, `CameraEvent`, `CameraUiState`, mode dial | `ASTRO` and the events of section 5.4; three dial entries |
| M4 | `CapturePlan` | `AstroPlan` implements it |
| M4 | `NightToneParams` | Unchanged; the Astro preset sets `key` and `chromaSigma` |

## 18. Risks

- **E cadence and HAL behaviour.** The 2x frame spacing of E may be a HAL-internal dark frame; if so, E frames are already dark-subtracted and noisier than standard frames of equal length. The planner uses measured variances either way; `astroCadence` reports the ratio; R1 checks the model on the sky.
- **Route model near the crossover.** Both routes have similar figures between `k100` 0.05 and 0.5; a wrong `b` (ISP denoising varies) flips the choice. Cost is at most the merit gap there (about 15%).
- **Sky metering at the noise floor.** In a very dark sky the viewfinder median is a few DN; the sky rate may read 0, which favours E. The plan records the measured rate.
- **Heat thresholds untested in the cold.** The pre-check is a warm, indoor worst case; a cold night may never throttle. A phone on a power bank warms the battery; the battery thresholds catch it.
- **ρ relative to an unknown calibration temperature.** Thresholds act on ρ; the absolute sensor temperature is never claimed.
- **Distortion beyond `k1`.** Edge residuals for long shots; per-frame homography fallback; residuals reported.
- **Layer separation at the horizon.** A band the width of the sky's motion (about 45 px at 4 minutes in the corners) is foreground-registered; stars there trail slightly.
- **Storage.** 8-minute standard shots need about 4.8 GB; mosaics keep panel packages (about 25 MB each) until stitched.
- **Processing time.** Two hypotheses over 96 sub-frames with band reads may take minutes on the phone; it is reported, not budgeted, and processing waits for the capture session to end.
- **Memory.** Stage F equals M2's stage B (583 MB) plus the M3 frame pool (428 MB) and bitmaps: about 1.1 GB, as in M3.
