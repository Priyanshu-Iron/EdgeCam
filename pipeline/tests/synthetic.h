#pragma once

// Synthetic bursts for tests: a periodic band-limited random scene, mosaiced, shifted per frame, with noise
// variance a * s + b (s = clean signal in DN above black). Colour gains: R 1.0, G 0.8, B 0.6 applied to the scene;
// the frames' neutral is the matching (1.25, 1, 0.75), so white balance (gain_c = neutral_G / neutral_c) makes it grey.

#include <array>
#include <cstdint>
#include <optional>
#include <string>
#include <vector>

#include "edgecam/pipeline.h"

namespace edgecam::testing {

/** A region that, in frames 1 and up, shows the scene displaced by shiftRaw (relative to that frame's global shift)
 *  and scaled by brightness. Frame 0 is never modified. */
struct MovingRegion { int x0, y0, width, height; std::array<int, 2> shiftRaw; double brightness; };

struct SyntheticSpec {
    int width = 256, height = 192, frames = 8; Cfa cfa = Cfa::kGBRG;
    std::vector<std::array<int, 2>> shiftsRaw;     // per frame; empty = all zero; frame(x, y) = scene(x - sx, y - sy)
    double a = 0.5, b = 4.0, meanDn = 200.0;       // noise variance a*s + b, DN above black 64, white 1023
    std::array<double, 8> noiseShape{1, 1, 1, 1, 1, 1, 1, 1};   // written into the calibration
    bool noise = true; uint32_t seed = 1; int iso = 1600; int64_t exposureNs = 10'000'000;
    std::optional<MovingRegion> moving; bool colorTransform = true;
    /** false: the smooth scene (40 waves, at most 12 cycles across the frame). true: a textured scene for alignment
     *  tests, 120 waves with |f| log-uniform from 1 to min(width, height) / 6 cycles (wavelengths down to 6 raw
     *  pixels), amplitude 1 / sqrt(|f|), scaled to a standard deviation of 0.4 meanDn. Both are periodic on the frame. */
    bool textured = false;
    /** true: a flat scene, meanDn everywhere before the colour gains (overrides textured); for noise and clipping tests
     *  (M3 bracket fusion). */
    bool flat = false;
    /** M4: every frame's fNumber; writeSyntheticFolder writes it as the DNGs' FNumber (33437). Empty: none. */
    std::optional<double> fNumber;
};

struct SyntheticBurst { BurstInput input; std::vector<float> cleanReference; };   // clean frame 0, DN above black

SyntheticBurst makeSyntheticBurst(const SyntheticSpec& spec);
Status writeSyntheticFolder(const SyntheticBurst& burst, const std::string& folder);   // burst.json + frame_NN.dng
/** Writes <storeRoot>/0/calibration.json (M1 format, one ISO entry, hot pixels and shading skipped); returns that camera folder. */
std::string writeSyntheticCalibration(const SyntheticSpec& spec, const std::string& storeRoot);
/** A fresh empty directory under the system temp dir (removed first if present). */
std::string makeTempDir(const std::string& name);

/** The long frame of a bracket (M3): the scene at ratio times the base exposure. */
struct LongFrameSpec {
    double ratio = 4.0;
    std::array<int, 2> shiftRaw{0, 0};       // long(x, y) = scene(x - sx, y - sy)
    uint32_t seed = 99;                       // noise seed
    std::optional<MovingRegion> moving;       // as MovingRegion, relative to shiftRaw
};

/** Renders the same clean scene as spec at exposure x ratio (clipped at white, noise a*s+b at the long signal),
 *  appends it to burst.input as the last frame with role kLong, exposureNs x ratio, timestamp after the last frame.
 *  writeSyntheticFolder writes it with "bracketRole": "long". */
void appendLongFrame(SyntheticBurst& burst, const SyntheticSpec& spec, const LongFrameSpec& longSpec);

/** M4: replaces frame n's raw values by the mean of the k same-colour values at x + 2j, j = -(k-1)/2..(k-1)/2 (k odd;
 *  x + 2j clamped to the row's first or last value of the same colour), rounded to the nearest integer. */
void blurFrameHorizontally(SyntheticBurst& burst, int frame, int k);

/** The whole file as bytes; empty if it cannot be read. */
std::string readFile(const std::string& path);

}  // namespace edgecam::testing
