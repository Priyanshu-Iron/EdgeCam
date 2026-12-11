# M2 evaluation. Calibration is PROVISIONAL: fitted from M0 probe bursts, not from an M1 calibration session

The final store (`$EDGECAM_DATA/calibration/store/0`) does not exist yet, because the user's calibration session (M1 Task 13) is still pending. Every calibrated number below uses `$EDGECAM_DATA/calibration/provisional/0` (`source: m0-probe-bursts`, created 2026-12-11T18:49:27Z, schema 1, regenerated with corner-aligned shading grid points).

The flat and dark bursts evaluated here are among the bursts that store was fitted from, so their noise and shading results are in-sample. They show that the pipeline applies the calibration consistently. They are not independent validation. Regenerate this report once M1 Task 13 has produced `store/0`.

- **Run.** 2026-12-12, final fix wave of M2, after the alignment zero-bias (spec 6.4) and the clip-bias flag in `metrics.py`. Host: Apple silicon Mac, `pipeline/build/host/pipeline-cli` (pipeline 0.2.0), `--max-frames 15`. Every number in this report comes from this run: the `report.json` files under `$EDGECAM_DATA/m2-eval/` and `$EDGECAM_DATA/m2-eval-uncal/` and the tables that `evaluate_pipeline.py` wrote.
- **Commands.** Both exited 0. The tables below are their output, with the calibration path written as `$EDGECAM_DATA`:
  - `python tools/evaluate_pipeline.py --cli pipeline/build/host/pipeline-cli --calibration $EDGECAM_DATA/calibration/provisional/0 --out $EDGECAM_DATA/m2-eval --report <report> <9 bursts>`
  - `python tools/evaluate_pipeline.py --cli pipeline/build/host/pipeline-cli --no-calibration --out $EDGECAM_DATA/m2-eval-uncal --report <report> --append-section "Uncalibrated (HAL noise profile)" 21-59-36 21-52-54`
- **Shading.**
  - **Applied on every calibrated run.** Each `report.json` gives the reason `raw not shaded: gain map applied`, because the provisional store records `rawShadingApplied == false`. If M1's session finds that the RAW is already shaded, these outputs over-correct the corners.
  - **Not applied on the uncalibrated runs** (reason `no calibration`).
- **Noise model.** Calibrated runs take it from the calibration at the burst ISO, with no clamping. Uncalibrated runs use `hal-noise-profile (uncalibrated)`. No run produced warnings.
- **Units.** Alignment offsets (`meanOffsetPx`, `maxOffsetPx` in `report.json`) are lengths in **grey (plane) pixels**. One grey pixel is 2 raw pixels.
- **Phone timing: not measured.** The phone is unplugged, so phone timing is deferred to the phone run (M3). All times below are from the host.
- **Host load.** The host was shared with another agent's builds during this run (1-minute load average 10.7 at the end). Times are therefore about 20 % above the previous run's, in the merge as well as the alignment, although the merge code did not change. Treat them as upper bounds.

## Bursts

| Burst | What it is | ISO, exposure | Frames (`framesUsed` of `framesAvailable`) |
|---|---|---|---|
| 2026-12-11_21-59-36 | "Night" handheld burst, near-dark scene, about 6 DN above black | 25600, 50 ms | 15 of 30 (`--max-frames 15`) |
| 2026-12-11_21-17-27 | Low-light burst, same settings, about 4 DN above black | 25600, 50 ms | 10 of 10 |
| 2026-12-11_21-54-46 | Indoor handheld, `oisConfig: default` | 25600, 4 ms | 15 of 30 |
| 2026-12-11_21-54-55 | Indoor handheld, `oisConfig: oisOnRequested` | 25600, 4 ms | 15 of 29 |
| 2026-12-11_21-52-54 / 53-02 / 53-10 / 53-18 | Flat-field bursts (M0 probe, used to fit the provisional store) | 1600 / 6400 / 12800 / 25600 | 8 of 8 |
| 2026-12-11_21-49-37 | Dark burst, about 0 DN above black (M0 probe, used to fit the store) | 1600, 10 ms | 8 of 8 |

## Calibrated (provisional store)

Calibration: $EDGECAM_DATA/calibration/provisional/0

