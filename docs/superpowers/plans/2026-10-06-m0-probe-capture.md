# M0 Capability Probe and RAW Burst Capture Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** An Android app that records what the Edge 70's cameras advertise, measures what they actually do, and captures RAW bursts to DNG with full metadata, plus PC tools that cross-check the results and generate the M0 report.

**Architecture:** Three Gradle modules. `core` is pure JVM (schemas, statistics, verdict rules, probe runner, file stores) and is tested on the PC. `camera` is an Android library (Camera2, sensors, DNG writing, the probe tests). `app` holds two developer screens. Python tools in `tools/` read pulled burst folders and the device profile.

**Tech Stack:** Kotlin, Jetpack Compose, Camera2, kotlinx.serialization, kotlinx.coroutines, JUnit4 with kotlin-test; Python with NumPy, tifffile, Pillow, Matplotlib, pytest.

**Spec:** `docs/superpowers/specs/2026-10-06-m0-probe-capture-design.md` (M0) and `docs/superpowers/specs/2026-10-06-edgecam-architecture-design.md` (umbrella). Read both before starting.

## Global Constraints

- Application ID `com.edgecam.app`. Packages `com.edgecam.core`, `com.edgecam.camera`, `com.edgecam.app`.
- minSdk 33, targetSdk 36, compileSdk 36, `abiFilters` arm64-v8a only. Camera2, not CameraX. No native code in M0.
- Library versions (Android Gradle Plugin, Kotlin, Compose BOM, kotlinx libraries) are the latest stable at implementation time, pinned in `gradle/libs.versions.toml`.
- Never hardcode a device value (camera ID, size, range, ISO limit). Read it from `CameraCharacteristics` or the device profile. Tests assert against values read at runtime.
- Verdict values are exactly `works`, `does_not_work`, `inconclusive`. A test that cannot decide returns `inconclusive` with a reason; it never returns `works` by default.
- Toolchain lives in `C:\EdgeCamTools`; pulled data in `C:\EdgeCamData`. Nothing is added to the system PATH or system environment; `tools/env.ps1` sets the session.
- App data lives under `context.getExternalFilesDir(null)`: `bursts/`, `device_profile.json`, `profile_overrides.json`.
- Permissions: `CAMERA`, `HIGH_SAMPLING_RATE_SENSORS` only.
- Vendor tags `night_request` and `process_in_app` are logged, never set. Amended 2026-10-06 with the user's approval: `com.lenovo.moto.clientapp.current_mode` may be set to the value 4 only, together with `com.lenovo.moto.clientapp.is_pro_mode = 1`, `com.lenovo.moto.control.exp_pri` and `com.lenovo.moto.control.iso_pri`, exactly as observed in the stock camera's Pro-mode request (see `docs/device-dumps/2026-10-06-stock-pro-*.txt`). No other vendor tag is set beyond those the plan already names.
- Every task is test-first. Every commit message ends with `Co-Authored-By: Claude Fable 5.1 <noreply@anthropic.com>`.
- Run `. .\tools\env.ps1` at the start of every PowerShell session before any `gradlew`, `adb` or `python` command.

## Review Focus

Inputs the spec implies but does not spell out, most likely first. Each has a test in the task named.

1. **The scene does not match the test's setup** (lens not covered for the dark set, wall too bright or too dark for the exposure ladder). Expected: `inconclusive` with the reason, never a wrong verdict. Tests in Tasks 5 and 6.
2. **Degenerate frames** (all-zero, saturated or constant data, so variance is zero and correlation is undefined). Expected: statistics return NaN, verdict rules map NaN to `inconclusive`, nothing throws. Tests in Tasks 2 and 6.
3. **The app is backgrounded or the camera is taken away mid-probe.** Expected: no verdict is written for the interrupted test, earlier verdicts survive, the session closes, and resume reruns the interrupted test. Tests in Tasks 7 and 10.
4. **A stale `profile_overrides.json` from before a system update.** Expected: overrides whose build fingerprint differs from the profile's are ignored. Test in Task 4.
5. **Two bursts starting within the same second** (probe tests fire bursts back to back). Expected: each gets its own folder; nothing is overwritten. Test in Task 4.

---

### Task 1: Toolchain and project skeleton

**Files:**
- Create: `tools/install-toolchain.ps1`, `tools/env.ps1`, `.gitignore`, `settings.gradle.kts`, `build.gradle.kts`, `gradle.properties`, `gradle/libs.versions.toml`, `core/build.gradle.kts`, `camera/build.gradle.kts`, `app/build.gradle.kts`, `app/src/main/AndroidManifest.xml`, `app/src/main/java/com/edgecam/app/MainActivity.kt`
- Test: `core/src/test/kotlin/com/edgecam/core/SmokeTest.kt`

**Interfaces:**
- Produces: modules `:core` (Kotlin JVM, serialization plugin, coroutines), `:camera` (Android library, depends on `:core`), `:app` (Android application, Compose, depends on `:camera`). `tools/env.ps1` puts `java`, `adb` and the venv's `python` on the session PATH.

- [ ] **Step 1: Write `tools/install-toolchain.ps1`.** Idempotent; each component is skipped if already present. It installs into `C:\EdgeCamTools`:
  - `jdk-21`: Temurin JDK 21 zip from `https://api.adoptium.net/v3/binary/latest/21/ga/windows/x64/jdk/hotspot/normal/eclipse`; verify the SHA-256 against the Adoptium API's checksum.
  - `android-sdk\cmdline-tools\latest`: the Windows command-line tools zip linked from `https://developer.android.com/studio#command-line-tools-only`; verify `sdkmanager.bat` runs. Then `sdkmanager "platform-tools" "platforms;android-36" "build-tools;<latest 36.x>"`.
  - `gradle-bootstrap`: the Gradle binary zip for the version the chosen Android Gradle Plugin requires, verified against its published `.sha256`. Used once to generate the wrapper.
  - `venv`: `python -m venv`, then `pip install numpy tifffile pillow matplotlib pytest`.

  The script prints the Android SDK licence prompt and waits for the user to accept it; it does not pipe `yes` into `sdkmanager --licenses`.
- [ ] **Step 2: Write `tools/env.ps1`.** Sets `$env:JAVA_HOME = 'C:\EdgeCamTools\jdk-21'`, `$env:ANDROID_HOME = 'C:\EdgeCamTools\android-sdk'`, `$env:EDGECAM_DATA = 'C:\EdgeCamData'` (created if missing), and prepends `jdk-21\bin`, `android-sdk\platform-tools` and `venv\Scripts` to `$env:PATH` for the session only.
- [ ] **Step 3: Run the installer and verify.**

  Run: `.\tools\install-toolchain.ps1; . .\tools\env.ps1; java -version; adb devices; python -c "import numpy, tifffile, PIL, matplotlib"`
  Expected: Java reports 21; `adb devices` lists one device in state `device`; the Python import prints nothing.
- [ ] **Step 4: Create the Gradle skeleton and wrapper.** `local.properties` (`sdk.dir`) and build outputs are in `.gitignore`. The manifest declares `CAMERA` and `HIGH_SAMPLING_RATE_SENSORS`, and `<uses-feature android:name="android.hardware.camera" />`. `MainActivity` shows the text "EdgeCam M0" and calls `getExternalFilesDir(null)` so the folder exists. Generate the wrapper with the bootstrap Gradle: `C:\EdgeCamTools\gradle-bootstrap\<dir>\bin\gradle.bat wrapper`.
- [ ] **Step 5: Write the smoke test.**

  ```kotlin
  class SmokeTest { @Test fun coreModuleRunsTests() = assertEquals(4, 2 + 2) }
  ```
- [ ] **Step 6: Build, test, install, launch.**

  Run: `.\gradlew.bat :core:test :app:assembleDebug; adb install -r app\build\outputs\apk\debug\app-debug.apk; adb shell am start -n com.edgecam.app/.MainActivity; adb shell pidof com.edgecam.app`
  Expected: BUILD SUCCESSFUL; `pidof` prints a process ID.
- [ ] **Step 7: Find out how adb reaches the app's files on this phone.**

  Run: `adb shell ls /sdcard/Android/data/com.edgecam.app/files`
  Expected: either a listing (direct access works) or "Permission denied". Record the result in a comment at the top of `tools/env.ps1` as `# ADB_FILES_ACCESS: direct` or `# ADB_FILES_ACCESS: run-as`. Task 15 reads this.
- [ ] **Step 8: Commit.** `git add -A; git commit -m "build: toolchain scripts and three-module project skeleton"`

---

### Task 2: RAW statistics (`core`)

**Files:**
- Create: `core/src/main/kotlin/com/edgecam/core/stats/RawFrame.kt`, `core/src/main/kotlin/com/edgecam/core/stats/RawStats.kt`
- Test: `core/src/test/kotlin/com/edgecam/core/stats/RawStatsTest.kt`

**Interfaces:**
- Produces:

  ```kotlin
  /** Row-major unsigned 16-bit samples. The buffer may be a direct buffer. */
  class RawFrame(val width: Int, val height: Int, val samples: ShortBuffer)
  class Plane(val width: Int, val height: Int, val values: IntArray)

  object RawStats {
      /** Top-left of a size x size patch centred in the frame, rounded down to even coordinates. */
      fun centreOrigin(width: Int, height: Int, size: Int): Pair<Int, Int>
      /** Four planes in CFA position order (0,0), (0,1), (1,0), (1,1); position is (row, column) parity. */
      fun patchPlanes(frame: RawFrame, originX: Int, originY: Int, width: Int, height: Int): List<Plane>
      fun mean(plane: Plane): Double
      /** Mean over pixels of the unbiased per-pixel variance across frames. Needs at least 2 planes. */
      fun temporalVariance(planes: List<Plane>): Double
      /** Pearson correlation of d = a - b with d shifted by (dx, dy). NaN if d has zero variance. */
      fun neighbourCorrelation(a: Plane, b: Plane, dx: Int, dy: Int): Double
      /** Share of integer values with no samples between the 1st and 99th percentile (nearest rank, inclusive) of all planes pooled. */
      fun emptyBinShare(planes: List<Plane>): Double
      /** 1.4826 times the median absolute deviation. */
      fun robustSigma(values: IntArray): Double
      /** Pixels whose temporal median exceeds the median of all temporal medians by more than sigmas * max(robustSigma, 0.5). */
      fun hotPixelCount(planes: List<Plane>, sigmas: Double = 8.0): Int
      /** Variance in DN^2 predicted by a noise profile (s, o) at signalDn above black, for range = white - black. */
      fun predictedVarianceDn(s: Double, o: Double, signalDn: Double, range: Double): Double
  }
  ```

- [ ] **Step 1: Write the failing tests.**

  ```kotlin
  private fun frame(w: Int, h: Int, f: (Int) -> Int) = RawFrame(w, h, ShortBuffer.wrap(ShortArray(w * h) { f(it).toShort() }))
  private fun plane(w: Int, h: Int, f: (Int) -> Int) = Plane(w, h, IntArray(w * h, f))

  @Test fun patchPlanes_splitsCfaPositions_andReadsUnsigned() {
      val p = RawStats.patchPlanes(frame(4, 4) { it }, 0, 0, 4, 4)
      assertContentEquals(intArrayOf(0, 2, 8, 10), p[0].values)
      assertContentEquals(intArrayOf(1, 3, 9, 11), p[1].values)
      assertContentEquals(intArrayOf(4, 6, 12, 14), p[2].values)
      assertContentEquals(intArrayOf(5, 7, 13, 15), p[3].values)
      assertEquals(65535, RawStats.patchPlanes(frame(2, 2) { 0xFFFF }, 0, 0, 2, 2)[0].values[0])
  }
  @Test fun centreOrigin_isCentredAndEven() {
      assertEquals(1792 to 1280, RawStats.centreOrigin(4096, 3072, 512))
      assertEquals(1798 to 1288, RawStats.centreOrigin(4110, 3088, 512))
  }
  @Test fun temporalVariance_averagesPerPixelVariance() {
      val planes = listOf(0, 2, 4).map { v -> Plane(2, 1, intArrayOf(v, 10)) }
      assertEquals(2.0, RawStats.temporalVariance(planes), 1e-9)
  }
  @Test fun neighbourCorrelation_detectsSignAndDegenerateInput() {
      val zero = plane(8, 8) { 0 }
      assertEquals(-1.0, RawStats.neighbourCorrelation(plane(8, 8) { if (it % 2 == 0) 1 else -1 }, zero, 1, 0), 1e-9)
      assertEquals(1.0, RawStats.neighbourCorrelation(plane(8, 8) { it / 8 }, zero, 1, 0), 1e-9)
      assertTrue(RawStats.neighbourCorrelation(plane(8, 8) { 7 }, zero, 1, 0).isNaN())
  }
  @Test fun emptyBinShare_countsGaps() {
      assertEquals(5.0 / 11.0, RawStats.emptyBinShare(listOf(plane(100, 10) { 100 + 2 * (it % 6) })), 1e-9)
      assertEquals(0.0, RawStats.emptyBinShare(listOf(plane(100, 10) { 100 + it % 6 })), 1e-9)
  }
  @Test fun robustSigma_usesMad() = assertEquals(1.4826, RawStats.robustSigma(intArrayOf(1, 2, 3, 4, 100)), 1e-9)
  @Test fun hotPixelCount_needsPersistence() {
      val base = { i: Int -> 63 + i % 3 }
      val persistent = setOf(5, 500, 5000)
      val frames = (0 until 3).map { n -> plane(100, 100) { i -> if (i in persistent || (n == 0 && i == 42)) 200 else base(i) } }
      assertEquals(3, RawStats.hotPixelCount(frames))
      assertEquals(0, RawStats.hotPixelCount((0 until 3).map { plane(100, 100) { 64 } }))
  }
  @Test fun predictedVarianceDn_scalesNoiseProfile() =
      assertEquals(46.9037, RawStats.predictedVarianceDn(1e-4, 1e-6, 479.5, 959.0), 1e-3)
  ```
