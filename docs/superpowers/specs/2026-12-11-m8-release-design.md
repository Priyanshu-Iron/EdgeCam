# M8: signed release, README, build instructions and licences

**Date:** 2026-12-11
**Status:** Proposed, awaiting review
**Parent:** `2026-10-06-edgecam-architecture-design.md` (umbrella; sections 1, 2 and 6 to 10 are binding here: sideload only, arm64-v8a only, clean-room, no hardcoded device values, honest reporting).
**Depends on:** M3 (`pipeline-jni`, `processing`, the Android CMake preset and `libedgecam_jni.so`, the camera screen and gear menu), M7 (the benchmark report this milestone links). M4 to M6 add modes and papers; M8 inventories whatever is in the tree when it runs. M3 to M7 are specified and only partly built, so M8 is designed against their specifications; where a file name below depends on them it is marked "as built by M3" and Task 1 checks it exists.

## 1. Goal

Turn the working app into something a stranger could build, verify, install and trust.

1. **Signed release APK**: `./gradlew :app:assembleRelease` produces a minified (R8), arm64-v8a-only APK signed with the user's release key. Without the key it still builds, debug-signed, with a loud message.
2. **Proof it works after shrinking**: an instrumented test on the phone runs the release build, loads the native library and runs a synthetic pipeline job through JNI.
3. **Licences**: a project licence, a third-party inventory covering every resolved dependency (Gradle, native, Python), the inventory shown in the app under About, and a written clean-room statement with the citations.
4. **README and build instructions**: what EdgeCam is, features per mode, device support as measured, build from source on macOS and Windows, the PC tools, the calibration workflow, and the M7 benchmark summary copied from the report, not written by hand.
5. **CI (optional, included)**: a GitHub Actions workflow with no secrets that runs the JVM tests, pytest and host ctest on macOS.

Not in M8: Play Store packaging (an AAB is not produced; the umbrella says sideload only), auto-update, crash reporting, any telemetry, other devices, targetSdk 37 (umbrella section 10 keeps it for later), Windows CI.

## 2. Facts this design rests on

| Fact (source) | Design consequence |
|---|---|
| `app/build.gradle.kts` has `versionCode = 1`, `versionName = "0.1"`, `ndk.abiFilters += "arm64-v8a"`, no `buildTypes`, no signing config; `.gitignore` already lists `*.apk`, `*.aab`, `local.properties` but not keystores | The release build type, signing and version source are new; `.gitignore` gains keystore patterns first (Task 1) |
| Toolchain versions are in `gradle/libs.versions.toml` (AGP 9.4.1, Kotlin 2.4.20, kotlinx 1.11.0, Compose BOM 2026.06.01) | The Gradle licence inventory is generated from the resolved graph, not hand-listed |
| `pipeline/cmake/Dependencies.cmake` fetches nlohmann/json 3.12.0 (always) and googletest 1.18.0 (tests only), both by URL with SHA-256; Halide 22 comes from Homebrew (`halide`), found by `find_package(Halide)` | Native inventory is those three plus whatever the NDK links into the APK (libc++) |
| `tools/install-toolchain.sh` installs numpy, tifffile, pillow, matplotlib, pytest with an inline `pip install`; no requirements file | A `tools/requirements.txt` becomes the single list the install scripts and the inventory use |
| The application ID `com.edgecam.app` is fixed so calibration survives updates (umbrella section 2); calibration lives in app storage | Android refuses an update signed with a different key. Moving from the debug-signed builds on the phone to the release-signed one forces an uninstall and loses calibration. Back it up first (D7) |
| The M3 plan builds `libedgecam_jni.so` through the `android-arm64` CMake preset from Gradle and a host `.dylib` for JVM tests | R8 keep rules must cover what the C++ looks up by name; the release smoke test runs the real `.so` |
| M7 produces `docs/reports/M7-report.md` with verdicts (the M3 to M5 reports use the same location and style) | The README links to it and embeds only a script-copied summary block |
| M0 to M7 measured the device: motorola edge 70 (`roadstr`), Android 17 | "Supported device" means measured on that phone and no other |

## 3. Decisions

