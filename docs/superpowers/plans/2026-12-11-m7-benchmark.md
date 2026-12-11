# M7 Tuning and Three-Way Benchmark Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Measure EdgeCam against the stock Motorola camera and a GCam port on the same phone, on every metric of the umbrella's benchmark line, with registration that is fair across output sizes and orientations, clean-room colour science, metrics validated on synthetic charts to pre-registered tolerances, one rule-based tuning sweep checked on a held-out set and frozen before the benchmark, exact shot lists for the user's sessions, and a generated report that states every loss.

**Architecture:** Python in `tools/` (NumPy, Pillow, tifffile) reads the JPEGs and DNGs pulled from the phone: `colour` and `bench_image` (decoding to linear and L*a*b*), `bench_register` and `colorchecker` (locating identical object-space regions), `bench_patches`, `bench_resolution` and `bench_astro` (metrics, reusing M5's `sfr`/`acutance`/`chart`, M1's hot pixel statistics and M6's star metrics), `bench_compare` (win/tie/loss and mode verdicts), `bench_session` and `blind` (attribution through MediaStore and the blind review), `tuning` (the staged sweep through `pipeline-cli`). Kotlin: `core` gains `TunedParams` and the thermal CSV format; `app` gains the tuned overlay and a thermal log service. One file, `pipeline/params/tuned/tuned_params.json`, carries the tuned values to the app.

**Tech Stack:** Python 3 with NumPy, Pillow, tifffile, pytest (no SciPy, no OpenCV, no colour-science package); Kotlin, kotlinx.serialization, Android foreground service; the M2 `pipeline-cli` host build.

**Spec:** `docs/superpowers/specs/2026-12-11-m7-benchmark-design.md`. Also read the umbrella `2026-10-06-edgecam-architecture-design.md` sections 1 and 7, `2026-12-11-m5-superres-design.md` sections 9 and 11 (the metrics and chart reused here), `2026-12-11-m2-pipeline-design.md` sections 5 and 9 (`ModeParams`, `--params`), `2026-12-11-m4-night-design.md` sections 3 (D14) and 15, and the M6 Astro spec and plan (star metrics).

**Prerequisite:** M3, M4 and M5 are complete (HDR, Night and SUPER RES modes on the phone; `sfr.py`, `acutance.py`, `chart.py`, `make_sr_chart.py`; job records with `paramsJson`; `pull.sh --jobs --photos`; `pipeline/params/night.json`). M6 is complete for Task 6's binding and session B4; if M6 is not complete, Tasks 1 to 5 and 7 to 14 proceed, Task 6 implements only hot pixels and temperature, and the astro rows are "not measured: M6 not built" (spec section 12).

## Global Constraints

- Host is macOS on Apple silicon. Run `source tools/env.sh` first in every shell. Python: `python -m pytest tools/tests -q`. Kotlin: `./gradlew :core:test`, `./gradlew :app:testDebugUnitTest`. Pipeline: the M2 host build, `pipeline/build/host/cli/pipeline-cli`.
- **Phone and user:** Task 14 needs the phone and the user; Task 15 needs the phone and the user; Task 16 needs the user (blind review and visual notes) but not the phone. Every other task runs on the Mac only. Do not run anything on a phone in other tasks.
- **No device values in code.** Image sizes, orientation, colour profile, output format, package names, chart scale and lux readings come from the files, MediaStore, `adb` or the session records. Numbers in the code are the spec's definitions (thresholds, tolerances, grids, chart geometry in mm), never properties of this phone. Test fixtures may use concrete numbers.
- **Reuse, do not duplicate.** Import and call: M5 `sfr.edge_mtf`, `sfr.mtf50`, `sfr.render_slanted_edge`, `acutance.texture_mtf`, `acutance.acutance`, `acutance.PPD_100`, `acutance.render_dead_leaves`, `chart.render_chart`, `chart.find_fiducials`, `chart.fit_affine`, `chart.chart_rois_mm`, `chart.map_rois`, `chart.chart_beta`, `chart.FIDUCIALS_MM`, `chart.CHART_MM`; M1/M2 `stats.hot_pixel_count`, `stats.robust_sigma`, `cfa.split_planes`, `burst.read_dng`, `burst.load_manifest`; M6's star functions (Task 6 binds the names). Do not edit M1 to M6 modules except where a task says so. Within M7, `colour.srgb_decode`/`srgb_encode` are the only sRGB implementation used; M5's `sfr.srgb_to_linear` is left untouched.
- **Clean-room.** CIEDE2000 from Sharma, Wu and Dalal 2005 only; sRGB from IEC 61966-2-1; Display P3 primaries from SMPTE EG 432-1 with the D65 white; Bradford from the ICC specification; the ColorChecker reference from X-Rite's published post-2014 values; detection, registration and every metric written here. No Imatest, OpenCV, colour-science, GCam or Motorola code is copied or consulted.
- **Pre-registered.** Spec section 8 tolerances, section 9.3 tuning rule, section 11.1 thresholds and section 11.2 verdict rule are never edited after a session result is seen. A missed tolerance blocks the sessions; it is fixed in the code, never by relaxing the tolerance.
- **Tuning freeze.** `pipeline/params/tuned/tuned_params.json` version 1 and `docs/reports/m7/tuning.json` are committed before session B1. No benchmark image (sessions B1 to B4) is ever an input to `tune.py`. After the benchmark nothing is retuned (spec D30).
- Shared fixtures: the tuned-file fixtures live in `tools/tests/data/tuned/` and are read by both the Python and the Kotlin tests.
- Every task is test-first: write the failing test, see it fail, implement, see it pass, commit. Commit only the task's files (`git add <paths>`; other agents may be committing). Every commit message ends with the trailer `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>` as a second `-m`.

## Review Focus

1. **Fair geometry.** The same object-space region in every app's image, whatever its size or orientation. Expected: chart ROIs within 1.5 px under warps and all four rotations; ColorChecker centres within 0.05 pitch; MTF50 in cycles per mm within 3% at two output scales. Tests in Tasks 2, 3 and 5.
2. **Colour correctness.** CIEDE2000 matches all 34 published pairs to 1e-4; Lab conversions match to 1e-3. Tests in Task 1.
3. **Tone-independent noise.** `SNR_s` is unchanged by a tone curve within 0.3 dB while plain SNR moves by more than 4 dB. Test in Task 4.
4. **No overfitting.** Tuning reads only session T bursts, refuses benchmark bursts, and its rule picks the scripted winners and reverts on held-out failure. Tests in Task 13; the freeze is checked by `bench_analyse.py` in Task 10.
5. **Honest report.** Every loss appears in "Where EdgeCam loses"; ties need both thresholds; "not measured" is never a win. Tests in Tasks 7 and 10.

---

### Task 1: Colour science and image normalisation (`tools`)

**Needs phone:** no. **Needs user:** no.

**Files:**
- Create: `tools/edgecam_tools/colour.py`, `tools/edgecam_tools/bench_image.py`, `tools/tests/data/ciede2000_pairs.csv` (the 34 pairs of Sharma et al. 2005 Table 1: `L1,a1,b1,L2,a2,b2,dE00`)
- Test: `tools/tests/test_colour.py`, `tools/tests/test_bench_image.py`

**Interfaces:**
- Consumes: NumPy, Pillow.
- Produces:

  ```python
  # colour.py
  D65_WHITE = (0.95047, 1.0, 1.08883); D50_WHITE = (0.96422, 1.0, 0.82521)
  SRGB_TO_XYZ: np.ndarray        # IEC 61966-2-1 (0.4124564, 0.3575761, 0.1804375; ...)
  P3_TO_XYZ: np.ndarray          # Display P3, D65 (0.4865709, 0.2656677, 0.1982173; 0.2289746, 0.6917385, 0.0792869; 0, 0.0451134, 1.0439444)
  BRADFORD_D65_TO_D50: np.ndarray  # (1.0478112, 0.0228866, -0.0501270; 0.0295424, 0.9904844, -0.0170491; -0.0092345, 0.0150436, 0.7521316)
  CHECKER_LAB_D50: list[tuple[float, float, float]]   # spec 7.3, patches 1..24
  CHECKER_REFERENCE = "X-Rite ColorChecker Classic, post-November-2014 formulation, D50 2 degree"
  def srgb_decode(v) -> np.ndarray; def srgb_encode(v) -> np.ndarray
  def linear_to_xyz(rgb, space: str = "srgb") -> np.ndarray        # (..., 3); "srgb" | "display-p3"
  def xyz_to_linear(xyz, space: str = "srgb") -> np.ndarray
  def bradford_d65_to_d50(xyz) -> np.ndarray; def bradford_d50_to_d65(xyz) -> np.ndarray
  def xyz_to_lab(xyz, white=D50_WHITE) -> np.ndarray; def lab_to_xyz(lab, white=D50_WHITE) -> np.ndarray
  def linear_to_lab_d50(rgb, space: str = "srgb") -> np.ndarray     # linear_to_xyz -> bradford -> xyz_to_lab
  def ciede2000(lab1, lab2, kl=1.0, kc=1.0, kh=1.0) -> np.ndarray   # vectorised over leading axes
  def ciede2000_chroma(lab1, lab2) -> np.ndarray                    # lightness term set to zero (spec 7.3 dC)
  def checker_reference_y() -> np.ndarray                           # Y (D50) of the 24 patches
  # bench_image.py
  class UnsupportedImage(ValueError): ...
  @dataclass
  class BenchImage:
      path: Path; rgb: np.ndarray; space: str; width: int; height: int; exif: dict   # rgb float32 encoded [0, 1], upright
  def icc_description(icc: bytes) -> str          # ICC v2 'desc' or v4 'mluc' (first record), own parser
  def load(path: Path) -> BenchImage              # spec 6.1
  def linear_rgb(img: BenchImage) -> np.ndarray   # srgb_decode(img.rgb), in the image's own primaries
  def luminance(img: BenchImage) -> np.ndarray    # linear Y (D65 relative) from the image's primaries
  def exif_summary(img: BenchImage) -> dict       # ExposureTime, ISOSpeedRatings, FocalLength, Model, Software, DateTimeOriginal when present
  ```
  CIEDE2000 exactly as Sharma et al. 2005 equations 1 to 22, including: `h' = 0` when `a' = b' = 0`; `dh'` in (-180, 180]; mean hue `h'bar` with the 360 adjustment and `h1' + h2'` when either chroma is zero. `xyz_to_lab` uses the CIE constants `epsilon = 216/24389`, `kappa = 24389/27`.

- [ ] **Step 1: Write the failing tests.**
  - `test_colour.py::test_sharma_pairs`: every row of `ciede2000_pairs.csv` within 1e-4 of its `dE00`; the file has 34 rows; the test also asserts these rows inline (guarding the CSV): (50, 2.6772, -79.7751)/(50, 0, -82.7485) = 2.0425; (50, 3.1571, -77.2803)/(50, 0, -82.7485) = 2.8615; (50, 2.8361, -74.0200)/(50, 0, -82.7485) = 3.4412; (50, 0, 0)/(50, -1, 2) = 2.3669; (50, 2.5, 0)/(73, 25, -18) = 27.1492; (50, 2.5, 0)/(61, -5, 29) = 22.8977; (50, 2.5, 0)/(56, -27, -3) = 31.9030; (50, 2.5, 0)/(58, 24, 15) = 19.4535; (50, 2.5, 0)/(50, 3.1736, 0.5854) = 1.0000; (60.2574, -34.0099, 36.2677)/(60.4626, -34.1751, 39.4387) = 1.2644; (63.0109, -31.0961, -5.8663)/(62.8187, -29.7946, -4.0864) = 1.2630; (50, 2.49, -0.001)/(50, -2.49, 0.0009) = 7.1792; (2.0776, 0.0795, -1.1350)/(0.9033, -0.0636, -0.5514) = 0.9082; and symmetry `ciede2000(a, b) == ciede2000(b, a)` within 1e-12 on all rows.
  - `test_colour.py::test_lab_conversions`: `linear_to_lab_d50(srgb_decode([1, 1, 1]))` = (100, 0, 0) within 1e-3; sRGB code 118 grey gives L* 49.637 within 0.01; sRGB red (1, 0, 0) encoded gives (54.29, 80.81, 69.89) within 0.02; `lab_to_xyz(xyz_to_lab(x))` equals `x` within 1e-9 for 100 random XYZ in [0, 1] (seed 3); `srgb_encode(srgb_decode(v))` equals `v` within 1e-9.
  - `test_colour.py::test_display_p3`: P3 white (1, 1, 1) and sRGB white give the same XYZ within 1e-6; P3 red (1, 0, 0) gives XYZ (0.4866, 0.2290, 0.0000) within 1e-4.
  - `test_colour.py::test_checker_reference`: 24 triples; `checker_reference_y()[18:24]` = (0.8807, 0.5900, 0.3649, 0.1906, 0.0882, 0.0315) within 1e-4; `ciede2000_chroma` of (50, 0, 0)/(60, 0, 0) is 0.
  - `test_bench_image.py::test_orientation`: a 40x20 RGB JPEG (quality 100) with a 4x4 red block at the top-left corner and EXIF Orientation 6 loads as 20 wide by 40 high with the red block at the top-right corner (block mean R above 0.8).
  - `test_bench_image.py::test_profiles`: no ICC gives `space == "srgb"`; a JPEG carrying a minimal v2 profile built by the test helper `make_icc(desc)` with "Display P3" gives `"display-p3"`; "sRGB IEC61966-2.1" gives `"srgb"`; "Adobe RGB (1998)" raises `UnsupportedImage` whose message contains "Adobe RGB (1998)"; a v4 `mluc` description "Display P3" is read too.
  - `test_bench_image.py::test_heif_refused`: a file starting with `\x00\x00\x00\x18ftypheic` raises `UnsupportedImage` whose message contains "HEIF".
  - `test_bench_image.py::test_luminance`: a uniform sRGB 118 PNG gives `luminance` 0.18116 within 1e-4 everywhere; for a `display-p3` image of P3 green (0, 1, 0) `luminance` is 0.6917 within 1e-4.
- [ ] **Step 2: Run to verify failure.** Run: `python -m pytest tools/tests/test_colour.py tools/tests/test_bench_image.py -v`. Expected: import errors.
- [ ] **Step 3: Transcribe and verify the reference data.** Fill `ciede2000_pairs.csv` from Sharma et al. 2005 Table 1 and `CHECKER_LAB_D50` from spec section 7.3. Check every ColorChecker triple against X-Rite's published post-2014 table; if a value differs, use X-Rite's value, change spec section 7.3 to match in the same commit, and say so in the commit body. If the document cannot be reached, keep the spec values and add the line "ColorChecker reference not re-verified against the X-Rite document" to `docs/reports/m7/notes.md` (created here) so the report carries it.
- [ ] **Step 4: Implement** both modules, NumPy and Pillow only.
- [ ] **Step 5: Run to verify pass.** Run: `python -m pytest tools/tests -q`. Expected: all pass.
- [ ] **Step 6: Commit.** `git add tools/edgecam_tools/colour.py tools/edgecam_tools/bench_image.py tools/tests/test_colour.py tools/tests/test_bench_image.py tools/tests/data/ciede2000_pairs.csv [docs/reports/m7/notes.md] && git commit -m "feat(tools): CIEDE2000, colour conversions and benchmark image loading" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"`

---

### Task 2: Chart, wedge sheet and same-viewpoint registration (`tools`)

**Needs phone:** no. **Needs user:** no.

**Files:**
- Create: `tools/edgecam_tools/bench_register.py`, `tools/edgecam_tools/bench_charts.py`, `tools/make_bench_charts.py`
- Test: `tools/tests/test_bench_register.py`, `tools/tests/test_bench_charts.py`

**Interfaces:**
- Consumes: M5 `chart.render_chart`, `find_fiducials`, `fit_affine`, `chart_rois_mm`, `map_rois`, `FIDUCIALS_MM`, `CHART_MM`; Task 1 `srgb_encode`.
- Produces:

  ```python
  # bench_register.py
  @dataclass
  class ChartFit:
      affine: np.ndarray            # 2x3, chart mm -> full-resolution image px
      px_per_mm: float              # sqrt(|det A[:, :2]|)
      residual_px: float            # RMS of the four fiducials after the fit
      rotation: int                 # 0, 90, 180, 270: the cyclic relabelling that passed
  def downsample_box(y: np.ndarray, max_side: int) -> tuple[np.ndarray, int]          # integer factor
  def locate_chart(y: np.ndarray, fiducials=None) -> ChartFit | None                  # spec 6.2
  def scale_along(fit: ChartFit, normal_mm: tuple[float, float]) -> float             # |A n| px per mm
  def map_mm(fit: ChartFit, points_mm: np.ndarray) -> np.ndarray
  def locate_wedge_sheets(y: np.ndarray, fiducials=None) -> tuple[ChartFit, ChartFit] | None   # spec 6.5; (left, right)
  @dataclass
  class SimilarFit: scale: float; tx: float; ty: float; rotated180: bool; peak: float  # image px = scale * ref px + t (after rotation)
  def fit_similar(ref_y: np.ndarray, y: np.ndarray) -> SimilarFit | None              # spec 6.4
  def common_region(ref_shape: tuple[int, int], images: list[tuple[tuple[int, int], SimilarFit]]) -> tuple[int, int, int, int]
      # (x0, y0, x1, y1) in reference px: intersection of the reference frame and each image's footprint, shrunk 2% per side
  # bench_charts.py
  WEDGE_STEPS = 21; WEDGE_STEP_MM = (12.0, 30.0); WEDGE_X0_MM = 22.5; WEDGE_Y_MM = 105.0
  ORIENTATION_DISC_MM = ((40.0, 40.0), 15.0); PAPER_PROBE_MM = (40.0, 170.0)
  def wedge_codes() -> list[int]                       # round(255 srgb_encode(10^(-0.1 i))), i = 0..20
  def render_wedge_sheet(dpi: int = 300) -> np.ndarray  # uint8 grey, same size as M5's chart, M5 fiducials, steps, disc, label
  def wedge_step_rois_mm() -> list[tuple[float, float, float, float]]   # (cx, cy, w, h): central 8 x 20 mm of each step
  # make_bench_charts.py --out DIR -> wedge.png, wedge.pdf (300 dpi, A4 landscape), wedge_layout.json
  ```
  Label on the wedge sheet: "EdgeCam M7 wedge v1 - print 2 copies at 100% on A4". `locate_chart` tries the four cyclic relabellings of M5's fiducial list and accepts exactly one (spec 6.2: each square's central 10 mm disc below 0.7 of its four 4 mm surround discs at 32.5 mm); `fiducials` given by hand skip detection but not the orientation check.