- [ ] **Step 2: Run to verify failure.** Run: `.\gradlew.bat :core:test --tests "com.edgecam.core.stats.RawStatsTest"`. Expected: compilation fails, `RawStats` unresolved.
- [ ] **Step 3: Implement `RawFrame.kt` and `RawStats.kt`** to the signatures above. Medians of even-length arrays use the lower middle element.
- [ ] **Step 4: Run to verify pass.** Same command. Expected: 8 tests pass.
- [ ] **Step 5: Commit.** `git commit -m "feat(core): RAW patch statistics"`

---

### Task 3: RAW10 unpacking and frame pairing (`core`)

**Files:**
- Create: `core/src/main/kotlin/com/edgecam/core/raw/Raw10Unpacker.kt`, `core/src/main/kotlin/com/edgecam/core/FramePairing.kt`
- Test: `core/src/test/kotlin/com/edgecam/core/raw/Raw10UnpackerTest.kt`, `core/src/test/kotlin/com/edgecam/core/FramePairingTest.kt`

**Interfaces:**
- Produces:

  ```kotlin
  object Raw10Unpacker {
      /** Android RAW10: per 4 pixels, bytes 0..3 hold the high 8 bits; byte 4 holds the low 2 bits, pixel 0 in bits 1:0 up to pixel 3 in bits 7:6. Rows are rowStride bytes apart. Writes width*height samples to out. */
      fun unpack(packed: ByteBuffer, width: Int, height: Int, rowStride: Int, out: ShortBuffer)
  }
  data class PairedFrame<F, R>(val timestampNs: Long, val frame: F?, val result: R?) { val complete: Boolean get() = frame != null && result != null }
  object FramePairing {
      /** One entry per distinct timestamp, sorted ascending. For a repeated timestamp the first occurrence wins. */
      fun <F, R> pair(frames: List<Pair<Long, F>>, results: List<Pair<Long, R>>): List<PairedFrame<F, R>>
  }
  ```

- [ ] **Step 1: Write the failing tests.**

  ```kotlin
  @Test fun unpack_readsHighAndLowBits_andSkipsStridePadding() {
      // Row 0: pixels 1023, 0, 513, 2. Row 1: pixels 4, 5, 6, 7. Stride 6 (one padding byte per row).
      val bytes = byteArrayOf(0xFF.toByte(), 0x00, 0x80.toByte(), 0x00, 0b10_01_00_11.toByte(), 0x55,
                              0x01, 0x01, 0x01, 0x01, 0b11_10_01_00.toByte(), 0x55)
      val out = ShortBuffer.allocate(8)
      Raw10Unpacker.unpack(ByteBuffer.wrap(bytes), 4, 2, 6, out)
      assertContentEquals(shortArrayOf(1023, 0, 513, 2, 4, 5, 6, 7), out.array())
  }
  @Test fun pair_marksDroppedFramesAndOrphanResults_andSorts() {
      val out = FramePairing.pair(frames = listOf(30L to "f30", 10L to "f10"), results = listOf(10L to "r10", 20L to "r20", 30L to "r30"))
      assertEquals(listOf(10L, 20L, 30L), out.map { it.timestampNs })
      assertEquals(listOf(true, false, true), out.map { it.complete })
      assertNull(out[1].frame); assertEquals("r20", out[1].result)
  }
  @Test fun pair_keepsFirstOfDuplicateTimestamps() {
      val out = FramePairing.pair(listOf(10L to "a", 10L to "b"), listOf(10L to "r"))
      assertEquals(1, out.size); assertEquals("a", out[0].frame)
  }
  @Test fun pair_frameWithoutResultIsIncomplete() =
      assertFalse(FramePairing.pair(listOf(10L to "f"), emptyList<Pair<Long, String>>()).single().complete)
  ```
- [ ] **Step 2: Run to verify failure.** Run: `.\gradlew.bat :core:test --tests "com.edgecam.core.raw.*" --tests "com.edgecam.core.FramePairingTest"`. Expected: unresolved references.
- [ ] **Step 3: Implement both objects.**
- [ ] **Step 4: Run to verify pass.** Expected: 4 tests pass.
- [ ] **Step 5: Commit.** `git commit -m "feat(core): RAW10 unpacker and frame pairing"`

---

### Task 4: Schemas and file stores (`core`)

**Files:**
- Create: `core/src/main/kotlin/com/edgecam/core/BurstManifest.kt`, `DeviceProfile.kt`, `ProfileStore.kt`, `BurstStore.kt` (same package directory `com/edgecam/core/`)
- Test: `core/src/test/kotlin/com/edgecam/core/BurstManifestTest.kt`, `DeviceProfileTest.kt`, `ProfileStoreTest.kt`, `BurstStoreTest.kt`

**Interfaces:**
- Produces:

  ```kotlin
  @Serializable enum class Verdict { @SerialName("works") WORKS, @SerialName("does_not_work") DOES_NOT_WORK, @SerialName("inconclusive") INCONCLUSIVE }
  @Serializable enum class VerdictSource { @SerialName("phone") PHONE, @SerialName("pc") PC }
  @Serializable data class TestResult(val verdict: Verdict, val source: VerdictSource = VerdictSource.PHONE, val reason: String? = null,
      val evidence: JsonObject = JsonObject(emptyMap()), val configuration: JsonObject = JsonObject(emptyMap()))
  @Serializable data class CameraProfile(val advertised: JsonObject, val tests: Map<String, TestResult> = emptyMap())
  @Serializable data class DeviceProfile(val schemaVersion: Int = 1, val generatedAt: String, val appVersion: String, val model: String,
      val buildFingerprint: String, val apiLevel: Int, val cameras: Map<String, CameraProfile>, val thermalSources: Map<String, Boolean> = emptyMap())
  @Serializable data class ProfileOverrides(val buildFingerprint: String, val cameras: Map<String, Map<String, TestResult>>)

  object ProbeTestNames { const val LONG_EXPOSURE = "longExposure"; const val FULL_RES_RAW = "fullResRaw"; const val FULL_RES_RAW_DETAIL = "fullResRawDetail"
      const val IN_SENSOR_HDR = "inSensorHdr"; const val BURST_RATE = "burstRate"; const val RAW_IS_CLEAN = "rawIsClean"
      const val HAL_HOT_PIXEL = "halHotPixelCorrection"; const val OIS = "ois"; const val TEMPERATURE_ACCESS = "temperatureAccess"; const val CLOCK_CHECK = "clockCheck" }

  object DeviceProfileJson {
      fun encode(profile: DeviceProfile): String; fun decode(text: String): DeviceProfile
      fun decodeOverrides(text: String): ProfileOverrides
      /** Override results replace same-named tests with source forced to PC. Returns profile unchanged if fingerprints differ. */
      fun merge(profile: DeviceProfile, overrides: ProfileOverrides): DeviceProfile
      fun needsReprobe(profile: DeviceProfile, currentFingerprint: String): Boolean
  }

  class ProfileStore(private val dir: File) {       // device_profile.json and profile_overrides.json in dir
      fun load(): DeviceProfile?                     // merged with overrides when present
      fun save(profile: DeviceProfile)               // temp file then rename
      fun saveTest(cameraId: String, name: String, result: TestResult)   // IllegalStateException if no profile or unknown camera
      fun savedTests(cameraId: String): Set<String>  // from the unmerged profile
  }

  @Serializable data class GyroSample(val timestampNs: Long, val x: Float, val y: Float, val z: Float)
  @Serializable data class TemperatureSample(val timestampNs: Long, val source: String, val value: Float)
  @Serializable data class RequestedSettings(val frameCount: Int, val manual: Boolean, val exposureTimeNs: Long? = null, val iso: Int? = null,
      val frameDurationNs: Long? = null, val hotPixelMode: Int = 0, val extraTags: Map<String, String> = emptyMap())
  @Serializable data class FrameEntry(val file: String?, val complete: Boolean, val dropped: Boolean, val sensorTimestampNs: Long,
      val exposureTimeNs: Long? = null, val iso: Int? = null, val frameDurationNs: Long? = null, val focusDistanceDioptres: Float? = null,
      val lensState: Int? = null, val noiseProfile: List<Double>? = null, val blackLevel: List<Int>? = null, val dynamicBlackLevel: List<Float>? = null,
      val whiteLevel: Int? = null, val dynamicWhiteLevel: Int? = null, val colorGains: List<Float>? = null, val colorTransform: List<Float>? = null,
      val neutralPoint: List<Float>? = null, val shadingFile: String? = null, val rollingShutterSkewNs: Long? = null,
      val aeState: Int? = null, val awbState: Int? = null, val afState: Int? = null, val oisMode: Int? = null, val vendorTags: Map<String, String> = emptyMap())
  @Serializable data class BurstManifest(val schemaVersion: Int = 1, val appVersion: String, val model: String, val buildFingerprint: String,
      val cameraId: String, val captureFormat: String, val width: Int, val height: Int, val cfa: String, val requested: RequestedSettings,
      val profileGeneratedAt: String? = null, val frames: List<FrameEntry>, val gyro: List<GyroSample>, val temperatures: List<TemperatureSample>)
  object BurstManifestJson { fun encode(m: BurstManifest): String; fun decode(text: String): BurstManifest }   // ignoreUnknownKeys = true

  class InsufficientSpaceException(val neededBytes: Long, val availableBytes: Long) : Exception()
  class BurstStore(private val root: File, private val usableSpace: () -> Long = { root.usableSpace }) {
      fun requireSpace(frameCount: Int, bytesPerFrame: Long)     // needs frameCount * bytesPerFrame * 1.1
      fun newBurstFolder(now: LocalDateTime): File               // root/yyyy-MM-dd_HH-mm-ss, then _2, _3 ... if taken; created
      fun frameFile(folder: File, index: Int): File              // frame_00.dng
      fun writeShading(folder: File, index: Int, map: FloatArray): String   // shading_00.bin, little-endian float32; returns file name
      fun writeManifest(folder: File, manifest: BurstManifest)   // burst.json, temp file then rename
  }
  ```
  `captureFormat` is `"RAW16"` or `"RAW10"`; `cfa` is one of `"RGGB"`, `"GRBG"`, `"GBRG"`, `"BGGR"`.