Gates: flat noise reduction >= 1.5, median residual ratio <= 2.0.

| Burst | Frames | Noise reduction | Ideal sqrt(N) | Median residual | Max p90 residual | Wall (s) | Pipeline (ms) | Peak RSS (MB) | Tracked peak (MB) | Noise gate | Residual gate |
|---|---|---|---|---|---|---|---|---|---|---|---|
| 2026-12-11_21-59-36 | 15 | 2.96 (clip-biased: 17 % of merged samples at black) | 3.87 | 1.01 | 1.08 | 8.36 | 4872 | 1020 | 479 | n/a (not flat) | meets gate |
| 2026-12-11_21-17-27 | 10 | 3.22 (clip-biased: 29 % of merged samples at black) | 3.16 | 1.01 | 1.07 | 6.64 | 3392 | 713 | 479 | n/a (not flat) | meets gate |
| 2026-12-11_21-54-46 | 15 | 3.05 (clip-biased: 14 % of merged samples at black) | 3.87 | 1.18 | 2.18 | 7.55 | 4990 | 981 | 479 | n/a (not flat) | meets gate |
| 2026-12-11_21-54-55 | 15 | 3.04 (clip-biased: 17 % of merged samples at black) | 3.87 | 1.18 | 2.34 | 7.36 | 5028 | 1001 | 479 | n/a (not flat) | meets gate |
| 2026-12-11_21-52-54 (flat) | 8 | 2.61 | 2.83 | 1.00 | 1.06 | 4.59 | 2742 | 679 | 479 | meets gate | meets gate |
| 2026-12-11_21-53-02 (flat) | 8 | 2.82 | 2.83 | 0.99 | 1.05 | 4.80 | 2901 | 669 | 479 | meets gate | meets gate |
| 2026-12-11_21-53-10 (flat) | 8 | 2.85 | 2.83 | 0.99 | 1.05 | 4.97 | 2866 | 658 | 479 | meets gate | meets gate |
| 2026-12-11_21-53-18 (flat) | 8 | 2.87 | 2.83 | 0.99 | 1.05 | 5.78 | 3194 | 673 | 479 | meets gate | meets gate |
| 2026-12-11_21-49-37 | 8 | 4.38 (clip-biased: 44 % of merged samples at black) | 2.83 | 0.92 | 1.01 | 7.14 | 4101 | 677 | 479 | n/a (not flat) | meets gate |

## Uncalibrated (HAL noise profile)

Calibration: none

Gates: flat noise reduction >= 1.5, median residual ratio <= 2.0.

| Burst | Frames | Noise reduction | Ideal sqrt(N) | Median residual | Max p90 residual | Wall (s) | Pipeline (ms) | Peak RSS (MB) | Tracked peak (MB) | Noise gate | Residual gate |
|---|---|---|---|---|---|---|---|---|---|---|---|
| 2026-12-11_21-59-36 | 15 | 4.98 (clip-biased: 5 % of merged samples at black) | 3.87 | 0.54 | 0.59 | 9.34 | 6038 | 970 | 479 | n/a (not flat) | meets gate |
| 2026-12-11_21-52-54 (flat) | 8 | 3.68 | 2.83 | 0.69 | 0.74 | 5.42 | 3215 | 676 | 479 | meets gate | meets gate |

"clip-biased" means that more than 1 % of the merged samples in the measured patches sit at black. The merged DNG clamps negative values at black (spec 6.7) and the reference plane does not, so the high-pass sigma ratio is biased high there (Finding 6). A clip-biased flat would get no noise gate verdict ("n/a (clip-biased)"). No flat is clip-biased.

## Timing and memory (host)

- `estimatedPeakBytes` is 583 MB on every run. That is the spec 8 formula, with stage B (the finish) dominant.
- `trackedPeakBytes` is 479 MB on every run, below the estimate (82 %).
- Peak RSS is the whole process's maximum resident set size, from `/usr/bin/time -l`. It includes untracked Halide temporaries, code and the CLI's own loading.