- [ ] **Step 1: Write the failing tests.**
  - `test_bench_charts.py::test_wedge_codes`: `wedge_codes()` = [255, 230, 208, 188, 169, 152, 137, 123, 111, 99, 89, 80, 71, 63, 56, 50, 44, 39, 34, 29, 25].
  - `test_bench_charts.py::test_render_wedge`: shape (2480, 3508); value 0 at the first fiducial's centre and at the disc centre (472.4, 472.4) px rounded; step 0 centre (x = 28.5 mm) is 255 and step 10 centre (x = 148.5 mm) is 89 at y = 105 mm; the paper probe is 255.
  - `test_bench_charts.py::test_make_bench_charts`: `make_bench_charts.py --out tmp` writes three files; the PDF opened with Pillow has `info["dpi"]` 300 and size 3508x2480; `wedge_layout.json` has 21 step ROIs and the codes.
  - `test_bench_register.py::test_chart_rotations`: M5's chart at 300 dpi warped by an affine (scale 0.35, rotation 2 degrees, translation (100, 60)) onto a 1600x1200 background of 128 with noise sigma 2 (seed 1), then `np.rot90` by k = 0, 1, 2, 3: `locate_chart` returns `rotation == 90 k` mod 360 (the convention is fixed by this test and documented in the docstring); every corner of every M5 ROI mapped by `map_mm` lies within 1.5 px of the truth (truth computed from the known warp and rotation); `px_per_mm` within 0.5% of `0.35 x 300 / 25.4` = 4.134; `residual_px` below 0.5.
  - `test_bench_register.py::test_chart_orientation_rejected`: the same image with both slanted squares painted the surround colour returns `None`.
  - `test_bench_register.py::test_scale_along`: with `affine = [[4, 0, 0], [0, 2, 0]]`, `scale_along(fit, (1, 0)) == 4.0` and `scale_along(fit, (0, 1)) == 2.0`.
  - `test_bench_register.py::test_wedge_sheets`: two wedge sheets warped (scale 0.2, rotations 1 and -1.5 degrees) side by side on a 1800x900 background: both found, `left` is the left one, step ROI centres within 1.5 px.
  - `test_bench_register.py::test_fit_similar`: a 1200x900 textured scene (sum of 60 random sinusoids plus dead leaves, seed 4); the image is the scene scaled by 1.07 about the origin, shifted by (13.4, -7.2) px, cropped to 1100x820: `scale` within 0.2% of 1.07, `(tx, ty)` within 0.5 px, `rotated180` false, `peak >= 0.05`. The same image rotated 180 degrees gives `rotated180` true with the same tolerances. An unrelated noise image (seed 9) gives `None`.
  - `test_bench_register.py::test_common_region`: reference (3000, 4000) (height, width) with one identical image (scale 1, t 0) gives (80, 60, 3920, 2940); with an image of scale 0.5, t (0, 0) and shape (1500, 2000) the region is unchanged; with t = (100, 0) px in image px at scale 1, `x0` becomes 100 + 0.02 x 3900.