- [ ] **Step 1: Write the failing tests.** Use `TemporaryFolder`. Assertions:
  - `BurstManifestTest.roundTrip_preservesEveryField`: encode then decode a manifest with two frames (one `complete = false`, one `dropped = true`), two gyro samples and one temperature sample; `assertEquals(original, decoded)`.
  - `BurstManifestTest.decode_ignoresUnknownFields`: decoding JSON with an extra top-level key `"futureField": 1` succeeds.
  - `DeviceProfileTest.verdictsSerialiseAsSpecStrings`: encoded JSON contains `"works"`, `"does_not_work"`, `"inconclusive"` for the three values.
  - `DeviceProfileTest.merge_replacesTestAndMarksPcSource`: profile has `ois = INCONCLUSIVE/PHONE`; overrides with the same fingerprint set `ois = WORKS`; merged `ois.verdict == WORKS` and `ois.source == PC`; other tests unchanged.
  - `DeviceProfileTest.merge_ignoresStaleFingerprint`: overrides fingerprint `"old"`, profile `"new"`; `assertEquals(profile, merged)`.
  - `DeviceProfileTest.needsReprobe_onFingerprintChange`: true for a different fingerprint, false for the same.
  - `ProfileStoreTest.saveTest_persistsImmediately_andSurvivesReload`: after `save(profile)` and `saveTest("0", "burstRate", r)`, a new `ProfileStore(dir).load()!!.cameras["0"]!!.tests["burstRate"] == r`, and `savedTests("0") == setOf("burstRate")`.
  - `ProfileStoreTest.saveTest_withoutProfile_throws`: `assertFailsWith<IllegalStateException>`.
  - `ProfileStoreTest.load_mergesOverridesFile`: write `profile_overrides.json` with a matching fingerprint; `load()` shows the PC result; `savedTests` does not include it.
  - `BurstStoreTest.requireSpace_refusesWithAmounts`: `BurstStore(root) { 100L }.requireSpace(10, 10)` throws `InsufficientSpaceException` with `neededBytes == 110L` and `availableBytes == 100L`; with `{ 110L }` it does not throw.
  - `BurstStoreTest.newBurstFolder_isUniqueWithinOneSecond`: two calls with the same `LocalDateTime.of(2026, 10, 6, 21, 14, 3)` return `2026-10-06_21-14-03` and `2026-10-06_21-14-03_2`; both exist.
  - `BurstStoreTest.writeShading_isLittleEndianFloat32`: writing `floatArrayOf(1f, 2.5f)` produces 8 bytes that read back as those values little-endian; returned name for index 3 is `shading_03.bin`.
- [ ] **Step 2: Run to verify failure.** Run: `.\gradlew.bat :core:test --tests "com.edgecam.core.*Test"`. Expected: unresolved references.
- [ ] **Step 3: Implement the four files.**
- [ ] **Step 4: Run to verify pass.** Expected: 12 new tests pass.
- [ ] **Step 5: Commit.** `git commit -m "feat(core): burst manifest, device profile and file stores"`

---

### Task 5: Long exposure verdict rule (`core`)

**Files:**
- Create: `core/src/main/kotlin/com/edgecam/core/verdicts/LongExposureVerdict.kt`
- Test: `core/src/test/kotlin/com/edgecam/core/verdicts/LongExposureVerdictTest.kt`

**Interfaces:**
- Produces:

  ```kotlin
  /** One ladder step: two frames at requestedNs, compared with a frame at referenceNs (half the step) shot at the same ISO. Signals are patch mean minus black level, in DN. */
  data class ExposureStep(val requestedNs: Long, val reportedNs: Long, val frameGapNs: Long, val signal: Double,
      val referenceNs: Long, val referenceSignal: Double, val patchMeanFractionOfWhite: Double)
  data class StepOutcome(val requestedNs: Long, val verdict: Verdict, val reason: String?)
  data class LongExposureOutcome(val steps: List<StepOutcome>, val maxWorkingExposureNs: Long)

  object LongExposureVerdict {
      const val REPORT_TOLERANCE = 0.05; const val GAP_MIN_FRACTION = 0.95; const val SIGNAL_TOLERANCE = 0.15
      const val MAX_PATCH_FRACTION = 0.80; const val MIN_REFERENCE_SIGNAL_DN = 16.0
      /** baseNs is the longest advertised exposure, which is taken as working. Steps are evaluated in ascending order; a step can only work if every shorter step worked. */
      fun evaluate(baseNs: Long, steps: List<ExposureStep>): LongExposureOutcome
  }
  ```
  Reasons, exact strings: `"reported exposure differs from request"`, `"frame spacing shorter than exposure"`, `"signal did not scale with exposure"`, `"scene too bright"`, `"scene too dark"`, `"shorter step did not work"`.

- [ ] **Step 1: Write the failing tests.** Helper `step(t, reported = t, gap = t, ratio = 2.0, ref = 100.0, frac = 0.3)` builds a step with `referenceNs = t / 2` and `signal = ref * ratio`. With `base = 250_000_000L` and `s(n) = base shl n`:
  - `allStepsScale_maxIsLongest`: steps `s(1)..s(7)` all default; every verdict `WORKS`; `maxWorkingExposureNs == s(7)`.
  - `halClampsSilently_fails`: step `s(1)` with `ratio = 1.0`; `DOES_NOT_WORK`, reason `"signal did not scale with exposure"`; `maxWorkingExposureNs == base`.
  - `signalTolerance_bothSides`: `ratio = 2.28` works (14% over); `ratio = 2.32` fails; `ratio = 1.72` works; `ratio = 1.68` fails.
  - `reportedExposureTolerance_bothSides`: `reported = t * 1.04` works; `reported = t * 0.94` fails with `"reported exposure differs from request"`.
  - `frameGap_bothSides`: `gap = t * 0.96` works; `gap = t * 0.94` fails with `"frame spacing shorter than exposure"`.
  - `saturatedPatch_isInconclusive`: `frac = 0.85` gives `INCONCLUSIVE`, `"scene too bright"`.
  - `weakReference_isInconclusive`: `ref = 10.0` gives `INCONCLUSIVE`, `"scene too dark"`.
  - `laterStepsCannotWorkAfterAFailure`: `s(1)` fails, `s(2)` has perfect numbers; `s(2)` is `DOES_NOT_WORK` with `"shorter step did not work"`; max is `base`.
  - `inconclusiveStepDoesNotExtendMax`: `s(1)` works, `s(2)` inconclusive, `s(3)` perfect; `s(3)` is `INCONCLUSIVE` with `"shorter step did not work"`; max is `s(1)`.
- [ ] **Step 2: Run to verify failure.** Run: `.\gradlew.bat :core:test --tests "com.edgecam.core.verdicts.LongExposureVerdictTest"`.
- [ ] **Step 3: Implement `evaluate`.** Check order within a step: saturation, weak reference, reported exposure, frame gap, signal ratio. A step after a failed step is `DOES_NOT_WORK`; a step after an inconclusive step (with no failure before it) is `INCONCLUSIVE`.
- [ ] **Step 4: Run to verify pass.** Expected: 9 tests pass.
- [ ] **Step 5: Commit.** `git commit -m "feat(core): long exposure verdict rule"`

---

### Task 6: Remaining verdict rules (`core`)

**Files:**
- Create in `core/src/main/kotlin/com/edgecam/core/verdicts/`: `BurstRateVerdict.kt`, `IspVerdict.kt`, `HotPixelVerdict.kt`, `InSensorHdrVerdict.kt`, `ClockVerdict.kt`
- Test: one `*Test.kt` per file in `core/src/test/kotlin/com/edgecam/core/verdicts/`

**Interfaces:**
- Produces:

  ```kotlin
  data class BurstRateOutcome(val fps: Double, val dropped: Int, val verdict: Verdict)
  object BurstRateVerdict {
      /** fps = 1e9 / median interval. dropped = intervals over 1.5 x median, plus expectedFrames minus received. WORKS if fps >= 28.0 and dropped == 0. INCONCLUSIVE with fewer than 2 timestamps. */
      fun evaluate(timestampsNs: List<Long>, expectedFrames: Int): BurstRateOutcome
      /** "RAW16" if raw16WithPreview works; else "RAW10" if raw10WithPreview works; else "RAW16". */
      fun defaultFormat(raw16WithPreview: BurstRateOutcome, raw10WithPreview: BurstRateOutcome): String
  }

  /** One entry per ISO and colour plane. varianceRatio is measured / predicted from the flat set (null if the flat set could not reach range). */
  data class IsoPlaneMeasurement(val iso: Int, val plane: Int, val darkSignalDn: Double, val varianceRatio: Double?,
      val corrH: Double, val corrV: Double, val emptyBinShare: Double, val clippedBelowBlack: Boolean)
  data class IspOutcome(val verdict: Verdict, val reason: String?, val denoisedIsos: List<Int>, val sharpenedIsos: List<Int>,
      val clippedIsos: List<Int>, val digitalGainFromIso: Int?)
  object IspVerdict {
      const val MIN_VARIANCE_RATIO = 0.7; const val CORRELATION_LIMIT = 0.05; const val EMPTY_BIN_LIMIT = 0.20; const val MAX_DARK_SIGNAL_DN = 19.0
      fun evaluate(measurements: List<IsoPlaneMeasurement>): IspOutcome
      fun shadingApplied(cornerToCentreRatio: Double): Boolean   // ratio >= 0.9
  }

  enum class HotPixelFinding { HAL_CORRECTS_WHEN_ASKED, NO_DIFFERENCE, UNDETERMINED }
  object HotPixelVerdict {
      /** darkSignalDn over 19.0 gives UNDETERMINED "dark frames are not dark". */
      fun evaluate(offCount: Int, onCount: Int, darkSignalDn: Double): Triple<Verdict, HotPixelFinding, String?>
  }
  object InSensorHdrVerdict {
      /** errorCode non-null: DOES_NOT_WORK "session failed". Otherwise WORKS if mean or variance differs from baseline by more than 10%, or either flag is true; else DOES_NOT_WORK "no effect". */
      fun evaluate(errorCode: Int?, baselineMean: Double, mean: Double, baselineVariance: Double, variance: Double,
          whiteLevelChanged: Boolean, vendorHdrReported: Boolean): Pair<Verdict, String?>
  }
  object ClockVerdict { fun evaluate(cameraMinusNowNs: Long, gyroMinusNowNs: Long): Verdict }   // WORKS if both absolute values <= 1_000_000_000
  ```
  `IspVerdict.evaluate` rules: any `darkSignalDn > 19.0` gives `INCONCLUSIVE`, reason `"dark frames are not dark"`. Any NaN in `corrH`, `corrV` or `varianceRatio` gives `INCONCLUSIVE`, reason `"degenerate frames"`. An ISO is denoised if any plane has `varianceRatio < 0.7`, `corrH > 0.05` or `corrV > 0.05`; sharpened if any plane has `corrH < -0.05` or `corrV < -0.05`; clipped if any plane has `clippedBelowBlack`. `digitalGainFromIso` is the lowest ISO with any `emptyBinShare > 0.20`; it does not affect the verdict. `WORKS` if the three lists are empty, else `DOES_NOT_WORK`.
  `HotPixelVerdict` mapping: `HAL_CORRECTS_WHEN_ASKED` (off >= 20 and off >= 2 x on) gives `WORKS`; `NO_DIFFERENCE` (both >= 20 and `|off - on| <= 0.2 * max(off, on)`) gives `DOES_NOT_WORK`; everything else `INCONCLUSIVE`.

- [ ] **Step 1: Write the failing tests.**
  - `BurstRateVerdictTest`: 30 timestamps 33_333_333 ns apart give `fps` 30.0 ± 0.01, `dropped == 0`, `WORKS`. Removing the 10th timestamp with `expectedFrames = 30` gives `dropped == 2` (one long interval, one missing frame) and `DOES_NOT_WORK`. Intervals of 40 ms give 25 fps, `DOES_NOT_WORK`. One timestamp gives `INCONCLUSIVE`. `defaultFormat` returns `"RAW16"`, `"RAW10"`, `"RAW16"` for (works, any), (fails, works), (fails, fails).
  - `IspVerdictTest`: a clean set (ratio 1.0, correlations 0.01, share 0.0, dark 0.5, no clipping) at ISOs 100 and 1600, four planes each, gives `WORKS`. Then one change at a time on ISO 1600 plane 2: `varianceRatio = 0.69` gives `DOES_NOT_WORK`, `denoisedIsos == [1600]`; `0.71` gives `WORKS`; `corrH = 0.06` denoised; `corrV = -0.06` gives `sharpenedIsos == [1600]`; `clippedBelowBlack = true` gives `clippedIsos == [1600]`; `emptyBinShare = 0.21` gives `WORKS` with `digitalGainFromIso == 1600`; `darkSignalDn = 25.0` gives `INCONCLUSIVE` `"dark frames are not dark"`; `corrH = Double.NaN` gives `INCONCLUSIVE` `"degenerate frames"`; `varianceRatio = null` on every plane of an ISO gives `WORKS` (flat set unavailable is not evidence of processing). `shadingApplied(0.9)` true, `shadingApplied(0.89)` false.
  - `HotPixelVerdictTest`: (40, 10, 1.0) `WORKS`/`HAL_CORRECTS_WHEN_ASKED`; (40, 35, 1.0) `DOES_NOT_WORK`/`NO_DIFFERENCE`; (40, 25, 1.0) `INCONCLUSIVE`; (5, 3, 1.0) `INCONCLUSIVE`; (40, 10, 30.0) `INCONCLUSIVE` with `"dark frames are not dark"`.
  - `InSensorHdrVerdictTest`: errorCode 3 gives `DOES_NOT_WORK` `"session failed"`; identical stats and false flags give `DOES_NOT_WORK` `"no effect"`; mean 100 to 111 gives `WORKS`; mean 100 to 109 with variance 50 to 50 gives `"no effect"`; `whiteLevelChanged = true` alone gives `WORKS`.
  - `ClockVerdictTest`: (0.5 s, -0.5 s) `WORKS`; (1.5 s, 0) `DOES_NOT_WORK`.
