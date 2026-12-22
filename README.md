<div align="center">

<img src="docs/images/icon.svg" alt="" width="88">

# EdgeCam

**A research camera for Android that merges bursts of RAW frames into one cleaner photo, entirely on the phone.**

[Download the APK](https://github.com/Priyanshu-Iron/EdgeCam/releases/latest) · [Guide](docs/GUIDE.md) · [Changelog](CHANGELOG.md)

<br>

<img src="docs/images/screens.webp" alt="Four EdgeCam screens: HDR on a grey surround, Night on black, Astro in red on black, and Settings" width="860">

<sub>The real app screens. The landscape in the viewfinder is an illustration.</sub>

</div>

<br>

## Four modes

| | Frames | Best for |
|:--|:--|:--|
| **HDR** | 8, plus a longer one in high contrast | Everyday photos |
| **Night** | up to 15, chosen for the light and your grip | Low light, handheld or on a tripod |
| **Super Res** <sub>experimental</sub> | up to 8 | Still subjects at 2×, in good light |
| **Astro** <sub>experimental</sub> | up to 12, at most ¼ s each | Stars, on a tripod |

The surround changes with the job: neutral grey so it does not tint how you judge colour, black at night, and red on black to spare dark-adapted eyes.

## How a photo is made

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/pipeline-dark.svg">
  <img src="docs/images/pipeline-light.svg" alt="Capture a RAW burst and gyro data, align every tile, merge weighted by noise, finish colour and tone, save an Ultra HDR JPEG" width="100%">
</picture>

<br>

The pipeline is C++ and [Halide](https://halide-lang.org). The same code runs on the phone and on a Mac, so any saved burst can be replayed at a desk.

## Measured

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/noise-dark.svg">
  <img src="docs/images/noise-light.svg" alt="Noise reduction from merging 8 frames: 2.61 times at ISO 1600, 2.82 at ISO 6400, 2.85 at ISO 12800, 2.87 at ISO 25600. The ideal is 2.83." width="720">
</picture>

<sub>Measured on a Mac from phone RAW files that were also used to fit the noise model, so this shows consistency, not an independent test. [Full evaluation](docs/reports/M2-evaluation.md)</sub>

<br>

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/time-dark.svg">
  <img src="docs/images/time-light.svg" alt="Processing time on the phone: Astro 2.7 seconds, Night 6.0 seconds, Super Res 9.2 seconds" width="720">
</picture>

<sub>Excludes capture and saving. [Night checks](docs/reports/m4/device-night.md) · [Super Res and Astro checks](docs/reports/burst-modes.md)</sub>

**Not measured yet:** how EdgeCam compares with other camera apps, and how much real detail Super Res and Astro add. The [shot list](docs/M7-shot-list.md) for that comparison is ready.

## Install

Download the APK from the [latest release](https://github.com/Priyanshu-Iron/EdgeCam/releases/latest) and open it on the phone. It needs Android 13 or newer, an arm64 processor and a camera that offers RAW. EdgeCam has only been tested on the motorola edge 70.

Photos are saved to `Pictures/EdgeCam`. The app has no internet permission.

## Build

You need an Apple silicon Mac with [Homebrew](https://brew.sh).

```bash
bash tools/install-toolchain.sh      # once: JDK, Android SDK and NDK, Halide, CMake
source tools/env.sh                  # in each new shell
./gradlew assembleDebug              # app/build/outputs/apk/debug/app-debug.apk
```

<details>
<summary><b>Run the tests</b></summary>
<br>

```bash
./gradlew test                                       # Kotlin
python -m pytest tools/tests -q                      # Python tools
(cd pipeline && cmake --preset host && cmake --build --preset host && ctest --preset host -L unit)   # C++
./gradlew connectedAndroidTest                       # on a connected phone
```

The phone tests need a debug-signed app. Android will not install one over a release without uninstalling it, which deletes its settings and calibration.

</details>

<details>
<summary><b>Release</b></summary>
<br>

```bash
tools/make-keystore.sh --write-properties            # once: create the signing key, then back it up
python tools/bump_version.py minor                   # then describe the version in CHANGELOG.md
tools/release.sh --publish                           # test, build, audit, tag and upload
```

</details>

<details>
<summary><b>Project layout</b></summary>
<br>

| Folder | Holds |
|:--|:--|
| `app` | Screens, in Jetpack Compose |
| `camera` | Camera2 sessions, RAW bursts, sensor logging |
| `core` | Data models and logic without Android |
| `pipeline` | Image processing in C++ and Halide, with a command line tool |
| `pipeline-jni` | Kotlin bindings for the pipeline |
| `processing` | Background jobs, Ultra HDR encoding, saving |
| `tools` | Calibration, tuning, benchmark and release scripts |
| `docs` | Guide, designs and measurement reports |

</details>

## Licence

[Apache 2.0](LICENSE). Third-party components are listed in [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md).