| Burst | Load | Align | Merge | Finish (linear + tone + output) | Pipeline total (ms) | Wall (s) | Peak RSS (MB) | Tracked / estimate (MB) |
|---|---|---|---|---|---|---|---|---|
| 21-59-36 (15) | 457 | 2274 | 2240 | 128 + 168 + 17 | 4872 | 8.36 | 1020 | 479 / 583 |
| 21-17-27 (10) | 148 | 1533 | 1562 | 111 + 156 + 19 | 3392 | 6.64 | 713 | 479 / 583 |
| 21-54-46 (15) | 392 | 2451 | 2187 | 127 + 145 + 18 | 4990 | 7.55 | 981 | 479 / 583 |
| 21-54-55 (15) | 243 | 2433 | 2266 | 137 + 159 + 17 | 5028 | 7.36 | 1001 | 479 / 583 |
| 21-52-54 (8) | 106 | 1186 | 1267 | 106 + 156 + 18 | 2742 | 4.59 | 679 | 479 / 583 |
| 21-53-02 (8) | 148 | 1244 | 1340 | 106 + 153 + 15 | 2901 | 4.80 | 669 | 479 / 583 |
| 21-53-10 (8) | 107 | 1242 | 1337 | 103 + 160 + 17 | 2866 | 4.97 | 658 | 479 / 583 |
| 21-53-18 (8) | 157 | 1438 | 1413 | 114 + 199 + 16 | 3194 | 5.78 | 673 | 479 / 583 |
| 21-49-37 (8) | 137 | 1770 | 1936 | 134 + 230 + 19 | 4101 | 7.14 | 677 | 479 / 583 |
| 21-59-36 uncalibrated (15) | 379 | 3067 | 2602 | 128 + 209 + 17 | 6038 | 9.34 | 970 | 479 / 583 |
| 21-52-54 uncalibrated (8) | 127 | 1352 | 1511 | 139 + 186 + 17 | 3215 | 5.42 | 676 | 479 / 583 |

**Time.**
- Alignment and merge take about 90 % of the pipeline time.
- From the 8-frame flat 21-52-54 to the 15-frame night burst 21-59-36, the alignment grows by about 155 ms and the merge by about 139 ms per added frame. That is (2274 - 1186) / 7 and (2240 - 1267) / 7, under the host load noted at the top.

**Memory.**
- Peak RSS is 970 to 1020 MB for the 15-frame bursts and 658 to 713 MB for the 8- and 10-frame bursts.
- Peak RSS minus the tracked peak is therefore 179 to 541 MB untracked. The 15-frame bursts sit at the top of that range, above the 0.3 GiB (322 MB) margin of spec D13.
- The spec 14 risk ("untracked memory") carries this to M3, which must measure it on the phone and attribute it.
- The worst run, 1020 MB, still fits under the 1.5 GB umbrella on the host, with about 0.48 GB to spare.

## Visual check

**How the previews were made.** Each final.png (4080x3056) of the previous run was resized to 1020 pixels wide for the previews below (JPEG, at most 150 KB each). 100 % crops of the centre, corners and edges were also inspected.

**Why they were not regenerated.** The previews are not regenerated in this run, because the new outputs show no visible change. Old and new were compared side by side at preview size for 21-59-36, 21-17-27, 21-54-46 and the uncalibrated 21-59-36. Only the noise realisation differs.

**Where the numbers come from.** The colour and corner figures below are measured on this run's final.png. A corner value is the mean over a box of 1/10 of each side at that corner, divided by the mean over a box of the same size at the centre.

None of the outputs is rotated upright: the report lists `orientation` under `ignored`, as the spec intends.