- [ ] **Step 2: Run to verify failure.** Run: `.\gradlew.bat :core:test --tests "com.edgecam.core.verdicts.*"`.
- [ ] **Step 3: Implement the five files.**
- [ ] **Step 4: Run to verify pass.** Expected: all `verdicts` tests pass.
- [ ] **Step 5: Commit.** `git commit -m "feat(core): burst rate, ISP, hot pixel, in-sensor HDR and clock verdict rules"`

---

### Task 7: Probe runner (`core`)

**Files:**
- Create: `core/src/main/kotlin/com/edgecam/core/probe/ProbeRunner.kt`
- Test: `core/src/test/kotlin/com/edgecam/core/probe/ProbeRunnerTest.kt`

**Interfaces:**
- Consumes: `ProfileStore`, `TestResult`, `Verdict` (Task 4).
- Produces:

  ```kotlin
  open class ProbeFailure(val code: Int?, message: String) : Exception(message)
  interface ProbeTest {
      val name: String
      val timeoutMs: Long
      /** awaitSetup shows an instruction and suspends until the user confirms. A test may call it several times. */
      suspend fun run(cameraId: String, awaitSetup: suspend (instruction: String) -> Unit): TestResult
  }
  sealed interface ProbeState {
      data object Idle : ProbeState
      data class AwaitingSetup(val test: String, val instruction: String) : ProbeState
      data class Running(val test: String, val index: Int, val total: Int) : ProbeState
      data object PausedThermal : ProbeState
      data class Done(val cameraId: String) : ProbeState
  }
  class ProbeRunner(private val tests: List<ProbeTest>, private val store: ProfileStore, private val thermalSevere: StateFlow<Boolean>) {
      val state: StateFlow<ProbeState>
      /** resume = true skips tests that already have a saved result for this camera. */
      suspend fun runAll(cameraId: String, resume: Boolean)
      fun confirmSetup()
  }
  ```
  Time spent waiting in `awaitSetup` or paused for thermal does not count against `timeoutMs`.

- [ ] **Step 1: Write the failing tests** with `kotlinx-coroutines-test` (`runTest`, virtual time) and a real `ProfileStore` in a `TemporaryFolder` holding a profile with camera `"0"`. A `fake(name, timeoutMs = 1000) { ... }` helper builds a `ProbeTest`.
  - `savesEachResultAsSoonAsItFinishes`: two tests; the second suspends forever; after advancing until the first finishes, `store.savedTests("0") == setOf("first")`.
  - `timeout_isInconclusive_andNextTestRuns`: a test that delays 5000 ms with `timeoutMs = 1000` is saved as `INCONCLUSIVE` with `reason == "timeout"`; the next test's result is saved.
  - `probeFailure_isDoesNotWorkWithCode`: throwing `ProbeFailure(4, "camera device error")` saves `DOES_NOT_WORK` with `evidence["errorCode"] == JsonPrimitive(4)` and `reason == "camera device error"`.
  - `unexpectedException_isInconclusive_notACrash`: throwing `IllegalStateException("boom")` saves `INCONCLUSIVE` with a reason containing `"IllegalStateException"` and `"boom"`; `runAll` completes.
  - `resume_skipsSavedTests`: with `"first"` already saved, `runAll("0", resume = true)` does not invoke the first fake; `resume = false` invokes both.
  - `cancellation_writesNoVerdictForTheInterruptedTest`: cancel the job while the second test is suspended; `savedTests("0") == setOf("first")`.
  - `awaitSetup_suspendsUntilConfirmed_andIsNotTimed`: a test calling `awaitSetup("Cover the lens")` puts `state` at `AwaitingSetup("t", "Cover the lens")`; advancing virtual time by 10× `timeoutMs` leaves it there; after `confirmSetup()` the test finishes with its own result.
  - `thermalSevere_pausesBetweenTests`: with `thermalSevere.value = true` before the second test, `state == PausedThermal` and the second fake is not invoked; setting it to false lets it run.
  - `finishesInDoneState`: `state.value == ProbeState.Done("0")` after `runAll`.
- [ ] **Step 2: Run to verify failure.** Run: `.\gradlew.bat :core:test --tests "com.edgecam.core.probe.ProbeRunnerTest"`.
- [ ] **Step 3: Implement `ProbeRunner`.** Rethrow `CancellationException` without saving.
- [ ] **Step 4: Run to verify pass.** Expected: 9 tests pass.
- [ ] **Step 5: Commit.** `git commit -m "feat(core): probe runner with timeouts, resume and thermal pause"`

---

### Task 8: Advertised values and the diagnostic screen (`camera`, `app`)

**Files:**
- Create in `camera/src/main/java/com/edgecam/camera/`: `ValueJson.kt`, `VendorTags.kt`, `CharacteristicsDumper.kt`, `CameraRoles.kt`, `AdvertisedProfile.kt`
- Create: `app/src/main/java/com/edgecam/app/ProbeScreen.kt`, `app/src/main/java/com/edgecam/app/PermissionGate.kt`; modify `MainActivity.kt`
- Test: `camera/src/androidTest/java/com/edgecam/camera/CharacteristicsDumperTest.kt`

**Interfaces:**
- Consumes: `DeviceProfile`, `CameraProfile`, `ProfileStore` (Task 4).
- Produces:

  ```kotlin
  object ValueJson { fun toJson(value: Any?): JsonElement }   // primitives, arrays, Range, Size, SizeF, Rational, Rect, ColorSpaceTransform (9 doubles), BlackLevelPattern (4 ints), StreamConfigurationMap ({format: [{w, h, minFrameDurationNs, stallNs}]}); anything else as toString()
  object VendorTags {
      const val MOTO_EXPOSURE_RANGE = "com.lenovo.moto.sensor.info.exposureTimeRange"          // long[2]
      const val MOTO_IS_MOTCAMERA2 = "com.lenovo.moto.clientapp.is_motcamera2"                // byte
      const val QTI_SELECT_PRIORITY = "org.codeaurora.qcamera3.iso_exp_priority.select_priority"      // int; 1 = exposure-time priority
      const val QTI_USE_ISO_EXP_PRIORITY = "org.codeaurora.qcamera3.iso_exp_priority.use_iso_exp_priority"  // long; exposure time in ns under that priority
      const val QTI_ENABLE_SHDR = "org.codeaurora.qcamera3.sessionParameters.EnableSHDR"       // int
      const val QTI_IN_SENSOR_SHDR = "org.codeaurora.qcamera3.sessionParameters.inSensorSHDRMode"   // byte
      const val QTI_ENABLE_HDR_DCG = "org.codeaurora.qcamera3.sessionParameters.EnableHDRDCGMode"   // int
      const val QTI_NUM_HDR_EXPOSURE = "org.codeaurora.qcamera3.sessionParameters.numHDRexposure"   // int
      fun <T> characteristic(c: CameraCharacteristics, name: String, type: Class<T>): T?          // null if absent or unreadable
      fun hasRequestKey(c: CameraCharacteristics, name: String): Boolean
      fun hasSessionKey(c: CameraCharacteristics, name: String): Boolean
      /** Returns false, leaving the builder unchanged, if the key is not listed for this camera. */
      fun <T> setIfAvailable(c: CameraCharacteristics, builder: CaptureRequest.Builder, name: String, type: Class<T>, value: T): Boolean
      fun resultTags(result: CaptureResult, prefixes: List<String>): Map<String, String>          // vendor result keys under the prefixes, values via ValueJson
  }
  class CharacteristicsDumper(private val manager: CameraManager) {
      fun cameraIds(): List<String>                    // cameraIdList plus any physical IDs, de-duplicated
      fun characteristics(cameraId: String): CameraCharacteristics
      fun dump(cameraId: String): JsonObject           // every key by name, plus "_requestKeys", "_resultKeys", "_sessionKeys" (lists of names)
      fun summary(cameraId: String): List<Pair<String, String>>   // the items in spec section 3, in that order, as label and display text
  }
  data class Roles(val main: String, val ultrawide: String?, val front: String?)
  object CameraRoles { fun resolve(dumper: CharacteristicsDumper): Roles }   // main = back camera with the largest SENSOR_INFO_PHYSICAL_SIZE area; ultrawide = the other back camera with the shortest focal length
  object AdvertisedProfile {
      /** Builds a profile from a fresh dump. Keeps existing test results per camera when existing.buildFingerprint equals the current one; drops them otherwise. */
      fun build(dumper: CharacteristicsDumper, appVersion: String, existing: DeviceProfile?, thermalSources: Map<String, Boolean>): DeviceProfile
  }
  ```
  The QTI priority meanings come from Qualcomm's public sample camera source. The long exposure test's signal rule decides whether they have any effect, so a wrong meaning shows up as `does_not_work`, not as a false pass.

- [ ] **Step 1: Write the failing instrumented tests.**

  ```kotlin
  @RunWith(AndroidJUnit4::class) class CharacteristicsDumperTest {
      private val manager = ApplicationProvider.getApplicationContext<Context>().getSystemService(CameraManager::class.java)
      private val dumper = CharacteristicsDumper(manager)
      @Test fun cameraIds_coverEveryReportedCamera() { assertTrue(dumper.cameraIds().containsAll(manager.cameraIdList.toList())); assertTrue(dumper.cameraIds().isNotEmpty()) }
      @Test fun dump_holdsStandardKeysAndKeyLists_andSerialises() = dumper.cameraIds().forEach { id ->
          val d = dumper.dump(id)
          listOf("android.info.supportedHardwareLevel", "android.sensor.info.exposureTimeRange", "_requestKeys", "_resultKeys", "_sessionKeys").forEach { assertTrue("$id missing $it", it in d) }
          assertEquals(d, Json.parseToJsonElement(d.toString()))
      }
      @Test fun dump_exposureRangeMatchesCharacteristics() = dumper.cameraIds().forEach { id ->
          val r = dumper.characteristics(id).get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)!!
          assertEquals(JsonArray(listOf(JsonPrimitive(r.lower), JsonPrimitive(r.upper))), dumper.dump(id)["android.sensor.info.exposureTimeRange"])
      }
      @Test fun vendorCharacteristic_readsLongArrayWhenPresent() {
          val c = dumper.characteristics(CameraRoles.resolve(dumper).main)
          assumeTrue(VendorTags.MOTO_EXPOSURE_RANGE in dumper.dump(CameraRoles.resolve(dumper).main))
          val range = VendorTags.characteristic(c, VendorTags.MOTO_EXPOSURE_RANGE, LongArray::class.java)!!
          assertEquals(2, range.size); assertTrue(range[1] >= range[0])
      }
      @Test fun roles_mainIsBackFacingWithLargestSensor() {
          val roles = CameraRoles.resolve(dumper)
          assertEquals(CameraMetadata.LENS_FACING_BACK, dumper.characteristics(roles.main).get(CameraCharacteristics.LENS_FACING))
          assertNotEquals(roles.main, roles.ultrawide)
      }
      @Test fun summary_listsRawSizesForRawCameras() {
          val labels = dumper.summary(CameraRoles.resolve(dumper).main).map { it.first }
          assertTrue(labels.containsAll(listOf("Hardware level", "RAW sizes", "Exposure range", "ISO range", "OIS modes", "Ultra HDR (JPEG_R)")))
      }
  }
  ```
