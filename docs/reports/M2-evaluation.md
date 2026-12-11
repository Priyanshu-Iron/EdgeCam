# M2 evaluation. Calibration is PROVISIONAL: fitted from M0 probe bursts, not from an M1 calibration session

The final store (`$EDGECAM_DATA/calibration/store/0`) does not exist yet because the user's calibration session (M1 Task 13) is still pending. Every calibrated number below uses `$EDGECAM_DATA/calibration/provisional/0` (`source: m0-probe-bursts`, created 2026-12-11T18:49:27Z, schema 1, regenerated with corner-aligned shading grid points). The flat bursts evaluated here are among the bursts that store was fitted from, so their noise and shading results are in-sample. They show the pipeline applies the calibration consistently. They are not independent validation. Regenerate this report once M1 Task 13 has produced `store/0`.

- Date: 2026-12-12. Host: Apple silicon Mac, `pipeline/build/host/pipeline-cli` (pipeline 0.2.0), `--max-frames 15`.
- Commands (exit 0 both times):
  - `python tools/evaluate_pipeline.py --cli pipeline/build/host/pipeline-cli --calibration $EDGECAM_DATA/calibration/provisional/0 --out $EDGECAM_DATA/m2-eval --report docs/reports/M2-evaluation.md <9 bursts>`
  - `python tools/evaluate_pipeline.py --cli pipeline/build/host/pipeline-cli --no-calibration --out $EDGECAM_DATA/m2-eval-uncal --report docs/reports/M2-evaluation.md --append-section "Uncalibrated (HAL noise profile)" 21-59-36 21-52-54`
- Shading: **applied on every calibrated run**. Each report.json gives the reason `raw not shaded: gain map applied`, because the provisional store records `rawShadingApplied == false`. If M1's session finds the RAW is already shaded, these outputs over-correct the corners. **Not applied on the uncalibrated runs** (reason `no calibration`). The noise model comes from the calibration at the burst ISO with no clamping on every calibrated run, or from `hal-noise-profile (uncalibrated)` on the uncalibrated runs. No run produced warnings.
- Phone timing: **not measured**. The phone is unplugged, so timing on the phone is deferred to the phone run (M3). All times below are from the host.

## Bursts

| Burst | What it is | ISO, exposure | Frames used |
|---|---|---|---|
| 2026-12-11_21-59-36 | "Night" handheld burst, near-dark scene, about 6 DN above black | 25600, 50 ms | 15 of 15 (30 captured, `--max-frames 15`) |
| 2026-12-11_21-17-27 | Low-light burst, same settings, about 4 DN above black | 25600, 50 ms | 10 of 10 |
| 2026-12-11_21-54-46 | Indoor handheld, `oisConfig: default` | 25600, 4 ms | 15 of 15 |
| 2026-12-11_21-54-55 | Indoor handheld, `oisConfig: oisOnRequested` | 25600, 4 ms | 15 of 15 |
| 2026-12-11_21-52-54 / 53-02 / 53-10 / 53-18 | Flat-field bursts (M0 probe, used to fit the provisional store) | 1600 / 6400 / 12800 / 25600 | 8 of 8 |
| 2026-12-11_21-49-37 | Dark burst, about 0 DN above black (M0 probe, used to fit the store) | 1600, 10 ms | 8 of 8 |

## Calibrated (provisional store)

Calibration: /Users/priyanshu/EdgeCamData/calibration/provisional/0

Gates: flat noise reduction >= 1.5, median residual ratio <= 2.0.

| Burst | Frames | Noise reduction | Ideal sqrt(N) | Median residual | Max p90 residual | Wall (s) | Pipeline (ms) | Peak RSS (MB) | Tracked peak (MB) | Noise gate | Residual gate |
|---|---|---|---|---|---|---|---|---|---|---|---|
| 2026-12-11_21-59-36 | 15 | 3.29 | 3.87 | 0.95 | 1.00 | 6.60 | 4027 | 832 | 479 | n/a (not flat) | meets gate |
| 2026-12-11_21-17-27 | 10 | 3.62 | 3.16 | 0.95 | 1.01 | 5.31 | 2777 | 662 | 479 | n/a (not flat) | meets gate |
| 2026-12-11_21-54-46 | 15 | 3.22 | 3.87 | 1.18 | 2.26 | 6.27 | 4083 | 1031 | 479 | n/a (not flat) | meets gate |
| 2026-12-11_21-54-55 | 15 | 3.17 | 3.87 | 1.18 | 2.42 | 6.40 | 4285 | 1038 | 479 | n/a (not flat) | meets gate |
| 2026-12-11_21-52-54 (flat) | 8 | 2.83 | 2.83 | 0.93 | 0.98 | 4.09 | 2341 | 701 | 479 | meets gate | meets gate |
| 2026-12-11_21-53-02 (flat) | 8 | 2.90 | 2.83 | 0.92 | 0.96 | 4.07 | 2288 | 689 | 479 | meets gate | meets gate |
| 2026-12-11_21-53-10 (flat) | 8 | 2.90 | 2.83 | 0.92 | 0.96 | 4.29 | 2486 | 692 | 479 | meets gate | meets gate |
| 2026-12-11_21-53-18 (flat) | 8 | 2.93 | 2.83 | 0.92 | 0.96 | 4.15 | 2319 | 702 | 479 | meets gate | meets gate |
| 2026-12-11_21-49-37 | 8 | 4.54 | 2.83 | 0.86 | 0.92 | 4.44 | 2320 | 705 | 479 | n/a (not flat) | meets gate |

