# Super Res and Astro field notes

These experimental modes use the metered Night viewfinder and a post-shutter RAW burst. Night also has independent shadow color smoothing and sharpening controls. Its initial values preserve the prior defaults.

## How to try the modes

- **Super Res** uses up to eight frames. Keep a textured, stationary subject inside the 2× preview and hold the phone steady in good light. Small shifts help sample detail between pixels. The output covers the center half of the sensor in each dimension at the original pixel count. This does not guarantee twice the detail.
- **Astro** uses up to twelve frames on a tripod. Each exposure is limited to 250 ms or the camera's lower limit. The camera requests infinity focus where available. The pipeline estimates small shifts and rotations from bright peaks and uses fixed alignment when too few matches survive. Check the report for fallback warnings.

Both modes produce JPEGs. Neither provides a full-field 8160 × 6112 reconstruction, long-exposure sessions, or separate sky and ground alignment. A printed resolution chart and outdoor dark-sky captures are still needed to assess detail and star shape.

## Desktop replay

From the project root with the local dataset configured, run the following commands.

```sh
source tools/env.sh
cd pipeline
build/host/pipeline-cli "$EDGECAM_DATA/bursts/2026-12-11_21-54-46" --out build/tuned/superres --calibration "$EDGECAM_DATA/calibration/provisional/0" --params params/superres.json --no-dng
build/host/pipeline-cli "$EDGECAM_DATA/bursts/2026-12-11_21-59-36" --out build/tuned/astro --calibration "$EDGECAM_DATA/calibration/provisional/0" --params params/astro.json --no-dng
```

The indoor Super Res replay used eight frames. In 53.32% of tiles at least two usable alternate samples had displacement. Hard tile edges originally caused visible seams. For each axis we divided the mean absolute RGB step at the previous 32-pixel boundaries by the mean across all steps. Overlapping 48-pixel patches with feathered edges reduced the ratio from about 2.16 on both axes to 0.995 vertically and 0.986 horizontally.

The twelve-frame Astro replay was a near-dark handheld scene. None of the alternate frames registered despite 113 candidate peaks. This exercised the tripod fallback. Adaptive smoothing reduced the mean absolute horizontal RGB step from 35.23 to 19.70 code values. This measurement includes texture and cannot distinguish noise removal from detail loss.

Both replays peaked at 454,030,336 bytes of tracked pipeline buffers. The estimates were 558,278,416 bytes for Super Res and 709,273,360 bytes for Astro. Tracking excludes the rest of the process.

## Synthetic checks

The native tests cover subpixel shift estimation, uniform fields across Bayer arrangements, a grating with known shifts, a translated star field with a transient, and the no-star fallback. The grating test requires the multi-frame squared error to fall below 60% of the single-frame error using supplied shifts. All six alternate synthetic star frames registered. The targeted tests also passed under address and undefined behavior sanitizers.

## Motorola Edge 70, Android API 37, December 22, 2026

The app switched between all four modes with a live viewfinder. The first finite burst tests lost requests during the transition from preview. Extending the wait alone did not recover them. Super Res and Astro now repeat a tagged capture request until the planned frames arrive or a deadline expires. When locking focus, the camera discards the first three frames to let the lens settle. The time display estimates the exposures remaining from the number of frames received. Sensor startup and processing can add several seconds.

Instrumentation now drains the preview and shares the RAW buffer pool across tests. Allocating a second pool previously exhausted the test process's 512 MiB heap. Both modes returned a rotated 3056 × 4080 image with a gain map. The first successful run measured the following times in milliseconds.

| Mode | Received | Capture | Prepare | Pipeline | Rotate |
| --- | ---: | ---: | ---: | ---: | ---: |
| Super Res | 8/8 | 2713 | 142 | 9180 | 196 |
| Astro | 12/12 | 6638 | 164 | 2657 | 200 |

The tests used temporary RAW data without writing a gallery photo. Both runs tracked 454,030,336 bytes of pipeline buffers. The Super Res tile diversity fraction was zero. Astro found five candidate peaks and registered zero alternate frames. These tests verify the capture and processing paths, including fallback behavior. They do not establish a real-world resolution improvement or sky tracking accuracy.

After the countdown change both tests passed again. Capture took 2690 ms for eight Super Res frames and 6655 ms for twelve Astro frames. Super Res again reported zero diversity. Astro registered seven alternate frames from eight candidate peaks. The scene was uncontrolled, so these matches cannot be attributed to actual stars.