- [ ] **Step 2: Run to verify failure.** Run: `python -m pytest tools/tests/test_bench_register.py tools/tests/test_bench_charts.py -v`. Expected: import errors.
- [ ] **Step 3: Implement.** Bilinear resampling and phase correlation in NumPy (`np.fft`); the scale search runs on the downsampled images.
- [ ] **Step 4: Run to verify pass.** Run: `python -m pytest tools/tests -q`. Expected: all pass.
- [ ] **Step 5: Commit.** `git add tools/edgecam_tools/bench_register.py tools/edgecam_tools/bench_charts.py tools/make_bench_charts.py tools/tests/test_bench_register.py tools/tests/test_bench_charts.py && git commit -m "feat(tools): chart, wedge sheet and same-viewpoint registration for the benchmark" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"`

---

### Task 3: ColorChecker detection and sampling (`tools`)

**Needs phone:** no. **Needs user:** no.

**Files:**
- Create: `tools/edgecam_tools/colorchecker.py`
- Test: `tools/tests/test_colorchecker.py`

**Interfaces:**
- Consumes: Task 1 `colour`, `BenchImage`, `linear_rgb`, `luminance`; Task 2 `downsample_box`.
- Produces:

  ```python
  class CheckerError(ValueError): ...
  @dataclass
  class CheckerFit:
      centres: np.ndarray           # (24, 2) full-resolution px, patch 1..24 order
      homography: np.ndarray        # 3x3, lattice (col, row) in pitch units, patch 1 at (0, 0), patch 24 at (5, 3) -> image px
      pitch_px: float               # mean distance between neighbouring centres
      inliers: int                  # lattice components found (24 when given by hand)
      manual: bool
  @dataclass
  class PatchStats:
      index: int; n: int; rgb: np.ndarray; y: float; sigma_y: float; clipped: bool; crushed_code: bool
  def detect(img: BenchImage, corners=None) -> CheckerFit          # raises CheckerError("ColorChecker not found" | "ColorChecker orientation ambiguous")
  def patch_region(fit: CheckerFit, index: int, side_pitch: float = 0.4) -> np.ndarray   # (4, 2) quad in image px
  def patch_stats(lin_rgb: np.ndarray, y: np.ndarray, encoded: np.ndarray, quad: np.ndarray, index: int) -> PatchStats
      # spec 7: plane-removed sigma x sqrt(n / (n - 3)); clipped: any channel's encoded mean >= 250/255; crushed_code: max-channel mean code <= 2
  def sample(img: BenchImage, fit: CheckerFit) -> list[PatchStats]    # raises CheckerError("patch too small: <i>") below 400 px
  def render_checker(pitch_px: float = 60.0, gap: float = 0.15, colours_srgb=None, background: float = 0.35,
                     texture_seed: int = 2) -> tuple[np.ndarray, np.ndarray]
      # encoded sRGB float image with a textured background and a black frame, and the true (24, 2) centres; default colours
      # are CHECKER_LAB_D50 converted to sRGB (Bradford to D65) and clipped to [0, 1]
  def warp(image: np.ndarray, h: np.ndarray, out_shape: tuple[int, int], fill: float) -> np.ndarray   # bilinear, test helper
  def preview(img: BenchImage, fit: CheckerFit, path: Path) -> None   # JPEG with numbered patch quads drawn
  ```
  Detection exactly spec 6.3 (thresholds 3x median local std with floor 0.004; components of at least 30 px; axis ratio at most 1.6; squareness at least 0.7; at most 60 seeds; inlier radius 0.25 pitch; at least 18 inliers; DLT with Hartley normalisation; neutral row chroma below 0.6 of the other long-edge row and monotone luminance). `corners` are the centres of patches 1, 6, 19, 24 in the upright image.

- [ ] **Step 1: Write the failing tests.**
  - `test_detect_rotations`: `render_checker()` placed on a 1600x1200 canvas by a homography of scale 1.2, rotation `90 k + 5` degrees (k = 0..3) and a 3% keystone, noise sigma 0.01 (seed 5): `detect` gives `inliers >= 18`, and every centre within 0.05 `pitch_px` of the truth in patch order (patch 19 where the white patch truly is).
  - `test_detect_gap_sizes`: `gap = 0.08` and `gap = 0.15`, pitch 40 and 90 px: centres within 0.05 pitch.
  - `test_detect_none`: a uniform grey 800x600 image raises `CheckerError` with "not found"; a 6x4 grid of patches that are all the same grey raises with "orientation ambiguous".
  - `test_manual_corners`: given the true centres of patches 1, 6, 19 and 24, `detect(img, corners)` has `manual == True` and every centre within 0.5 px.
  - `test_sample_colours`: on the k = 0 rendering without noise, mean linear RGB of each patch within 0.003 of the rendered colour (decoded); `sigma_y` below 1e-3; `n >= 400` for pitch 60.
  - `test_patch_too_small`: pitch 12 px raises `CheckerError` containing "patch too small".
  - `test_plane_removed_sigma`: `patch_stats` on a 64x64 region of `0.18 + 0.018 (x / 63 - 0.5)` plus noise sigma 0.009 (seed 1): `sigma_y` within 2% of 0.009 and `y` within 1e-3 of 0.18.
  - `test_flags`: a patch at encoded 0.99 in one channel is `clipped`; a patch at code 1 in every channel is `crushed_code`.
- [ ] **Step 2: Run to verify failure.** Run: `python -m pytest tools/tests/test_colorchecker.py -v`. Expected: import errors.
- [ ] **Step 3: Implement.** Connected components by an iterative union-find over runs (NumPy plus a Python loop over runs, not pixels).
- [ ] **Step 4: Run to verify pass.** Run: `python -m pytest tools/tests -q`. Expected: all pass.
- [ ] **Step 5: Commit.** `git add tools/edgecam_tools/colorchecker.py tools/tests/test_colorchecker.py && git commit -m "feat(tools): clean-room ColorChecker detection and patch sampling" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"`

---

### Task 4: SNR, Delta E, brightness, dynamic range and clipping (`tools`)

**Needs phone:** no. **Needs user:** no.

**Files:**
- Create: `tools/edgecam_tools/bench_patches.py`
- Test: `tools/tests/test_bench_patches.py`

**Interfaces:**
- Consumes: Task 1 `colour`; Task 2 `ChartFit`, `map_mm`, `wedge_step_rois_mm`; Task 3 `PatchStats`, `patch_stats`; M1 `burst.read_dng`.
- Produces:

  ```python
  GREY = list(range(18, 24))                      # 0-based indices of patches 19..24
  def grey_snr(patches: list[PatchStats], y_ref=None) -> list[dict]
      # per grey patch: {"patch", "snrDb", "snrSDb" | "crushed", "slope", "clipped"}; spec 7.2
  def exposure_scale(patches, y_ref=None) -> float # least squares on patches 20..23
  def delta_e(patches, space: str, mode: str = "exposure", reference=None) -> dict   # reference: 24 Lab triples, default CHECKER_LAB_D50
      # mode "exposure" | "whitebalanced" | "none"; {"meanDe", "meanDc", "worstPatch", "worstDe", "perPatch": [24]}; spec 7.3
  def brightness_black(patches, space: str, reference=None) -> dict          # {"B": L*(22) - 50.76 (k = 1), "K": L*(24) - 20.64 after k}; spec 7.6
  def wedge_reflectance(dng_path: Path, left, right) -> tuple[np.ndarray, list[str]]   # r_i (21), warnings; spec 7.5
  def wedge_patches(img, left, right) -> tuple[list[PatchStats], list[PatchStats]]
  def dynamic_range(bright: list[PatchStats], dark: list[PatchStats], r: np.ndarray, lux_bright: float, lux_dark: float) -> dict
      # {"dr1": stops, "dr1LowerBound": bool, "dr10", "dr10LowerBound", "clippedSteps", "lHi", "lLo1", "lLo10"}; spec 7.5
  def clipped_fraction(encoded: np.ndarray, region: tuple[int, int, int, int]) -> float   # any channel >= 254/255
  def low_percentile_y(y: np.ndarray, region, q: float = 0.5) -> float
  ```
  `wedge_reflectance` reads the merged DNG (`burst.read_dng`, black 0), averages 2x2 quads to a grey image, locates both sheets with `locate_wedge_sheets` on it, maps step ROIs (halved coordinates), and averages the two sheets' `r_i = m_i / m_0`; a sheet disagreement above 5% on any step adds a warning naming the step.

- [ ] **Step 1: Write the failing tests.** Helpers in the test build `PatchStats` lists from analytic means and sigmas (or render patches and call `patch_stats`).
  - `test_snr_plain`: a 64x64 patch `Y = 0.18` with a 10% plane gradient and noise sigma 0.009 (seed 1): plain SNR 26.02 dB within 0.3 dB.
  - `test_snr_scene_referred`: grey row rendered at `Y_ref` with noise sigma `0.05 Y` per patch (64x64 each, seeds 1..6); then the same with the curve `Y^(1/2.2)` applied to the noisy values: `snrSDb` at patch 22 equal between the two within 0.3 dB, and plain `snrDb` differs by more than 4 dB.
  - `test_crushed`: patch 22 at code 1: its entry is `"crushed"` instead of `snrSDb`.
  - `test_delta_e_pipeline`: `render_checker()` with noise 0.005 (seed 2), `detect`, `sample`: `delta_e(..., "exposure")["meanDe"]` against the rendered (gamut-clipped) Lab truth below 0.3 (the rendered truth, converted to Lab with `colour.linear_to_lab_d50`, is passed as `reference=`).
  - `test_delta_e_shift`: rendered with every reference `a*` + 4 (then sRGB-clipped): mean dE against `CHECKER_LAB_D50` within 0.3 of the mean of `ciede2000(ref_i, clipped_shifted_i)` computed in the test.
  - `test_exposure_normalisation`: the reference rendering at 0.5 linear exposure: `"exposure"` mode mean dE below 0.3 (against rendered truth); `"none"` mode above 5.
  - `test_white_balanced`: a rendering with the linear R channel times 1.2: `"whitebalanced"` mean dE below 0.5 while `"exposure"` exceeds 3.
  - `test_brightness`: a checker whose patch 22 renders at L* 40 (`Y = 0.11251`) with other patches scaled alike: `B` = -10.76 within 0.05; `K` within 0.1 of 0 (the black is scaled alike).
  - `test_dynamic_range_unclipped`: synthetic two-zone wedge: `r_i = 10^(-0.1 i)`, paper white 0.9, `lux_bright = 64`, `lux_dark = 1`, camera `Y = min(k L / 64, 1) + N(0, 0.002)` linear with `k = 1`, encoded by `srgb_encode` as float (no quantisation), 40x40 px per step (seeds per step): `dr1` 8.81 within 0.15, `dr1LowerBound` false, `clippedSteps` 0.
  - `test_dynamic_range_clipped`: the same with `k = 4`: `dr1` 8.82 within 0.15, `clippedSteps` 6.
  - `test_dynamic_range_lower_bound`: noise 0.00001: `dr1LowerBound` true and `dr1` equals `log2(0.9 / (0.9 x 10^-2 / 64))` = 12.64 within 0.01.
  - `test_clipped_fraction`: a 1000x100 image with 1,234 pixels at 255 in the G channel only: 0.01234 exactly; region restricts it.
  - `test_wedge_reflectance`: a synthetic merged DNG (written with `synth_calibration.write_dng`, values `40000 x r_i` in each step ROI of two rendered sheets at 2x2 quads) gives `r` within 0.5% of `10^(-0.1 i)` and no warning; one sheet's step 7 scaled by 1.08 adds a warning containing "step 7".