## Uncalibrated (HAL noise profile)

Calibration: none

Gates: flat noise reduction >= 1.5, median residual ratio <= 2.0.

| Burst | Frames | Noise reduction | Ideal sqrt(N) | Median residual | Max p90 residual | Wall (s) | Pipeline (ms) | Peak RSS (MB) | Tracked peak (MB) | Noise gate | Residual gate |
|---|---|---|---|---|---|---|---|---|---|---|---|
| 2026-12-11_21-59-36 | 15 | 7.85 | 3.87 | 0.51 | 0.54 | 6.24 | 4052 | 1037 | 479 | n/a (not flat) | meets gate |
| 2026-12-11_21-52-54 (flat) | 8 | 4.38 | 2.83 | 0.65 | 0.68 | 4.07 | 2289 | 695 | 479 | meets gate | meets gate |

## Timing and memory (host)

`estimatedPeakBytes` is 583 MB on every run. That is the spec 8 formula, with stage B, the finish, dominant. `trackedPeakBytes` is 479 MB on every run, below the estimate (82 %). Peak RSS is the whole process's maximum resident set size from `/usr/bin/time -l`. It includes untracked Halide temporaries, code and the CLI's own loading.

| Burst | Load | Align | Merge | Finish (linear + tone + output) | Pipeline total (ms) | Wall (s) | Peak RSS (MB) | Tracked / estimate (MB) |
|---|---|---|---|---|---|---|---|---|
| 21-59-36 (15) | 206 | 1840 | 1869 | 132 + 161 + 15 | 4027 | 6.60 | 832 | 479 / 583 |
| 21-17-27 (10) | 130 | 1164 | 1347 | 91 + 153 + 13 | 2777 | 5.31 | 662 | 479 / 583 |
| 21-54-46 (15) | 203 | 1931 | 1855 | 133 + 141 + 15 | 4083 | 6.27 | 1031 | 479 / 583 |
| 21-54-55 (15) | 189 | 1998 | 2014 | 106 + 144 + 14 | 4285 | 6.40 | 1038 | 479 / 583 |
| 21-52-54 (8) | 106 | 924 | 1173 | 88 + 134 + 13 | 2341 | 4.09 | 701 | 479 / 583 |
| 21-53-02 (8) | 102 | 926 | 1117 | 92 + 132 + 13 | 2288 | 4.07 | 689 | 479 / 583 |
| 21-53-10 (8) | 101 | 970 | 1273 | 88 + 134 + 12 | 2486 | 4.29 | 692 | 479 / 583 |
| 21-53-18 (8) | 103 | 939 | 1136 | 93 + 132 + 12 | 2319 | 4.15 | 702 | 479 / 583 |
| 21-49-37 (8) | 114 | 929 | 1144 | 92 + 133 + 14 | 2320 | 4.44 | 705 | 479 / 583 |
| 21-59-36 uncalibrated (15) | 205 | 1859 | 1890 | 105 + 174 + 15 | 4052 | 6.24 | 1037 | 479 / 583 |
| 21-52-54 uncalibrated (8) | 106 | 931 | 1113 | 92 + 131 + 14 | 2289 | 4.07 | 695 | 479 / 583 |

Alignment and merge take about 90 % of the time. Each grows by roughly 120 ms per frame. Peak RSS for the 15-frame bursts ranges from 832 MB to 1038 MB between runs of the same frame count (the night burst took 832 MB calibrated and 1037 MB uncalibrated). The gap is untracked memory: Halide temporaries and the allocator. Spec 8 does not model it. It still fits under the 1.5 GB umbrella on the host, but with only about 0.46 GB to spare.

## Visual check

Each final.png (4080x3056) was resized to 1020 pixels wide for the previews below (JPEG, at most 150 KB each). 100 % crops of the centre, corners and edges were also inspected. None of the outputs is rotated upright: the report lists `orientation` under `ignored`, as the spec intends.

