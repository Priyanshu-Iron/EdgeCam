# M7: tuning and the three-way benchmark

**Date:** 2026-12-11
**Status:** Proposed, awaiting review
**Parent:** `2026-10-06-edgecam-architecture-design.md` (umbrella; sections 1 and 4 to 10 are binding, and section 7's benchmark metrics line is the scope of this milestone).
**Depends on:** `2026-12-11-m2-pipeline-design.md` (`ModeParams`, the tunable parameters this spec calls PipelineParams; `pipeline-cli --params`; `tools/edgecam_tools/metrics.py`), `2026-12-11-m3-hdr-design.md` (HDR mode, job records with `paramsJson`, `applyParamsJson` refusing unknown names, Ultra HDR output, `pull.sh --jobs --photos`), `2026-12-11-m4-night-design.md` (Night mode, `pipeline/params/night.json`, D14 and the `shadingStrength` risk, which leave merge and shading tuning to M7), `2026-12-11-m5-superres-design.md` (SUPER RES 2x; `sfr.py`, `acutance.py`, `chart.py`, `make_sr_chart.py`), the M6 Astro spec (Astro mode and its star metrics in `tools/`; written in parallel with this spec, so M7 binds to M6's names in Plan Task 6 and lists exactly what it needs in section 5.4), `2026-12-11-m1-calibration-design.md` section 6 (calibration store, hot pixel tooling), and the measured facts in `docs/reports/M0-report.md`.

## 1. Goal

Decide, with numbers, whether EdgeCam beats the stock Motorola camera and a GCam port on this phone. The umbrella says: "Success is decided by the three-way benchmark in M7, not by claims. Where the app loses, the report says so."

1. **Tuning**: one rule-based sweep of a small allowlist of PipelineParams (`ModeParams`) for HDR and Night, on EdgeCam bursts from a separate tuning session, accepted only if a held-out set agrees. The result is a versioned file, `pipeline/params/tuned/tuned_params.json`, that the app loads. Tuning is frozen before the first benchmark photo.
2. **Benchmark**: every metric on the umbrella's line, three-way on identical scenes: SNR on grey patches at 1, 5, 20 and 100 lux; MTF50 and texture acutance at 1x and 2x; dynamic range and highlight clipping; mean Delta E in low light; night brightness and black level against a reference exposure; keeper rate out of 20 handheld shots; star count, median star FWHM, sky noise, hot pixels before and after, and temperature over time; a manual ghosting count.
3. **Tools**: Python in `tools/`, run on the Mac on the JPEGs and DNGs pulled from all three cameras. Fair registration by chart fiducials; a clean-room ColorChecker detector and CIEDE2000; every metric validated on synthetic charts with known truth to a tolerance fixed in section 8.
4. **Sessions**: one tuning session and four benchmark sessions, each with an exact shot list, printable as `docs/M7-shot-list.md`.
5. **Report**: `docs/reports/M7-report.md`, generated, with a per-camera table for every metric, wins and losses stated plainly, and a verdict per mode by a rule fixed now (section 11).

Not in M7: any algorithm change beyond the allowlisted parameters (D22); a colour correction fitted to the ColorChecker (it would be tuned on the benchmark chart, D23); learned models; the ultrawide, front camera or video; tuning Super-res or Astro parameters (D22); M1's skipped colour check (M7 measures colour, it does not calibrate it).

## 2. Facts this design rests on

| Fact (source) | Design consequence |
|---|---|
| The phone has three cameras: main (ID 0), front (1), ultrawide (2); no telephoto and no logical multi-camera (umbrella section 3) | All three apps shoot 1x and 2x with the same main sensor and lens. From one tripod position the three images share a viewpoint; they differ only in crop, output size, orientation handling and geometric correction. Registration needs fiducials and a scale-plus-translation fit, not feature matching (D2) |
| EdgeCam writes Ultra HDR JPEGs with the pixels rotated upright and EXIF `Orientation` 1 (M3 D14, D16); HDR, Night and 2x outputs are 4080x3056, SUPER RES 1x is 8160x6112 (M5) | The benchmark compares the primary (SDR) JPEG image of every camera; gain maps are ignored (D1). Output sizes are read from each file, never assumed |
| Stock and GCam output sizes, orientation handling, colour profile and format are not known | Every image is normalised by its EXIF orientation and ICC profile; only sRGB and Display P3 are accepted; HEIF is refused and the shot list sets JPEG (D3) |
| Stock night shots used ISO 36,096 to 64,000 at 1/13 to 1/5 s (M0 report) | Stock goes far beyond the advertised ISO with digital gain; its noise and brightness are measured, not predicted |
| PipelineParams are `ModeParams` (M2 section 5): `merge.temporalStrength` 8, `merge.spatialStrength` 1, `finish.sharpenAmount` 0.3, `finish.sharpenSigma` 1.0, `finish.shadingStrength` 1.0, among others; Night's preset is `pipeline/params/night.json` (sharpenAmount 0.2); parameters reach the pipeline as JSON through `applyParamsJson`, which refuses unknown names (M3 section 5.1, M4 section 5.1) | Tuned values are a JSON overlay on each mode's params JSON (D25); the allowlist names only existing `ModeParams` fields |
| Each job record keeps its `paramsJson`; "Keep input burst" keeps the burst folder; `pipeline-cli --params` overrides any field (M2 section 9, M3 section 10) | The tuning sweep re-runs the app's exact parameters on the Mac with one overlay per candidate (section 9) |
| M4 D14 left the merge at M2's defaults because "M7 has the charts"; M4 section 15 names `shadingStrength` below 1 for Night as "a lever left for M7" | These are the parameters M7 tunes (D22) |
| M5 built slanted-edge MTF (`sfr.edge_mtf`, `mtf50`), dead-leaves texture MTF and CPIQ acutance (`acutance.texture_mtf`, `acutance.acutance`, `PPD_100`), and an A4 chart with four fiducials, slanted squares, dead leaves and flat patches (`chart.render_chart`, `find_fiducials`, `fit_affine`, `chart_rois_mm`, `map_rois`, `chart_beta`) | Reused unchanged as the resolution chart and resolution metrics (D4, D5); M7 adds only the object-space units and the orientation check |
| M2 built `metrics.highpass_sigma` and the evaluation script; M1 built `stats.hot_pixel_count`, `stats.robust_sigma`, `cfa.split_planes`, `burst.read_dng` | Reused for hot pixels before processing and for DNG reading |
| M6 defines Astro mode and star metrics (star detection, FWHM, sky noise) in `tools/` | Reused through one adapter (section 7.8); M7 never reimplements them |
| Temperature sources readable by an ordinary app work (M0 `thermalSources`); `camera/ThermalMonitor` reads thermal status, thermal headroom, battery, `HardwarePropertiesManager` and sysfs every second | A small EdgeCam foreground service logs them every 10 s while any camera app is in front (D18) |
| MediaStore records `owner_package_name` and `datetaken` for every image (API 29 and later; the phone runs API 37) | Pulled images are assigned to cameras by owner package, never by file name or folder (D26) |
| Python tooling has NumPy, tifffile and Pillow; no SciPy or OpenCV (M5 section 2) | Every metric is NumPy only (D29) |
| Equipment for user sessions only: a lux meter, a ColorChecker, charts (printed by the user), a GCam port installed on the phone; the M4 tripod with phone clamp | No backlit transmission wedge: dynamic range uses a printed reflection wedge in two light zones (D12), as the umbrella's section 6 allows |

## 3. Decisions

Each decision: what, why, and the cost if it turns out wrong.

| # | Decision | Why | Cost if wrong |
|---|---|---|---|
| D1 | The benchmark compares what each app saves to the gallery: the primary JPEG image, decoded as SDR. Gain maps (Ultra HDR) are ignored for every camera. EdgeCam input bursts are kept only where a metric needs them (hot pixels before, wedge calibration) and in the tuning session | It is what a user gets and what the other two apps can produce; HDR display of gain maps is not comparable across apps | An app whose HDR rendition is better than its SDR base gets no credit; the report says gain maps were not compared |
| D2 | Registration: chart scenes by printed fiducials (M5 chart, wedge sheet) with an affine fit; ColorChecker by its own patch lattice (D8); every other scene by a scale-plus-translation fit to the first EdgeCam shot of the setup (section 6.4). No feature matching | Same phone, same lens, same tripod position (section 2): the residual differences are a crop, a scale and a small shift. Fiducials make chart crops identical in object space | Stock or GCam distortion correction bends lines slightly; across one A4 chart the affine residual stays under a pixel or two. The analysis records the fit residual and flags any image above 2 px |
| D3 | Image normalisation: apply EXIF orientation; read the ICC profile description: absent or sRGB means sRGB, "Display P3" is converted with the published Display P3 primaries (D65, sRGB transfer curve); anything else, and HEIF, is refused with a message. The shot list sets JPEG output in every app | Fair colour needs a known encoding; these two cover current Android cameras | A camera with another profile cannot be analysed until support is added; refused, never guessed |
| D4 | Resolution is reported in object space: MTF50 in cycles per chart millimetre, from M5's `edge_mtf` times the local chart scale along the edge normal (pixels per mm from the fiducial affine). Line widths per picture height are reported as information | Output sizes and crops differ between apps; object-space frequency measures how much of the scene is resolved, independent of pixel count | Upscaled outputs are neither rewarded nor penalised for pixel count; a reader who cares about LW/PH has it in the table |
| D5 | Texture acutance at a common magnification per zoom: frequencies in cycles per mm are converted to cycles per degree with `v = f_mm / rho_ref x PPD_100`, where `rho_ref` is the median chart scale (px/mm) over all three cameras' shots of that setup and `PPD_100` is M5's 41.23. M5's dead-leaves texture MTF is used unchanged on each camera's own pixels | Every camera is judged as if its picture of the chart were shown at the same physical size, which is the only fair viewing condition for different pixel counts. The reference scale is camera-neutral | A different viewing distance changes the numbers; the condition is fixed here and never changed after seeing data |
| D6 | SNR is scene-referred: `SNR_s = (mean_Y / sigma_Y) x g`, `g` the local slope of `ln Y_out` against `ln Y_ref` from the neighbouring grey patches (section 7.2). Headline patch: ColorChecker 22 (neutral 5). Plain `mean / sigma` is reported beside it | Plain SNR on a tone-mapped JPEG rewards a steep tone curve; dividing out the slope gives the noise in units of scene luminance, independent of each app's tone curve | Local tone mapping makes the slope a local estimate; neighbours are adjacent patches in the same row, so the estimate is local too |
| D7 | Headline mode per light level: at 100 and 20 lux each app's default photo mode (stock Photo, GCam Camera, EdgeCam HDR); at 5 and 1 lux each app's night mode (stock Night Vision, GCam Night Sight, EdgeCam Night). Photo modes at 5 and 1 lux are measured and reported as information | It is what a user would choose at each level | An app that is better in photo mode at 5 lux does not get the headline; the information row shows it |
| D8 | ColorChecker detection is clean-room: low-texture connected components, a 6x4 lattice found by hypothesis and inlier count, a homography fitted to the lattice, orientation from the neutral row (section 6.3). Fallback: the centres of patches 1, 6, 19 and 24 given by hand (`--checker-corners`) | No published detector is copied; the lattice and the neutral row are properties of every 24-patch ColorChecker, whatever its size | A cluttered background could produce a false lattice; the neutral-row test rejects most, and the analysis writes a marked preview for every detection |
| D9 | Colour reference: the X-Rite ColorChecker Classic L*a*b* (D50, 2 degree) values for charts made after November 2014 (X-Rite, "New color specifications for ColorChecker SG and Classic Charts", 2014), table in section 7.3. Delta E is CIEDE2000 from Sharma, Wu and Dalal 2005 ("The CIEDE2000 color-difference formula: implementation notes, supplementary test data, and mathematical observations", Color Research and Application 30(1)), checked against their 34 test pairs. Camera RGB is converted sRGB (or P3) to XYZ (D65), Bradford-adapted to D50, then to L*a*b* | Published, citable, and the standard pairing; Bradford is the ICC's adaptation | An older chart (before 2014) differs by about 1 to 2 Delta E on some patches; the user records the chart's purchase year and the report states which reference was used. The BabelColor average (Pascale 2006) is named as the alternative for an older chart and selectable by `--reference babelcolor` only if the user's chart predates 2014 |
| D10 | Headline Delta E: mean CIEDE2000 over all 24 patches after one exposure scale (least squares on linear Y of patches 20 to 23 against their reference Y). Also reported: the same after white balancing on patches 20 to 22 (colour rendering without white balance), and without any normalisation | Exposure choice must not dominate a colour metric; brightness is measured separately (section 7.6). White balance is part of what the user sees, so it stays in the headline | Under a warm lamp an app that keeps some warmth on purpose (M4 D15 keeps 10%) scores worse; the white-balanced row shows how much of the error is white balance |
| D11 | "Low light" for Delta E is 5 lux in night modes; 1 lux is a second reported row | 5 lux is a dim room, where colour still matters; at 1 lux colour is mostly noise | None material |
| D12 | Dynamic range uses two printed 21-step reflection wedges (density steps of 0.1) side by side, one under a bright lamp and one shaded, the illuminance of each zone read with the lux meter; step reflectances are measured from an EdgeCam merged linear DNG of both wedges under even light (wedge calibration). `DR = log2(L_hi / L_lo)`: `L_hi` the brightest unclipped step, `L_lo` where `SNR_s` falls to 1; also at `SNR_s` = 10 (section 7.5) | No backlit wedge; the two zones extend a 6.6-stop print to about 12 stops of scene luminance. RAW is linear, so the calibration shot gives the printed reflectances without trusting the printer | Veiling glare from the bright zone lifts the dark zone; it affects all three apps equally and is reported. If no step falls below `SNR_s` 1, DR is reported as a lower bound ("at least") |
| D13 | Highlight clipping: the number of clipped wedge steps (any channel at 250 of 255 or more, or a flat top) and, on a real window scene, the fraction of the common region with any channel at 254 or more | One controlled and one real measure | A camera that renders highlights grey avoids clipping; DR and the visual notes show it |
| D14 | Night brightness and black level against a reference exposure: the reference is photometric, the published L* of ColorChecker patches 22 (50.76) and 24 (20.64). Brightness = `L*(22) - 50.76`; black level = `L*(24) - 20.64` after the exposure scale of D10 (positive means lifted blacks, negative crushed). Each app's own 100 lux photo of the same chart is a second reference (`L*(22)` night minus day) | The reference must be the same for all apps and published; the second shows each app's own intent | Night photos are often rendered darker on purpose; "closer to the reference" wins by rule, and the report gives the numbers so a reader can judge intent |
| D15 | Keeper rate: 20 handheld night-mode shots per app of the chart at 5 lux. A shot is a keeper if the chart is found and its median edge MTF50 (cycles per mm) is at least 0.8 of the median of the same app's tripod shots at 5 lux (setup C5-night). A blind manual keep/not by the user is a second row | Objective, reproducible and relative to each app's own sharpness, so it measures handheld robustness rather than rendering. For a tripod blur of 0.8 px, a handheld blur above about 1.02 px fails (section 8) | A shot that missed the chart (bad framing) counts as not kept; the report lists every such shot and its reason |
| D16 | Ghosting: a pendulum (a small object on a 50 cm string, released from a taped mark) swings in front of the chart wall; 10 tripod shots per app in the photo mode at 100 lux and 10 in the night mode at 5 lux. The user counts ghost artefacts per photo in a blind review (section 7.9) | A pendulum repeats the same motion without a second person; the count is the umbrella's "manual ghosting count" | Release timing relative to the shutter varies; 10 shots per cell average it out |
| D17 | Astro: each app's astro capture on a tripod under a dark sky (EdgeCam Astro, GCam Night Sight astrophotography, stock Night Vision with its longest tripod option). Star count, median FWHM and sky noise by M6's functions in a common sky region; hot pixels before (EdgeCam's RAW dark frame, the shared sensor) and after (each app's lens-covered output); temperature over a 15 minute continuous run per app | The umbrella metrics; one sensor, so "before" is the same for all and measured once | If the stock app has no long-exposure tripod mode, its row is its Night Vision result and the report says so |
| D18 | Temperature comes from an EdgeCam foreground service (`ThermalLogService`, type `specialUse`) that writes the `ThermalMonitor` sources to a CSV every 10 s, keeps running while the stock or GCam app is in front, and writes a phase marker when the user taps "Next phase" in its notification | The same source for all three apps, no laptop at the dark site | Battery temperature lags the skin; every source the phone gives is logged, and the report names the one used for the verdict (battery) |
| D19 | Each benchmark cell is 3 shots per app (median used), except keeper (20), ghosting (10) and astro thermal runs (1). Within a setup the app order rotates (setup k starts with app `k mod 3` of EdgeCam, stock, GCam). The lux is read before and after each setup; a drift above 10% repeats the setup | Medians resist one bad shot; rotation cancels drift in light and temperature | Three shots give a coarse spread; the tie rule (D20) is conservative because of it |
| D20 | A difference between two apps counts as a win only if it exceeds both a fixed minimum per metric (section 11.1) and the larger of the two apps' shot-to-shot ranges; otherwise it is a tie. Thresholds are fixed here, before any data | Honest wins; no metric shopping after the fact | Real but small advantages are reported as ties |
| D21 | Mode verdicts by a fixed rule (section 11.2): per mode and opponent, "beats" if wins exceed losses and the mode's primary metric is not lost; "loses to" if losses exceed wins; else "mixed". The umbrella's success criterion is met only if EdgeCam beats both opponents in HDR, Night and Astro | The umbrella defines success by this benchmark; the rule turns tables into a verdict without judgement calls | A mode with many minor metrics could hide a major loss; the primary-metric condition prevents that |
| D22 | Tuning scope: modes HDR and Night; keys `merge.temporalStrength`, `merge.spatialStrength`, `finish.sharpenAmount`, `finish.sharpenSigma`, and for Night `finish.shadingStrength`. The tuned file refuses any other key or mode. Super-res keeps M5's sweep; Astro keeps M6's defaults | These are the levers M2 and M4 left open; a small allowlist cannot quietly switch features on or off | Super-res and Astro are not tuned in M7; their rows are what M5 and M6 shipped |
| D23 | No overfitting to the benchmark: tuning uses only bursts from session T, shot on a different day from the benchmark, at different light levels (3, 10, 50 lux against 1, 5, 20, 100), a different distance (100 cm against 80 cm) and handheld; bursts are split before capture (shots 1 and 3 of each cell tune, 2 and 4 are held out); the sweep is a small grid with a rule fixed now (section 9); the tuned file is committed with its hash before session B1, and no benchmark image is ever an input to tuning. No colour correction is fitted to the ColorChecker | The benchmark must measure generalisation, not memorisation | The same chart design appears in both, so chart-specific sharpening could carry over; the held-out set and the real scenes (window, astro) in the benchmark guard against it |
| D24 | Tuning is a staged sweep: stage 1 merge strengths (maximise SNR), stage 2 sharpening (maximise acutance), stage 3 Night shading strength (maximise corner SNR), each under constraints (section 9.3). The result must pass the held-out check, else stages are reverted from the last; if nothing passes, the defaults stay and the report says so | Staging keeps the grid small (21 configurations for HDR, 24 for Night) and each stage has one clear objective | A joint optimum across stages can be missed; the held-out check bounds the damage |
| D25 | Tuned values live in `pipeline/params/tuned/tuned_params.json` (schema 1, integer `version`, provenance). The app packages it as an asset and, for each job, overlays `modes.<mode>` onto the mode's params JSON; the job record stores `tunedParamsVersion`. A missing, unreadable or refused file means untuned params and a warning in the record; nothing is guessed. Version 0 (empty) ships first | One file, readable by Kotlin and Python, under version control; overlaying keeps every mode's own preset as the base | A bad file silently helps nobody: the record and the Processing tab show the version in use |
| D26 | Images are assigned to apps by MediaStore `owner_package_name`. Package names are not hard-coded: at the start of each session the user takes one identification shot in each app in the order stock, GCam, EdgeCam, and the tool labels the packages in that order. Setups are assigned by marks (phone time read over adb when the agent marks a setup) and, at the dark site where no Mac is present, by the shot-list sequence per app, confirmed on a contact sheet | Reliable attribution without knowing the other apps' file naming | A shot taken in the wrong order at the dark site shifts the sequence; the contact sheet review catches it before analysis |
| D27 | App settings: stock and GCam at their defaults, except output JPEG, watermark off and location off; the GCam port's name, version and any loaded configuration file are recorded; no tap-to-focus or exposure tap in any app; each app's flash off | Point-and-shoot use is what the comparison is about; recording the GCam build makes the result reproducible | If an app misfocuses without a tap, it loses that shot; the median of 3 limits the damage |
| D28 | The shot list has one source, `tools/bench/shot_list.json`; `docs/M7-shot-list.md` is generated from it by `tools/make_shot_list.py`, and the session tool reads the same file | The printed list, the session checks and the analysis can never disagree | None |
| D29 | NumPy only for metrics; Pillow for JPEG decoding, EXIF and PDF output; tifffile for DNGs | Matches M5; no new dependency | Pure NumPy connected components and median filters are slow on 50 MP images; detection runs on downsampled images and metrics on crops |
| D30 | Where EdgeCam loses, nothing is changed inside M7 after the benchmark: the report names the loss, its size and the levers, and stops | The benchmark is the verdict; retuning on it would overfit (D23) | A fixable loss waits for review |

## 4. Structure

```
pipeline/params/tuned/tuned_params.json      version 0 (empty) in Task 11; version 1 from the tuning session (Task 14)
core/src/main/kotlin/com/edgecam/core/tuning/TunedParams.kt       parse, validate, overlay
core/src/main/kotlin/com/edgecam/core/thermal/ThermalLog.kt       CSV header and rows, phase markers
app/src/main/java/com/edgecam/app/ThermalLogService.kt            foreground service (specialUse), notification with "Next phase" and "Stop"
app/src/main/java/com/edgecam/app/...                             tuned overlay at the job's params JSON; Developer switch "Thermal log"
app/build.gradle.kts                                             assets source dir ../pipeline/params/tuned
core/src/main/kotlin/com/edgecam/core/jobs/JobRecord.kt           gains tunedParamsVersion: Int?
tools/
  edgecam_tools/colour.py          sRGB and Display P3 decoding, XYZ, Bradford, Lab, CIEDE2000, ColorChecker reference
  edgecam_tools/bench_image.py     JPEG/PNG loading, EXIF orientation, ICC identification, linear RGB and Y
  edgecam_tools/bench_register.py  chart fiducials with orientation check, wedge sheets, same-viewpoint fit, common region
  edgecam_tools/bench_charts.py    wedge sheet rendering and layout (fiducials as M5's chart)
  edgecam_tools/colorchecker.py    detection, orientation, sampling, synthetic rendering for tests
  edgecam_tools/bench_patches.py   patch statistics, SNR, Delta E, brightness and black level, dynamic range, clipping
  edgecam_tools/bench_resolution.py  object-space MTF50, common-magnification acutance, overshoot, keeper rule
  edgecam_tools/bench_astro.py     adapter to M6 star metrics, output hot pixels, thermal CSV analysis
  edgecam_tools/bench_compare.py   win/tie/loss rules, mode verdicts
  edgecam_tools/bench_session.py   MediaStore queries, identification, marks, assignment, pulling, contact sheet
  edgecam_tools/blind.py           blind review folders, key, collection
  edgecam_tools/tuned_params.py    the tuned file: read, validate, overlay, write
  edgecam_tools/tuning.py          staged sweep, objectives, constraints, held-out check
  bench/shot_list.json             the shot list (single source, D28)
  make_bench_charts.py             wedge.pdf, wedge_layout.json (and reuses make_sr_chart.py for the resolution chart)
  make_shot_list.py                docs/M7-shot-list.md from shot_list.json
  bench_session.py                 CLI: start, identify, mark, check, pull, contact-sheet
  blind_review.py                  CLI: prepare, collect
  bench_analyse.py                 CLI: all metrics for all sessions -> bench.json
  tune.py                          CLI: the sweep -> tuning.json and tuned_params.json
  m7_report.py                     docs/reports/M7-report.md
docs/M7-shot-list.md               generated, printable
docs/reports/m7/                   bench.json, tuning.json, review.json, notes.md, previews
docs/reports/M7-report.md
```

## 5. Interfaces

### 5.1 Python (selected; the plan gives every signature)

```python
# colour.py
CHECKER_LAB_D50: list[tuple[float, float, float]]          # section 7.3, patch 1..24
def srgb_decode(v) -> np.ndarray                           # encoded [0, 1] -> linear (IEC 61966-2-1)
def srgb_encode(v) -> np.ndarray
def linear_to_xyz(rgb, space: str = "srgb") -> np.ndarray  # "srgb" | "display-p3", D65
def bradford_d65_to_d50(xyz) -> np.ndarray
def xyz_to_lab(xyz, white=D50_WHITE) -> np.ndarray
def lab_to_xyz(lab, white=D50_WHITE) -> np.ndarray
def ciede2000(lab1, lab2) -> np.ndarray                    # vectorised, Sharma et al. 2005
# bench_image.py
@dataclass
class BenchImage: path: Path; rgb: np.ndarray; space: str; width: int; height: int; exif: dict   # rgb: encoded float [0, 1], upright
def load(path: Path) -> BenchImage                         # raises UnsupportedImage("...") for HEIF or an unknown profile
def to_linear_srgb_gamut(img: BenchImage) -> np.ndarray    # linear RGB in the image's own primaries
def luminance(img: BenchImage) -> np.ndarray               # linear Y (D65) from the image's own primaries
# bench_register.py
def locate_chart(y: np.ndarray) -> ChartFit | None         # M5 fiducials + orientation check, 4 rotations tried
def locate_wedge_sheets(y: np.ndarray) -> tuple[ChartFit, ChartFit] | None   # left (bright) and right (dark) sheets
def fit_similar(ref_y: np.ndarray, y: np.ndarray) -> SimilarFit | None       # scale, translation, rotated180, peak
def common_region(ref_shape, images: list[tuple[tuple[int, int], SimilarFit]]) -> tuple[int, int, int, int]   # (shape, fit) per image; reference px
# colorchecker.py
def detect(img: BenchImage, corners=None) -> CheckerFit | None   # 24 patch centres, homography, orientation
def sample(img: BenchImage, fit: CheckerFit) -> list[PatchStats] # linear RGB mean, Y mean, plane-removed Y sigma, n
def render_checker(...) -> tuple[np.ndarray, np.ndarray]         # synthetic image and true centres (tests)
```

### 5.2 Tuned parameters file (`pipeline/params/tuned/tuned_params.json`)

```json
{"schemaVersion": 1,
 "version": 1,
 "createdAt": "2026-12-20T21:04:11Z",
 "rule": "M7 spec section 9.3",
 "pipelineVersion": "<from report.json>",
 "inputsSha256": "<hash of the sorted tuning and held-out burst names and their burst.json files>",
 "tuningBursts": ["2026-12-20_19-02-11", "..."],
 "heldOutBursts": ["..."],
 "heldOut": {"hdr": "accepted", "night": "accepted after reverting stage 3"},
 "modes": {"hdr": {"merge": {"temporalStrength": 8.0, "spatialStrength": 1.0}, "finish": {"sharpenAmount": 0.3, "sharpenSigma": 1.0}},
           "night": {"merge": {"temporalStrength": 16.0, "spatialStrength": 1.0},
                     "finish": {"sharpenAmount": 0.2, "sharpenSigma": 1.0, "shadingStrength": 0.8}}}}
```

Rules, identical in Kotlin and Python: `schemaVersion` must be 1; `version` a non-negative integer; `modes` keys only `hdr` and `night`; inside a mode, only the allowlisted dotted keys of D22 (`finish.shadingStrength` only under `night`); values are finite numbers within the sweep's range (section 9.2) or the M2 default. Anything else refuses the whole file. Overlay: a deep merge of `modes.<mode>` onto the mode's params JSON object; keys absent from the overlay are untouched. Version 0 is `{"schemaVersion": 1, "version": 0, "modes": {}}` plus empty provenance.

Kotlin:

```kotlin
class TunedParamsError(message: String) : Exception(message)
data class TunedParams(val version: Int, val modes: Map<String, JsonObject>) {
    fun overlay(mode: String, paramsJson: String): String       // identity when the mode is absent
    companion object { fun parse(text: String): TunedParams; val ALLOWED: Map<String, Set<String>> }
}
```

The app reads `tuned_params.json` from its assets once per process; the job builder calls `overlay(job.mode, paramsJson)` at the single place where a job's `paramsJson` is built, and writes `tunedParamsVersion` (null when untuned or refused, with the refusal in the record's warnings).

### 5.3 Thermal log

CSV at `getExternalFilesDir(null)/thermal/<yyyy-MM-dd_HH-mm-ss>.csv`, header `elapsed_s,phase,thermalStatus,thermalHeadroom,battery,hardwareProperties,sysfsThermal` (the `ThermalMonitor` source names), one row every 10 s with the latest value per source (empty when the source gave none), and a row with `phase` incremented whenever "Next phase" is tapped. `phase` starts at 0. The service runs until "Stop" is tapped or 3 hours pass.

### 5.4 Changes M7 needs from M3 to M6

| From | Change |
|---|---|
| M3 `JobRecord` | Gains `tunedParamsVersion: Int?` (absent in old records decodes as null) |
| M3 job builder (the view model's `paramsJson` construction for HDR, Night, Super-res, Astro) | Calls `TunedParams.overlay` (no effect for modes absent from the file) |
| M3 Processing tab | Shows "Tuned params v<N>" or "Untuned: <reason>" |
| M5 `chart.find_fiducials` | Used as is; M7 wraps it with the orientation check (section 6.2) |
| M6 star metrics | M7 needs, for a linear luminance image: a star list with positions and FWHM in pixels, the sky background level and sky noise. Task 6 binds `bench_astro` to M6's actual function names; if a quantity is missing in M6, Task 6 stops and reports it rather than reimplementing it |

## 6. Geometry and registration

### 6.1 Normalisation (`bench_image.load`)

1. Refuse by signature: HEIF/HEIC (`ftyp` box) gives `UnsupportedImage("HEIF: set the app to JPEG")`.
2. Pillow decode, `ImageOps.exif_transpose`, RGB, float `/ 255`.
3. ICC: no profile, or a description containing "sRGB", gives `srgb`; a description containing "Display P3" gives `display-p3`; anything else is refused with the description in the message. The description is read from the profile's `desc` tag (ICC v2 text description or v4 `mluc`, first record), parsed by our own code.
4. Linear values: `srgb_decode` (Display P3 uses the same transfer curve). Linear Y: row 2 of the space's RGB-to-XYZ matrix.

### 6.2 Resolution chart (`locate_chart`)

The resolution chart is M5's A4 chart (`make_sr_chart.py`), unchanged. On a luminance image downsampled to at most 2000 pixels on the long side (box means), M5's `find_fiducials` gives four centres; they are relabelled in each of the 4 cyclic orders (0, 90, 180, 270 degrees). For each, M5's `fit_affine` maps `FIDUCIALS_MM` to them and the orientation check runs: for each of the two slanted squares, the mean of `Y` over a disc of 10 mm diameter at its centre must be below 0.7 of the mean over four discs of 4 mm diameter placed 32.5 mm from its centre along the chart's x and y axes (inside the surround, outside the square). Exactly one order must pass; zero or more than one gives "chart orientation not verified" and the image is not analysed. The affine is rescaled to full resolution. `ChartFit` holds the 2x3 affine, `pxPerMm = sqrt(|det A|)`, and the fit's RMS residual in pixels.

### 6.3 ColorChecker (`colorchecker.detect`)

1. Downsample to at most 1500 px on the long side. Linear `Y`. Local standard deviation in 5x5 windows (summed-area tables). Candidate mask: local std below `max(3 x median local std, 0.004)` and not clipped.
2. 4-connected components; keep those of at least 30 pixels whose second-moment ellipse has axis ratio at most 1.6 and whose area is at least 0.7 of the area of the rectangle given by those moments (squareness).
3. Lattice: for each kept component `c` (largest first, at most 60 tried), take its 4 nearest kept neighbours by centroid; every pair of them at more than 60 degrees to each other defines basis vectors `u`, `v`. For each of the 24 placements of `c` in a 6x4 grid (and the 4x6 transpose), predict 24 centres; inliers are components within `0.25 x min(|u|, |v|)` of a prediction. The hypothesis with most inliers wins; at least 18 are required, else `None`.
4. A homography is fitted to the inliers' centroids by direct linear transform with normalised coordinates; predicted centres for missing patches come from it.
5. Orientation: the two long-edge rows are candidates for the neutral row. For each, chroma `c_i = (max - min) / max` of the patch's mean linear RGB, after dividing by the row's mean RGB (removing any white balance cast). The neutral row is the one with the lower mean chroma, required to be below 0.6 times the other's, and its luminances must decrease monotonically from one end to the other; its brighter end is patch 19. This fixes all four rotations. Failure gives "ColorChecker orientation ambiguous".
6. `--checker-corners x1,y1,...,x4,y4` (centres of patches 1, 6, 19, 24 in the upright image) skips steps 1 to 5 and fits the homography to those four points.
7. Sampling: each patch's region is the square of side 0.4 lattice pitch around its centre in lattice coordinates, mapped by the homography to the full-resolution image. Fewer than 400 pixels gives "patch too small" for that patch.

### 6.4 Same-viewpoint fit (`fit_similar`) and common region

Both images' `Y` are downsampled by box means to about 1024 px on the long side, log-compressed (`log(Y + 0.01)`) and Hann-windowed. For each scale `s` in a geometric grid from 0.80 to 1.25 in steps of 0.5%, the image is resampled bilinearly by `s` onto the reference grid and phase-correlated with the reference; the best peak is refined over steps of 0.1% within 1% and to sub-pixel by a parabola fit. The 180-degree rotated image is tried too. `SimilarFit` holds scale, translation (full-resolution reference pixels), `rotated180` and the normalised peak; a peak below 0.05 is a failure ("no common view"). The common region is the intersection of the reference frame and every fitted frame's footprint, shrunk by 2% on each side.

### 6.5 Wedge sheets (`bench_charts`, `locate_wedge_sheets`)

`make_bench_charts.py` writes an A4 landscape wedge sheet at 300 dpi with M5's four fiducials at the same positions (`FIDUCIALS_MM`), a 21-step neutral wedge (sRGB values chosen so that step `i` has printed density about `0.1 i`: `srgb_encode(10^(-0.1 i))`), steps 12 x 30 mm in one row from x = 22.5 mm (centres at `22.5 + 12 i + 6` mm, y = 105 mm), and an orientation disc (15 mm, black) at (40, 40) mm. The user prints two copies. Detection: the image is split at its column midpoint; `find_fiducials` on each half; the four cyclic relabellings are tried as in 6.2, and exactly one must pass: orientation passes if the disc centre's mean `Y` is below 0.5 of the paper white measured at (40, 170) mm. Step regions: the central 8 x 20 mm of each step.

## 7. Metrics

All metrics use linear values from section 6.1. "Patch statistics" (`PatchStats`): mean linear RGB, mean `Y`, and `sigma_Y` = standard deviation of `Y` minus a least-squares plane over the region, times `sqrt(n / (n - 3))`.

### 7.1 Which shots feed which metric

| Metric | Setups (section 10) | Per-app value |
|---|---|---|
| SNR (headline) | C100-1x, C20-photo (photo modes); C5-night, C1-night (night modes) | Median over 3 shots of `SNR_s` at patch 22, dB |
| SNR (information) | C5-photo, C1-photo; all grey patches 19 to 24 in every chart setup | Same |
| MTF50 and acutance, 1x | C100-1x | Median over 3 shots of the median over the 8 edge regions; acutance on the dead-leaves region |
| MTF50 and acutance, 2x | C100-2x | Same |
| Delta E, low light | C5-night (headline), C1-night | Median over 3 shots of the mean over 24 patches |
| Delta E (information) | C100-1x, C20-photo | Same |
| Dynamic range | DR | Median over 3 shots, `SNR_s` 1 and 10 |
| Highlight clipping | DR (clipped steps), WINDOW (clipped fraction) | Median over 3 shots |
| Night brightness, black level | C5-night (headline), C1-night; reference C100-1x for the own-day row | Median over 3 shots |
| Keeper rate | KEEPER (20 handheld), threshold from C5-night | k of 20 |
| Ghosting | GHOST-PHOTO, GHOST-NIGHT | Total ghosts over 10 shots |
| Stars, sky noise | ASTRO-SKY | Median over 3 shots |
| Hot pixels | ASTRO-CAP (after), EdgeCam's input burst of ASTRO-CAP (before) | Count |
| Temperature | THERMAL phases | Battery temperature rise over 15 min, and at 0, 5, 10, 15 min |

### 7.2 SNR

Grey row patches 19 to 24, reference luminances `Y_ref` from section 7.3 (0.8807, 0.5900, 0.3649, 0.1906, 0.0882, 0.0315). For patch `i`: `SNR = mean_Y / sigma_Y`; slope `g_i = ln(Y_(i-1) / Y_(i+1)) / ln(Yref_(i-1) / Yref_(i+1))` from the measured means of the neighbours (one-sided at 19 and 24); `SNR_s = SNR x g_i`; dB = `20 log10`. A patch is "crushed" if its mean 8-bit code (max channel) is 2 or less or `g_i < 0.05`; then `SNR_s` is reported as "crushed" and counts as the worst value. A patch is "clipped" if any channel's mean is 250/255 or more.

### 7.3 Colour

Reference (X-Rite, Classic, after November 2014, D50): 1 (37.54, 14.37, 14.92), 2 (64.66, 19.27, 17.50), 3 (49.32, -3.82, -22.54), 4 (43.46, -12.74, 22.72), 5 (54.94, 9.61, -24.79), 6 (70.48, -32.26, -0.37), 7 (62.73, 35.83, 56.50), 8 (39.43, 10.75, -45.17), 9 (50.57, 48.64, 16.67), 10 (30.10, 22.54, -20.87), 11 (71.77, -24.13, 58.19), 12 (71.51, 18.24, 67.37), 13 (28.37, 15.42, -49.80), 14 (54.38, -39.72, 32.27), 15 (42.43, 51.05, 28.62), 16 (81.80, 2.67, 80.41), 17 (50.63, 51.28, -14.12), 18 (49.57, -29.71, -28.32), 19 (95.19, -1.03, 2.93), 20 (81.29, -0.57, 0.44), 21 (66.89, -0.75, -0.06), 22 (50.76, -0.13, 0.14), 23 (35.63, -0.46, -0.48), 24 (20.64, 0.07, -0.46). Plan Task 1 checks each triple against the cited document before use.

Per patch: mean linear RGB, to XYZ (D65) with the image's primaries, Bradford to D50, times the exposure scale `k = sum(Yref_i Y_i) / sum(Y_i^2)` over patches 20 to 23, to L*a*b*; `dE_i = ciede2000(ref_i, lab_i)`. Headline: mean over 24 patches. White-balanced variant: before `k`, each channel is divided by its mean over patches 20 to 22 and multiplied by the reference white's linear RGB mean over the same patches. Unnormalised variant: `k = 1`. Also reported: mean `dC` (CIEDE2000 with the lightness term set to zero) and the worst patch.

### 7.4 Resolution and texture

Edge regions: M5's `chart_rois_mm` (4 near-vertical, 4 near-horizontal), mapped by the chart affine; `sfr.edge_mtf` on linear `Y` of each region; `f_mm = f_px x s_n`, `s_n` the chart scale along the edge normal (`|A n|`, `n` the normal in chart mm). MTF50 per region by `sfr.mtf50`, then the median of the 8. Edge overshoot (information): the maximum of the edge spread function above its bright plateau, as a fraction of the step. Texture: `acutance.texture_mtf` on the dead-leaves region with the flat patch, `beta = chart_beta()`, then `acutance.acutance(freq_px, mtf, ppd)` with `ppd = PPD_100 x rho_cam / rho_ref` (D5), where `rho_cam` is the shot's `pxPerMm` and `rho_ref` the median `pxPerMm` over all three apps' shots of the setup.

### 7.5 Dynamic range and clipping

Wedge calibration (setup WEDGE-CAL): EdgeCam HDR with the RAW (merged linear DNG) saved, both sheets under one lamp. On the DNG's 2x2-averaged image, the same sheet detection; per step the mean of the merged values; `r_i = m_i / m_0` per sheet; the two sheets' values are averaged (a disagreement above 5% on any step is a warning).

For each DR shot: per step and zone, patch statistics; scene luminance `L = r_i x E_zone` (lux readings of the bright and dark zones). `SNR_s` as in 7.2 with neighbours `i - 1` and `i + 1` of the same sheet, `Y_ref` replaced by `r`. Clipped: a channel mean of 250/255 or more, or `g < 0.1` on the bright sheet's lightest steps. `L_hi` = the largest `L` among unclipped steps. `L_lo(t)` = steps sorted by `L`, the smallest `L` at which `SNR_s >= t` still holds, interpolated linearly in (`log2 L`, dB) between the bracketing steps; if every step has `SNR_s >= t`, `L_lo` is the smallest `L` and the result is a lower bound. `DR(t) = log2(L_hi / L_lo(t))` for `t` = 1 (headline) and 10. Also reported: the number of clipped steps.

Window scene: the fraction of pixels in the common region (6.4) with any channel at 254/255 or more.

### 7.6 Night brightness and black level

From the ColorChecker in C5-night and C1-night: brightness `B = L*(22) - 50.76` with `k = 1` (as rendered); black level `K = L*(24) - 20.64` after the exposure scale `k` of 7.3. Own-day reference: `B_night - B_day`, `B_day` from the same app's C100-1x shots. Information: the 0.5th percentile of `Y` over the common region.

### 7.7 Keeper rate

Per KEEPER shot: `locate_chart`; MTF50 in cycles per mm as 7.4. Keeper iff the chart is found and the median edge MTF50 is at least 0.8 of the app's median over its C5-night shots. Not found: not a keeper, reason "chart not found". Second row: the user's blind keep/not (7.9).

### 7.8 Astro, hot pixels and temperature

Stars: each ASTRO-SKY image's linear `Y` in the common region (6.4, reference the first EdgeCam shot) goes to M6's detector and measures; count, median FWHM (converted to reference pixels by dividing by the fitted scale), sky background and sky noise in M6's definitions. If the fit fails (sparse star fields can defeat it), the central 50% of each frame is used and the row is flagged. Both sky noise and sky background are reported, because crushed blacks lower both.

Hot pixels after: in each ASTRO-CAP output, `m = max(R, G, B)` linear; residual `r = m - median3x3(m)`; candidates `r > max(8 x robust_sigma(r), 0.01)`; 4-connected components of at most 9 pixels are counted. Hot pixels before: EdgeCam's ASTRO-CAP input burst, frame 0, `stats.hot_pixel_count` over its four CFA planes (each as a one-frame stack), threshold 8 sigma. The sensor is shared, so "before" is one number reported for all three apps.

Temperature: phase 0 of the thermal CSV covers ASTRO-SKY and ASTRO-CAP; phases 1, 2 and 3 are the THERMAL runs of EdgeCam, stock and GCam, in that order. Per phase: battery temperature at 0, 5, 10 and 15 minutes (linear interpolation), the rise (maximum minus the value at 0), the maximum thermal status, and the minimum headroom. Every other logged source is tabulated as information.

### 7.9 Ghosting and the blind review

`blind_review.py prepare` copies every GHOST and KEEPER image into one folder, cropped to the common region (or the chart's bounding box for KEEPER), resized to 3000 px on the long side, re-encoded as JPEG quality 95 without metadata, in a random order (seed recorded) with names `r001.jpg`...; the key stays outside the folder. The user fills `review.csv` (`file,ghosts,keep`): `ghosts` is the number of distinct ghost artefacts (a duplicated or semi-transparent copy of the pendulum, a cut or smeared edge of it, a doubled chart edge), `keep` is `y` or `n` for KEEPER images and empty otherwise. `collect` joins it with the key.

## 8. Synthetic validation (pre-registered tolerances)

Every metric is validated before any session on images with known truth. A test that misses its tolerance blocks the sessions.

| Metric | Synthetic input | Truth | Tolerance |
|---|---|---|---|
| CIEDE2000 | The 34 pairs of Sharma et al. 2005, Table 1 | Published values, for example (50, 2.6772, -79.7751) vs (50, 0, -82.7485) = 2.0425; (50, 2.49, -0.001) vs (50, -2.49, 0.0009) = 7.1792 | 1e-4 |
| Lab conversion | sRGB codes 255, 118 and (255, 0, 0) | (100, 0, 0); L* 49.637; (54.29, 80.81, 69.89) | 1e-3; 0.01; 0.02 |
| Patch noise | 64x64 patch, `Y = 0.18` plus a 10% plane gradient, Gaussian noise sigma 0.009 (seed 1) | `SNR` 26.02 dB | 0.3 dB |
| Scene-referred SNR | Grey row rendered at `Yref` with noise `0.05 Y` per patch, then the curve `Y^(1/2.2)` applied | `SNR_s` at patch 22 equals the linear rendering's | 0.3 dB; the plain SNR differs by more than 4 dB |
| Delta E pipeline | `render_checker` of the reference colours (sRGB-clipped), noise 0.005 | Mean dE against the rendered truth | below 0.3 |
| Delta E sensitivity | The same with `a*` + 4 on every patch | Mean of `ciede2000(ref_i, ref_i + (0, 4, 0))` | 0.3 |
| Exposure normalisation | The reference rendering at 0.5 linear exposure | Normalised mean dE below 0.3; unnormalised above 5 | as stated |
| ColorChecker detection | `render_checker` warped by rotations 0, 90, 180, 270 plus 5 degrees, 3% keystone, two gap sizes (0.15 and 0.08 pitch), on a textured background | 24 centres; patch 19 identified | 0.05 pitch |
| Chart registration | M5 chart rendered at 300 dpi, warped (scale 0.35, rotation 2 degrees, translation (100, 60)) and rotated by 0, 90, 180, 270 degrees | ROI corners; the right orientation chosen | 1.5 px; exact |
| Same-viewpoint fit | A textured scene scaled 1.07, shifted (13.4, -7.2) px, cropped | Scale and shift | 0.2%; 0.5 px |
| MTF50 in object space | M5 `render_slanted_edge`, blur sigma 1.0 px, placed at 4.0 px/mm | 0.1800 cycles/px = 0.720 cycles/mm | 3% |
| Acutance, common magnification | Dead leaves of the same object-space blur rendered at 2 and 4 px/mm, `rho_ref` 3 px/mm | Equal acutance for both | 0.03 |
| Dynamic range | Two-zone wedge, `Y = min(k L, 1) + N(0, 0.002)` linear, zone ratio 64, paper white 0.9, `k` = 1 and `k` = 4 | `DR(1)` = 8.81 and 8.82 stops; 0 and 6 clipped steps | 0.15 stops; exact |
| Clipped fraction | 100,000 pixels with 1,234 at 255 in one channel | 1.234% | exact |
| Brightness | Checker rendered with patch 22 at L* 40 | `B = -10.76` | 0.05 |
| Keeper rule | Tripod shots blur sigma 0.8 px; handheld 0.8, 0.9, 1.1, 1.3 px | keep, keep, not, not (MTF50 ratios 1.00, 0.90, 0.75, 0.64) | exact |
| Output hot pixels | 512x512 noise sigma 2/255 plus 37 single pixels at +200/255 | 37; 0 after a 3x3 median | exact |
| Thermal phases | A CSV with three phases of known slopes | Rise per phase | 0.05 degrees C |

## 9. Tuning

### 9.1 Data

Session T (section 10.3): EdgeCam only, Keep input burst on, handheld, chart wall at 100 cm, ColorChecker beside the chart, at 3, 10 and 50 lux; per lux 4 HDR shots and 4 Night shots (24 bursts). Shots 1 and 3 of each cell are the tuning set, 2 and 4 the held-out set (fixed before capture). Every burst is run on the Mac with `pipeline-cli --params` = the job record's `paramsJson` with the candidate overlay; metrics on `final.png`.

### 9.2 Grid

| Stage | Modes | Keys and values (M2 default marked *) | Objective |
|---|---|---|---|
| 1 | HDR, Night | `merge.temporalStrength` {4, 8*, 16}, `merge.spatialStrength` {0.5, 1*, 2} | Maximise mean `SNR_s` (patch 22, dB) |
| 2 | HDR, Night | `finish.sharpenAmount` {0.1, 0.2, 0.3, 0.45} (HDR default 0.3, Night 0.2), `finish.sharpenSigma` {0.8, 1.0*, 1.4} | Maximise mean acutance |
| 3 | Night | `finish.shadingStrength` {0.6, 0.8, 1.0*} | Maximise mean corner SNR: `mean / sigma` of `Y` over the four 10% corner regions of the wall |

### 9.3 Rule

For a candidate `c` against the stage's incumbent `b` (the defaults for stage 1, the previous stage's choice afterwards), over the tuning bursts of one mode:

- Stage 1 is feasible iff median MTF50 ratio `c / b` >= 0.95 and mean acutance `c - b` >= -0.02.
- Stage 2 is feasible iff mean `SNR_s` `c - b` >= -0.5 dB, maximum overshoot <= max(0.10, overshoot of `b`), and mean dE `c - b` <= 0.5.
- Stage 3 is feasible iff mean corner luminance `c / (shadingStrength 1.0)` >= 0.71 (at most half a stop darker), and mean `SNR_s` `c - b` >= -0.2 dB.
- Among feasible candidates the best objective wins; values within 0.2 dB (stages 1, 3) or 0.005 (stage 2) of the best are ties, broken by fewer changed keys, then by the smaller sum of `|log2(c / default)|`.

Held-out acceptance, per mode, final against defaults over the held-out bursts: mean `SNR_s` >= defaults - 0.1 dB, median MTF50 ratio >= 0.95, mean acutance >= defaults - 0.02, mean dE <= defaults + 0.5, maximum overshoot <= 0.10 (or the defaults' if higher). On failure the last changed stage is reverted and the check repeated; if stage 1 also fails, the mode stays at defaults (`"heldOut": "rejected"`).

### 9.4 Output

`tune.py` writes `docs/reports/m7/tuning.json` (every candidate's metrics per burst, the choices, the held-out results) and a new `tuned_params.json` with `version` incremented. The file and its SHA-256 are committed before session B1; `bench_analyse.py` refuses to run if any EdgeCam job record of a benchmark session has a different `tunedParamsVersion` than the committed file.

## 10. Sessions and shot list

### 10.1 Rules for every session

- Phone on the tripod clamp, lens 80 cm from the chart plane, lens at the chart centre's height, square to the wall (the chart's fiducials form a rectangle in the viewfinder). For 2x setups, the same position.
- Room dark except the lamp: curtains closed, screens dimmed away from the chart. One lamp, at 45 degrees to one side, distance or dimmer adjusted until the lux meter at the chart centre, facing the camera, reads the target within 15% (1 lux: 0.85 to 1.15). Read before and after each setup; more than 10% drift: repeat the setup.
- App order rotates by setup as printed. Wait until each app has saved before the next shot. No tap-to-focus. Flash off.
- At the start of each benchmark session (B1 to B4): one identification shot in stock, then GCam, then EdgeCam (anything in view). Session T uses EdgeCam only and needs none.
- Settings, set once: stock and GCam at defaults except JPEG output, watermark off, location off; record the GCam port name, version and configuration. EdgeCam: tuned params installed, calibration pushed, "Keep input burst" only where stated.

### 10.2 Layout

Chart wall: M5 resolution chart (A4 landscape) centred in the frame; ColorChecker taped to its right, 2 cm gap, top edges aligned. Wedge scene: the two wedge sheets side by side, left one lit by the lamp at about 40 cm (at least 1000 lux), right one shaded by a board so that it reads at most 1/64 of the left. Pendulum: a small object on a 50 cm string, hung 30 cm in front of the chart, released from a taped mark 20 cm to the side when the app's shutter is pressed.

### 10.3 Setups

| Session | Setup | Light | Support | Stock | GCam | EdgeCam | Shots per app |
|---|---|---|---|---|---|---|---|
| T | T50, T10, T3 | 50, 10, 3 lux; chart at 100 cm | Handheld | - | - | HDR then Night, Keep input burst on | 4 HDR + 4 Night per lux |
| B1 | C100-1x | 100 lux | Tripod | Photo | Camera | HDR | 3 |
| B1 | C100-2x | 100 lux | Tripod | Photo, 2x | Camera, 2x | SUPER RES 2x | 3 |
| B1 | C20-photo | 20 lux | Tripod | Photo | Camera | HDR | 3 |
| B1 | C5-photo | 5 lux | Tripod | Photo | Camera | HDR | 3 |
| B1 | C5-night | 5 lux | Tripod | Night Vision | Night Sight | Night | 3 |
| B1 | C1-photo | 1 lux | Tripod | Photo | Camera | HDR | 3 |
| B1 | C1-night | 1 lux | Tripod | Night Vision | Night Sight | Night | 3 |
| B2 | WEDGE-CAL | One lamp on both sheets, about 200 lux | Tripod | - | - | HDR with RAW on | 2 |
| B2 | DR | Bright zone at least 1000 lux, dark zone at most 1/64 of it | Tripod | Photo | Camera | HDR | 3 |
| B2 | WINDOW | Daylight, a window filling about a third of the frame, room unlit | Tripod | Photo | Camera | HDR | 3 |
| B3 | GHOST-PHOTO | 100 lux, pendulum | Tripod | Photo | Camera | HDR | 10 |
| B3 | GHOST-NIGHT | 5 lux, pendulum | Tripod | Night Vision | Night Sight | Night | 10 |
| B3 | KEEPER | 5 lux, chart wall, standing at about 80 cm | Handheld | Night Vision | Night Sight | Night | 20 |
| B4 | ASTRO-SKY | Clear moonless sky, away from lights | Tripod | Night Vision, longest tripod option | Night Sight (astrophotography) | Astro | 3 |
| B4 | ASTRO-CAP | Lens covered with black tape and a folded cloth | Tripod | as ASTRO-SKY | as ASTRO-SKY | Astro, Keep input burst on | 1 |
| B4 | THERMAL | Sky, continuous captures for 15 minutes per app | Tripod | as ASTRO-SKY | as ASTRO-SKY | Astro | as many as fit |

B4 has no Mac: the thermal log service runs from the start of B4 to the end, "Next phase" is tapped at the start of each THERMAL run (order EdgeCam, stock, GCam; phases 1 to 3, section 7.8), and each THERMAL phase starts only when the battery temperature shown in the notification is within 2 degrees C of the first phase's start. Setup assignment in B4 is by sequence (D26).

## 11. Comparison and the report

### 11.1 Per metric

| Metric | Better | Minimum difference for a win |
|---|---|---|
| `SNR_s` | Higher | 0.5 dB |
| MTF50 (cycles/mm) | Higher | 3% of the larger |
| Acutance | Higher | 0.02 |
| Mean dE | Lower | 1.0 |
| DR (`SNR_s` 1) | Higher | 0.33 stop |
| Clipped steps; clipped fraction | Lower | 1 step; 0.5 percentage points |
| Brightness `|B|`; black level `|K|` | Lower | 3 L* |
| Keeper rate | Higher | 4 of 20 |
| Ghosts (total of 10) | Lower | 3 |
| Star count | Higher | 10% of the larger |
| Median FWHM | Lower | 5% of the larger |
| Sky noise | Lower | 10% of the larger |
| Hot pixels after | Lower | 5 and 20% of the larger |
| Temperature rise | Lower | 1.5 degrees C |

For 3-shot metrics the difference of medians must also exceed the larger of the two apps' ranges (max - min). Each pair (EdgeCam vs stock, EdgeCam vs GCam, stock vs GCam) gets win, loss or tie. A value that could not be measured is "not measured" and is neither a win nor a loss; a "crushed" `SNR_s` loses to any number.

### 11.2 Mode verdicts

| Mode | Metrics | Primary |
|---|---|---|
| HDR | `SNR_s` C100-1x and C20-photo, MTF50 and acutance 1x, DR, clipped steps, window clipped fraction, ghosts GHOST-PHOTO | DR |
| Night | `SNR_s` C5-night and C1-night, dE C5-night, brightness and black level C5-night, keeper rate, ghosts GHOST-NIGHT | `SNR_s` C5-night |
| 2x | MTF50 and acutance 2x | MTF50 2x |
| Astro | Star count, FWHM, sky noise, hot pixels after, temperature rise | Star count |

Against each opponent: "beats" if wins > losses and the primary is not a loss; "loses to" if losses > wins; otherwise "mixed". The umbrella success criterion: EdgeCam beats both opponents in HDR, Night and Astro. 2x is reported but is not part of the criterion (the umbrella names HDR, Night and Astro).

### 11.3 Report layout (`m7_report.py`)

1. **Verdict**: the success criterion, met or not, in one sentence; the mode verdict table; then "Where EdgeCam loses", every metric and condition lost to either opponent with the margin, in plain sentences ("EdgeCam loses to GCam on SNR at 1 lux in night modes by 2.1 dB").
2. **Setup**: phone build fingerprint, app versions (EdgeCam commit, stock camera version, GCam port name, version and configuration), tuned params version and SHA-256, calibration, session dates, lux readings per setup, ColorChecker reference used.
3. **Tuning**: stage tables, choices, held-out results.
4. **One section per metric**: a table with a row per condition and columns EdgeCam, stock, GCam (median and range), winner, and one sentence per pair.
5. **Not measured** and **not analysed** (each image and reason), registration residuals above 2 px, detection previews.
6. **Visual notes** verbatim (the user's comments in `notes.md`).

## 12. Failure handling

| Failure | Behaviour |
|---|---|
| HEIF or an unknown colour profile | Image refused with the reason; the shot is listed; the session check reports it immediately so the setting can be fixed and the setup repeated |
| Chart, wedge sheet or ColorChecker not found, or orientation not verified | That image's metrics are "not analysed" with the reason, unless `--fiducials` or `--checker-corners` are given for that image after looking at its preview |
| Registration residual above 2 px | Measured, flagged in the report |
| Fewer than 3 usable shots in a cell | The median of what exists; the cell is flagged; fewer than 2: "not measured" |
| An app lacks a mode (for example no stock astro option) | The nearest mode named in the shot list is used and the report says so |
| Tuned file refused in the app | Untuned params, warning in the job record; `bench_analyse.py` refuses the session because the version does not match |
| M6 not built | Astro rows "not measured: M6 not built"; the success criterion is then "not decided" |
| A setup's lux drifts by more than 10% | Repeated in the session; if not repeated, flagged |
| The thermal service is killed | The CSV ends early; the phases it covers are reported, the rest "not measured" |

## 13. Testing

| Level | Covers | Where |
|---|---|---|
| Python | Every row of section 8; image normalisation (orientation, ICC, HEIF refusal); wedge sheet rendering; comparison rules and mode verdicts on hand-made tables; shot list round trip and the generated Markdown; session tool against a fake `adb` (identification, marks, assignment by marks and by sequence, pulling); blind review round trip; analysis end to end on a synthetic session of three fake apps with known differences, giving the expected winners; tuning stage choices and held-out reverts on scripted metrics; tuned file validation (shared fixtures with Kotlin) | Mac |
| JVM (`core`) | `TunedParams` parse, refusals and overlay against `pipeline/params/night.json`; thermal CSV rows and phases; `JobRecord` with and without `tunedParamsVersion` | Mac |
| JVM (`app`) | The job builder applies the overlay and records the version | Mac |
| Instrumented | The thermal log service writes rows while another app is in front, and phase markers | Phone (Task 14) |
| Sessions | T, B1 to B4 | Phone and user (Tasks 14 and 15) |

## 14. What the user does

Equipment: lux meter, ColorChecker, tripod with phone clamp, a dimmable lamp (or one lamp moved to set the lux), black tape and a cloth, a small object on a 50 cm string, two printed wedge sheets and the M5 chart, a window, a clear moonless night away from lights. Print everything at 100% scale.

1. Before session T: install the GCam port (if not yet), set stock and GCam to JPEG, watermark and location off; tell the agent the GCam port's name, version and configuration, and the ColorChecker's purchase year.
2. Session T (about 30 minutes, any evening): 24 handheld EdgeCam shots by the printed list.
3. Session B1 (about 75 minutes, dark room): 63 tripod shots at four light levels.
4. Session B2 (about 30 minutes, daytime): wedge calibration, DR and window shots.
5. Session B3 (about 75 minutes, dark room): pendulum and handheld keeper shots.
6. Session B4 (about 90 minutes, dark sky): astro shots, covered-lens shots and three 15-minute thermal runs.
7. Blind review: count ghosts and mark keep/not in `review.csv` for about 120 anonymised images; add any visual comments.

The full list is `docs/M7-shot-list.md`.

## 15. Acceptance

M7 is done when:

1. All Python tests (every row of section 8 within tolerance) and the JVM tests pass; the APK builds with `tuned_params.json` in its assets.
2. `docs/M7-shot-list.md` is generated from `tools/bench/shot_list.json` and matches it.
3. `docs/reports/m7/tuning.json` and `pipeline/params/tuned/tuned_params.json` (version 1, held-out verdict per mode) are committed before session B1's first photo; the benchmark job records carry that version.
4. `docs/reports/M7-report.md` exists, generated by `tools/m7_report.py`, with every metric of the umbrella line in a three-way table (or "not measured" with the reason), every loss stated, the mode verdicts by section 11.2 and the success criterion.

Work then stops for review before M8.

## 16. Risks

- **The other apps change.** A stock or GCam update between sessions changes the comparison; versions are recorded per session and a change is flagged.
- **Auto-switching.** The stock app may switch to its night mode automatically in photo mode at low light; the photo-mode rows then measure whatever it chose, which is what a user gets. EXIF exposure values are tabulated so it is visible.
- **Lux meter limits.** At 1 lux many meters read in 0.1 or 1 lux steps; the reading is recorded with the meter's resolution, and all three apps see the same light anyway.
- **Night aesthetics.** "Closer to the reference" brightness may disagree with taste; the numbers and the visual notes are both in the report.
- **Small samples.** Three shots per cell; the tie rule is conservative. Keeper and ghosting use 20 and 10.
- **Tuning on the Mac.** The sweep runs the host build; the phone build is designed to be identical (M2 D15). If a phone JPEG of a tuning burst differs visibly from the Mac result, the report says so.
- **The ColorChecker's age.** Patch colours drift with age and light exposure; the reference is the published one, and the report states the chart's year.
- **Glare in the DR scene.** The bright zone's lamp adds veiling glare to the dark zone, lowering measured DR for all apps alike; DR is comparative here, not absolute.
- **M6 not ready.** Astro rows wait for it; the criterion stays undecided until they exist.
