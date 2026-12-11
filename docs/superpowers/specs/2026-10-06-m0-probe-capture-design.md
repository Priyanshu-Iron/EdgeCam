# M0: capability probe and RAW burst capture

**Date:** 2026-10-06
**Status:** Proposed, awaiting review
**Parent:** `2026-10-06-edgecam-architecture-design.md`

## 1. Goal

Produce an app that (a) records what the Edge 70's cameras advertise, (b) measures what they actually do, and (c) captures RAW bursts to DNG with full metadata. The outputs are a device profile on the phone, burst folders on the PC, and the M0 report.

Not in M0: any pipeline or native code, the photon transfer curve fit (M1), the infinity-focus sweep (M6), the final camera UI (M3), a foreground service (M3), gallery integration (M3).

## 2. Modules and files

Three Gradle modules. `core` has no Android dependency, so its tests run on the PC.

| Module | File | Responsibility |
|---|---|---|
| `core` | `BurstManifest.kt` | `burst.json` schema and serialisation |
| `core` | `DeviceProfile.kt` | Profile schema, verdict type, override merge |
| `core` | `FramePairing.kt` | Pair RAW frames with capture results by sensor timestamp |
| `core` | `Raw10Unpacker.kt` | RAW10 packed bytes to 16-bit samples |
| `core` | `RawStats.kt` | Patch mean, temporal variance, neighbour correlation, histogram gaps, robust sigma |
| `core` | `verdicts/*.kt` | One verdict rule per active test (section 4) |
| `core` | `ProbeRunner.kt` | Run active tests one at a time with timeouts, resume and thermal pause; save each verdict |
| `core` | `ProfileStore.kt`, `BurstStore.kt` | Read and write the profile, burst folders, shading maps and `burst.json`; free-space check |
| `camera` | `CharacteristicsDumper.kt` | Layer 1: dump every key for every camera ID |
| `camera` | `VendorTags.kt` | Look up vendor keys by name; typed get and set |
| `camera` | `CameraSessionController.kt` | Open, configure, repeat, capture, close; error mapping |
| `camera` | `BurstCapturer.kt` | The capture sequence in section 5 |
| `camera` | `GyroRecorder.kt` | Gyro samples at the fastest rate into a ring buffer |
| `camera` | `ThermalMonitor.kt` | Poll every readable temperature source once a second |
| `camera` | `DngWriter.kt` | Write DNGs |
| `camera` | `probe/tests/*.kt` | The active tests themselves |
| `app` | `ProbeScreen.kt`, `CaptureScreen.kt`, `MainActivity.kt` | Developer screens |
| `tools` | `validate_burst.py`, `isp_check.py`, `ois_check.py`, `fullres_check.py`, `exif_baseline.py`, `m0_report.py` | PC cross-checks and the report |
| `tools` | `env.ps1`, `pull.ps1` | Per-session paths; pull bursts and profile over adb |

Library versions (Android Gradle Plugin, Kotlin, Compose) are the latest stable at implementation time, pinned in a version catalog.

Permissions: `CAMERA` and `HIGH_SAMPLING_RATE_SENSORS`. Storage is app-private, so no storage permission is needed.

## 3. Probe layer 1: advertised values

For each ID from `CameraManager.getCameraIdList()`, and each physical ID if a logical camera is ever reported:

- Read every key from `CameraCharacteristics.getKeys()`, vendor keys included, plus the available request, result and session key lists.
- Derive and show a summary: hardware level, capabilities, RAW formats and sizes, bit depth, exposure and ISO ranges, max analog sensitivity, RAW min frame duration, black level, shading map size, colour matrices, focus calibration, OIS modes, JPEG_R sizes, maximum-resolution keys, and the vendor keys for exposure range, quad CFA, in-sensor HDR and dual gain.
- Write everything to the device profile under `cameras.<id>.advertised`.

`SENSOR_NOISE_PROFILE` is a per-frame result, not a static value, so it is recorded from the active tests and bursts.

## 4. Probe layer 2: active tests

All tests run on the main camera. The ultrawide gets the long exposure and burst rate tests only. Each test has a timeout, writes its verdict as soon as it finishes, and stores the numbers it measured.