- [ ] **Step 2: Run to verify failure.** Run: `python -m pytest tools/tests/test_bench_patches.py -v`. Expected: import errors.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run to verify pass.** Run: `python -m pytest tools/tests -q`. Expected: all pass.
- [ ] **Step 5: Commit.** `git add tools/edgecam_tools/bench_patches.py tools/tests/test_bench_patches.py && git commit -m "feat(tools): scene-referred SNR, Delta E, brightness, dynamic range and clipping" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"`

---

### Task 5: Resolution in object space and the keeper rule (`tools`)

**Needs phone:** no. **Needs user:** no.

**Files:**
- Create: `tools/edgecam_tools/bench_resolution.py`
- Test: `tools/tests/test_bench_resolution.py`

**Interfaces:**
- Consumes: M5 `sfr.edge_mtf`, `sfr.mtf50`, `sfr.render_slanted_edge`, `acutance.texture_mtf`, `acutance.acutance`, `acutance.PPD_100`, `acutance.render_dead_leaves`, `chart.chart_rois_mm`, `chart.chart_beta`; Task 2 `ChartFit`, `map_mm`, `scale_along`.
- Produces:

  ```python
  def edge_normals_mm() -> list[tuple[float, float]]           # unit normals of M5's 8 edge ROIs, in chart mm
  def edge_results(y: np.ndarray, fit: ChartFit) -> list[dict]
      # per ROI: {"roi", "mtf50Px", "mtf50Mm", "overshoot", "error"}; mtf50Mm = mtf50Px x scale_along(normal)
  def chart_resolution(y: np.ndarray, fit: ChartFit, rho_ref: float | None) -> dict
      # {"mtf50Mm": median of the 8, "lwph": median mtf50Px x 2 x image height, "overshootMax", "acutance" (None without rho_ref),
      #  "pxPerMm", "edges": [...]}; spec 7.4
  def acutance_common(y: np.ndarray, fit: ChartFit, rho_ref: float) -> float   # ppd = PPD_100 x fit.px_per_mm / rho_ref
  def overshoot(esf: np.ndarray) -> float                      # (max - bright plateau) / (bright - dark plateau); plateaus = mean of the outer 20%
  def keeper(mtf50_mm: float | None, tripod_median_mm: float, ratio: float = 0.8) -> tuple[bool, str]
      # (True, "") | (False, "chart not found") | (False, "MTF50 0.71 of tripod")
  ```
  `sfr.edge_mtf` returns the ESF it used if M5 exposes it; if not, `overshoot` recomputes the ESF with the same projection (Task 5 may add `"esf"` to M5's `edge_mtf` return dict without changing any other key; M5's tests must still pass).

- [ ] **Step 1: Write the failing tests.**
  - `test_mtf50_object_space`: a synthetic chart image whose edge ROIs contain `render_slanted_edge(.., 5 degrees, sigma 1.0, 0.2, 0.8)` placed with a `ChartFit` of 4.0 px/mm (affine `[[4, 0, 0], [0, 4, 0]]`, the edges drawn at M5's ROI positions): every `mtf50Mm` within 3% of 0.720; the same at 2.0 px/mm with sigma 0.5 px (the same blur in mm) gives `mtf50Mm` within 3% of 0.720 too (the M5 render's pixel aperture is included in both truths: the test computes each truth by bisection on `exp(-2 pi^2 sigma^2 f^2) |sinc(f)|`, in cycles/px, times px/mm).
  - `test_anisotropic_scale`: affine `[[4, 0, 0], [0, 3, 0]]`: near-vertical edges scale by 4, near-horizontal by 3.
  - `test_acutance_common_magnification`: dead leaves (`render_dead_leaves(1024, 1, 100)`) blurred by a Gaussian of 0.5 mm, rendered at 2 px/mm and at 4 px/mm (blur 1 px and 2 px respectively, by FFT), each with a flat patch; `rho_ref = 3`: the two `acutance_common` values within 0.03 of each other.
  - `test_overshoot`: an ESF from 0.2 to 0.8 with a bump to 0.86: 0.10 within 1e-6; a monotone ESF gives 0.
  - `test_keeper_rule`: tripod shots rendered with blur sigma 0.8 px (3 shots), handheld 0.8, 0.9, 1.1, 1.3 px: `keeper` gives True, True, False, False (ratios 1.00, 0.90, 0.75, 0.64 within 0.02); `keeper(None, 0.5)` gives `(False, "chart not found")`.
- [ ] **Step 2: Run to verify failure.** Run: `python -m pytest tools/tests/test_bench_resolution.py -v`. Expected: import errors.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run to verify pass.** Run: `python -m pytest tools/tests -q`. Expected: all pass, M5's included.
- [ ] **Step 5: Commit.** `git add tools/edgecam_tools/bench_resolution.py tools/tests/test_bench_resolution.py [tools/edgecam_tools/sfr.py] && git commit -m "feat(tools): object-space MTF50, common-magnification acutance and keeper rule" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"`

---

### Task 6: Stars, hot pixels and temperature (`tools`)

**Needs phone:** no. **Needs user:** no.

**Files:**
- Create: `tools/edgecam_tools/bench_astro.py`
- Test: `tools/tests/test_bench_astro.py`

**Interfaces:**
- Consumes: M6's star metrics module (read the M6 plan's tools task first and bind to its exact names); M1 `stats.hot_pixel_count`, `stats.robust_sigma`, `cfa.split_planes`, `burst.read_dng`; Task 2 `fit_similar`, `common_region`.
- Produces:

  ```python
  M6_BINDING: dict                                  # {"module": "<M6 module>", "detect": "<fn>", ...}: the names used, for the report
  def star_metrics(y: np.ndarray, region: tuple[int, int, int, int], scale_to_ref: float) -> dict
      # {"count", "medianFwhmRefPx", "skyLevel", "skyNoise", "m6": M6_BINDING}; FWHM divided by scale_to_ref (spec 7.8)
  def median3x3(a: np.ndarray) -> np.ndarray
  def output_hot_pixels(encoded_rgb: np.ndarray) -> int   # spec 7.8: max channel linear, residual > max(8 robust sigma, 0.01), components <= 9 px
  def raw_hot_pixels(dng_path: Path, cfa: str) -> int     # stats.hot_pixel_count over the four CFA planes, one-frame stacks, 8 sigma
  @dataclass
  class ThermalPhase: phase: int; t_s: np.ndarray; battery_c: np.ndarray; status: np.ndarray; headroom: np.ndarray; other: dict
  def read_thermal_csv(path: Path) -> list[ThermalPhase]  # spec 5.3 header; times relative to each phase's first row
  def thermal_summary(p: ThermalPhase, minutes=(0, 5, 10, 15)) -> dict
      # {"atMin": {0: c, 5: c, ...} (linear interpolation; None past the end), "rise": max - value at 0, "maxStatus", "minHeadroom", "durationS"}
  ```
  If M6 has not landed: `star_metrics` raises `NotImplementedError("M6 not built")` and its test is skipped with that reason; every other function is implemented and tested.

- [ ] **Step 1: Write the failing tests.**
  - `test_star_metrics_binding` (skipped without M6): M6's own synthetic star field helper (or, if M6 has none, 40 Gaussian stars of FWHM 3 px on a sky of 0.02 with noise 0.002, seed 8): `count` equals what M6's detector returns on the same array; `medianFwhmRefPx` equals M6's median FWHM divided by `scale_to_ref` = 1.25 within 1e-9; the keys are present.
  - `test_output_hot_pixels`: a 512x512 encoded image `srgb_encode(0.02 + N(0, 2/255))` (seed 3) with 37 single pixels raised by 200/255 in one channel at random positions at least 5 px apart: 37; the same after `median3x3` per channel: 0; a 4x4 bright block (16 px, larger than 9) is not counted.
  - `test_raw_hot_pixels`: a synthetic GBRG DNG (512x512, black 64, noise sigma 2 DN, seed 6) with 25 pixels at +300 DN: 25.
  - `test_thermal_csv`: a CSV with header `elapsed_s,phase,thermalStatus,thermalHeadroom,battery,hardwareProperties,sysfsThermal`, phase 0 for 120 s, then phases 1, 2, 3 of 900 s each at 10 s rows, battery rising 0.2, 0.3 and 0.1 degrees C per minute from 30.0, with empty cells in `hardwareProperties`: 4 phases; phase 2's `rise` 4.5 within 0.05, `atMin[10]` 33.0 within 0.05; phase 3's `atMin[15]` 31.5 within 0.05; a phase of 600 s gives `atMin[15]` None.
  - `test_thermal_kotlin_fixture`: if `tools/tests/data/thermal_kotlin.csv` exists (written by Task 12), `read_thermal_csv` parses it without error and finds its phases; skipped otherwise.
- [ ] **Step 2: Run to verify failure.** Run: `python -m pytest tools/tests/test_bench_astro.py -v`. Expected: import errors.
- [ ] **Step 3: Implement.** Read the M6 plan and bind `M6_BINDING`. If M6 lacks one of the quantities named in spec section 5.4, stop and report which (do not reimplement it).
- [ ] **Step 4: Run to verify pass.** Run: `python -m pytest tools/tests -q`. Expected: all pass (the binding test skipped only when M6 has not landed).
- [ ] **Step 5: Commit.** `git add tools/edgecam_tools/bench_astro.py tools/tests/test_bench_astro.py && git commit -m "feat(tools): benchmark star metrics via M6, hot pixels before and after, thermal phases" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"`

---

### Task 7: Win, tie and loss rules and mode verdicts (`tools`)

**Needs phone:** no. **Needs user:** no.

**Files:**
- Create: `tools/edgecam_tools/bench_compare.py`
- Test: `tools/tests/test_bench_compare.py`