| Preview | What it shows |
|---|---|
| ![](m2/2026-12-11_21-59-36.jpg) 21-59-36 night | **Not a usable photo.** No scene is recognisable. The frame is amplified noise: auto brightness is capped at `maxAutoGain` 8 (`brightnessGain` 8.0) on a signal about 6 DN above black. Coarse green and magenta chroma noise covers the whole frame, and there is an overall green cast (centre sRGB 107/123/94). One corner is brighter and pinker than the centre (up to 1.33x in red), because the shading gains multiply the noise and the dark offset there. There is nothing to judge for sharpness or ghosting. |
| ![](m2/2026-12-11_21-17-27.jpg) 21-17-27 low light | **Not a usable photo.** Same failure as the night burst: gain-capped noise, no scene. The cast is orange-brown (centre 125/95/52). The corners differ in colour, with blue up to 1.90x the centre in one corner. |
| ![](m2/2026-12-11_21-54-46.jpg) 21-54-46 handheld, OIS default | A recognisable indoor room. **Sharpness:** at 100 % the centre is moderately sharp; printed text ("Up") is readable and fabric edges are clean. **Ghosts:** none visible in the inspected crops, although two thirds of the frames carry flicker bands (Finding 2). **Noise:** luminance and chroma grain shows in mid-tones and shadows, as expected for ISO 25600 at 4 ms. The left edge and bottom-left corner are clearly noisier than the centre, with magenta and green chroma blotches, consistent with the shading gains amplifying noise in the corners. **Colour:** plausible (white tiles, blue stripes); the walls are pink, probably their real colour. Colour accuracy is not claimed, because there was no ColorChecker. No residual vignetting is visible. |
| ![](m2/2026-12-11_21-54-55.jpg) 21-54-55 handheld, OIS on requested | Same scene, framing shifted slightly. Sharpness, noise and corner chroma noise match 21-54-46. No ghosts were seen. |
| ![](m2/2026-12-11_21-52-54.jpg) 21-52-54 flat, ISO 1600 | Uniform, very slightly cool neutral grey (200/202/204). The corners are within 1 % of the centre. Clean at 100 %. Uncalibrated, the same burst falls to about 64 % in the corners (see below), so the shading map flattens it, in-sample. |
| ![](m2/2026-12-11_21-53-02.jpg) 21-53-02 flat, ISO 6400 | Uniform grey. The corners are within 1 % of the centre. Faint grain at 100 %. |
| ![](m2/2026-12-11_21-53-10.jpg) 21-53-10 flat, ISO 12800 | Uniform grey. The corners are within 1 % of the centre. Fine grain. |
| ![](m2/2026-12-11_21-53-18.jpg) 21-53-18 flat, ISO 25600 | Uniform grey; the corners are within 2 % of the centre. Fine colour grain is visible at 100 %, slightly stronger at the edges. |
| ![](m2/2026-12-11_21-49-37.jpg) 21-49-37 dark | Near black with a faint magenta tint. The corners are 2.2 to 3.2 times brighter than the centre: the shading gains amplify whatever is left above black. This is not a photo. It shows that the shading gains lift the corners when there is almost no signal, the same artefact as in the night burst. |
| ![](m2/2026-12-11_21-59-36_uncal.jpg) 21-59-36 uncalibrated | Still no scene. The cast is green, the noise is smoother than in the calibrated run, and the corners are dark (no shading, 0.36 to 0.86 of the centre per channel). |
| ![](m2/2026-12-11_21-52-54_uncal.jpg) 21-52-54 uncalibrated | Strong vignetting (corners about 0.64 of the centre) and a cyan cast in the corners. This is exactly what the calibrated shading removes. |

## Acceptance (spec 13 and the real-data thresholds of spec 12)

| Item | Result |
|---|---|
| 1. Unit tests in `host` and `host-debug`; the `android-arm64` preset builds | All three were run in the final fix wave: `ctest --preset host` passed 170 of 170, `ctest --preset host-debug` passed 170 of 170 with no sanitizer reports, and `cmake --build --preset android-arm64` succeeded. In both presets, 2 tests were skipped because no external store exists, and 1 timing test is disabled. The run on the phone is deferred: the phone is unplugged. |
| 2. CLI runs on every pulled burst, calibrated and `--no-calibration`, DNG, PNG and JPEG at 4080x3056 | **Partly measured.** All 9 evaluated bursts ran calibrated, and 2 of them also ran uncalibrated. Each wrote 4080x3056 outputs and a `merged.dng` that the evaluation read in Python. The other 13 pulled bursts were **not run** in this evaluation. |
| 3. The report exists with all four metrics; the 15-frame night burst's peak RSS is under 1.5 GB on the host | **Met.** 1020 MB calibrated and 970 MB uncalibrated. |
| Flat noise reduction above 1.5 (8 frames) | **Met** on all 4 flats: 2.61, 2.82, 2.85 and 2.87 calibrated, and 3.68 uncalibrated. These are in-sample (see the top of this report). |
| Handheld median residual ratio at most 2 | **Met**: 1.18 for 21-54-46 and 1.18 for 21-54-55. |
| 4. Calibration, shading decision and shortfalls stated | Stated above and below. No burst falls below a spec 12 threshold. The night and low-light bursts meet every numeric gate but produce no usable image. Their noise-reduction figures, and those of the dark and handheld bursts, are biased high by clipping at black (Finding 6). |