Unless stated, "the patch" is the central 512x512 pixels, split into its four CFA colour planes, and signal means the patch mean minus the reported black level. The thresholds below are starting values; every verdict stores the measured numbers so a threshold can be revisited without re-shooting.

### 4.1 Long exposure

Setup: phone resting, pointed at a dim, static wall.

Procedure: the ladder starts at twice the longest advertised exposure and doubles up to the vendor key's maximum (on this phone 0.5, 1, 2, 4, 8, 16 and 32 s). For each step, pick an ISO that puts a frame at half the step's exposure near 100 DN of signal, then capture one reference frame at half the exposure and two frames at the full exposure, all at that ISO. Comparing each step with its half-length neighbour keeps both signals well above the black level and below clipping across the seven-stop ladder. A step whose frames pass 80% of white level is `inconclusive` ("scene too bright"); one whose reference is under 16 DN is `inconclusive` ("scene too dark"). A configuration's ladder stops at its first step that does not work, and later configurations are skipped once one reaches the top.

Run the whole ladder for each configuration:

| Configuration | Request settings |
|---|---|
| A | Standard keys only: `SENSOR_EXPOSURE_TIME`, `SENSOR_FRAME_DURATION` |
| B | A plus `is_motcamera2 = 1` |
| C | A plus Qualcomm `iso_exp_priority` set to exposure-time priority with the target time |
| D | B and C together |

A step `works` when all three hold:

1. Reported `SENSOR_EXPOSURE_TIME` is within 5% of the request.
2. The gap between the two frames' start timestamps is at least 95% of the request.
3. The signal is within 15% of twice the half-exposure reference signal, and every shorter step worked.

Rule 3 is the deciding one, because metadata can report a value the sensor did not use.

Profile fields: per configuration, the per-step results and `maxWorkingExposureNs`; overall, the longest working exposure and the simplest configuration that reaches it.

`current_mode`, `night_request` and `process_in_app` are logged but not set, because their meanings are unknown. If A to D all stop at 0.25 s, I report that and ask before trying them.

**Amendment, 2026-10-06 (after the first on-phone run).** A to D all failed at the first 0.5 s step: the phone reported the requested exposure but frames arrived 197 ms or 393 ms apart and the signal rose only about 1.57x, so the real exposure was near 0.39 s. The user then chose to observe what the stock camera sends. With the stock camera shooting 16 s and 32 s in Pro mode, `dumpsys media.camera` showed its capture request (saved under `docs/device-dumps/2026-10-06-stock-pro-*.txt`): auto-exposure mode stays ON, the standard exposure key is left at a preview value, and the manual values travel in Motorola tags. A fifth configuration is therefore tested:

| Configuration | Request settings |
|---|---|
| E | `CONTROL_AE_MODE_ON`, capture intent STILL_CAPTURE, `com.lenovo.moto.clientapp.is_motcamera2 = 1`, `com.lenovo.moto.clientapp.current_mode = 4`, `com.lenovo.moto.clientapp.is_pro_mode = 1`, `com.lenovo.moto.control.exp_pri = <exposure ns>`, `com.lenovo.moto.control.iso_pri = <ISO>` |

Only these tags, with these observed values, are added to the permitted set. `night_request`, `process_in_app` and every other vendor tag stay unset. The same three checks decide whether a step works; because the standard exposure key is not used in E, check 1 compares the request with the reported exposure only when the result reports one consistent with the request, and otherwise relies on checks 2 and 3, recording what the metadata said.

### 4.2 Full-resolution RAW

Attempts, in order:

1. The standard maximum-resolution route: sizes from the maximum-resolution stream configuration key, with `SENSOR_PIXEL_MODE` set to maximum resolution.
2. A plain session with an 8192x6144 RAW16 reader, then RAW10.
3. Attempt 2 with `is_motcamera2 = 1`.

`streamWorks` is `works` if a session configures and a frame of the requested size arrives within 10 s; otherwise `does_not_work` with the error code.

If a stream works, the test saves two full-resolution frames and two binned frames of the same scene, and `fullres_check.py` decides on the PC whether the detail is real. It first reports whether the mosaic is standard Bayer or quad-Bayer. For Bayer it works on one green plane and measures the spectral power shared by the two frames in the upper half of the frequency range; using two frames cancels noise, which would otherwise count as detail. The verdict is `works` if that shared power is more than twice the same measure for the binned frames upscaled 2x. For quad-Bayer it checks that differences between same-colour neighbours repeat across the two frames. The result reaches the profile as test `fullResRawDetail` through the override file.

