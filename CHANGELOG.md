# Changelog

Newest first. `tools/release.sh` uses the section of the current version as the GitHub release notes.

## 1.1.1

- New app icon: rings for the frames of a burst, meeting the finished photo along one sharp edge.

## 1.1.0

- Every photo now records which version of the tuned HDR and Night settings made it, so camera comparisons can tell results apart. This release ships version 0: no tuning yet, so photos look the same as in 1.0.0.
- New thermal log in Settings, Camera lab, Thermal: records the phone's temperatures every 10 seconds, also while another app is open.
- Tools: a tuning sweep that picks merge, sharpening and shading settings from test photos and checks them on photos it has not seen.

## 1.0.0

First numbered release. EdgeCam is a research camera, measured only on the motorola edge 70 (Android 17).

- New camera and settings screens: controls within thumb reach, larger labels, and a shutter that shows the burst frame by frame.
- Photos now carry exposure, ISO, lens and date details; they were missing from saved files before.
- HDR, Night, and experimental Super Res 2x and Astro modes, processed on the phone from RAW bursts.
- Night captures every planned frame, and its preview reaches the right brightness about a second after opening.
- Light flicker reduction for 50 Hz or 60 Hz lighting removes moving bands from the preview.