**Verdict.**
- **Met:** the numeric M2 acceptance gates that were measured are met on the host, with a provisional calibration.
- **Failed as an image:** the low-light result.
- **Not measured:** phone timing, phone memory, and colour accuracy.
- M2 is ready for review, not declared finished.

## Findings

1. **Near-dark bursts produce gain-capped noise, a limitation of M2.**
   - 21-59-36 (about 6 DN above black) and 21-17-27 (about 4 DN) are ISO 25600, 50 ms bursts of a near-dark scene.
   - The signal is so small that auto brightness hits `maxAutoGain` 8. The result shows coloured noise and a colour cast, with no scene visible.
   - Their noise and residual numbers pass, so these bursts are the clearest example that the numeric gates alone do not make an image good. Their noise-reduction figures are also clip-biased (Finding 6).
   - Low light is M4 Night mode's job: longer total exposure, more frames, and gain beyond the cap with proper black handling. M2 makes no low-light claim.
2. **Mains flicker in the 4 ms handheld bursts, and alignment saturation.**
   - **Banding.** At 4 ms and 30 fps under 50 Hz lighting (100 Hz flicker, 3.33 flicker cycles per frame interval), the rolling-shutter banding repeats every 3 frames. Measured on the raw frames of 21-54-46 (burst data, unchanged since the previous evaluation), row-band brightness against the reference (frame 1) is 0.26 to 4.0x on frames 0, 2 and 3, and 0.96 to 1.05x on frame 4.
   - **Alignment report.** It shows the same period of 3. In each handheld burst, the 4 frames in phase with the reference have median residuals of 1.01 to 1.02 and mean tile offsets of 1.5 to 13 grey px. The other 10 frames have median residuals of 1.16 to 1.22 and mean offsets of 105 to 131 grey px, because alignment chases the bands.
   - **Saturation evidence.** All 10 out-of-phase frames of each burst report `maxOffsetPx` 240.4, which is the length of (170, 170). The search reaches at most 4 x 32 + 4 x 8 + 4 x 2 + 2 = 170 grey px per axis (±340 raw), so those tiles sit at the search limit on both axes. A global phase correlation of 21-54-46's raw frames (previous evaluation) finds the true motion is at most about 32 raw pixels (16 grey px).
   - **Effect on the merge.** The shrinkage appears to reject the mismatched frames, since no banding or ghosts are visible. Those frames then contribute little, so the effective frame count is below 15.
   - **Fix.** Capture should use anti-banding exposure times (multiples of 10 ms) or detect flicker (M3/M4). The zero-bias does not help these frames, because chasing the bands genuinely lowers the distance.
3. **The OIS comparison is not possible with these bursts.**
   - Both handheld bursts report `oisMode: 1` on every frame: `oisConfig: default` already has OIS on. So 21-54-46 against 21-54-55 compares OIS on (default) with OIS on (requested), not on with off.
   - Their residuals match: a median of 1.18 for both, and a maximum p90 of 2.18 against 2.34. Both p90 values exceed 2, which the flicker frames explain.
   - No difference that OIS could explain was measured. An OIS-off comparison needs a new capture with OIS explicitly off.
4. **Shading gains amplify corner noise at low signal.**
   - The flats come out within 1 to 2 % of the centre in the corners (in-sample).
   - The gains also multiply noise and residual offset: the dark burst's corners are 2.2 to 3.2x the centre, one night-burst corner is up to 1.33x in red and pinker, and the handheld bursts have visibly noisier, blotchier left and bottom-left corners.
   - The finish could limit the gain at low signal, or apply shading after denoising in the corners (M4 tuning). Whether the gains are right at all depends on M1's `rawShadingApplied` finding.
