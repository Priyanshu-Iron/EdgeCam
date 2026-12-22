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
