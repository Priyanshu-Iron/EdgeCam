#include "merge.h"

#include <HalideBuffer.h>

#include <algorithm>
#include <cmath>
#include <string>

#include "hl_merge.h"

namespace edgecam {

namespace {

Status invalid(const std::string& message) { return {StatusCode::kInvalidInput, "mergeFrames: " + message}; }

}  // namespace

Status mergeFrames(const BurstInput& burst, const std::vector<AlignmentField>& fields, int refIndex,
                   const PlaneNoise& noise, const MergeParams& params, const std::vector<float>& frameWeights,
                   Image<float>* out) {
    if (out == nullptr) return invalid("no output image");
    const int w = burst.width, h = burst.height;
    if (w < 2 || h < 2 || w % 2 != 0 || h % 2 != 0)
        return invalid("frame size " + std::to_string(w) + "x" + std::to_string(h) + " must be even and at least 2x2");
    const int frameCount = int(burst.frames.size());
    if (frameCount < 1) return invalid("no frames");
    const size_t frameSize = size_t(w) * size_t(h);
    if (burst.pixels.size() != frameSize * size_t(frameCount))
        return invalid("pixel count " + std::to_string(burst.pixels.size()) + " is not " + std::to_string(frameCount) +
                       " frames of " + std::to_string(w) + "x" + std::to_string(h));
    if (refIndex < 0 || refIndex >= frameCount)
        return invalid("reference index " + std::to_string(refIndex) + " is outside the " + std::to_string(frameCount) + " frames");
    if (int(fields.size()) != frameCount)
        return invalid(std::to_string(fields.size()) + " alignment fields for " + std::to_string(frameCount) + " frames");
    const int tilesX = fields[0].tilesX, tilesY = fields[0].tilesY;
    if (tilesX < 1 || tilesY < 1) return invalid("empty alignment field grid");
    const size_t plane = size_t(tilesX) * size_t(tilesY);
    for (size_t n = 0; n < fields.size(); ++n) {
        const AlignmentField& f = fields[n];
        if (f.tilesX != tilesX || f.tilesY != tilesY || f.offsets.size() != 2 * plane)
            return invalid("alignment field " + std::to_string(n) + " does not match the grid " + std::to_string(tilesX) + "x" +
                           std::to_string(tilesY));
    }
    const double c = params.temporalStrength, ks = params.spatialStrength;
    if (!std::isfinite(c) || c < 0) return invalid("temporalStrength " + std::to_string(c) + " must be finite and >= 0");
    if (!std::isfinite(ks) || ks < 0) return invalid("spatialStrength " + std::to_string(ks) + " must be finite and >= 0");
    if (int(frameWeights.size()) != frameCount)
        return invalid(std::to_string(frameWeights.size()) + " frameWeights for " + std::to_string(frameCount) + " frames");
    for (size_t n = 0; n < frameWeights.size(); ++n)
        if (!std::isfinite(frameWeights[n]) || frameWeights[n] < 0)
            return invalid("frameWeights[" + std::to_string(n) + "] " + std::to_string(frameWeights[n]) +
                           " must be finite and >= 0");
    if (out->width() != w || out->height() != h || out->channels() != 1)
        return invalid("output image is " + std::to_string(out->width()) + "x" + std::to_string(out->height()) + "x" +
                       std::to_string(out->channels()) + ", expected " + std::to_string(w) + "x" + std::to_string(h) + "x1");

    // Offsets of every frame in one (tx, ty, 2, n) buffer: 4 bytes per tile and frame, a copy of the fields' records.
    Halide::Runtime::Buffer<int16_t> offsets(tilesX, tilesY, 2, frameCount);
    for (int n = 0; n < frameCount; ++n)
        std::copy(fields[size_t(n)].offsets.begin(), fields[size_t(n)].offsets.end(), &offsets(0, 0, 0, n));
    Halide::Runtime::Buffer<float> black(4, frameCount);
    for (int n = 0; n < frameCount; ++n)
        for (int p = 0; p < 4; ++p) black(p, n) = burst.frames[size_t(n)].blackLevel[size_t(p)];
    Halide::Runtime::Buffer<float> noiseBuf(8), shapeBuf(8);
    for (int p = 0; p < 4; ++p) {
        noiseBuf(p) = float(noise.a[size_t(p)]);
        noiseBuf(4 + p) = float(noise.b[size_t(p)] + noise.dark[size_t(p)]);
    }
    for (int j = 0; j < 8; ++j) shapeBuf(j) = float(noise.shape[size_t(j)]);
    // c_n = temporalStrength x w_n (M4 spec 6.5); w_n = 1 gives float(c), the M2 scalar, exactly.
    Halide::Runtime::Buffer<float> strength(frameCount);
    for (int n = 0; n < frameCount; ++n) {
        strength(n) = float(c * double(frameWeights[size_t(n)]));
        if (!std::isfinite(strength(n)))
            return invalid("temporalStrength x frameWeights[" + std::to_string(n) + "] is not a finite float");
    }

    // The generated function only reads the frames; the const_cast is confined to this view.
    Halide::Runtime::Buffer<uint16_t> frames(const_cast<uint16_t*>(burst.pixels.data()), w, h, frameCount);
    Halide::Runtime::Buffer<float> merged = out->buffer();
    const int err = hl_merge(frames, offsets, black, noiseBuf, shapeBuf, refIndex, frameCount, strength, float(ks), merged);
    if (err != 0) return {StatusCode::kInternal, "hl_merge failed (" + std::to_string(err) + ")"};
    return {};
}

}  // namespace edgecam