| Preview | What it shows |
|---|---|
| ![](m2/2026-12-11_21-59-36.jpg) 21-59-36 night | **Not a usable photo.** No scene is recognisable. The frame is amplified noise: auto brightness is capped at `maxAutoGain` 8 (`brightnessGain` 8.0) on a signal about 6 DN above black. It has coarse green and magenta chroma noise everywhere and an overall green cast (centre sRGB about 108/124/96). The corners are brighter and pinker than the centre (up to 1.35x in red), because the shading gains multiply the noise and dark offset in the corners. Nothing to judge for sharpness or ghosting. |
| ![](m2/2026-12-11_21-17-27.jpg) 21-17-27 low light | **Not a usable photo.** Same failure as the night burst: gain-capped noise, no scene. The cast is orange-brown (centre about 126/96/49), and the corners differ in colour, with blue up to 2.06x the centre in one corner. |
| ![](m2/2026-12-11_21-54-46.jpg) 21-54-46 handheld, OIS default | A recognisable indoor room. At 100 % the centre is moderately sharp: printed text ("Up") is readable and fabric edges are clean. No doubled edges or ghosts were visible in the inspected crops, even though two thirds of the frames carry flicker bands (see Findings). Luminance and chroma grain is visible in mid-tones and shadows, as expected for ISO 25600 at 4 ms. The left edge and bottom-left corner are clearly noisier than the centre, with magenta and green chroma blotches. This is consistent with the shading gains amplifying noise in the corners. Colours look plausible (white tiles, blue stripes); the walls are pink, probably their real colour. Colour accuracy is not claimed: there was no ColorChecker. No residual vignetting is visible. |
| ![](m2/2026-12-11_21-54-55.jpg) 21-54-55 handheld, OIS on requested | Same scene, framing shifted slightly. Sharpness, noise and corner chroma noise match 21-54-46. No ghosts were seen. |
| ![](m2/2026-12-11_21-52-54.jpg) 21-52-54 flat, ISO 1600 | Uniform, very slightly cool neutral grey (about 200/202/204). The corners are within 1 % of the centre. Clean at 100 %. Uncalibrated, the same burst falls to about 60 % in the corners (see below), so the shading map flattens it, in-sample. |
| ![](m2/2026-12-11_21-53-02.jpg) 21-53-02 flat, ISO 6400 | Uniform grey. The corners are within 1 % of the centre. Faint grain at 100 %. |
| ![](m2/2026-12-11_21-53-10.jpg) 21-53-10 flat, ISO 12800 | Uniform grey. The corners are within 1 % of the centre. Fine grain. |
| ![](m2/2026-12-11_21-53-18.jpg) 21-53-18 flat, ISO 25600 | Uniform grey; the corners are within 2 %. Fine colour grain is visible at 100 %, slightly stronger at the edges. |
| ![](m2/2026-12-11_21-49-37.jpg) 21-49-37 dark | Near black with a faint magenta tint. The corners are 2 to 3.5 times brighter than the centre: the shading gains amplify whatever is left above black. This is not a photo. It shows that the shading gains lift the corners when there is almost no signal, the same artefact seen in the night burst. |
| ![](m2/2026-12-11_21-59-36_uncal.jpg) 21-59-36 uncalibrated | Still no scene. The cast is green, the noise is smoother than in the calibrated run, and the corners are dark (no shading, 0.3 to 0.85 of the centre). |
| ![](m2/2026-12-11_21-52-54_uncal.jpg) 21-52-54 uncalibrated | Strong vignetting (corners about 0.6 of the centre) and a cyan colour cast in the corners. This is exactly what the calibrated shading removes. |

## Acceptance (spec 13 and the real-data thresholds of spec 12)

| Item | Result |
|---|---|
| 1. Unit tests in `host` | `ctest --preset host` passed 162 of 162 in this task (2 skipped because no external store exists, 1 disabled timing test). `host-debug` and the `android-arm64` build were **not re-run in this task**. Task 13 covers them. |
| 2. CLI runs on every pulled burst, calibrated and `--no-calibration`, DNG, PNG and JPEG at 4080x3056 | Partly measured. All 9 evaluated bursts ran calibrated, and 2 of them ran uncalibrated. Each wrote 4080x3056 outputs and a `merged.dng` that the evaluation read in Python. The other 13 pulled bursts were **not run** in this evaluation. |
| 3. The report exists with all four metrics; the 15-frame night burst's peak RSS is under 1.5 GB on the host | **Met.** 832 MB calibrated and 1037 MB uncalibrated. |
| Flat noise reduction above 1.5 (8 frames) | **Met** on all 4 flats: 2.83, 2.90, 2.90 and 2.93 calibrated, and 4.38 uncalibrated. In-sample, see the top of this report. |
| Handheld median residual ratio at most 2 | **Met**: 1.18 (21-54-46) and 1.18 (21-54-55). |
| 4. Calibration, shading decision and shortfalls stated | Stated above and below. No burst falls below a spec 12 threshold. The night and low-light bursts meet every numeric gate but produce no usable image. |