- [ ] **Step 2: Run to verify failure.** Run: `.\gradlew.bat :camera:connectedDebugAndroidTest`. Expected: compilation fails.
- [ ] **Step 3: Implement the five `camera` files.** Vendor keys are built with the public `CameraCharacteristics.Key(name, type)` and `CaptureRequest.Key(name, type)` constructors.
- [ ] **Step 4: Run to verify pass.** Expected: 6 tests pass on the phone.
- [ ] **Step 5: Build `ProbeScreen` and `PermissionGate`.** `PermissionGate` requests `CAMERA`; if denied it shows "EdgeCam needs the camera permission to read camera capabilities and capture frames." with a button "Open app settings". `ProbeScreen` shows a camera picker, the summary rows for the picked camera, the full dump in a scrollable list, and a button "Save advertised values" that writes the profile through `AdvertisedProfile.build` and `ProfileStore.save`, then shows "Saved advertised values".
- [ ] **Step 6: Verify on the phone.**

  Run: `.\gradlew.bat :app:installDebug; adb shell pm revoke com.edgecam.app android.permission.CAMERA; adb shell am start -n com.edgecam.app/.MainActivity`
  Expected: the permission explanation is shown. Grant the permission, tap "Save advertised values", then confirm `device_profile.json` exists in the app's files folder and contains one entry per ID in `cameraIds()`.
- [ ] **Step 7: Commit.** `git commit -m "feat: advertised-value dump, vendor tag access and diagnostic screen"`

---

### Task 9: Gyro and temperature logging (`camera`)

**Files:**
- Create: `camera/src/main/java/com/edgecam/camera/GyroRecorder.kt`, `camera/src/main/java/com/edgecam/camera/ThermalMonitor.kt`
- Test: `camera/src/androidTest/java/com/edgecam/camera/SensorLoggingTest.kt`

**Interfaces:**
- Consumes: `GyroSample`, `TemperatureSample` (Task 4).
- Produces:

  ```kotlin
  class GyroRecorder(context: Context) {       // TYPE_GYROSCOPE at SENSOR_DELAY_FASTEST, ring buffer of the last 20 s
      fun start(); fun stop()
      fun samples(fromNs: Long, toNs: Long): List<GyroSample>   // inclusive, ascending
      fun latestTimestampNs(): Long?
  }
  class ThermalMonitor(context: Context) {
      /** Tries each source once. Keys: "thermalStatus", "thermalHeadroom", "battery", "hardwareProperties", "sysfsThermal". True if it returned a value. */
      fun probeSources(): Map<String, Boolean>
      fun start(); fun stop()                    // samples every working source once a second; ring buffer of the last hour
      fun samples(fromNs: Long, toNs: Long): List<TemperatureSample>   // timestamps in elapsedRealtimeNanos
      val severe: StateFlow<Boolean>             // PowerManager thermal status >= THERMAL_STATUS_SEVERE
  }
  ```
  `thermalStatus` samples carry the status integer as the value; `thermalHeadroom` uses `getThermalHeadroom(0)`; `battery` is degrees Celsius.

- [ ] **Step 1: Write the failing instrumented tests.**
  - `gyro_deliversMonotonicSamplesInWindow`: start, wait 1 s, read `samples(now - 1 s, now)`; at least 50 samples; timestamps strictly increasing; all within the window; `latestTimestampNs()` within 100 ms of `SystemClock.elapsedRealtimeNanos()`.
  - `gyro_stopStopsDelivery`: after `stop()` and a 300 ms wait, `latestTimestampNs()` is unchanged over a further 300 ms.
  - `thermal_probeSourcesReportsEverySource_withoutThrowing`: the map has exactly the five keys; `battery` is true.
  - `thermal_samplesOncePerSecond`: start, wait 3.5 s; `battery` has 3 or 4 samples with values between 0 and 80.
- [ ] **Step 2: Run to verify failure.** Run: `.\gradlew.bat :camera:connectedDebugAndroidTest "-Pandroid.testInstrumentationRunnerArguments.class=com.edgecam.camera.SensorLoggingTest"`.
- [ ] **Step 3: Implement both classes.** Sources that throw or return NaN are recorded as false and not sampled.
- [ ] **Step 4: Run to verify pass.** Expected: 4 tests pass.
- [ ] **Step 5: Commit.** `git commit -m "feat(camera): gyro recorder and thermal monitor"`

---

### Task 10: Session control, burst capture and DNG writing (`camera`, `app`)

**Files:**
- Create in `camera/src/main/java/com/edgecam/camera/`: `CameraFailure.kt`, `CameraSessionController.kt`, `DngWriter.kt`, `BurstCapturer.kt`
- Create: `app/src/main/java/com/edgecam/app/CaptureScreen.kt`; modify `MainActivity.kt` (two tabs: Probe, Capture)
- Test: `camera/src/androidTest/java/com/edgecam/camera/BurstCapturerTest.kt`

**Interfaces:**
- Consumes: `RawFrame`, `Raw10Unpacker`, `FramePairing`, `BurstStore`, `BurstManifest`, `ProbeFailure`, `GyroRecorder`, `ThermalMonitor`, `VendorTags`, `CharacteristicsDumper`.
- Produces:

  ```kotlin
  class CameraFailure(code: Int?, message: String) : ProbeFailure(code, message)   // code is the Camera2 error or failure-reason code when there is one

  data class RawStreamSpec(val format: Int, val width: Int, val height: Int)       // format: ImageFormat.RAW_SENSOR or ImageFormat.RAW10
  class CameraSessionController(context: Context, val cameraId: String) : Closeable {
      val characteristics: CameraCharacteristics
      suspend fun open()                                                            // throws CameraFailure
      /** sessionParameters is applied to the session-parameter request (vendor session keys go here). */
      suspend fun configure(raw: RawStreamSpec, preview: Surface?, sessionParameters: (CaptureRequest.Builder) -> Unit = {})
      suspend fun awaitConverged(timeoutMs: Long = 5_000): TotalCaptureResult       // repeating preview-template request targeting the preview (or RAW if no preview) until AE and AWB converge and AF is focused or inactive
      /** Submits the requests as one burst to the RAW target. onFrame is called per frame in arrival order with a 16-bit frame that is recycled when the callback returns. Throws CameraFailure on timeout or device error. */
      suspend fun captureBurst(build: (index: Int, CaptureRequest.Builder) -> Unit, frameCount: Int, timeoutMs: Long,
          onFrame: (timestampNs: Long, frame: RawFrame) -> Unit): BurstMetadata
      override fun close()                                                           // safe to call twice and after a failure
  }
  data class BurstMetadata(val results: List<TotalCaptureResult>, val failedTimestampsNs: List<Long>, val droppedFrameCount: Int)

  object DngWriter { fun write(out: File, characteristics: CameraCharacteristics, result: TotalCaptureResult, frame: RawFrame) }

  data class CaptureSettings(val cameraId: String, val frameCount: Int, val format: Int, val size: Size? = null,   // null = largest size for the format
      val manual: Boolean = false, val exposureTimeNs: Long? = null, val iso: Int? = null, val frameDurationNs: Long? = null,
      val hotPixelMode: Int = CameraMetadata.HOT_PIXEL_MODE_OFF, val withPreview: Boolean = true, val persist: Boolean = true,
      val sessionParameters: (CaptureRequest.Builder) -> Unit = {}, val requestExtras: (CaptureRequest.Builder) -> Unit = {},
      val extraTagsForManifest: Map<String, String> = emptyMap())
  data class CapturedBurst(val folder: File?, val manifest: BurstManifest)
  class BurstCapturer(context: Context, private val gyro: GyroRecorder, private val thermal: ThermalMonitor, private val store: BurstStore) {
      /** Runs the spec section 5 sequence. onFrame receives each frame with its capture result (null if the result is missing); the frame is recycled when the callback returns. Throws CameraFailure or InsufficientSpaceException. */
      suspend fun capture(settings: CaptureSettings, previewSurface: Surface? = null,
          onFrame: ((index: Int, frame: RawFrame, result: TotalCaptureResult?) -> Unit)? = null): CapturedBurst
  }
  ```
  Decisions:
  - Frames are copied out of each `Image` into direct `ByteBuffer`s (tightly packed, no row padding) and the `Image` is closed at once. RAW10 is unpacked with `Raw10Unpacker`. At most 8 copied frames wait for the writer; a frame arriving with 8 waiting is counted in `droppedFrameCount` and recorded with `dropped = true`.
  - `frameCount` over 30 is rejected with `IllegalArgumentException`.
  - `withPreview = true` and `previewSurface == null`: the capturer makes its own 1920x1080 `SurfaceTexture` surface.
  - Every burst request sets noise reduction off, edge off, the given hot pixel mode, lens shading map mode on, and `CONTROL_VIDEO_STABILIZATION_MODE` off. Manual mode sets `CONTROL_AE_MODE_OFF` with the given exposure and ISO; auto mode copies exposure, ISO, gains, transform and focus distance from the converged result into manual requests.
  - `DngWriter` uses `DngCreator.writeByteBuffer`; check its documentation for the required byte order and buffer position.
  - Burst timeout is `5 s + frameCount x max(frame duration, exposure) x 2`.
  - The `Activity` hosting a capture sets `FLAG_KEEP_SCREEN_ON`.

- [ ] **Step 1: Write the failing instrumented tests** with `GrantPermissionRule.grant(Manifest.permission.CAMERA)`, the main camera from `CameraRoles`, and a `BurstStore` on a fresh folder under `getExternalFilesDir`.
  - `threeFrameAutoBurst_writesDngsAndManifest`: `capture(CaptureSettings(main, 3, ImageFormat.RAW_SENSOR))`; the folder holds `frame_00.dng`, `frame_01.dng`, `frame_02.dng`, `burst.json` and three `shading_NN.bin`; the manifest decodes; `frames.size == 3`; all `complete`, none `dropped`; each frame has non-null `noiseProfile`, `exposureTimeNs`, `iso`; all three exposures and ISOs are equal; `ExifInterface(frame_00.dng)` reports `manifest.width` and `manifest.height`; `manifest.cfa` matches the characteristics; `gyro` is non-empty and spans from before the first frame's timestamp to after the last.
  - `manualBurst_usesRequestedExposureAndIso`: manual with the minimum ISO and 10 ms; every frame's reported exposure is within 5% of 10 ms and ISO equals the request.
  - `onFrame_deliversEveryFrameAtFullSize`: with `persist = false`, the callback fires 3 times with `frame.samples.remaining() == width * height`; `folder == null`.
  - `raw10Burst_matchesRaw16Size`: a 2-frame `ImageFormat.RAW10` burst writes DNGs of the same pixel size as RAW16; skipped with `assumeTrue` if RAW10 is not advertised.
  - `oversizeFrameCount_isRejected`: `frameCount = 31` throws `IllegalArgumentException`.
  - `insufficientSpace_refusesBeforeOpeningCamera`: a `BurstStore` with `usableSpace = { 0L }` makes `capture` throw `InsufficientSpaceException`.
  - `burstTimeout_raisesCameraFailure_andControllerClosesCleanly`: `CameraSessionController.captureBurst(..., frameCount = 3, timeoutMs = 1, ...)` throws `CameraFailure`; `close()` then returns without throwing, and a new controller for the same camera opens successfully.
- [ ] **Step 2: Run to verify failure.** Run: `.\gradlew.bat :camera:connectedDebugAndroidTest "-Pandroid.testInstrumentationRunnerArguments.class=com.edgecam.camera.BurstCapturerTest"`.
- [ ] **Step 3: Implement the four `camera` files.**
- [ ] **Step 4: Run to verify pass.** Expected: 7 tests pass (6 if RAW10 is skipped).
- [ ] **Step 5: Build `CaptureScreen`.** Preview, camera picker (main and ultrawide from `CameraRoles`), Auto/Manual switch with ISO and exposure fields limited to the advertised ranges, frame count 1 to 30, and a button "Capture burst". Messages: on success "Saved N frames to <folder name>"; on `InsufficientSpaceException` "Not enough space: needs X MB, Y MB free"; on `CameraFailure` "Camera error <code>: <message>".
- [ ] **Step 6: Verify on the phone.** Install, capture a 30-frame auto burst from the Capture tab, and confirm the folder lists 30 DNGs and `burst.json`.
- [ ] **Step 7: Commit.** `git commit -m "feat: Camera2 session control, RAW burst capture and DNG writing"`