**Interfaces:**
- Produces:

  ```python
  APPS = ("edgecam", "stock", "gcam")
  @dataclass(frozen=True)
  class MetricRule: key: str; better: str; min_abs: float | None; min_rel: float | None; both: bool = False   # spec 11.1
  RULES: dict[str, MetricRule]
      # snrS (higher, 0.5), mtf50Mm (higher, rel 0.03), acutance (higher, 0.02), meanDe (lower, 1.0), dr1 (higher, 0.33),
      # clippedSteps (lower, 1), clippedFraction (lower, 0.005), brightnessAbs (lower, 3), blackAbs (lower, 3), keeper (higher, 4),
      # ghosts (lower, 3), starCount (higher, rel 0.10), fwhm (lower, rel 0.05), skyNoise (lower, rel 0.10),
      # hotAfter (lower, abs 5 and rel 0.20, both=True), tempRise (lower, 1.5)
  @dataclass
  class Cell: values: list[float | str]   # per shot; "crushed" allowed for snrS; empty = not measured
  def summarise(cell: Cell) -> dict       # {"median", "range", "n", "crushed": bool}; median of the numbers, crushed if the median shot is crushed
  def compare(metric: str, a: Cell, b: Cell) -> tuple[str, float | None]   # ("win" | "loss" | "tie" | "not measured", margin) for a vs b
  MODES: dict[str, dict]                  # spec 11.2: {"hdr": {"metrics": [(metric, condition), ...], "primary": (metric, condition)}, ...}
  def mode_verdict(results: dict, mode: str, opponent: str) -> dict   # {"verdict": "beats" | "loses to" | "mixed" | "not decided", "wins", "losses", "ties", "primary"}
  def success(results: dict) -> dict      # umbrella criterion: met | not met | not decided, with the reasons
  def sentence(metric: str, condition: str, a: str, b: str, outcome: str, margin: float | None, unit: str) -> str
  ```
  `compare`: medians `ma`, `mb`; `d = ma - mb` (sign by `better`); threshold `t = max(min_abs, min_rel x max(|ma|, |mb|))` (both conditions for `both=True`); for cells of more than one shot, `t = max(t, range_a, range_b)`; `|d| > t` gives win or loss, else tie. Crushed loses to any number; two crushed tie. "Not measured" if either cell is empty. `mode_verdict`: "not decided" if the primary is not measured; else spec 11.2.

- [ ] **Step 1: Write the failing tests.**
  - `test_snr_win`: EdgeCam [30.1, 30.3, 29.9], stock [28.0, 28.4, 28.2]: `("win", 1.9)` (margin within 1e-9).
  - `test_snr_tie_threshold`: [30.1, 30.3, 29.9] vs [29.8, 30.0, 30.4]: tie.
  - `test_snr_tie_spread`: [30, 31, 32] vs [29.0, 29.1, 29.2]: tie (1.9 is below the range 2).
  - `test_relative`: MTF50 [1.00, 1.01, 1.00] vs [0.95, 0.95, 0.96]: win; [1.00] vs [0.98]: tie.
  - `test_lower_better`: dE [3.0, 3.1, 2.9] vs [4.5, 4.4, 4.6]: win for the first.
  - `test_crushed`: ["crushed"] x 3 vs [5.0, 5.1, 4.9]: loss; crushed vs crushed: tie.
  - `test_hot_pixels_both`: `compare("hotAfter", Cell([4]), Cell([10]))` is `("win", 6)` (6 >= 5 and 6 >= 0.2 x 10); `Cell([40])` vs `Cell([46])` is a tie (6 >= 5 but below 0.2 x 46 = 9.2).
  - `test_keeper`: [15] vs [10]: win; [15] vs [12]: tie.
  - `test_not_measured`: empty cell: `("not measured", None)`.
  - `test_mode_verdict`: a hand-made `results` where EdgeCam vs GCam in Night has 4 wins, 2 losses, 1 tie with `snrS C5-night` a win: "beats"; the same with the primary a loss: "mixed"; 2 wins, 4 losses: "loses to"; primary not measured: "not decided".
  - `test_success`: beats both in hdr, night, astro: "met"; astro "not decided": "not decided"; any "mixed": "not met".
  - `test_sentence`: `sentence("snrS", "C1-night", "edgecam", "gcam", "loss", 2.1, "dB")` == "EdgeCam loses to GCam on SNR (scene-referred) at C1-night by 2.1 dB."
- [ ] **Step 2: Run to verify failure.** Run: `python -m pytest tools/tests/test_bench_compare.py -v`. Expected: import errors.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run to verify pass.** Run: `python -m pytest tools/tests -q`. Expected: all pass.
- [ ] **Step 5: Commit.** `git add tools/edgecam_tools/bench_compare.py tools/tests/test_bench_compare.py && git commit -m "feat(tools): pre-registered win, tie and loss rules and mode verdicts" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"`

---

### Task 8: The shot list and its printable document (`tools`, `docs`)

**Needs phone:** no. **Needs user:** no.

**Files:**
- Create: `tools/bench/shot_list.json`, `tools/edgecam_tools/shot_list.py`, `tools/make_shot_list.py`, `docs/M7-shot-list.md` (generated)
- Test: `tools/tests/test_shot_list.py`

**Interfaces:**
- Produces:

  ```python
  @dataclass
  class Setup:
      id: str; session: str; light: str; lux: list[float]; support: str; distance_cm: int
      modes: dict[str, str | None]          # app -> mode text, None = app not used
      shots: dict[str, int]; metrics: list[str]; notes: str; keep_input_burst: bool; raw: bool
  @dataclass
  class Session: id: str; title: str; when: str; duration_min: int; marks: bool; before: list[str]; after: list[str]
  def load(path: Path = DEFAULT) -> tuple[list[Session], list[Setup]]   # validates ids, apps, counts
  def app_order(setup_index_in_session: int) -> list[str]               # rotation of ("edgecam", "stock", "gcam")
  def expected_counts(session: str) -> dict[str, int]
  def render_markdown(sessions, setups) -> str                          # docs/M7-shot-list.md
  # make_shot_list.py [--check]  writes docs/M7-shot-list.md; --check exits 1 if the file differs from the rendering
  ```
  Content exactly spec section 10: session T (setups T50, T10, T3; EdgeCam HDR and Night, 4 each, handheld, 100 cm, Keep input burst on), B1 (C100-1x, C100-2x, C20-photo, C5-photo, C5-night, C1-photo, C1-night; 3 per app; tripod; 80 cm), B2 (WEDGE-CAL EdgeCam HDR with RAW, 2 shots; DR 3 per app; WINDOW 3 per app), B3 (GHOST-PHOTO 10, GHOST-NIGHT 10, KEEPER 20 handheld), B4 (ASTRO-SKY 3, ASTRO-CAP 1 with EdgeCam Keep input burst on, THERMAL 1 phase of 15 minutes per app, marks false). Every session's `before` holds spec 10.1's rules (identification shots, settings, lux procedure) and B4's holds the thermal log steps. The Markdown is printable: one section per session with a checklist (`- [ ]`) per shot group naming the app, the mode, the count and the lux to read, the app order per setup, a lux log table (target, before, after), and the layout of spec 10.2. Plain text, no images.

- [ ] **Step 1: Write the failing tests.**
  - `test_load_and_counts`: 5 sessions; `expected_counts("B1")` = {"edgecam": 21, "stock": 21, "gcam": 21}; B3 = 40 each; B2 = {"edgecam": 8, "stock": 6, "gcam": 6}; T = {"edgecam": 24, "stock": 0, "gcam": 0}; every setup id of spec 10.3 is present exactly once.
  - `test_app_order`: `app_order(0)` = edgecam, stock, gcam; `app_order(1)` = stock, gcam, edgecam; `app_order(4)` = stock, gcam, edgecam.
  - `test_modes_named`: C5-night names "Night Vision", "Night Sight", "Night"; C100-2x names "SUPER RES 2x" for EdgeCam; ASTRO-CAP has `keep_input_burst` true for EdgeCam; WEDGE-CAL has `raw` true.
  - `test_validation`: a copy with a duplicate id, an unknown app or a negative count raises `ValueError` naming the problem.
  - `test_markdown_current`: `make_shot_list.py --check` exits 0 against the committed `docs/M7-shot-list.md`; the Markdown contains "B1", "C1-night", "Identification shots", "Lux log", "80 cm" and one `- [ ]` line per (setup, app) with a non-zero count.
- [ ] **Step 2: Run to verify failure.** Run: `python -m pytest tools/tests/test_shot_list.py -v`. Expected: import errors.
- [ ] **Step 3: Implement**, write `shot_list.json`, then run `python tools/make_shot_list.py`.
- [ ] **Step 4: Run to verify pass.** Run: `python -m pytest tools/tests -q && python tools/make_shot_list.py --check`. Expected: all pass, exit 0.
- [ ] **Step 5: Commit.** `git add tools/bench/shot_list.json tools/edgecam_tools/shot_list.py tools/make_shot_list.py tools/tests/test_shot_list.py docs/M7-shot-list.md && git commit -m "docs: M7 shot list and its generator" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"`

---

### Task 9: Session tool and blind review (`tools`)

**Needs phone:** no. **Needs user:** no.

**Files:**
- Create: `tools/edgecam_tools/bench_session.py`, `tools/bench_session.py`, `tools/edgecam_tools/blind.py`, `tools/blind_review.py`
- Test: `tools/tests/test_bench_session.py`, `tools/tests/test_blind.py` (fake `adb` on `PATH`, as `test_pull_sh.py` does)

**Interfaces:**
- Consumes: Task 8 `shot_list`; Task 2 `fit_similar`, `common_region`, `locate_chart`; Task 1 `bench_image.load`.
- Produces:

  ```python
  # bench_session.py (library)
  def phone_time_ms(adb="adb") -> int                                   # adb shell date +%s%3N
  def query_images(since_ms: int, adb="adb") -> list[dict]
      # adb shell content query --uri content://media/external/images/media
      #   --projection _id:_display_name:relative_path:owner_package_name:datetaken:mime_type --where "datetaken>=<ms>"
      # parsed rows sorted by datetaken
  def package_version(pkg: str, adb="adb") -> str | None                # versionName= from dumpsys package
  def start(out: Path, session: str, adb="adb") -> dict                 # session.json: session, startMs, fingerprint (getprop ro.build.fingerprint)
  def identify(out: Path, adb="adb") -> dict                            # first three distinct owner packages after startMs -> stock, gcam, edgecam
  def mark(out: Path, setup: str, lux: float, lux_dark: float | None = None, adb="adb", phase: str = "before") -> dict
  def check(out: Path, adb="adb") -> dict                               # counts per app since the latest mark vs the shot list; {"missing", "extra", "refused"}
  def assign(session_doc: dict, images: list[dict], setups) -> list[dict]
      # by marks when the session has marks; else by shot-list sequence per app (spec D26); identification shots excluded
  def pull(out: Path, adb="adb") -> dict                                # images -> out/images/<app>/, assignments, thermal CSVs -> out/thermal/
  def contact_sheet(out: Path, path: Path, thumb: int = 240) -> None    # grid with "<setup> <app> <n>" labels
  # tools/bench_session.py start|identify|mark|check|pull|contact-sheet --out DIR [--session ID] [--setup ID --lux X [--lux-dark Y] [--after]]
  # blind.py
  def prepare(sessions: list[Path], setups: list[str], out: Path, seed: int) -> Path     # review/ folder, key.json beside it, review.csv template
  def collect(review_csv: Path, key: Path) -> dict                                       # {"ghosts": {setup: {app: [..]}}, "keep": {app: [..]}}
  # tools/blind_review.py prepare --sessions DIR... --setups GHOST-PHOTO GHOST-NIGHT KEEPER --out DIR [--seed N]
  #                       collect --csv FILE --key FILE --json FILE
  ```
  `check` also loads each new image with `bench_image.load` and reports refused ones (HEIF, unknown profile) by name. Package names are never written in code, except EdgeCam's own application ID, read from `app/build.gradle.kts`. Sessions whose shot list uses EdgeCam only (T) skip `identify` and attribute EdgeCam's images by that ID. `identify` fails with "need one identification shot in each of the three apps" when fewer than three distinct packages appear. The EdgeCam package is cross-checked against the app ID from `app/build.gradle.kts`; a mismatch is an error. `prepare` crops to the common region (GHOST) or the chart's bounding box plus 10% (KEEPER), resizes to 3000 px on the long side, saves JPEG quality 95 with no EXIF and no ICC, names `r001.jpg` onward in shuffled order; `key.json` is written in `out`'s parent, never inside `review/`.

