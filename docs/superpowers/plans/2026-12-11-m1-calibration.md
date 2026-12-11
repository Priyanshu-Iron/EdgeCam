# M1 Per-Unit Calibration Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Capture flows on the phone (dark frames, dark ladder, flat field), PC tools that fit a measured noise model with a correlated-noise shape, a hot pixel map and a lens shading decision, a versioned calibration store readable from Kotlin, Python and C++, and the M1 report. A provisional store is fitted from the M0 bursts already on the PC, so M2 never waits for the user.

**Architecture:** The phone only captures ordinary burst folders inside a calibration run folder and checks the scene; flows are `ProbeTest`s run by M0's `ProbeRunner`, generalised to write to a `ResultStore`. Python in `tools/` does every fit and writes the store (`calibration.json` + `hotpixels.bin` + `shading_gain.bin`). The app validates and imports pushed stores. The C++ loader starts the `pipeline/` CMake project that M2 extends. One checked-in fixture store pins all three readers.

**Tech Stack:** Kotlin, Compose, Camera2, kotlinx.serialization, JUnit4 with kotlin-test; Python 3 with NumPy, tifffile, Matplotlib, pytest; C++17, CMake + Ninja (Android SDK CMake package), Apple clang, GoogleTest and nlohmann/json via FetchContent.

**Spec:** `docs/superpowers/specs/2026-12-11-m1-calibration-design.md`. Also read `docs/superpowers/specs/2026-10-06-edgecam-architecture-design.md` sections 4 to 9, `docs/superpowers/specs/2026-10-06-m0-probe-capture-design.md` section 5, and `docs/reports/M0-report.md`.

## Global Constraints

- Host is macOS (Apple silicon). Run `source tools/env.sh` at the start of every shell session before any `./gradlew`, `adb`, `python`, `cmake` or `ctest` command. Pulled data lives in `$EDGECAM_DATA` (`~/EdgeCamData`); tools in `~/EdgeCamTools`. Nothing is added to the system PATH.
- Never hardcode a device value. ISO range, exposure limits, white and black levels, CFA, frame size and the long exposure route come from `CameraCharacteristics`, the device profile or the burst manifest. Tests assert against values read at runtime or from fixtures.
- Vendor tags: only those M0 already sets, with the values M0 uses (configuration E: `exp_pri`, `iso_pri`, `is_motcamera2 = 1`, `current_mode = 4`, `is_pro_mode = 1`). Calibration captures never set `LENS_OPTICAL_STABILIZATION_MODE` (OIS works by default; requesting ON disables it). Every configuration E capture sets `CaptureSettings.maxRequestsInFlight = 4` (the HAL fails requests when 7 or more of 1.5 s or longer are queued; commit f435373).
- Calibration store schema version is exactly 1. Every reader refuses any other version. Per-channel arrays are in CFA position order (0,0), (0,1), (1,0), (1,1). The JSON keys, binary layouts and fixture values in this plan are the contract with M2; do not rename them.
- Python: NumPy, tifffile, Matplotlib, pytest only. C++: C++17, no exceptions escape `loadCalibration`.
- Verdict strings are `works`, `does_not_work`, `inconclusive`. A step that cannot decide says `inconclusive` with a reason; it never says `works` by default.
- Every task is test-first. Every commit message ends with the co-author trailer given in the session's instructions.
- Real bursts are never committed. Tests that read `$EDGECAM_DATA` skip (pytest `skip`) when the folder is missing.

## Review Focus

