# EdgeCam: umbrella architecture

**Date:** 2026-10-06
**Status:** Proposed, awaiting review
**Scope:** The structure every milestone builds on. Each milestone (M0 to M8) gets its own spec, plan and build cycle; this document does not specify their internals.

## 1. Purpose and success criteria

Build a camera app for one Motorola Edge 70, sideloaded as a signed APK, that measurably beats the stock Motorola camera and a GCam port on the same phone in HDR, Night and Astrophotography. The main camera is the target; the ultrawide is a stretch goal.

Success is decided by the three-way benchmark in M7, not by claims. Where the app loses, the report says so.

Standing rules from the brief:

- Verify every hardware value at runtime; never hardcode a device value.
- If a capability is missing, fall back and say so plainly. Never fake a result.
- Ask before assuming hardware behaviour.
- Clean-room implementation from the published papers. No GCam or Motorola code or models are copied or decompiled.
- Stop and report after each milestone.

## 2. Decisions already made

| Decision | Choice | Reason |
|---|---|---|
| Project split | One umbrella document plus one spec per milestone | The project is at least six subsystems; M0 results shape later specs |
| Pipeline strategy | One portable C++/Halide library, built for the PC and for arm64 | Every algorithm change is testable in seconds on fixed bursts |
| Python | Measurement tooling and model training only | The pipeline is written once |
| Vendor request tags | Allowed where they measure better, including `is_motcamera2` | Standard API advertises a 0.25 s exposure cap; each tag sits behind a probe flag with a standard-API fallback |
| Toolchain | Command-line tools on C:, project source on D: | D: has 7 GB free |
| App identity | Name "EdgeCam", application ID `com.edgecam.app` | The ID is fixed now so on-device calibration survives updates |
| SDK levels | minSdk 33, targetSdk 36, compileSdk 36, arm64-v8a only | From the brief; the phone runs API 37, which accepts targetSdk 36 |
| Distribution | Sideload only | Personal device, no store requirements |

## 3. What the phone advertises

Read on 2026-10-06 with `adb shell dumpsys media.camera` (raw output in `docs/device-dumps/`). These are advertised values. M0 measures whether the HAL behaves as advertised.

Device: motorola edge 70 (`roadstr`), Android 17 (API 37), Snapdragon SM7750, arm64-v8a only.

| Item | Main (ID 0) | Ultrawide (ID 2) |
|---|---|---|
| Sensor name (vendor key) | `mot_s5kgnj` | `mot_s5kjns_uw` |
| Hardware level | LEVEL_3 | LEVEL_3 |
| Capabilities | RAW, MANUAL_SENSOR, BURST_CAPTURE, READ_SENSOR_SETTINGS, MANUAL_POST_PROCESSING, YUV and PRIVATE reprocessing | Same, without high-speed video |
| RAW streams | 4096x3072 in RAW10, RAW16, RAW_PRIVATE; min frame duration 33.3 ms | 4080x3060 in RAW10, RAW16, RAW_PRIVATE |
| RAW levels | White 1023, black 64 (10-bit), CFA GBRG | White 1023, black 64, CFA GBRG |
| Pixel array, physical size | 4112x3088, 8.224x6.176 mm (2.0 um binned) | 4088x3068, 5.233x3.927 mm (1.28 um binned) |
| Lens | 5.56 mm, f/1.8 | 2.31 mm, f/2.0 |
| Exposure range, standard key | 18.5 us to 0.25 s | 15.1 us to 0.25 s |
| Exposure range, Motorola vendor key | 18.5 us to 32 s | 15.1 us to 32 s |
| ISO range | 100 to 25600, max analog reported as 25600 | 100 to 6400 |
| OIS modes | Off only; no OIS sample data | Off only |
| Focus calibration | APPROXIMATE, min focus 10 dioptres | APPROXIMATE, min focus 33.3 dioptres |
| Lens shading | `lensShadingApplied = TRUE`, 17x13 map available | Same |
| Hot pixel map from HAL | Not available | Not available |
| Ultra HDR (JPEG_R) | Up to 4096x3072 | Listed |
| Sync | PER_FRAME_CONTROL, timestamps REALTIME, pipeline depth 8 | Same |

Other facts:

- Camera IDs are 0 (main), 1 (front), 2 (ultrawide). There is no logical multi-camera, so no hidden physical IDs.
- 8192x6144 appears in `availableRawSizes` and in the Qualcomm sensor mode table, but not in the stream configuration list, and the ULTRA_HIGH_RESOLUTION_SENSOR capability is absent. Motorola flags report `is_remosaic_by_hw = 1`.
- Qualcomm keys for in-sensor HDR and dual conversion gain exist (`EnableSHDR`, `inSensorSHDRMode`, `EnableHDRDCGMode`, `numHDRexposure`) and all read 0.
- Request keys include Motorola tags `is_motcamera2`, `current_mode`, `night_request` and `process_in_app`.
- A TDK ICM-456xx gyroscope and accelerometer are present.
- The thermal service lists skin, battery, CPU, GPU and NSP sensors. What an ordinary app may read is narrower and is tested in M0.

Differences from the brief that M0 must resolve:

1. Long exposure beyond 0.25 s (needed for Astro and tripod Night).
2. Whether OIS operates when the only advertised mode is "off".
3. Whether full-resolution RAW is obtainable.
4. Whether in-sensor HDR or dual gain can be switched on.
5. Whether RAW is denoised, sharpened or digitally gained by the ISP.

## 4. System structure

```
 PHONE                                              PC
+-------------------------------------------+     +--------------------------+
| app (Compose UI: modes, developer menu)   |     | pipeline-cli             |
|   |                                       |     |  same C++ source, runs   |
| camera (Camera2 sessions, probe, burst,   |     |  bursts from disk        |
|   |     gyro log, thermal monitor)        |     |                          |
|   v                                       |     | tools (Python)           |
| burst store -- DNGs + burst.json ---------+-adb->  noise fits, MTF, SNR,   |
|   |                                       |     |  Delta E, report tables, |
| processing (foreground service, job queue)|     |  model training          |
|   |                                       |     +--------------------------+
| pipeline-jni (thin)                       |
|   v                                       |
| pipeline (C++/Halide: align, merge, finish)|
|   ^                                       |
| device profile + calibration store        |
+-------------------------------------------+
```

| Unit | Language | Owns | Depends on | First built |
|---|---|---|---|---|
| `core` | Kotlin, pure JVM | Burst and profile schemas, statistics, probe verdict rules | Nothing | M0 |
| `camera` | Kotlin, Android | Camera2 sessions, the probe, capture sequences, gyro and temperature logging | `core`, device profile | M0 |
| `app` | Kotlin, Compose | Screens, mode dial, developer menu | `camera`, `processing` | M0 (developer screens), M3 (camera UI) |
| Burst store | Files | One folder per burst: a DNG per frame plus `burst.json` | Nothing | M0 |
| Device profile | JSON | Advertised values plus the verdicts of M0's active tests | Nothing | M0 |
| Calibration store | JSON plus binary maps | Noise model per ISO, hot pixel maps, shading and colour checks | Nothing | M1 |
| `pipeline` | C++, Halide | Align, merge, finish. No Android code. | Burst, profile, calibration | M2 |
| `pipeline-cli` | C++ | Runs the pipeline on a burst folder on the PC | `pipeline` | M2 |
| `pipeline-jni` | C++, Kotlin | A thin boundary: pass buffers and parameters in, get an image out | `pipeline` | M3 |
| `processing` | Kotlin | Foreground service and a job queue saved to disk | `pipeline-jni` | M3 |
| `tools` | Python | Cross-checks, noise fits, MTF, SNR, Delta E, report tables, model training | Burst store | M0 onward |

### Rules that hold the structure together

1. **The burst folder is the contract.** The phone writes it; both pipeline hosts read it. Any shot can be re-run through any pipeline version, and pulled bursts become regression tests.
2. **Only the probe reads the device directly.** Modes ask the device profile and never hardcode a value. A missing capability is a recorded verdict with a named fallback.
3. **Capture never calls the pipeline.** Capture writes a burst and queues a job, so the shutter is free immediately.

Trade-off on rule 1: writing DNGs before processing costs time against the 4 s HDR budget. If M3 measures that it does, the in-app path passes frames in memory and writes the burst folder only when the RAW toggle or a debug flag is on. The pipeline input type stays the same either way.

## 5. Contracts

**Burst folder** (specified fully in the M0 spec): `frame_NN.dng`, `burst.json` with per-frame and per-burst metadata and a schema version, and lens shading maps as binary files.