- [ ] **Step 1: Write the failing tests.** The fake `adb` reads canned responses from a directory given in an environment variable and logs its arguments.
  - `test_query_parse`: canned `content query` output of 4 rows (`Row: 0 _id=12, _display_name=IMG_1.jpg, relative_path=DCIM/Camera/, owner_package_name=pkg.a, datetaken=1700000000000, mime_type=image/jpeg`) parses into 4 dicts sorted by `datetaken`; the `--where` argument contains the `since` value.
  - `test_identify`: rows from `pkg.s`, `pkg.g`, `com.edgecam.app` in that order give `{"stock": "pkg.s", "gcam": "pkg.g", "edgecam": "com.edgecam.app"}` with versions from canned `dumpsys package` output; two packages only raise with the message above.
  - `test_assign_by_marks`: marks C100-1x at t0 and C100-2x at t1; three images per app between them and three after t1 are assigned to the right setups; an image before t0 (identification) is excluded.
  - `test_assign_by_sequence`: B4 without marks: EdgeCam's 3 + 1 + 5 images in time order become ASTRO-SKY x3, ASTRO-CAP x1, THERMAL x5.
  - `test_check`: after a mark, 3 EdgeCam and 2 stock images and one HEIF from GCam: `missing` {"stock": 1, "gcam": 3}, `refused` lists the HEIF.
  - `test_pull`: files are pulled to `images/<app>/` (the fake records `pull` arguments), `session.json` gains `images` with setups, thermal CSVs are pulled from `Android/data/com.edgecam.app/files/thermal/`.
  - `test_blind_round_trip`: 6 synthetic images over 2 setups and 3 apps: `prepare` writes 6 files `r001..r006.jpg` with no EXIF, `key.json` outside `review/`, a CSV template with 6 rows; filling ghosts 0..5 and `collect` returns them under the right setup and app.
- [ ] **Step 2: Run to verify failure.** Run: `python -m pytest tools/tests/test_bench_session.py tools/tests/test_blind.py -v`. Expected: import errors.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run to verify pass.** Run: `python -m pytest tools/tests -q`. Expected: all pass.
- [ ] **Step 5: Commit.** `git add tools/edgecam_tools/bench_session.py tools/bench_session.py tools/edgecam_tools/blind.py tools/blind_review.py tools/tests/test_bench_session.py tools/tests/test_blind.py && git commit -m "feat(tools): benchmark session attribution through MediaStore and blind review" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"`

---

### Task 10: Benchmark analysis and the M7 report (`tools`)

**Needs phone:** no. **Needs user:** no.

**Files:**
- Create: `tools/bench_analyse.py`, `tools/edgecam_tools/bench_analysis.py`, `tools/m7_report.py`, `tools/edgecam_tools/m7_render.py`, `tools/edgecam_tools/synth_session.py` (test helper used by the tests only)
- Test: `tools/tests/test_bench_analysis.py`, `tools/tests/test_m7_report.py`

**Interfaces:**
- Consumes: Tasks 1 to 9; Task 11's `tuned_params.load` (import guarded so this task can land first: when absent, the version check reports "tuned params module missing").
- Produces:

  ```python
  # bench_analysis.py
  def analyse_image(path: Path, setup: Setup, overrides: dict) -> dict
      # by setup.metrics: chart (MTF, acutance later), checker (SNR, dE, brightness), wedge (DR), clipping, stars, hot pixels;
      # every failure becomes {"analysed": False, "reason": ...}; previews written beside the output
  def analyse_sessions(session_dirs: list[Path], out: Path, overrides: dict, review: dict | None, tuned_path: Path) -> dict
      # bench.json: {"setup info", "versions", "tunedParams": {"version", "sha256"}, "cells": {metric: {condition: {app: Cell}}},
      #              "comparisons", "modes", "success", "notAnalysed", "residualFlags"}
  def check_tuned_version(session_dirs, jobs_dir, tuned_path) -> str | None
      # error text when the job record of any EdgeCam benchmark image (matched by its saved photo name) has another tunedParamsVersion
  # bench_analyse.py --sessions DIR... --jobs DIR --tuned pipeline/params/tuned/tuned_params.json --out DIR --json FILE
  #                  [--review FILE] [--fiducials IMAGE=x1,y1,...] [--checker-corners IMAGE=x1,y1,...]
  #   exit 0 ok; 3 tuned version mismatch; 2 usage
  # m7_render.py
  def render(bench: dict, tuning: dict | None, notes: str | None) -> str      # spec 11.3 layout
  # m7_report.py --bench FILE --tuning FILE --notes FILE --report docs/reports/M7-report.md
  # synth_session.py
  def write_synthetic_session(root: Path, differences: dict) -> list[Path]
      # B1-like setups C100-1x and C5-night for three fake apps: rendered chart + checker scenes with per-app blur, noise, tone and
      # colour shifts, written as JPEGs (EXIF orientation 6 for "stock", 1 otherwise; different sizes per app), session.json with marks
  ```
  Acutance needs `rho_ref` over all apps of a setup, so `analyse_sessions` runs chart location first for every image of a setup, then acutance. Cells use spec 7.1's per-app values. Keeper uses C5-night's per-app MTF50 median as the tripod reference. Ghost cells and the manual keeper row come from `--review`.

- [ ] **Step 1: Write the failing tests.**
  - `test_synthetic_session_winners`: `write_synthetic_session` with EdgeCam noise sigma 0.004, stock 0.008, GCam 0.004 (linear, before the tone curve) at C5-night, and an object-space blur of 0.25 mm for EdgeCam and stock and 0.40 mm for GCam at C100-1x (EdgeCam and GCam rendered at 4 px/mm, stock at 3 px/mm and stored rotated with EXIF Orientation 6): `bench.json` has `snrS C5-night` EdgeCam vs stock "win" and vs GCam "tie"; `mtf50Mm C100-1x` EdgeCam vs GCam "win" and vs stock "tie"; no image in `notAnalysed`.
  - `test_not_analysed`: a session where one stock image is a uniform grey: listed with reason "chart not found" or "ColorChecker not found"; the cell has 2 values.
  - `test_tuned_version_mismatch`: a fake EdgeCam job record with `tunedParamsVersion` 0 against a tuned file of version 1: exit code 3 and a message naming the job.
  - `test_render_sections`: a hand-made `bench.json` with one loss and one "not measured": the Markdown starts with "# M7 report", contains "Where EdgeCam loses" with the loss sentence, the mode table, "Not measured" with the reason, the tuned version and SHA-256, and the notes verbatim.
  - `test_report_cli`: `m7_report.py` with the fixture files exits 0 and writes the file.
- [ ] **Step 2: Run to verify failure.** Run: `python -m pytest tools/tests/test_bench_analysis.py tools/tests/test_m7_report.py -v`. Expected: import errors.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run to verify pass.** Run: `python -m pytest tools/tests -q`. Expected: all pass.
- [ ] **Step 5: Commit.** `git add tools/bench_analyse.py tools/edgecam_tools/bench_analysis.py tools/m7_report.py tools/edgecam_tools/m7_render.py tools/edgecam_tools/synth_session.py tools/tests/test_bench_analysis.py tools/tests/test_m7_report.py && git commit -m "feat(tools): three-way benchmark analysis and the M7 report" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"`

---

### Task 11: Tuned parameters file, loaders and the app overlay (`pipeline/params`, `tools`, `core`, `app`)

**Needs phone:** no. **Needs user:** no.

**Files:**
- Create: `pipeline/params/tuned/tuned_params.json` (version 0), `tools/edgecam_tools/tuned_params.py`, `core/src/main/kotlin/com/edgecam/core/tuning/TunedParams.kt`, fixtures `tools/tests/data/tuned/valid_v1.json`, `bad_key.json`, `bad_mode.json`, `bad_schema.json`, `shading_in_hdr.json`, `out_of_range.json`
- Modify: `core/src/main/kotlin/com/edgecam/core/jobs/JobRecord.kt` (`tunedParamsVersion: Int? = null`), the app's job builder (the one place that builds a job's `paramsJson`; M3 Task 14's `CameraViewModel` and the M4/M5 additions to it), the Processing tab (the tuned version line), `app/build.gradle.kts` (`android.sourceSets["main"].assets.srcDir("../pipeline/params/tuned")`)
- Test: `tools/tests/test_tuned_params.py`, `core/src/test/kotlin/com/edgecam/core/tuning/TunedParamsTest.kt`, addition to `core/src/test/kotlin/com/edgecam/core/jobs/JobRecordTest.kt`, `app/src/test/java/com/edgecam/app/TunedOverlayTest.kt`

**Interfaces:**
- Produces: spec 5.2 exactly. Python:

  ```python
  ALLOWED = {"hdr": {"merge.temporalStrength", "merge.spatialStrength", "finish.sharpenAmount", "finish.sharpenSigma"},
             "night": {"merge.temporalStrength", "merge.spatialStrength", "finish.sharpenAmount", "finish.sharpenSigma",
                       "finish.shadingStrength"}}
  RANGES = {"merge.temporalStrength": (4, 16), "merge.spatialStrength": (0.5, 2), "finish.sharpenAmount": (0.1, 0.45),
            "finish.sharpenSigma": (0.8, 1.4), "finish.shadingStrength": (0.6, 1.0)}
  class TunedParamsError(ValueError): ...
  def load(path: Path) -> dict; def validate(doc: dict) -> None; def overlay(doc: dict, mode: str, params: dict) -> dict
  def sha256(path: Path) -> str; def write(path: Path, doc: dict) -> None    # sorted keys, 2-space indent, trailing newline
  def empty() -> dict                                                         # version 0
  ```
  Kotlin `TunedParams.parse` applies the same rules with the same messages ("unsupported schemaVersion 2", "unknown mode astro", "key finish.compression not tunable", "finish.shadingStrength not tunable in hdr", "merge.temporalStrength 40.0 outside 4.0..16.0"). The app reads the asset `tuned_params.json` once (lazy), and on `TunedParamsError` or a missing asset uses no overlay and adds "tuned params refused: <message>" to the job's warnings.