1. **A calibration from another schema version, or a half-pushed store.** Expected: Kotlin returns `UnsupportedSchema` or `Invalid`, keeps the old store and leaves the push in `incoming/`; C++ returns `UnsupportedSchema`; Python `validate` lists the problem. Tests in Tasks 1, 7 and 11.
2. **Android shading map channel order versus CFA position order.** The HAL map is R, G_even, G_odd, B; the store is CFA position order. A swap silently corrupts colour shading. Test in Task 2 for all four patterns.
3. **Partial bursts from configuration E** (M0's hot pixel test lost frame metadata; the HAL fails queued long requests beyond 4 in flight, so a missing `maxRequestsInFlight = 4` shows up here). Expected: a set with 3 or more DNGs is `partial` and used; fewer is retried once, then `failed`; nothing throws. Tests in Tasks 8 and 9.
4. **Degenerate fits** (one signal bin, all-zero variance, negative intercept). Expected: the ISO is left out and listed in `skipped`; `a`, `b` are never negative; nothing divides by zero. Test in Task 3.
5. **The shading decision on all three branches**, including an uneven flat whose ratio sits between thresholds. Test in Task 2.

---

### Task 1: Shared fixture and the Python calibration store

**Files:**
- Create: `tools/edgecam_tools/calib_store.py`, `tools/make_calibration_fixture.py`, `testdata/calibration_v1/0/calibration.json`, `testdata/calibration_v1/0/hotpixels.bin`, `testdata/calibration_v1/0/shading_gain.bin`, `testdata/README.md` (three lines: what the fixture is, which tests read it, how to regenerate it)
- Test: `tools/tests/test_calib_store.py`

**Interfaces:**
- Produces:

  ```python
  # edgecam_tools/calib_store.py
  SCHEMA_VERSION = 1
  HOT_PIXEL_DTYPE = np.dtype([("x", "<u2"), ("y", "<u2"), ("offsetDn100", "<f4"), ("rateDnPerS100", "<f4")])
  class StoreError(Exception): ...
  def write_store(camera_dir: Path, doc: dict, hot_pixels: np.ndarray | None, shading_gains: np.ndarray | None) -> None
      # Fills doc["hotPixels"]["file"/"count"] and doc["shading"]["file"/"gridWidth"/"gridHeight"] from the arrays
      # (None -> file None, count 0 / grid 0), sorts hot pixels by (y, x), writes calibration.json (indent 2, UTF-8),
      # hotpixels.bin and shading_gain.bin (layouts in spec section 6.3). shading_gains shape (gridHeight, gridWidth, 4).
  def read_store(camera_dir: Path) -> tuple[dict, np.ndarray | None, np.ndarray | None]   # raises StoreError on any validate() problem
  def validate(camera_dir: Path) -> list[str]   # [] if valid; each problem a sentence naming the key or file
  ```
  `validate` checks: `calibration.json` exists and parses; `schemaVersion == 1` (problem text `"schemaVersion 2 is not supported (expected 1)"`); every required key of spec section 6.2 with its type; arrays `a`, `b`, `blackLevel`, `rawCornerToCentre`, `halMapCornerToCentre` have 4 numbers, `noiseShape` 8, `signalRangeDn` 2; `noise.isos` non-empty, ascending, unique, `a` and `b` >= 0; `darkCurrent` exposures ascending, at least 2, matching lengths; `sensor.cfa` one of the four patterns; status strings from their sets; if `hotPixels.status == "measured"`: file exists, magic `ECHP`, version 1, size `12 + 12 * count`, count equals `hotPixels.count`, sorted by (y, x), unique, in bounds; if `shading.status == "measured"`: file exists, magic `ECSG`, version 1, grid equals JSON `gridWidth` x `gridHeight` (each >= 2), size `16 + 16 * w * h`, gains finite and > 0, `rawShadingApplied` is bool or null.

- Fixture values (every reader's tests assert these; `make_calibration_fixture.py` writes them through `write_store`):
  - `cameraId "0"`, `createdAt "2026-12-11T00:00:00Z"`, `toolVersion "fixture"`, `source "calibration-run"`, `runIds ["fixture"]`, `device {model "motorola edge 70", buildFingerprint "fixture/fingerprint"}`, `sensor {width 64, height 48, cfa "GBRG", whiteLevel 1023, blackLevel [64, 64, 64, 64]}`, `channelOrder "cfaPosition"`, `noise.model "variance = a * signal + b"`.
  - `noise.isos[0]`: iso 100, exposureNs 10000000, a [0.10, 0.11, 0.12, 0.13], b [0.50, 0.51, 0.52, 0.53], signalRangeDn [1.0, 800.0], points 20, fitRmsRelative 0.05, fitQuality "good", spatialCorrelationFactor 1.0, noiseShape [1, 1, 1, 1, 1, 1, 1, 1], halRatio 0.07.
  - `noise.isos[1]`: iso 1600, exposureNs 10000000, a [1.6, 1.7, 1.8, 1.9], b [8.0, 8.1, 8.2, 8.3], signalRangeDn [2.0, 700.0], points 18, fitRmsRelative 0.12, fitQuality "fair", spatialCorrelationFactor 1.25, noiseShape [1.4, 1.2, 1.1, 1.0, 0.95, 0.9, 0.85, 0.8], halRatio 0.47.
  - `noise.darkCurrent[0]`: iso 1600, exposuresNs [10000000, 2000000000], varianceDn2 [[8, 8, 8, 8], [10, 10, 10, 10]], meanOffsetDn [[0, 0, 0, 0], [0.5, 0.5, 0.5, 0.5]].
  - Hot pixels (status "measured", detectionSigma 8.0, isos [1600], maxExposureNs 2000000000): (x 5, y 7, offset 10.0, rate 0.0), (20, 7, 0.0, 40.0), (63, 47, 2.5, 1.5).
  - Shading: status "measured", reason null, rawShadingApplied false, rawCornerToCentre [0.28, 0.27, 0.25, 0.28], halMapCornerToCentre [3.26, 3.2, 3.77, 3.26], iso 1600, grid 4 x 3, gain at (gx, gy, p) = `1 + 0.1 * (gx + gy) + 0.01 * p` (so (3, 2, 1) is 1.51).
  - `halHotPixelCorrection {verdict "inconclusive", reason "no high-quality-mode frames", offCount 0, onCount 0}`, `colour {status "skipped", reason "no ColorChecker available"}`, `skipped [{item "colour", reason "no ColorChecker available"}, {item "halHotPixelCorrection", reason "no high-quality-mode frames"}]`.

- [ ] **Step 1: Write the failing tests** in `test_calib_store.py`:
  - `test_fixture_validates_and_reads_back`: `validate(FIXTURE) == []`; `read_store` returns `doc["noise"]["isos"][1]["a"][2] == 1.8`, hot pixels `[(5, 7, 10.0, 0.0), (20, 7, 0.0, 40.0), (63, 47, 2.5, 1.5)]`, `gains.shape == (3, 4, 4)`, `gains[2, 3, 1] == pytest.approx(1.51)`.
  - `test_write_then_read_round_trip(tmp_path)`: write the fixture document with hot pixels given unsorted; read back equal arrays (sorted) and an equal document.
  - `test_schema_2_is_refused(tmp_path)`: copy the fixture, set `schemaVersion` 2; `validate` returns exactly one problem containing `"schemaVersion 2 is not supported (expected 1)"`; `read_store` raises `StoreError`.
  - One test per corruption, each on a copy, each asserting a problem containing the named key or file: missing `noise.isos`; `a` with 3 values; descending ISOs; negative `b`; `hotpixels.bin` truncated by one byte; wrong magic; count mismatch; unsorted records; x out of bounds; `shading_gain.bin` grid 5 x 3 against JSON 4 x 3; a NaN gain; `sensor.cfa` "RGBG".
  - `test_unknown_keys_are_ignored(tmp_path)`: add `"futureKey": 1` at the top level and in `noise.isos[0]`; `validate == []`.
- [ ] **Step 2: Run to verify failure.** Run: `python -m pytest tools/tests/test_calib_store.py -v`. Expected: import error for `calib_store`.
- [ ] **Step 3: Implement `calib_store.py` and `make_calibration_fixture.py`**, then generate the fixture: `python tools/make_calibration_fixture.py testdata/calibration_v1`.
- [ ] **Step 4: Run to verify pass.** Same command. Expected: all tests pass. Run `xxd testdata/calibration_v1/0/hotpixels.bin | head -2`; expected first bytes `4543 4850 0100 0000 0300 0000`.
- [ ] **Step 5: Commit.** `git add tools/edgecam_tools/calib_store.py tools/make_calibration_fixture.py tools/tests/test_calib_store.py testdata; git commit -m "feat(tools): calibration store format, validator and shared fixture"`

---

### Task 2: CFA helpers and the lens shading check (`tools`)

**Files:**
- Create: `tools/edgecam_tools/cfa.py`, `tools/edgecam_tools/shading.py`
- Test: `tools/tests/test_cfa.py`, `tools/tests/test_shading.py`

**Interfaces:**
- Produces:

  ```python
  # cfa.py
  PATTERNS = ("RGGB", "GRBG", "GBRG", "BGGR")
  def colour_at(cfa: str, position: int) -> str            # "R", "G" or "B"; position = 2 * (row % 2) + (col % 2)
  def android_to_cfa_position(cfa: str) -> list[int]      # index i over (R, G_even, G_odd, B) -> CFA position; G_even is the green on row 0
  def split_planes(frame: np.ndarray) -> np.ndarray       # (H, W) -> (4, H/2, W/2), CFA position order
  def frame_black(entry: dict) -> np.ndarray              # [4] float: dynamicBlackLevel if present, else blackLevel
  def read_hal_shading(path: Path, cfa: str, map_width: int = 17, map_height: int = 13) -> np.ndarray
      # float32 file (map_height, map_width, 4) in Android order -> same shape in CFA position order; ValueError if the size differs
  # shading.py
  GRID_W, GRID_H = 64, 48
  def flat_grid(frames: np.ndarray, blacks: np.ndarray, grid_w: int = 64, grid_h: int = 48) -> np.ndarray
      # frames (n, H, W) uint16 Bayer, blacks (n, 4) -> (grid_h, grid_w, 4) mean signal per cell over frames and pixels
  def corner_to_centre(grid: np.ndarray) -> np.ndarray     # [4]: mean of the 4 corner cells / mean of the central cells
      # central cells: rows {floor((h-1)/2), ceil((h-1)/2)} x cols {floor((w-1)/2), ceil((w-1)/2)}
  def decide(raw_ratio: np.ndarray, hal_ratio: np.ndarray | None) -> tuple[bool | None, str | None]
  def gain_map(grid: np.ndarray) -> np.ndarray             # (h, w, 4) float32: 3x3 median per channel (edges replicated), then centre / cell
  ```
  `decide` (spec D7): `p = argmin(raw_ratio)`, `r = raw_ratio[p]`; `r >= 0.85` gives `(True, None)`; `r < 0.6` gives `(False, None)`; `hal_ratio` not None and `abs(r * hal_ratio[p] - 1) <= 0.35` gives `(False, None)`; else `(None, "flat field neither flat nor matched by the HAL map")`. Non-finite `r` gives `(None, "degenerate flat field")`.

- [ ] **Step 1: Write the failing tests.**
  - `test_cfa.py`: `android_to_cfa_position` is `[0, 1, 2, 3]` for RGGB, `[1, 0, 3, 2]` for GRBG, `[2, 0, 3, 1]` for GBRG, `[3, 1, 2, 0]` for BGGR; `colour_at("GBRG", p)` for p 0..3 is G, B, R, G; `split_planes(np.arange(16).reshape(4, 4))` gives planes `[[0, 2], [8, 10]]`, `[[1, 3], [9, 11]]`, `[[4, 6], [12, 14]]`, `[[5, 7], [13, 15]]`; `read_hal_shading` on a written 13x17x4 file whose Android channel i holds value i returns, for GBRG, CFA plane values `[1, 3, 0, 2]` (position 0 is G_even = 1, position 1 is B = 3, position 2 is R = 0, position 3 is G_odd = 2); a file of the wrong size raises `ValueError`; `frame_black({"blackLevel": [64]*4, "dynamicBlackLevel": [64.5]*4})` is all 64.5 and falls back without the dynamic key.
  - `test_shading.py`: synthetic 384x512 Bayer flats (4 frames, black 64, Gaussian noise sigma 2, seed 1) with vignetting `v(x, y) = 1 - k * rho^2` where `rho` is the distance from the centre over the half-diagonal, centre signal 400 DN, per-channel extra gain (1.0, 0.9, 0.8, 1.0):
    - `k = 0.75` (corner ratio about 0.25 after cell averaging): `corner_to_centre` within 0.03 of the analytic cell-averaged value computed in the test; `decide(ratio, None) == (False, None)`.
    - `k = 0`: ratio within 0.02 of 1; `decide == (True, None)`.
    - `k = 0.3` (ratio about 0.72) with `hal_ratio` 1.0: `decide == (None, "flat field neither flat nor matched by the HAL map")`; with `hal_ratio` `1 / 0.72` it is `(False, None)`.
    - `gain_map` of the `k = 0.75` grid times the grid equals the per-channel centre value within 2% at every cell.
    - A grid with one cell set to 0.1x (dust) produces a gain map within 2% of the clean one at that cell.
    - `decide(np.array([np.nan] * 4), None) == (None, "degenerate flat field")`.
- [ ] **Step 2: Run to verify failure.** Run: `python -m pytest tools/tests/test_cfa.py tools/tests/test_shading.py -v`. Expected: import errors.
- [ ] **Step 3: Implement both modules.**
- [ ] **Step 4: Run to verify pass.** Expected: all pass.
- [ ] **Step 5: Commit.** `git commit -m "feat(tools): CFA helpers and lens shading check"`

---

### Task 3: Noise fit, noise shape and correlation factor (`tools`)

**Files:**
- Create: `tools/edgecam_tools/noise_fit.py`
- Test: `tools/tests/test_noise_fit.py`

**Interfaces:**
- Consumes: `stats.temporal_variance_detrended` semantics (re-implemented per block here, vectorised), `cfa.split_planes`.
- Produces:

  ```python
  @dataclass
  class Bin:
      signal: float
      variance: float
      blocks: int
  def block_stats(planes: np.ndarray, blacks: np.ndarray, white: float, block: int = 32) -> tuple[np.ndarray, np.ndarray]
      # planes (n, h, w) one CFA plane over n frames; blacks (n,) -> (s, v) per kept block (spec section 6.6 step 2)
  def bin_points(s: np.ndarray, v: np.ndarray, value_range: float, bins: int = 24, min_blocks: int = 8) -> list[Bin]
  def fit_linear(points: list[Bin]) -> tuple[float, float, float] | None   # (a, b, rms_relative); None if fewer than 3 points
  def fit_quality(rms_relative: float) -> str                              # "good" <= 0.10, "fair" <= 0.20, else "poor"
  def raised_cosine(n: int = 16) -> np.ndarray                             # w(x) = 0.5 - 0.5 cos(2 pi (x + 0.5) / n)
  def radial_bins(n: int = 16) -> np.ndarray                               # (n, n) int bin index in numpy fft order (spec 6.5)
  def temporal_noise(planes: np.ndarray) -> np.ndarray                     # (n, h, w) -> (n - 1, h, w) float64, (f_k - f_k+1) / sqrt(2)
  def noise_shape(noise: np.ndarray) -> tuple[list[float], float]          # (8 values, sigma^2) over central 50%, stride-16 tiles
  def correlation_factor(noise: np.ndarray) -> float                       # var(2x2 block mean) / (sigma^2 / 4)
  def dark_stats(planes: np.ndarray, blacks: np.ndarray) -> tuple[float, float]   # (temporal variance, mean offset), hot candidates excluded
  def hal_predicted_variance(noise_profile: list[float], position: int, signal_dn: float, value_range: float) -> float
      # noise_profile is the manifest's 8 numbers (S, O pairs in CFA position order); same formula as stats.predicted_variance_dn
  ```

- [ ] **Step 1: Write the failing tests** (all synthetic, seeded):
  - `test_fit_recovers_known_model`: one plane 192x256, 4 frames, per-pixel mean from a vignette spanning 20 to 600 DN, Gaussian noise with variance `0.8 * s + 4`; plus a dark set (mean 0, variance 4). `block_stats` (block 16) then `bin_points` then `fit_linear`: `a` within 3% of 0.8, `b` within 3% of 4, quality `"good"`.
  - `test_frame_brightness_flicker_is_removed`: the same frames with each frame multiplied by (1.00, 1.03, 0.98, 1.01): `a` still within 5% of 0.8.
  - `test_clipped_and_hot_blocks_are_dropped`: set one block's pixels to 1023 and one pixel to 900 in a flat 100 DN block; both blocks are absent from `block_stats` output.
  - `test_negative_intercept_is_clamped`: points with `v = 2 * s - 5` for s in 10..100 give `b == 0` and `a > 0`.
  - `test_too_few_points_is_none`: two bins give `None`.
  - `test_white_noise_shape_is_flat`: 6 frames 256x256 of white Gaussian noise: every `noise_shape` value within 0.1 of 1; `correlation_factor` within 0.05 of 1.
  - `test_correlated_noise`: white noise filtered by [1, 2, 1] / 4 along x: `correlation_factor` within 0.05 of 1.667; `noise_shape[0] > noise_shape[7]`; the weighted mean of the shape over the 256 frequencies within 0.02 of 1.
  - `test_radial_bins`: `radial_bins()[0, 0] == 0`; the bin of frequency (8, 8) is 7; counts per bin sum to 256.
  - `test_hal_prediction_matches_stats`: `hal_predicted_variance([1e-4, 1e-6] * 4, 0, 479.5, 959.0)` equals `stats.predicted_variance_dn(1e-4, 1e-6, 479.5, 959.0)`.
- [ ] **Step 2: Run to verify failure.** Run: `python -m pytest tools/tests/test_noise_fit.py -v`.
- [ ] **Step 3: Implement `noise_fit.py`.** Vectorise over blocks with reshapes; never loop over pixels in Python.
- [ ] **Step 4: Run to verify pass.**
- [ ] **Step 5: Commit.** `git commit -m "feat(tools): noise model fit with correlated-noise shape"`

---

### Task 4: Hot pixel map and the HAL hot pixel verdict (`tools`)

**Files:**
- Create: `tools/edgecam_tools/hotpixels.py`
- Test: `tools/tests/test_hotpixels.py`

**Interfaces:**
- Produces:

  ```python
  @dataclass
  class DarkSet:
      iso: int
      exposure_ns: int
      frames: np.ndarray      # (n, H, W) uint16 full Bayer
      blacks: np.ndarray      # (n, 4) CFA position order
  def excess_map(ds: DarkSet) -> tuple[np.ndarray, np.ndarray]   # ((H, W) float32 excess over the plane median of temporal medians, [4] robust sigma per plane)
  def detect_and_fit(sets: list[DarkSet], sigma: float = 8.0) -> np.ndarray   # calib_store.HOT_PIXEL_DTYPE, sorted by (y, x)
  def hot_count(ds: DarkSet, sigma: float = 8.0) -> int                       # candidates in one set
  def hal_hot_pixel_verdict(off_count: int, on_count: int, dark_signal_dn: float) -> tuple[str, str | None]
  ```
  `hal_hot_pixel_verdict` is the M0 `HotPixelVerdict` rule: dark signal above 19 DN gives `("inconclusive", "dark frames are not dark")`; off >= 20 and off >= 2 x on gives `("works", None)`; both >= 20 and `abs(off - on) <= 0.2 * max(off, on)` gives `("does_not_work", None)`; else `("inconclusive", "counts do not separate")`.
  `detect_and_fit` follows spec section 6.7; robust sigma floor 0.5 DN as in M0's `hotPixelCount`.

- [ ] **Step 1: Write the failing tests.** Synthetic 384x512 GBRG dark frames, black 64, Gaussian sigma 2, 6 frames per set, ISO 1600, exposures 0.01, 0.1, 0.25, 1, 2 s; injected pixels (excess at ISO 1600 = 16 x (offset + rate x t)):
  - A at (101, 37): offset 0, rate 5. B at (200, 101): offset 3, rate 0. C at (7, 300): offset 1, rate 2.
  - `detect_and_fit` returns exactly A, B and C (no false positives among 196,605 others), in (y, x) order, with offsets and rates within 10% (absolute 0.1 for zeros).
  - With only the 0.01 s and 2 s sets, the same three are found with the same tolerances.
  - With a single set (2 s), rates are 0 and offsets equal the excess over 16 within 10%.
  - A pixel hot in only one frame of a set (cosmic ray) is not detected.
  - `hal_hot_pixel_verdict` on (40, 10, 1.0), (40, 35, 1.0), (40, 25, 1.0), (5, 3, 1.0), (40, 10, 30.0) gives works, does_not_work, inconclusive, inconclusive, inconclusive with the reasons above.
- [ ] **Step 2: Run to verify failure.** Run: `python -m pytest tools/tests/test_hotpixels.py -v`.
- [ ] **Step 3: Implement `hotpixels.py`.**
- [ ] **Step 4: Run to verify pass.**
- [ ] **Step 5: Commit.** `git commit -m "feat(tools): hot pixel map with exposure and ISO model"`

---

### Task 5: `calibrate.py` end to end on synthetic runs (`tools`)

**Files:**
- Create: `tools/calibrate.py`, `tools/edgecam_tools/synth_calibration.py` (test helper that writes small synthetic calibration runs)
- Test: `tools/tests/test_calibrate.py`

**Interfaces:**
- Consumes: `burst.load_manifest`, `burst.read_dng`, `cfa`, `noise_fit`, `hotpixels`, `shading`, `calib_store`, `overrides.write_overrides`.
- Produces:

  ```python
  # calibrate.py
  TOOL_VERSION = "1"
  @dataclass
  class SetRef:
      kind: str               # "dark", "ladder", "darkHq", "flat"
      iso: int
      exposure_ns: int
      folder: Path
      hot_pixel_mode: int
      status: str             # "ok", "partial", "outOfRange" ("failed" sets are never returned)
      target_fraction: float | None
  def sets_from_runs(run_dirs: list[Path]) -> tuple[str, list[SetRef], dict]          # (camera_id, sets, first run manifest)
  def sets_from_m0(profile: dict, bursts_root: Path, camera_id: str = "0") -> list[SetRef]
  def build_calibration(sets: list[SetRef], camera_id: str, source: str, run_ids: list[str],
                        shading_map_size: tuple[int, int] = (17, 13)) -> tuple[dict, np.ndarray | None, np.ndarray | None]
  def main(argv: list[str] | None = None) -> int
  # synth_calibration.py
  def write_synthetic_run(root: Path, truth: dict, width: int = 256, height: int = 192) -> Path
      # writes calibration_run.json and burst folders (tifffile DNG-like files with CFA photometric, burst.json with frames,
      # dynamicBlackLevel, whiteLevel 1023, noiseProfile, shading_00.bin of 13x17x4 Android-order gains) following truth:
      # {"cfa", "isos", "a", "b", "vignette_k", "hal_corner_gain", "hot": [(x, y, offset, rate)], "ladder_exposures_ns", "hq_suppresses": bool}
  ```
  `sets_from_m0`: dark sets from `rawIsClean.evidence.darkBursts` (kind `dark`), flat sets from `flatBursts` (kind `flat`, `target_fraction` 0.40, status `ok` if the first frame's centre level is within `[0.24, 0.56]` of range, else `outOfRange`), and every camera-0 burst under `bursts_root` with ISO 1600 and exposure above 1 s (kind `ladder`, status `partial` if it has fewer than 6 frames). The ladder at 10 ms comes from the dark sets.
  `build_calibration` produces the full section 6.2 document: noise per ISO (6.6), shape and factor (6.5) from the ISO's 0.40 flat (else the dark set), `halRatio` from the 0.40 flat's first frame noise profile, dark current per ladder ISO, hot pixels (6.7), shading (5.4), `halHotPixelCorrection` (from the `darkHq` set against the ladder set at the same ISO and exposure; "no high-quality-mode frames" if none), colour skipped, and `skipped` listing every skipped or inconclusive item.
  CLI exactly as spec section 7.1. Frames are read one set at a time; peak memory stays under 1 GB.

- [ ] **Step 1: Write the failing tests.**
  - `test_synthetic_run_end_to_end(tmp_path)`: `write_synthetic_run` with ISOs [100, 1600], `a` [0.1, 1.6], `b` [0.5, 8.0] (same for all channels), vignette 0.75, HAL corner gain 3.5, three hot pixels, ladder exposures [10 ms, 250 ms, 2 s], `hq_suppresses = True`; run `main(["--runs", run, "--out", out])` returns 0; `calib_store.validate(out / "0") == []`; fitted `a` and `b` within 5% of truth for every ISO and channel; `shading.rawShadingApplied is False`; `hotPixels.count == 3`; `halHotPixelCorrection.verdict == "works"`; `colour.status == "skipped"`; `skipped` contains an entry with item `"colour"`.
  - `test_failed_sets_are_ignored(tmp_path)`: mark one flat set `failed` in the run manifest; the run still calibrates.
  - `test_iso_with_too_few_points_is_skipped(tmp_path)`: an ISO whose only flat is a constant 0 DN frame has no entry in `noise.isos` and a `skipped` entry naming the ISO.
  - `test_no_ladder_means_hot_pixels_skipped(tmp_path)`: without ladder sets, `hotPixels.status == "skipped"` and no `hotpixels.bin`.
  - `test_exit_1_when_nothing_fits(tmp_path)`: a run with only dark sets of one frame each returns 1.
  - `test_from_m0_on_pulled_data` (skips if `$EDGECAM_DATA/profile/device_profile.json` is missing): `main(["--from-m0", profile, "--bursts", bursts, "--out", tmp])` returns 0; the store validates; it has ISOs 100 to 25600 that M0 captured (at least 1600, 6400, 12800, 25600); `shading.rawShadingApplied is False`; ISO 1600 `halRatio` within 0.15 of 0.47; `source == "m0-probe-bursts"`.
- [ ] **Step 2: Run to verify failure.** Run: `python -m pytest tools/tests/test_calibrate.py -v`.
- [ ] **Step 3: Implement `calibrate.py` and `synth_calibration.py`.**
- [ ] **Step 4: Run to verify pass.** Expected: all pass (the real-data test runs on this Mac and takes under 5 minutes).
- [ ] **Step 5: Commit.** `git commit -m "feat(tools): calibrate.py fits a store from calibration runs or M0 bursts"`

---

### Task 6: Provisional calibration from the M0 data, and the M1 report generator (`tools`)

**Files:**
- Create: `tools/m1_report.py`, `tools/edgecam_tools/m1_report_render.py`
- Test: `tools/tests/test_m1_report.py`
- Produces data (not committed): `$EDGECAM_DATA/calibration/provisional/0/`

**Interfaces:**
- Produces:

  ```python
  # m1_report_render.py
  def noise_table(doc: dict) -> str          # Markdown: ISO | a (per channel) | b (per channel) | fit | halRatio | correlation factor
  def skipped_lines(doc: dict) -> list[str]
  def render(doc: dict, hot_pixels: np.ndarray | None, plots_rel: str | None) -> str
  def plots(doc: dict, hot_pixels, gains, out_dir: Path, binned: dict | None = None) -> list[Path]   # PNGs: noise_iso<N>.png, noise_shape.png, hot_rates.png, shading_row.png
  ```
  `m1_report.py <store camera folder> --out <md> [--plots <dir>]`. Report sections exactly as spec section 7.2. A `source` of `m0-probe-bursts` makes the first line under the title "Provisional: fitted from the M0 probe bursts, not from a calibration run." The binned points for the plots are recomputed only if `--bursts`/`--runs` are passed; otherwise the plots show the fitted lines only.

- [ ] **Step 1: Write the failing tests** on the shared fixture: `noise_table` has a row for ISO 100 and ISO 1600 containing "1.8" and "fair"; `skipped_lines` has 2 lines, one containing "no ColorChecker available"; `render` of the fixture contains the headings "Noise model", "Correlated noise", "Hot pixels", "Lens shading", "HAL hot pixel correction", "Skipped" in that order and does not contain "Provisional"; with `source` changed to `m0-probe-bursts` the body starts with the provisional sentence; `plots` on the fixture writes exactly `["noise_iso100.png", "noise_iso1600.png", "noise_shape.png", "hot_rates.png", "shading_row.png"]`.
- [ ] **Step 2: Run to verify failure.** Run: `python -m pytest tools/tests/test_m1_report.py -v`.
- [ ] **Step 3: Implement both files.**
- [ ] **Step 4: Run to verify pass.**
- [ ] **Step 5: Produce the provisional store and a provisional report.**

  Run: `python tools/calibrate.py --from-m0 $EDGECAM_DATA/profile/device_profile.json --bursts $EDGECAM_DATA/bursts --out $EDGECAM_DATA/calibration/provisional && python tools/m1_report.py $EDGECAM_DATA/calibration/provisional/0 --out docs/reports/m1/provisional.md --plots docs/reports/m1/provisional`
  Expected: exit 0; one line per fitted ISO; "shading: raw not shaded (corner/centre 0.2x), gain map written"; a hot pixel count; `docs/reports/m1/provisional.md` starts with the provisional sentence. Record in the commit message body the fitted ISO list and the `halRatio` per ISO.
- [ ] **Step 6: Commit.** `git add tools/m1_report.py tools/edgecam_tools/m1_report_render.py tools/tests/test_m1_report.py docs/reports/m1; git commit -m "feat(tools): M1 report generator and provisional calibration from M0 data"`

---

### Task 7: `ResultStore`, calibration store schema and loader (`core`)

**Files:**
- Create: `core/src/main/kotlin/com/edgecam/core/probe/ResultStore.kt`, `core/src/main/kotlin/com/edgecam/core/calibration/CalibrationFile.kt`, `core/src/main/kotlin/com/edgecam/core/calibration/CalibrationStore.kt`
- Modify: `core/src/main/kotlin/com/edgecam/core/ProfileStore.kt` (implements `ResultStore`), `core/src/main/kotlin/com/edgecam/core/probe/ProbeRunner.kt` (takes `ResultStore`), `core/build.gradle.kts` (test system property `edgecam.testdata` = `rootProject.file("testdata").absolutePath`)
- Test: `core/src/test/kotlin/com/edgecam/core/probe/ProbeRunnerResultStoreTest.kt`, `core/src/test/kotlin/com/edgecam/core/calibration/CalibrationStoreTest.kt`

**Interfaces:**
- Produces:

  ```kotlin
  interface ResultStore {
      fun saveTest(cameraId: String, name: String, result: TestResult)
      fun savedTests(cameraId: String): Set<String>
  }
  class ProfileStore(dir: File) : ResultStore            // unchanged behaviour; existing methods gain `override`
  class ProbeRunner(tests: List<ProbeTest>, store: ResultStore, thermalSevere: StateFlow<Boolean>, nowMs: () -> Long = ...)

  @Serializable data class CalDevice(val model: String, val buildFingerprint: String)
  @Serializable data class CalSensor(val width: Int, val height: Int, val cfa: String, val whiteLevel: Int, val blackLevel: List<Double>)
  @Serializable data class CalNoiseIso(val iso: Int, val exposureNs: Long, val a: List<Double>, val b: List<Double>, val signalRangeDn: List<Double>,
      val points: Int, val fitRmsRelative: Double, val fitQuality: String, val spatialCorrelationFactor: Double, val noiseShape: List<Double>, val halRatio: Double? = null)
  @Serializable data class CalDarkCurrent(val iso: Int, val exposuresNs: List<Long>, val varianceDn2: List<List<Double>>, val meanOffsetDn: List<List<Double>>)
  @Serializable data class CalNoise(val model: String, val isos: List<CalNoiseIso>, val darkCurrent: List<CalDarkCurrent>)
  @Serializable data class CalHotPixels(val status: String, val reason: String? = null, val file: String? = null, val count: Int, val detectionSigma: Double,
      val isos: List<Int>, val maxExposureNs: Long)
  @Serializable data class CalShading(val status: String, val reason: String? = null, val rawShadingApplied: Boolean? = null,
      val rawCornerToCentre: List<Double>? = null, val halMapCornerToCentre: List<Double>? = null, val iso: Int? = null,
      val file: String? = null, val gridWidth: Int, val gridHeight: Int)
  @Serializable data class CalVerdict(val verdict: String, val reason: String? = null, val offCount: Int, val onCount: Int)
  @Serializable data class CalSkipped(val item: String, val reason: String)
  @Serializable data class CalColour(val status: String, val reason: String)
  @Serializable data class CalibrationFile(val schemaVersion: Int, val cameraId: String, val createdAt: String, val toolVersion: String,
      val source: String, val runIds: List<String>, val device: CalDevice, val sensor: CalSensor, val channelOrder: String, val noise: CalNoise,
      val hotPixels: CalHotPixels, val shading: CalShading, val halHotPixelCorrection: CalVerdict, val colour: CalColour, val skipped: List<CalSkipped>)

  sealed interface CalibrationLoad {
      data class Loaded(val calibration: CalibrationFile) : CalibrationLoad
      data object Missing : CalibrationLoad
      data class UnsupportedSchema(val found: Int) : CalibrationLoad
      data class Invalid(val problems: List<String>) : CalibrationLoad
  }
  class CalibrationStore(private val storeRoot: File, private val incomingRoot: File) {
      fun load(cameraId: String): CalibrationLoad                     // storeRoot/<cameraId>
      fun validate(cameraDir: File): CalibrationLoad                  // same checks as calib_store.validate (Task 1)
      /** Each incomingRoot/<id>: validate; Loaded with cameraId == id replaces storeRoot/<id> (copy to storeRoot/.<id>.new,
       *  delete the old folder, rename) and deletes the incoming folder; anything else is left in place. */
      fun importIncoming(): Map<String, CalibrationLoad>
      companion object {
          const val SCHEMA_VERSION = 1
          fun summary(cameraId: String, load: CalibrationLoad): List<Pair<String, String>>
      }
  }
  ```
  JSON decoding uses `ignoreUnknownKeys = true`; `schemaVersion` is read from the parsed `JsonObject` before decoding the rest, so a schema 2 file with different keys still yields `UnsupportedSchema(2)`. Binary checks are the same as Task 1.
  `summary` rows for `Loaded`: "Schema" "1", "Created", "Source", "ISOs" ("100, 1600"), "Hot pixels" ("3"), "Lens shading" ("RAW not shaded: gain map applied" / "RAW already shaded" / "inconclusive: <reason>" / "skipped: <reason>"), "HAL hot pixel correction" (verdict and reason), "Skipped" (items joined by ", "). For `Missing`: one row "Calibration" "No calibration for camera <id>". For `UnsupportedSchema`: "Calibration schema <n> is not supported (this app reads schema 1)". For `Invalid`: one row per problem plus "The previous calibration was kept."

- [ ] **Step 1: Write the failing tests.**
  - `ProbeRunnerResultStoreTest.runnerWritesToAnyResultStore`: a `ProbeRunner` with an in-memory `ResultStore` fake and one fake test saves the result in the fake; `resume = true` skips a name the fake reports saved. All existing `ProbeRunnerTest` cases still pass unchanged.
  - `CalibrationStoreTest` (copies `System.getProperty("edgecam.testdata")/calibration_v1/0` into a `TemporaryFolder`):
    - `fixtureLoads`: `Loaded`, `noise.isos[1].a[2] == 1.8`, `hotPixels.count == 3`, `shading.rawShadingApplied == false`.
    - `schema2IsUnsupported`: rewrite `schemaVersion` to 2 and delete the `noise` key; result `UnsupportedSchema(2)`.
    - `missingFolderIsMissing`.
    - `corruptionsAreInvalid`: truncated `hotpixels.bin`, wrong magic in `shading_gain.bin`, `a` with 3 values, unsorted hot pixels; each `Invalid` with a problem containing the file or key name.
    - `importReplacesOnlyWhenValid`: store holds the fixture; incoming `0/` is a copy with `createdAt` changed: after `importIncoming`, the store has the new `createdAt` and `incoming/0` is gone. Then incoming `0/` with a truncated binary: result `Invalid`, the store still has the previous `createdAt`, `incoming/0` still exists.
    - `importRefusesCameraIdMismatch`: incoming folder `2/` holding a `cameraId "0"` file stays in place, result `Invalid` with "cameraId 0 does not match folder 2".
    - `summaryRows`: the fixture summary contains ("ISOs", "100, 1600") and ("Lens shading", "RAW not shaded: gain map applied").
- [ ] **Step 2: Run to verify failure.** Run: `./gradlew :core:test --tests "com.edgecam.core.calibration.*" --tests "com.edgecam.core.probe.*"`. Expected: unresolved references.
- [ ] **Step 3: Implement.** Keep `ProfileStore`'s public API unchanged apart from `override`.
- [ ] **Step 4: Run to verify pass.** Run: `./gradlew :core:test`. Expected: every `core` test passes, old and new.
- [ ] **Step 5: Commit.** `git commit -m "feat(core): ResultStore, calibration store schema, validation and import"`

---

### Task 8: Calibration plan, exposure solver and run store (`core`)

**Files:**
- Create: `core/src/main/kotlin/com/edgecam/core/calibration/CalibrationPlan.kt`, `ExposureSolver.kt`, `CalibrationRun.kt` (same package directory)
- Test: `core/src/test/kotlin/com/edgecam/core/calibration/CalibrationPlanTest.kt`, `ExposureSolverTest.kt`, `CalibrationRunStoreTest.kt`

**Interfaces:**
- Produces:

  ```kotlin
  @Serializable enum class SetKind { @SerialName("dark") DARK, @SerialName("ladder") LADDER, @SerialName("darkHq") DARK_HQ, @SerialName("flat") FLAT }
  @Serializable enum class ExposureRoute { @SerialName("standard") STANDARD, @SerialName("E") VENDOR_E }
  @Serializable enum class SetStatus { @SerialName("ok") OK, @SerialName("partial") PARTIAL, @SerialName("outOfRange") OUT_OF_RANGE, @SerialName("failed") FAILED }
  data class PlannedSet(val kind: SetKind, val iso: Int, val exposureNs: Long?, val route: ExposureRoute, val frames: Int,
      val targetFraction: Double? = null, val hotPixelMode: Int = 0)    // exposureNs null = metered (flats)
  object CalibrationPlan {
      val NOISE_ISOS = listOf(100, 200, 400, 800, 1600, 3200, 6400, 12800, 25600)
      val LADDER_ISOS = listOf(1600, 6400, 25600)
      val FLAT_LEVELS = listOf(0.15, 0.40, 0.75)
      const val DARK_EXPOSURE_NS = 10_000_000L
      const val LADDER_SHORT_NS = 100_000_000L
      const val LADDER_MID_NS = 1_000_000_000L
      const val NOISE_FRAMES = 4
      const val LADDER_FRAMES = 6
      const val HQ_ISO = 1600
      const val MIN_FRAMES_KEPT = 3
      fun isos(candidates: List<Int>, isoMin: Int, isoMax: Int): List<Int>
      /** Ascending, de-duplicated: 100 ms, standardMaxNs, 1 s, longestWorkingNs; none above longestWorkingNs; those above
       *  standardMaxNs are VENDOR_E and are dropped when vendorRouteE is false. */
      fun ladderExposures(standardMaxNs: Long, longestWorkingNs: Long, vendorRouteE: Boolean): List<Pair<Long, ExposureRoute>>
      /** Dark sets (each ISO, 10 ms), then ladder sets (each ladder ISO x each ladder exposure), then one DARK_HQ set
       *  (HQ_ISO clamped to the range, longest ladder exposure, hotPixelMode 2). */
      fun darkSession(isoMin: Int, isoMax: Int, standardMaxNs: Long, longestWorkingNs: Long, vendorRouteE: Boolean): List<PlannedSet>
      fun flatSession(isoMin: Int, isoMax: Int): List<PlannedSet>       // each ISO x each level, exposure metered
      fun bytesNeeded(sets: List<PlannedSet>, bytesPerFrame: Long): Long
      /** OK if saved == requested; PARTIAL if saved >= MIN_FRAMES_KEPT; else FAILED. */
      fun statusFor(framesRequested: Int, framesSaved: Int): SetStatus
  }
  object ExposureSolver {
      const val TOLERANCE = 0.4
      fun exposureFor(targetFraction: Double, meteredFraction: Double, meteredExposureNs: Long, minNs: Long, maxNs: Long): Long?
      fun withinTolerance(targetFraction: Double, measuredFraction: Double): Boolean     // measured in [0.6, 1.4] x target
      fun route(exposureNs: Long, standardMaxNs: Long): ExposureRoute
  }
  @Serializable data class CalibrationSetRecord(val kind: SetKind, val iso: Int, val exposureNs: Long, val route: ExposureRoute,
      val targetFraction: Double? = null, val measuredFraction: Double? = null, val hotPixelMode: Int = 0, val folder: String?,
      val framesRequested: Int, val framesSaved: Int, val status: SetStatus, val reason: String? = null)
  @Serializable data class CalibrationRunManifest(val schemaVersion: Int = 1, val runId: String, val cameraId: String, val appVersion: String,
      val model: String, val buildFingerprint: String, val createdAt: String, val steps: Map<String, TestResult> = emptyMap())
  object CalibrationRunJson {
      fun encode(m: CalibrationRunManifest): String
      fun decode(text: String): CalibrationRunManifest
      fun setsEvidence(sets: List<CalibrationSetRecord>): JsonObject      // {"sets": [...]}
      fun sets(result: TestResult): List<CalibrationSetRecord>
  }
  class CalibrationRunStore private constructor(val runDir: File) : ResultStore {
      val burstsDir: File                                                  // runDir/bursts
      fun manifest(): CalibrationRunManifest
      override fun saveTest(cameraId: String, name: String, result: TestResult)   // IllegalStateException if cameraId differs from the run's
      override fun savedTests(cameraId: String): Set<String>
      companion object {
          /** runsRoot/yyyy-MM-dd_HH-mm-ss (then _2, _3 ...), with calibration_run.json written (temp file then rename). */
          fun create(runsRoot: File, now: LocalDateTime, cameraId: String, appVersion: String, model: String, buildFingerprint: String): CalibrationRunStore
          fun open(runDir: File): CalibrationRunStore
          /** Most recent run for cameraId that lacks at least one of flows; null if none. */
          fun latestUnfinished(runsRoot: File, cameraId: String, flows: Set<String>): CalibrationRunStore?
      }
  }
  ```

- [ ] **Step 1: Write the failing tests.**
  - `CalibrationPlanTest`: `isos(NOISE_ISOS, 100, 25600)` is all nine; `isos(NOISE_ISOS, 100, 6400)` stops at 6400. `ladderExposures(249_986_056, 1_999_888_448, true)` is `[(100_000_000, STANDARD), (249_986_056, STANDARD), (1_000_000_000, VENDOR_E), (1_999_888_448, VENDOR_E)]`; with `false` only the first two; with longest `249_986_056` only the first two. `darkSession(100, 25600, 249_986_056, 1_999_888_448, true)` has 22 sets (9 dark, 12 ladder, 1 DARK_HQ at ISO 1600, 1_999_888_448 ns, hotPixelMode 2) and 114 frames; `bytesNeeded(it, 4096L * 3072 * 2) == 114L * 25_165_824`. `flatSession(100, 25600)` has 27 sets, 108 frames, every `exposureNs` null. `statusFor(4, 4) == OK`, `(6, 3) == PARTIAL`, `(6, 2) == FAILED`.
  - `ExposureSolverTest`: `exposureFor(0.40, 0.20, 10_000_000, 18_500, 2_000_000_000) == 20_000_000`; clamped to max and min at both ends; `meteredFraction` 0 or NaN gives null. `withinTolerance(0.40, 0.24)` and `(0.40, 0.56)` true; `(0.40, 0.23)` and `(0.40, 0.57)` false. `route(249_986_056, 249_986_056) == STANDARD`, `route(249_986_057, 249_986_056) == VENDOR_E`.
  - `CalibrationRunStoreTest` (TemporaryFolder): `create` twice at the same second gives `..._2`; `saveTest("0", "darkNoise", r)` then `open(runDir).savedTests("0") == setOf("darkNoise")`; `saveTest("2", ...)` throws `IllegalStateException`; a record list round-trips through `setsEvidence` and `sets`; JSON contains `"outOfRange"` and `"E"` for those values; `latestUnfinished` returns the newer of two runs when it lacks `flatField`, and null when every run has all flows.
- [ ] **Step 2: Run to verify failure.** Run: `./gradlew :core:test --tests "com.edgecam.core.calibration.*"`.
- [ ] **Step 3: Implement the three files.**
- [ ] **Step 4: Run to verify pass.**
- [ ] **Step 5: Commit.** `git commit -m "feat(core): calibration plan, exposure solver and run store"`

---

### Task 9: Calibration capture flows (`camera`)

Needs the phone connected over USB for Step 4 (no scene setup; prompts are auto-confirmed).

**Files:**
- Create in `camera/src/main/java/com/edgecam/camera/calibration/`: `CalibrationSteps.kt`, `DarkNoiseStep.kt`, `DarkLadderStep.kt`, `FlatFieldStep.kt`, `SetCapture.kt`
- Test: `camera/src/androidTest/java/com/edgecam/camera/calibration/CalibrationFlowTests.kt`

**Interfaces:**
- Consumes: `ProbeEnvironment`, `BurstCapturer`, `CaptureSettings`, `PatchMeter`, `BurstStore`, `ProfileStore` (for `longExposure` evidence), `CalibrationPlan`, `ExposureSolver`, `CalibrationRunStore`, `CalibrationRunJson`, `IspVerdict.MAX_DARK_SIGNAL_DN`, `longExposureSettings`, `TagRecorder`.
- Produces:

  ```kotlin
  object CalibrationSteps {
      const val DARK_NOISE = "darkNoise"; const val DARK_LADDER = "darkLadder"; const val FLAT_FIELD = "flatField"
      val DARK_SESSION = listOf(DARK_NOISE, DARK_LADDER); val FLAT_SESSION = listOf(FLAT_FIELD)
      /** env.capturer must write into run.burstsDir (the caller builds that environment with forRun). */
      fun forSession(env: ProbeEnvironment, run: CalibrationRunStore, names: List<String>): List<ProbeTest>
      /** A copy of env whose capturer's BurstStore is rooted at run.burstsDir. */
      fun forRun(env: ProbeEnvironment, run: CalibrationRunStore): ProbeEnvironment
  }
  /** Captures one planned set with persist = true; returns its record. Retries once when fewer than MIN_FRAMES_KEPT frames
   *  have DNGs. A CameraFailure propagates. */
  internal suspend fun captureSet(env: ProbeEnvironment, cameraId: String, set: PlannedSet, exposureNs: Long,
      standardMaxNs: Long, measuredFraction: Double? = null): CalibrationSetRecord
  ```
  Configuration E sets are built with `longExposureSettings` and then `copy(maxRequestsInFlight = 4)`; standard-route sets leave the default. Step names, timeouts and prompts are those of spec sections 5.1 to 5.3 (exact strings). Each step's `TestResult`: verdict `works` if every planned set is `OK` or `PARTIAL`, else `inconclusive` with reason listing the set statuses; evidence `CalibrationRunJson.setsEvidence(records)` plus `isoRange`, `standardMaxNs`, `longestWorkingNs`, `vendorRouteE`. The dark check reuses `PatchMeter.read` (1 frame, nothing saved). Long exposure facts come from `env.profiles.load()?.cameras[id]?.tests["longExposure"]?.evidence` (`maxWorkingExposureNs`, `bestConfiguration`); without them only standard-route exposures are planned and the evidence says `"longExposure": "not probed"`. Free space is checked for the whole step before its first capture with `BurstStore(run.burstsDir).requireSpace`.

- [ ] **Step 1: Write the failing instrumented tests** (auto-confirm prompts; scene is whatever the phone sees; each test uses its own run under the instrumentation app's files folder and deletes it afterwards):
  - `darkNoise_evidenceListsEveryIso`: with the plan's ISOs limited to the two lowest in range (test-only constructor parameter `isoOverride`), the result's sets have 2 entries of kind `dark`, each with an existing folder under `run.burstsDir` holding `framesSaved` DNGs and a `burst.json`, or status `failed` with a reason. If the phone is not covered the verdict is `inconclusive` "dark frames are not dark" and no set is captured; the test accepts either outcome but asserts the matching evidence.
  - `darkLadder_usesVendorRouteAboveStandardMax`: with `isoOverride = [1600]` and the real profile, every set above the standard maximum has route `E`, and its burst's manifest `requested.extraTags` records the tags (as M0's long exposure bursts do); every route-E set has status `ok` with all 6 frames saved (the 4-in-flight limit makes full bursts expected); the DARK_HQ set has `hotPixelMode` 2. A unit-level check in the same file asserts that the settings `captureSet` builds for a route-E set have `maxRequestsInFlight == 4` and for a standard set the default.
  - `flatField_recordsMeteredLevels`: with `isoOverride = [1600]`, three flat sets each with non-null `measuredFraction` and a status in {ok, outOfRange, partial, failed}.
  - `insufficientSpace_refusesBeforeCapture`: with a `BurstStore` whose `usableSpace` returns 1 byte, the step result is `does_not_work` with `InsufficientSpaceException` evidence `neededBytes` and no folder is created.
- [ ] **Step 2: Run to verify failure.** Run: `./gradlew :camera:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.edgecam.camera.calibration.CalibrationFlowTests`. Expected: compilation fails.
- [ ] **Step 3: Implement the five files.** No frame is held on the heap: flows only meter centre patches through `PatchMeter` and save bursts.
- [ ] **Step 4: Run to verify pass on the phone.** Same command. Expected: 4 tests pass.
- [ ] **Step 5: Commit.** `git commit -m "feat(camera): dark, dark ladder and flat field calibration flows"`

---

### Task 10: Calibrate tab (`app`) and adb transfer (`tools`)

Needs the phone connected over USB for Step 6 (no scene setup).

**Files:**
- Create: `app/src/main/java/com/edgecam/app/CalibrationScreen.kt`, `app/src/main/java/com/edgecam/app/CalibrationViewModel.kt`; modify `MainActivity.kt` (third tab "Calibrate"), `tools/pull.sh`
- Test: `tools/tests/test_pull_sh.py`

**Interfaces:**
- Consumes: `CalibrationStore`, `CalibrationRunStore`, `CalibrationSteps`, `ProbeRunner`, `ProbeState`, the Probe tab's setup-prompt and progress composables (reuse, do not copy).
- Produces: the screen in spec section 8. Paths under `getExternalFilesDir(null)`: `calibration/store/`, `calibration/incoming/`, `calibration/runs/`. `importIncoming()` runs every time the tab opens; its non-`Loaded` outcomes are shown above the stored card. "Dark session" and "Flat session" create a run with `CalibrationRunStore.create` and run `forSession` through a `ProbeRunner` whose store is the run; "Continue" uses `latestUnfinished`. The camera is exclusive between tabs exactly as the Probe tab already enforces.
  `pull.sh` options exactly as spec section 7.3. `--push-calibration DIR` runs `python -c` with `calib_store.validate` on DIR first and exits 2 on any problem, printing them; it reads `cameraId` from `DIR/calibration.json`. Both direct and `run-as` access modes are supported, as for the existing options.

- [ ] **Step 1: Write the failing tests** in `test_pull_sh.py`. Each test puts a fake `adb` script first on `PATH` (a Python script that logs its arguments to a file and emulates `shell ls`, `shell find ... | wc`, `pull`, `push`, `shell rm -r` against a fake phone folder in `tmp_path`), sets `EDGECAM_DATA` to `tmp_path/data`, and runs `bash tools/pull.sh ...`:
  - `--calibration-runs` copies two fake runs and skips one already present.
  - `--calibration-runs --delete-pulled-runs` deletes on the "phone" only the runs whose file counts and byte totals match; a run with a mismatched size stays and the script prints "kept <runId>: size differs".
  - `--push-calibration testdata/calibration_v1/0` pushes three files to `files/calibration/incoming/0/`.
  - `--push-calibration` with a schema 2 copy exits 2, prints "schemaVersion 2 is not supported", and calls no `adb push`.
  - `--pull-calibration` copies the fake store to `$EDGECAM_DATA/calibration/phone-store/`.
- [ ] **Step 2: Run to verify failure.** Run: `python -m pytest tools/tests/test_pull_sh.py -v`.
- [ ] **Step 3: Implement the `pull.sh` options**, then the screen and view model.
- [ ] **Step 4: Run to verify pass.** Run: `python -m pytest tools/tests/test_pull_sh.py -v && ./gradlew :app:assembleDebug`. Expected: tests pass; BUILD SUCCESSFUL.
- [ ] **Step 5: Push the provisional store and check the app.** Run: `./gradlew :app:installDebug && tools/pull.sh --push-calibration $EDGECAM_DATA/calibration/provisional/0 && adb shell am start -n com.edgecam.app/.MainActivity`. Open the Calibrate tab. Expected: the stored card shows "Source m0-probe-bursts", the ISO list from Task 6, "Lens shading: RAW not shaded: gain map applied". Then push a schema 2 copy by hand with `adb push` into `incoming/0/`, reopen the tab, and confirm "Calibration schema 2 is not supported (this app reads schema 1)" with the provisional store still shown.
- [ ] **Step 6: Commit.** `git commit -m "feat(app,tools): Calibrate tab and calibration transfer over adb"`

---

### Task 11: C++ project skeleton and the calibration loader (`pipeline`)

**Files:**
- Create: `pipeline/CMakeLists.txt`, `pipeline/CMakePresets.json`, `pipeline/cmake/Dependencies.cmake`, `pipeline/include/edgecam/calibration.h`, `pipeline/src/calibration.cpp`, `pipeline/tests/CMakeLists.txt`, `pipeline/tests/calibration_test.cpp`
- Modify: `tools/install-toolchain.sh` (installs the newest `cmake;3.31.x` or later SDK CMake package, which includes Ninja), `tools/env.sh` (prepends the newest `$ANDROID_HOME/cmake/*/bin` to `PATH`), `.gitignore` (`pipeline/build/`)

**Interfaces:**
- Produces:

  ```cpp
  // pipeline/include/edgecam/calibration.h
  namespace edgecam {
  constexpr int kCalibrationSchemaVersion = 1;
  enum class CalibrationError { kNone, kNotFound, kMalformed, kUnsupportedSchema, kMissingFile, kBadBinary };
  struct NoiseIsoEntry {
      int iso = 0;
      int64_t exposureNs = 0;
      std::array<double, 4> a{}, b{};
      std::array<double, 2> signalRangeDn{};
      int points = 0;
      double fitRmsRelative = 0;
      std::string fitQuality;
      double spatialCorrelationFactor = 1;
      std::array<double, 8> noiseShape{};
      std::optional<double> halRatio;
  };
  struct DarkCurrentEntry {
      int iso = 0;
      std::vector<int64_t> exposuresNs;
      std::vector<std::array<double, 4>> varianceDn2, meanOffsetDn;
  };
  struct HotPixel { uint16_t x = 0, y = 0; float offsetDn100 = 0, rateDnPerS100 = 0; };
  struct ShadingCalibration {
      std::string status;                       // "measured", "skipped", "inconclusive"
      std::string reason;                       // empty when null
      std::optional<bool> rawShadingApplied;
      int gridWidth = 0, gridHeight = 0;
      std::vector<float> gains;                 // gridHeight * gridWidth * 4, index ((gy * gridWidth) + gx) * 4 + p; empty unless measured
  };
  struct SensorInfo { int width = 0, height = 0; std::string cfa; int whiteLevel = 0; std::array<double, 4> blackLevel{}; };
  struct Calibration {
      int schemaVersion = 0;
      std::string cameraId, createdAt, source, model, buildFingerprint;
      SensorInfo sensor;
      std::vector<NoiseIsoEntry> noise;         // ascending ISO, non-empty
      std::vector<DarkCurrentEntry> darkCurrent;
      std::string hotPixelStatus;
      std::vector<HotPixel> hotPixels;          // sorted by (y, x)
      double hotPixelDetectionSigma = 8;
      ShadingCalibration shading;
      std::string halHotPixelVerdict;
      std::vector<std::pair<std::string, std::string>> skipped;   // (item, reason)
  };
  struct CalibrationLoad {
      CalibrationError error = CalibrationError::kNone;
      std::string message;                      // names the key or file; for kUnsupportedSchema: "calibration schema 2 is not supported (expected 1)"
      std::optional<Calibration> calibration;   // set only when error == kNone
  };
  /** cameraDir holds calibration.json and its binaries. Never throws. */
  CalibrationLoad loadCalibration(const std::string& cameraDir);
  }  // namespace edgecam
  ```
  CMake: `project(edgecam_pipeline LANGUAGES CXX)`, C++17, warnings as errors on our targets (`-Wall -Wextra -Werror`); library target `edgecam_pipeline` (static) with `src/calibration.cpp`; `Dependencies.cmake` fetches GoogleTest and nlohmann/json by release tag and URL hash (latest stable releases at implementation time, pinned). Presets: `host` (Ninja, RelWithDebInfo, `build/host`), `host-debug` (Ninja, Debug, AddressSanitizer and UndefinedBehaviorSanitizer, `build/host-debug`); matching build and test presets. Tests get the compile definition `EDGECAM_TESTDATA="<repo>/testdata"`.

- [ ] **Step 1: Install the SDK CMake package and check the tools.** Run: `tools/install-toolchain.sh && source tools/env.sh && cmake --version && ninja --version && clang++ --version`. Expected: CMake 3.28 or newer, Ninja, Apple clang.
- [ ] **Step 2: Write the failing tests** in `calibration_test.cpp` (each mutation on a copy in a temporary folder made with `std::filesystem::temp_directory_path`):
  - `LoadsFixture`: no error; `noise.size() == 2`; `noise[1].a[2] == 1.8`; `noise[1].noiseShape[0] == 1.4`; `darkCurrent[0].varianceDn2[1][0] == 10`; `hotPixels` equal to the three fixture records in order; `shading.rawShadingApplied == false`; `shading.gains[((2 * 4) + 3) * 4 + 1]` within 1e-6 of 1.51; `sensor.cfa == "GBRG"`; `skipped.size() == 2`.
  - `RefusesSchema2`: `schemaVersion` 2 gives `kUnsupportedSchema`, message exactly "calibration schema 2 is not supported (expected 1)", no calibration.
  - `RefusesSchema2EvenWithOtherKeysMissing`: schema 2 with the `noise` key removed still gives `kUnsupportedSchema` (the version is checked first).
  - `NotFound`, `MalformedJson` (truncated text), `WrongArrayLength` (`a` with 3 values gives `kMalformed`, message containing "noise.isos[0].a"), `MissingBinary` (`kMissingFile`, message containing "hotpixels.bin"), `TruncatedHotPixels` (`kBadBinary`), `WrongShadingMagic` (`kBadBinary`), `GridMismatch` (`kBadBinary`, message containing "4x3"), `UnknownKeysIgnored`.
- [ ] **Step 3: Run to verify failure.** Run: `cd pipeline && cmake --preset host && cmake --build --preset host`. Expected: build fails, `edgecam/calibration.h` not found.
- [ ] **Step 4: Implement `calibration.cpp`** with nlohmann/json; all parsing inside a try block that maps exceptions to `kMalformed`; binaries read with `std::ifstream` in binary mode and decoded little-endian explicitly (no struct casts).
- [ ] **Step 5: Run to verify pass.** Run: `cd pipeline && cmake --build --preset host && ctest --preset host --output-on-failure && cmake --preset host-debug && cmake --build --preset host-debug && ctest --preset host-debug --output-on-failure`. Expected: all tests pass in both presets, with no sanitizer report.
- [ ] **Step 6: Load the provisional store.** Add a test `LoadsProvisionalStoreWhenPresent` that reads the folder in the environment variable `EDGECAM_STORE` if set, else `$EDGECAM_DATA/calibration/provisional/0`, and calls `GTEST_SKIP()` if it is absent; asserts no error and `sensor.width == 4096`. Run `ctest --preset host -R Provisional --output-on-failure`. Expected: pass.
- [ ] **Step 7: Commit.** `git commit -m "feat(pipeline): CMake project and calibration store loader"`

---

### Task 12: Cross-reader agreement check (`tools`, `core`, `pipeline`)

**Files:**
- Create: `tools/tests/test_cross_readers.py`

**Interfaces:**
- Consumes: Tasks 1, 7, 11. No new production code.

- [ ] **Step 1: Write the test.** It builds the C++ tests if needed (skips with a clear message if `cmake` is not on `PATH`), then for the fixture and for the provisional store (skipped if absent) runs: `calib_store.validate` (expects `[]`); `ctest --preset host -R LoadsFixture` and `-R Provisional`; and `./gradlew :core:test --tests "com.edgecam.core.calibration.CalibrationStoreTest"`. It then writes a schema 2 copy and asserts all three refuse it: Python problem text, the C++ test `RefusesSchema2`, the Kotlin `schema2IsUnsupported`.
- [ ] **Step 2: Run.** Run: `python -m pytest tools/tests/test_cross_readers.py -v`. Expected: pass.
- [ ] **Step 3: Commit.** `git commit -m "test: calibration store agreement across Python, Kotlin and C++"`

---

### Task 13: Calibrate the phone and produce the M1 report

**Needs the user** for about 20 minutes (dark room, laptop screen, paper). Do not start without them. Every other task is complete without this one; M2 can proceed on the provisional store.

**Files:**
- Create: `docs/reports/M1-report.md`, `docs/reports/m1/` (plots)

- [ ] **Step 1: Full test pass.** Run: `./gradlew :core:test :camera:connectedDebugAndroidTest && python -m pytest tools/tests && (cd pipeline && ctest --preset host)`. Expected: all pass.
- [ ] **Step 2: Fresh install.** `./gradlew :app:installDebug`. Re-save advertised values on the Probe tab if the app asks (fingerprint change).
- [ ] **Step 3: Dark session with the user.** Calibrate tab, main camera, "Dark session"; follow the prompts (spec section 11, item 1). Then `tools/pull.sh --calibration-runs --delete-pulled-runs`.
- [ ] **Step 4: Flat session with the user.** "Flat session" (item 2). Then pull again the same way.
- [ ] **Step 5: Fit and validate.** Run: `python tools/calibrate.py --runs $EDGECAM_DATA/calibration/runs/<dark run> $EDGECAM_DATA/calibration/runs/<flat run> --out $EDGECAM_DATA/calibration/store && (cd pipeline && EDGECAM_STORE=$EDGECAM_DATA/calibration/store/0 ctest --preset host -R Provisional)` (the test also reads `EDGECAM_STORE` when set). Expected: exit 0; every ISO fitted or listed as skipped with a reason; a shading decision; a hot pixel count; a `halHotPixelCorrection` verdict.
- [ ] **Step 6: Push, check, override.** `tools/pull.sh --push-calibration $EDGECAM_DATA/calibration/store/0`; open the Calibrate tab and confirm the card shows the new store with "Source calibration-run". If `calibrate.py` wrote a `halHotPixelCorrection` override, push it: `tools/pull.sh --push-overrides $EDGECAM_DATA/profile/profile_overrides.json`.
- [ ] **Step 7: Report.** `python tools/m1_report.py $EDGECAM_DATA/calibration/store/0 --out docs/reports/M1-report.md --plots docs/reports/m1 --runs <both run folders>`.
- [ ] **Step 8: Check acceptance** against spec section 12. If the shading decision differs from the provisional one, say so plainly in the hand-off with both ratio pairs; if any ISO's fit is `poor`, name it.
- [ ] **Step 9: Commit and stop.** `git add docs/reports/M1-report.md docs/reports/m1; git commit -m "docs: M1 calibration report"`. Present the noise table, the shading decision and the skipped list to the user and wait for review.