---

### Task 11: Probe tests that need no scene, and the probe run UI (`camera`, `app`)

**Files:**
- Create in `camera/src/main/java/com/edgecam/camera/probe/tests/`: `BurstRateTest.kt`, `TemperatureAccessTest.kt`, `ClockCheckTest.kt`
- Create: `camera/src/main/java/com/edgecam/camera/probe/ProbeEnvironment.kt`, `camera/src/main/java/com/edgecam/camera/probe/ProbeTests.kt`; modify `app/.../ProbeScreen.kt`
- Test: `camera/src/androidTest/java/com/edgecam/camera/probe/NoSceneProbeTests.kt`

**Interfaces:**
- Consumes: `ProbeTest`, `ProbeRunner`, `BurstCapturer`, `CaptureSettings`, verdict rules from Task 6, `ThermalMonitor`, `GyroRecorder`.
- Produces:

  ```kotlin
  class ProbeEnvironment(val context: Context, val dumper: CharacteristicsDumper, val capturer: BurstCapturer,
      val gyro: GyroRecorder, val thermal: ThermalMonitor, val profiles: ProfileStore)
  object ProbeTests {
      /** Main camera: every test, in the order clockCheck, temperatureAccess, burstRate, longExposure, inSensorHdr, rawIsClean, halHotPixelCorrection, fullResRaw, ois. Ultrawide: clockCheck, burstRate, longExposure. Tasks 12 to 14 add their tests here. */
      fun forCamera(env: ProbeEnvironment, cameraId: String, roles: Roles): List<ProbeTest>
  }
  ```
  Each test class takes a `ProbeEnvironment` and implements `ProbeTest` with `name` from `ProbeTestNames`.

  Evidence keys:
  - `burstRate` (timeout 120 s): `raw16`, `raw16Preview`, `raw10`, `raw10Preview`, each `{fps, dropped, verdict}` or `{skipped: "format not advertised"}`; `defaultFormat`. Frames at 1/100 s, minimum frame duration for the format, 30 frames, `persist = false`. The test's own verdict is that of the `defaultFormat` configuration.
  - `temperatureAccess` (timeout 30 s): one key per source from `ThermalMonitor.probeSources()` plus `vendorResultTag`, each `{available, sample}`. `vendorResultTag` is true if any vendor result key from one captured frame has a name containing "temp" (case-insensitive); the matching names are listed. Verdict `WORKS` if `thermalHeadroom` or `battery` is available.
  - `clockCheck` (timeout 30 s): `cameraMinusNowNs`, `gyroMinusNowNs`; verdict from `ClockVerdict`.

- [ ] **Step 1: Write the failing instrumented tests.** Each runs the test's `run(main) {}` once and asserts on structure, not on the phone's capabilities:
  - `burstRate_reportsAllFourConfigurations`: evidence has the four configuration keys and `defaultFormat` in `{"RAW16", "RAW10"}`; each non-skipped configuration has `fps > 0`.
  - `temperatureAccess_reportsEverySource`: evidence has the six source keys; verdict is `WORKS` (battery temperature is always readable).
  - `clockCheck_reportsBothDeltas`: both keys present; verdict is not `INCONCLUSIVE`.
  - `forCamera_ultrawideGetsReducedList`: names for the ultrawide are exactly `[clockCheck, burstRate, longExposure]` once Task 12 lands; in this task assert it contains `clockCheck` and `burstRate` and does not contain `temperatureAccess`.
- [ ] **Step 2: Run to verify failure.**
- [ ] **Step 3: Implement the three tests, `ProbeEnvironment` and `ProbeTests`.**
- [ ] **Step 4: Run to verify pass.** Expected: 4 tests pass.
- [ ] **Step 5: Extend `ProbeScreen`.** Add a section "Active tests" with: a button "Run all tests" (and "Continue" when some results are saved, which calls `runAll(resume = true)`); the current `ProbeState` ("Running <test> (3 of 9)", "Paused: phone is hot", or the setup instruction with a "Ready" button that calls `confirmSetup()`); and a list of saved results as test name, verdict and reason. The screen sets `FLAG_KEEP_SCREEN_ON`. If `DeviceProfileJson.needsReprobe` is true it shows "The system was updated since the last probe. Run the tests again." If no profile is saved, "Run all tests" first saves the advertised values, passing `thermal.probeSources()` to `AdvertisedProfile.build`. The runner is built with `thermalSevere = thermal.severe`, and the thermal monitor and gyro recorder run for the whole probe.
- [ ] **Step 6: Verify on the phone.** Install, tap "Run all tests"; the three tests complete and show verdicts; `device_profile.json` contains them under the main camera.
- [ ] **Step 7: Commit.** `git commit -m "feat: burst rate, temperature and clock probe tests with run UI"`

---

### Task 12: Long exposure and in-sensor HDR probe tests (`camera`)

**Files:**
- Create in `camera/src/main/java/com/edgecam/camera/probe/tests/`: `LongExposureTest.kt`, `InSensorHdrTest.kt`, `PatchMeter.kt`; modify `ProbeTests.kt`
- Test: `camera/src/androidTest/java/com/edgecam/camera/probe/DimWallProbeTests.kt`

**Interfaces:**
- Consumes: `LongExposureVerdict`, `InSensorHdrVerdict`, `RawStats`, `BurstCapturer`, `VendorTags`.
- Produces:

  ```kotlin
  /** Captures frames with manual settings and returns per-frame patch statistics. Shared by Tasks 12 and 13. */
  class PatchMeter(private val env: ProbeEnvironment, private val cameraId: String) {
      data class Reading(val reportedExposureNs: Long, val timestampNs: Long, val planeMeans: List<Double>, val blackLevels: List<Double>,
          val whiteLevel: Int, val planes: List<Plane>, val result: TotalCaptureResult)
      suspend fun read(exposureNs: Long, iso: Int, frames: Int, configure: CaptureSettings.() -> CaptureSettings = { this }): List<Reading>
      fun signal(reading: Reading): Double            // mean over planes of (plane mean - black level)
  }
  ```
  `LongExposureTest` (timeout 20 min) procedure:
  1. `awaitSetup("Rest the phone so it cannot move, pointed at a dim, evenly lit wall. Do not touch it until this test finishes.")`
  2. `base` = upper bound of the advertised `SENSOR_INFO_EXPOSURE_TIME_RANGE`. Steps are `base x 2, x 4, ...` up to the vendor range's upper bound if `MOTO_EXPOSURE_RANGE` is present, otherwise up to 32 s.
  3. For each configuration A to D (D only if both B's and C's keys are available; B or C skipped with `{skipped: "key not available"}` if its key is not listed):
     - A: standard keys, `SENSOR_EXPOSURE_TIME = T`, `SENSOR_FRAME_DURATION = T`.
     - B: A plus `MOTO_IS_MOTCAMERA2 = 1`.
     - C: A plus `QTI_SELECT_PRIORITY = 1` and `QTI_USE_ISO_EXP_PRIORITY = T`.
     - D: B and C.

     If an earlier configuration reaches the top of the ladder, the later ones are recorded as `{skipped: "not needed"}` to save time and heat.
  4. For each step T in ascending order: meter one frame at `T / 2` and minimum ISO; choose `iso = clamp(round(minIso x 100 / signal), minIso, maxIso)`; capture one reference frame at `T / 2` and two frames at `T`, all at that ISO; build an `ExposureStep` with `frameGapNs` from the two frames' timestamps. Stop a configuration's ladder after its first non-working step.
  5. Evidence: per configuration `{steps: [{requestedNs, reportedNs, frameGapNs, signal, referenceSignal, iso, verdict, reason}], maxWorkingExposureNs}`; top level `maxWorkingExposureNs` (the longest across configurations) and `bestConfiguration` (the first of A, B, C, D that reaches it).
  6. Verdict: `WORKS` if the top-level maximum exceeds `base`; `INCONCLUSIVE` if every configuration's first step was inconclusive; otherwise `DOES_NOT_WORK`.

  `InSensorHdrTest` (timeout 3 min): same setup instruction. Baseline: 4 frames, manual, minimum ISO, exposure metered so the patch signal is near 100 DN. Then one session per key setting: `QTI_ENABLE_SHDR = 1`; `QTI_IN_SENSOR_SHDR = 1`; `QTI_ENABLE_HDR_DCG = 1`; `QTI_NUM_HDR_EXPOSURE = 2` with `QTI_ENABLE_SHDR = 1`, each applied through `sessionParameters`. Evidence per setting `{verdict, reason, mean, variance, baselineMean, baselineVariance, whiteLevelChanged, vendorHdrReported, errorCode}` or `{skipped: "key not available"}`. `vendorHdrReported` is true if any vendor result tag with a name containing "hdr" or "shdr" (case-insensitive) differs from its baseline value. Test verdict: `WORKS` if any setting works, else `DOES_NOT_WORK`.

- [ ] **Step 1: Write the failing instrumented tests.** They run in whatever scene the phone sees, with an auto-confirming `awaitSetup`:
  - `longExposure_evidenceHasEveryConfiguration`: evidence has keys `A`, `B`, `C`, `D`, `maxWorkingExposureNs`, `bestConfiguration`; `maxWorkingExposureNs >= base`; configuration A has at least one step with all eight step fields.
  - `longExposure_neverReportsWorksWithoutAScalingSignal`: for every step with `verdict == "works"`, `signal / referenceSignal` is between 1.7 and 2.3.
  - `inSensorHdr_evidenceHasFourSettings`: four setting keys, each either skipped or carrying a verdict and both means.
  - `patchMeter_signalRisesWithExposure`: `signal` at 20 ms is greater than at 5 ms at the same ISO (skipped with `assumeTrue` if the 5 ms signal is under 4 DN or the 20 ms frame is saturated).
- [ ] **Step 2: Run to verify failure.**
- [ ] **Step 3: Implement `PatchMeter`, both tests, and register them in `ProbeTests`.** Update Task 11's `forCamera_ultrawideGetsReducedList` to assert the exact list.
- [ ] **Step 4: Run to verify pass.** Expected: 4 tests pass. This run takes several minutes.
- [ ] **Step 5: Commit.** `git commit -m "feat(camera): long exposure and in-sensor HDR probe tests"`

---

### Task 13: ISP processing and hot pixel probe tests (`camera`)

**Files:**
- Create in `camera/src/main/java/com/edgecam/camera/probe/tests/`: `IspProcessingTest.kt`, `HotPixelTest.kt`; modify `ProbeTests.kt`
- Test: `camera/src/androidTest/java/com/edgecam/camera/probe/DarkFlatProbeTests.kt`

**Interfaces:**
- Consumes: `PatchMeter`, `IspVerdict`, `HotPixelVerdict`, `RawStats`, `ProfileStore` (to read the `longExposure` result).

  `IspProcessingTest` (name `rawIsClean`, timeout 15 min):
  1. ISOs: `[100, 400, 1600, 6400, 12800, 25600]` filtered to the advertised sensitivity range.
  2. `awaitSetup("Cover the rear cameras completely, in a dark room. Keep them covered until asked.")` Dark set: 8 frames per ISO at 1/100 s, `persist = true`.
  3. `awaitSetup("Open a blank white page on a laptop screen at full brightness. Lay two sheets of white paper on the screen and hold the phone's camera flat against the paper.")` Flat set: per ISO, meter and choose the exposure that puts the patch mean at 40% of the range; 8 frames, `persist = true`. If the mean cannot be brought to 30 to 50% at the shortest exposure, call `awaitSetup("Too bright at ISO <n>. Lower the screen brightness or add a sheet of paper.")` once and retry; if still out of range, that ISO's `varianceRatio` is null.
  4. Per ISO and plane: `darkSignalDn`; `corrH` and `corrV` from dark frames 0 and 1 with shifts (1, 0) and (0, 1); `emptyBinShare` over the 8 dark planes; `clippedBelowBlack` = no dark sample is below the reported black level; `varianceRatio` = `temporalVariance(flat planes)` / `predictedVarianceDn(S, O, flat signal, white - black)` using that plane's noise profile pair from the first flat frame's result.
  5. Shading: from one flat frame at the lowest ISO, the mean of the four 512-pixel corner patches divided by the centre patch, per plane; `shadingApplied` = `IspVerdict.shadingApplied(min ratio)`.
  6. Evidence: `measurements` (the per-ISO-plane list), `denoisedIsos`, `sharpenedIsos`, `clippedIsos`, `digitalGainFromIso`, `cornerToCentreRatio`, `shadingApplied`, `blackLevelOffsetDn` per ISO, `darkBursts` and `flatBursts` (folder names). Verdict and reason from `IspVerdict.evaluate`.

  `HotPixelTest` (name `halHotPixelCorrection`, timeout 10 min): `awaitSetup("Cover the rear cameras completely, in a dark room.")` Exposure = `maxWorkingExposureNs` and request extras of `bestConfiguration` from the saved `longExposure` result, or the advertised maximum if there is none; ISO = 1600 limited to the range. 8 frames with `HOT_PIXEL_MODE_OFF`, 8 with `HOT_PIXEL_MODE_HIGH_QUALITY`, `persist = true`. Counts are `RawStats.hotPixelCount` over the full frame, summed over the four planes. Evidence: `offCount`, `onCount`, `darkSignalDn`, `exposureNs`, `iso`, `finding`, `bursts`.