**Device profile** (specified fully in the M0 spec): one JSON file in app storage. Per camera it holds the advertised characteristics and, for each active test, a verdict of `works`, `does_not_work` or `inconclusive` with the measured evidence. Verdicts that need PC analysis arrive through an override file pushed over adb.

**Calibration store** (specified in the M1 spec): versioned JSON plus binary maps in app storage, keyed by camera ID, with export and import over adb. The pipeline refuses to run with a calibration from a different schema version; it does not guess.

**Pipeline interface** (specified in the M2 spec): input is a set of RAW frames with their metadata, a calibration snapshot and mode parameters; output is a finished image and, optionally, a merged linear DNG. The library has no global state, so the PC and phone builds behave the same.

## 6. Milestones and what each needs

| Milestone | Outcome | Gear you need | Extra tooling |
|---|---|---|---|
| M0 | Capability probe, RAW burst capture to DNG | None | JDK, Android SDK, Python |
| M1 | Per-unit calibration tool | White screen and paper; gray card and ColorChecker for the colour checks | None |
| M2 | Align, merge, basic finish; offline tests on the HDR+ dataset | None | NDK, CMake, Halide, host C++ compiler |
| M3 | HDR mode: ZSL, bracketing, Ultra HDR output, camera UI | None | LiteRT, model training setup |
| M4 | Night mode: motion metering, blur rescue, night tone mapping | Tripod with phone clamp | None |
| M5 | Super-res 2x | Printed resolution chart | None |
| M6 | Astro mode, heat-aware capture, mosaic | Tripod, dark sky | None |
| M7 | Tuning and three-way benchmark | Lux meter, ColorChecker, charts, a GCam port installed | None |
| M8 | Signed release APK, README, build instructions, licences | None | Release keystore |

The colour and lens shading checks in M1 are skipped, and reported as skipped, until a gray card and ColorChecker are available. Dynamic range in stops is reported as a bracketed-exposure estimate unless a backlit wedge is available.

## 7. Requirements carried by every later spec

Performance budgets, measured on the phone:

- HDR result under 4 s; Night under 8 s; viewfinder at 30 fps.
- Shutter-to-shutter under 1 s in HDR mode.
- Peak native memory under 1.5 GB.
- No thermal shutdown in a 30 minute Astro session.

Benchmark metrics (M7), three-way on identical scenes: SNR on gray patches at 1, 5, 20 and 100 lux; MTF50 and texture acutance at 1x and 2x; dynamic range and highlight clipping; mean Delta E in low light; night brightness and black level against a reference exposure; keeper rate out of 20 handheld shots; star count, median star FWHM, sky noise, hot pixels before and after, temperature over time; manual ghosting count.

## 8. Fallbacks named in advance

| If M0 finds | Then |
|---|---|
| No exposure beyond 0.25 s | Astro stacks 0.25 s frames; the report states the measured noise cost against the planned 16 to 20 s frames |
| No full-resolution RAW | Super-res relies on the multi-frame merge alone |
| No in-sensor HDR or dual gain | HDR uses bracketing only |
| OIS not stabilising | Handheld Night uses shorter frames than the 1/4 s target, set from the measured blur |
| RAW is denoised or sharpened by the ISP | The noise model is fitted to what is measured, and the merge is tuned for correlated noise |
| No temperature source beyond battery and thermal status | Heat-aware capture uses those two plus dark-frame drift |

## 9. Risks

- **Long exposure may be gated to the stock app.** This is the largest risk to Astro. M0 tests it first.
- **Vendor tags can change with a system update.** Each one is behind a profile flag; rerunning the probe after an update refreshes the flags.
- **Thermal headroom in a 6 mm body.** Budgets are measured on the phone from M2 onward, not on the PC.
- **Halide cross-compilation from Windows.** Needs a host compiler for the generators; settled in the M2 spec.
- **Memory.** A 15-frame RAW16 burst is about 370 MB before working buffers; the 1.5 GB limit constrains tile and pyramid buffer design in M2.

## 10. To revisit

- Whether the burst folder stays on the hot path after M3's timing measurements.
- targetSdk 37 once the app is stable, since the phone runs API 37.
- The camera UI visual design, which gets its own pass in the M3 spec when there is a pipeline to preview.
