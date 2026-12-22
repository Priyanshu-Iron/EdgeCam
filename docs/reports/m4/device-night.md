# Night capture on Motorola Edge 70

Device checks ran on December 22, 2026 using the arm64 debug build on Android API 37.

## Camera and processing results

| Check | Observed result |
| --- | --- |
| Fixed Night burst | Five 100 ms frames at ISO 800 returned in 892 ms on the final camera suite run. The test checked exposure tolerance, spacing, fixed focus, aperture, gyro coverage and buffer release. |
| Metered Night burst | Six frames returned in 2,352 ms. The native pipeline produced a rotated 3056 × 4080 image and an HDR gain map. |
| Native processing | Preparation took 92 ms, processing took 6,047 ms and rotation took 147 ms. Tracked pipeline buffers peaked at 454,030,336 bytes. |
| Tone mapping | The reference aperture and measured luminance gave EV100 0.41 and a target of 0.1054. Brightness gain was 1.0. |
| HDR checks | All three camera checks and the memory versus DNG input comparison passed on the updated build. |

The full-resolution check used a real main-camera capture and in-memory processing without a calibration store. It did not encode or save a gallery photo. The timings are one observation and exclude MediaStore saving. Tracked buffers exclude other process memory. These results do not establish image quality or a sustained capture rate.

## Changes prompted by testing

The first fixed-exposure burst showed a focus shift despite autofocus being disabled on the still requests. The camera now sends three settling requests with fixed focus at preview cadence. Their frames are excluded from the photo. An intermediate run returned four of five frames. The final sequence keeps the same stream targets during settling and queues repeating preview immediately behind the finite burst. Two subsequent fixed bursts returned all five frames.

An HDR buffer assertion sampled two outstanding frames during streaming. The test now waits for outstanding callbacks to settle and checks that closing the camera returns every buffer to the pool.

## Live preview and mode switching

The first activity test timed out while the phone was locked. After unlocking, `CameraModeTest.switchesWithLivePreview` passed in 4.264 seconds. The test launched the installed app with a live preview, switched between HDR and Night through the activity's view model, then restored the starting mode. It verified shutter readiness at each step and checked that Night displayed a capture plan and duration in the UI state. It did not simulate taps or swipes or save a photo.

## Later fixes on the same day

These replace the finite-burst capture described above.

| Problem | Cause | Before | After |
| --- | --- | --- | --- |
| Moving light bands in the idle preview | 33.3 ms exposures under 50 Hz lighting cover 3.33 light pulses | Median frame-to-frame band change 5.13 code values (HDR) | 0.03 in HDR and in Night, with 30 ms exposures at the same mean brightness |
| Night photo failed with "Only 2 of 6 burst frames arrived" | The camera drops requests of a finite burst when the exposure changes | Failed in every run, with flicker reduction on or off | All planned frames arrived in every run (6, 6, 7 and 15 frames) |
| Night preview black after opening | Motion metering took 1.2 to 3 s per metered frame on the camera thread in the debug build, which delayed the exposure request | About 8 s or longer at 10 ms, ISO 100 | Metered exposure applied about 1 s after launch |

Night now repeats one tagged request until its frames arrive, like Super Res and Astro, and discards the first three frames while focus settles. A capture of six 250 ms frames takes about 5.1 s. The earlier finite burst took 2.35 s when it succeeded. The band change is measured on 10 s screen recordings of one static indoor scene. Lighting at 60 Hz was not tested on the phone.