### 4.3 In-sensor HDR and dual gain

Setup: same dim wall, fixed manual exposure and ISO.

Capture a baseline, then one session for each of `EnableSHDR = 1`, `inSensorSHDRMode = 1`, `EnableHDRDCGMode = 1`, and `numHDRexposure = 2` with `EnableSHDR = 1`.

A key `works` if the session configures and at least one of these changes against the baseline: patch mean or temporal variance by more than 10%, the dynamic white level, or a vendor result tag reporting an HDR mode. A session that configures with no change is `does_not_work` ("no effect"). A session that fails is `does_not_work` with the error code.

### 4.4 RAW burst rate

Capture 30 frames at 1/100 s with the minimum frame duration, in four configurations: RAW16 alone, RAW16 with a preview stream, RAW10 alone, RAW10 with a preview stream.

Record the achieved rate (from the median frame interval) and the dropped frames (intervals over 1.5 times the median). A configuration `works` at 30 fps if the rate is at least 28 fps with no drops.

The default capture format follows from this: RAW16 if RAW16 with preview works; otherwise RAW10 if that works; otherwise RAW16 at its measured rate, with the rate recorded.

### 4.5 ISP processing in RAW

ISOs: 100, 400, 1600, 6400, 12800, 25600, limited to the advertised range. HAL noise reduction, edge enhancement and hot pixel correction are off.

- Dark set: lens covered in a dark room, 8 frames per ISO at 1/100 s. If the dark frames show more than 19 DN of signal (2% of the range), the lens was not covered and the verdict is `inconclusive`.
- Flat set: white screen behind two sheets of paper, 8 frames per ISO, exposure chosen so the patch mean is 30 to 50% of the range. If the shortest exposure still exceeds 50% at a high ISO, the app asks for the screen to be dimmed or more paper added; an ISO that cannot reach the range is marked `inconclusive`.

Measured per ISO and colour plane:

| Measure | Method | Reading |
|---|---|---|
| Noise against the profile | Temporal variance over the 8 frames, divided by the variance the frame's `SENSOR_NOISE_PROFILE` predicts at that signal | Below 0.7 suggests denoising |
| Neighbour correlation | Correlation between a two-frame difference image and itself shifted one pixel within the colour plane, horizontally and vertically | Above +0.05 suggests denoising; below -0.05 suggests sharpening |
| Digital gain | Share of empty histogram bins between the 1st and 99th percentile of the dark set | Above 20% means digital gain; the lowest such ISO is recorded as the measured analog limit |
| Black level | Dark-set mean against the reported and dynamic black levels; whether the histogram is cut off below black | Offset and clipping recorded |
| Shading applied | Corner-to-centre signal ratio in the flat set, against the reported shading map | At or above 0.9 confirms shading is already applied |

Verdict `rawIsClean` is `works` if no ISO shows denoising, sharpening or unexpected clipping; otherwise `does_not_work`, listing which ISOs and which effect. Digital gain is recorded but does not change the verdict. Both sets are saved as bursts, so the PC cross-check and M1's noise fit can reuse them.

### 4.6 Hot pixel handling

Lens covered, ISO 1600, the longest exposure found in 4.1. Capture 8 frames with hot pixel mode off and 8 with it on high quality.

Count pixels whose temporal median exceeds their colour plane's median by more than 8 robust sigma.

- "HAL corrects only when asked" if the off count is at least 20 and at least twice the on count.
- "No difference" if the counts are within 20% of each other and at least 20.
- `inconclusive` in every other case, including both counts under 20.

### 4.7 OIS

Setup: handheld, aimed at a textured target at least 2 m away, in good light. Video stabilisation off.

Capture three 30-frame RAW bursts at 30 fps with a short exposure, with the gyro logged, in each configuration: the default request, and a request for OIS mode "on" even though it is not advertised.

`ois_check.py` measures the frame-to-frame image shift by phase correlation and compares it with the shift the gyro predicts from the focal length in pixels. It fits measured shift against predicted shift and reports the slope:

- at or above 0.8: `does_not_work` (the image follows the hand; no stabilisation)
- below 0.6: `works` (the lens is compensating)
- otherwise `inconclusive`

The result reaches the profile through the override file.

**Amendment, 2026-12-11 (approved by the user).** The slope-only rule above is replaced. Measured shift is computed over frame gaps of 1, 3 and 5 frames (pooled) so slow hand motion still clears the floor; pairs whose phase-correlation estimate is degenerate or whose peak sharpness is below 10 are dropped and counted (`rejectedPairs`). Evidence carries slope, rSquared, predictedRmsPx, measuredRmsPx, rmsRatio (measured RMS / predicted RMS over the same pairs), pairs, rejectedPairs and per-gap numbers. Verdict, in order:

- predicted RMS below 2 px: `inconclusive` ("hand motion too small")
- fewer than 20 usable pairs: `inconclusive` ("too few usable frame pairs")
- rmsRatio below 0.4: `works` (the lens removes most of the hand motion)
- r-squared at least 0.5 and slope at least 0.8: `does_not_work`
- otherwise `inconclusive` ("slope between thresholds" if r-squared is at least 0.5, else "image shift does not track the gyro")

Why: r-squared cannot be high when OIS works. The measured shift is then mostly estimator noise and residual translation, so a well-stabilised lens produced r-squared near 0.07 on the phone and read as undecided under the old rule. The ratio of RMS shifts needs no correlation with the gyro. The default-versus-OIS-on-request contrast is kept as supporting evidence.

### 4.8 Temperature access

Try each source and record whether it returns a value: `PowerManager` thermal status and thermal headroom, the battery temperature broadcast, `HardwarePropertiesManager`, the `/sys/class/thermal` files, and any temperature among the vendor result tags. Sources that work are logged once a second through every other test.

### 4.9 Clock check

Confirm that camera sensor timestamps and gyro timestamps are on the same clock by comparing both with `elapsedRealtimeNanos` at arrival. `works` if both are within 1 s of it.

### Verdicts computed on the PC

Sections 4.2 (detail) and 4.7 need image analysis that is not worth writing twice. `tools` writes `profile_overrides.json`, stamped with the build fingerprint of the profile it was computed from; `pull.ps1` pushes it to the app's files folder; the profile loader merges it and marks those verdicts with their source. Overrides with a different fingerprint are ignored. All other verdicts are computed on the phone and recomputed on the PC as a cross-check.

## 5. Burst capture

Capture screen controls: preview, camera picker (main or ultrawide), auto or manual ISO and exposure, frame count 1 to 30, capture button.

Sequence:

1. Run a repeating preview request until auto-exposure, white balance and focus report converged, then lock all three.
2. Build manual requests from the locked values, so every frame is identical. In manual mode, use the entered values.
3. Set noise reduction, edge enhancement and hot pixel correction to off, and lens shading map mode to on.
4. Submit the burst. Frames go from the reader into a bounded queue and are written on a background thread.
5. Pair each frame with its capture result by sensor timestamp (`FramePairing`).
6. Take gyro samples from 0.5 s before the first frame to 0.5 s after the last.

The 30-frame cap bounds memory while frames wait to be written. A frame that arrives when the queue is full is dropped and recorded as dropped.

### Burst folder

```
Android/data/com.edgecam.app/files/bursts/<yyyy-MM-dd_HH-mm-ss>/
  frame_00.dng ... frame_NN.dng
  shading_00.bin ... shading_NN.bin     17x13x4 float32 per frame
  burst.json
```

DNGs are written with Android's `DngCreator` from RAW16 frames. RAW10 frames are unpacked to 16-bit first.

`validate_burst.py` checks whether the DNG carries a gain map. The phone reports that shading is already applied, so a gain map in the DNG would make RAW editors correct it twice. If one is present, burst frames are shot with the shading map mode off and the map is taken from the preceding preview result, so the DNG writer has no map to embed.

`burst.json`:

| Level | Fields |
|---|---|
| Burst | `schemaVersion`, app version, device model and build fingerprint, camera ID, capture format, the requested settings, profile timestamp |
| Per frame | file name, `complete`, `dropped`, sensor timestamp, exposure time, ISO, frame duration, focus distance, lens state, noise profile, reported and dynamic black level, white level, colour gains, colour transform, neutral point, shading file, rolling shutter skew, 3A states, OIS mode, vendor result tags |
| Sensors | gyro samples (timestamp, x, y, z); temperature samples (timestamp, source, value) |

