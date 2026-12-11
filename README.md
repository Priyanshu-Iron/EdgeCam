# EdgeCam

EdgeCam is an Android Camera2 research prototype for inspecting camera capabilities, probing selected sensor behavior, and capturing metadata-rich RAW bursts. The current app is a developer tool; it does not yet include a computational photography image-processing pipeline.

## What it does

- Lists camera capabilities and displays a full characteristics dump.
- Saves the advertised camera profile and results of supported on-device probes.
- Probes the main camera for clock alignment, temperature access, RAW burst rate, long exposure, and in-sensor HDR behavior. The ultrawide probe covers clock alignment, burst rate, and long exposure.
- Captures bursts of 1–30 RAW frames from the main or ultrawide camera, with auto exposure or manually selected ISO and exposure time.
- Writes DNG frames and a `burst.json` manifest with capture metadata, gyro samples, and available temperature readings.

The app's Capture screen currently requests `RAW_SENSOR` frames. The camera library also supports `RAW10` capture for probe workflows.

## Project layout

| Module | Purpose |
| --- | --- |
| `app` | Jetpack Compose screens, permissions, and probe/capture workflow |
| `camera` | Camera2 sessions, RAW burst capture, DNG writing, sensor logging, and probe tests |
| `core` | Android-independent profile and burst data models, storage, statistics, and probe logic |
| `tools` | Supporting Python utilities and Windows toolchain scripts |
| `docs` | Device dumps and design specifications |

## Requirements

- JDK 17 or newer
- Android SDK with Android SDK Platform 36 and platform tools
- A connected Android device or emulator running Android 13 (API 33) or newer to install the app
- For camera probing and RAW capture, a physical device with compatible Camera2 RAW support is recommended

The app targets API 36, has a minimum API level of 33, and currently builds only for `arm64-v8a`.

## Build and install

From the project root:

```bash
./gradlew assembleDebug
```

The debug APK is written to:

```text
app/build/outputs/apk/debug/app-debug.apk
```

Install it on a connected device with:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Grant camera permission when prompted. The app also requests high-rate sensor access for gyro logging. No broad storage permission is required; data is written to the app-specific external files directory.

## Using the app

### Probe

1. Select the **Probe** tab to inspect a camera's summary and full characteristics dump.
2. Select **Save advertised values** to write or refresh the device profile.
3. Choose the main or ultrawide camera and select **Run all tests**. Follow any on-screen setup instructions and tap **Ready** to continue.
4. If a run is interrupted, use **Continue** to skip tests that already have saved results. A system build change marks the saved profile as needing a fresh probe.

### Capture

1. Select the **Capture** tab and choose the main or ultrawide camera.
2. Choose auto settings or switch to manual and enter an ISO and exposure time supported by that camera.
3. Enter a frame count from 1 to 30 and tap **Capture burst**.

The preview and a capture/probe run do not use the camera simultaneously. Probe runs are cancelled when the app is backgrounded; completed test results remain saved.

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

## Tests

Run JVM unit tests for the project:

```bash
./gradlew test
```

Run Android instrumentation tests on a connected device:

```bash
./gradlew connectedAndroidTest
```

## Current scope

This project currently focuses on capability discovery, on-device experiments, and reproducible RAW capture. It does not yet implement HDR/night image merging, a gallery, or a release distribution workflow. Camera capabilities and vendor behavior vary by device and system build; probe results describe what was measured and should not be assumed for other devices.
