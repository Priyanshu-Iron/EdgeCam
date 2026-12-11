#include "gain_map.h"

#include <HalideBuffer.h>

#include <cmath>
#include <cstdint>
#include <string>
#include <utility>
#include <vector>

#include "hl_gain_map.h"

namespace edgecam {

namespace {

Status invalid(const std::string& message) { return {StatusCode::kInvalidInput, "computeGainMap: " + message}; }

}  // namespace

Status computeGainMap(const Image<float>& y, double gain, int cropX, int cropY, const FinishedOutput& sdr,
                      const GainMapParams& params, MemoryBudget& budget, GainMapOutput* out) {
    if (out == nullptr) return invalid("no output");
    const int cw = sdr.width, ch = sdr.height;
    if (cw < 1 || ch < 1 || sdr.rgb.size() != size_t(cw) * size_t(ch) * 3)
        return invalid("8-bit image is not " + std::to_string(cw) + "x" + std::to_string(ch) + " RGB");
    if (y.channels() != 1 || cropX < 0 || cropY < 0 || cropX > y.width() - cw || cropY > y.height() - ch)
        return invalid("crop (" + std::to_string(cropX) + ", " + std::to_string(cropY) + ", " + std::to_string(cw) + "x" +
                       std::to_string(ch) + ") is not inside the " + std::to_string(y.width()) + "x" + std::to_string(y.height()) +
                       " luminance");
    if (!std::isfinite(gain) || !(gain > 0)) return invalid("gain must be finite and positive");
    if (!(std::isfinite(params.maxBoost) && params.maxBoost > 1)) return invalid("maxBoost must be finite and > 1");
    if (!(params.downscale >= 1)) return invalid("downscale must be >= 1");
    if (!(std::isfinite(params.epsilon) && params.epsilon > 0)) return invalid("epsilon must be finite and > 0");

    const int d = params.downscale;
    const int gw = int((int64_t(cw) + d - 1) / d), gh = int((int64_t(ch) + d - 1) / d);
    const size_t bytes = size_t(gw) * size_t(gh);
    if (!budget.reserve(bytes))
        return {StatusCode::kBudgetExceeded, "computeGainMap: gain map (" + std::to_string(bytes) +
                                                 " bytes) does not fit the memory budget (" + std::to_string(budget.current()) +
                                                 " of " + std::to_string(budget.limit()) + " bytes in use)"};
    struct Release {
        MemoryBudget& b;
        size_t n;
        ~Release() { b.release(n); }
    } release{budget, bytes};

    std::vector<uint8_t> values(bytes);
    // The generated function only reads its inputs; the const_casts are confined to these views.
    Halide::Runtime::Buffer<float> yBuf(const_cast<float*>(y.data()), y.width(), y.height());
    Halide::Runtime::Buffer<uint8_t> sdrBuf =
        Halide::Runtime::Buffer<uint8_t>::make_interleaved(const_cast<uint8_t*>(sdr.rgb.data()), cw, ch, 3);
    Halide::Runtime::Buffer<uint8_t> outBuf(values.data(), gw, gh);
    const int err = hl_gain_map(yBuf, sdrBuf, float(gain), cropX, cropY, d, float(params.maxBoost), float(params.epsilon), outBuf);
    if (err != 0) return {StatusCode::kInternal, "hl_gain_map failed (" + std::to_string(err) + ")"};

    GainMapOutput map;
    map.width = gw;
    map.height = gh;
    map.values = std::move(values);
    map.ratioMin = 1;
    map.ratioMax = params.maxBoost;
    map.gamma = 1;
    map.epsilonSdr = map.epsilonHdr = params.epsilon;
    *out = std::move(map);
    return {};
}

}  // namespace edgecam