## 6. Device profile

`files/device_profile.json`:

- `schemaVersion`, generation time, app version, device model, build fingerprint, API level.
- `cameras.<id>.advertised`: the layer 1 dump.
- `cameras.<id>.tests.<name>`: `verdict` (`works`, `does_not_work`, `inconclusive`), `source` (`phone` or `pc`), `evidence` (the measured numbers), `configuration` (which settings produced it).
- `thermalSources`: which sources returned values.

The build fingerprint is stored so a system update is detectable; the app then asks for the probe to be rerun.

## 7. Failure handling

| Failure | Behaviour |
|---|---|
| Camera error, session refused, capture failed, buffer lost | Shown with the Camera2 error code. In a probe test it becomes `does_not_work` with the code as evidence. |
| Frame without a result, or result without a frame | Kept in `burst.json` with `complete: false` |
| Dropped frame | Recorded with `dropped: true` |
| Not enough free space | Checked before capture (frame count times frame size, plus 10%); capture refused with the amount needed |
| Test exceeds its timeout | Session closed, verdict `inconclusive` with reason "timeout", next test runs |
| Thermal status severe or worse | Active tests pause; resume when the status drops |
| App killed mid-probe | Verdicts already saved are kept; the runner offers to continue from the first test without one |
| Permission denied | The screen explains what is needed and links to the app's settings page |

## 8. Testing

| Level | Runs on | Covers |
|---|---|---|
| Unit (`core`) | PC | `burst.json` and profile round trips; override merge; frame pairing with dropped, duplicated and out-of-order timestamps; RAW10 unpacking against hand-built bytes; each statistic against arrays with known answers; each verdict rule against synthetic data on both sides of every threshold |
| Instrumented (`camera`) | Phone | Layer 1 returns valid JSON for cameras 0, 1 and 2; a 3-frame burst writes three DNGs and a `burst.json` that parse and agree on size and count; the free-space check refuses an oversized burst |
| Cross-check (`tools`) | PC | `validate_burst.py` opens every DNG, checks it against `burst.json`, and recomputes the phone's statistics; any mismatch over 2% fails |

Code is written test-first. The verdict rules get the most thorough tests, because a wrong verdict misdirects every later milestone.

## 9. Tooling

Installed on C:, about 3 to 4 GB:

- JDK 21, Android command-line tools, platform 36, build tools, platform tools.
- A Python virtual environment with NumPy, tifffile (reads the DNGs), Pillow (reads EXIF) and Matplotlib.

`tools/env.ps1` sets `JAVA_HOME` and `ANDROID_HOME` for the current session only. Nothing is added to the system PATH. Pulled bursts and profiles go to `C:\EdgeCamData`. Builds are signed with the debug key.

## 10. What the user does

About 30 minutes, prompted by the app:

1. Cover the lens in a dark room (dark set, hot pixel test).
2. Hold the phone against a white laptop screen with two sheets of paper between (flat set).
3. Rest the phone facing a dim wall (long exposure, in-sensor HDR).
4. Hold the phone by hand, aimed at a textured target 2 m or more away (OIS).
5. Aim at any detailed scene (full-resolution RAW, if a stream opens).
6. Take five night photos with the stock camera. `exif_baseline.py` reads their ISO and shutter time to check the review figures (ISO 10,000 to 18,000 at 1/17 to 1/25 s).

## 11. Acceptance

M0 is done when:

1. The app installs and the diagnostic screen shows advertised values for cameras 0, 1 and 2.
2. Every active test in section 4 has a verdict with evidence in the device profile.
3. A 30-frame burst from the main camera is captured, pulled, opens as DNGs on the PC, and passes `validate_burst.py`.
4. All unit and instrumented tests pass.
5. `docs/reports/M0-report.md` exists, generated by `m0_report.py`, with:
   - one table per camera: capability, advertised value, measured value, verdict, consequence for later milestones;
   - the stock baseline table from step 6 above;
   - a plain list of what this phone cannot do, with the fallback for each.

Work then stops for review before M1.
