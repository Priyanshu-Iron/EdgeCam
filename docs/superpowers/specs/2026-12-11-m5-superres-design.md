# M5: 2x super-resolution

**Date:** 2026-12-11
**Status:** Proposed, awaiting review
**Parent:** `2026-10-06-edgecam-architecture-design.md` (umbrella; sections 4 to 10 are binding).
**Depends on:** `2026-12-11-m2-pipeline-design.md` (alignment, merge, finish, `PipelineParams`/`ModeParams`, memory budget, Halide rules), `2026-12-11-m3-hdr-design.md` (frame roles, ZSL ring, bridge and JNI, `processing`, camera UI, the phone budget of 805,306,368 bytes), `2026-12-11-m1-calibration-design.md` section 6 (noise model), and the measured facts in `docs/reports/M0-report.md`. M2 and M3 are specified and only partly built; M5 is designed against their specifications and lists every change it needs from them in section 5.4. M5 does not depend on M4.

## 1. Goal

A super-resolution mode: one press gives a photo on a grid twice as fine as the RAW frames in each direction, built from a handheld burst by the kernel-regression merge of Wronski et al. 2019, "Handheld Multi-Frame Super-Resolution" (ACM TOG 38(4)), implemented clean-room from that paper.

1. **Pipeline**: a second merge path in `pipeline`. M2's tile alignment gives integer offsets; a Lucas-Kanade step refines them to sub-pixel flow; every Bayer sample of every frame is splatted onto the 2x RGB grid with an anisotropic Gaussian kernel shaped by the local structure tensor, weighted by a per-frame robustness from local statistics and the calibrated noise model. No demosaic step: the merge outputs RGB directly. A tiled 2x finish follows.
2. **Two outputs**: "1x" (the full field of view on the 2x grid, 8160x6112 after the crop on this phone) and "2x" (the centre half of the field of view, 4080x3056: a 2x zoom at the native pixel count).
3. **Phone**: a "SUPER RES" entry on M3's mode dial, a 1x/2x toggle, the same ZSL ring and job queue as HDR, Ultra HDR JPEG output.
4. **Measurement**: slanted-edge MTF50 and dead-leaves texture acutance, implemented in `tools/` from their published definitions, at 1x and at 2x as M7 will use them; pre-registered thresholds on synthetic bursts with known sub-pixel shifts; and one user session with a printed chart that EdgeCam itself generates.

Not in M5: a linear DNG of the super-resolved result (D10); super-resolution on the ultrawide (D23); scales other than 2; any learned model; changes to HDR's image quality; a GPU path; the three-way benchmark (M7).

## 2. Facts this design rests on

| Fact (source) | Design consequence |
|---|---|
| Main RAW16 is 4096x3072, GBRG, 10-bit (white 1023, black 64), 30 fps; full-resolution 8192x6144 RAW does not work (M0 `fullResRaw`: `does_not_work`) | Umbrella fallback applies: "super-res relies on the multi-frame merge alone". The 2x grid (8192x6144 before cropping) is built only from 4096x3072 frames |
| OIS works by default and is disabled by requesting `LENS_OPTICAL_STABILIZATION_MODE = ON`; measured RMS image shift over gyro-predicted shift 0.30 (M2 section 2, commit ea51d9d; the generated M0 table still shows the earlier "inconclusive (PC)") | Handheld bursts keep about 30% of hand motion: sub-pixel shifts between frames, which is what the merge needs. No capture request sets the OIS key. Bursts with little motion are detected (phase coverage, section 6.7) and reported, not hidden |
| RAW is denoised by the ISP; noise is correlated (M0 `rawIsClean`; M1 `noiseShape`, `spatialCorrelationFactor`) | The robustness and the kernel's detail test use the calibrated variance times the correlation factor `F`. Denoising may already have removed some aliased detail, so the real-data gain can be lower than the synthetic gain; section 11 measures it |
| Main lens 5.56 mm f/1.8, binned pixel pitch 2.0 um (umbrella section 3, advertised) | Diffraction cutoff at 550 nm is `1 / (0.55 um x 1.8)` = 1010 cycles/mm; the 1x Nyquist frequency is 250 cycles/mm, where the diffraction MTF is still 0.69 (0.39 at 500 cycles/mm, the 2x Nyquist frequency). The optics can pass detail above the 1x Nyquist frequency, so the frames alias and there is something to recover. Lens aberrations are unknown; the chart session measures the result |
| M2: integer tile alignment on the grey image (L0 tile 16, stride 8, 257x193 tiles), `Pyramid`, `AlignmentField`, `PlaneNoise`, `MemoryBudget`, Halide AOT for host and arm64 with manual schedules, no global state, `Status` codes | Coarse alignment is reused unchanged; new stages are Halide generators with manual schedules; tracked memory obeys the same budget rules |
| M3: ZSL ring of identical base frames, `FrameRole`, `shutterTimestampNs`, `applyParamsJson`, bridge with prepare/run, `processing` job queue, Ultra HDR via `Bitmap` + `Gainmap`, pool of `2 x baseFrames + 1` frame buffers (17, 427,819,008 bytes), pipeline budget 805,306,368 bytes on the phone | Super-resolution is another parameter set on the same path: no new capture session type, no new service |
| Umbrella: peak native memory under 1.5 GB; budgets for HDR and Night time, none for super-resolution; M7 benchmark "MTF50 and texture acutance at 1x and 2x" | M5 sets its own time targets (D22) and reports against them; memory is planned in section 7 and measured on the phone |
| Equipment: a printed resolution chart, used only in the acceptance session | EdgeCam generates the chart (`tools/make_sr_chart.py`); the user prints it. A tripod (M4 gear) is optional for a no-motion control |
| Python tooling has NumPy, tifffile and Pillow; no SciPy | All metrics are NumPy-only |

## 3. Decisions

Each decision: what, why, and the cost if it turns out wrong.