**Verdict:** the numeric M2 acceptance gates that were measured are met on the host, with a provisional calibration. The low-light result is a failure as an image. Phone timing and phone memory are **not measured**. Colour accuracy is **not measured**. M2 is ready for review, not declared finished.

## Findings

1. **Near-dark bursts produce gain-capped noise, a limitation of M2.** 21-59-36 (about 6 DN above black) and 21-17-27 (about 4 DN) are ISO 25600, 50 ms bursts of a near-dark scene. Merging 15 or 10 frames cuts noise by 3.29x and 3.62x, but the signal is so small that auto brightness hits `maxAutoGain` 8. The result shows coloured noise and a colour cast, with no scene visible. The noise and residual numbers pass, so these bursts are the clearest example of why the numeric gates alone do not mean an image is good. Low light is M4 Night mode's job: longer total exposure, more frames, and gain beyond the cap with proper black handling. M2 makes no low-light claim.
2. **Mains flicker in the 4 ms handheld bursts.** At 4 ms and 30 fps under 50 Hz lighting (100 Hz flicker, 3.33 flicker cycles per frame interval), the rolling-shutter banding repeats every 3 frames. Row-band brightness against the reference (frame 1) is 0.26 to 4.0x on frames 0, 2 and 3, but 0.96 to 1.05x on frame 4. The alignment report shows the same period of 3. In both handheld bursts, the frames in phase with the reference have median residuals of 0.96 to 0.97 and mean tile offsets of 8 to 22 px. The other frames have median residuals of 1.17 to 1.23 and mean offsets of 130 to 155 px, because alignment chases the bands. A global phase correlation of 21-54-46 finds the true motion is at most about 32 raw pixels. The merge's shrinkage appears to reject the mismatched frames, since no banding or ghosts are visible. But those frames then contribute little, so the effective frame count is below 15. Capture should use anti-banding exposure times (multiples of 10 ms) or detect flicker (M3/M4).
3. **The OIS comparison is not possible with these bursts.** Both handheld bursts report `oisMode: 1` on every frame: `oisConfig: default` already has OIS on. So 21-54-46 against 21-54-55 compares OIS on (default) with OIS on (requested), not on with off. Their residuals match: a median of 1.18 for both, and a maximum p90 of 2.26 against 2.42. Both p90 values exceed 2, which the flicker frames explain. No difference that OIS could explain was measured. An OIS-off comparison needs a new capture with OIS explicitly off.
4. **Shading gains amplify corner noise at low signal.** The flats come out within 1 to 2 % of the centre in the corners (in-sample). The gains also multiply noise and residual offset, though: the dark burst's corners are 2 to 3.5x the centre, the night burst's corners are up to 1.35x and pinker, and the handheld bursts have visibly noisier, blotchier left and bottom-left corners. The finish could limit the gain at low signal, or apply shading after denoising in the corners (M4 tuning). Whether the gains are right at all depends on M1's `rawShadingApplied` finding.
5. **The HAL noise profile overestimates read noise at ISO 25600.** HAL `NOISE_PROFILE` at ISO 25600 converts to `a` 3.64 and `b` 207 DN², against the provisional fit's `a` 4.3 and `b` 41 DN². At the night burst's signal (about 6 DN) the HAL model's variance is about 3.4 times the measured one. This explains the uncalibrated residual ratio of 0.51, close to sqrt(67 / 229) = 0.54, and the stronger smoothing: noise reduction 7.85 against an ideal sqrt(15) of 3.87. At ISO 1600 the uncalibrated residual of 0.65 is consistent with M1's halRatio of 0.474 (sqrt 0.69). The D12 fallback runs, but it over-smooths dark content.
6. **Noise reduction above sqrt(N) is expected.** Several rows exceed sqrt(N): 21-17-27 at 3.62 against 3.16, 21-49-37 at 4.54 against 2.83, and the flats at up to 2.93 against 2.83. The spatial Wiener step adds smoothing beyond temporal averaging. A figure above sqrt(N) is therefore not evidence of better alignment. On the dark burst 21-49-37 the figure measures read noise only.
7. **Peak RSS varies by about 200 MB between runs of the same frame count** (832 to 1038 MB for 15 frames). Tracked memory stays at 479 MB, below the 583 MB estimate. The untracked part is real and is not modelled. The phone run in M3 must measure it.

## Not measured

Phone timing and memory (the phone is unplugged; deferred to the phone run), colour accuracy (no ColorChecker), `host-debug` and `android-arm64` in this task, the 13 pulled bursts not listed in the brief, and validation of the calibration on bursts outside the provisional fit.