- [ ] **Step 1: Write the failing tests.**
  - `test_tuned_params.py`: `valid_v1.json` validates; each bad fixture raises `TunedParamsError` with the message above; `overlay(valid_v1, "night", night_json)` (night_json loaded from `pipeline/params/night.json`) changes exactly the overlaid keys and keeps `finish.brightnessRule`, `finish.night` and every other key equal; `overlay(doc, "superres", p) == p`; the committed `pipeline/params/tuned/tuned_params.json` validates and has version 0 and empty `modes`; `write` then `load` round-trips byte-identically.
  - `TunedParamsTest`: the same fixtures read from `File("../tools/tests/data/tuned/...")` give the same accept/refuse results and messages; `overlay("night", nightJson)` parsed as `JsonObject` equals the Python overlay's output (`valid_v1_night_overlaid.json`, a fixture written by the Python test run and committed); `overlay("hdr", "{}")` with version 0 returns `"{}"` unchanged.
  - `JobRecordTest`: a record with `tunedParamsVersion = 1` round-trips; an M3 record without the key decodes with null.
  - `TunedOverlayTest`: the job builder with a fake asset of `valid_v1.json` writes the overlaid `paramsJson` for Night and `tunedParamsVersion` 1; with `bad_key.json` it writes the unmodified `paramsJson`, null, and the warning.
- [ ] **Step 2: Run to verify failure.** Run: `python -m pytest tools/tests/test_tuned_params.py -v && ./gradlew :core:test :app:testDebugUnitTest`. Expected: import and compilation errors.
- [ ] **Step 3: Implement**, including version 0 of the tuned file.
- [ ] **Step 4: Run to verify pass.** Run: `python -m pytest tools/tests -q && ./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug && unzip -l app/build/outputs/apk/debug/app-debug.apk | grep tuned_params.json`. Expected: all pass; the asset is listed.
- [ ] **Step 5: Commit.** `git add pipeline/params/tuned tools/edgecam_tools/tuned_params.py tools/tests/test_tuned_params.py tools/tests/data/tuned core/src app/src app/build.gradle.kts && git commit -m "feat: versioned tuned parameters file loaded by the app" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"`

---

### Task 12: Thermal log service (`core`, `app`)

**Needs phone:** no (the instrumented test is compiled here and run in Task 14). **Needs user:** no.

**Files:**
- Create: `core/src/main/kotlin/com/edgecam/core/thermal/ThermalLog.kt`, `app/src/main/java/com/edgecam/app/ThermalLogService.kt`, `app/src/androidTest/java/com/edgecam/app/ThermalLogServiceTest.kt`
- Modify: `app/src/main/AndroidManifest.xml` (service, `FOREGROUND_SERVICE_SPECIAL_USE`, property `android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE` = "benchmark thermal logging"), the Developer screen (switch "Thermal log", showing the current file and phase)
- Test: `core/src/test/kotlin/com/edgecam/core/thermal/ThermalLogTest.kt`

**Interfaces:**
- Consumes: `camera/ThermalMonitor` (sources and names), `com.edgecam.core.TemperatureSample`.
- Produces:

  ```kotlin
  object ThermalLog {
      val COLUMNS = listOf("thermalStatus", "thermalHeadroom", "battery", "hardwareProperties", "sysfsThermal")
      const val INTERVAL_MS = 10_000L; const val MAX_DURATION_MS = 3 * 3_600_000L
      fun header(): String                                         // "elapsed_s,phase," + COLUMNS.joinToString(",")
      fun row(elapsedMs: Long, phase: Int, latest: Map<String, Float?>): String   // elapsed with 1 decimal, values with 2, empty for null/NaN
      fun fileName(startEpochMs: Long, zone: java.time.ZoneId): String            // yyyy-MM-dd_HH-mm-ss.csv
  }
  class ThermalLogService : Service()   // actions START, NEXT_PHASE, STOP; notification shows battery temperature and phase
  ```
  The service starts the `ThermalMonitor`, writes a row every `INTERVAL_MS` with each source's latest sample, writes an immediate row with the new phase on `NEXT_PHASE`, flushes after every row, and stops on `STOP`, after `MAX_DURATION_MS`, or when the switch is turned off. It never touches the camera.