- [ ] **Step 1: Write the failing instrumented tests** (auto-confirming setup; the scene is whatever the phone sees, so verdicts may be `inconclusive`):
  - `isp_evidenceIsComplete`: `measurements` has `4 x (number of ISOs in range)` entries; every entry has the eight fields; the evidence has all nine other keys; `darkBursts.size == flatBursts.size ==` number of ISOs.
  - `isp_litSceneDuringDarkSet_isInconclusive`: run with the lens uncovered in room light; verdict `INCONCLUSIVE`, reason `"dark frames are not dark"`. (Run this test with the phone face-down on the desk, rear cameras up.)
  - `hotPixel_evidenceIsComplete`: all seven keys present; counts are non-negative.
- [ ] **Step 2: Run to verify failure.**
- [ ] **Step 3: Implement both tests and register them.**
- [ ] **Step 4: Run to verify pass.** Expected: 3 tests pass.
- [ ] **Step 5: Commit.** `git commit -m "feat(camera): ISP processing and hot pixel probe tests"`

---

### Task 14: Full-resolution RAW and OIS capture probe tests (`camera`)

**Files:**
- Create in `camera/src/main/java/com/edgecam/camera/probe/tests/`: `FullResRawTest.kt`, `OisCaptureTest.kt`; modify `ProbeTests.kt`
- Test: `camera/src/androidTest/java/com/edgecam/camera/probe/PcAnalysedProbeTests.kt`

**Interfaces:**
- Consumes: `BurstCapturer`, `CameraSessionController`, `VendorTags`, `CharacteristicsDumper`.

  `FullResRawTest` (name `fullResRaw`, timeout 3 min): `awaitSetup("Rest the phone so it cannot move, pointed at a scene with fine detail such as printed text or foliage.")`
  1. Candidate size: the largest entry of `SCALER_AVAILABLE_RAW_SIZES`-style lists in the dump that is larger than the largest advertised RAW stream size (on this phone, expected from `android.scaler.availableRawSizes`). If there is none: `DOES_NOT_WORK`, reason `"no larger RAW size listed"`.
  2. Attempts, stopping at the first that delivers a frame of the candidate size within 10 s:
     - `standardMaxRes`: only if the maximum-resolution stream configuration map lists a RAW format; `SENSOR_PIXEL_MODE = MAXIMUM_RESOLUTION`.
     - `plainRaw16`, then `plainRaw10`: a session with a reader of the candidate size.
     - `motRaw16`: `plainRaw16` with `MOTO_IS_MOTCAMERA2 = 1`.
  3. If one works: capture 2 frames at full resolution and 2 binned frames with the same manual exposure and ISO, `persist = true`.
  4. Evidence: `candidateSize`, `attempts` (`[{name, verdict, errorCode, reason}]`), `workingAttempt`, `fullResBurst`, `binnedBurst`. Verdict `WORKS` if any attempt works.
  5. When it works, it also saves a second result under `fullResRawDetail`: `INCONCLUSIVE`, reason `"awaiting PC analysis"`, evidence `{fullResBurst, binnedBurst}`.

  `OisCaptureTest` (name `ois`, timeout 3 min): `awaitSetup("Hold the phone in one hand, as you would to take a photo, aimed at a textured subject at least 2 m away in good light. Hold it there until this test finishes.")` For each of `default` and `oisOnRequested` (`LENS_OPTICAL_STABILIZATION_MODE = ON`): three 30-frame bursts at the minimum frame duration, exposure at most 1/250 s with ISO metered to suit, video stabilisation off, `persist = true`, `extraTagsForManifest = {"oisConfig": <name>}`. Result: `INCONCLUSIVE`, reason `"awaiting PC analysis"`, evidence `{default: [3 folder names], oisOnRequested: [3 folder names], focalLengthPx}` where `focalLengthPx = focal length / (physical width / pixel array width)`.

- [ ] **Step 1: Write the failing instrumented tests.**
  - `fullResRaw_recordsEveryAttemptWithACode`: `attempts` is non-empty unless the reason is `"no larger RAW size listed"`; each failed attempt has a non-null `reason`; if the verdict is `WORKS`, both burst folders exist and `fullResRawDetail` is saved as `INCONCLUSIVE`.
  - `ois_writesSixBurstsAndFocalLength`: both lists have 3 existing folders; each manifest has 30 frame entries and a non-empty `gyro`; `focalLengthPx > 0`; verdict `INCONCLUSIVE` with `"awaiting PC analysis"`.
- [ ] **Step 2: Run to verify failure.**
- [ ] **Step 3: Implement both tests and register them.**
- [ ] **Step 4: Run to verify pass.** Expected: 2 tests pass. Note the `fullResRaw` verdict from this run; Task 17 depends on it.
- [ ] **Step 5: Commit.** `git commit -m "feat(camera): full-resolution RAW and OIS capture probe tests"`

---

### Task 15: Pull script and burst validation (`tools`)

**Files:**
- Create: `tools/pull.ps1`, `tools/edgecam_tools/__init__.py`, `tools/edgecam_tools/burst.py`, `tools/edgecam_tools/stats.py`, `tools/validate_burst.py`, `tools/isp_check.py`
- Test: `tools/tests/test_burst.py`, `tools/tests/test_stats.py`, `tools/tests/test_validate_burst.py`

