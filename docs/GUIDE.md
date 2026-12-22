# EdgeCam guide

How each part of the app works, where files go, and how to run the pipeline on a Mac. For an overview, see the [README](../README.md).

## Camera modes

The app opens on the camera. Wait for the shutter to become ready, then tap it to capture. Finished photos appear in `Pictures/EdgeCam`. The marks around the shutter are the frames of the next photo. **Settings** holds the capture options and three pages: **Recent photos** shows how each photo was made, **Camera lab** has the sensor tests, test captures and calibration sessions, and **About** has the version and licences.

Tap a mode or swipe horizontally on the viewfinder. HDR and Super Res use a grey surround that does not tint how you judge colour, Night is black, and Astro is red on black to spare dark-adapted eyes. The app remembers the last mode. Hold still until the countdown clears. The thumbnail shows processing status.

| Mode | How to shoot | Processing |
|---|---|---|
| HDR | Tap the shutter once. | Uses buffered RAW frames and an optional longer exposure. |
| Night | Hold steady or use a tripod. | Meters motion and brightness, rejects blur and adjusts shadow color and brightness. |
| Super Res (experimental) | Frame the 2× preview. Use a stationary subject and a steady handheld grip in good light. | Reconstructs the center crop from up to eight RAW frames. Very little inter-frame movement limits recoverable detail. |
| Astro (experimental) | Point at the sky from a tripod. Focus is set to infinity on adjustable lenses. | Combines up to twelve exposures of at most 250 ms each. It uses star matches for small shifts and rotations, with fixed alignment when matches are insufficient. |

**Settings** controls the shared frame limit and input retention for Night, Super Res and Astro. Night has handheld and tripod budgets, shadow color smoothing (0 to 4) and sharpening (0 to 60%). Blur rescue applies to Night and Super Res. HDR and Night each have a RAW preference. Super Res and Astro save JPEGs. The burst-folder processing option applies to all modes. **Light flicker reduction** matches the preview and HDR exposures to 50 Hz (default) or 60 Hz mains lighting, which prevents moving bands indoors.

See the [Night device checks](reports/m4/device-night.md) and [experimental mode checks](reports/burst-modes.md) for measurements and limitations.

## Sensor tests

Open **Settings**, **Camera lab**.

1. Select the **Tests** tab to inspect a camera's summary and full characteristics dump.
2. Select **Save advertised values** to write or refresh the device profile.
3. Choose the main or ultrawide camera and select **Run all tests**. Follow any on-screen setup instructions and tap **Ready** to continue.
4. If a run is interrupted, use **Continue** to skip tests that already have saved results. A system build change marks the saved profile as needing a fresh probe.

## Test captures

1. In **Camera lab**, select the **Capture** tab and choose the main or ultrawide camera.
2. Choose auto settings or switch to manual and enter an ISO and exposure time supported by that camera.
3. Enter a frame count from 1 to 30 and tap **Capture burst**.

The preview and a capture/probe run do not use the camera simultaneously. Probe runs are cancelled when the app is backgrounded; completed test results remain saved.

## Thermal log

In **Camera lab**, the **Thermal** tab records the phone's temperatures every 10 s for up to 3 hours, also while another app is open. **Next phase** in the notification marks the start of the next run. Logs are CSV files in `files/thermal/`.

## Output files

Files are stored under the app-specific directory:

```text
/sdcard/Android/data/com.edgecam.app/files/
├── device_profile.json
└── bursts/
    └── <timestamp>/
        ├── frame_00.dng
        ├── ...
        ├── burst.json
        └── shading_00.bin       # when provided by the camera
```

`device_profile.json` contains advertised camera information and per-test verdicts. Each burst's `burst.json` records device/build identifiers, requested settings, frame timestamps and camera metadata, along with gyro and temperature samples. Incomplete captures are not retained as valid burst folders.

You can copy the files from a connected device with:

```bash
adb pull /sdcard/Android/data/com.edgecam.app/files ./edgecam-data
```

## Night processing on the host

The Night preset combines sharpness-based reference selection, blur rescue, white balance, exposure-aware tone mapping and color noise reduction. The Android camera and the host CLI use the same native processing stages.

Run the preset on a saved burst containing `burst.json` and its DNGs. Use `--calibration /path/to/camera-store` in place of `--no-calibration` if you have a matching store.

```bash
pipeline/build/host/pipeline-cli /path/to/burst --out build/night --no-calibration --no-dng \
  --max-frames 15 --params pipeline/params/night.json
```

The output includes `final.jpg`, `final.png` and `report.json`. Check `night` for the scene EV, brightness target, applied gain and black floor. Check `whiteBalance` for the camera and estimated neutrals, gains and usable block fraction. To isolate white balance, replace the preset path with `'{"finish":{"whiteBalance":{"mode":"night"}}}'`. Omitting the preset keeps the default camera white balance and median brightness rule.

See the [Night tone mapping checks](reports/m4/night-tone.md) for the recorded bursts and limits of the measurements.

## Experimental modes on the host

Use `pipeline/params/superres.json` or `pipeline/params/astro.json` in the CLI command above. Supply at least three matching exposures. Super Res requires `--no-dng` because the reconstructed grid is RGB. The report includes `superRes.diverseTileFraction` or `astro.registeredAlternates`. Inspect warnings before comparing outputs.