- [ ] **Step 1: Write the failing tests.**
  - `ThermalLogTest`: `header()` = "elapsed_s,phase,thermalStatus,thermalHeadroom,battery,hardwareProperties,sysfsThermal"; `row(12_345, 2, mapOf("battery" to 31.456f, "thermalStatus" to 0f, "thermalHeadroom" to Float.NaN))` = "12.3,2,0.00,,31.46,,"; `fileName(0, ZoneId.of("UTC"))` = "1970-01-01_00-00-00.csv"; the Python `read_thermal_csv` reads a file written from these rows (a test fixture written by this test into `tools/tests/data/thermal_kotlin.csv` and committed; Task 6's parser test reads it if present).
  - `ThermalLogServiceTest` (instrumented, compiled only): starts the service, waits 25 s, sends `NEXT_PHASE`, launches the system Settings activity in front for 15 s, sends `STOP`; the newest CSV has at least 4 rows, a row with phase 1, and rows written while Settings was in front.
- [ ] **Step 2: Run to verify failure.** Run: `./gradlew :core:test`. Expected: compilation fails.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run to verify pass.** Run: `./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest && python -m pytest tools/tests -q`. Expected: all pass and build.
- [ ] **Step 5: Commit.** `git add core/src app/src app/src/main/AndroidManifest.xml tools/tests/data/thermal_kotlin.csv && git commit -m "feat(app): thermal log service for the benchmark" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"`

---

### Task 13: The tuning sweep (`tools`)

**Needs phone:** no. **Needs user:** no.

**Files:**
- Create: `tools/edgecam_tools/tuning.py`, `tools/tune.py`
- Test: `tools/tests/test_tuning.py`

**Interfaces:**
- Consumes: Tasks 3 to 5 (metrics on `final.png`), Task 11 `tuned_params`, M3 job records (`paramsJson`, `mode`, burst folder name), `pipeline-cli`.
- Produces:

  ```python
  GRID = {1: {"merge.temporalStrength": [4, 8, 16], "merge.spatialStrength": [0.5, 1, 2]},
          2: {"finish.sharpenAmount": [0.1, 0.2, 0.3, 0.45], "finish.sharpenSigma": [0.8, 1.0, 1.4]},
          3: {"finish.shadingStrength": [0.6, 0.8, 1.0]}}                 # stage 3 Night only
  @dataclass
  class BurstMetrics: snr_s_db: float; mtf50_mm: float; acutance: float; overshoot: float; mean_de: float
                      corner_snr: float; corner_luma: float
  @dataclass
  class Candidate: overlay: dict; per_burst: dict[str, BurstMetrics]
  def split(bursts: list[dict]) -> tuple[list[str], list[str]]      # shots 1, 3 -> tuning; 2, 4 -> held-out, per (mode, lux) cell, by capture time
  def refuse_benchmark(bursts: list[dict], benchmark_sessions: list[Path]) -> None   # raises if any burst time falls inside a B-session
  def measure(cli: Path, burst: Path, params_json: str, overlay: dict, calibration: Path, work: Path) -> BurstMetrics
      # one pipeline-cli run; metrics on final.png: chart (MTF, acutance with rho_ref = its own px/mm), checker (SNR_s 22, dE), overshoot,
      # corner wall regions (four 10% corners minus any chart or checker overlap)
  def feasible(stage: int, c: Candidate, b: Candidate, default_shading: Candidate | None) -> bool    # spec 9.3
  def objective(stage: int, c: Candidate) -> float
  def choose(stage: int, candidates: list[Candidate], incumbent: Candidate, defaults: dict, default_shading=None) -> Candidate
      # best feasible objective; ties (0.2 dB stages 1 and 3, 0.005 stage 2) -> fewer changed keys -> smaller sum |log2(v / default)|
  def held_out(final: dict, defaults: dict, measured: dict) -> tuple[bool, str]                   # spec 9.3 acceptance
  def run_mode(mode: str, ...) -> dict                                                             # stages, reverts, result
  # tune.py --cli PATH --calibration DIR --jobs DIR --bursts DIR --session-t DIR --benchmark-sessions DIR... \
  #         --tuned pipeline/params/tuned/tuned_params.json --json docs/reports/m7/tuning.json --work DIR [--dry-run]
  ```
  The incumbent's `overlay` is the empty overlay for stage 1. `defaults` are the mode's params JSON values for the allowlisted keys (HDR from M3's `HdrParams` output recorded in the job; Night from `pipeline/params/night.json` via the job). `tune.py` writes `tuning.json` with every candidate's per-burst metrics, then the new tuned file with `version` = old + 1 and the provenance fields of spec 5.2, and validates it with `tuned_params.validate`. `--dry-run` writes nothing.

- [ ] **Step 1: Write the failing tests.** Metrics are scripted through a fake `measure` (dependency injection), except one CLI test.
  - `test_split`: one cell of 4 bursts at times 1..4 gives tuning [1, 3] and held-out [2, 4]; two cells (HDR at 10 lux, Night at 10 lux) interleaved in time are split independently; a cell with 3 bursts gives tuning [1, 3], held-out [2] and a warning.
  - `test_refuse_benchmark`: a burst whose time lies between a B1 session's `startMs` and its last image raises `ValueError` containing "benchmark".
  - `test_stage1_choice`: defaults (8, 1) SNR 20.0 dB, MTF 1.0, acutance 0.80; candidates (16, 1) SNR 21.0, MTF 0.97, acutance 0.79; (16, 2) SNR 21.5, MTF 0.93 (infeasible); (4, 0.5) SNR 18.0: choice (16, 1).
  - `test_stage1_tie`: (16, 1) SNR 21.0 and (16, 0.5) SNR 21.1, both feasible: (16, 1) (one changed key; 0.1 dB is a tie).
  - `test_stage2_choice`: incumbent SNR 21.0, acutance 0.80, overshoot 0.06, dE 3.0; (0.45, 1.4) acutance 0.86 but SNR 20.3 (infeasible); (0.45, 1.0) acutance 0.84, SNR 20.7, overshoot 0.09, dE 3.2: chosen; (0.3, 0.8) acutance 0.835: loses by more than 0.005.
  - `test_stage2_overshoot_cap`: a candidate with overshoot 0.13 and incumbent 0.06 is infeasible; with incumbent 0.12, 0.12 is the cap and 0.13 still infeasible.
  - `test_stage3_choice`: corner SNR 10, 12, 13 for shading 1.0, 0.8, 0.6 with corner luminance ratios 1.0, 0.82, 0.66: 0.8 chosen (0.6 is darker than 0.71).
  - `test_held_out_revert`: a final with stages 1 to 3 changed, held-out failing only because of stage 3's result: the result reverts stage 3 and is accepted ("accepted after reverting stage 3"); all failing: defaults, "rejected".
  - `test_tune_cli_dry_run` (skipped without the host CLI): a synthetic session T of 4 tiny bursts (Task 10's synthetic chart scene through M5's `frames_from_canvas` and `write_frames`, two cells) with fake job records: `tune.py --dry-run` exits 0, prints the split and the candidate counts (HDR 21, Night 24), and writes nothing.
  - `test_writes_version`: with scripted metrics, `tune.py` writes a tuned file of version 1 that validates, and `tuning.json` with the per-candidate tables.
- [ ] **Step 2: Run to verify failure.** Run: `python -m pytest tools/tests/test_tuning.py -v`. Expected: import errors.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run to verify pass.** Run: `python -m pytest tools/tests -q`. Expected: all pass.
- [ ] **Step 5: Commit.** `git add tools/edgecam_tools/tuning.py tools/tune.py tools/tests/test_tuning.py && git commit -m "feat(tools): staged tuning sweep with a held-out check" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"`

---

### Task 14: Thermal check on the phone, session T and tuned params version 1

**Needs phone:** yes. **Needs user:** yes (session T, about 30 minutes in the evening, chart and ColorChecker, lux meter; spec sections 10 and 14).

**Files:**
- Create: `docs/reports/m7/instrumented.md`, `docs/reports/m7/tuning.json`, `docs/reports/m7/notes.md` (append if it exists)
- Modify: `pipeline/params/tuned/tuned_params.json` (version 1)

- [ ] **Step 1: Full Mac pass.** Run: `python -m pytest tools/tests -q && ./gradlew :core:test :app:testDebugUnitTest && (cd pipeline && ctest --preset host --output-on-failure)`. Expected: all pass. Every row of spec section 8 is covered by a passing test; if any is missing or failing, stop here.
- [ ] **Step 2: Instrumented thermal test.** Run: `adb devices && ./gradlew :app:installDebug :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.edgecam.app.ThermalLogServiceTest`. Expected: pass. Write the result and the CSV's row count to `docs/reports/m7/instrumented.md`. On failure: fix with a Mac regression test where possible, rerun, record both runs.
- [ ] **Step 3: Prepare.** Run: `python tools/make_sr_chart.py --out $EDGECAM_DATA/m7/print && python tools/make_bench_charts.py --out $EDGECAM_DATA/m7/print`. Ask the user to print `chart.pdf` once and `wedge.pdf` twice at 100% (actual size), and to print `docs/M7-shot-list.md`. Ask for the GCam port name, version and configuration, and the ColorChecker's purchase year; write them to `docs/reports/m7/notes.md`. If the year is before 2014, set the analysis to `--reference babelcolor` only after adding the BabelColor table with its citation (spec D9) in a separate commit; otherwise X-Rite.
- [ ] **Step 4: Install.** `./gradlew :app:installDebug && tools/pull.sh --push-calibration <current store>/0`. Open the app: the Processing tab shows "Tuned params v0"; turn "Keep input burst" on.
- [ ] **Step 5: Session T.** Run `python tools/bench_session.py start --out $EDGECAM_DATA/m7/T --session T`. The user follows the T section of `docs/M7-shot-list.md` (no identification shots are needed in T: only EdgeCam shoots, and `identify` is skipped). Before each setup the user reads the lux; run `bench_session.py mark --out $EDGECAM_DATA/m7/T --setup T50 --lux <reading>` (then T10, T3) and `check` after each. Then `bench_session.py pull --out $EDGECAM_DATA/m7/T && tools/pull.sh --bursts --jobs`.
- [ ] **Step 6: Tune.** Run: `python tools/tune.py --cli pipeline/build/host/cli/pipeline-cli --calibration <store>/0 --jobs $EDGECAM_DATA/jobs --bursts $EDGECAM_DATA/bursts --session-t $EDGECAM_DATA/m7/T --benchmark-sessions --tuned pipeline/params/tuned/tuned_params.json --json docs/reports/m7/tuning.json --work $EDGECAM_DATA/m7/tune` (no benchmark sessions exist yet; the flag is empty). Expected: exit 0; `tuned_params.json` version 1 with a held-out verdict per mode. If a mode is "rejected", version 1 carries no entry for it; that is a result, not a failure.
- [ ] **Step 7: Freeze and install.** `./gradlew :app:installDebug`; the Processing tab shows "Tuned params v1". Take one HDR and one Night shot of anything and check their job records carry `tunedParamsVersion` 1 (`tools/pull.sh --jobs`). Record `shasum -a 256 pipeline/params/tuned/tuned_params.json` in `docs/reports/m7/notes.md`.
- [ ] **Step 8: Commit before any benchmark photo.** `git add pipeline/params/tuned/tuned_params.json docs/reports/m7/tuning.json docs/reports/m7/notes.md docs/reports/m7/instrumented.md [fixed files] && git commit -m "feat(params): tuned parameters v1 from session T" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"`

---

### Task 15: Benchmark sessions B1 to B4

**Needs phone:** yes. **Needs user:** yes (four sessions by `docs/M7-shot-list.md`: B1 dark room, B2 daytime, B3 dark room, B4 dark sky without the Mac).

**Files:**
- Create: `docs/reports/m7/sessions.md` (dates, lux logs, deviations, versions), additions to `docs/reports/m7/notes.md`

- [ ] **Step 1: Check before each session.** `git log -1 -- pipeline/params/tuned/tuned_params.json` is the Task 14 commit; the app shows "Tuned params v1"; stock and GCam are set to JPEG with watermark and location off (the user confirms); `python tools/bench_session.py start --out $EDGECAM_DATA/m7/<B> --session <B>`; the user takes the three identification shots; run `bench_session.py identify`. Record the stock and GCam versions it prints in `sessions.md`; a version different from an earlier session is written there as a deviation.
- [ ] **Step 2: B1, B2, B3 (Mac connected).** For each setup in the printed order: the user sets the light and reads the lux; run `bench_session.py mark --setup <id> --lux <reading> [--lux-dark <reading>]`; the user shoots in the printed app order; run `bench_session.py check`. Missing or refused shots are retaken now (a refused HEIF means fixing that app's setting and repeating the whole setup). After the setup the user reads the lux again: `mark --setup <id> --lux <reading> --after`; more than 10% drift: repeat the setup. In B2's WEDGE-CAL EdgeCam's RAW toggle is on, and off again afterwards.
- [ ] **Step 3: Pull B1 to B3.** After each session: `bench_session.py pull --out $EDGECAM_DATA/m7/<B> && tools/pull.sh --jobs --photos && bench_session.py contact-sheet --out $EDGECAM_DATA/m7/<B> --path $EDGECAM_DATA/m7/<B>/contact.jpg`. Look at the contact sheet: every image under the right setup and app.
- [ ] **Step 4: B4 (no Mac).** Before leaving: `start --session B4`, and the user turns on Developer -> "Thermal log". "Keep input burst" is turned on only for EdgeCam's ASTRO-CAP shot and off again before THERMAL, so that writing DNGs does not heat EdgeCam's thermal run. At the site the user follows the B4 list: identification shots, ASTRO-SKY, ASTRO-CAP, then "Next phase" and THERMAL for EdgeCam, cool down, "Next phase" and THERMAL for stock, cool down, "Next phase" and THERMAL for GCam, then "Stop". Back home: `bench_session.py identify`, `pull`, `tools/pull.sh --bursts --jobs`, `contact-sheet`, and confirm the sequence assignment on the contact sheet with the user; fix by `bench_session.py` reassignment (editing `session.json` `images[].setup` by hand is allowed and recorded in `sessions.md`).
- [ ] **Step 5: Record.** `sessions.md`: per session the date, start and end times, lux before and after per setup, versions, the GCam configuration, every retake and deviation.
- [ ] **Step 6: Commit.** `git add docs/reports/m7/sessions.md docs/reports/m7/notes.md && git commit -m "docs: M7 benchmark session records" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"`

---

### Task 16: Blind review, analysis and the M7 report

**Needs phone:** no. **Needs user:** yes (the blind review, about 120 images, and visual comments).

**Files:**
- Create: `docs/reports/m7/review.json`, `docs/reports/m7/bench.json`, `docs/reports/m7/` previews (each under 1 MB), `docs/reports/M7-report.md`

- [ ] **Step 1: Blind review.** Run: `python tools/blind_review.py prepare --sessions $EDGECAM_DATA/m7/B3 --setups GHOST-PHOTO GHOST-NIGHT KEEPER --out $EDGECAM_DATA/m7/review --seed <a number the user picks>`. Give the user the folder `$EDGECAM_DATA/m7/review/review` and the instructions in spec 7.9; the user fills `review.csv` without opening `key.json`. Then `blind_review.py collect --csv <review.csv> --key $EDGECAM_DATA/m7/review/key.json --json docs/reports/m7/review.json`.
- [ ] **Step 2: Analyse.** Run: `python tools/bench_analyse.py --sessions $EDGECAM_DATA/m7/B1 $EDGECAM_DATA/m7/B2 $EDGECAM_DATA/m7/B3 $EDGECAM_DATA/m7/B4 --jobs $EDGECAM_DATA/jobs --tuned pipeline/params/tuned/tuned_params.json --review docs/reports/m7/review.json --out $EDGECAM_DATA/m7/analysis --json docs/reports/m7/bench.json`. Expected: exit 0. Exit 3 (tuned version mismatch) stops the task: the affected session is repeated, never analysed with a different version. For every image in `notAnalysed` with a detection failure, open its preview; when the chart or ColorChecker is visible and intact, rerun with `--fiducials` or `--checker-corners` for that image; when it is not (motion blur, framing), leave it listed.
- [ ] **Step 3: Visual notes.** Copy, for C1-night, C100-2x, WINDOW and one ASTRO-SKY shot, the three apps' crops of the same region side by side (1200 px wide, JPEG quality 90) into `docs/reports/m7/`. Ask the user, for each, which looks best and why, and whether any ghost, halo, colour cast, crushed black or smear is visible; write the answers verbatim into `docs/reports/m7/notes.md`.
- [ ] **Step 4: Generate the report.** Run: `python tools/m7_report.py --bench docs/reports/m7/bench.json --tuning docs/reports/m7/tuning.json --notes docs/reports/m7/notes.md --report docs/reports/M7-report.md`. Expected: exit 0; the success criterion line, the mode table, "Where EdgeCam loses" (possibly empty, which the report then says), every metric's table. Add one closing paragraph by hand: for each loss, the dominant cause as far as the numbers show and the levers, without applying them (spec D30). Do not edit any generated number or sentence.
- [ ] **Step 5: Commit and stop.** `git add docs/reports/M7-report.md docs/reports/m7 && git commit -m "docs: M7 three-way benchmark report" -m "Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"`. Present the verdict, the losses and the previews to the user and wait for review before M8.