5. **The HAL noise profile overestimates read noise at ISO 25600.**
   - HAL `NOISE_PROFILE` at ISO 25600 converts to `a` 3.64 and `b` 207 DN², against the provisional fit's `a` 4.3 and `b` 41 DN². At the night burst's signal (about 6 DN), the HAL model's variance is about 3.4 times the measured one.
   - This matches the uncalibrated residual ratio of 0.54, which equals sqrt(67 / 229) = 0.54. The uncalibrated noise reduction of 4.98 against an ideal sqrt(15) of 3.87 is the stronger smoothing that the inflated noise model buys, plus 5 % clipping.
   - At ISO 1600 the uncalibrated residual of 0.69 equals the square root of M1's halRatio of 0.474.
   - The D12 fallback runs, but it over-smooths dark content.
6. **Noise reduction on near-black bursts is biased high by clipping at black, not by the spatial step.** This corrects the previous version of this finding.
   - **Mechanism.** The merged DNG clamps negative DN above black to 0, as spec 6.7 requires. The reference plane that `metrics.py` compares against is not clamped. Where the signal is near black, a large share of the merged samples is clipped, which cuts their high-pass sigma and inflates the ratio.
   - **Shares clipped.** In the measured patches, 44 % of the merged samples are at black on the dark burst 21-49-37, 29 % on 21-17-27, 17 % on the night burst, and 14 % and 17 % on the handheld bursts. Their flattest patches are the dark ones. Uncalibrated, 5 % are at black on the night burst.
   - **The spatial step is not the cause.** A run of the same CLI with `{"merge": {"spatialStrength": 0}}` (output in scratch, not committed) still gives 3.47 on the dark burst, against sqrt(8) = 2.83, with 46 % clipped. The flats in the same run give only 2.05 (21-52-54) and 2.19 (21-53-18). The spatial step does add smoothing (2.05 → 2.61 on 21-52-54), but the excess on near-black bursts is clipping.
   - **Flats are unaffected.** Their signal is high and no sample is clipped. They now come out at 2.61 to 2.87 against sqrt(8) = 2.83. A plain mean of the same 8 static frames reaches only 2.48 to 2.77 over the same central 512x512, because each flat holds 2.4 to 3.2 DN of fixed-pattern noise that is identical in every frame (measured from frame differences). With zero offsets the merge cannot average it away.
   - **Why the earlier figures were higher.** Before the zero-bias, the flats gave 2.83 to 2.93, partly because the wandering offsets averaged the fixed pattern spatially.
   - **Rows and gate.** `metrics.py` now marks every row with more than 1 % of merged samples at black as clip-biased, and does not apply the flat gate to such a row.
   - **Recorded for M4.** A linear DNG with BlackLevel 0 loses the negative half of the noise floor. Low light will want a pedestal (spec 14).
7. **Alignment zero-bias (spec 6.4, final fix wave).** Tiles with nothing better than zero now keep zero offsets, as spec 11 requires:
   - **Flats (calibrated).** Mean offsets fell from 8.5 to 20 grey px to 0.4 to 1.7. Median residuals rose from 0.92 to 0.93 up to 0.99 to 1.00, the unbiased value for a static scene.
   - **Night burst.** Mean offsets fell from 52 to 84 grey px to 2.7 to 5.2. The median residual is 1.01.
   - **Dark burst.** Mean offsets fell from 4.4 to 5.3 grey px to 1.1 to 1.4.
   - **Uncalibrated runs.** Mean offsets are 0.00 to 0.03 grey px.
   - **Remaining wanderers.** A few tiles of the calibrated flats still move (`maxOffsetPx` up to 59). The 1.7 grey px mean on 21-53-18 suggests a few percent of the tiles, so the 0.15 threshold may want a retune on real data.
8. **Peak RSS varies between runs and is not modelled.** Peak RSS for 15 frames was 970 to 1020 MB in this run, and 832 to 1038 MB in the previous one. Tracked memory stays at 479 MB, below the 583 MB estimate. The untracked part, up to 541 MB in this run, is above D13's 0.3 GiB margin. The phone run in M3 must measure it and attribute it (spec 14).

## Not measured

- Phone timing and memory: the phone is unplugged, so they are deferred to the phone run.
- Colour accuracy: there was no ColorChecker.
- The 13 pulled bursts not listed in the brief.
- Validation of the calibration on bursts outside the provisional fit.