| # | Decision | Why | Cost if wrong |
|---|---|---|---|
| D1 | The merge is a gather over the output grid: for each 2x output pixel and each frame, the 3x3 raw neighbourhood around the pixel's position in that frame contributes, each sample to its own colour, with weight `robustness x kernel` (section 6.5) | This is the paper's kernel regression written per output pixel, so every output tile is independent: no full-size accumulators, exact tiling, deterministic | A 3x3 window truncates the widest kernels (up to 1.32 raw px along an edge). Wider windows cost 25/9 more compute; the window size is one constant in the generator |
| D2 | Two output regions on one code path: `full` (the 2x grid over the whole frame) and `centre` (the 2x grid over the centre half of the frame in each direction). The crop is the DNG default crop times 2 (`full`) or the same crop size centred in the region (`centre`) | `full` is the 50 MP "1x" photo; `centre` is the "2x zoom" photo that M7 compares at 2x, at a quarter of the cost and memory | None material: the region is a rectangle passed to the same generators |
| D3 | Coarse alignment is M2's integer tile alignment, unchanged. Refinement: per L0 tile, 3 Lucas-Kanade iterations of a translation on the grey image with M2's raised-cosine window; tiles whose structure is one-dimensional (an edge) are updated only along the gradient; flat tiles keep the integer offset; a correction above 1 grey pixel is reverted. Per-pixel flow is the bilinear interpolation of tile-centre flows | The paper uses tile alignment followed by Lucas-Kanade refinement. The one-dimensional update solves the aperture problem the right way for edges: the offset along a straight edge does not change the image | Per-tile translation cannot follow rotation or rolling shutter inside a tile; residual errors show as reduced gain, not as artefacts, because robustness rejects misaligned content |
| D4 | One kernel map, computed from the reference frame's structure tensor at each output pixel, is used for the samples of every frame. The "detail" test is noise-normalised: `m = sqrt(lambda1 / sigma_grad^2)`, with thresholds `dTh = 2` and `dTr = 6` in units of gradient noise. Kernel widths follow section 6.4 (our explicit formulas with the paper's parameter names `k_detail`, `k_denoise`, `k_stretch`, `k_shrink`) | Aligned frames show the same structure, so one map costs a ninth of the work and is less noisy than per-frame maps; noise normalisation keeps the same thresholds valid at every ISO | Where alignment fails, the reference's kernel is wrong for that frame, but robustness has already rejected those samples. Per-frame kernels can be added inside the same generator if the chart shows a need |
| D5 | Robustness per alternate frame at quad (2x2) resolution: 3x3 local means of R, G, B in the reference and in the aligned frame; `sigma_c^2 = max(local variance, calibrated variance x F)`; `R = clamp(s exp(-z^2) - t, 0, 1)` with `z^2` the largest channel ratio; `s` lowered where the local flow is inconsistent (motion prior); a 5x5 minimum filter spreads rejection. The reference has `R = 1` | The paper's construction (local statistics, noise model, motion prior, rejection spreading) with every constant written down | Over-rejection lowers the gain (visible in the reported mean robustness); under-rejection ghosts (the motion test in Task 6 and the visual review catch it) |
| D6 | Kernel weights are `exp(max(-q, -50))`, so the reference frame always contributes and every channel of every output pixel has a non-zero weight sum (any 3x3 Bayer window holds all three colours) | No hole filling, no special cases; the worst case degrades to a nearest-sample interpolation of the reference | None: `exp(-50)` is far above the float minimum, so no weight underflows |
| D7 | The super-resolved linear image is stored as IEEE half floats, RGB interleaved, DN above black (6 bytes per output pixel: 301,989,888 bytes for the full region) | Float32 would be 604 MB; uint16 would clip negative noise and bias dark areas. Half floats keep 11 bits of mantissa (0.5 DN steps near white, finer below) | If Halide's float16 storage misbehaves on a target, a uint16 encoding with an offset of 1/16 of the range replaces it in two generators and one helper; the same bytes |
| D8 | The 2x finish runs in strips of 256 output rows. Normalisation, shading, white balance, colour matrix, contrast, sharpening and quantisation are per pixel at 2x. Brightness and the local tone map are computed at half the output resolution (the sensor's own resolution) and applied as a ratio map upsampled bilinearly. Sharpening uses `sharpenSigma x 2` output pixels | The exposure fusion at 2x would need 1.07 GB of pyramids; at the sensor resolution it is M2's own computation, so super-resolved and HDR photos get the same tone. The ratio method keeps all 2x detail. Sigma times 2 keeps the same sharpening look relative to the scene | Ratio upsampling can leave faint halos at 2x scale near very high-contrast edges; visible in the review. MTF is measured on the linear output, before sharpening, so the metric is not affected |
| D9 | The Ultra HDR gain map at 2x is M3's `hl_gain_map`, run per strip on the strip's scaled luminance and 8-bit output | Same definition as HDR (M3 section 6.5) without a full-size luminance buffer | None material |
| D10 | No linear DNG in super-resolution in M5: `produceLinear` is ignored with a warning, and the RAW pill is hidden in this mode. A 16-bit linear RGB TIFF (`linear_rgb.tif`, colour-corrected, before brightness) is a debug output of both paths, used by the evaluation | A LinearRaw DNG writer is new TIFF work and a 302 MB file per photo; the evaluation needs linear data, which the TIFF gives | Users who want a super-resolved RAW wait for a later milestone; the UI shows only what works |
| D11 | A burst with a long (bracket) frame runs super-resolution on its base frames only, with a warning; super-resolution capture never brackets | Bracket fusion at 2x is new work with no measured benefit for detail | None for M5 shots; re-running HDR bursts through super-resolution loses the long frame's shadows |
| D12 | Phone memory: the pipeline budget stays M3's 805,306,368 bytes. Full region, 8 frames: tracked peak 620,756,992 bytes (the tone stage, section 7). Super-resolution frames are limited to 4 to 10 in settings (default 8) | Pool, pipeline peak and output bitmaps then total about 1.05 GB of native memory, under the umbrella's 1.5 GB with room for Halide temporaries and the runtime | More frames would help in low light; the limit is a settings clamp and the estimate shows what fits |
| D13 | Capture reuses M3's ZSL ring and metering with bracketing off and underexposure capped at 1 stop (`HdrTuning(maxUnderStops = 1.0)`), at the same exposure limits as HDR | Super-resolution needs SNR more than highlight headroom; the ring frames are consecutive handheld frames, exactly the paper's input | Bright scenes clip more highlights than in HDR mode; the photo still has M3's tone map and gain map |
| D14 | The 2x viewfinder is the preview scaled by 2 around its centre in the UI; no capture request changes | The RAW stream is never affected; zoom controls in Camera2 could change what the HAL does to RAW | The 2x preview is softer than a sensor crop would be |
| D15 | The bridge stops keeping a rotated RGBA copy: rotation happens while copying, and a new JNI call fills an Android `Bitmap` directly (`jnigraphics`), followed by `releaseFinished`. This reverses M3 D11's "no jnigraphics" | At 50 MP, M3's chain (RGBA in the job, a direct buffer, then the bitmap) holds three 199.5 MB images at once; direct filling holds one | One more native library linked (`jnigraphics`, part of the NDK); the fill is tested on the phone only (Task 15), its core (`copyRgba`) on the Mac |
| D16 | JPEG encoding keeps M3's in-memory byte array; Task 15 measures a 50 MP Ultra HDR encode on the phone. If it fails with `OutOfMemoryError`, `android:largeHeap="true"` is set and the test repeated | A 50 MP JPEG at quality 95 is about 20 to 40 MB, within a normal app heap; changing the encode path to files touches M3's EXIF and inspector code | One more fix inside Task 15 if the heap is too small |
| D17 | Resolution metric: slanted-edge MTF (the ISO 12233 e-SFR method as published: edge centroid fit, 4x oversampled edge spread function, derivative, Hamming window, DFT, derivative correction), on linear luminance; MTF50 in cycles per input pixel and in line pairs per picture height | The standard way to measure resolution, and the one M7 names; linear data keeps tone mapping and sharpening out of the comparison | Slanted-edge MTF rewards contrast at edges; the grating test (D19) and acutance cover what it misses |
| D18 | Texture metric: dead-leaves texture MTF by the direct power-spectrum method with noise subtraction (Cao, Guichard and Hornung 2010), the target spectrum as a power law whose exponent is measured from the chart's own digital file and whose level is fitted at low frequencies; acutance weighted by the CPIQ contrast sensitivity function `CSF(v) = 75 v^0.8 exp(-0.2 v) / 34.05` (v in cycles per degree) under two named viewing conditions (section 9.2) | Texture acutance is M7's second named metric; dead leaves are scale-invariant, so the same target works at 1x and 2x | Acutance numbers depend on the viewing condition; both are fixed here and never changed after seeing data |
| D19 | The baseline "1x merge plus upscale" is the M2 path run on the same burst (Wiener merge, Malvar demosaic, colour), its `linear_rgb.tif`, upscaled 2x with Pillow's bicubic filter (`a = -0.5`, pixel-centre aligned; the existing `detail.upscale2x`) | Same input frames, same calibration, same colour steps: the only difference is the merge | None: if M2's merge improves later, the baseline improves with it and the gain is re-measured |
| D20 | Thresholds are fixed before any result: synthetic T1 to T5 (section 10) and the real-data verdict rule (section 11.4). A threshold that is missed is reported as missed. The only allowed parameter change is the sweep of section 10.3, by its written rule | Honest reporting, as in M3 D10 | A threshold that turns out unreachable is reported as failed rather than lowered |
| D21 | The chart is ours: A4 landscape at 300 dpi with four fiducial squares, two 5-degree slanted-edge squares at about 4.6:1 contrast, a dead-leaves patch, two flat grey patches and a Siemens star (section 11.1). Regions of interest are found from the fiducials; if detection fails, the evaluation takes the four fiducial centres by hand (`--fiducials`) | No purchase, a known digital truth for the texture spectrum, and a layout the analysis knows exactly | A home printer limits the chart's own sharpness; both SR and baseline see the same print, and gains are ratios |
| D22 | M5's own time targets on the phone: shutter-to-saved median at most 15 s for 1x (50 MP) and 6 s for 2x; peak native memory under 1.5 GB (umbrella) | The umbrella sets no super-resolution time; a target written now keeps the report honest | A target that is missed is reported with the stage breakdown; no lever is applied inside M5 without a new measurement |
| D23 | Super-resolution runs on the camera `CameraRoles` resolves as main. In this mode the lens toggle becomes the 1x/2x toggle | The umbrella's target camera; one toggle slot | The ultrawide gets no super-resolution until a later milestone |
| D24 | "Phase coverage" is measured per burst (section 6.7) and a warning is written when its median is below 0.5 | The method needs sub-pixel motion; a tripod burst cannot be super-resolved, and saying so is part of an honest result | None: it is a measurement |

## 4. Structure

```
pipeline/                              (C++; M2 project with M3 additions)
  include/edgecam/pipeline.h           SuperResParams and sub-structs, produceLinearRgb, LinearRgbOutput, estimateSuperResStages
  include/edgecam/io.h                 writeRgbTiff16
  src/params.cpp                       superRes.* fields, "region" as a string
  src/flow.{h,cpp}                     FlowField, refineFlow, phaseCoverage
  src/superres.{h,cpp}                 SrRegionRect, superResRegion, superResMerge, robustness statistics
  src/sr_reference.{h,cpp}             kernelInverse, robustnessValue (scalar C++ references used by tests and stats)
  src/sr_finish.{h,cpp}                tone statistics at half resolution, strip output, gain map, linear RGB
  src/finish.cpp                       (M2) fuseExposures, autoGainFromY extracted; linear RGB output of the 1x path
  src/memory.cpp                       super-resolution stages
  src/pipeline.cpp, src/report.cpp     the super-resolution path and report keys
  generators/sr_common.h               shared Halide definitions: flow interpolation, quad colour, kernel, robustness
  generators/flow_refine_generator.cpp hl_flow_refine
  generators/sr_test_generators.cpp    hl_sr_kernel, hl_sr_robustness
  generators/superres_generator.cpp    hl_superres_merge
  generators/sr_finish_generators.cpp  hl_sr_linear_rgb, hl_sr_luma, hl_sr_luma_half, hl_sr_finish
  generators/tone_generators.cpp       (M2) hl_luma split out; hl_fusion_inputs takes y
  cli/main.cpp                         --superres full|centre, --linear-rgb
  jni/bridge.{h,cpp}, jni/jni_entry.cpp  copyRgba rotates while copying; releaseFinished; fillBitmap (jnigraphics)
  tests/analytic.{h,cpp}               analytic bursts with sub-pixel shifts
pipeline-jni/   PipelineJob.fillBitmap, releaseFinished
processing/     RenderedImage, ImageRenderer (BitmapRenderer), UltraHdrWriter takes a RenderedImage; the job runner runs "superres" jobs
core/sr/        CaptureMode, SrZoom, SuperResSettings(+Store), SuperResParams, SrTuning
camera/hdr/     HdrCamera.open(..., tuning), shoot(..., modeTag)
app/camera/     mode dial entry, zoom toggle, viewfinder scale, labels; Processing tab shows super-resolution fields
tools/
  edgecam_tools/sfr.py, acutance.py, sr_metrics.py, synth_sr.py, chart.py, sr_eval.py
  edgecam_tools/synth_burst.py         (M2) write_frames extracted
  make_sr_chart.py, evaluate_superres.py, m5_report.py
```

## 5. Interfaces

### 5.1 Pipeline additions (C++)

```cpp
namespace edgecam {
enum class SrRegion { kFull, kCentre };
struct SrKernelParams { double kDetail = 0.33, kDenoise = 3.0, kStretch = 4.0, kShrink = 2.0, dTh = 2.0, dTr = 6.0; };  // raw px; noise sigmas
struct SrRobustnessParams { bool enabled = true; double s = 2.0, sMotion = 1.0, t = 0.12, motionThresholdPx = 0.75; int minFilter = 5; };
struct SrRefineParams { int iterations = 3; double minEigenSnr = 4.0; double maxCorrectionPx = 1.0; };   // grey px
struct SuperResParams {
    bool enabled = false; int scale = 2; SrRegion region = SrRegion::kFull;
    SrKernelParams kernel; SrRobustnessParams robustness; SrRefineParams refine;
    double lowMotionCoverage = 0.5; int stripRows = 256;
};
// ModeParams gains: SuperResParams superRes; bool produceLinearRgb = false;
struct LinearRgbOutput { int width = 0, height = 0; std::vector<uint16_t> rgb; };   // interleaved; round(clamp(v, 0, 1) x 65535)
// PipelineOutput gains: std::optional<LinearRgbOutput> linearRgb;
struct SuperResStages { size_t merge = 0, tone = 0, output = 0; };
SuperResStages estimateSuperResStages(int width, int height, int frames, const ModeParams& params);
// estimatePeakBytes (M2 and M3 overloads) returns max(merge, tone, output) of estimateSuperResStages(w, h, base + long, params) when superRes.enabled.
}
```

`io.h`: `Status writeRgbTiff16(const std::string& path, const LinearRgbOutput& image);` (baseline little-endian TIFF, 3 x 16-bit samples, `PhotometricInterpretation` 2, one strip per 64 rows, `Software` "EdgeCam pipeline <version>").

`linearRgb` is the image after M2 finish steps 1 to 5 (normalise, shading, white balance with the clip at 1, colour matrix, negatives clamped): linear sRGB primaries, uncropped. 1x path: `W x H`. Super-resolution path: the region size. Requested by `produceLinearRgb` (default false; the CLI's `--linear-rgb`; never set by the app).

`applyParamsJson` accepts `superRes.enabled`, `superRes.scale`, `superRes.region` (`"full"` or `"centre"`, else `kInvalidInput` "unknown value for superRes.region: <v>"), every field of `kernel`, `robustness`, `refine`, `lowMotionCoverage`, `stripRows`, and `produceLinearRgb`.

`runPipeline` with `superRes.enabled` (section 6.1): `scale != 2` gives `kInvalidInput` "superRes.scale must be 2"; `stripRows` not a positive multiple of 4 gives "superRes.stripRows must be a positive multiple of 4"; `finish.sharpenSigma x 2 > 8 / 3` gives "sharpenSigma too large for super-resolution"; a long frame is excluded with the warning "long frame ignored: super-resolution uses base frames only"; `produceLinear` gives the warning "no linear DNG in super-resolution (M5)" and `linear` stays empty. Budget refusal message: "super-resolution needs <X> bytes for <N> frames; budget <B>; at most <M> frames fit", or "...; no frame count fits" when the tone or output stage alone exceeds the budget.

Report additions: `superRes` (`enabled`; when enabled: `scale`, `region`, `regionRect` `[x, y, w, h]` in output pixels, `outputWidth`, `outputHeight` (after the crop), `refine` per alternate frame `{frameIndex, twoDFraction, oneDFraction, revertedFraction, medianAbsCorrectionPx}`, `phaseCoverage` `{median, p10, tiles}` (null values with `tiles: 0` when no tile is textured), `robustness` per alternate frame `{frameIndex, mean}`), `timingsMs.flowRefine`, `srStats`, `srMerge`, `srTone`, `srOutput`. Warnings, besides those above: "super-resolution: little sub-pixel motion (median phase coverage <c>); the result is close to single-frame interpolation" when the median is below `lowMotionCoverage`; "no textured tiles to measure sub-pixel motion".

CLI: `--superres full|centre` sets `superRes.enabled` and `region`; `--linear-rgb` sets `produceLinearRgb` and writes `linear_rgb.tif`. Exit codes as M2.

### 5.2 Internal interfaces (C++)

```cpp
namespace edgecam {
// flow.h
struct FlowField { int tilesX = 0, tilesY = 0;
                   std::vector<float> flow;        // (tx, ty, 2), grey px, alt(u + flow) ~ ref(u) (M2 convention)
                   std::vector<uint8_t> cls;       // per tile: 0 flat or reverted, 1 refined along the gradient only, 2 refined in 2D
                   std::vector<uint8_t> textured; }; // per tile: 1 when the reference tile is 2D-textured (6.3 step 3), the same for every frame
struct RefineStats { double twoDFraction = 0, oneDFraction = 0, revertedFraction = 0, medianAbsCorrectionPx = 0; };
Status refineFlow(const Pyramid& ref, const Pyramid& alt, const AlignmentField& coarse, float refBlackMean, float altBlackMean,
                  const PlaneNoise& noise, const SrRefineParams& params, MemoryBudget& budget, FlowField* out, RefineStats* stats);
struct PhaseCoverage { std::optional<double> median, p10; int tiles = 0; };
PhaseCoverage phaseCoverage(const std::vector<const FlowField*>& alternates, const std::vector<uint8_t>& textured);
// superres.h
struct SrRegionRect { int x = 0, y = 0, width = 0, height = 0; };            // output pixels on the 2x grid
SrRegionRect superResRegion(int width, int height, SrRegion region);       // full: (0, 0, 2W, 2H); centre: (W/2, H/2, W, H)
struct SrCrop { int x = 0, y = 0, width = 0, height = 0; };                // inside the region
SrCrop superResCrop(const DngColorInfo& dng, int width, int height, SrRegion region);
struct SrInputs { const BurstInput* burst = nullptr; int refIndex = 0;
                  const std::vector<FlowField>* flows = nullptr;          // one per frame; the reference's is all zero
                  const PlaneNoise* noise = nullptr; };
Status superResMerge(const SrInputs& in, const SuperResParams& p, MemoryBudget& budget, Image<uint16_t>* outHalf);  // float16 bits, RGB
Status robustnessMeans(const SrInputs& in, const SuperResParams& p, MemoryBudget& budget, std::vector<double>* meanPerFrame);
// sr_reference.h
struct KernelInv { double xx = 0, xy = 0, yy = 0; double anisotropy = 1, denoise = 1; };   // Omega^-1 in raw px^-2
KernelInv kernelInverse(double txx, double txy, double tyy, double gradNoiseVar, const SrKernelParams& p);
double robustnessValue(const std::array<double, 3>& meanRef, const std::array<double, 3>& meanAlt,
                       const std::array<double, 3>& localVarRef, const std::array<double, 3>& noiseVar,
                       bool motion, const SrRobustnessParams& p);   // before the minimum filter
// sr_finish.h
Status superResFinish(Image<uint16_t>&& srHalf, const SrRegionRect& region, const SrCrop& crop, const FrameMetadata& ref,
                      const BurstInput& burst, const ColourSetup& colour, const Calibration* cal, const ShadingDecision& shading,
                      const ModeParams& params, MemoryBudget& budget, PipelineOutput* out, double* brightnessGain);
// finish.h (M2, extracted without behaviour change)
double autoGainFromY(const Image<float>& y, double maxAutoGain);
Status fuseExposures(const Image<float>& y, double gain, const FinishParams& p, MemoryBudget& budget, Image<float>* fused);
}
```

### 5.3 Kotlin

```kotlin
// core, package com.edgecam.core.sr
enum class CaptureMode { HDR, SUPER_RES }
enum class SrZoom { FULL, CROP_2X }
@Serializable data class SuperResSettings(val frames: Int = 8, val zoom: SrZoom = SrZoom.FULL)
class SuperResSettingsStore(private val dir: File) { fun load(): SuperResSettings; fun save(settings: SuperResSettings) }  // superres_settings.json; frames clamped to 4..10
object SuperResParams {
    fun paramsJson(settings: SuperResSettings, gainMapSupported: Boolean, maxBoost: Double): String
    /** Output size before rotation: FULL -> (2 cropW, 2 cropH); CROP_2X -> (cropW, cropH). */
    fun outputSize(cropWidth: Int, cropHeight: Int, zoom: SrZoom): Pair<Int, Int>
    fun planLabel(frames: Int, zoom: SrZoom, outputWidth: Int, outputHeight: Int): String   // "SR 8 · 50 MP" or "SR 8 · 2x"
}
object SrTuning { val metering = HdrTuning(maxUnderStops = 1.0) }
// camera (M3 changes)
interface HdrCamera { suspend fun open(cameraId: String, preview: Surface, settings: HdrSettings, tuning: HdrTuning = HdrTuning())
                      suspend fun shoot(deviceOrientation: Int, modeTag: String = "hdr-zsl"): Shot /* rest unchanged */ }
// pipeline-jni (M3 changes)
class PipelineJob { fun fillBitmap(bitmap: Bitmap): Boolean; fun releaseFinished() /* rest unchanged */ }
// processing (M3 changes)
interface RenderedImage { val width: Int; val height: Int; fun release() }
interface ImageRenderer { fun render(job: PreparedJob, width: Int, height: Int): RenderedImage? }   // null: the native fill failed
class BitmapRenderer : ImageRenderer                       // Bitmap.createBitmap(ARGB_8888) + PreparedJob.fillBitmap
interface PreparedJob { /* M3 */ fun fillBitmap(bitmap: Bitmap): Boolean; fun releaseFinished() }
interface UltraHdrWriter { fun encode(image: RenderedImage, gain: ByteBuffer?, gainInfo: GainMapInfo?): EncodedImage }   // replaces the RGBA-buffer form
```

`paramsJson` produces exactly `{"maxFrames":<frames>,"memoryBudgetBytes":805306368,"produceLinear":false,"bracket":{"enabled":false},"gainMap":{"enabled":<bool>,"maxBoost":<maxBoost>},"superRes":{"enabled":true,"region":"full"|"centre"}}`.

### 5.4 Changes M5 needs from M2 and M3

| Owner | Change | Reason |
|---|---|---|
| M2 (Task 10, not yet built) | `hl_fusion_inputs` takes `y` instead of `rgb`; a new `hl_luma` computes `y`; `toneAndOutput` calls `autoGainFromY` and `fuseExposures`, which become callable on their own. Outputs bit-identical | The super-resolution finish runs the same exposure fusion on a half-resolution luminance |
| M2 | `ModeParams.produceLinearRgb`, `PipelineOutput.linearRgb`, `writeRgbTiff16`, CLI `--linear-rgb`; stage B of the estimate grows by `6 W H` when requested | The baseline of the evaluation (D19) |
| M2 tools | `synth_burst.write_frames(folder, frames, ...)` extracted from `write_synthetic_burst` without behaviour change | Python synthetic bursts with sub-pixel shifts reuse the DNG and `burst.json` writer |
| M2/M3 | `estimatePeakBytes` overloads dispatch to the super-resolution stages; `applyParamsJson` gains the `superRes` fields | Section 5.1 |
| M3 bridge | `Job` no longer stores a rotated `RgbaImage`; `copyRgba` rotates while copying; new `releaseFinished(Job&)`; JNI `fillBitmap(long, Bitmap): Boolean` and `releaseFinished(long)`; `edgecam_jni` links `jnigraphics` on Android | D15 |
| M3 Kotlin | `PipelineJob.fillBitmap`, `releaseFinished`; `PreparedJob` likewise; `RenderedImage`, `ImageRenderer`; `UltraHdrWriter.encode(RenderedImage, ...)` replaces the RGBA-buffer form; the job runner renders, then releases the finished image, then encodes, for every mode | D15; HDR also saves 2 x 49.9 MB per shot |
| M3 camera | `HdrCamera.open(..., tuning)`, `shoot(..., modeTag)` | D13; the burst's `requested.extraTags.mode` says `"superres-zsl"` |
| M3 core and app | `JobRecord.mode` takes `"superres"`; the mode dial lists `SUPER_RES`; `CameraUiLogic` gains mode and zoom events | Sections 8 and 5.3 |

## 6. Algorithms

Notation: `W x H` raw size, frames `n = 0..N-1`, reference `ref`. Raw pixel `(x, y)` has CFA position `p = 2 (y mod 2) + (x mod 2)` and colour `col(p)` in `{R, G, B}`. A raw pixel covers `[x - 0.5, x + 0.5)`. Grey (M2) pixel `(u, v)` is the mean of quad `(2u, 2v)` and its centre is at raw `(2u + 0.5, 2v + 0.5)`. M2's L0 tile `(i, j)` covers grey `[8i - 8, 8i + 8)` and its centre is at grey `(8i - 0.5, 8j - 0.5)`.

### 6.1 Order (`runPipeline` with `superRes.enabled`)

1. Checks: M2 and M3 checks on base frames; section 5.1's super-resolution checks; budget against `max(estimateSuperResStages(W, H, nBase + nLong, params))` (an ignored long frame still sits in the input buffer until the frames are released).
2. Base selection (M3 6.3 step 2), hot pixels (M2 6.2), reference (M3 D8).
3. For each alternate frame: its pyramid; M2 `alignFrame` (integer field); `refineFlow` (6.3); M2 residual statistics; release the alternate pyramid.
4. Phase coverage (6.7) over the alternates' flows.
5. `robustnessMeans` (one `hl_sr_robustness` pass per alternate over the quad grid; for the report).
6. `superResMerge` (6.4 to 6.6) into the half-float region image.
7. Release the frames and the reference pyramid.
8. `superResFinish` (6.8): tone statistics, then output strips, gain map, optional linear RGB.
9. Report.

### 6.2 Coordinates

Output pixel `(x', y')` in region coordinates has global output coordinates `(X', Y') = (x' + region.x, y' + region.y)` and reference raw position `X = (X' + 0.5) / 2 - 0.5`, `Y = (Y' + 0.5) / 2 - 0.5`. Its grey position is `u = (X - 0.5) / 2`, `v = (Y - 0.5) / 2`, and its quad is `q = (floor((X + 0.5) / 2), floor((Y + 0.5) / 2))`, clamped to the grey image.

Flow at grey position `(u, v)`: `a = (u + 0.5) / 8`, `i0 = floor(a)`, `t = a - i0`, the same for `v`; bilinear interpolation of the four tile-centre flows `(i0, j0)` to `(i0 + 1, j0 + 1)`, indices clamped to the tile grid. The reference's flow is zero. Position in frame `n`: `X_n = X + 2 f_n,x(u, v)`, `Y_n = Y + 2 f_n,y(u, v)`.

### 6.3 Flow refinement (`hl_flow_refine`, `refineFlow`)

Per alternate frame, per L0 tile, on the L0 grey images (minus each frame's mean black), with the M2 window `w(t) = 0.5 - 0.5 cos(2 pi (t + 0.5) / 16)` in both directions (`sum w(t) w(s) = 64`):

1. Reference gradients `gx(u, v) = (g(u + 1, v) - g(u - 1, v)) / 2`, `gy` likewise, edges clamped. `H = sum w [gx^2, gx gy; gx gy, gy^2]`, eigenvalues `lmax >= lmin`, unit eigenvector `e1` of `lmax`.
2. Noise threshold `tau = minEigenSnr x 64 x sigma_grad^2`, with `sigma_grad^2 = F sum_p sigma_p^2(s) / 32` at `s` = the window-weighted mean of the reference tile (the variance of a central-difference gradient of the grey image, M2 section 6.4's `sigma_g^2` halved).
3. Class: `lmin >= tau` gives 2D; `lmax >= tau > lmin` gives 1D; else flat (class 0, flow stays the integer offset `o`).
4. Iterate `iterations` times from `v = o`: `e(u) = alt(u + v) - ref(u)` (alt bilinear, clamped); `b = sum w [gx e; gy e]`; 2D: `delta = -H^-1 b`; 1D: `delta = -((e1 . b) / lmax) e1`; `v = v + delta`.
5. If `max(|v - o|) > maxCorrectionPx`, revert to `o` and set class 0 (counted as reverted). `hl_flow_refine` performs one iteration for all tiles and outputs `(vx, vy, cls)`; the driver calls it `iterations` times and applies step 5.

`textured` (for 6.7) is class 2 of the reference's own structure: it depends only on the reference tile, so it is the same for every alternate before step 5.

### 6.4 Kernel (`kernelInverse`; the same expressions in `sr_common.h`)

At quad `q` of the reference: gradients of the reference grey image as in 6.3 step 1; structure tensor `T` = the 3x3 weighted mean, weights `[1 2 1] x [1 2 1] / 16`, of `[gx^2, gx gy, gy^2]`; `gradNoiseVar = F sum_p sigma_p^2(s) / 32` at `s = max(g(q) - mean black, 0)`.

- `lambda1,2 = (Txx + Tyy) / 2 +/- sqrt(((Txx - Tyy) / 2)^2 + Txy^2)`; `e1` the unit eigenvector of `lambda1` (`(1, 0)` when `Txy = 0` and `Txx >= Tyy`, `(0, 1)` when `Txy = 0` and `Txx < Tyy`); `e2` perpendicular.
- Anisotropy `A = 1 + sqrt((lambda1 - lambda2) / (lambda1 + lambda2))`, `A = 1` when `lambda1 + lambda2 = 0`.
- Detail measure `m = sqrt(lambda1 / gradNoiseVar)`; denoise weight `D = clamp((dTr - m) / (dTr - dTh), 0, 1)`.
- Detail widths (raw px): across the edge (along `e1`) `sa = kDetail / (1 + (kShrink - 1)(A - 1))`; along the edge (along `e2`) `sl = kDetail (1 + (kStretch - 1)(A - 1))`.
- Final widths: `sigma_a = (1 - D) sa + D kDetail kDenoise`, `sigma_l = (1 - D) sl + D kDetail kDenoise`.
- `Omega^-1 = e1 e1^T / sigma_a^2 + e2 e2^T / sigma_l^2`.

Worked values (defaults, `gradNoiseVar = 1`):

| Tensor `(Txx, Txy, Tyy)` | `A`, `D` | `Omega^-1 (xx, xy, yy)` |
|---|---|---|
| `(0, 0, 0)` (flat) | 1, 1 | `(1.020304, 0, 1.020304)` (`sigma = 0.99`) |
| `(10000, 0, 0)` (vertical edge) | 2, 0 | `(36.730946, 0, 0.573921)` (`sigma_a = 0.165`, `sigma_l = 1.32`) |
| `(5000, 5000, 5000)` (45-degree edge) | 2, 0 | `(18.652434, 18.078512, 18.652434)` |
| `(16, 0, 0)` (`m = 4`) | 2, 0.5 | `(2.998445, 0, 0.749611)` (`sigma_a = 0.5775`, `sigma_l = 1.155`) |

### 6.5 Robustness (`robustnessValue`; `hl_sr_robustness`; inside `hl_superres_merge`)

For alternate `n` at quad `q`:

1. Quad colour image `Q_n(a, b)`: R and B are the quad's R and B samples minus their blacks; G is the mean of its two G samples minus their blacks.
2. Aligned quad image `Q~_n(a, b) = Q_n` sampled bilinearly (edges clamped) at `(a + f_n,x(a, b), b + f_n,y(a, b))`, flow per 6.2 at grey position `(a, b)`.
3. Over the 3x3 quads centred on `q` (clamped): `muRef_c`, `varRef_c` (population variance) of `Q_ref`; `muAlt_c` of `Q~_n`.
4. `noiseVar_c = F x` the variance of one quad value at signal `max(muRef_c, 0)`: `sigma_R^2`, `(sigma_G1^2 + sigma_G2^2) / 4`, `sigma_B^2` (M2 noise model of the reference frame, dark current included).
5. `z^2 = max_c (muRef_c - muAlt_c)^2 / max(varRef_c, noiseVar_c)`.
6. Motion prior: the tile nearest `q` is `(round((a + 0.5) / 8), round((b + 0.5) / 8))`, clamped; `M` = the largest `max(|df_x|, |df_y|)` between its flow and the flows of its 8 neighbours; `motion = M > motionThresholdPx`; `s' = motion ? sMotion : s`.
7. `R0 = clamp(s' exp(-z^2) - t, 0, 1)`; `R_n(q)` = the minimum of `R0` over the `minFilter x minFilter` quads centred on `q` (clamped).
8. `robustness.enabled == false` gives `R = 1`. The reference has `R = 1` always.

Worked values (defaults, all variances 1 unless stated): identical means give 1; a difference of 1 in one channel gives `2 e^-1 - 0.12 = 0.615759`, with `motion` `0.247879`; a difference of 3 gives 0; a difference of 2 with local variance 4 gives 0.615759.

### 6.6 Accumulation (`hl_superres_merge`)

For output pixel `(x', y')` (6.2), each frame `n` with its `X_n, Y_n`: nearest raw pixel `(x0, y0) = (floor(X_n + 0.5), floor(Y_n + 0.5))`; samples `(xs, ys) = (clamp(x0 + i, 0, W - 1), clamp(y0 + j, 0, H - 1))` for `i, j` in `{-1, 0, 1}`; displacement `d = (xs - X_n, ys - Y_n)`; value `I_n(xs, ys) - black_n,p`; weight `R_n(q) exp(max(-0.5 d^T Omega^-1(q) d, -50))`. Output channel `c`: `sum(weight x value) / sum(weight)` over the samples of colour `c` from all frames; written as a half float, DN above black.

Schedule: output tiles of 128x128 pixels, parallel over tile rows, vectorised along x at the target's natural width; the kernel map and each frame's robustness are computed per tile (with their halos) and never for the whole image; the frame and 3x3 loops are fully unrolled reductions in a fixed order (bit-identical output for any tiling, so the `centre` region equals the same pixels of the `full` region).

Cost: `full` region, 8 frames: 50,331,648 output pixels x 8 frames x 9 samples = 3.62 G sample evaluations.

### 6.7 Phase coverage

Per textured tile (6.3), the set of bins `(floor(2 frac(2 v_x + 0.25)), floor(2 frac(2 v_y + 0.25)))` (bins centred on raw phases 0 and 0.5, so estimation noise around a whole-pixel shift does not split a bin) over the reference (`v = 0`, bin `(0, 0)`) and every alternate's final flow `v` (grey px; `2 v` is raw px); coverage = number of distinct bins / 4. Report median and 10th percentile (nearest rank) over textured tiles. One frame gives 0.25; four frames at raw shifts (0, 0), (0.5, 0), (0, 0.5), (0.5, 0.5) give 1.0.

### 6.8 Finish at 2x (`superResFinish`)

Region `R = (rx, ry, Rw, Rh)`, crop `C` inside it, colour per M2 D10, shading per M1 6.4.

**Per-pixel linear steps** (`hl_sr_linear_rgb`; the same expressions inline in `hl_sr_luma`, `hl_sr_luma_half` and `hl_sr_finish`): `x = value / (white - mean black)`; shading when applied: R and B multiplied by their CFA position's gain and G by the mean of the two G positions' gains, each `^shadingStrength`, bilinear on the grid at plane coordinates `(X / 2, Y / 2)`; white balance per colour from M2's per-position gains, then each value clamped to at most 1; colour matrix; negatives clamped to 0.

**Tone statistics** (stage "tone"): `Y1` at half the region size, the 2x2 box mean of `Y = 0.2126 R + 0.7152 G + 0.0722 B` (`hl_sr_luma_half`, by strips); `gain = brightness` if given, else `autoGainFromY(Y1, maxAutoGain)`; `F1 = fuseExposures(Y1, gain, finish)`; then in place `Y1 := srgb_inverse(F1) / max(gain Y1, 1e-6)` (the ratio `r1`, M2 6.6 step 7); `F1` and the fusion buffers are released.

**Output strips** (stage "output"), for each strip of `stripRows` rows of the crop:

1. `hl_sr_finish`: per pixel, linear RGB, `r` = `r1` bilinear at half-region position `((x_r + 0.5) / 2 - 0.5, (y_r + 0.5) / 2 - 0.5)` (region-local `x_r`, clamped), `RGB = clamp(RGB gain r, 0, 1)`; M2 6.6 steps 8 to 10 with the sharpening kernel's sigma `2 x sharpenSigma` output pixels (radius `ceil(3 sigma)`, at most 8); rows outside the strip are read from the region image (Halide bounds), so strips join without seams.
2. If the gain map is enabled: `hl_sr_luma` gives `gain x Y` for the strip, and M3's `hl_gain_map` writes the strip's `stripRows / 4` rows of the gain map.
3. If `produceLinearRgb`: `hl_sr_linear_rgb` for the strip's region rows into `linearRgb` (uncropped region, all rows, in a separate pass over strips).

Outputs: `finished` (crop size), `gainMap` (`ceil(Cw / 4) x ceil(Ch / 4)`), `linearRgb` (region size). Main camera: full region 8192x6144, crop (16, 16, 8160, 6112), gain map 2040x1528; centre region at output (2048, 1536) of size 4096x3072, crop (8, 8, 4080, 3056), gain map 1020x764.

## 7. Memory

`P = W H` (12,582,912), `Q = Rw Rh` (region pixels), `T` = L0 tiles (257 x 193 = 49,601), `N` frames.

| Stage | Live tracked buffers | Full, N = 8 | Centre, N = 8 |
|---|---|---|---|
| merge | frames `2 N P`; reference and one alternate pyramid (M2's term, 15,937,536); per frame `17 T` (M2's offsets and distances 8, flow 8, class 1); robustness statistics map `P`; region image `6 Q` | 538,582,664 | 312,090,248 |
| tone | region image `6 Q`; `Y1`/`r1` `Q`; M2's fusion term at `Q / 4` pixels (`16 (Q / 4) x 4/3`) | 620,756,992 | 155,189,248 |
| output | region image `6 Q`; `r1` `Q`; 8-bit output `3 Cw Ch`; gain map `ceil(Cw / 4) ceil(Ch / 4)`; luminance strip `4 Cw stripRows`; plus `6 Q` with `produceLinearRgb` | 513,416,256 | 130,443,024 |
| Peak | | 620,756,992 | 312,090,248 |

`merge(N) = 26,009,041 N + 330,510,336` for the full region. Under the phone budget (805,306,368) the full region fits up to 18 frames; settings allow 10 (D12). Halide temporaries are per tile or per strip (at most about 2 MB per thread for the merge and 9 MB per strip for the finish) and fall inside the margin of M2 D13.

Phone, full region, 8 frames (planned; measured in Task 15):

| Holder | Bytes |
|---|---|
| Frame pool (M3 D7, 17 buffers) | 427,819,008 |
| Pipeline tracked peak (tone stage) | 620,756,992 |
| Sum during the pipeline | 1,048,576,000 |
| After the pipeline: pool, finished 8-bit (149,621,760), gain map (3,117,120), `Bitmap` (199,495,680) | 780,053,568 |
| M3's chain at 50 MP without D15 (extra RGBA in the job and a direct buffer) | +398,991,360 |

Plus code, Halide temporaries and the Java heap (the 50 MP JPEG, D16): unmeasured until Task 15, expected under 0.3 GB, which keeps the total under 1.5 GB.

## 8. Capture and UI

- **Mode**: `CaptureMode.SUPER_RES` on the mode dial as "SUPER RES", after HDR (and after Night if M4 has added it). Switching mode closes and reopens the ZSL session with that mode's settings, as M3 does for the lens.
- **Session**: `ZslHdrCamera.open(main, preview, HdrSettings(baseFrames = sr.frames, bracket = false, keepRaw = false, keepInputBurst, hotPath, maxBoost from the HDR settings), SrTuning.metering)`. Pool `2 x frames + 1`. The shot: `shoot(orientation, modeTag = "superres-zsl")`; no long frame is requested.
- **Job**: `JobRecord(mode = "superres", paramsJson = SuperResParams.paramsJson(...))`; the same queue, runner, calibration rule (M3 D19), retry on `kBudgetExceeded` (M3 D20) and Ultra HDR output.
- **Controls in SUPER RES**: the lens toggle shows "1x" / "2x" (`SrZoom`); the RAW pill is hidden; the plan label reads "SR 8 · 50 MP" (megapixels rounded from the output size computed from the RAW size and crop) or "SR 8 · 2x"; with "2x" the viewfinder is scaled by 2 about its centre (D14). Content descriptions: "Take super-resolution photo", "Zoom 1x, 50 megapixels" / "Zoom 2x".
- **Developer**: the Processing tab lists the job mode and, for super-resolution jobs, region, output size and median phase coverage; a "Super-res frames" setting (4 to 10).

## 9. Metrics (`tools/edgecam_tools/sfr.py`, `acutance.py`, `sr_metrics.py`)

All on linear luminance `Y = 0.2126 R + 0.7152 G + 0.0722 B` of `linear_rgb.tif` (or, for JPEGs, of the sRGB values after the inverse sRGB curve).

### 9.1 Slanted-edge MTF

For a region containing one edge between 1 and 20 degrees from vertical (a near-horizontal edge is transposed first):

1. Per row, derivative `[-0.5, 0, 0.5]`; centroid of `|d|`; least-squares line `x = m r + c`. Second pass: the derivative multiplied by a Hamming window as wide as the region and centred on the first line; centroids and line again. Angle outside 1 to 20 degrees: error.
2. Every pixel's perpendicular distance to the line, `(x - (m r + c)) cos(atan m)`, binned at 1/4 pixel; bin means form the edge spread function; empty bins are filled by linear interpolation; the range is `+/- (region width / 2 - 2) cos(atan m)`.
3. Line spread function: `[-0.5, 0, 0.5]` derivative over bins; Hamming window as long as the LSF, centred on its centroid.
4. `MTF(f) = |DFT(LSF)| / |DFT(LSF)(0)|`, `f = k / (L / 4)` cycles per pixel, divided by the derivative correction `sinc(2 f / 4)` (normalised sinc; the correction is capped at 10); kept up to 1 cycle per pixel.
5. MTF50: the first frequency where MTF drops below 0.5, linearly interpolated; `None` ("above 1") if it does not within range.

Units: on a 2x grid, cycles per output pixel x 2 = cycles per input pixel. Line pairs per picture height = cycles per pixel x image height in pixels.

### 9.2 Texture MTF and acutance

1. Patch: a square of side `L` of `Y`; flat patch: an `L x L` square of a uniform grey area of the same image. Each minus its mean, times a 2D Hann window; `PSD = |FFT|^2 / sum(window^2)`; radial means in bins of width `1 / L` cycles per pixel from `1 / L` to 0.5.
2. Target spectrum `S(f) = C f^-beta`: `beta` from the target's digital rendering (the chart's or the synthetic scene's, stored in the layout file); `C` by least squares of `log(PSD_img - PSD_noise) - (-beta log f)` over bins in `[2 / L_in, 0.04]` cycles per input pixel (`L_in = L / scale`).
3. `MTF_tex(f) = sqrt(max(PSD_img - PSD_noise, 0) / S(f))`.
4. Acutance `= sum MTF_tex(f) CSF(f ppd) / sum CSF(f ppd)` over the bins, `CSF(v) = 75 v^0.8 exp(-0.2 v) / 34.05`.
5. Viewing conditions: **100% view** (for 2x comparisons on the same pixel grid): 0.254 mm pixels seen from 600 mm, `ppd = 1 / atan(0.254 / 600)` in degrees = 41.23. **Print** (for 1x comparisons of different pixel counts): picture height 200 mm seen from 400 mm, `ppd = image height in pixels / 28.07`.

### 9.3 Grating ratio and noise

- `A(f)`: mean over rows of `|sum_x w(x) v(x) exp(-2 pi i f x)| x 2 / sum w`, `v` the row minus its mean, `w` a Hann window. `ratio = A(f_true) / (A(f_true) + A(f_alias))`.
- Noise: the standard deviation of `Y` over a flat region after a 2x2 box downsample on 2x grids (so 1x and 2x images are compared at the same scale).

### 9.4 Baseline

`pipeline-cli <burst> --linear-rgb` (super-resolution off) gives the 1x `linear_rgb.tif`; for 2x comparisons its centre region (raw `[W/4, 3W/4) x [H/4, 3H/4)`) or its whole frame is upscaled with `detail.upscale2x`, whose pixel-centre convention matches section 6.2.

## 10. Synthetic acceptance

### 10.1 Bursts (`synth_sr.py`)

A grey scene rendered once on a canvas 8 times finer than the raw grid, blurred by a Gaussian of `opticalSigma = 0.3` raw px (FFT), then for each frame shifted by `8 s` canvas pixels (`frame(x) = scene(x - s)`, `s` a multiple of 1/8 raw px), averaged over 8x8 canvas blocks (the pixel aperture), mosaiced GBRG with colour gains (R 0.8, G 1.0, B 0.6) and `neutralPoint` (0.8, 1.0, 0.6), identity `colorTransform`, scaled to DN with black 64 and white 1023, noise of variance `a s + b`, and written with `synth_burst.write_frames` plus a matching calibration. Size 512x384. Layout in raw px (written to `layout.json`):

| Element | Where | Content |
|---|---|---|
| Background | everywhere else | mean 0.4 plus 40 sinusoids, frequencies uniform in the disc of radius 0.12 cycles/px, each of amplitude `0.08 / sqrt(40)`, random phases (seed 7) |
| Slanted square | 120 px side, centre (128, 128), rotated 5 degrees | 0.12 inside, 0.55 surround of 160 px (4.6:1) |
| Grating | x 288 to 416, y 64 to 160 | `0.4 + 0.25 sin(2 pi 0.6 x)` plus the background at a quarter amplitude |
| Dead leaves | x 40 to 200, y 200 to 360 | disks, radii 0.5 to 40 px with density `r^-3`, values uniform in 0.1 to 0.7 (seed 5) |
| Flat | x 300 to 364, y 260 to 324 | 0.4 |

Default burst: 8 frames, frame 0 at (0, 0), the others uniform in `[0, 2)` raw px per axis in 1/8 steps (seed 11), `a = 0.1`, `b = 1`. Control burst: the same with all shifts zero.

### 10.2 Thresholds (pre-registered, D20)

| # | Test | Pass |
|---|---|---|
| T1 | MTF50 of SR (full region) against the whole baseline upscaled 2x, mean of the square's near-vertical and near-horizontal edges, cycles per input pixel | `SR / baseline >= 1.15` |
| T2 | Grating ratio at `f_true = 0.3`, `f_alias = 0.2` cycles per output pixel (0.6 and 0.4 per raw px), green channel | SR `>= 0.6` and baseline `<= 0.35` |
| T3 | Dead-leaves acutance, 100% view, on the 2x grid | `SR - baseline >= 0.02` |
| T4 | Flat-patch noise (9.3) | `SR <= 1.5 x baseline` |
| T5 | Control burst (no motion): grating ratio of SR | `<= 0.35` (no detail is invented without motion) |

Every value, the 1x figures (MTF50 in line pairs per picture height: SR full against the 1x baseline without upscaling; acutance under the print condition) and the host wall time go to `docs/reports/m5/synthetic.json` and `synthetic.md`.

### 10.3 The one allowed sweep

If T1 to T5 do not all pass with the defaults: run `evaluate_superres.py --sweep` over `kDetail` in {0.25, 0.33, 0.5}, `kDenoise` in {2, 3, 4}, `kStretch` in {2, 4}. Choose the combination with the largest T1 ratio among those passing T2 to T5; ties go to the earlier in that listing order. It becomes the default in code and in this spec, and the report lists the whole sweep. If no combination passes, the synthetic verdict is "fail", nothing is changed, and work stops for review.

## 11. Chart and real-data evaluation

### 11.1 Chart (`make_sr_chart.py`)

A4 landscape (297 x 210 mm), 300 dpi (3508 x 2480 pixels), written as `chart.png`, `chart.pdf` and `chart_layout.json` (positions in mm, the dead-leaves `beta`).

| Element | Position (mm, centre) | Content |
|---|---|---|
| Fiducials | (12, 12), (285, 12), (12, 198), (285, 198) | black squares, 12 mm |
| Slanted squares | (62, 62) and (62, 148) | 50 mm square at sRGB 100, rotated 5 degrees, on an 80 mm surround at sRGB 200 |
| Dead leaves | (172, 105) | 100 x 100 mm, radii 0.2 to 25 mm with density `r^-3`, sRGB values uniform in 50 to 210 (seed 5) |
| Flat patches | (257, 40) and (257, 170) | 30 mm squares at sRGB 130 |
| Siemens star | (257, 105) | 60 mm, 72 spokes (visual only) |
| Label | bottom centre | "EdgeCam SR chart v1 - print at 100% on A4" |

Regions (chart mm): for each square, four edge regions centred on the rotated edge midpoints, 16 x 30 mm across near-vertical edges and 30 x 16 mm across near-horizontal ones; the dead-leaves region is its central 80 x 80 mm; flat regions are the central 20 x 20 mm of each patch.

### 11.2 Locating the chart

On the 1x baseline's luminance, downsampled 4x by box means: dark pixels `Y < 0.4 x p90(Y)`, 4-connected components; candidates are components of at least 20 pixels whose bounding box has aspect 0.7 to 1.4 and fill ratio at least 0.75; among the 12 largest, the set of four whose centres best fit a rectangle of aspect 273:186 (within 10%) with areas within a factor of 2 of their median. An affine map from chart mm to image pixels is fitted to the four centres by least squares. Failure gives "fiducials not found; pass --fiducials x1,y1,...". Regions map to every output by the 6.2 relation (`X' = 2X + 0.5` minus the region origin).

### 11.3 Session

Section 15. Each super-resolution shot keeps its input burst (developer "Keep input burst" on), so the PC runs baseline, SR full and SR centre on exactly the same frames (D19).

### 11.4 Verdict rule (pre-registered)

Per handheld burst: `G2` = median over the 8 edge regions of MTF50 (SR centre) / MTF50 (baseline centre crop upscaled 2x); `dA2` = acutance (100% view) SR minus baseline; `G1` = MTF50 in line pairs per picture height, SR full over baseline at 1x; `dA1` likewise under the print condition; noise ratio; phase coverage.

- **works**: median `G2 >= 1.10` over the handheld bursts and median `dA2 >= 0`.
- **marginal**: median `G2` in `[1.03, 1.10)`, or `G2 >= 1.10` with median `dA2 < 0`.
- **does not work**: median `G2 < 1.03`.
- Fewer than 4 handheld bursts analysed: **inconclusive**.

The same rule is reported for `G1` as a second line. Tripod bursts are a control, reported separately, never in the verdict. On-phone JPEGs (SR mode against HDR mode, different shots) are measured and reported as information only; the three-way comparison is M7's.

## 12. Budgets

| Budget | Measured | Rule |
|---|---|---|
| 1x (50 MP) result, D22 | Shutter-to-saved over the session's 1x shots | Median at most 15 s: met / missed by X / not measured |
| 2x result, D22 | Same, 2x shots | Median at most 6 s |
| Peak native memory (umbrella) | `peakRssBytes` (M3, `VmHWM`) per job | Maximum under 1.5e9 bytes |
| Viewfinder 30 fps (umbrella) | `ringFps` | Median at least 29.5 |

## 13. Failure handling

| Failure | Behaviour |
|---|---|
| `superRes.scale` other than 2, bad `stripRows`, sharpening too wide | `kInvalidInput` with section 5.1's message |
| Long frame in a super-resolution run | Excluded; warning |
| `produceLinear` with super-resolution | Ignored; warning; no DNG |
| Budget exceeded | `kBudgetExceeded` before any work, section 5.1's message; the app retries once with the reported frame count (M3 D20) |
| Little sub-pixel motion | Runs; warning; the report and the Processing tab show the coverage |
| No textured tile | Runs; coverage null; warning |
| Flow refinement diverges in a tile | That tile keeps the integer offset (counted as reverted) |
| `fillBitmap` fails (format or size mismatch) | Job `failed` "could not fill the output image" |
| 50 MP Ultra HDR encode fails or is not Ultra HDR | M3's SDR fallback, recorded |
| Fiducials not found in evaluation | The burst is listed as "not analysed: fiducials not found" unless `--fiducials` is given; never guessed |

## 14. Testing

| Level | Covers | Where |
|---|---|---|
| Host C++ (`ctest -L unit`) | Params and checks; RGB TIFF round trip; 1x linear RGB; stage estimates; flow refinement on analytic shifts (2D, 1D, flat, reverted); phase coverage; kernel and robustness generators against the C++ references and the worked values; merge: constant scene, coordinate convention, flow sign, noise reduction, motion rejection, grating beyond Nyquist with injected flows, region equality, determinism; finish: strips seamless, sizes, tone equals M2 on a constant scene, gain map size; end to end: grating test with real alignment against the 1x baseline, report keys and warnings, budget refusal; M2 finish bit-identical after the tone split; bridge `copyRgba` rotation and `releaseFinished` | Mac |
| Python | SFR against analytic Gaussian edges; texture MTF and acutance against synthetic dead leaves; grating ratio; synthetic bursts; chart rendering, fiducial detection on a warped render, region mapping; T1 to T5 through the CLI; report rendering and verdict rules | Mac |
| JVM | Settings, params JSON, output size and labels; camera UI logic for the mode and zoom; job runner order with fakes (render, release, encode) | Mac |
| Instrumented | 50 MP super-resolution of a synthetic 8-frame burst through JNI with `fillBitmap` and Ultra HDR encode (time, `VmHWM`); a ZSL super-resolution shot (8 base frames, no long frame, mode tag) | Phone (Task 15) |
| Session | Chart shots, timing, memory, visual review | Phone and user (Task 16) |

## 15. What the user does

Only in Task 16, with the phone on USB. Equipment: the printed chart; the M4 tripod if at hand (optional).

1. Print `docs/reports/m5/chart.pdf` on A4 at 100% scale ("actual size", no fit-to-page), best quality, matte paper if possible. Tape it flat on a wall at chest height.
2. Light it evenly: daylight from a side window or two lamps at about 45 degrees on either side; no glare spot on the chart.
3. In the app: SUPER RES mode, Developer -> Processing -> "Keep input burst" on.
4. Stand about 60 cm away, square to the chart, so the chart spans about a third of the screen width at 1x. Handheld, as for a normal photo: 6 shots at 1x and 6 at 2x, waiting for the thumbnail between shots. If the tripod is at hand: 2 shots at 2x on the tripod. Switch to HDR and take 3 shots from the same place.
5. Look at one 2x result and one HDR result in Google Photos, zoomed to the Siemens star, and say which shows finer detail and whether either shows coloured moire, zipper edges, ghosts or halos.

## 16. Acceptance

M5 is done when:

1. All host C++ tests (`host` and `host-debug`), JVM tests and Python tests pass; the `android-arm64` preset builds; the APK contains `libedgecam_jni.so` linked against `libjnigraphics.so`.
2. `docs/reports/m5/synthetic.md` shows T1 to T5 with verdicts (section 10).
3. Task 15's instrumented tests pass on the phone, or each failure is recorded with its measured value.
4. `docs/reports/M5-report.md` exists, generated by `tools/m5_report.py`: synthetic results, the real-chart verdict by section 11.4 with every burst's numbers, the tripod control, the on-phone JPEG comparison, budgets per section 12 with verdicts, the instrumented results and the user's visual notes verbatim.

Work then stops for review before M6.

## 17. Risks

- **ISP denoising removes aliasing.** The RAW is already denoised (M0). If the denoiser smooths the frequencies above 1x Nyquist, the real gain is small; the chart measures it and the report says so.
- **Little motion with OIS.** OIS removes about 70% of hand motion; residual motion is usually still above a pixel over 8 frames at 33 ms, but a very steady hand or a tripod gives low coverage. Measured per burst.
- **Rolling shutter and rotation.** Per-tile translation is a local approximation; large hand rotation lowers robustness near the frame edges. Reported per frame as mean robustness.
- **Compute time on the phone.** 3.6 G sample evaluations plus a 50 MP finish and JPEG encode; the 15 s target may be missed. The 2x mode is a quarter of the work.
- **Memory at 50 MP.** Planned at about 1.05 GB native plus unmeasured runtime overhead; Task 15 measures `VmHWM` before the user session.
- **Highlights.** Clipped samples mix with unclipped ones from other frames; M2's clip at 1 after white balance keeps them neutral, but edges of clipped regions may lose detail.
- **Home-printed chart.** Print sharpness and paper texture limit absolute MTF; the verdict uses ratios on the same print and burst.