**Interfaces:**
- Produces:

  ```python
  # edgecam_tools/burst.py
  def load_manifest(folder: Path) -> dict
  def read_dng(path: Path) -> np.ndarray            # uint16, shape (height, width); the IFD or SubIFD with CFA photometric (32803), else the largest
  def has_gain_map(path: Path) -> bool              # True if OpcodeList2 (tag 51009) contains opcode ID 9
  def planes(frame: np.ndarray, x: int, y: int, w: int, h: int) -> list[np.ndarray]   # same order as RawStats.patchPlanes
  def centre_origin(width: int, height: int, size: int) -> tuple[int, int]
  # edgecam_tools/stats.py  -- same definitions as com.edgecam.core.stats.RawStats
  def temporal_variance(planes: list[np.ndarray]) -> float
  def neighbour_correlation(a, b, dx: int, dy: int) -> float
  def empty_bin_share(planes) -> float
  def robust_sigma(values) -> float
  def hot_pixel_count(planes, sigmas: float = 8.0) -> int
  def predicted_variance_dn(s: float, o: float, signal_dn: float, value_range: float) -> float
  ```
  `validate_burst.py <folder> [...]` prints one line per check and exits 1 on any failure. Checks: `burst.json` parses; every frame entry with a file has a DNG that opens; DNG size equals `width` x `height`; the number of DNGs equals the number of entries with a file; no DNG has a gain map (failure message: "gain map present: RAW already has shading applied, so editors would correct twice").
  `isp_check.py <profile.json> <bursts root>` recomputes the Task 13 measurements from the bursts named in `rawIsClean.evidence`, writes `isp_crosscheck.json` beside the profile, and exits 1 if any value differs from the phone's by more than 2% (absolute difference under 0.005 is accepted for correlations and shares).
  `pull.ps1` parameters: `-Bursts` (copy `bursts/` to `$env:EDGECAM_DATA\bursts`, skipping folders already present), `-Profile` (copy `device_profile.json` to `$env:EDGECAM_DATA\profile\`), `-Stock <n>` (copy the n newest files from `/sdcard/DCIM/Camera` to `$env:EDGECAM_DATA\stock\`), `-PushOverrides <file>` (copy to the app's files folder as `profile_overrides.json`). It uses direct paths or `run-as com.edgecam.app` with a tar stream, according to the `ADB_FILES_ACCESS` comment recorded in Task 1.

- [ ] **Step 1: Write the failing tests.**
  - `test_stats.py`: the same eight cases as `RawStatsTest` in Task 2, with the same inputs and expected values, so the two implementations are pinned to each other.
  - `test_burst.py`: `planes` on a 4x4 `arange` returns `[0,2,8,10]`, `[1,3,9,11]`, `[4,6,12,14]`, `[5,7,13,15]`; `centre_origin(4096, 3072, 512) == (1792, 1280)`; `read_dng` returns the array written by a `tifffile.imwrite` fixture; `has_gain_map` is True for a fixture whose tag 51009 holds one opcode with ID 9 (big-endian: count, then ID, version, flags, size, data) and False for ID 1 and for a file without the tag.
  - `test_validate_burst.py`: a fixture folder with two DNGs and a matching `burst.json` exits 0; a wrong `width` exits 1; a missing DNG exits 1; a gain map exits 1; an entry with `"file": null, "dropped": true` and no DNG exits 0.
- [ ] **Step 2: Run to verify failure.** Run: `python -m pytest tools/tests -v`. Expected: import errors.
- [ ] **Step 3: Implement the package, the two CLIs and `pull.ps1`.**
- [ ] **Step 4: Run to verify pass.** Expected: all pass.
- [ ] **Step 5: Verify against the phone.**

  Run: `.\tools\pull.ps1 -Bursts -Profile; python tools\validate_burst.py (Get-ChildItem $env:EDGECAM_DATA\bursts -Directory | Select-Object -First 1).FullName`
  Expected: the 30-frame burst from Task 10 validates. If it fails on the gain map check and the camera advertises `SENSOR_INFO_LENS_SHADING_APPLIED = true`: change `BurstCapturer` to shoot burst frames with lens shading map mode off, take the map from the converged preview result (requested with the mode on), and write that one map as the shading file for every frame. `DngCreator` then has no map to embed. Add an instrumented assertion that the burst's frames carry a shading file, and re-run. If Task 19's measured `shadingApplied` contradicts the advertised flag, say so in the hand-off.
- [ ] **Step 6: Commit.** `git commit -m "feat(tools): pull script, burst validation and ISP cross-check"`

---

### Task 16: OIS analysis and profile overrides (`tools`)

**Files:**
- Create: `tools/edgecam_tools/shift.py`, `tools/edgecam_tools/overrides.py`, `tools/ois_check.py`
- Test: `tools/tests/test_shift.py`, `tools/tests/test_ois_check.py`, `tools/tests/test_overrides.py`

**Interfaces:**
- Produces:

  ```python
  # shift.py
  def estimate_shift(a: np.ndarray, b: np.ndarray) -> tuple[float, float]   # (dx, dy) of b relative to a, phase correlation with a parabolic sub-pixel peak, on Hann-windowed inputs
  def predicted_shifts(gyro: list[dict], frame_times_ns: list[int], focal_px: float) -> np.ndarray   # shape (n-1, 2): focal_px x integrated (wy, wx) between consecutive frame times, trapezoidal
  def fit_slope(measured: np.ndarray, predicted: np.ndarray) -> tuple[float, float]   # best (slope, r_squared) over the 8 axis swaps and sign flips of predicted
  def ois_verdict(slope: float, r_squared: float, predicted_rms_px: float) -> tuple[str, str | None]
  # overrides.py
  def write_overrides(path: Path, build_fingerprint: str, camera_id: str, results: dict[str, dict]) -> None   # merges into an existing file with the same fingerprint; replaces a file with a different one
  ```
  `ois_verdict`: `("inconclusive", "hand motion too small")` if `predicted_rms_px < 2.0`; `("inconclusive", "image shift does not track the gyro")` if `r_squared < 0.5`; `("does_not_work", None)` if slope >= 0.8; `("works", None)` if slope < 0.6; else `("inconclusive", "slope between thresholds")`.
  Image input to `estimate_shift`: the central 1024x1024 of one green plane. Frame time = sensor timestamp + exposure / 2.
  `ois_check.py <profile.json> <bursts root>` analyses both configurations from `ois.evidence`, pooling the three bursts of each, and writes the result for test `ois` through `write_overrides`: evidence `{default: {slope, rSquared, predictedRmsPx, pairs}, oisOnRequested: {...}}`, verdict from the `default` configuration, and `configuration: {"oisOnRequestedVerdict": ...}`.

- [ ] **Step 1: Write the failing tests.**
  - `test_shift.py`: band-limited random 256x256 image shifted by (3.0, -2.0) with `np.roll` gives an estimate within 0.05 px; shifted by (0.5, 0.25) through Fourier-domain shifting gives an estimate within 0.1 px; `predicted_shifts` for constant `wy = 0.01 rad/s`, frames 33.3 ms apart, `focal_px = 2780` gives |dx| = 0.926 ± 0.01 and dy = 0; `fit_slope(measured = 0.3 * p, p)` returns (0.3 ± 0.01, > 0.99); with `measured = 0.3 * p[:, ::-1] * [1, -1]` (axes swapped, one sign flipped) it still returns 0.3.
  - `test_ois_check.py`: `ois_verdict(0.3, 0.9, 5)` is `("works", None)`; `(0.9, 0.9, 5)` `does_not_work`; `(0.7, 0.9, 5)` inconclusive `"slope between thresholds"`; `(0.3, 0.2, 5)` inconclusive `"image shift does not track the gyro"`; `(0.3, 0.9, 1.0)` inconclusive `"hand motion too small"`; boundaries `0.8` is `does_not_work` and `0.6` is inconclusive.
  - `test_overrides.py`: writing `ois` then `fullResRawDetail` with the same fingerprint leaves both under the camera; writing with a different fingerprint leaves only the new result; the file parses as the `ProfileOverrides` shape (`buildFingerprint`, `cameras.<id>.<test>.verdict`).
- [ ] **Step 2: Run to verify failure.** Run: `python -m pytest tools/tests/test_shift.py tools/tests/test_ois_check.py tools/tests/test_overrides.py -v`.
- [ ] **Step 3: Implement the two modules and the CLI.**
- [ ] **Step 4: Run to verify pass.**
- [ ] **Step 5: Commit.** `git commit -m "feat(tools): OIS analysis and profile overrides"`

---

### Task 17: Full-resolution detail check (`tools`), conditional

**Precondition:** the `fullResRaw` verdict recorded in Task 14 is `works`. If it is not, skip this task, and the report (Task 18) states "Full-resolution RAW is not available to this app; the detail check was not run."

**Files:**
- Create: `tools/edgecam_tools/detail.py`, `tools/fullres_check.py`
- Test: `tools/tests/test_detail.py`

**Interfaces:**
- Consumes: `read_dng`, `write_overrides`.
- Produces:

  ```python
  def mosaic_kind(frame: np.ndarray) -> str        # "bayer" if the 16 per-position means of the 4x4 tile repeat with period 2 within 2%; "quad_bayer" if each 2x2 block of the tile is uniform within 2%; else "unknown"
  def band_copower(a: np.ndarray, b: np.ndarray, lo: float = 0.25, hi: float = 0.5) -> float   # sum of Re(A x conj(B)) over radial frequencies lo..hi cycles per sample, Hann-windowed, mean removed
  def detail_verdict(full_a, full_b, binned_a, binned_b) -> tuple[str, dict]
  ```
  `detail_verdict`, for `"bayer"`: take the first green plane of each full-resolution frame, and the first green plane of each binned frame upscaled 2x (bicubic) to the same size; compare the central 1024x1024; `ratio = band_copower(full pair) / max(band_copower(upscaled pair), 1e-12)`; `"works"` if `ratio > 2.0`, else `"does_not_work"`. Using two frames removes noise, which would otherwise count as detail. For `"quad_bayer"`: `d = p00 - p11` within each same-colour 2x2 block; `"works"` if the correlation of `d` between the two full-resolution frames exceeds 0.3. For `"unknown"`: `"inconclusive"`. The dict holds `mosaic`, `ratio` or `correlation`.
  `fullres_check.py <profile.json> <bursts root>` writes test `fullResRawDetail` through `write_overrides`.

- [ ] **Step 1: Write the failing tests.** Build a 2048x2048 band-limited random scene; a "true" full-resolution Bayer pair samples it directly with independent noise; a "fake" pair is the 2x2-binned scene upscaled 2x and re-mosaiced, with independent noise; the binned pair is the 2x2-binned scene with independent noise.
  - `true pair` gives `"works"` with `ratio > 2`; `fake pair` gives `"does_not_work"`.
  - `noise-only frames` (no scene) give `"does_not_work"`: noise alone must not count as detail.
  - `mosaic_kind` returns `"bayer"`, `"quad_bayer"` and `"unknown"` for mosaics built with per-channel gains (1.0, 0.5, 0.3) in Bayer layout, quad layout, and uniform random gains per 4x4 position.
  - `band_copower` of a pure sinusoid at 0.3 cycles per sample is at least 100 times that of one at 0.1.
- [ ] **Step 2: Run to verify failure.** Run: `python -m pytest tools/tests/test_detail.py -v`.
- [ ] **Step 3: Implement the module and CLI.**
- [ ] **Step 4: Run to verify pass.**
- [ ] **Step 5: Commit.** `git commit -m "feat(tools): full-resolution detail check"`

---

### Task 18: Stock baseline and report generator (`tools`)

**Files:**
- Create: `tools/exif_baseline.py`, `tools/m0_report.py`, `tools/edgecam_tools/report.py`
- Test: `tools/tests/test_exif_baseline.py`, `tools/tests/test_report.py`

**Interfaces:**
- Produces:

  ```python
  # exif_baseline.py
  def read_exposures(folder: Path) -> list[dict]     # per JPEG: {"file", "iso", "exposure_s"}; files Pillow cannot read are returned as {"file", "error"}
  def compare_with_reviews(rows: list[dict]) -> dict # {"iso_min", "iso_max", "exposure_min_s", "exposure_max_s", "within_review_range": bool}
  # report.py
  FALLBACKS: dict[str, str]                          # test name -> fallback sentence
  def camera_table(profile: dict, camera_id: str) -> str          # Markdown table: Capability | Advertised | Measured | Verdict | Consequence
  def cannot_do(profile: dict, camera_id: str) -> list[str]       # one line per does_not_work test, with its fallback
  def not_determined(profile: dict, camera_id: str) -> list[str]  # one line per inconclusive test, with its reason
  def render(profile: dict, roles: dict, stock: dict | None, isp_crosscheck: dict | None) -> str
  ```
  Review range: ISO 10,000 to 18,000 and 1/25 to 1/17 s; `within_review_range` is true if at least one photo falls inside both.
  `FALLBACKS`, copied from the architecture spec section 8:
  - `longExposure`: "Astro stacks frames at the longest advertised exposure; the noise cost against 16 to 20 s frames is measured in M6."
  - `fullResRaw`: "Super-res relies on the multi-frame merge alone."
  - `inSensorHdr`: "HDR uses bracketing only."
  - `ois`: "Handheld Night uses shorter frames than the 1/4 s target, set from the measured blur."
  - `rawIsClean`: "The noise model is fitted to what is measured, and the merge is tuned for correlated noise."
  - `temperatureAccess`: "Heat-aware capture uses battery temperature and thermal status, plus dark-frame drift."
  - `halHotPixelCorrection`: "Hot pixels are handled only by the app's calibration map."
  - `burstRate`: "ZSL and burst sizes are set from the measured frame rate."
  - `fullResRawDetail`: "The full-resolution stream adds no detail; super-res relies on the multi-frame merge alone."
  - `clockCheck`: "Gyro samples are aligned to frames by correlation, not by timestamp."

  `m0_report.py <profile.json> [--stock <folder>] [--isp-crosscheck <file>] --out docs/reports/M0-report.md`. Report sections in order: "Device", one "Camera <id> (<role>)" table per camera with test results, "Stock camera baseline", "Cross-check", "What this phone cannot do", "Not determined". An `inconclusive` result never appears in "What this phone cannot do" and is never shown as working. If "Not determined" is non-empty, the report's first line under the title is "M0 is incomplete: N tests have no verdict."

- [ ] **Step 1: Write the failing tests.**
  - `test_exif_baseline.py`: Pillow-written fixture JPEGs with EXIF (ISO 12800, 1/20 s) and (ISO 400, 1/100 s); `read_exposures` returns both; `compare_with_reviews` gives `iso_min == 400`, `iso_max == 12800`, `within_review_range is True`; with only the second file it is False; a non-JPEG file is returned with an `error` key and does not raise.
  - `test_report.py`, with a fixture profile whose main camera has `longExposure = does_not_work` (evidence `maxWorkingExposureNs = 249986056`), `burstRate = works`, `ois = inconclusive` (reason "awaiting PC analysis"): the table has a "Long exposure" row containing "0.25 s" in Advertised, "0.25 s" in Measured and "does_not_work"; `cannot_do` has exactly one line, containing the `longExposure` fallback; `not_determined` has exactly one line, containing "awaiting PC analysis"; `render` starts its body with "M0 is incomplete: 1 tests have no verdict."; with `ois` changed to `works` that line is absent; every key in `ProbeTestNames` has an entry in `FALLBACKS`.
- [ ] **Step 2: Run to verify failure.** Run: `python -m pytest tools/tests/test_exif_baseline.py tools/tests/test_report.py -v`.
- [ ] **Step 3: Implement the three files.**
- [ ] **Step 4: Run to verify pass.**
- [ ] **Step 5: Commit.** `git commit -m "feat(tools): stock EXIF baseline and M0 report generator"`

---

### Task 19: Run M0 on the phone and produce the report

This task needs the user for about 30 minutes. Do not start it without them.

**Files:**
- Create: `docs/reports/M0-report.md`, `docs/reports/m0/` (plots and `isp_crosscheck.json`)

- [ ] **Step 1: Full test pass.** Run: `.\gradlew.bat :core:test :camera:connectedDebugAndroidTest; python -m pytest tools/tests`. Expected: all pass.
- [ ] **Step 2: Fresh install and advertised values.** `.\gradlew.bat :app:installDebug`; open the app, save advertised values, and confirm the diagnostic screen shows every camera ID the phone reports.
- [ ] **Step 3: Run the probe on the main camera with the user**, following the on-screen instructions for each scene (dim wall, covered lens, white screen with paper, detailed scene, handheld). Then run it on the ultrawide.
- [ ] **Step 4: Capture a 30-frame burst** from the Capture tab on the main camera.
- [ ] **Step 5: Stock baseline.** Ask the user to take five night photos with the stock camera, then `.\tools\pull.ps1 -Stock 5`.
- [ ] **Step 6: Pull and analyse.**

  Run: `.\tools\pull.ps1 -Bursts -Profile`, then `validate_burst.py` on every pulled folder, `isp_check.py`, `ois_check.py`, and `fullres_check.py` if Task 17 was built; then `.\tools\pull.ps1 -PushOverrides $env:EDGECAM_DATA\profile\profile_overrides.json; .\tools\pull.ps1 -Profile`.
  Expected: every burst validates; `isp_check.py` exits 0; the re-pulled profile, once merged in the app, shows `ois` with source `pc`.
- [ ] **Step 7: Generate the report.** `python tools\m0_report.py $env:EDGECAM_DATA\profile\device_profile.json --stock $env:EDGECAM_DATA\stock --isp-crosscheck $env:EDGECAM_DATA\profile\isp_crosscheck.json --out docs\reports\M0-report.md`
- [ ] **Step 8: Check acceptance** against spec section 11, item by item. If the report opens with "M0 is incomplete", re-run the named tests with the user (the "Continue" button skips finished ones) and regenerate. If long exposure stops at the advertised maximum in all four configurations, say so plainly in the hand-off and ask before trying `current_mode`, `night_request` or `process_in_app`.
- [ ] **Step 9: Commit and stop.** `git add docs/reports; git commit -m "docs: M0 capability report"`. Present the report tables to the user and wait for review before any M1 work.
