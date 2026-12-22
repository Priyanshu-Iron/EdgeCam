# EdgeCam device checks

On December 22, 2026, the debug APK was installed over the existing EdgeCam installation on a Motorola Edge 70 running API 37, arm64-v8a. The AndroidJUnitRunner suites ran over USB.

| Test | Result | What the test checked |
| --- | --- | --- |
| ZslHdrCameraTest.ringFillsAndReportsRate | Pass | Preview and full-resolution RAW capture ran together and the ring reported a positive rate. |
| ZslHdrCameraTest.shotHasMatchingBaseFramesAndLongFrame | Pass | Base exposure consistency, long exposure ratio, frame release and ring refill. |
| ZslHdrCameraTest.neverSetsOis | Pass | Camera requests left optical stabilization control to the device. |
| NativePipelineDeviceTest.runsSyntheticBurst | Pass | Native processing produced a cropped 240 × 176 image with opaque pixels and a neutral center. |
| NativePipelineDeviceTest.runsNightPresetOnDevice | Pass | The Kotlin Night preset ran through JNI, used the fallback key without aperture metadata and recorded a positive adjustment time. |
| UltraHdrWriterTest.encodesGainMap | Pass | The encoded JPEG decoded with the expected gain map dimensions and HDR ratios. |
| HdrPathConsistencyTest.memoryAndFolderInputsMatch | Pass | The same camera capture produced matching input summaries and color metadata via memory and DNG files. |

The first Night test run looked up the adjustment time in the bridge timing map. The detailed timings are in `report.timingsMs`. After correcting the test, all three processing tests passed. No production change was needed for that failure.

The processing tests use four synthetic 256 × 192 frames. The camera checks use real captures. These checks do not measure full-resolution Night capture latency, sustained memory use, image quality or the rate of successful shots across a shooting session.

## Timing rerun

A later run to collect timings hit `CAMERA_IN_USE` on all three camera tests. Android reported that a higher-priority client held camera 0. The processing suite passed again.

| Synthetic preset | Prepare (ms) | Native pipeline (ms) | Rotate (ms) | Night adjustment within pipeline (ms) |
| --- | ---: | ---: | ---: | ---: |
| Default | 0.404 | 47.372 | 0.166 | — |
| Night | 0.194 | 44.086 | 0.169 | 4.288 |

These are single observations from a small synthetic input. They cannot establish a speed difference between presets.

A retry reproduced the camera conflict. EdgeCam's main activity was in the foreground. After sending it to the home screen, all three camera tests passed again. The RAW ring reported **30.01 fps**. With the forced 5 ms base and 20 ms long exposure at ISO 400, the **shoot call returned in 237 ms**. That interval includes waiting for the long frame and excludes processing and saving. For repeatable instrumentation, leave the phone unlocked on the home screen so the app preview and the test runner do not compete for camera 0.