| # | Decision | Why | Cost if wrong |
|---|---|---|---|
| D1 | Project licence: Apache-2.0, `LICENSE` at the root, `NOTICE` naming the copyright holder (Priyanshu) and the year; each new source file needs no header | The user owns the code and asked for a sensible default. Apache-2.0 has an explicit patent grant, which matters for image-processing methods, and is compatible with every dependency here (all permissive). One file to swap | Changing later is a two-file edit (`LICENSE`, `NOTICE`) plus the About text; already-distributed copies keep their licence. The user can pick MIT or GPL-3.0 instead and Task 1 lists exactly what changes |
| D2 | Version source: `version.properties` at the root with `VERSION_NAME=1.0.0` and `VERSION_CODE=10000`. `app/build.gradle.kts` reads both; nothing else holds a version. The rule `VERSION_CODE = major*10000 + minor*100 + patch` is checked by a test, not computed in Gradle | One place, readable by Gradle, Python and shell. A test beats duplicating a formula in three languages | A forgotten bump is caught by the test and by `release.sh`; a wrong code can only be fixed by a higher one |
| D3 | Signing config is resolved in this order: environment (`EDGECAM_KEYSTORE`, `EDGECAM_KEYSTORE_PASSWORD`, `EDGECAM_KEY_ALIAS`), then root `keystore.properties` (gitignored; keys `storeFile`, `storePassword`, `keyAlias`, `keyPassword`), else fallback. A partial configuration (some keys but a missing file or an empty password) fails the build; it never silently falls back | The user asked for env or a gitignored file. A silent fallback after a typo would ship a debug-signed APK believing it was signed | A hard failure interrupts a build; the message names the missing piece |
| D4 | Fallback when no key is configured: `assembleRelease` signs with the Android debug key and prints a boxed warning at the end of the build; the file is copied to `dist/` as `edgecam-<version>-debugsigned.apk`. A properly signed file is `edgecam-<version>-release.apk`. Never an unsigned APK | An unsigned APK cannot be installed, so it cannot be smoke-tested. The debug key is what the phone's current debug builds use, so the fallback installs over them with calibration intact | A debug-signed file could be mistaken for a release. The file name, the warning and `apk_audit` (which reports the signer certificate and "debug key") make the difference visible |
| D5 | The keystore is a PKCS12 file, RSA 4096, validity 10,000 days, alias `edgecam`, created by `tools/make-keystore.sh` (and `.ps1`) that the user runs. It stores the file at `$HOME/.edgecam/release.p12` by default and refuses any path inside the repository. It prompts for the password (hidden), writes `keystore.properties` (mode 600) after asking, and ends with a printed backup warning. No script, test or agent ever creates the real keystore | It holds the user's secret. PKCS12 is the keytool default and needs one password for store and key. 10,000 days outlives the phone | A lost key means every future update needs an uninstall. The warning is printed twice (before and after) and the README repeats it |
| D6 | Release build type: `isMinifyEnabled = true`, `isShrinkResources = true`, `isDebuggable = false`, `proguard-android-optimize.txt` plus `app/proguard-rules.pro`; `ndk.abiFilters` stays `arm64-v8a`; `splits` unused; `packaging.jniLibs.useLegacyPackaging = false`; `dependenciesInfo { includeInApk = false }`; `android:allowBackup="false"`; `mapping.txt` kept in `dist/` next to the APK | Required by the brief. `dependenciesInfo` removes an opaque signed blob that varies with the toolchain. The developer screens stay in release, because calibration and probing are the user's workflow | R8 can remove something reflection or JNI needs. D8 and the smoke test exist for that |
| D7 | Moving from the debug key to the release key is an uninstall-and-reinstall. `release.sh --install` refuses to run until it has exported calibration and bursts with `tools/pull.sh` (or the user passes `--i-have-backed-up`) and prints the steps. The README documents it | Losing the per-unit calibration (M1) is the one expensive failure of this milestone | A skipped backup costs a re-run of calibration; the guard is a script check, not a promise |
| D8 | Keep rules are minimal and tested: (a) native methods and every class the C++ resolves by name (`FindClass`, `GetMethodID`, `GetFieldID`, `RegisterNatives`), found by `tools/check_jni_keep.py` scanning `pipeline/src/jni_entry.cpp`; (b) kotlinx.serialization's documented rules (`$$serializer`, `Companion`, `serializer()`); (c) nothing else. The smoke test (D9) proves them | Keeping too much hides R8 problems and bloats the APK; keeping too little crashes at the first JNI call | A rule too broad costs size; too narrow is caught by the on-phone test, not by users |
| D9 | The release check is an instrumented test, `ReleaseSmokeTest`, marked needs-phone. It runs against the minified release variant: it loads `libedgecam_jni.so`, builds a deterministic synthetic burst (generator in `core`, JVM-tested, no test-only code in release), runs the pipeline job through `NativePipeline`, and checks the output size, a checksum band and the report JSON. The entry point is one production object, `ReleaseSelfCheck`, kept by one explicit keep rule; R8 still shrinks and renames everything it calls | An unminified debug test proves nothing about R8. A single documented keep entry lets the test reach the real shrunk code without exporting an activity | If AGP 9.4 cannot run the test APK against a minified target, Task 6 step 1 (a spike) falls back to a `debuggable=false` copy with `-dontobfuscate` removed only for the entry point, and the report says which was used |
| D10 | Reproducibility: promised level is "the same inputs, toolchain and path-independent flags give the same APK content", checked by `tools/repro_check.sh` that builds twice in two clones at different paths and compares every entry's hash (signature files excluded, signatures compared separately). Flags: no `BuildConfig` timestamp, `-ffile-prefix-map` and `-fdebug-prefix-map` in the Android CMake preset, `-Wl,--build-id=none`, Gradle dependency verification (`gradle/verification-metadata.xml`, SHA-256), pinned CMake dependency hashes (already), `vcsInfo` off. The result is reported as measured; bit-identical across machines is not claimed | Honest reporting. Halide's generated code and the NDK may embed paths or be nondeterministic; the check finds out | If entries differ, the report lists them and the README says "not bit-reproducible, content differences: ...", not "reproducible" |
| D11 | Licence inventory: one source of truth, `docs/licenses/components.json` (name, version or "resolved", SPDX id, licence text file, source URL, how it reaches the user: `shipped-apk`, `build-time`, `test-only`, `pc-tools`). Gradle dependencies are matched by `group` prefix rules to it; a Gradle task writes the resolved graph, and `tools/check_licenses.py` fails if any resolved artifact (runtime classpaths of all modules, plus plugins' classpath for the build-time list) or any installed Python distribution is unmapped. `tools/gen_licenses.py` writes `THIRD_PARTY_LICENSES.md` and `app/src/main/assets/licenses.json` from it | Hand-listing drifts. A check against the resolved graph catches every dependency added by M4 to M7 | A wrong SPDX id is a documentation error; the check proves coverage, not legal correctness, and the file says so |
| D12 | What is inventoried: shipped (AndroidX, Compose, Kotlin stdlib, kotlinx, Halide runtime compiled into `libedgecam_jni.so` (MIT), nlohmann/json (MIT, header-only, compiled in), NDK `libc++_shared.so` if packaged (Apache-2.0 with LLVM exception)); build-time (AGP, Kotlin compiler, Halide generators, CMake, Ninja); test-only (googletest BSD-3, JUnit EPL-1.0, androidx.test Apache-2.0, kotlin-test); PC tools (numpy BSD-3, tifffile BSD-3, Pillow HPND, matplotlib PSF-based, pytest MIT and their transitive distributions) | The user asked for every dependency. Separating by how it reaches the user keeps the in-app list honest about what is inside the APK | A shipped-vs-build misclassification shows in the in-app list; the check compares `shipped-apk` entries against the actual APK contents (D13) |
| D13 | `apk_audit.py` also verifies the shipped list: every `lib/arm64-v8a/*.so` in the APK maps to an inventory entry and the APK holds no other ABI | The in-app list must describe the APK that is installed | A new native library added in M4 to M7 fails the audit until it is inventoried, which is the point |
| D14 | About screen: reached from the gear menu (M3), shows app name, version name and code, build type, signer status (release or debug key, from `PackageManager` signing info), the project licence, the clean-room statement, and a scrolling list of shipped components with their full licence text, loaded from `assets/licenses.json` | The user asked for licences in the app under About. The signer status makes a debug-signed file recognisable on the phone | A large asset (about 300 KB of text) in the APK; compressed it is under 100 KB |
| D15 | Clean-room statement lives in `docs/CLEAN_ROOM.md`, is quoted in the README and the About screen, and lists the published sources (full citations) for every algorithm in the code. `tools/check_docs.py` extracts every "Name et al. YYYY" and "Name, Name and Name YYYY" citation from the M2 to M7 specs and fails if one is missing from `CLEAN_ROOM.md` | The statement is only as good as its list. Auto-extraction keeps it complete when M6 adds a paper | A citation phrased unusually is missed by the regex; the review step reads the specs once more |
| D16 | README benchmark section: a block between `<!-- m7-summary:start -->` and `<!-- m7-summary:end -->` is written by `tools/readme_sync.py` from the "Summary" section of `docs/reports/M7-report.md`, verbatim, with a link. If the report does not exist the block says "The M7 benchmark has not been run yet." The README contains no other performance claim, and the check fails if a block differs from the report | The brief says the summary is linked, not invented. A script cannot flatter the result | If M7's report changes layout, the extractor fails loudly rather than copying nothing |
| D17 | Device support statement: "Measured on the motorola edge 70 (Android 17) only. Other phones are untested and unsupported; the app does not block them, because the probe reads capabilities at run time." No device gate in code | The umbrella forbids hardcoded device values and a gate would be one | A user on another phone gets whatever the probe finds; the README says so |
| D18 | CI: `.github/workflows/ci.yml`, triggers `push` and `pull_request` on `main`, one macOS (arm64) job, `permissions: contents: read`, no secrets, no caches of credentials. Steps: install JDK 21, `brew install halide cmake ninja`, `tools/ci.sh` which runs `./gradlew :core:test` and the other JVM unit-test tasks, `python -m pytest tools/tests`, and `ctest --preset host`. No instrumented tests, no signing, no release build | The brief: optional, no secrets, three named test suites. Android SDK is preinstalled on GitHub macOS images | The workflow cannot be run from here, so it is unverified until the first push; a failing CI blocks nothing in M8. `tools/ci.sh` is runnable locally, so the same commands are checked on the Mac |
| D19 | `tools/ci.sh` is the only place the CI command list lives; the workflow calls it. Local and CI runs are therefore the same | A workflow that can only run remotely cannot be debugged | None |
| D20 | A release is cut by a tag `v<VERSION_NAME>` made by the user after Task 12; `release.sh` does not tag or push. The repository carries no binaries (the APK goes to `dist/`, ignored) | Memory file: push goes straight to main by the user's rule, and an APK in git history is permanent | None |

## 4. Structure

```
version.properties          LICENSE   NOTICE   THIRD_PARTY_LICENSES.md   README.md
keystore.properties         (gitignored, user-made)   keystore.properties.example (committed)
app/build.gradle.kts        release type, signing resolution, signingStatus task, copyDist task
app/proguard-rules.pro      D8 rules
app/src/main/assets/licenses.json            (generated, committed)
app/src/main/java/.../about/AboutScreen.kt   ReleaseSelfCheck.kt
core/src/main/kotlin/com/edgecam/core/about/LicenseInventory.kt     parse and group the asset
core/src/main/kotlin/com/edgecam/core/selfcheck/SyntheticBurst.kt   deterministic synthetic RAW burst
app/src/androidTest/.../ReleaseSmokeTest.kt                          needs-phone
docs/licenses/components.json   docs/licenses/texts/*.txt   docs/CLEAN_ROOM.md   docs/reports/M8-report.md
tools/make-keystore.sh|.ps1  release.sh|.ps1  apk_audit.py  repro_check.sh  check_licenses.py  gen_licenses.py
tools/check_jni_keep.py  check_docs.py  readme_sync.py  check_no_secrets.py  ci.sh  requirements.txt
.github/workflows/ci.yml
```

## 5. Interfaces

**`version.properties`:** `VERSION_NAME=1.0.0`, `VERSION_CODE=10000`.

**Signing status (Gradle task `:app:signingStatus`):** prints exactly one line, `SIGNING=release source=env|file`, or `SIGNING=debug-fallback reason=<text>`, or fails with `SIGNING=error reason=<text>`. `assembleRelease` finalizes with `copyDist`, which writes `dist/edgecam-<VERSION_NAME>-release.apk` or `-debugsigned.apk`, `dist/mapping.txt` and `dist/SHA256SUMS`.

**`tools/apk_audit.py <apk> [--expect-signed] [--version-file version.properties] [--licenses docs/licenses/components.json]`:** exit 0 and a JSON report on stdout (`abis`, `native_libs`, `debuggable`, `version_name`, `version_code`, `signer_sha256`, `signer_is_debug`, `findings`), exit 1 when any rule fails: other ABI, debuggable, version mismatch, native lib not inventoried, `--expect-signed` with the debug key. Tool paths (`aapt2`, `apksigner`) come from `ANDROID_HOME`; the pure checks are functions taking parsed data, so tests need no SDK.

**`LicenseInventory` (Kotlin, `core`):** `fun parse(json: String): LicenseInventory`; `data class Component(name, version, spdx, url, text, scope)`; `val shipped: List<Component>`. Rejects an empty text or an unknown scope.

**`SyntheticBurst` (Kotlin, `core`):** `fun make(width: Int, height: Int, frames: Int, seed: Long): SyntheticBurst` returning direct-ByteBuffer-ready little-endian `uint16` frames (CFA GBRG, black 64, white 1023), metadata and a manifest in the format `NativePipeline` accepts; same seed gives the same bytes.

**`ReleaseSelfCheck` (Kotlin, `app`):** `fun run(context: Context): SelfCheckResult(ok: Boolean, steps: List<Step>)`; steps `loadLibrary`, `abiIs64`, `runJob`, `outputSize`, `checksum`, `reportJson`.

## 6. Details

### 6.1 Signing resolution

Environment wins over file (CI-style use without a file). A file path `storeFile` is resolved relative to the repository root unless absolute. Gradle reads passwords and never logs them; the build prints only the source ("env" or "keystore.properties") and the alias. The debug fallback uses `signingConfigs.getByName("debug")`. After `assembleRelease`, a `doLast` block prints the fallback box when applicable:

```
==============================================================
 EdgeCam: NO RELEASE KEY CONFIGURED. This APK is DEBUG-SIGNED.
 It is fine for testing on your phone. Do not publish it.
 Create a key with tools/make-keystore.sh (see README).
==============================================================
```

### 6.2 Keep rules (D8)

```
-keepclasseswithmembernames class * { native <methods>; }
# one block per class jni_entry.cpp resolves by name, generated by check_jni_keep.py --print
-keep class <jni class> { *; }
-keepattributes *Annotation*, InnerClasses, Signature
-keepclassmembers class **$$serializer { *; }
-keepclassmembers @kotlinx.serialization.Serializable class ** { *** Companion; }
-keepclasseswithmembers class ** { kotlinx.serialization.KSerializer serializer(...); }
-keep class com.edgecam.app.ReleaseSelfCheck { public static *** run(...); }   # D9, single entry
```

The exact class list comes from the scan; the plan does not guess package names.

### 6.3 Reproducibility check (D10)

`repro_check.sh` clones HEAD twice into `$TMP/a` and `$TMP/b`, builds `:app:assembleRelease` in each with the debug fallback key (fixed, so signatures are comparable), unzips both, hashes every entry except `META-INF/*`, and prints identical entries, differing entries and a verdict. It is a measurement; a non-identical verdict does not fail the milestone, it changes one sentence in the README (D10).

### 6.4 Licence data flow

```
Gradle: :app:dumpResolvedDependencies  -> build/licenses/resolved.json (GAV, scope)
pip:    importlib.metadata closure of requirements.txt -> resolved-python.json
CMake:  FetchContent names read from pipeline/cmake/Dependencies.cmake (+ Halide, NDK libc++)
        \_______ check_licenses.py: every entry mapped in components.json? ______/
components.json + texts/ -> gen_licenses.py -> THIRD_PARTY_LICENSES.md, assets/licenses.json
```

Licence texts are taken from the upstream projects' own files (copied once, with the URL recorded); no text is written from memory.

### 6.5 README outline

1. What EdgeCam is, in three sentences, with the research-prototype caveat. 2. Features per mode (HDR, Night, Super-res 2x, Astro; each lists what it does and its measured status, linked to the milestone report; a mode that did not meet its target says so). 3. Device support (D17). 4. Benchmark summary (D16 block). 5. Install the release APK (download or build; the uninstall note of D7). 6. Build from source: macOS (`tools/install-toolchain.sh`, `source tools/env.sh`, Gradle, CMake presets, tests) and Windows (`tools/install-toolchain.ps1`, `tools/env.ps1`, what is and is not supported: the Windows host build of the pipeline is as far as M2's spec took it; anything unverified is marked "not verified on Windows"). 7. Signing your own build. 8. PC tools (`tools/pull.sh`, `m0_report.py`, `calibrate.py`, `evaluate_pipeline.py`, the pipeline CLI) with one example each. 9. Calibration workflow (M1: what to photograph, `calibrate.py`, push, status). 10. Clean-room statement, licences, how to report problems.

### 6.6 CI

Single job on `macos-14`: `actions/checkout`, `actions/setup-java` (Temurin 21, Gradle cache off), `brew install halide cmake ninja`, `python3 -m venv` + `pip install -r tools/requirements.txt`, then `tools/ci.sh`. A check test asserts the workflow has no `secrets.` reference, `permissions` is read-only, and every `run:` command exists in `tools/ci.sh` or is an install step.

## 7. Verification

| What | How | Where |
|---|---|---|
| Version file consistent | pytest `test_version.py` | Mac |
| No secret can be committed | `check_no_secrets.py` on the index, `git check-ignore` on sample names | Mac |
| Signing resolution (env, file, fallback, partial config error) | pytest runs `./gradlew -q :app:signingStatus` with temp files | Mac |
| Keystore script | pytest in a temp HOME with a non-interactive password variable; `keytool -list` | Mac |
| R8 build, arm64 only, keep rules cover JNI | `assembleRelease`, `apk_audit.py`, `check_jni_keep.py` | Mac |
| Reproducibility | `repro_check.sh` | Mac |
| Release APK loads the `.so` and runs a job | `ReleaseSmokeTest` | **Phone** |
| Licence inventory covers every resolved dependency | `check_licenses.py` | Mac |
| About screen content | `LicenseInventory` JVM tests; screen compiles; viewed once | Mac; **Phone** (look) |
| Docs: links, citations, README sync | `check_docs.py`, `readme_sync.py --check` | Mac |
| Build instructions work | follow the README in a fresh clone on the Mac | Mac |
| Windows instructions | cannot be run here | **User** |
| CI | `tools/ci.sh` locally; workflow itself on first push | Mac; **User** (first run) |

## 8. What only the user or the phone can do

User: run `tools/make-keystore.sh` and back the key up; export calibration before the first release-signed install; decide on the licence if Apache-2.0 is not wanted; try the Windows instructions; push, watch the first CI run, and tag the release. Phone: Task 12 (install, `ReleaseSmokeTest`, look at About, one HDR shot with the release build).

## 9. Risks

- **R8 and JNI** is the real release risk: the app works in debug and crashes in release. Mitigations are D8 and D9.
- **Key loss or leak.** Loss means uninstall-on-update forever; a leak means anyone can sign an "update". The key lives outside the repo, scripts refuse repo paths, and `check_no_secrets.py` runs in CI.
- **Signature switch destroys calibration** (D7).
- **M4 to M7 not built yet.** The inventory and README are generated from the tree at run time, so they follow what is built; Task 12 re-runs every check last. The README feature list is written from the milestone reports that exist, and a missing report means a mode is described as "not measured".
- **Reproducibility may not hold** (D10); the honest wording is already defined.
- **Unverifiable from the Mac:** Windows instructions, CI. Both are labelled unverified until someone runs them.
